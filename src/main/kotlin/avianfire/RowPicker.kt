package avianfire

import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import javax.swing.AbstractAction
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JSeparator
import javax.swing.JTextField
import javax.swing.KeyStroke
import javax.swing.SwingUtilities

/**
 * Выбор значения поля из связанной таблицы (внешний ключ): окно с данными таблицы, условием `WHERE` и обычными возможностями
 * таблицы (поиск, сортировка, итоги). Выбранная строка (двойной щелчок или «ОК») даёт значение поля, на которое ссылается ключ.
 */
object RowPicker {
    /** Текст значения поля [column] выбранной строки таблицы [table] или null, если выбор отменён. */
    fun pick(owner: Component?, store: RowStore, table: String, column: String, current: String? = null): String? =
        choose(owner, store, table, column, current, t("picker.hint", column)) { columns, row ->
            columns.indexOfFirst { it.name.equals(column, true) }.takeIf { it >= 0 }?.let { valueText(row[it]) }
        }

    /** Выбранная строка таблицы [table] целиком (имя поля в верхнем регистре -> значение) или null, если выбор отменён. */
    fun pickRow(owner: Component?, store: RowStore, table: String): Map<String, Any?>? =
        choose(owner, store, table, null, null, t("picker.hint.row")) { columns, row -> columns.mapIndexed { i, c -> c.name.uppercase() to row[i] }.toMap() }

    /** Окно выбора строки; [extract] делает из выбранной строки результат (null оставляет окно открытым). */
    private fun <T : Any> choose(owner: Component?, store: RowStore, table: String, column: String?, current: String?, hint: String, extract: (List<GridColumn>, Array<Any?>) -> T?): T? {
        val window = owner?.let { SwingUtilities.getWindowAncestor(it) ?: it as? java.awt.Window }
        val dialog = JDialog(Ui.modalOwner(window), t("picker.title", table), java.awt.Dialog.ModalityType.APPLICATION_MODAL)
        val grid = DataGrid().apply { exportName = table }
        val where = JTextField(30).apply { putClientProperty(com.formdev.flatlaf.FlatClientProperties.PLACEHOLDER_TEXT, t("data.filterHint")) }
        var chosen: T? = null
        var limit = SettingsStore.current.fetchChunk
        val moreButton = Ui.iconButton("fetch-more", t("sql.fetch.more"), null) { }.apply { isEnabled = false }
        val allButton = Ui.iconButton("fetch-all", t("sql.fetch.all"), null) { }.apply { isEnabled = false }

        fun accept() {
            val row = grid.selectedModelRow() ?: return
            chosen = extract(grid.model.columns, grid.model.rows[row]) ?: return
            dialog.dispose()
        }

        fun load() {
            val condition = where.text.trim().removePrefix("where ").removePrefix("WHERE ")
            val rowLimit = limit
            grid.setInfo(t("sql.running"))
            val wanted = current?.takeIf { it.isNotBlank() }
            store.read({ c ->
                val sql = "select first $rowLimit * from ${quoteIdentifier(table)}" + if (condition.isNotEmpty()) " where $condition" else ""
                c.createStatement().use { st ->
                    st.executeQuery(sql).use { rs ->
                        val columns = (1..rs.metaData.columnCount).map { GridColumn.of(rs.metaData, it) }
                        val rows = ArrayList<Array<Any?>>()
                        val end = ResultCursor(st, rs, columns.size).read(Int.MAX_VALUE, rowLimit, rows)
                        val more = if (end == ReadEnd.LIMIT) ReadEnd.MORE else end
                        // текущая строка не попала в прочитанное: читается отдельно и ставится первой, чтобы она была видна и выбрана
                        val at = if (column == null) -1 else columns.indexOfFirst { it.name.equals(column, true) }
                        if (wanted != null && at >= 0 && more == ReadEnd.MORE && rows.none { valueText(it[at]) == wanted }) {
                            c.prepareStatement("select * from ${quoteIdentifier(table)} where ${quoteIdentifier(column!!)} = ?").use { ps ->
                                ps.setString(1, wanted)
                                ps.executeQuery().use { one -> if (one.next()) rows.add(0, Array(columns.size) { i -> ResultCursor.cell(one.getObject(i + 1)) }) }
                            }
                        }
                        Triple(columns, rows, more)
                    }
                }
            }) { r ->
                r.onSuccess { (columns, rows, end) ->
                    grid.setModel(GridModel(columns, rows), keepView = true)
                    // текущее значение поля: его строка выбирается и показывается сразу
                    if (wanted != null) {
                        val at = if (column == null) -1 else columns.indexOfFirst { it.name.equals(column, true) }
                        rows.indexOfFirst { at >= 0 && valueText(it[at]) == wanted }.takeIf { it >= 0 }?.let { grid.revealRow(it) }
                    }
                    grid.setInfo(rowsInfo(rows.size, end))
                    grid.partial = end != ReadEnd.END
                    moreButton.isEnabled = end == ReadEnd.MORE
                    allButton.isEnabled = end == ReadEnd.MORE
                }.onFailure { grid.setInfo(" "); store.fail(IllegalStateException(t("data.queryFailed", condition, errorMessage(it).lineSequence().first()))) }
            }
        }

        where.addActionListener { load() }
        // «Ещё порция» и «Прочитать все» увеличивают число строк и перечитывают таблицу (курсор между чтениями не держится)
        moreButton.addActionListener { limit = (limit + SettingsStore.current.fetchChunk).coerceAtMost(SettingsStore.current.maxResultRows); load() }
        allButton.addActionListener { limit = SettingsStore.current.maxResultRows; load() }
        grid.addLeading(moreButton)
        grid.addLeading(allButton)
        grid.table.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) { if (e.clickCount == 2 && grid.table.rowAtPoint(e.point) >= 0) accept() }
        })
        val top = JPanel(FlowLayout(FlowLayout.LEFT, 6, 6)).apply {
            add(Ui.iconButton("refresh", t("action.refresh"), null) { load() })
            add(where)
        }
        val ok = JButton(t("common.ok")).apply { addActionListener { accept() } }
        val cancel = JButton(t("common.cancel")).apply { addActionListener { dialog.dispose() } }
        val bottom = JPanel(BorderLayout()).apply {
            add(JLabel(hint).apply { border = BorderFactory.createEmptyBorder(0, 12, 0, 0); foreground = java.awt.Color.GRAY }, BorderLayout.WEST)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 8, 8)).apply { add(ok); add(cancel) }, BorderLayout.EAST)
        }
        dialog.contentPane.layout = BorderLayout()
        dialog.contentPane.add(top, BorderLayout.NORTH)
        dialog.contentPane.add(grid, BorderLayout.CENTER)
        dialog.contentPane.add(JPanel(BorderLayout()).apply { add(JSeparator(), BorderLayout.NORTH); add(bottom, BorderLayout.CENTER) }, BorderLayout.SOUTH)
        dialog.rootPane.defaultButton = ok
        dialog.rootPane.inputMap.put(KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), "close")
        dialog.rootPane.actionMap.put("close", object : AbstractAction() { override fun actionPerformed(e: java.awt.event.ActionEvent) = dialog.dispose() })
        dialog.setSize(900, minOf(620, (window?.height ?: 700) - 40))
        dialog.setLocationRelativeTo(window)
        load()
        dialog.isVisible = true
        return chosen
    }
}

