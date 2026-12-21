package avianfire

class TableDef(val columns: List<ColumnInfo>, val constraints: List<ConstraintInfo>, val indices: List<IndexInfo>, val relationType: Int)

class ViewDef(val columns: List<ColumnInfo>, val source: String)

/** Структура базы для сравнения. */
class SchemaSnapshot(
    val domains: Map<String, DomainInfo>,
    val generators: Set<String>,
    val exceptions: Map<String, ExceptionInfo>,
    val tables: Map<String, TableDef>,
    val views: Map<String, ViewDef>,
    val procedures: Map<String, RoutineInfo>,
    val functions: Map<String, RoutineInfo>,
    val triggers: Map<String, TriggerInfo>,
    val udfs: Map<String, UdfInfo> = emptyMap(),
    val packages: Map<String, PackageInfo> = emptyMap(),
    /** Пользовательские роли (без системных). */
    val roles: Map<String, RoleInfo> = emptyMap(),
    /** Описания объектов: цель `COMMENT ON` (`TABLE T`, `COLUMN T.C`…) и текст. */
    val descriptions: Map<String, String> = emptyMap(),
    val grants: List<Metadata.GrantFull> = emptyList(),
    /** Версия сервера базы: от неё зависит, какой SQL можно писать в скрипт для этой базы. */
    val version: FbVersion = FbVersion.LATEST,
) {
    fun copy(
        functions: Map<String, RoutineInfo> = this.functions, packages: Map<String, PackageInfo> = this.packages, version: FbVersion = this.version,
    ) = SchemaSnapshot(domains, generators, exceptions, tables, views, procedures, functions, triggers, udfs, packages, roles, descriptions, grants, version)

    companion object {
        /** Читает схему; [progress] получает текст прогресса, [cancelled] true прерывает чтение (`CancellationException`). */
        fun load(m: Metadata, data: List<CategoryData>, progress: (String) -> Unit = {}, cancelled: () -> Boolean = { false }): SchemaSnapshot {
            fun names(kind: Kind) = data.firstOrNull { it.kind == kind }?.names ?: emptyList()
            fun check() { if (cancelled()) throw java.util.concurrent.CancellationException() }
            progress(t("kind.domains")); check()
            val domains = names(Kind.DOMAINS).mapNotNull { n -> m.domain(n)?.let { n to it } }.toMap()
            val exceptions = names(Kind.EXCEPTIONS).mapNotNull { n -> m.exception(n)?.let { n to it } }.toMap()
            val tableNames = names(Kind.TABLES)
            val tables = LinkedHashMap<String, TableDef>()
            tableNames.forEachIndexed { i, n ->
                check()
                progress("${t("kind.tables")}: ${i + 1}/${tableNames.size}")
                tables[n] = TableDef(m.columns(n), m.constraints(n), m.indices(n).filter { it.constraintName == null }, m.relationType(n))
            }
            check()
            val viewNames = names(Kind.VIEWS)
            val views = viewNames.associateWith { ViewDef(m.columns(it), m.viewSource(it).orEmpty()) }
            val procNames = names(Kind.PROCEDURES)
            val procs = LinkedHashMap<String, RoutineInfo>()
            procNames.forEachIndexed { i, n -> check(); progress("${t("kind.procedures")}: ${i + 1}/${procNames.size}"); m.procedure(n)?.let { procs[n] = it } }
            val funcs = names(Kind.INTERNAL_FUNCTIONS).mapNotNull { n -> check(); m.function(n)?.let { n to it } }.toMap()
            val triggerNames = names(Kind.TRIGGERS)
            val triggers = LinkedHashMap<String, TriggerInfo>()
            triggerNames.forEachIndexed { i, n -> check(); progress("${t("kind.triggers")}: ${i + 1}/${triggerNames.size}"); m.trigger(n)?.let { triggers[n] = it } }
            check(); progress(t("kind.functions"))
            val udfs = m.udfs(null).associateBy { it.name }
            val packages = names(Kind.PACKAGES).filter { !it.startsWith("RDB$") }.mapNotNull { n -> m.pkg(n)?.let { n to it } }.toMap()
            val roles = m.roles().filter { !it.system }.associateBy { it.name }
            check(); progress(t("compare.descriptions"))
            val descriptions = m.descriptions()
            val grants = m.grantsFull()
            return SchemaSnapshot(domains, names(Kind.GENERATORS).toSet(), exceptions, tables, views, procs, funcs, triggers, udfs, packages, roles, descriptions, grants, m.serverVersion)
        }
    }
}

/** Что делает изменение с объектом. */
enum class DiffAction { CREATE, ALTER, DROP }

/**
 * Одно изменение схемы: [sql] приводит объект [name] вида [kind] в целевой базе к виду эталона. [phase] задаёт порядок в итоговом
 * скрипте (сначала удаления и заглушки, потом создание и изменение), [destructive] помечает удаляющие изменения (удаление объектов, полей, ограничений и
 * индексов): они показываются отдельной группой «Удалить» (как и всё остальное, по умолчанию отмечены).
 */
class DiffItem(
    val action: DiffAction, val kind: Kind, val name: String, val phase: Int, val sql: String,
    val destructive: Boolean = false, val seq: Int = 0,
) {
    /** Группа в дереве различий: всё удаляющее показывается в «Удалить». */
    val group: DiffAction get() = if (destructive) DiffAction.DROP else action
}

/** Чьи права сравнивать: пользователей (и PUBLIC), ролей, объектов базы (процедуры, триггеры и представления как получатели). */
enum class PrivScope { USERS, ROLES, OBJECTS }

/**
 * Что сравнивать: виды объектов, виды ограничений, описания и права. [grantor] это пользователь, под которым выполняется скрипт
 * (в `REVOKE` указывается `GRANTED BY`, если право выдал кто-то другой).
 */
class CompareOptions(
    val kinds: Set<Kind> = DEFAULT_KINDS,
    val constraints: Set<ConstraintType> = ConstraintType.entries.toSet(),
    val descriptions: Boolean = true,
    val privileges: Set<PrivScope> = PrivScope.entries.toSet(),
    val grantor: String = "SYSDBA",
) {
    companion object {
        /** Виды, которые умеет сравнивать [SchemaCompare]; индексы (`Kind.INDEXES`) это индексы таблиц вне ограничений, `Kind.FUNCTIONS` это UDF. */
        val DEFAULT_KINDS = setOf(
            Kind.DOMAINS, Kind.GENERATORS, Kind.EXCEPTIONS, Kind.TABLES, Kind.VIEWS, Kind.PROCEDURES, Kind.INTERNAL_FUNCTIONS, Kind.TRIGGERS, Kind.INDEXES,
            Kind.FUNCTIONS, Kind.PACKAGES, Kind.ROLES,
        )
    }
}

