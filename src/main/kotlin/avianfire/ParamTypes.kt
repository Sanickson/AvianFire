package avianfire

import javax.swing.table.AbstractTableModel

/** Параметр или переменная в таблице ленивого режима: тип разложен на составные части. */
class ParamRow(
    var name: String = "",
    var baseType: String = "INTEGER",
    /** TYPE OF: тип берётся у домена или столбца [ref]. */
    var typeOf: Boolean = false,
    /** Домен, `TYPE OF домен` или `таблица.столбец` (при [typeOf]); пусто, если тип задан явно. */
    var ref: String = "",
    var length: String = "",
    var precision: String = "",
    var scale: String = "",
    var default: String = "",
    var subtype: String = "",
    var charset: String = "",
    var notNull: Boolean = false,
    var collate: String = "",
    /** Нераспознанный хвост описания типа, который сохраняется как есть (например `SEGMENT SIZE 120`). */
    var extra: String = "",
    /** Комментарий перед объявлением переменной. */
    var comment: String = "",
    /** Описание параметра (COMMENT ON PARAMETER); у переменных его нет. */
    var description: String = "",
)

object ParamTypes {
    val baseTypes = listOf(
        "SMALLINT", "INTEGER", "BIGINT", "INT128", "FLOAT", "DOUBLE PRECISION", "NUMERIC", "DECIMAL", "DATE", "TIME", "TIMESTAMP",
        "TIME WITH TIME ZONE", "TIMESTAMP WITH TIME ZONE", "CHAR", "VARCHAR", "BLOB", "BOOLEAN", "DECFLOAT",
    )

    /** Имя это стандартный тип (а не домен). */
    fun isBaseType(name: String): Boolean = name.uppercase().let { u -> baseTypes.any { u == it || u.startsWith("$it ") || u.startsWith("$it(") } || aliases.keys.any { u == it || u.startsWith("$it ") || u.startsWith("$it(") } }

    private val aliases = mapOf(
        "INT" to "INTEGER", "CHARACTER VARYING" to "VARCHAR", "CHAR VARYING" to "VARCHAR", "CHARACTER" to "CHAR", "DEC" to "DECIMAL",
    )

    private val identifier = Regex("^(\"[^\"]+\"|[\\p{L}\\p{N}_$]+)$")
    private val typeOfColumn = Regex("^TYPE\\s+OF\\s+COLUMN\\s+(\\S+)$", RegexOption.IGNORE_CASE)
    private val typeOfDomain = Regex("^TYPE\\s+OF\\s+(\\S+)$", RegexOption.IGNORE_CASE)
    private val sizes = Regex("^\\(\\s*(\\d+)\\s*(?:,\\s*(\\d+))?\\s*\\)")
    private val charsetClause = Regex("^CHARACTER\\s+SET\\s+(\\S+)", RegexOption.IGNORE_CASE)
    private val collateClause = Regex("^COLLATE\\s+(\\S+)", RegexOption.IGNORE_CASE)
    private val subTypeClause = Regex("^SUB_TYPE\\s+(\\S+)", RegexOption.IGNORE_CASE)

    /** Заполняет поля типа в [row] по тексту типа SQL. Незнакомое сохраняется в [ParamRow.extra] или [ParamRow.ref]. */
    fun parse(raw: String, row: ParamRow) {
        val text = raw.trim().replace(Regex("\\s+"), " ")
        typeOfColumn.find(text)?.let { row.typeOf = true; row.ref = it.groupValues[1]; return }
        typeOfDomain.find(text)?.let { row.typeOf = true; row.ref = it.groupValues[1]; return }
        val upper = text.uppercase()
        val keys = (baseTypes + aliases.keys).sortedByDescending { it.length }
        val key = keys.firstOrNull { upper == it || upper.startsWith("$it ") || upper.startsWith("$it(") }
        if (key == null) {
            row.typeOf = false
            row.ref = text // домен или что-то нестандартное: выводится как есть
            return
        }
        row.typeOf = false
        row.ref = ""
        row.baseType = aliases[key] ?: key
        var rest = text.substring(key.length).trim()
        sizes.find(rest)?.let { m ->
            if (row.baseType == "NUMERIC" || row.baseType == "DECIMAL") { row.precision = m.groupValues[1]; row.scale = m.groupValues[2] }
            else if (row.baseType == "DECFLOAT") row.precision = m.groupValues[1]
            else row.length = m.groupValues[1]
            rest = rest.substring(m.value.length).trim()
        }
        val extra = ArrayList<String>()
        while (rest.isNotEmpty()) {
            val cs = charsetClause.find(rest)
            val co = collateClause.find(rest)
            val st = subTypeClause.find(rest)
            when {
                cs != null -> { row.charset = cs.groupValues[1]; rest = rest.substring(cs.value.length).trim() }
                co != null -> { row.collate = co.groupValues[1]; rest = rest.substring(co.value.length).trim() }
                st != null -> { row.subtype = st.groupValues[1]; rest = rest.substring(st.value.length).trim() }
                else -> {
                    val next = Regex("^\\S+(?:\\s+\\S+)*?(?=\\s+(?:CHARACTER\\s+SET|COLLATE|SUB_TYPE)\\b|$)", RegexOption.IGNORE_CASE).find(rest)?.value ?: rest
                    extra += next
                    rest = rest.substring(next.length).trim()
                }
            }
        }
        row.extra = extra.joinToString(" ")
    }

