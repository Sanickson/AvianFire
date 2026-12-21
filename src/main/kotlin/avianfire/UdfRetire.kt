package avianfire

/** Что можно сделать с внешней функцией при отказе от неё. */
enum class RetireVerdict {
    /** Не из rfunc: только пояснение, что Firebird рекомендует встроенные функции. */
    NOT_RFUNC,

    /** Из rfunc, но замена автоматически не делается (пользователи, файлы и т. п.). */
    MANUAL,

    /** Из rfunc, правила для неё ещё нет. */
    NO_RULE,

    /** Замена требует более новой версии сервера: сначала переведите базу. */
    NEEDS_NEWER_SERVER,

    /** Скрипт построен. */
    READY,
}

/** Объект, который скрипт отключает и возвращает с переписанным кодом. */
class RetireObject(
    val kind: Kind, val name: String, val rewrite: RewriteResult, val disableScript: String, val restoreScript: String,
    /** Текст тела объекта до переписывания (для сравнения «было / станет»). */
    val source: String = "",
    /** Сколько строк добавить к номеру строки в [source], чтобы получить номер в редакторе (текст там начинается с заголовка `CREATE`). */
    val lineShift: Int = 0,
)

/** Другой объект (ограничение CHECK, вычисляемое поле, представление, индекс по выражению), который скрипт меняет на месте. */
class OtherChange(val dep: DependencyInfo, val script: String)

/** Объект с вызовами, которые не удалось перевести: скрипт его не трогает. */
class RetireBlocked(
    val kind: Kind, val name: String, val problems: List<RewriteProblem>,
    /** Места с пояснениями в тексте объекта и сдвиг строк до редактора (как у [RetireObject]): список мест показывает и непереведённые вызовы. */
    val noteHits: List<NoteHit> = emptyList(), val lineShift: Int = 0,
)

/** Сведения о функции и замене для окна: подпись, число аргументов, наш шаблон, шаблон пользователя и скрипт хранимых функций. */
class PlanMeta(
    val arity: Int = 0,
    /** `ИМЯ(типы аргументов) → тип результата`. */
    val signature: String = "",
    /** Наш вариант замены в виде шаблона (`:p1`, `:p2`…), если правило есть. */
    val defaultTemplate: String? = null,
    /** Шаблон, заданный пользователем и отличающийся от нашего; null: используется наше правило. */
    val template: String? = null,
    /** Скрипт создания хранимых функций `RFUNC_*`, которые нужны нашей замене. */
    val helperScript: String? = null,
    /** Типы входных аргументов как в объявлении (`INTEGER`, `CSTRING(255)`…). */
    val inputs: List<String> = emptyList(),
    /** Альтернативный вариант замены (шаблон) и ключ пояснения, чем он хуже нашего; null: у правила альтернативы нет. */
    val alternativeTemplate: String? = null,
    val alternativeNote: String? = null,
)

class RetirePlan(
    val udf: String,
    val module: String,
    val verdict: RetireVerdict,
    val serverVersion: FbVersion,
    /** Нужная версия сервера для [RetireVerdict.NEEDS_NEWER_SERVER]. */
    val requiredVersion: FbVersion? = null,
    /** Ключ пояснения для [RetireVerdict.MANUAL]. */
    val manualKey: String? = null,
    val objects: List<RetireObject> = emptyList(),
    val blocked: List<RetireBlocked> = emptyList(),
    /** Зависимые объекты других видов (представления, вычисляемые поля, CHECK, индексы по выражению, пакеты): их нужно править вручную. */
    val others: List<DependencyInfo> = emptyList(),
    /** Зависимые объекты, которые уже отключены (в тексте остался только комментарий). */
    val alreadyDisabled: List<String> = emptyList(),
    val notes: Map<String, Int> = emptyMap(),
    val callsReplaced: Int = 0,
    val script: String? = null,
    val meta: PlanMeta = PlanMeta(),
    /** Вызовы, оставленные как есть, потому что скрипт построен для одного варианта замены ([VariantChoice]). */
    val skippedCalls: Int = 0,
    /** Другие объекты (CHECK, вычисляемые поля, представления, индексы по выражению), которые скрипт меняет на месте, и объекты, отключаемые на время пересоздания индекса. */
    val alters: List<OtherChange> = emptyList(),
    val guards: List<RetireObject> = emptyList(),
) {
    /** База старее Firebird 3.0: замены построены как для 3.0+ ([UdfRetirement.planningVersion]), и скрипт на этом сервере не выполнится (окно предупреждает). */
    var legacyBase: Boolean = false

    /** Удаление функции возможно, только если после скрипта у неё не останется зависимых объектов и вызовов других вариантов. */
    val canDrop: Boolean get() = blocked.isEmpty() && others.isEmpty() && skippedCalls == 0

    /** Часть объектов не тронута только потому, что вызов можно перевести лишь на сервере новее ([RfuncRules.LEGACY_BLOCKING]). */
    val waitsForServer: Boolean get() = blocked.any { b -> b.problems.any { it.reason == LEGACY_REASON } }

    /** Остались объекты, которые нужно переводить вручную (прочие зависимые, непереводимые вызовы). */
    val needsManual: Boolean get() = others.isNotEmpty() || blocked.any { b -> b.problems.any { it.reason != LEGACY_REASON } }

    companion object { const val LEGACY_REASON = "udf.problem.computedStartLegacy" }
}

/**
 * Скрипт отказа от внешней функции: сначала зависимые процедуры, триггеры и функции отключаются (тело заменяется заглушкой, исходный
 * текст остаётся в комментариях), потом удаляется сама UDF, потом объекты возвращаются с кодом на встроенных функциях. Порядок
 * важен: пока UDF объявлена, она перекрывает встроенную функцию с тем же именем (`ABS`, `FLOOR`, `MOD`, `ROUND`, `SIGN`, `TRIM`), и объект,
 * изменённый до удаления, снова привязался бы к ней.
 */