/** Сравнение схем: изменения, которые приводят [other] к виду [master]. */
object SchemaCompare {
    private fun norm(s: String) = s.replace(Regex("\\s+"), " ").trim()

    /** Текст CHECK хранится как набран: пробелы, переносы и регистр вне литералов и кавычек на смысл не влияют. */
    internal fun normSql(s: String): String {
        val out = StringBuilder()
        var i = 0
        var pendingSpace = false
        fun punct(c: Char) = c in "(),<>=!+-*/|;"
        while (i < s.length) {
            val c = s[i]
            if (c == '\'' || c == '"') {
                var j = i + 1
                while (j < s.length) { if (s[j] == c) { if (j + 1 < s.length && s[j + 1] == c) j++ else break }; j++ }
                val end = minOf(j + 1, s.length)
                if (pendingSpace && out.isNotEmpty() && !punct(out.last())) out.append(' ')
                pendingSpace = false
                out.append(s, i, end); i = end; continue
            }
            if (c.isWhitespace()) { pendingSpace = true; i++; continue }
            if (pendingSpace && out.isNotEmpty() && !punct(out.last()) && !punct(c)) out.append(' ')
            pendingSpace = false
            out.append(c.uppercaseChar()); i++
        }
        return out.toString()
    }

    private fun constraintKey(c: ConstraintInfo) = if (c.name.startsWith("INTEG_") || c.name.startsWith("RDB\$")) Ddl.constraintDef(c) else c.name

    /** Заголовки разделов итогового скрипта по фазам. */
    private val phaseTitles = mapOf(
        1 to "Stubs of procedures, functions and triggers to drop", 2 to "Stubs of changed procedures, functions and triggers (current signature)",
        3 to "Drop procedures and functions", 4 to "Drop packages and UDFs", 5 to "Drop triggers", 6 to "Drop views and foreign keys",
        7 to "Drop constraints and indices", 8 to "Drop columns", 9 to "Drop tables",
        10 to "Domains", 12 to "Roles", 15 to "UDFs", 20 to "Generators", 30 to "Exceptions", 40 to "New tables", 60 to "Changed tables",
        61 to "Primary and unique keys", 62 to "Indices", 63 to "Foreign keys",
        64 to "Stubs of new procedures and functions", 65 to "New signatures of changed procedures and functions",
        70 to "Views", 75 to "Packages", 80 to "Procedures and functions",
        90 to "Check constraints", 100 to "Triggers",
        105 to "Privileges", 106 to "Descriptions", 107 to "Extra privileges",
        165 to "Extra roles", 170 to "Extra domains",
    )

    /** Скрипт, который приводит [other] к виду [master]; удаляющие операторы при [dropExtra] false остаются в комментариях. */
    fun script(master: SchemaSnapshot, other: SchemaSnapshot, masterName: String, otherName: String, dropExtra: Boolean): String =
        assemble(diff(master, other), masterName, otherName, commentDestructive = !dropExtra)

    /** Итоговый скрипт из выбранных изменений в порядке зависимостей. */
    fun assemble(items: List<DiffItem>, masterName: String, otherName: String, commentDestructive: Boolean): String {
        val sb = StringBuilder()
        sb.append("/* AvianFire schema comparison. Reference: $masterName. This script updates: $otherName. */\n")
        sb.append("/* Not compared: users, character sets, generator values. */\n")
        var phase = -1
        for (item in items.sortedWith(compareBy({ it.phase }, { it.seq }))) {
            if (item.phase != phase) { phase = item.phase; sb.append("\n/* ").append(phaseTitles[phase] ?: "").append(" */\n") }
            if (item.destructive && commentDestructive) sb.append(item.sql.lines().filter { it.isNotBlank() }.joinToString("\n") { "-- $it" }).append("\n")
            else sb.append(item.sql)
        }
        if (sb.lines().none { it.isNotBlank() && !it.startsWith("/*") }) sb.append("\n/* No differences found among the compared objects. */\n")
        return sb.toString()
    }

    /** Определение объекта в [snapshot] (для показа «как сейчас в целевой базе»); пусто, если такого объекта нет. */
    fun definition(snapshot: SchemaSnapshot, kind: Kind, name: String): String = when (kind) {
        Kind.DOMAINS -> snapshot.domains[name]?.let { Ddl.domain(it) }
        Kind.GENERATORS -> if (name in snapshot.generators) Ddl.generator(name) else null
        Kind.EXCEPTIONS -> snapshot.exceptions[name]?.let { Ddl.exception(it) }
        Kind.TABLES -> snapshot.tables[name]?.let { d ->
            buildString {
                append(Ddl.createTable(name, d.columns, d.constraints.filter { it.type == ConstraintType.PRIMARY || it.type == ConstraintType.UNIQUE }, d.relationType))
                d.constraints.filter { it.type == ConstraintType.FOREIGN || it.type == ConstraintType.CHECK }.forEach { append(Ddl.addConstraint(name, it)) }
                d.indices.forEach { append(Ddl.createIndex(it)) }
            }
        }
        Kind.VIEWS -> snapshot.views[name]?.let { Ddl.view(name, it.columns, it.source) }
        Kind.PROCEDURES -> snapshot.procedures[name]?.let { Ddl.routine(it) }
        Kind.INTERNAL_FUNCTIONS -> snapshot.functions[name]?.let { Ddl.routine(it) }
        Kind.TRIGGERS -> snapshot.triggers[name]?.let { Ddl.trigger(it) }
        Kind.FUNCTIONS -> snapshot.udfs[name]?.let { Ddl.udf(it) }
        Kind.PACKAGES -> snapshot.packages[name]?.let { p ->
            Ddl.wrapTerm("CREATE OR ALTER PACKAGE ${quoteIdentifier(name)}\n${Extractor.asClause(p.header)}") +
                (p.body?.let { Ddl.wrapTerm("RECREATE PACKAGE BODY ${quoteIdentifier(name)}\n${Extractor.asClause(it)}") } ?: "")
        }
        Kind.ROLES -> snapshot.roles[name]?.let { "CREATE ROLE ${quoteIdentifier(name)};\n" + grantsText(snapshot, 13, name) }
        Kind.USERS -> grantsText(snapshot, 8, name)
        else -> null
    }.orEmpty()

