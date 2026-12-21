package avianfire

import javax.swing.table.AbstractTableModel

/** Модель таблицы результата: типизированные значения, строки добавляются порциями по мере чтения курсора. */
/** Модель, знающая типы своих столбцов. */
interface GridColumns {
    val columns: List<GridColumn>

    /** Значение ячейки изменено и ещё не сохранено (такие ячейки подсвечиваются). */
    fun isChanged(modelRow: Int, column: Int): Boolean = false
}

class GridModel(override val columns: List<GridColumn>, val rows: ArrayList<Array<Any?>> = ArrayList()) : AbstractTableModel(), GridColumns {
    override fun getRowCount() = rows.size
    override fun getColumnCount() = columns.size
    override fun getColumnName(column: Int) = columns[column].label
    /** Несохранённые правки: строка, затем столбец и новое значение. Показываются вместо исходных значений. */
    val changes = LinkedHashMap<Int, LinkedHashMap<Int, Any?>>()

    override fun getValueAt(row: Int, column: Int): Any? {
        val own = changes[row]
        return if (own != null && own.containsKey(column)) own[column] else rows[row][column]
    }

    override fun isChanged(modelRow: Int, column: Int) = changes[modelRow]?.containsKey(column) == true

    /** Значение ячейки в базе (до несохранённой правки). */
    fun originalAt(row: Int, column: Int): Any? = rows[row][column]

    /** Откладывает новое значение ячейки до сохранения; значение, равное исходному, правкой не считается. */
    fun stage(row: Int, column: Int, value: Any?) {
        if (value?.toString() == rows[row][column]?.toString() && (value == null) == (rows[row][column] == null)) {
            changes[row]?.remove(column)
            if (changes[row]?.isEmpty() == true) changes.remove(row)
        } else {
            changes.getOrPut(row) { LinkedHashMap() }[column] = value
        }
        fireTableCellUpdated(row, column)
    }

    /** Отбрасывает все несохранённые правки. */
    fun discardChanges() {
        val touched = changes.keys.toList()
        changes.clear()
        touched.forEach { fireTableRowsUpdated(it, it) }
    }

    /** Правки записаны в базу: значения становятся исходными. */
    fun acceptChanges() {
        val touched = changes.toMap()
        changes.clear()
        for ((row, cols) in touched) { for ((c, v) in cols) rows[row][c] = v; fireTableRowsUpdated(row, row) }
    }

    /** Какие столбцы правятся прямо в таблице (null: ничего не правится). */
    var editable: ((column: Int) -> Boolean)? = null

    /** Введено новое значение ячейки: владелец пишет его в базу и, если записано, вызывает [setValue]. */
    var onEdit: ((row: Int, column: Int, text: String) -> Unit)? = null

    override fun isCellEditable(row: Int, column: Int) = editable?.invoke(column) == true

    override fun setValueAt(value: Any?, row: Int, column: Int) { onEdit?.invoke(row, column, value?.toString().orEmpty()) }

    /** Убирает строку (после удаления в базе): остальные строки сдвигаются. */
    fun removeRow(row: Int) {
        rows.removeAt(row)
        fireTableRowsDeleted(row, row)
    }

    /** Подставляет значение в ячейку (после записи в базу). */
    fun setValue(row: Int, column: Int, value: Any?) {
        rows[row][column] = value
        fireTableCellUpdated(row, column)
    }

    fun append(more: List<Array<Any?>>) {
        if (more.isEmpty()) return
        val first = rows.size
        rows.addAll(more)
        fireTableRowsInserted(first, rows.size - 1)
    }
}