object UdfRetirement {
    /**
     * Решение о замене одной функции без чтения зависимых объектов: сведения для окна, вердикт и правило, по которому будут переписываться
     * вызовы. [verdict] `READY` значит, что правило [effective] есть и применимо на этой версии сервера (наше или своё [customRule]).
     */
    class Decision(
        val name: String,
        val udf: UdfInfo,
        val meta: PlanMeta,
        val verdict: RetireVerdict,
        val requiredVersion: FbVersion?,
        val manualKey: String?,
        /** Наше правило, если оно есть для этой функции (даже если сейчас не применимо). */
        val rule: UdfRule?,
        /** Шаблон пользователя, отличающийся от нашего; null: действует наше правило. */
        val custom: String?,
        val customRule: UdfRule?,
        val effective: UdfRule?,
    )

    /**
     * [template] это замена пользователя (см. [UdfTemplate]); пустая или совпадающая с нашей, она не считается. С собственным шаблоном проверки
     * версии и «ручного» исхода пропускаются: пользователь отвечает за результат сам. Неверный шаблон это [IllegalArgumentException].
     */
    /**
     * Версия, для которой строятся замены. На базе старее 3.0 замены строятся как для новой версии: скрипт всё равно нужен, его выполнят после перехода
     * (рекомендация это хранимые функции Firebird 3.0+), а подтверждать выбор мастер должен и на старой базе. Предупреждение о том, что на этом сервере
     * скрипт не выполнится, показывают окно ([RetirePlan.legacyBase]) и заголовок скрипта ([legacyScript]).
     */
    fun planningVersion(server: FbVersion): FbVersion = if (server < FbVersion.V3_0) FbVersion.V5_0 else server

    fun isLegacy(server: FbVersion): Boolean = server < FbVersion.V3_0

    /** Скрипт с предупреждением в начале для базы старее 3.0. */
    fun legacyScript(script: String): String = "-- " + t("udf.script.legacyBase") + "\n\n" + script

    fun decide(udf: UdfInfo, serverVersion: FbVersion, template: String? = null): Decision {
        val name = udf.name.trim().uppercase()
        val arity = udf.inputs.size
        val inRfunc = RfuncRules.isRfuncModule(udf.module)
        val rule = if (inRfunc) RfuncRules.rules[name] else null
        val defaultTemplate = rule?.let { RfuncRules.example(name, serverVersion)?.second }
        val custom = template?.trim()?.takeIf { it.isNotEmpty() && it != defaultTemplate }
        val customRule = custom?.let { UdfTemplate.validate(it, arity); UdfTemplate.rule(name, arity, it) }
        val meta = PlanMeta(
            arity, "$name(${udf.inputs.joinToString(", ")}) → ${udf.returns}", defaultTemplate, custom,
            rule?.let { it.helpers + it.optionalHelpers }?.takeIf { it.isNotEmpty() }?.let { h ->
                RfuncHelpers.ddlAll(h) + RfuncHelpers.late(h).takeIf { it.isNotEmpty() }?.let { "-- " + t("udf.script.helpersLateStandalone", it.joinToString(", ")) + "\n" }.orEmpty()
            },
            udf.inputs,
            rule?.alternative?.template,
            rule?.alternative?.noteKey,
        )
        fun result(v: RetireVerdict, required: FbVersion? = null, manual: String? = null, effective: UdfRule? = null) =
            Decision(name, udf, meta, v, required, manual, rule, custom, customRule, effective)
        return when {
            customRule != null -> result(RetireVerdict.READY, effective = customRule)
            !inRfunc -> result(RetireVerdict.NOT_RFUNC)
            RfuncRules.manual[name] != null -> result(RetireVerdict.MANUAL, manual = RfuncRules.manual[name])
            rule == null -> result(RetireVerdict.NO_RULE)
            rule.minVersion > serverVersion -> result(RetireVerdict.NEEDS_NEWER_SERVER, required = rule.minVersion)
            else -> result(RetireVerdict.READY, effective = rule)
        }
    }

    /** Лёгкий план для окна выбора замены: подпись, вердикт и сведения о замене, без чтения зависимых объектов и без скрипта. */
    fun describe(m: Metadata, udfName: String, serverVersion: FbVersion, template: String? = null): RetirePlan {
        val udf = m.udfs(listOf(udfName)).firstOrNull() ?: error("UDF $udfName не найдена")
        return describe(udf, serverVersion, template)
    }

    fun describe(udf: UdfInfo, serverVersion: FbVersion, template: String? = null): RetirePlan {
        val d = decide(udf, serverVersion, template)
        return RetirePlan(d.name, udf.module, d.verdict, serverVersion, d.requiredVersion, d.manualKey, meta = d.meta)
    }