    /** Права и роли получателя в [snapshot] скриптом GRANT (для показа «как сейчас в целевой базе»). */
    private fun grantsText(snapshot: SchemaSnapshot, type: Int, name: String): String {
        val rows = snapshot.grants.filter { it.grantee == name && it.granteeType == type }
        val who = if (type == 13) Principal(name, PrincipalType.ROLE) else if (name == "PUBLIC") Principal.PUBLIC else Principal(name, PrincipalType.USER)
        return SecurityScripts.fullScript(
            who,
            rows.filter { it.privilege == "M" }.map { MemberRow(it.objectName, 13, it.option == 2, it.grantor) },
            rows.filter { it.privilege != "M" }.map { PrivRow(it.objectType, it.objectName, it.privilege, it.option, it.field, it.grantor) },
        )
    }

    /** Заглушка процедуры или функции: та же сигнатура, пустое тело (у выборочных процедур `suspend`, у функций `return null`). */
    private fun stubSql(r: RoutineInfo): String = Ddl.wrapTerm(
        Ddl.routineHeader(r.kind, r.name, r.inputs.map(::stubParam), r.outputs.map(::stubParam), if (r.kind == RoutineKind.FUNCTION) r.returns?.let(::stubParam) else null) + "\nbegin\n" +
            (if (r.kind == RoutineKind.FUNCTION) "  return null;\n" else if (r.outputs.isNotEmpty()) "  suspend;\n" else "") + "end",
    )

    /**
     * Параметр заглушки: тип в чистом виде (`INTEGER`, `VARCHAR(10)` …), без `TYPE OF COLUMN`, `TYPE OF` и имени домена. Заглушки ставятся,
     * чтобы процедура не держала поле, домен или таблицу, которые меняются или удаляются; настоящий текст потом вернёт исходные типы.
     */
    private fun stubParam(p: ParamInfo): ParamInfo {
        val real = p.realType ?: return p
        if (real == p.typeText) return p
        return ParamInfo(p.name, real, p.notNull, p.defaultSource, p.description, p.rawName, p.input, p.realType)
    }

    /**
     * Блок, который падает с понятным текстом, если NOT NULL нельзя будет применить: у нового поля без значения по умолчанию в таблице есть строки
     * ([nullsOnly] false), у существующего поля есть строки с NULL ([nullsOnly] true). Без него сервер ругнулся бы только на коммите.
     */
    private fun notNullGuard(table: String, column: String, nullsOnly: Boolean): String {
        val t = quoteIdentifier(table)
        val c = quoteIdentifier(column)
        val message = (if (nullsOnly) "Cannot set NOT NULL on $t.$c: there are rows with NULL. Fill them first" else
            "Cannot add NOT NULL column $c to $t: the table has rows. Add a DEFAULT or fill the column first").replace("'", "''")
        val where = if (nullsOnly) " WHERE $c IS NULL" else ""
        return Ddl.wrapTerm("EXECUTE BLOCK AS\nDECLARE i INTEGER;\nBEGIN\n  IF (EXISTS(SELECT 1 FROM $t$where)) THEN i = CAST('$message' AS INTEGER);\nEND")
    }

    /** Заглушка триггера: тот же заголовок, пустое тело. */
    private fun stubTriggerSql(t: TriggerInfo): String = Ddl.wrapTerm(Ddl.triggerHeader(t) + "\nAS\nbegin\nend")

    private fun signature(r: RoutineInfo) = norm(Ddl.routineHeader(r.kind, r.name, r.inputs, r.outputs, if (r.kind == RoutineKind.FUNCTION) r.returns else null))

    /** Фаза создания ограничения: ключи и индексы до тел процедур (PLAN в них ссылается на индексы), CHECK после всего. */
    private fun constraintPhase(type: ConstraintType) = when (type) {
        ConstraintType.PRIMARY, ConstraintType.UNIQUE -> 61
        ConstraintType.FOREIGN -> 63
        ConstraintType.CHECK -> 90
    }

    /**
     * Добавление ограничения. Если у таблицы есть отдельный индекс с именем этого ограничения (так бывает, когда индекс ключа получил
     * имя `RDB$FOREIGNn`), индексу ключа даётся другое имя: иначе сервер ответит «Index already exists».
     */
    private fun addConstraintSql(table: String, c: ConstraintInfo, indices: List<IndexInfo>): String {
        val clash = (c.type == ConstraintType.FOREIGN || c.type == ConstraintType.UNIQUE) && indices.any { it.name == c.name }
        return if (!clash) Ddl.addConstraint(table, c) else "ALTER TABLE ${quoteIdentifier(table)} ADD ${Ddl.constraintDef(c)} USING INDEX ${quoteIdentifier(c.name + "_C")};\n"
    }

    /**
     * Что из SQL эталона целевая база на Firebird 2.5 не выполнит (типы и синтаксис версий 3.0 и новее); по тексту выражения.
     * Такие операторы остаются в скрипте, но с предупреждением над ними.
     */
    private val newerSyntax = listOf(
        Regex("\\bBOOLEAN\\b") to "BOOLEAN", Regex("\\bINT128\\b") to "INT128", Regex("\\bDECFLOAT\\b") to "DECFLOAT",
        Regex("WITH TIME ZONE") to "TIME ZONE types", Regex("\\bAS IDENTITY\\b") to "identity columns",
    )

    private fun legacyWarning(sql: String): String? {
        val code = sql.lines().filter { !it.trimStart().startsWith("--") }.joinToString("\n")
        val found = newerSyntax.filter { (re, _) -> re.containsMatchIn(code) }.map { it.second }
        return if (found.isEmpty()) null else "-- WARNING: Firebird 2.5 does not support ${found.joinToString(", ")}: the next statement will fail there\n"
    }

