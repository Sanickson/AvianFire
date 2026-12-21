package avianfire

/** Генерация DDL в стиле проектных миграций (`SET TERM ^ ;` вокруг процедур и триггеров, `CREATE OR ALTER`). */
open class Ddl {
    /** Оператор в `SET TERM`; после закрывающего `SET TERM ; ^` пустая строка, чтобы подряд идущие блоки не слипались. */
    fun wrapTerm(statement: String): String {
        val text = statement.trimEnd()
        // последняя строка с `--`: терминатор в ней оказался бы комментарием, поэтому он идёт со своей строки
        val sep = if (text.substringAfterLast('\n').contains("--")) "\n" else ""
        return "SET TERM ^ ;\n$text$sep^\nSET TERM ; ^\n\n"
    }

    fun q(name: String) = quoteIdentifier(name)

    fun comment(sql: String) = sql.replace("'", "''")

    // ---------- таблицы ----------

    fun columnDef(c: ColumnInfo): String = buildString {
        append(q(c.name)).append(' ')
        if (c.computedSource != null) {
            append("COMPUTED BY ").append(c.computedSource)
            return@buildString
        }
        append(c.declaredType)
        if (c.arrayBounds.isNotEmpty() && c.domain == null) append(' ').append(c.arrayBounds)
        if (c.identity != null) append(' ').append(c.identity)
        if (c.defaultSource != null) append(' ').append(c.defaultSource)
        if (c.ddlNotNull) append(" NOT NULL")
        if (c.collation != null) append(" COLLATE ").append(c.collation)
    }

    fun constraintDef(c: ConstraintInfo): String = buildString {
        if (!c.name.startsWith("INTEG_")) append("CONSTRAINT ").append(q(c.name)).append(' ')
        when (c.type) {
            ConstraintType.PRIMARY, ConstraintType.UNIQUE -> append(c.type.sql).append(" (").append(c.columns.joinToString(", ") { q(it) }).append(')')
            ConstraintType.FOREIGN -> {
                append("FOREIGN KEY (").append(c.columns.joinToString(", ") { q(it) }).append(") REFERENCES ")
                append(q(c.refTable ?: "?")).append(" (").append(c.refColumns.joinToString(", ") { q(it) }).append(')')
                c.updateRule?.let { append(" ON UPDATE ").append(it) }
                c.deleteRule?.let { append(" ON DELETE ").append(it) }
            }
            ConstraintType.CHECK -> append(c.checkSource?.trim() ?: "CHECK (1=1)")
        }
    }

    /** [relationType]: 0 обычная, 4 и 5 глобальные временные таблицы (см. [Metadata.relationType]). */
    fun createTable(name: String, columns: List<ColumnInfo>, inline: List<ConstraintInfo>, relationType: Int = 0): String {
        val lines = columns.map { columnDef(it) } + inline.map { constraintDef(it) }
        val head = if (relationType >= 4) "CREATE GLOBAL TEMPORARY TABLE" else "CREATE TABLE"
        val tail = when (relationType) { 4 -> "\nON COMMIT PRESERVE ROWS"; 5 -> "\nON COMMIT DELETE ROWS"; else -> "" }
        return "$head ${q(name)} (\n" + lines.joinToString(",\n") { "    $it" } + "\n)$tail;\n"
    }

    fun addConstraint(table: String, c: ConstraintInfo) = "ALTER TABLE ${q(table)} ADD ${constraintDef(c)};\n"

    fun dropConstraint(table: String, name: String) = "ALTER TABLE ${q(table)} DROP CONSTRAINT ${q(name)};\n"

    fun createIndex(i: IndexInfo): String = buildString {
        append("CREATE ")
        if (i.unique) append("UNIQUE ")
        append(if (i.descending) "DESCENDING " else "ASCENDING ")
        append("INDEX ").append(q(i.name)).append(" ON ").append(q(i.relation)).append(' ')
        if (i.expression != null) append("COMPUTED BY ").append(i.expression.trim()) else append('(').append(i.columns.joinToString(", ") { q(it) }).append(')')
        append(";\n")
        if (i.inactive) append("ALTER INDEX ${q(i.name)} INACTIVE;\n")
    }