    /**
     * [template] это замена, заданная пользователем (см. [UdfTemplate]); если она пустая или совпадает с нашей, действует наше правило.
     * С собственным шаблоном проверки версии и «ручного» исхода пропускаются: пользователь отвечает за результат сам.
     */
    fun plan(m: Metadata, udfName: String, serverVersion: FbVersion, doubles: DoubleCasts = DoubleCasts.NEVER, template: String? = null, variant: VariantChoice? = null): RetirePlan {
        val udf = m.udfs(listOf(udfName)).firstOrNull() ?: error("UDF $udfName не найдена")
        val d = decide(udf, serverVersion, template)
        val name = d.name
        val meta = d.meta
        val customRule = d.customRule
        fun plain(v: RetireVerdict, required: FbVersion? = null, manual: String? = null) =
            RetirePlan(name, udf.module, v, serverVersion, required, manual, meta = meta)
        // udfDependents: триггеры ограничения CHECK это одно ограничение (а не триггеры, которые нельзя менять `CREATE OR ALTER TRIGGER`), вычисляемые поля и представления по именам
        val dependents = (m.udfDependents(listOf(udf.name))[udf.name.trim()].orEmpty()).distinctBy { it.typeCode to it.name }.sortedWith(compareBy({ it.typeCode }, { it.name }))
        if (dependents.isEmpty()) {
            // функцию никто не использует (в том числе объявленную, но нерабочую): её можно просто удалить
            val bare = RetirePlan(name, udf.module, RetireVerdict.READY, serverVersion, meta = meta)
            return RetirePlan(name, udf.module, RetireVerdict.READY, serverVersion, script = script(bare, null), meta = meta)
        }
        if (d.verdict != RetireVerdict.READY) return plain(d.verdict, d.requiredVersion, d.manualKey)
        val effective: UdfRule = d.effective!!

        val base = customRule ?: effective
        val rewriter = UdfRewriter(RfuncRules.rules + (name to (variant?.restrict(base) ?: base)), serverVersion, doubles, annotate = true)
        var skippedCalls = 0
        val objects = ArrayList<RetireObject>()
        val blocked = ArrayList<RetireBlocked>()
        val others = ArrayList<DependencyInfo>()
        val disabled = ArrayList<String>()
        val notes = LinkedHashMap<String, Int>()
        val alters = ArrayList<OtherChange>()
        val indexNames = ArrayList<String>()
        var calls = 0
        for (dep in dependents) {
            if (dep.typeCode in OTHER_KINDS) {
                // другой объект: меняется на месте до удаления функции; если не вышло, остаётся ручной правкой
                val other = loadOther(m, dep)
                if (other == null) { others += dep; continue }
                val rw = rewriter.rewrite(other.source, setOf(name))
                val problems = rw.problems + riskyProblems(rw)
                if (problems.isNotEmpty()) { blocked += RetireBlocked(other.kind, dep.name, problems, rw.noteHits); continue }
                if (!rw.changed || RfuncHelpers.late(rw.helpers + (if (name in RfuncRules.rules) RfuncRules.rules[name]?.helpers.orEmpty() else emptySet())).isNotEmpty()) { others += dep; continue }
                calls += rw.replacedCount
                rw.notes.forEach { (k, v) -> notes.merge(k, v, Int::plus) }
                alters += OtherChange(dep, other.alter(rw.text))
                if (dep.typeCode == 6) indexNames += dep.name
                continue
            }
            val loaded = load(m, dep)
            if (loaded == null) { others += dep; continue }
            if (DisabledObjects.isDisabled(loaded.source)) { disabled += dep.name; continue }
            val rewrite = rewriter.rewrite(loaded.source, setOf(name))
            val withRisky = rewrite.problems + riskyProblems(rewrite)
            if (withRisky.isNotEmpty()) { blocked += RetireBlocked(loaded.kind, dep.name, withRisky, rewrite.noteHits, loaded.lineShift); blockedNotes(rewrite, notes); continue }
            skippedCalls += rewrite.skipped
            if (!rewrite.changed) { if (rewrite.skipped == 0) others += dep; continue } // зависимость есть, а вызова в тексте не нашли: нужен ручной разбор
            calls += rewrite.replacedCount
            rewrite.notes.forEach { (k, v) -> notes.merge(k, v, Int::plus) }
            val disable = loaded.disable() ?: continue
            objects += RetireObject(loaded.kind, dep.name, rewrite, disable, loaded.restore(rewrite.text), loaded.source, loaded.lineShift)
        }
        val guards = if (indexNames.isEmpty()) emptyList() else planGuards(indexNames, objects.mapTo(HashSet()) { it.name }, m.routineSources(), rewriter, setOf(name)) { load(m, it) }
        val draft = RetirePlan(name, udf.module, RetireVerdict.READY, serverVersion, objects = objects, blocked = blocked, others = others, alreadyDisabled = disabled, notes = notes, callsReplaced = calls, meta = meta, skippedCalls = skippedCalls, alters = alters, guards = guards)
        return RetirePlan(
            name, udf.module, RetireVerdict.READY, serverVersion, objects = objects, blocked = blocked, others = others, alreadyDisabled = disabled,
            notes = notes, callsReplaced = calls, script = script(draft, if (customRule != null) null else effective), meta = meta, skippedCalls = skippedCalls, alters = alters, guards = guards,
        )
    }

    /**
     * Выражение, которым заменяется вызов `ИМЯ(аргументы)` из [argsText] (аргументы через запятую, как в тексте вызова) по шаблону [template]
     * (по умолчанию шаблон плана, а если его нет, то наше правило): для проверки на значениях.
     * Бросает [IllegalArgumentException], если вызов не удалось перевести.
     */
    fun replacementExpression(plan: RetirePlan, argsText: String, template: String? = plan.meta.template): String {
        val custom = template?.trim()?.takeIf { it.isNotEmpty() && it != plan.meta.defaultTemplate }
        custom?.let { UdfTemplate.validate(it, plan.meta.arity) }
        val rules = custom?.let { RfuncRules.rules + (plan.udf to UdfTemplate.rule(plan.udf, plan.meta.arity, it)) } ?: RfuncRules.rules
        val result = UdfRewriter(rules, plan.serverVersion).rewrite("${plan.udf}($argsText)", setOf(plan.udf))
        result.problems.firstOrNull()?.let { throw IllegalArgumentException(problemText(it)) }
        require(result.changed) { t("udf.problem.noRule") }
        return result.text
    }

    /** Прочитанный объект: [disable] даёт скрипт отключения (null: отключить нельзя), [restore] скрипт возврата с новым текстом. */
    internal class Loaded(val kind: Kind, val source: String, val disable: () -> String?, val lineShift: Int, val restore: (String) -> String)