    fun diff(masterIn: SchemaSnapshot, other: SchemaSnapshot, options: CompareOptions = CompareOptions()): List<DiffItem> {
        val items = ArrayList<DiffItem>()
        fun add(action: DiffAction, kind: Kind, name: String, phase: Int, sql: String, destructive: Boolean = false) {
            if (sql.isNotEmpty()) items += DiffItem(action, kind, name, phase, sql, destructive, items.size)
        }
        // Целевая база на Firebird 2.5: в ней нет пакетов и PSQL-функций (они пропускаются с пометкой в скрипте), NOT NULL у поля меняется
        // правкой системной таблицы, а домену он не меняется совсем
        val legacy = other.version < FbVersion.V3_0
        val master = if (legacy && (masterIn.functions.isNotEmpty() || masterIn.packages.isNotEmpty())) masterIn.copy(functions = emptyMap(), packages = emptyMap()) else masterIn
        if (legacy) {
            if (Kind.INTERNAL_FUNCTIONS in options.kinds) masterIn.functions.keys.sorted().forEach { add(DiffAction.CREATE, Kind.INTERNAL_FUNCTIONS, it, 80, "-- Function ${quoteIdentifier(it)} skipped: Firebird 2.5 has no PSQL functions\n") }
            if (Kind.PACKAGES in options.kinds) masterIn.packages.keys.sorted().forEach { add(DiffAction.CREATE, Kind.PACKAGES, it, 75, "-- Package ${quoteIdentifier(it)} skipped: Firebird 2.5 has no packages\n") }
        }
        val kinds = options.kinds
        fun constraintsOf(d: TableDef) = d.constraints.filter { it.type in options.constraints }
        fun indicesOf(d: TableDef) = if (Kind.INDEXES in kinds) d.indices else emptyList()

        // домены
        if (Kind.DOMAINS in kinds) {
            for ((n, d) in master.domains) {
                val o = other.domains[n]
                if (o == null) { add(DiffAction.CREATE, Kind.DOMAINS, n, 10, Ddl.domain(d)); continue }
                val name = quoteIdentifier(n)
                val sb = StringBuilder()
                if (d.typeText != o.typeText) sb.append("ALTER DOMAIN $name TYPE ${d.typeText};\n")
                if (norm(d.defaultSource.orEmpty()) != norm(o.defaultSource.orEmpty())) {
                    if (d.defaultSource == null) sb.append("ALTER DOMAIN $name DROP DEFAULT;\n") else sb.append("ALTER DOMAIN $name SET ${d.defaultSource};\n")
                }
                if (d.notNull != o.notNull) {
                    if (legacy) sb.append("-- manual change needed: ALTER DOMAIN $name ${if (d.notNull) "SET" else "DROP"} NOT NULL (Firebird 2.5 cannot change it)\n")
                    else sb.append("ALTER DOMAIN $name ${if (d.notNull) "SET" else "DROP"} NOT NULL;\n")
                }
                if (norm(d.checkSource.orEmpty()) != norm(o.checkSource.orEmpty())) {
                    if (o.checkSource != null) sb.append("ALTER DOMAIN $name DROP CONSTRAINT;\n")
                    d.checkSource?.let { sb.append("ALTER DOMAIN $name ADD $it;\n") }
                }
                add(DiffAction.ALTER, Kind.DOMAINS, n, 10, sb.toString())
            }
            (other.domains.keys - master.domains.keys).sorted().forEach { add(DiffAction.DROP, Kind.DOMAINS, it, 170, Ddl.drop(Kind.DOMAINS, it), true) }
        }

        // генераторы и исключения
        if (Kind.GENERATORS in kinds) (master.generators - other.generators).sorted().forEach { add(DiffAction.CREATE, Kind.GENERATORS, it, 20, Ddl.generator(it)) }
        if (Kind.EXCEPTIONS in kinds) for ((n, e) in master.exceptions) {
            val o = other.exceptions[n]
            if (o == null) add(DiffAction.CREATE, Kind.EXCEPTIONS, n, 30, Ddl.exception(e))
            else if (LineEnding.unify(o.message) != LineEnding.unify(e.message)) add(DiffAction.ALTER, Kind.EXCEPTIONS, n, 30, "ALTER EXCEPTION ${quoteIdentifier(n)} '${Ddl.comment(e.message)}';\n")
        }

        // новые таблицы
        if (Kind.TABLES in kinds) {
            for (n in (master.tables.keys - other.tables.keys).sorted()) {
                val d = master.tables.getValue(n)
                val own = constraintsOf(d)
                add(DiffAction.CREATE, Kind.TABLES, n, 40, Ddl.createTable(n, d.columns, own.filter { it.type == ConstraintType.PRIMARY || it.type == ConstraintType.UNIQUE }, d.relationType))
                own.filter { it.type == ConstraintType.FOREIGN || it.type == ConstraintType.CHECK }.forEach {
                    add(DiffAction.CREATE, Kind.TABLES, n, constraintPhase(it.type), addConstraintSql(n, it, d.indices))
                }
                indicesOf(d).forEach { add(DiffAction.CREATE, Kind.TABLES, n, 62, Ddl.createIndex(it)) }
            }
        }

        // заглушки новых процедур и функций (настоящие тексты идут позже, когда все таблицы и представления уже есть)
        val newFuncs = if (Kind.INTERNAL_FUNCTIONS in kinds) (master.functions.keys - other.functions.keys).sorted() else emptyList()
        val newProcs = if (Kind.PROCEDURES in kinds) (master.procedures.keys - other.procedures.keys).sorted() else emptyList()
        newFuncs.forEach { add(DiffAction.CREATE, Kind.INTERNAL_FUNCTIONS, it, 64, stubSql(master.functions.getValue(it))) }
        newProcs.forEach { add(DiffAction.CREATE, Kind.PROCEDURES, it, 64, stubSql(master.procedures.getValue(it))) }

        // изменённые процедуры и функции: если у какой-то меняется сигнатура, сначала все изменённые заменяются заглушками с прежней
        // сигнатурой (так освобождаются зависимости друг от друга), потом получают новую сигнатуру, и только затем настоящие тела
        val changedRoutines = ArrayList<Triple<Kind, RoutineInfo, RoutineInfo>>()
        if (Kind.INTERNAL_FUNCTIONS in kinds) for ((n, r) in master.functions) other.functions[n]?.let { if (norm(Ddl.routine(r)) != norm(Ddl.routine(it))) changedRoutines += Triple(Kind.INTERNAL_FUNCTIONS, r, it) }
        if (Kind.PROCEDURES in kinds) for ((n, r) in master.procedures) other.procedures[n]?.let { if (norm(Ddl.routine(r)) != norm(Ddl.routine(it))) changedRoutines += Triple(Kind.PROCEDURES, r, it) }
        // то же, если что-то удаляется из таблиц, представлений или ограничений: измененные тела не должны держать удаляемое
        val dropsStructure = (Kind.TABLES in kinds && (other.tables.keys.any { it !in master.tables } ||
            master.tables.any { (n, d) -> other.tables[n]?.columns?.any { c -> d.columns.none { it.name == c.name } } == true })) ||
            (Kind.VIEWS in kinds && other.views.keys.any { it !in master.views })
        val signaturesChange = changedRoutines.any { signature(it.second) != signature(it.third) }
        if (signaturesChange || dropsStructure) for ((kind, r, o) in changedRoutines) add(DiffAction.ALTER, kind, r.name, 2, stubSql(o))
        if (signaturesChange) for ((kind, r, o) in changedRoutines) if (signature(r) != signature(o)) add(DiffAction.ALTER, kind, r.name, 65, stubSql(r))

        // изменённые таблицы
        val droppedFks = HashSet<Pair<String, String>>()
        if (Kind.TABLES in kinds) {
            for ((n, d) in master.tables) {
                val o = other.tables[n] ?: continue
                val t = quoteIdentifier(n)
                val oc = o.columns.associateBy { it.name }
                val mc = d.columns.associateBy { it.name }
                for (c in d.columns) {
                    val old = oc[c.name]
                    if (old == null) {
                        if (c.ddlNotNull && c.defaultSource == null && c.computedSource == null && c.identity == null) {
                            // NOT NULL без значения по умолчанию на таблице с данными сервер отклонит только на коммите (и откатит весь скрипт).
                            // Поэтому: поле без NOT NULL, коммит (иначе DML не видит новое поле), проверка на NULL (останавливает скрипт на этом
                            // месте, между коммитом и проверкой можно вписать UPDATE) и уже потом NOT NULL
                            val col = quoteIdentifier(c.name)
                            add(DiffAction.ALTER, Kind.TABLES, n, 60,
                                "ALTER TABLE $t ADD ${Ddl.columnDef(c).replaceFirst(" NOT NULL", "")};\nCOMMIT;\n" +
                                "-- Old rows get NULL here: if the check below stops the script, fill them (UPDATE $t SET $col = ...; COMMIT;) and continue\n" +
                                notNullGuard(n, c.name, nullsOnly = true) + FieldScript.nullability(n, c.name, true, other.version))
                        } else add(DiffAction.ALTER, Kind.TABLES, n, 60, "ALTER TABLE $t ADD ${Ddl.columnDef(c)};\n")
                        continue
                    }
                    val col = quoteIdentifier(c.name)
                    if (c.computedSource?.let(LineEnding::unify) != old.computedSource?.let(LineEnding::unify) || c.identity != old.identity) {
                        if (Ddl.columnDef(c) != Ddl.columnDef(old)) add(DiffAction.ALTER, Kind.TABLES, n, 60, "-- manual change needed: ALTER TABLE $t, column $col: ${Ddl.columnDef(c)}\n")
                        continue
                    }
                    if (c.declaredType != old.declaredType) add(DiffAction.ALTER, Kind.TABLES, n, 60, "ALTER TABLE $t ALTER COLUMN $col TYPE ${c.declaredType};\n")
                    if (norm(c.defaultSource.orEmpty()) != norm(old.defaultSource.orEmpty())) {
                        if (c.defaultSource == null) add(DiffAction.ALTER, Kind.TABLES, n, 60, "ALTER TABLE $t ALTER COLUMN $col DROP DEFAULT;\n")
                        else add(DiffAction.ALTER, Kind.TABLES, n, 60, "ALTER TABLE $t ALTER COLUMN $col SET ${c.defaultSource};\n")
                    }
                    if (c.notNull != old.notNull) {
                        val guard = if (legacy && c.notNull) "-- Firebird 2.5: the server does not check data here, make sure $t.$col has no NULL before running the next statement\n" else ""
                        add(DiffAction.ALTER, Kind.TABLES, n, 60, (if (c.notNull) notNullGuard(n, c.name, nullsOnly = true) else "") + guard + FieldScript.nullability(n, c.name, c.notNull, other.version))
                    }
                }
                for (old in o.columns) if (old.name !in mc) add(DiffAction.ALTER, Kind.TABLES, n, 8, "ALTER TABLE $t DROP ${quoteIdentifier(old.name)};\n", true)
                val mcons = constraintsOf(d).associateBy { constraintKey(it) }
                val ocons = constraintsOf(o).associateBy { constraintKey(it) }
                for ((k, c) in mcons) {
                    val old = ocons[k]
                    if (old == null) add(DiffAction.ALTER, Kind.TABLES, n, constraintPhase(c.type), addConstraintSql(n, c, d.indices))
                    else if (normSql(Ddl.constraintDef(c)) != normSql(Ddl.constraintDef(old)) && !c.name.startsWith("INTEG_")) {
                        add(DiffAction.ALTER, Kind.TABLES, n, constraintPhase(c.type), Ddl.dropConstraint(n, old.name) + addConstraintSql(n, c, d.indices))
                    }
                }
                for ((k, old) in ocons) if (k !in mcons && !old.name.startsWith("INTEG_")) {
                    // внешние ключи снимаются после заглушек и удаления процедур и триггеров (их индексы могут быть в PLAN), но раньше ключей, индексов, полей и таблиц: на них могут ссылаться другие таблицы
                    val fk = old.type == ConstraintType.FOREIGN
                    if (fk) droppedFks += n to old.name
                    add(DiffAction.ALTER, Kind.TABLES, n, if (fk) 6 else 7, Ddl.dropConstraint(n, old.name), true)
                }
                val mi = indicesOf(d).associateBy { it.name }
                val oi = indicesOf(o).associateBy { it.name }
                for ((k, i) in mi) {
                    val old = oi[k]
                    if (old == null) add(DiffAction.ALTER, Kind.TABLES, n, 62, Ddl.createIndex(i))
                    else if (Ddl.createIndex(i) != Ddl.createIndex(old)) add(DiffAction.ALTER, Kind.TABLES, n, 62, Ddl.dropIndex(old.name) + Ddl.createIndex(i))
                }
                for ((k, _) in oi) if (k !in mi) add(DiffAction.ALTER, Kind.TABLES, n, 7, Ddl.dropIndex(k), true)
            }
            (other.tables.keys - master.tables.keys).sorted().forEach { add(DiffAction.DROP, Kind.TABLES, it, 9, Ddl.drop(Kind.TABLES, it), true) }
        }
        val extraTables = if (Kind.TABLES in kinds) other.tables.keys - master.tables.keys else emptySet()
        // внешние ключи любых таблиц цели (в том числе безымянные INTEG_n) на удаляемые таблицы снимаются до их удаления, иначе сервер откажет
        for ((tn, td) in other.tables) for (c in td.constraints) {
            if (c.type == ConstraintType.FOREIGN && c.refTable in extraTables && (tn to c.name) !in droppedFks) {
                droppedFks += tn to c.name
                add(DiffAction.ALTER, Kind.TABLES, tn, 6, Ddl.dropConstraint(tn, c.name), true)
            }
        }

        // представления
        if (Kind.VIEWS in kinds) {
            val ordered = Extractor.sortViews(master.views.keys.toList()) { v -> master.views.getValue(v).source.let { src -> master.views.keys.filter { it != v && Regex("\\b${Regex.escape(it)}\\b", RegexOption.IGNORE_CASE).containsMatchIn(src) } } }
            for (n in ordered) {
                val v = master.views.getValue(n)
                val o = other.views[n]
                if (o == null) add(DiffAction.CREATE, Kind.VIEWS, n, 70, Ddl.view(n, v.columns, v.source))
                else if (norm(o.source) != norm(v.source) || o.columns.map { it.name } != v.columns.map { it.name }) add(DiffAction.ALTER, Kind.VIEWS, n, 70, Ddl.view(n, v.columns, v.source))
            }
            (other.views.keys - master.views.keys).sorted().forEach { add(DiffAction.DROP, Kind.VIEWS, it, 6, Ddl.drop(Kind.VIEWS, it), true) }
        }

        // процедуры и функции
        if (Kind.INTERNAL_FUNCTIONS in kinds) {
            for ((n, r) in master.functions) {
                val o = other.functions[n]
                if (o == null) add(DiffAction.CREATE, Kind.INTERNAL_FUNCTIONS, n, 80, Ddl.routine(r))
                else if (norm(Ddl.routine(r)) != norm(Ddl.routine(o))) add(DiffAction.ALTER, Kind.INTERNAL_FUNCTIONS, n, 80, Ddl.routine(r))
            }
        }
        if (Kind.PROCEDURES in kinds) {
            for ((n, r) in master.procedures) {
                val o = other.procedures[n]
                if (o == null) add(DiffAction.CREATE, Kind.PROCEDURES, n, 80, Ddl.routine(r))
                else if (norm(Ddl.routine(r)) != norm(Ddl.routine(o))) add(DiffAction.ALTER, Kind.PROCEDURES, n, 80, Ddl.routine(r))
            }
        }
        val extraRoutines = (if (Kind.PROCEDURES in kinds) (other.procedures.keys - master.procedures.keys).map { Kind.PROCEDURES to it } else emptyList()) +
            (if (Kind.INTERNAL_FUNCTIONS in kinds) (other.functions.keys - master.functions.keys).map { Kind.INTERNAL_FUNCTIONS to it } else emptyList())
        extraRoutines.sortedBy { it.second }.forEach { add(DiffAction.DROP, it.first, it.second, 3, Ddl.drop(it.first, it.second), true) }
        extraRoutines.sortedBy { it.second }.forEach { (kind, name) ->
            val r = if (kind == Kind.PROCEDURES) other.procedures[name] else other.functions[name]
            if (r != null) add(DiffAction.DROP, kind, name, 1, stubSql(r), true)
        }

        // триггеры
        if (Kind.TRIGGERS in kinds) {
            // тела триггеров держат процедуры, функции, поля и индексы (PLAN): перед удалениями лишние и изменяемые триггеры опустошаются
            val routineDrops = extraRoutines.isNotEmpty() || (Kind.FUNCTIONS in kinds && other.udfs.keys.any { it !in master.udfs }) ||
                (Kind.PACKAGES in kinds && other.packages.keys.any { it !in master.packages })
            if (routineDrops) for ((n, tr) in other.triggers) if (n !in master.triggers) {
                // триггер удаляемой таблицы исчезнет вместе с ней, его заглушка относится к таблице
                if (tr.relation in extraTables) add(DiffAction.ALTER, Kind.TABLES, tr.relation!!, 1, stubTriggerSql(tr), true)
                else add(DiffAction.DROP, Kind.TRIGGERS, n, 1, stubTriggerSql(tr), true)
            }
            for ((n, tr) in master.triggers) {
                val o = other.triggers[n]
                if (o == null) add(DiffAction.CREATE, Kind.TRIGGERS, n, 100, Ddl.trigger(tr))
                else if (norm(Ddl.trigger(tr)) != norm(Ddl.trigger(o))) {
                    if (routineDrops || signaturesChange || dropsStructure) add(DiffAction.ALTER, Kind.TRIGGERS, n, 2, stubTriggerSql(o))
                    add(DiffAction.ALTER, Kind.TRIGGERS, n, 100, Ddl.trigger(tr))
                }
            }
            // триггеры лишних таблиц исчезнут вместе с таблицей
            (other.triggers.keys - master.triggers.keys).filter { other.triggers.getValue(it).relation !in extraTables }.sorted()
                .forEach { add(DiffAction.DROP, Kind.TRIGGERS, it, 5, Ddl.drop(Kind.TRIGGERS, it), true) }
        }
        // UDF: у внешней функции нет ALTER, изменение это DROP и повторное DECLARE
        if (Kind.FUNCTIONS in kinds) {
            for ((n, u) in master.udfs) {
                val o = other.udfs[n]
                if (o == null) add(DiffAction.CREATE, Kind.FUNCTIONS, n, 15, Ddl.udf(u))
                else if (Ddl.udf(u) != Ddl.udf(o)) add(DiffAction.ALTER, Kind.FUNCTIONS, n, 15, "DROP EXTERNAL FUNCTION ${quoteIdentifier(n)};\n" + Ddl.udf(u))
            }
            (other.udfs.keys - master.udfs.keys).sorted().forEach { add(DiffAction.DROP, Kind.FUNCTIONS, it, 4, "DROP EXTERNAL FUNCTION ${quoteIdentifier(it)};\n", true) }
        }

        // роли
        if (Kind.ROLES in kinds) {
            (master.roles.keys - other.roles.keys).sorted().forEach { add(DiffAction.CREATE, Kind.ROLES, it, 12, "CREATE ROLE ${quoteIdentifier(it)};\n") }
            (other.roles.keys - master.roles.keys).sorted().forEach { add(DiffAction.DROP, Kind.ROLES, it, 165, Ddl.drop(Kind.ROLES, it), true) }
        }

        // пакеты: заголовок и тело; тело пересоздаётся всякий раз, когда меняется заголовок
        if (Kind.PACKAGES in kinds) {
            for ((n, p) in master.packages) {
                val o = other.packages[n]
                val headerSame = o != null && norm(p.header) == norm(o.header)
                val bodySame = o != null && norm(p.body.orEmpty()) == norm(o.body.orEmpty())
                if (headerSame && bodySame) continue
                val action = if (o == null) DiffAction.CREATE else DiffAction.ALTER
                val q = quoteIdentifier(n)
                if (!headerSame) add(action, Kind.PACKAGES, n, 75, Ddl.wrapTerm("CREATE OR ALTER PACKAGE $q\n${Extractor.asClause(p.header)}"))
                if (p.body != null) add(action, Kind.PACKAGES, n, 75, Ddl.wrapTerm("RECREATE PACKAGE BODY $q\n${Extractor.asClause(p.body)}"))
            }
            (other.packages.keys - master.packages.keys).sorted().forEach { add(DiffAction.DROP, Kind.PACKAGES, it, 4, Ddl.drop(Kind.PACKAGES, it), true) }
        }

        if (options.privileges.isNotEmpty()) privilegeItems(master, other, options, ::add)
        if (options.descriptions) descriptionItems(master, other, options, ::add)
        if (legacy) return items.map { i -> legacyWarning(i.sql)?.let { w -> DiffItem(i.action, i.kind, i.name, i.phase, w + i.sql, i.destructive, i.seq) } ?: i }
        return items
    }