    fun dropIndex(name: String) = "DROP INDEX ${q(name)};\n"

    // ---------- триггеры ----------

    fun triggerHeader(t: TriggerInfo): String = buildString {
        append("CREATE OR ALTER TRIGGER ").append(q(t.name))
        if (t.relation != null && !t.isDatabase && !t.isDdl) append(" FOR ").append(q(t.relation))
        append('\n').append(if (t.inactive) "INACTIVE " else "ACTIVE ").append(t.typeText)
        append(" POSITION ").append(t.sequence)
    }

    /** Полный текст триггера; источник на сервере уже начинается с `AS`. */
    fun trigger(t: TriggerInfo): String = wrapTerm(triggerHeader(t) + "\n" + sourceBody(t.source))

    /** Источник без пустых строк по краям. */
    fun sourceBody(source: String) = source.trim('\r', '\n').trimEnd()

    // ---------- процедуры и функции ----------

    fun paramDef(p: ParamInfo): String = buildString {
        append(if (p.rawName) p.name else q(p.name)).append(' ').append(p.typeText)
        if (p.notNull) append(" NOT NULL")
        if (p.defaultSource != null) append(' ').append(p.defaultSource)
    }

    private fun paramList(params: List<ParamInfo>) = params.joinToString(",\n    ") { paramDef(it) }

    fun routineHeader(
        kind: RoutineKind, name: String, inputs: List<ParamInfo>, outputs: List<ParamInfo>, returns: ParamInfo?, rawName: Boolean = false,
        deterministic: Boolean = false,
    ): String = buildString {
        append("CREATE OR ALTER ").append(if (kind == RoutineKind.PROCEDURE) "PROCEDURE " else "FUNCTION ").append(if (rawName) name else q(name))
        if (inputs.isNotEmpty()) append(" (\n    ").append(paramList(inputs)).append("\n)") else if (kind == RoutineKind.FUNCTION) append(" ()")
        if (kind == RoutineKind.FUNCTION && returns != null) {
            append("\nRETURNS ").append(returns.typeText)
            if (returns.notNull) append(" NOT NULL")
            if (deterministic) append(" DETERMINISTIC")
        }
        if (kind == RoutineKind.PROCEDURE && outputs.isNotEmpty()) append("\nRETURNS (\n    ").append(paramList(outputs)).append("\n)")
        append("\nAS")
    }

    fun routine(r: RoutineInfo): String =
        wrapTerm(routineHeader(r.kind, r.name, r.inputs, r.outputs, r.returns, deterministic = r.deterministic) + "\n" + sourceBody(r.source))

    // ---------- прочие ----------

    fun domain(d: DomainInfo): String = buildString {
        append("CREATE DOMAIN ").append(q(d.name)).append(" AS ").append(d.typeText)
        d.defaultSource?.let { append(' ').append(it) }
        if (d.notNull) append(" NOT NULL")
        d.checkSource?.let { append(' ').append(it) }
        d.collation?.let { append(" COLLATE ").append(it) }
        append(";\n")
    }

    fun view(name: String, columns: List<ColumnInfo>, source: String?): String =
        "CREATE OR ALTER VIEW ${q(name)} (${columns.joinToString(", ") { q(it.name) }}) AS\n${source?.trim() ?: ""};\n"

    fun generator(name: String) = "CREATE GENERATOR ${q(name)};\n"

    /** Объявление внешней функции; [returnMechanism]: 0 по значению, 2 по дескриптору, иначе по ссылке (по умолчанию). */
    fun udf(name: String, module: String, entry: String, inputs: List<String>, returns: String, returnMechanism: Int, freeIt: Boolean): String = buildString {
        append("DECLARE EXTERNAL FUNCTION ").append(q(name)).append('\n')
        if (inputs.isNotEmpty()) append(inputs.joinToString(", ")).append('\n')
        append("RETURNS ").append(returns)
        if (!returns.uppercase().startsWith("PARAMETER")) when (returnMechanism) { 0 -> append(" BY VALUE"); 2, 3 -> append(" BY DESCRIPTOR") }
        if (freeIt) append(" FREE_IT")
        append("\nENTRY_POINT '").append(comment(entry)).append("' MODULE_NAME '").append(comment(module)).append("';\n")
    }