    /**
     * Другой объект с вызовом UDF (ограничение CHECK, вычисляемое поле, представление, индекс по выражению): текст [source] (выражение или запрос) переписывается,
     * [alter] даёт скрипт, который меняет объект на месте (без отключения); [kind] для вида в списках.
     */
    internal class OtherLoaded(val kind: Kind, val source: String, val alter: (String) -> String)

    /** Читает другой зависимый объект ([DependencyInfo.typeCode] 1 представление, 3 вычисляемое поле, 4 CHECK, 6 индекс по выражению); null: вид не поддержан. */
    internal fun loadOther(m: Metadata, dep: DependencyInfo): OtherLoaded? = when (dep.typeCode) {
        4 -> dep.field?.let { table ->
            m.constraints(table).firstOrNull { it.type == ConstraintType.CHECK && it.name == dep.name }?.takeIf { it.checkSource != null }?.let { c ->
                OtherLoaded(Kind.TABLES, c.checkSource!!) { text ->
                    Ddl.dropConstraint(table, c.name) + Ddl.addConstraint(table, ConstraintInfo(c.name, c.type, c.columns, c.indexName, c.refTable, c.refColumns, c.updateRule, c.deleteRule, text))
                }
            }
        }
        3 -> dep.field?.let { column ->
            m.columns(dep.name).firstOrNull { it.name == column }?.takeIf { it.computedSource != null }?.let { col ->
                OtherLoaded(Kind.TABLES, col.computedSource!!) { text -> "ALTER TABLE ${Ddl.q(dep.name)} ALTER COLUMN ${Ddl.q(column)} COMPUTED BY ${text.trim()};\n" }
            }
        }
        1 -> m.viewSource(dep.name)?.let { src ->
            val columns = m.columns(dep.name)
            OtherLoaded(Kind.VIEWS, src) { text -> Ddl.view(dep.name, columns, text) }
        }
        6 -> m.indexRelation(dep.name)?.let { table ->
            m.indices(table).firstOrNull { it.name == dep.name }?.takeIf { it.expression != null }?.let { i ->
                OtherLoaded(Kind.INDEXES, i.expression!!) { text ->
                    Ddl.dropIndex(i.name) + Ddl.createIndex(IndexInfo(i.name, i.relation, i.unique, i.descending, i.inactive, i.columns, text, i.selectivity, i.constraintName))
                }
            }
        }
        else -> null
    }

    /** Читает зависимый объект; null для видов, которые автоматически не переписываются. */
    private fun load(m: Metadata, dep: DependencyInfo): Loaded? = when (dep.typeCode) {
        2 -> m.trigger(dep.name)?.let { t ->
            Loaded(Kind.TRIGGERS, t.source, { DisabledObjects.disableTrigger(t) }, shift(Ddl.triggerHeader(t), t.source)) { text -> Ddl.wrapTerm(Ddl.triggerHeader(t) + "\n" + Ddl.sourceBody(text)) }
        }
        5 -> m.procedure(dep.name)?.let { r -> routine(Kind.PROCEDURES, r) }
        15 -> m.function(dep.name)?.let { r -> routine(Kind.INTERNAL_FUNCTIONS, r) }
        else -> null
    }

    /** Вызовы, которые на этой версии сервера автоматически не переводятся ([RfuncRules.LEGACY_BLOCKING]), как проблемы объекта. */
    internal fun riskyProblems(r: RewriteResult): List<RewriteProblem> =
        r.noteHits.filter { it.key in RfuncRules.LEGACY_BLOCKING }.map { RewriteProblem(it.line, it.function, "udf.problem.computedStartLegacy", null, it.snippet) }

    /** Пояснения непереведённых вызовов ([RfuncRules.LEGACY_BLOCKING]) идут в общий счёт, чтобы окно показало их со ссылкой на места. */
    private fun blockedNotes(r: RewriteResult, notes: MutableMap<String, Int>) {
        r.noteHits.filter { it.key in RfuncRules.LEGACY_BLOCKING && it.key !in RfuncRules.SILENT_NOTES }.forEach { notes.merge(it.key, 1, Int::plus) }
    }

    /** Тело в редакторе идёт после заголовка и перевода строки, а ведущие пустые строки источника отброшены ([Ddl.sourceBody]). */
    private fun shift(header: String, source: String): Int =
        header.count { it == '\n' } + 1 - source.takeWhile { it == '\r' || it == '\n' }.count { it == '\n' }

    private fun routine(kind: Kind, r: RoutineInfo) = Loaded(kind, r.source, { DisabledObjects.disableProcedure(r) }, shift(Ddl.routineHeader(r.kind, r.name, r.inputs, r.outputs, r.returns, deterministic = r.deterministic), r.source)) { text ->
        Ddl.wrapTerm(Ddl.routineHeader(r.kind, r.name, r.inputs, r.outputs, r.returns, deterministic = r.deterministic) + "\n" + Ddl.sourceBody(text))
    }

    private fun script(plan: RetirePlan, rule: UdfRule?): String = writeScript(
        title = t("udf.script.title", plan.udf, plan.module), objects = plan.objects, calls = plan.callsReplaced, notes = plan.notes, blocked = plan.blocked,
        others = plan.others.map { null to it }, helpers = rule?.helpers.orEmpty() + plan.objects.flatMap { it.rewrite.helpers }, drops = listOf(plan.udf to plan.canDrop),
        skippedCalls = plan.skippedCalls, alters = plan.alters, guards = plan.guards,
    )

