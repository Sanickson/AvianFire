package avianfire

/** Что можно сделать с внешней функцией при массовом отказе от UDF (строка таблицы мастера). */
enum class UdfStatus {
    /** Нигде не используется: хватит `DROP`. */
    UNUSED,

    /** Есть наша замена, применимая на этой версии сервера. */
    AUTO,

    /** Выбрана альтернатива нашего правила (выражение вместо вызова `RFUNC_*`). */
    ALTERNATIVE,

    /** Задана замена пользователя. */
    CUSTOM,

    /** Функция используется, а замены нет (не rfunc, ручная, правила нет): нужна своя замена. */
    NEEDS_REPLACEMENT,

    /** Наша замена требует более новой версии сервера. */
    NEEDS_SERVER,
}

/** Объект с PSQL, в тексте которого найдены вызовы функции: [calls] обычных, [inStrings] внутри текстовых литералов (`EXECUTE STATEMENT`). */
class UdfUsage(val kind: Kind, val typeCode: Int, val name: String, val calls: Int, val inStrings: Int, val snippets: List<String> = emptyList(), val hasExecuteStatement: Boolean = true)

/** Строка анализа: функция, решение о замене и где она используется. */
class UdfRow(
    val decision: UdfRetirement.Decision,
    /** Процедуры, триггеры и PSQL-функции, где вызов найден в тексте. */
    val usages: List<UdfUsage>,
    /** Зависимые объекты, которые автоматически не переписываются: представления, вычисляемые поля, CHECK, индексы по выражению, пакеты. */
    val others: List<DependencyInfo>,
    /** Объекты с PSQL, которые сервер считает зависимыми, а вызова в тексте не нашлось: нужен ручной разбор. */
    val unconfirmed: List<DependencyInfo>,
    /** Почему сохранённый шаблон не применён (он больше не подходит функции), иначе null. */
    val templateError: String? = null,
    /** Пояснения автозамены (ключ `udf.note.*` → число вызовов), где её поведение отличается от UDF или требует проверки. */
    val attention: Map<String, Int> = emptyMap(),
    /** В объектах есть вызовы, которые на этой версии сервера автоматически не переводятся ([RfuncRules.LEGACY_BLOCKING]): нужен сервер новее. */
    val forcedNewer: Boolean = false,
) {
    /** Автозамена применима, но у части вызовов поведение может отличаться по причине вне [RfuncRules.MINOR_NOTES]: стоит посмотреть до запуска скрипта. */
    val needsAttention: Boolean get() = replaceable && attention.keys.any { it !in RfuncRules.MINOR_NOTES }

    /** Есть только пояснения из [RfuncRules.MINOR_NOTES]: автозамена обычная, вероятность проблем низкая. */
    val hasNuances: Boolean get() = replaceable && !needsAttention && attention.isNotEmpty()

    private val replaceable: Boolean get() = status == UdfStatus.AUTO || status == UdfStatus.ALTERNATIVE || status == UdfStatus.CUSTOM

    /** Пояснения, по которым нужна проверка, и пояснения-нюансы по отдельности. */
    val serious: Map<String, Int> get() = attention.filterKeys { it !in RfuncRules.MINOR_NOTES }
    val nuances: Map<String, Int> get() = attention.filterKeys { it in RfuncRules.MINOR_NOTES }

    val name: String get() = decision.udf.name.trim()
    val module: String get() = decision.udf.module
    val calls: Int get() = usages.sumOf { it.calls }
    val callsInStrings: Int get() = usages.sumOf { it.inStrings }

    /** Объекты, где имя функции с вызовом встретилось внутри строки (обычно текст `EXECUTE STATEMENT`): такой вызов автоматически не переводится. */
    val esUsages: List<UdfUsage> get() = usages.filter { it.inStrings > 0 }

    /**
     * Пользователь проверил эти места (переделал или они не страшны) и разрешил включить функцию в скрипт: вызовы в строках остаются как есть,
     * остальное переводится, `DROP` не комментируется. Пока не подтверждено, функцию с такими местами отметить нельзя.
     */
    var esConfirmed: Boolean = false

    /** Функция встречается только внутри строк (возможно `EXECUTE STATEMENT`): ни прямых вызовов в коде, ни других зависимых объектов, заменять нечего. */
    val onlyInStrings: Boolean get() = usages.isNotEmpty() && usages.all { it.calls == 0 } && others.isEmpty() && unconfirmed.isEmpty()

    /** Только в строках и это подтверждено: заменять нечего, достаточно удалить функцию (вызовы в строках остаются как есть). */
    val dropOnly: Boolean get() = onlyInStrings && esConfirmed

    /** Имя перекрыто синтаксисом встроенной функции ([UdfAnalyzer.SHADOWED]): вызовы в тексте относятся ко встроенной, UDF из SQL недоступна. */
    val shadowed: Boolean get() = name.uppercase() in UdfAnalyzer.SHADOWED

    /** Сколько объектов затронет отказ (с ручной правкой тоже). */
    val objectCount: Int get() = usages.size + others.size + unconfirmed.size

    /** После автоматической замены останутся объекты или вызовы, которые придётся править вручную: `DROP` в общем скрипте не пойдёт. */
    val blocksDrop: Boolean get() = others.isNotEmpty() || unconfirmed.isNotEmpty() || callsInStrings > 0

    /** Подтверждённая замена это альтернатива нашего правила (в том виде, как её показывает вкладка, с правилами подготовки или без них). */
    private val chosenAlternative: Boolean
        get() {
            val chosen = decision.custom?.trim() ?: return false
            val alt = decision.rule?.alternative?.template?.trim() ?: return false
            return chosen == alt || chosen == UdfTemplate.withPreparation(alt).trim()
        }

    /**
     * Цвет состояния функции в таблице (приоритет сверху вниз): зелёный не используется, красный нет замены, оранжевый возможно используется в
     * `EXECUTE STATEMENT` (пока не подтверждено), жёлтый имя совпадает со встроенной функцией (удалять раньше остальных), серый всё остальное.
     * Состояние меняется по мере работы: своя замена, подтверждение, отказ вручную от зависимых объектов (после «Анализа заново»).
     */
    val light: UdfLight
        get() = when {
            status == UdfStatus.UNUSED || dropOnly -> UdfLight.UNUSED
            // только в строках и не подтверждено: замены не нужно, нужна проверка (даже если замены и нет)
            onlyInStrings -> UdfLight.CHECK
            !replacementReady -> UdfLight.NO_REPLACEMENT
            esUsages.isNotEmpty() && !esConfirmed -> UdfLight.CHECK
            baseStage == 1 -> UdfLight.SHADOW
            else -> UdfLight.REST
        }

    /**
     * Этап отказа: 0 не используется (просто удаляется), 1 имя совпадает со встроенной функцией (удаляется раньше остальных: пока UDF объявлена,
     * она перекрывает встроенную, а хранимым функциям нужны встроенные `round` и `power`), 2 остальные. Номер в таблице считает [UdfAnalysis.stageNumber].
     */
    val baseStage: Int
        get() = when {
            objectCount == 0 -> 0
            name.lowercase() in FirebirdSyntax.functions -> 1
            else -> 2
        }

    /**
     * UDF, которые должны быть удалены раньше (в предыдущем этапе или в этом же скрипте): хранимая функция замены создаётся, только когда
     * встроенные `round`/`power` не перекрыты (`SOFTROUND` → `ROUND`, `POWER`).
     */
    val needsDroppedFirst: Set<String>
        get() {
            val helpers = decision.rule?.helpers?.takeIf { it.isNotEmpty() && decision.custom == null } ?: return emptySet()
            return RfuncHelpers.lateUdfs(helpers) - name.uppercase()
        }

    val status: UdfStatus
        get() = when {
            objectCount == 0 -> UdfStatus.UNUSED
            forcedNewer && decision.custom == null -> UdfStatus.NEEDS_SERVER
            decision.verdict == RetireVerdict.READY -> if (decision.custom == null) UdfStatus.AUTO else if (chosenAlternative) UdfStatus.ALTERNATIVE else UdfStatus.CUSTOM
            decision.verdict == RetireVerdict.NEEDS_NEWER_SERVER -> UdfStatus.NEEDS_SERVER
            else -> UdfStatus.NEEDS_REPLACEMENT
        }

    /** Можно ли отметить строку для отказа: замена есть либо функцию достаточно удалить. */
    val selectable: Boolean get() = replacementReady && (esUsages.isEmpty() || esConfirmed)

    /** Замена есть либо функцию достаточно удалить (не считая подтверждения мест в строках). */
    val replacementReady: Boolean get() = onlyInStrings || status == UdfStatus.UNUSED || status == UdfStatus.AUTO || status == UdfStatus.ALTERNATIVE || status == UdfStatus.CUSTOM
}