    fun udf(u: UdfInfo) = udf(u.name, u.module, u.entry, u.inputs, u.returns, u.returnMechanism, u.freeIt)

    /** Типы аргументов UDF из строки через запятую (запятые внутри скобок, например `NUMERIC(18, 2)`, не разделяют). */
    fun splitTypes(text: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var depth = 0
        for (ch in text) {
            when {
                ch == '(' -> { depth++; cur.append(ch) }
                ch == ')' -> { depth--; cur.append(ch) }
                ch == ',' && depth == 0 -> { out += cur.toString().trim(); cur.setLength(0) }
                else -> cur.append(ch)
            }
        }
        out += cur.toString().trim()
        return out.filter { it.isNotEmpty() }
    }

    fun exception(e: ExceptionInfo) = "CREATE EXCEPTION ${q(e.name)} '${comment(e.message)}';\n"

    /** Ключевое слово типа объекта в COMMENT ON / GRANT. */
    fun objectKeyword(kind: Kind): String = when (kind) {
        Kind.TABLES, Kind.SYSTEM_TABLES -> "TABLE"; Kind.VIEWS -> "VIEW"; Kind.PROCEDURES -> "PROCEDURE"; Kind.TRIGGERS -> "TRIGGER"
        Kind.INTERNAL_FUNCTIONS -> "FUNCTION"; Kind.PACKAGES -> "PACKAGE"; Kind.GENERATORS -> "SEQUENCE"; Kind.EXCEPTIONS -> "EXCEPTION"; Kind.FUNCTIONS -> "EXTERNAL FUNCTION"
        Kind.DOMAINS -> "DOMAIN"; Kind.INDEXES -> "INDEX"; Kind.ROLES -> "ROLE"; else -> "TABLE"
    }

    fun commentOn(target: String, text: String?) = "COMMENT ON $target IS ${if (text.isNullOrEmpty()) "NULL" else "'${comment(text)}'"};\n"

    fun drop(kind: Kind, name: String): String = "DROP ${when (kind) {
        Kind.TABLES -> "TABLE"; Kind.VIEWS -> "VIEW"; Kind.PROCEDURES -> "PROCEDURE"; Kind.TRIGGERS -> "TRIGGER"
        Kind.INTERNAL_FUNCTIONS -> "FUNCTION"; Kind.PACKAGES -> "PACKAGE"; Kind.GENERATORS -> "GENERATOR"
        Kind.EXCEPTIONS -> "EXCEPTION"; Kind.DOMAINS -> "DOMAIN"; Kind.INDEXES -> "INDEX"; Kind.ROLES -> "ROLE"
        Kind.FUNCTIONS -> "EXTERNAL FUNCTION"; Kind.USERS -> "USER"
        else -> "?"
    }} ${q(name)};\n"

    /** Полный скрипт таблицы: создание, внешние ключи и проверки, индексы, триггеры, описания. */
    fun tableScript(m: Metadata, name: String, isView: Boolean = false): String = buildString {
        val columns = m.columns(name)
        if (isView) {
            append(view(name, columns, m.viewSource(name)))
        } else {
            val constraints = m.constraints(name)
            append(createTable(name, columns, constraints.filter { it.type == ConstraintType.PRIMARY || it.type == ConstraintType.UNIQUE }, m.relationType(name)))
            constraints.filter { it.type == ConstraintType.FOREIGN || it.type == ConstraintType.CHECK }.forEach { append(addConstraint(name, it)) }
            m.indices(name).filter { it.constraintName == null }.forEach { append(createIndex(it)) }
        }
        m.triggersOf(name).forEach { append('\n').append(trigger(it)) }
        m.relationDescription(name)?.takeIf { it.isNotBlank() }?.let { append('\n').append(commentOn("TABLE ${q(name)}", it)) }
        columns.filter { !it.description.isNullOrBlank() }.forEach { append(commentOn("COLUMN ${q(name)}.${q(it.name)}", it.description)) }
    }

    /** Реализация для Firebird 3-5; вызовы `Ddl.q(...)` идут сюда. */
    companion object Default : Ddl()
}