    /**
     * Скрипт отказа от одной или нескольких функций: заголовок, что учесть, не затронутое, хранимые функции, 1) отключение объектов,
     * 2) удаление функций ([drops]: имя и можно ли удалять), 3) возврат объектов. [others] это объекты для ручной правки (имя функции или null).
     */
    internal fun writeScript(
        title: String, objects: List<RetireObject>, calls: Int, notes: Map<String, Int>, blocked: List<RetireBlocked>,
        others: List<Pair<String?, DependencyInfo>>, helpers: Collection<String>, drops: List<Pair<String, Boolean>>, skippedCalls: Int = 0,
        alters: List<OtherChange> = emptyList(), guards: List<RetireObject> = emptyList(),
    ): String = buildString {
        append("-- ").append(title).append('\n')
        append("-- ").append(t("udf.script.counts", objects.size, calls)).append('\n')
        if (skippedCalls > 0) append("-- ").append(t("udf.script.variant", skippedCalls)).append('\n')
        if (objects.isNotEmpty()) append("-- ").append(t("udf.script.marked")).append('\n')
        if (notes.isNotEmpty()) {
            append("-- ").append(t("udf.script.notes")).append('\n')
            notes.forEach { (k, v) -> append("--   ").append(t(k)).append(" ").append(t("udf.note.calls", v)).append("\n") }
        }
        blocked.forEach { b ->
            append("-- ").append(t("udf.script.blocked", b.name)).append('\n')
            b.problems.forEach { p -> append("--   ").append(t("udf.script.problem", p.line, p.function, problemText(p), p.snippet)).append('\n') }
        }
        others.forEach { (udf, d) -> append("-- ").append(if (udf != null) "$udf: " else "").append(t("udf.script.other", d.typeName, d.name)).append('\n') }
        val lateHelpers = RfuncHelpers.late(helpers)
        if (helpers.size > lateHelpers.size) {
            append("\n-- ").append(t("udf.script.helpers")).append('\n')
            append(RfuncHelpers.ddlAll(helpers))
            append("COMMIT;\n")
        }
        // скрипт для одного условия не удаляет функцию, поэтому объекты не отключаются: отключение нужно, чтобы удалить UDF и чтобы новый текст не привязался
        // к ещё объявленной UDF с именем встроенной функции (`ABS`, `ROUND`…); если у функции такое имя, порядок остаётся полным
        if (skippedCalls > 0 && drops.none { (udf, _) -> FirebirdSyntax.functions.any { it.equals(udf, ignoreCase = true) } }) {
            append("\n-- ").append(t("udf.script.stepVariant")).append('\n')
            objects.forEach { append(it.restoreScript) }
            append("COMMIT;\n")
            for ((udf, _) in drops) append("-- ").append(t("udf.script.dropSkippedVariant")).append("\n-- DROP EXTERNAL FUNCTION ").append(Ddl.q(udf)).append(";\n")
            return@buildString
        }
        append("\n-- ").append(t("udf.script.step1")).append('\n')
        (objects + guards).forEach { append(it.disableScript) }
        append("COMMIT;\n")
        if (alters.isNotEmpty()) {
            // зависимость других объектов не даёт удалить UDF: их выражения меняются до удаления
            append("\n-- ").append(t("udf.script.stepOthers")).append('\n')
            if (alters.any { it.dep.typeCode == 4 }) append("-- ").append(t("udf.script.checkWarning")).append('\n')
            alters.forEach { append("-- ").append(t("udf.script.other.alter", it.dep.typeName, it.dep.name)).append('\n').append(it.script) }
            append("COMMIT;\n")
        }
        append("\n-- ").append(t("udf.script.step2")).append('\n')
        for ((udf, canDrop) in drops) {
            val q = Ddl.q(udf)
            if (canDrop) append("DROP EXTERNAL FUNCTION ").append(q).append(";\n")
            else append("-- ").append(t(if (skippedCalls > 0) "udf.script.dropSkippedVariant" else "udf.script.dropSkipped")).append("\n-- DROP EXTERNAL FUNCTION ").append(q).append(";\n")
        }
        append("COMMIT;\n")
        if (lateHelpers.isNotEmpty()) {
            // тело этих функций вызывает встроенную функцию с именем UDF: создаются, когда UDF уже удалена
            append("\n-- ").append(t("udf.script.helpersLate", lateHelpers.joinToString(", "))).append('\n')
            append(RfuncHelpers.ddlLate(lateHelpers))
            append("COMMIT;\n")
        }
        append("\n-- ").append(t("udf.script.step3")).append('\n')
        (objects + guards).forEach { append(it.restoreScript) }
        append("COMMIT;\n")
    }

    /** Итог замены вызова процедуры или функции ([planCallReplacement]). */
    class CallReplacementPlan(
        /** Объекты, где вызовы заменены, и объекты, где хоть один вызов не удалось перевести (не тронуты). */
        val objects: List<RetireObject>,
        val blocked: List<RetireBlocked>,
        /** Зависимые объекты других видов (представления, вычисляемые поля, CHECK, пакеты): правятся вручную. */
        val others: List<DependencyInfo>,
        val calls: Int,
        val script: String,
    )

    /** Сколько объектов с вызовами и сколько зависимых другого вида у процедуры или функции [name]: для подписи формы замены вызова. */
    fun callUsage(m: Metadata, name: String): Pair<Int, Int> {
        val deps = m.usedBy(name).filter { !it.name.equals(name, ignoreCase = true) }
        val own = deps.filter { it.typeCode == 2 || it.typeCode == 5 || it.typeCode == 15 }.distinctBy { it.typeCode to it.name }
        return own.size to deps.count { it.typeCode != 2 && it.typeCode != 5 && it.typeCode != 15 }
    }