    // ---------------------------------------------------------------- права

    private fun granteeKind(type: Int): Kind? = when (type) {
        8 -> Kind.USERS; 13 -> Kind.ROLES; 2 -> Kind.TRIGGERS; 5 -> Kind.PROCEDURES; 15 -> Kind.INTERNAL_FUNCTIONS; 0 -> Kind.VIEWS; 18 -> Kind.PACKAGES; else -> null
    }

    private fun scopeOf(type: Int) = when (type) { 8 -> PrivScope.USERS; 13 -> PrivScope.ROLES; else -> PrivScope.OBJECTS }

    private fun granteeSql(type: Int, name: String) = when (type) {
        8 -> if (name == "PUBLIC") "PUBLIC" else "USER ${quoteIdentifier(name)}"
        13 -> "ROLE ${quoteIdentifier(name)}"
        2 -> "TRIGGER ${quoteIdentifier(name)}"
        5 -> "PROCEDURE ${quoteIdentifier(name)}"
        15 -> "FUNCTION ${quoteIdentifier(name)}"
        0 -> "VIEW ${quoteIdentifier(name)}"
        else -> "PACKAGE ${quoteIdentifier(name)}"
    }

    /** Вид объекта [name] с кодом [type] из `RDB$USER_PRIVILEGES` в [s] или null, если такого объекта там нет. */
    private fun objectKind(s: SchemaSnapshot, type: Int, name: String): Kind? = when (type) {
        0 -> if (name in s.tables) Kind.TABLES else if (name in s.views) Kind.VIEWS else null
        5 -> Kind.PROCEDURES.takeIf { name in s.procedures }
        15 -> Kind.INTERNAL_FUNCTIONS.takeIf { name in s.functions }
        18 -> Kind.PACKAGES.takeIf { name in s.packages }
        14 -> Kind.GENERATORS.takeIf { name in s.generators }
        7 -> Kind.EXCEPTIONS.takeIf { name in s.exceptions }
        else -> null
    }

