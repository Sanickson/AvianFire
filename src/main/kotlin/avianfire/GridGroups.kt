package avianfire

import javax.swing.RowSorter
import javax.swing.SortOrder
import javax.swing.table.AbstractTableModel

/** Группа в дереве: заголовок группы показывается строкой над её записями. */
class GroupInfo(val level: Int, val column: Int, val value: Any?, val key: List<Any?>, val start: Int) {
    /** Записей в группе (с вложенными группами), с учётом фильтра. */
    var count = 0
}

/**
 * Модель сгруппированной таблицы: плоский список строк, где перед записями каждой группы стоит строка-заголовок.
 * Записи отбираются фильтром и сортируются здесь же: сначала по столбцам группировки, затем по [sortKeys].
 * Группы по умолчанию свёрнуты; состояние хранится по значениям ключей, поэтому переживает дочитывание строк и новый фильтр.
 */
class GroupedModel(
    val base: GridModel,
    groupColumns: List<Int>,
    var sortKeys: List<RowSorter.SortKey>,
    private val comparator: (Int) -> Comparator<Any?>,
) : AbstractTableModel(), GridColumns {
    var groupColumns: List<Int> = groupColumns
    var filter: ((Array<Any?>) -> Boolean)? = null
    private val expanded = HashSet<List<Any?>>()

    /** Какие группы развёрнуты (по значениям ключей): переносится на новую модель, когда данные перечитали. */
    var expandedKeys: Set<List<Any?>>
        get() = expanded.toSet()
        set(value) { expanded.clear(); expanded.addAll(value) }
    private var order = IntArray(0)
    private var groups = ArrayList<GroupInfo>()
    private var entries = IntArray(0)
    private var size = 0

    override val columns: List<GridColumn> get() = base.columns
    override fun getRowCount() = size
    override fun getColumnCount() = base.columnCount
    override fun getColumnName(column: Int) = base.getColumnName(column)

    // значение с учётом несохранённых правок, как в обычной таблице
    override fun getValueAt(row: Int, column: Int): Any? = entries[row].let { if (it < 0) null else base.getValueAt(it, column) }

    fun isGroup(row: Int) = entries[row] < 0

    override fun isChanged(modelRow: Int, column: Int) = modelRow < size && !isGroup(modelRow) && base.isChanged(entries[modelRow], column)

    override fun isCellEditable(row: Int, column: Int) = row < size && !isGroup(row) && base.isCellEditable(entries[row], column)

    override fun setValueAt(value: Any?, row: Int, column: Int) {
        if (row < size && !isGroup(row)) base.setValueAt(value, entries[row], column)
    }
    fun group(row: Int): GroupInfo = groups[-entries[row] - 1]

    /** Номер строки в [GridModel.rows] для строки с записью. */
    fun dataRow(row: Int) = entries[row]

    /** Записи, прошедшие фильтр, в порядке показа (свёрнутые группы входят: итоги считаются по всем). */
    val visibleRows: IntArray get() = order
    val dataRowCount: Int get() = order.size

    private val totals = HashMap<Pair<GroupInfo, Int>, String>()

    fun clearTotals() = totals.clear()

    /** Итог [agg] по столбцу [col] для записей группы (с вложенными); считается при показе и запоминается до пересборки. */
    fun groupTotal(g: GroupInfo, col: Int, agg: Aggregate, f: GridFormat): String = totals.getOrPut(g to col) {
        val acc = AggAcc(base.columns[col], agg, comparator(col))
        for (i in g.start until minOf(g.start + g.count, order.size)) acc.add(base.rows[order[i]][col])
        acc.text(f)
    }

    fun isExpanded(g: GroupInfo) = g.key in expanded

    fun toggle(row: Int) {
        if (!isGroup(row)) return
        val g = group(row)
        if (!expanded.remove(g.key)) expanded += g.key
        buildEntries()
        fireTableDataChanged()
    }

    fun expandAll() { groups.forEach { expanded += it.key }; buildEntries(); fireTableDataChanged() }

    fun collapseAll() { expanded.clear(); buildEntries(); fireTableDataChanged() }

    private fun compareValues(col: Int, a: Any?, b: Any?): Int = when {
        a == null && b == null -> 0
        a == null -> -1
        b == null -> 1
        else -> comparator(col).compare(a, b)
    }

    /** Отбор, сортировка и раскладка групп заново. */
    fun rebuild() {
        totals.clear()
        val rows = base.rows
        val accept = filter
        val picked = ArrayList<Int>(rows.size)
        for (i in rows.indices) if (accept == null || accept(rows[i])) picked += i
        val keys = groupColumns.map { RowSorter.SortKey(it, SortOrder.ASCENDING) } + sortKeys.filter { it.column !in groupColumns && it.sortOrder != SortOrder.UNSORTED }
        picked.sortWith { a, b ->
            for (k in keys) {
                var r = compareValues(k.column, rows[a][k.column], rows[b][k.column])
                if (k.sortOrder == SortOrder.DESCENDING) r = -r
                if (r != 0) return@sortWith r
            }
            0
        }
        order = IntArray(picked.size) { picked[it] }
        findGroups()
        buildEntries()
        fireTableDataChanged()
    }

    private fun findGroups() {
        val levels = groupColumns.size
        val f = GridFormat.current()
        val cur = arrayOfNulls<GroupInfo>(levels)
        groups = ArrayList()
        val rows = base.rows
        for (i in order.indices) {
            var changed = 0
            if (i > 0) {
                changed = levels
                for (l in 0 until levels) {
                    val c = groupColumns[l]
                    if (compareValues(c, rows[order[i]][c], rows[order[i - 1]][c]) != 0) { changed = l; break }
                }
            }
            for (l in changed until levels) {
                cur[l]?.let { it.count = i - it.start }
                val c = groupColumns[l]
                val v = rows[order[i]][c]
                val keyPart = v?.let { f.comparable(base.columns[c], it) ?: it }
                val g = GroupInfo(l, c, v, (if (l > 0) cur[l - 1]!!.key else emptyList()) + listOf(keyPart), i)
                cur[l] = g
                groups += g
            }
        }
        for (g in cur) g?.let { it.count = order.size - it.start }
    }

    private fun buildEntries() {
        val levels = groupColumns.size
        val cur = arrayOfNulls<GroupInfo>(levels)
        val out = IntArray(order.size + groups.size)
        var n = 0
        var gi = 0
        fun hidden(upTo: Int): Boolean {
            for (a in 0 until upTo) { val g = cur[a] ?: continue; if (g.key !in expanded) return true }
            return false
        }
        for (i in order.indices) {
            while (gi < groups.size && groups[gi].start == i) {
                val g = groups[gi]
                cur[g.level] = g
                if (!hidden(g.level)) out[n++] = -gi - 1
                gi++
            }
            if (!hidden(levels)) out[n++] = order[i]
        }
        entries = out
        size = n
    }
}