    /**
     * Замена вызова процедуры или функции [name] выражением [template] (форма «Заменить вызов», тот же шаблон, что у своей замены UDF: аргументы вызова `:i1`…,
     * подготовленные `:p1`…). Вызовы переписываются во всех процедурах, триггерах и функциях, которые её используют; объект с вызовом, который не удалось
     * перевести (внутри строки `EXECUTE STATEMENT`, комментарий внутри вызова), не трогается целиком. Скрипт возвращает объекты с новым текстом (`CREATE OR ALTER`),
     * сама процедура или функция остаётся. У процедуры заменяются вызовы с аргументами в скобках (`EXECUTE PROCEDURE p(...)`, `FROM p(...)`, `JOIN p(...)`).
     */
    fun planCallReplacement(m: Metadata, kind: Kind, name: String, template: String, version: FbVersion, check: () -> Unit = {}): CallReplacementPlan {
        val routine = (if (kind == Kind.PROCEDURES) m.procedure(name) else m.function(name)) ?: throw IllegalArgumentException(t("replaceCall.noRoutine", name))
        val arity = routine.inputs.size
        UdfTemplate.validate(template, arity)
        val key = name.uppercase()
        val rewriter = UdfRewriter(mapOf(key to UdfTemplate.rule(key, arity, template)), version, annotate = true, procedures = kind == Kind.PROCEDURES, annotationLabel = t("replaceCall.mark"))
        val deps = m.usedBy(name).filter { !it.name.equals(name, ignoreCase = true) }.distinctBy { it.typeCode to it.name }
        val objects = ArrayList<RetireObject>()
        val blocked = ArrayList<RetireBlocked>()
        val others = ArrayList<DependencyInfo>()
        var calls = 0
        for (dep in deps) {
            check()
            val loaded = load(m, dep)
            if (loaded == null) { others += dep; continue }
            val result = rewriter.rewrite(loaded.source, setOf(key))
            if (result.problems.isNotEmpty()) blocked += RetireBlocked(loaded.kind, dep.name, result.problems)
            else if (result.changed) { objects += RetireObject(loaded.kind, dep.name, result, "", loaded.restore(result.text), loaded.source, loaded.lineShift); calls += result.replacedCount }
        }
        val script = buildString {
            append("-- ").append(t("replaceCall.script.title", name, template.replace(Regex("\\s+"), " ").trim())).append('\n')
            append("-- ").append(t("replaceCall.script.counts", objects.size, calls)).append('\n')
            blocked.forEach { b ->
                append("-- ").append(t("replaceCall.script.blocked", b.name)).append('\n')
                b.problems.forEach { p -> append("--   ").append(t("udf.script.problem", p.line, p.function, problemText(p), p.snippet)).append('\n') }
            }
            others.forEach { append("-- ").append(t("replaceCall.script.other", it.typeName, it.name)).append('\n') }
            if (objects.isNotEmpty()) {
                append('\n')
                objects.forEach { append(it.restoreScript) }
                append("COMMIT;\n")
            }
        }
        return CallReplacementPlan(objects, blocked, others, calls, script)
    }

    private val OTHER_KINDS = setOf(1, 3, 4, 6)

    /** Процедуры, триггеры и функции с именем пересоздаваемого индекса в тексте (обычно в `PLAN`): отключаются на время пересоздания и возвращаются как были. */
    private fun planGuards(
        indexNames: List<String>, taken: Set<String>, sources: List<Metadata.SourceRow>, rewriter: UdfRewriter, names: Set<String>, load: (DependencyInfo) -> Loaded?,
    ): List<RetireObject> {
        val pattern = Regex("(?<![\\p{L}\\p{N}_$])(" + indexNames.joinToString("|") { Regex.escape(it) } + ")(?![\\p{L}\\p{N}_$])", RegexOption.IGNORE_CASE)
        val result = ArrayList<RetireObject>()
        for (s in sources) {
            if (s.typeCode !in setOf(2, 5, 15) || s.name in taken || DisabledObjects.isDisabled(s.text) || !pattern.containsMatchIn(s.text)) continue
            val loaded = load(DependencyInfo(s.name, s.typeCode, null)) ?: continue
            val disable = loaded.disable() ?: continue
            result += RetireObject(loaded.kind, s.name, rewriter.rewrite(loaded.source, names), disable, loaded.restore(loaded.source), loaded.source, loaded.lineShift)
        }
        return result
    }

    /** Итог [planMany]: что и в каком порядке делает общий скрипт. */
    class BatchPlan(
        /** Функции, которые мастер заменяет (с вызовами), и неиспользуемые, которые он удаляет. */
        val replaced: List<String>,
        val unused: List<String>,
        val objects: List<RetireObject>,
        val blocked: List<RetireBlocked>,
        /** Функции, которые скрипт удаляет, и те, что остаются из-за объектов для ручной правки. */
        val dropped: List<String>,
        val kept: List<String>,
        /** Объекты, которые уже отключены или исчезли и потому пропущены. */
        val skipped: List<String>,
        val notes: Map<String, Int>,
        val callsReplaced: Int,
        val helpers: Set<String>,
        val script: String,
        /** Другие объекты (ограничения, вычисляемые поля, представления, индексы по выражению), которые скрипт меняет на месте. */
        val alters: List<OtherChange> = emptyList(),
    )

    /**
     * Общий скрипт по отмеченным строкам анализа [rows]: объекты с вызовами нескольких выбранных функций переписываются одним заходом
     * (каждый объект читается и переписывается один раз), невыбранные функции в них остаются как есть. Объект, где хоть один вызов выбранной функции
     * не переводится, не трогается целиком, и все выбранные функции, вызываемые в нём, не удаляются (в скрипте их `DROP` закомментирован),
     * как и функции с объектами для ручной правки. Тексты объектов читаются заново, анализ нужен только для списка объектов и решений о замене.
     */
    fun planMany(m: Metadata, rows: List<UdfRow>, serverVersion: FbVersion, doubles: DoubleCasts = DoubleCasts.NEVER, check: () -> Unit = {}): BatchPlan =
        planMany(rows, serverVersion, doubles, check, { loadOther(m, it) }, { m.routineSources() }) { load(m, it) }

