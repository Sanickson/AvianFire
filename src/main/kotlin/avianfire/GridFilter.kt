package avianfire

import javax.swing.RowFilter

enum class FilterOp(val key: String, val symbol: String?, val needsValue: Boolean = true) {
    CONTAINS("filter.op.contains", null),
    STARTS("filter.op.starts", null),
    EQ("filter.op.eq", "="),
    NE("filter.op.ne", "≠"),
    GT("filter.op.gt", ">"),
    GE("filter.op.ge", "≥"),
    LT("filter.op.lt", "<"),
    LE("filter.op.le", "≤"),
    IS_NULL("filter.op.null", null, false),
    NOT_NULL("filter.op.notnull", null, false),
}

/** Одно условие локального фильтра по столбцу. NULL не подходит ни под одно сравнение (как в SQL), кроме «пусто». */
class GridCondition private constructor(
    val column: Int,
    private val col: GridColumn,
    val op: FilterOp,
    val text: String,
    private val typed: Comparable<Any>?,
) {
    private val needle = text.lowercase()

    fun matches(v: Any?): Boolean {
        when (op) {
            FilterOp.IS_NULL -> return v == null
            FilterOp.NOT_NULL -> return v != null
            else -> if (v == null) return false
        }
        val f = GridFormat.current()
        return when (op) {
            FilterOp.CONTAINS -> f.searchText(col, v).lowercase().contains(needle)
            FilterOp.STARTS -> f.searchText(col, v).lowercase().startsWith(needle)
            else -> {
                val a = f.comparable(col, v) ?: return false
                val c = a.compareTo(typed ?: return false)
                when (op) {
                    FilterOp.EQ -> c == 0
                    FilterOp.NE -> c != 0
                    FilterOp.GT -> c > 0
                    FilterOp.GE -> c >= 0
                    FilterOp.LT -> c < 0
                    else -> c <= 0
                }
            }
        }
    }

    /** Подпись для плашки над таблицей: `СТОЛБЕЦ = 5`. */
    fun describe(): String {
        val what = op.symbol ?: t(op.key)
        return if (op.needsValue) "${col.label} $what $text" else "${col.label} $what"
    }

    companion object {
        /** Условие по введённому тексту; null, если текст не подходит типу столбца. */
        fun create(column: Int, col: GridColumn, op: FilterOp, input: String): GridCondition? {
            if (!op.needsValue || op == FilterOp.CONTAINS || op == FilterOp.STARTS) return GridCondition(column, col, op, input.trim().takeIf { op.needsValue }.orEmpty(), null)
            val typed = GridFormat.current().parse(col, input) ?: return null
            return GridCondition(column, col, op, input.trim(), typed)
        }

        /** Условие «равно или не равно значению ячейки». */
        fun ofValue(column: Int, col: GridColumn, op: FilterOp, value: Any): GridCondition? {
            val f = GridFormat.current()
            val typed = f.comparable(col, value) ?: return null
            return GridCondition(column, col, op, f.text(col, value), typed)
        }
    }
}

/** Фильтр строк: все условия и быстрый поиск по всем столбцам действуют вместе (И). */
class GridRowFilter(private val conditions: List<GridCondition>, quick: String, private val columns: List<GridColumn>) : RowFilter<GridModel, Int>() {
    private val needle = quick.trim().lowercase()

    override fun include(entry: Entry<out GridModel, out Int>): Boolean = accepts(entry.model.rows[entry.identifier])

    fun accepts(row: Array<Any?>): Boolean {
        for (c in conditions) if (!c.matches(row[c.column])) return false
        if (needle.isEmpty()) return true
        val f = GridFormat.current()
        for (i in columns.indices) {
            val v = row[i] ?: continue
            if (f.searchText(columns[i], v).lowercase().contains(needle)) return true
        }
        return false
    }
}