    /** Получатель с таким именем есть в [s] (пользователи в сравнении не участвуют: их записи вне схемы). */
    private fun granteeExists(s: SchemaSnapshot, type: Int, name: String) = when (type) {
        8 -> true
        13 -> name in s.roles
        2 -> name in s.triggers
        5 -> name in s.procedures
        15 -> name in s.functions
        0 -> name in s.views
        18 -> name in s.packages
        else -> false
    }

    private fun privilegeOrder(p: String) = "SIUDRXG".indexOf(p).let { if (it < 0) 99 else it }

    private fun privilegeItems(master: SchemaSnapshot, other: SchemaSnapshot, options: CompareOptions, add: (DiffAction, Kind, String, Int, String, Boolean) -> Unit) {
        fun relevant(g: Metadata.GrantFull): Boolean {
            if (granteeKind(g.granteeType) == null || scopeOf(g.granteeType) !in options.privileges) return false
            if (g.privilege == "M") return !g.objectName.startsWith("RDB\$")
            return !SystemObjects.isSystem(g.objectName) && ObjClass.entries.any { it.code == g.objectType }
        }
        fun key(g: Metadata.GrantFull) = listOf(g.objectType, g.objectName, g.grantee, g.granteeType, g.privilege, g.field)
        val mg = master.grants.filter(::relevant).associateBy(::key)
        val og = other.grants.filter(::relevant).associateBy(::key)
        // 1 право на объект или поле; 2 членство в роли (право администратора это 2)
        fun level(g: Metadata.GrantFull) = if (g.privilege == "M") (if (g.option == 2) 2 else 1) else (if (g.option >= 1) 2 else 1)
        fun objectSql(g: Metadata.GrantFull) = ObjClass.entries.first { it.code == g.objectType }.keyword + quoteIdentifier(g.objectName)

        fun statement(rows: List<Metadata.GrantFull>, revoke: Boolean, optionOnly: Boolean, withOption: Boolean): String {
            val first = rows.first()
            val who = granteeSql(first.granteeType, first.grantee)
            val by = if (revoke && first.grantor != null && !first.grantor.equals(options.grantor, ignoreCase = true)) " GRANTED BY ${quoteIdentifier(first.grantor)}" else ""
            val verb = if (revoke) "REVOKE ${if (optionOnly) (if (first.privilege == "M") "ADMIN OPTION FOR " else "GRANT OPTION FOR ") else ""}" else "GRANT "
            val tail = if (revoke) " FROM $who$by;\n" else " TO $who${if (withOption) (if (first.privilege == "M") " WITH ADMIN OPTION" else " WITH GRANT OPTION") else ""};\n"
            if (first.privilege == "M") return verb + quoteIdentifier(first.objectName) + tail
            if (first.field != null) return "$verb${Privileges.word(first.privilege[0])} (${rows.joinToString(", ") { quoteIdentifier(it.field!!) }}) ON ${objectSql(first)}$tail"
            return "$verb${rows.map { it.privilege }.distinct().sortedBy(::privilegeOrder).joinToString(", ") { Privileges.word(it[0]) }} ON ${objectSql(first)}$tail"
        }

        /** Строки одного оператора: один получатель и объект; права на поля группируются по праву. */
        fun emit(rows: List<Metadata.GrantFull>, revoke: Boolean, optionOnly: Boolean, withOption: Boolean) {
            val groups = rows.groupBy { listOf(it.granteeType, it.grantee, it.objectType, it.objectName, if (it.field == null) it.privilege.takeIf { p -> p == "M" } else it.privilege, it.field == null, it.grantor.takeIf { revoke }) }
            for ((_, list) in groups) {
                val first = list.first()
                val kind = granteeKind(first.granteeType)!!
                val action = if (revoke) DiffAction.ALTER else if (granteeExists(other, first.granteeType, first.grantee)) DiffAction.ALTER else DiffAction.CREATE
                add(action, kind, first.grantee, if (revoke) 107 else 105, statement(list, revoke, optionOnly, withOption), revoke)
            }
        }

        val toGrant = ArrayList<Metadata.GrantFull>(); val toUpgrade = ArrayList<Metadata.GrantFull>()
        for ((k, m) in mg) {
            // права на объект, которого в целевой базе не будет, выдать нельзя
            if (m.privilege != "M") {
                val kind = objectKind(master, m.objectType, m.objectName)
                if (kind == null || (objectKind(other, m.objectType, m.objectName) == null && kind !in options.kinds)) continue
            } else if (m.objectName !in other.roles && Kind.ROLES !in options.kinds) continue
            // получатель, которого в эталоне нет (остатки прав удалённой процедуры или триггера), в скрипт не попадает
            if (!granteeExists(master, m.granteeType, m.grantee)) continue
            if (!granteeExists(other, m.granteeType, m.grantee) && granteeKind(m.granteeType) !in options.kinds && m.granteeType != 8) continue
            val o = og[k]
            if (o == null) { if (level(m) == 2) toUpgrade.add(m) else toGrant.add(m) }
            else if (level(m) == 2 && level(o) == 1) toUpgrade.add(m)
        }
        emit(toGrant.filter { level(it) == 1 }, revoke = false, optionOnly = false, withOption = false)
        emit(toUpgrade, revoke = false, optionOnly = false, withOption = true)

        val toRevoke = ArrayList<Metadata.GrantFull>(); val dropOption = ArrayList<Metadata.GrantFull>()
        for ((k, o) in og) {
            val m = mg[k]
            if (m == null) {
                // лишнее право на объект, которого нет в эталоне, или у получателя, которого там нет, уйдёт вместе с ними
                val objectGone = if (o.privilege == "M") o.objectName !in master.roles else objectKind(master, o.objectType, o.objectName) == null
                if (objectGone || !granteeExists(master, o.granteeType, o.grantee)) continue
                toRevoke.add(o)
            } else if (level(m) == 1 && level(o) == 2) dropOption.add(o)
        }
        emit(toRevoke, revoke = true, optionOnly = false, withOption = false)
        emit(dropOption, revoke = true, optionOnly = true, withOption = false)
    }