    /** То же с загрузчиком объектов вместо базы (тесты без сервера). */
    internal fun planMany(
        rows: List<UdfRow>, serverVersion: FbVersion, doubles: DoubleCasts, check: () -> Unit,
        loadOther: (DependencyInfo) -> OtherLoaded? = { null }, sources: () -> List<Metadata.SourceRow> = { emptyList() },
        load: (DependencyInfo) -> Loaded?,
    ): BatchPlan {
        require(rows.isNotEmpty()) { "нет функций" }
        val sorted = rows.sortedBy { it.name }
        // подтверждённая функция, которая есть только в строках, как неиспользуемая: объекты не трогаются, только DROP
        val active = sorted.filter { it.status != UdfStatus.UNUSED && !it.dropOnly }
        val unused = sorted.filter { it.status == UdfStatus.UNUSED || it.dropOnly }
        require(sorted.all { it.replacementReady }) { "для части функций нет замены" }
        val names = active.mapTo(LinkedHashSet()) { it.name.uppercase() }
        val confirmedEs = active.filter { it.esConfirmed }.mapTo(HashSet()) { it.name.uppercase() }
        val customRules = active.mapNotNull { r -> r.decision.customRule?.let { r.decision.name to it } }.toMap()
        val rewriter = UdfRewriter(RfuncRules.rules + customRules, serverVersion, doubles, annotate = true)
        val objects = ArrayList<RetireObject>()
        val blocked = ArrayList<RetireBlocked>()
        val skipped = ArrayList<String>()
        val notes = LinkedHashMap<String, Int>()
        val helpers = LinkedHashSet<String>()
        val kept = HashSet<String>()
        val manual = HashMap<String, MutableList<DependencyInfo>>()
        var calls = 0
        val targets = active.flatMap { r -> r.usages.map { it.typeCode to it.name } }.distinct().sortedWith(compareBy({ it.first }, { it.second }))
        for ((code, name) in targets) {
            check()
            val inObject = active.filter { r -> r.usages.any { it.typeCode == code && it.name == name } }.map { it.name.uppercase() }
            fun keep(dep: DependencyInfo) { kept += inObject; inObject.forEach { manual.getOrPut(it) { ArrayList() } += dep } }
            val dep = DependencyInfo(name, code, null)
            val loaded = load(dep)
            if (loaded == null) { skipped += name; kept += inObject; continue }
            if (DisabledObjects.isDisabled(loaded.source)) { skipped += name; continue }
            val rewrite = rewriter.rewrite(loaded.source, names)
            // вызовы в строках у подтверждённых функций остаются как есть и объект не блокируют
            fun confirmedString(p: RewriteProblem) = p.reason == "udf.problem.inString" && p.function.uppercase() in confirmedEs
            val withRisky = (rewrite.problems + riskyProblems(rewrite)).filterNot(::confirmedString)
            val ignored = rewrite.problems.any(::confirmedString)
            if (withRisky.isNotEmpty()) { blocked += RetireBlocked(loaded.kind, name, withRisky, rewrite.noteHits, loaded.lineShift); blockedNotes(rewrite, notes); kept += inObject; continue }
            if (!rewrite.changed) { if (!ignored) keep(dep); continue }
            val disable = loaded.disable()
            if (disable == null) { keep(dep); continue }
            calls += rewrite.replacedCount
            rewrite.notes.forEach { (k, v) -> notes.merge(k, v, Int::plus) }
            rewrite.replaced.keys.forEach { fn -> if (fn !in customRules) RfuncRules.rules[fn]?.helpers?.let { helpers += it } }
            helpers += rewrite.helpers
            objects += RetireObject(loaded.kind, name, rewrite, disable, loaded.restore(rewrite.text), loaded.source, loaded.lineShift)
        }
        // другие объекты: ограничения CHECK, вычисляемые поля, представления, индексы по выражению меняются на месте до удаления UDF;
        // если новый текст вызывает «позднюю» хранимую функцию (её ещё нет, пока UDF не удалена), объект остаётся ручной правкой
        val handled = HashSet<Pair<Int, String>>()
        val alters = ArrayList<OtherChange>()
        val indexNames = ArrayList<String>()
        val otherTargets = active.flatMap { r -> r.others.filter { it.typeCode in OTHER_KINDS } }.distinctBy { Triple(it.typeCode, it.name, it.field) }
        for (dep in otherTargets) {
            check()
            val inObject = active.filter { r -> r.others.any { it.typeCode == dep.typeCode && it.name == dep.name } }.map { it.name.uppercase() }
            val loaded = loadOther(dep) ?: continue
            val rewrite = rewriter.rewrite(loaded.source, names)
            val problems = (rewrite.problems + riskyProblems(rewrite)).filterNot { it.reason == "udf.problem.inString" && it.function.uppercase() in confirmedEs }
            if (problems.isNotEmpty()) { blocked += RetireBlocked(loaded.kind, dep.name, problems, rewrite.noteHits); kept += inObject; continue }
            if (!rewrite.changed) continue
            val used = rewrite.replaced.keys.flatMap { fn -> if (fn in customRules) emptySet() else RfuncRules.rules[fn]?.helpers.orEmpty() } + rewrite.helpers
            if (RfuncHelpers.late(used).isNotEmpty()) continue
            calls += rewrite.replacedCount
            rewrite.notes.forEach { (k, v) -> notes.merge(k, v, Int::plus) }
            helpers += used
            alters += OtherChange(dep, loaded.alter(rewrite.text))
            handled += dep.typeCode to dep.name
            if (dep.typeCode == 6) indexNames += dep.name
        }
        // у индекса, который пересоздаётся, в процедурах и триггерах может быть явный `PLAN`: объекты с его именем отключаются на время пересоздания
        val guards = if (indexNames.isEmpty()) emptyList() else planGuards(indexNames, objects.mapTo(HashSet()) { it.name }, sources(), rewriter, names, load)
        val droppable = sorted.filter { r -> r.others.all { (it.typeCode to it.name) in handled } && r.unconfirmed.isEmpty() && (r.callsInStrings == 0 || r.esConfirmed) && r.name.uppercase() !in kept }
        val dropped = droppable.map { it.name }
        val keptNames = sorted.filter { it !in droppable }.map { it.name }
        val others = sorted.flatMap { r ->
            (r.others.filter { (it.typeCode to it.name) !in handled } + r.unconfirmed + manual[r.name.uppercase()].orEmpty()).distinctBy { it.typeCode to it.name }.map { r.name to it }
        }
        val title = if (sorted.size == 1) t("udf.script.title", sorted[0].name, sorted[0].module) else t("udf.script.batch.title", sorted.size, sorted.joinToString { it.name })
        val script = writeScript(title, objects, calls, notes, blocked, others, helpers, sorted.map { it.name to (it in droppable) }, alters = alters, guards = guards)
        return BatchPlan(active.map { it.name }, unused.map { it.name }, objects, blocked, dropped, keptNames, skipped, notes, calls, helpers, script, alters)
    }