    /** Текст типа SQL по полям строки. */
    fun build(row: ParamRow): String {
        if (row.ref.isNotBlank()) {
            val ref = row.ref.trim()
            return if (!row.typeOf) ref else if (ref.contains('.')) "TYPE OF COLUMN $ref" else "TYPE OF $ref"
        }
        val sb = StringBuilder(row.baseType)
        when (row.baseType) {
            "CHAR", "VARCHAR" -> sb.append('(').append(row.length.ifBlank { "1" }).append(')')
            "NUMERIC", "DECIMAL" -> if (row.precision.isNotBlank()) sb.append('(').append(row.precision).append(if (row.scale.isNotBlank()) ", ${row.scale}" else "").append(')')
            "DECFLOAT" -> sb.append('(').append(row.precision.ifBlank { "34" }).append(')')
            "BLOB" -> if (row.subtype.isNotBlank()) sb.append(" SUB_TYPE ").append(row.subtype)
        }
        if (row.charset.isNotBlank() && row.baseType in setOf("CHAR", "VARCHAR", "BLOB")) sb.append(" CHARACTER SET ").append(row.charset)
        if (row.collate.isNotBlank() && row.baseType in setOf("CHAR", "VARCHAR")) sb.append(" COLLATE ").append(row.collate)
        if (row.extra.isNotBlank()) sb.append(' ').append(row.extra)
        return sb.toString()
    }

    /** Значение по умолчанию без `=` и `DEFAULT` для показа. */
    fun displayDefault(source: String?): String = source?.trim()?.removePrefix("=")?.removePrefix("DEFAULT ")?.removePrefix("default ")?.trim().orEmpty()

    /** Подставляет в строку тип домена или столбца (для показа; в текст объявления это не попадает). */
    fun applyResolved(row: ParamRow, base: String, length: Int?, precision: Int?, scale: Int?, subType: Int?, charset: String?) {
        row.baseType = base.ifEmpty { row.baseType }
        row.length = length?.toString().orEmpty()
        row.precision = precision?.toString().orEmpty()
        row.scale = if (precision != null) (scale ?: 0).toString() else ""
        row.subtype = subType?.let { subTypeName(it) }.orEmpty()
        row.charset = charset.orEmpty()
    }
}

/** Таблица параметров или переменных ленивого режима. Поля типа недоступны для правки, пока задан домен или TYPE OF. */
class ParamRowModel(val withDescription: Boolean = false) : AbstractTableModel() {
    val rows = ArrayList<ParamRow>()
    var onChange: (() -> Unit)? = null
    /** Вызывается после смены домена или столбца: нужно подставить его тип. */
    var onRefChanged: ((ParamRow) -> Unit)? = null

    private val names = listOf(
        t("col.name"), t("col.type"), "TYPE OF", t("lazy.domainColumn"), t("col.length"), t("col.precision"), t("col.scale"),
        t("col.default"), t("col.subtype"), t("col.charset"), "<html><s>NULL</s></html>", t("col.collation"),
    ) + if (withDescription) listOf(t("col.description")) else emptyList()

    override fun getRowCount() = rows.size
    override fun getColumnCount() = names.size
    override fun getColumnName(column: Int) = names[column]
    override fun getColumnClass(columnIndex: Int): Class<*> = if (columnIndex == 2 || columnIndex == 10) Boolean::class.javaObjectType else String::class.java

    private fun typeColumn(c: Int) = c in setOf(1, 4, 5, 6, 8, 9, 11)

    override fun isCellEditable(rowIndex: Int, columnIndex: Int) = !(typeColumn(columnIndex) && rows[rowIndex].ref.isNotBlank())

    override fun getValueAt(rowIndex: Int, columnIndex: Int): Any = rows[rowIndex].let {
        when (columnIndex) {
            0 -> it.name; 1 -> it.baseType; 2 -> it.typeOf; 3 -> it.ref; 4 -> it.length; 5 -> it.precision; 6 -> it.scale
            7 -> it.default; 8 -> it.subtype; 9 -> it.charset; 10 -> it.notNull; 11 -> it.collate; else -> it.description
        }
    }

    override fun setValueAt(aValue: Any?, rowIndex: Int, columnIndex: Int) {
        val r = rows[rowIndex]
        val text = (aValue as? String)?.trim().orEmpty()
        when (columnIndex) {
            0 -> r.name = text; 1 -> r.baseType = text; 2 -> { r.typeOf = aValue == true; if (r.ref.isNotBlank()) onRefChanged?.invoke(r) }
            3 -> { r.ref = text; onRefChanged?.invoke(r) }
            4 -> r.length = text; 5 -> r.precision = text; 6 -> r.scale = text; 7 -> r.default = text; 8 -> r.subtype = text
            9 -> r.charset = text; 10 -> r.notNull = aValue == true; 11 -> r.collate = text; else -> r.description = (aValue as? String).orEmpty()
        }
        fireTableRowsUpdated(rowIndex, rowIndex)
        onChange?.invoke()
    }

    fun set(items: List<ParamRow>) { rows.clear(); rows.addAll(items); fireTableDataChanged() }

    fun add(row: ParamRow) { rows += row; fireTableRowsInserted(rows.size - 1, rows.size - 1); onChange?.invoke() }

    fun removeAt(i: Int) { rows.removeAt(i); fireTableRowsDeleted(i, i); onChange?.invoke() }

    fun move(i: Int, delta: Int): Int {
        val j = i + delta
        if (j < 0 || j >= rows.size) return i
        rows.add(j, rows.removeAt(i))
        fireTableDataChanged()
        onChange?.invoke()
        return j
    }

    fun refresh() = fireTableDataChanged()
}
