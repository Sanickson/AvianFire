package avianfire

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Font
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.KeyStroke
import javax.swing.SwingConstants
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableCellRenderer

class DepObject(val name: String, val typeCode: Int, val fields: List<String>)

class DepCategory(val kind: Kind, val objects: List<DepObject>)

/** Видимая строка дерева зависимостей. */
class DepRow(val level: Int, val kind: Kind?, val name: String, val isField: Boolean, val key: String, val childCount: Int, val ops: String, val es: Boolean = false) {
    val isCategory get() = level == 0 && kind != null
    val expandable get() = childCount > 0
    override fun toString() = name
}

/** Таблица-дерево: первая колонка раскрывается как дерево, колонки S U I D показывают операции над объектом. */
class DependencyTree(private val open: (Kind, String) -> Unit) : ZebraTable(DepModel()) {
    private val depModel get() = model as DepModel
    private val expanded = HashSet<String>()
    private var categories: List<DepCategory> = emptyList()
    private var ops: Map<String, String>? = null
    private var es: Set<String>? = null
    private var firstLoad = true

    init {
        selectionModel.selectionMode = javax.swing.ListSelectionModel.SINGLE_SELECTION
        autoCreateColumnsFromModel = true
        val tree = DepCellRenderer()
        columnModel.getColumn(0).cellRenderer = tree
        val letters = DepLetterRenderer()
        for (c in 1..5) columnModel.getColumn(c).apply { cellRenderer = letters; preferredWidth = 36; maxWidth = 60; minWidth = 30 }
        columnModel.getColumn(0).preferredWidth = 360
        showOps(false)
        showEs(false)

        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val row = rowAtPoint(e.point)
                if (row < 0 || columnAtPoint(e.point) != 0) return
                val r = depModel.rows[row]
                val arrowEnd = ARROW_START + r.level * INDENT + ARROW_WIDTH
                if (r.expandable && e.x < arrowEnd) toggle(row) else if (e.clickCount == 2) activate(row)
            }
        })
        for ((key, action) in listOf(KeyEvent.VK_ENTER to { activateSelected() }, KeyEvent.VK_RIGHT to { setExpanded(true) }, KeyEvent.VK_LEFT to { setExpanded(false) })) {
            val name = "avianfire.dep.$key"
            getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(key, 0), name)
            actionMap.put(name, object : AbstractAction() { override fun actionPerformed(e: java.awt.event.ActionEvent) = action() })
        }
        menu = { row ->
            val r = if (row >= 0) depModel.rows.getOrNull(row) else null
            listOfNotNull(
                if (r != null && !r.isCategory && r.kind != null) Ui.item(t("menu.open")) { activate(row) } else null,
            )
        }
    }

    fun setData(data: List<DepCategory>, ops: Map<String, String>?, es: Set<String>? = null) {
        categories = data
        this.ops = ops
        this.es = es
        if (firstLoad) { data.forEach { expanded += "c:${it.kind}" }; firstLoad = data.isEmpty() }
        rebuild()
    }

    fun setOps(ops: Map<String, String>?) { this.ops = ops; rebuild() }

    fun showOps(visible: Boolean) = showColumns(1..4, visible)

    fun showEs(visible: Boolean) = showColumns(5..5, visible)

    private fun showColumns(columns: IntRange, visible: Boolean) {
        for (c in columns) columnModel.getColumn(c).apply {
            if (visible) {
                // Сначала максимум: иначе минимум обрежется до нуля, а желаемая ширина после скрытия остаётся нулевой.
                maxWidth = 60; minWidth = 30; preferredWidth = 36; width = 36
            } else {
                minWidth = 0; maxWidth = 0
            }
        }
        tableHeader.resizingAllowed = true
        doLayout()
        revalidate()
        repaint()
    }

    private fun rebuild() {
        columnModel.getColumn(0).headerValue = "${t("col.object")} (${categories.sumOf { it.objects.size }})"
        tableHeader.repaint()
        val selectedKey = selectedRow.takeIf { it >= 0 }?.let { depModel.rows.getOrNull(it)?.key }
        val rows = ArrayList<DepRow>()
        for (cat in categories) {
            val ck = "c:${cat.kind}"
            rows += DepRow(0, cat.kind, cat.kind.title, false, ck, cat.objects.size, "")
            if (ck !in expanded) continue
            for (o in cat.objects) {
                val ok = "o:${cat.kind}:${o.name}"
                rows += DepRow(1, cat.kind, o.name, false, ok, o.fields.size, ops?.get("${o.typeCode}:${o.name}") ?: "", "${o.typeCode}:${o.name}" in es.orEmpty())
                if (ok !in expanded) continue
                o.fields.forEach { rows += DepRow(2, cat.kind, it, true, "f:${cat.kind}:${o.name}:$it", 0, ops?.get("f:${o.typeCode}:${o.name}:$it") ?: "") }
            }
        }
        if (rows.isEmpty()) rows += DepRow(0, null, t("deps.none"), false, "none", 0, "")
        depModel.rows = rows
        selectedKey?.let { k -> rows.indexOfFirst { it.key == k }.takeIf { it >= 0 }?.let { setRowSelectionInterval(it, it) } }
    }

    fun isOpen(r: DepRow) = r.key in expanded

    private fun toggle(row: Int) {
        val r = depModel.rows[row]
        if (!r.expandable) return
        if (!expanded.remove(r.key)) expanded += r.key
        rebuild()
        setRowSelectionInterval(row, row)
    }

    private fun setExpanded(on: Boolean) {
        val row = selectedRow.takeIf { it >= 0 } ?: return
        val r = depModel.rows[row]
        if (r.expandable && (r.key in expanded) != on) toggle(row)
        else if (!on && r.level > 0) {
            // Влево на дочерней строке: переход к родителю
            var p = row - 1
            while (p >= 0 && depModel.rows[p].level >= r.level) p--
            if (p >= 0) setRowSelectionInterval(p, p)
        }
    }

    private fun activateSelected() { selectedRow.takeIf { it >= 0 }?.let { activate(it) } }

    private fun activate(row: Int) {
        val r = depModel.rows.getOrNull(row) ?: return
        if (r.isCategory) { toggle(row); return }
        if (r.kind == null) return
        val objectName = if (r.isField) {
            var p = row - 1
            while (p >= 0 && depModel.rows[p].level >= r.level) p--
            depModel.rows.getOrNull(p)?.name ?: return
        } else r.name
        open(r.kind, objectName)
    }

    override fun headerTooltip(column: Int): String? = when (column) {
        in 1..4 -> t("deps.op.${"SUID"[column - 1]}")
        5 -> t("deps.dynamic.tip")
        else -> null
    }

    /** Подсказка только для текста, который не помещается; буквы операций расшифровываются. */
    override fun getToolTipText(event: MouseEvent): String? {
        val row = rowAtPoint(event.point)
        val column = columnAtPoint(event.point)
        if (row >= 0 && column == 5) return if (depModel.rows[row].es) t("deps.dynamic.tip") else null
        if (row < 0 || column !in 1..4) return super.getToolTipText(event)
        val r = depModel.rows[row]
        return if (r.ops.contains("SUID"[column - 1])) t("deps.op.${"SUID"[column - 1]}") else null
    }

    companion object {
        const val ARROW_START = 6
        const val INDENT = 18
        const val ARROW_WIDTH = 16
    }
}