    fun problemText(p: RewriteProblem): String = if (p.detail != null) t(p.reason, p.detail) else t(p.reason)
}

/**
 * Хранимые функции Firebird 3.0+, которыми заменяются функции rfunc без встроенного аналога (ресурс `firebird/rfunc-helpers.sql`).
 * Скрипт отказа от UDF создаёт нужные перед переписыванием объектов (`CREATE OR ALTER`, повторный запуск безопасен).
 */
object RfuncHelpers {
    private class Helper(val name: String, val requires: List<String>, val text: String, val late: Boolean = false)

    private val helpers: Map<String, Helper> by lazy {
        val raw = RfuncHelpers::class.java.getResourceAsStream("/firebird/rfunc-helpers.sql")!!.readBytes().toString(Charsets.UTF_8)
        val out = LinkedHashMap<String, Helper>()
        var name: String? = null
        var requires = emptyList<String>()
        var late = false
        val body = StringBuilder()
        // комментарии и пустые строки после `END` относятся к следующему разделу файла, а не к функции: `--` в последней строке съел бы терминатор `^`
        fun flush() {
            name?.let {
                val lines = body.toString().trim().lines().toMutableList()
                while (lines.isNotEmpty() && (lines.last().isBlank() || lines.last().trimStart().startsWith("--"))) lines.removeAt(lines.lastIndex)
                out[it] = Helper(it, requires, lines.joinToString("\n"), late)
            }
            body.setLength(0)
        }
        for (line in raw.lineSequence()) {
            val m = HEAD.matchEntire(line.trim())
            if (m != null) {
                flush()
                name = m.groupValues[1]
                late = m.groupValues[2].isNotEmpty()
                requires = m.groupValues[4].split(',').map { it.trim() }.filter { it.isNotEmpty() }
            } else if (name != null) body.append(line).append('\n')
        }
        flush()
        out
    }

    private val HEAD = Regex("-- @helper (\\w+)( late)?( requires ([\\w, ]+))?")

    /** Все функции в порядке зависимостей (нужные другим стоят раньше): так их можно создавать подряд. */
    val names: Set<String> by lazy {
        val order = LinkedHashSet<String>()
        fun add(n: String) { if (n in order) return; helpers[n]!!.requires.forEach { add(it) }; order += n }
        helpers.keys.forEach { add(it) }
        order
    }

    /** Исходный текст одной функции (без обёртки `SET TERM`). */
    fun source(name: String): String = (helpers[name] ?: error("Нет хранимой функции $name")).text

    /**
     * Хранимые функции, которым нужна встроенная функция с именем UDF (`RFUNC_ROUND`, `RFUNC_POWER`): пока UDF объявлена, имя в теле привязалось бы к ней
     * и не дало бы её удалить, поэтому создаются после `DROP` своей UDF ([ddlLate]), а не вместе с остальными ([ddlAll]).
     */
    fun late(names: Collection<String>): Set<String> = names.filterTo(LinkedHashSet()) { helpers[it]?.late == true }

    /**
     * UDF, которые должны быть уже удалены, чтобы создать хранимые функции [names] (с теми, что им нужны): по «поздним» функциям цепочки
     * (`RFUNC_SOFTROUND` → `RFUNC_ROUND`, `RFUNC_POWER`) это имена `ROUND` и `POWER`; собственная UDF в этот набор тоже входит, её убирает вызывающий.
     */
    fun lateUdfs(names: Collection<String>): Set<String> {
        val seen = LinkedHashSet<String>()
        fun add(n: String) { if (!seen.add(n)) return; helpers[n]?.requires?.forEach { add(it) } }
        names.forEach { add(it) }
        return seen.filter { helpers[it]?.late == true }.mapTo(LinkedHashSet()) { it.removePrefix("RFUNC_") }
    }

    private fun order(names: Collection<String>, late: Boolean): List<String> {
        val order = LinkedHashSet<String>()
        fun add(n: String) {
            val h = helpers[n] ?: error("Нет хранимой функции $n")
            h.requires.forEach { add(it) }
            order += n
        }
        names.forEach { add(it) }
        return order.filter { (helpers[it]!!.late) == late }
    }

    /** Скрипт создания [names] и всего, что им нужно, в порядке зависимостей (каждая функция один раз), без «поздних» ([late]). */
    fun ddlAll(names: Collection<String>): String = order(names, false).joinToString("") { Ddl.wrapTerm(source(it)) }

    /** Скрипт создания «поздних» функций из [names] (после `DROP` своей UDF). */
    fun ddlLate(names: Collection<String>): String = order(names, true).joinToString("") { Ddl.wrapTerm(source(it)) }

    fun ddl(name: String): String = ddlAll(listOf(name))
}