    // ---------------------------------------------------------------- описания

    private val describedKinds = listOf(
        "EXTERNAL FUNCTION " to Kind.FUNCTIONS, "TABLE " to Kind.TABLES, "VIEW " to Kind.VIEWS, "COLUMN " to Kind.TABLES, "PROCEDURE " to Kind.PROCEDURES,
        "FUNCTION " to Kind.INTERNAL_FUNCTIONS, "TRIGGER " to Kind.TRIGGERS, "SEQUENCE " to Kind.GENERATORS, "EXCEPTION " to Kind.EXCEPTIONS,
        "DOMAIN " to Kind.DOMAINS, "ROLE " to Kind.ROLES, "PACKAGE " to Kind.PACKAGES,
    )

    private fun unquote(s: String) = if (s.startsWith("\"") && s.endsWith("\"")) s.substring(1, s.length - 1) else s

    /** Вид и имя объекта по цели `COMMENT ON`; для поля это таблица или представление с этим полем. */
    private fun describedObject(target: String, master: SchemaSnapshot): Triple<Kind, String, String?>? {
        val (prefix, kind) = describedKinds.firstOrNull { target.startsWith(it.first) } ?: return null
        val rest = target.removePrefix(prefix)
        if (prefix == "COLUMN ") {
            val m = Regex("^(\"[^\"]+\"|[^.]+)\\.(\"[^\"]+\"|.+)$").find(rest) ?: return null
            val table = unquote(m.groupValues[1])
            val column = unquote(m.groupValues[2])
            val owner = if (table in master.views) Kind.VIEWS else Kind.TABLES
            return Triple(owner, table, column)
        }
        return Triple(kind, unquote(rest), null)
    }