class DepModel : AbstractTableModel() {
    var rows: List<DepRow> = emptyList()
        set(value) { field = value; fireTableDataChanged() }

    override fun getRowCount() = rows.size
    override fun getColumnCount() = 6
    override fun getColumnName(column: Int) = if (column == 0) t("col.object") else if (column == 5) "ES" else "SUID"[column - 1].toString()
    override fun getValueAt(rowIndex: Int, columnIndex: Int): Any? = when (columnIndex) {
        0 -> rows[rowIndex]
        5 -> rows[rowIndex].es
        else -> rows[rowIndex].ops.contains("SUID"[columnIndex - 1])
    }
}

private val opColors = mapOf('S' to Color(0x1A7F37), 'U' to Color(0xB35900), 'I' to Color(0x1A4FD6), 'D' to Color(0xC62828))

private class DepLetterRenderer : TableCellRenderer {
    private val label = JLabel("", SwingConstants.CENTER).apply { isOpaque = true; font = font.deriveFont(Font.BOLD) }
    override fun getTableCellRendererComponent(table: JTable, value: Any?, selected: Boolean, focus: Boolean, row: Int, column: Int): Component {
        val letter = if (column == 5) '✓' else "SUID"[column - 1]
        label.text = if (value == true) letter.toString() else ""
        label.foreground = if (selected) table.selectionForeground else opColors[letter] ?: Color(0x6F42C1)
        label.background = if (selected) table.selectionBackground else table.background
        return label
    }
}

private class DepCellRenderer : TableCellRenderer {
    private val arrow = JLabel().apply { horizontalAlignment = SwingConstants.CENTER; preferredSize = java.awt.Dimension(DependencyTree.ARROW_WIDTH, 16) }
    private val label = JLabel().apply { iconTextGap = 6 }
    // Отступ уровня задаётся отдельным пустым компонентом, а не рамкой: рамку у выбранной ячейки Swing/FlatLaf может подменить, и строка «уезжала» влево.
    private val spacer = JPanel().apply { isOpaque = false }
    private val left = JPanel(BorderLayout()).apply { isOpaque = false; add(spacer, BorderLayout.WEST); add(arrow, BorderLayout.CENTER) }
    // Рамку «ячейки с фокусом» FlatLaf навешивает на возвращаемую панель; здесь она не нужна (выбор виден по заливке), поэтому setBorder игнорируется.
    private val panel = object : JPanel(BorderLayout()) {
        override fun setBorder(border: javax.swing.border.Border?) {}
    }.apply {
        add(left, BorderLayout.WEST)
        add(label, BorderLayout.CENTER)
        add(JPanel().apply { isOpaque = false; preferredSize = java.awt.Dimension(4, 1) }, BorderLayout.EAST)
    }

    override fun getTableCellRendererComponent(table: JTable, value: Any?, selected: Boolean, focus: Boolean, row: Int, column: Int): Component {
        val r = value as DepRow
        val fg = if (selected) table.selectionForeground else table.foreground
        panel.background = if (selected) table.selectionBackground else table.background
        spacer.preferredSize = java.awt.Dimension(DependencyTree.ARROW_START + r.level * DependencyTree.INDENT, 1)
        arrow.text = when {
            !r.expandable -> ""
            (table as DependencyTree).isOpen(r) -> "▾"
            else -> "▸"
        }
        arrow.foreground = if (selected) fg else Color.GRAY
        label.icon = when {
            r.isField -> Icons.column()
            r.kind != null -> Icons.of(r.kind)
            else -> null
        }
        label.foreground = fg
        if (r.isCategory) {
            val color = if (selected) "inherit" else "#1a4fd6"
            label.text = "<html><b>${esc(r.name)}</b> <font color='$color'>(${r.childCount})</font></html>"
        } else if (r.childCount > 0) {
            val color = if (selected) "inherit" else "#1a4fd6"
            label.text = "<html>${esc(r.name)} <font color='$color'>(${r.childCount})</font></html>"
        } else {
            label.text = r.name
        }
        label.font = table.font
        return panel
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