/** Состояние функции в таблице мастера (порядок это приоритет и порядок сортировки). */
enum class UdfLight { UNUSED, NO_REPLACEMENT, CHECK, SHADOW, REST }

class UdfAnalysis(val rows: List<UdfRow>, val serverVersion: FbVersion, val objectsScanned: Int, val millis: Long) {
    /** Функции в порядке состояний, внутри состояния по имени. */
    fun sortedRows(): List<UdfRow> = rows.sortedWith(compareBy({ it.light }, { it.name }))
}

/**
 * Анализ всех внешних функций базы одним проходом: тексты всех процедур, триггеров и функций читаются один раз и просматриваются на вызовы
 * всех UDF сразу ([UdfRewriter.scan], тот же разбор, что у переписывания), а `RDB$DEPENDENCIES` добавляет то, чего в тексте PSQL нет
 * (представления, вычисляемые поля, CHECK, индексы по выражению).
 */
object UdfAnalyzer {
    private val EXECUTE_STATEMENT = Regex("execute\\s+statement", RegexOption.IGNORE_CASE)

    private val psqlTypes = setOf(2, 5, 15)

    /**
     * Имена, которые Firebird разбирает как встроенную функцию со своим синтаксисом, и UDF с таким именем вызвать нельзя (`IIF(условие, а, б)`:
     * в `RDB$DEPENDENCIES` объекты с этим вызовом на UDF не записываются). Вызовы таких имён в тексте не считаются обращением к UDF,
     * иначе встроенная `IIF` в сотне процедур выглядела бы использованием внешней функции.
     */
    val SHADOWED = setOf("IIF")