    private fun exists(s: SchemaSnapshot, kind: Kind, name: String, column: String?): Boolean = when (kind) {
        Kind.TABLES -> s.tables[name]?.let { t -> column == null || t.columns.any { it.name == column } } ?: false
        Kind.VIEWS -> s.views[name]?.let { v -> column == null || v.columns.any { it.name == column } } ?: false
        Kind.PROCEDURES -> name in s.procedures
        Kind.INTERNAL_FUNCTIONS -> name in s.functions
        Kind.TRIGGERS -> name in s.triggers
        Kind.GENERATORS -> name in s.generators
        Kind.EXCEPTIONS -> name in s.exceptions
        Kind.DOMAINS -> name in s.domains
        Kind.ROLES -> name in s.roles
        Kind.PACKAGES -> name in s.packages
        Kind.FUNCTIONS -> name in s.udfs
        else -> false
    }

    private fun descriptionItems(master: SchemaSnapshot, other: SchemaSnapshot, options: CompareOptions, add: (DiffAction, Kind, String, Int, String, Boolean) -> Unit) {
        // описание задано в эталоне и отличается (или его нет) в целевой базе
        for ((target, text) in master.descriptions) {
            if (other.descriptions[target]?.let(LineEnding::unify) == LineEnding.unify(text)) continue
            val (kind, name, column) = describedObject(target, master) ?: continue
            if (!exists(master, kind, name, column) || kind !in options.kinds) continue
            val inTarget = exists(other, kind, name, column)
            add(if (inTarget) DiffAction.ALTER else DiffAction.CREATE, kind, name, 106, Ddl.commentOn(target, text), false)
        }
        // описание убрано в эталоне
        for ((target, _) in other.descriptions) {
            if (target in master.descriptions) continue
            val (kind, name, column) = describedObject(target, master) ?: continue
            if (!exists(master, kind, name, column) || !exists(other, kind, name, column) || kind !in options.kinds) continue
            add(DiffAction.ALTER, kind, name, 106, Ddl.commentOn(target, null), false)
        }
    }
}