    private fun kindOf(typeCode: Int): Kind = when (typeCode) {
        2 -> Kind.TRIGGERS
        5 -> Kind.PROCEDURES
        15 -> Kind.INTERNAL_FUNCTIONS
        else -> Kind.PACKAGES
    }

    /**
     * Читает базу и собирает анализ. [templates] это свои замены базы (имя UDF → шаблон). [check] вызывается между порциями работы и может
     * бросить исключение, чтобы прервать анализ.
     */
    fun analyze(m: Metadata, serverVersion: FbVersion, templates: Map<String, String> = emptyMap(), check: () -> Unit = {}): UdfAnalysis {
        val started = System.nanoTime()
        val udfs = m.udfs(null)
        if (udfs.isEmpty()) return UdfAnalysis(emptyList(), serverVersion, 0, 0)
        check()
        val sources = m.routineSources(check)
        check()
        val deps = m.udfDependents(udfs.map { it.name })
        return assemble(udfs, sources, deps, serverVersion, templates, check).let { UdfAnalysis(it.rows, serverVersion, it.objectsScanned, (System.nanoTime() - started) / 1_000_000) }
    }

    /** Без обращения к базе: из прочитанного строит строки таблицы. */
    fun assemble(
        udfs: List<UdfInfo>,
        sources: List<Metadata.SourceRow>,
        deps: Map<String, List<DependencyInfo>>,
        serverVersion: FbVersion,
        templates: Map<String, String> = emptyMap(),
        check: () -> Unit = {},
    ): UdfAnalysis {
        val names = udfs.mapTo(LinkedHashSet()) { it.name.trim().uppercase() } - SHADOWED
        val scanner = UdfRewriter(emptyMap(), serverVersion)
        // решения о замене нужны до просмотра текстов: по ним строится переписыватель, который находит вызовы с отличиями
        val errors = HashMap<String, String>()
        val decisions = udfs.associate { udf ->
            val key = udf.name.trim().uppercase()
            key to try {
                UdfRetirement.decide(udf, serverVersion, templates[udf.name.trim()] ?: templates[key])
            } catch (e: IllegalArgumentException) {
                errors[key] = e.message.orEmpty()
                UdfRetirement.decide(udf, serverVersion, null)
            }
        }
        val customRules = decisions.mapNotNull { (k, d) -> d.customRule?.let { k to it } }.toMap()
        val noter = UdfRewriter(RfuncRules.rules + customRules, serverVersion)
        val attention = HashMap<String, MutableMap<String, Int>>()
        val legacy = HashSet<String>()
        val usages = HashMap<String, MutableList<UdfUsage>>()
        val packageHits = HashMap<String, MutableList<DependencyInfo>>()
        val disabled = HashSet<Pair<Int, String>>()
        sources.forEachIndexed { i, s ->
            if (i % 64 == 0) check()
            if (DisabledObjects.isDisabled(s.text)) { disabled += s.typeCode to s.name; return@forEachIndexed }
            val found = scanner.scan(s.text, names)
            if (found.isEmpty) return@forEachIndexed
            if (s.typeCode != 19 && found.calls.isNotEmpty()) {
                val rewritten = try { noter.rewrite(s.text, found.calls.keys) } catch (_: RuntimeException) { null }
                rewritten?.noteHits?.forEach { h ->
                    if (h.key !in RfuncRules.SILENT_NOTES) attention.getOrPut(h.function.uppercase()) { LinkedHashMap() }.merge(h.key, 1, Int::plus)
                    if (h.key in RfuncRules.LEGACY_BLOCKING) legacy += h.function.uppercase()
                }
            }
            for (udf in found.calls.keys + found.inStrings.keys) {
                if (s.typeCode == 19) packageHits.getOrPut(udf) { ArrayList() } += DependencyInfo(s.name, 19, null)
                else usages.getOrPut(udf) { ArrayList() } += UdfUsage(kindOf(s.typeCode), s.typeCode, s.name, found.calls[udf] ?: 0, found.inStrings[udf] ?: 0, found.snippets[udf].orEmpty(), EXECUTE_STATEMENT.containsMatchIn(s.text))
            }
        }
        val rows = udfs.sortedBy { it.name.trim() }.map { udf ->
            val key = udf.name.trim().uppercase()
            val found = usages[key].orEmpty().sortedWith(compareBy({ it.typeCode }, { it.name }))
            val scanned = found.mapTo(HashSet()) { it.typeCode to it.name }
            val (psql, other) = deps[udf.name.trim()].orEmpty().partition { it.typeCode in psqlTypes }
            val others = (other + packageHits[key].orEmpty()).distinctBy { it.name to (if (it.typeCode == 18) 19 else it.typeCode) }
                .sortedWith(compareBy({ it.typeCode }, { it.name }))
            val unconfirmed = psql.distinctBy { it.typeCode to it.name }
                .filter { (it.typeCode to it.name) !in scanned && (it.typeCode to it.name) !in disabled }
                .sortedWith(compareBy({ it.typeCode }, { it.name }))
            val decision = decisions.getValue(key)
            val error = errors[key]
            UdfRow(decision, found, others, unconfirmed, error, attention[key].orEmpty(), key in legacy)
        }
        return UdfAnalysis(rows, serverVersion, sources.size, 0)
    }
}
