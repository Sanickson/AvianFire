package avianfire

import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.AbstractCellEditor
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.JTree
import javax.swing.JWindow
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.event.TreeWillExpandListener
import javax.swing.table.TableCellEditor
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreeCellRenderer
import javax.swing.tree.TreePath

/** Откуда окно выбора берёт данные. */
interface RefSource {
    fun domains(): List<DomainInfo>

    /** Перечитывает домены, если список мог устареть; [done] вызывается в потоке интерфейса. По умолчанию ничего не делает. */
    fun refreshDomains(done: () -> Unit) = done()
    fun tables(): List<String>
    fun tableDescription(table: String): String
    /** Столбцы таблицы или представления; [done] вызывается в потоке интерфейса. */
    fun columns(table: String, done: (List<ColumnInfo>) -> Unit)
}

private class TableNode(val name: String, val description: String) { override fun toString() = name }

private class ColumnNode(val table: String, val column: ColumnInfo) { override fun toString() = column.name }

/**
 * Редактор ячейки «Домен/Столбец»: текстовое поле и кнопка, открывающая под ячейкой окно с вкладками «Домен» и
 * «Столбец таблицы». Выбор столбца включает TYPE OF; выбор домена оставляет флажок как есть.
 */
class RefPickerEditor(
    /** Вызывается с номером строки модели, когда выбран столбец таблицы (включить TYPE OF). */
    private val onColumnPicked: (Int) -> Unit,
    private val source: RefSource,
    /** Только вкладка «Домен»; окно выбора открывается сразу при начале правки ячейки. */
    private val domainsOnly: Boolean = false,
) : AbstractCellEditor(), TableCellEditor {
    private val field = JTextField()
    private val button = JButton("▾").apply { isFocusable = false; margin = java.awt.Insets(0, 6, 0, 6) }
    private val panel = JPanel(BorderLayout()).apply { add(field, BorderLayout.CENTER); add(button, BorderLayout.EAST) }
    private var row = -1
    private var window: JWindow? = null
    private var table: JTable? = null

    init {
        button.addActionListener { showPicker() }
        field.addActionListener { stopCellEditing() }
        field.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_F4 || (e.keyCode == KeyEvent.VK_DOWN && e.isAltDown)) { showPicker(); e.consume() }
            }
        })
    }

    override fun getCellEditorValue(): Any = field.text.trim()

    override fun getTableCellEditorComponent(table: JTable, value: Any?, isSelected: Boolean, row: Int, column: Int): Component {
        this.table = table
        this.row = table.convertRowIndexToModel(row)
        field.text = value as? String ?: ""
        if (domainsOnly) SwingUtilities.invokeLater { if (window == null) showPicker() }
        return panel
    }

    override fun cancelCellEditing() { closePicker(); super.cancelCellEditing() }

    private fun closePicker() { window?.dispose(); window = null }

    private fun pick(ref: String, column: Boolean) {
        if (column && row >= 0) onColumnPicked(row)
        field.text = ref
        closePicker()
        stopCellEditing()
        // Окно выбора было отдельным окном: после его закрытия фокус надо вернуть в таблицу, иначе стрелки уходят на вкладки диалога.
        table?.let { tbl -> SwingUtilities.invokeLater { tbl.requestFocusInWindow() } }
    }

    private fun showPicker() {
        if (window != null) return closePicker()
        val owner = SwingUtilities.getWindowAncestor(panel)
        val filter = JTextField().apply { putClientProperty(com.formdev.flatlaf.FlatClientProperties.PLACEHOLDER_TEXT, t("explorer.filter")) }

        // вкладка «Домен»
        val domainModel = ReadOnlyModel(listOf(t("field.tab.domain"), t("col.type"), t("col.description")))
        val domainTable = Ui.table(domainModel, resizeOff = true)
        fun fillDomains() {
            val needle = filter.text.trim().lowercase()
            // Поиск по имени, типу и описанию домена.
            domainModel.rows = source.domains().filter { needle.isEmpty() || it.name.lowercase().contains(needle) || it.typeText.lowercase().contains(needle) || it.description.orEmpty().lowercase().contains(needle) }.map { listOf(it.name, it.typeText, it.description.orEmpty()) }
            Ui.fitColumns(domainTable, maxWidth = 260, includeHeader = false)
        }
        fun pickDomain() {
            // Без выбранной строки берётся первая найденная: ввёл часть имени и Enter.
            val r = domainTable.selectedRow.takeIf { it >= 0 } ?: 0.takeIf { domainTable.rowCount > 0 } ?: return
            pick(quoteIdentifier(domainModel.rows[domainTable.convertRowIndexToModel(r)][0] as String), column = false)
        }
        domainTable.addMouseListener(object : MouseAdapter() { override fun mouseClicked(e: MouseEvent) { if (e.clickCount == 2) pickDomain() } })

        // вкладка «Столбец таблицы»
        val root = DefaultMutableTreeNode()
        val treeModel = DefaultTreeModel(root)
        val tree = JTree(treeModel).apply { isRootVisible = false; showsRootHandles = true; rowHeight = 22 }
        val loading = "…"
        fun fillTables() {
            val needle = filter.text.trim().lowercase()
            root.removeAllChildren()
            source.tables().filter { needle.isEmpty() || it.lowercase().contains(needle) }.forEach { name ->
                root.add(DefaultMutableTreeNode(TableNode(name, source.tableDescription(name))).also { it.add(DefaultMutableTreeNode(loading)) })
            }
            treeModel.reload()
        }
        tree.addTreeWillExpandListener(object : TreeWillExpandListener {
            override fun treeWillExpand(event: javax.swing.event.TreeExpansionEvent) {
                val node = event.path.lastPathComponent as? DefaultMutableTreeNode ?: return
                val table = (node.userObject as? TableNode)?.name ?: return
                if (node.childCount == 1 && (node.firstChild as DefaultMutableTreeNode).userObject == loading) {
                    source.columns(table) { columns ->
                        node.removeAllChildren()
                        columns.forEach { node.add(DefaultMutableTreeNode(ColumnNode(table, it), false)) }
                        treeModel.nodeStructureChanged(node)
                    }
                }
            }

            override fun treeWillCollapse(event: javax.swing.event.TreeExpansionEvent) = Unit
        })
        tree.cellRenderer = TreeCellRenderer { t, value, selected, _, _, _, _ ->
            val data = (value as? DefaultMutableTreeNode)?.userObject
            val name = JLabel(data.toString()).apply { preferredSize = Dimension(230, 20) }
            val type = JLabel((data as? ColumnNode)?.column?.typeText.orEmpty()).apply { preferredSize = Dimension(150, 20) }
            val desc = JLabel(when (data) { is TableNode -> data.description; is ColumnNode -> data.column.description.orEmpty(); else -> "" }).apply { preferredSize = Dimension(260, 20) }
            if (data is TableNode) name.icon = Icons.of(Kind.TABLES)
            if (data is ColumnNode) name.icon = Icons.column()
            JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
                isOpaque = true
                background = if (selected) t.let { javax.swing.UIManager.getColor("Tree.selectionBackground") } else t.background
                foreground = if (selected) javax.swing.UIManager.getColor("Tree.selectionForeground") else t.foreground
                listOf(name, type, desc).forEach { it.foreground = foreground; add(it) }
            }
        }
        fun pickColumn() {
            val node = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? ColumnNode ?: return
            pick("${quoteIdentifier(node.table)}.${quoteIdentifier(node.column.name)}", column = true)
        }
        tree.addMouseListener(object : MouseAdapter() { override fun mouseClicked(e: MouseEvent) { if (e.clickCount == 2) pickColumn() } })

        val tabs = JTabbedPane().also { Ui.cardTabs(it) }
        tabs.addTab(t("field.tab.domain"), JScrollPane(domainTable))
        if (!domainsOnly) tabs.addTab(t("lazy.tableColumn"), JScrollPane(tree))
        fillDomains(); if (!domainsOnly) fillTables()
        filter.document.addDocumentListener(object : DocumentListener {
            private fun changed() { fillDomains(); if (!domainsOnly) fillTables() }
            override fun insertUpdate(e: DocumentEvent) = changed()
            override fun removeUpdate(e: DocumentEvent) = changed()
            override fun changedUpdate(e: DocumentEvent) = Unit
        })
        val keys = object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                when (e.keyCode) {
                    KeyEvent.VK_ESCAPE -> { closePicker(); SwingUtilities.invokeLater { field.requestFocusInWindow() }; e.consume() }
                    KeyEvent.VK_DOWN -> if (e.source === filter && tabs.selectedIndex == 0 && domainTable.rowCount > 0) {
                        domainTable.requestFocusInWindow()
                        if (domainTable.selectedRow < 0) domainTable.setRowSelectionInterval(0, 0)
                        e.consume()
                    }
                    KeyEvent.VK_ENTER -> { if (tabs.selectedIndex == 0) pickDomain() else pickColumn(); e.consume() }
                }
            }
        }
        listOf(filter, domainTable, tree).forEach { it.addKeyListener(keys) }

        val content = JPanel(BorderLayout(0, 4)).apply {
            border = BorderFactory.createLineBorder(java.awt.Color.GRAY)
            add(
                if (domainsOnly) JPanel(BorderLayout(6, 0)).apply {
                    add(filter, BorderLayout.CENTER)
                    add(JButton(t("field.domain.clear")).apply { isFocusable = false; addActionListener { pick("", column = false) } }, BorderLayout.EAST)
                } else filter,
                BorderLayout.NORTH,
            )
            add(tabs, BorderLayout.CENTER)
            preferredSize = Dimension(720, 360)
        }
        val w = JWindow(owner).apply {
            focusableWindowState = true
            contentPane = content
            pack()
            val p = panel.locationOnScreen
            setLocation(p.x, p.y + panel.height)
        }
        w.addWindowFocusListener(object : WindowAdapter() {
            override fun windowLostFocus(e: WindowEvent) { if (window === w) { closePicker() } }
        })
        window = w
        w.isVisible = true
        filter.requestFocusInWindow()
        source.refreshDomains { if (window === w) fillDomains() }
    }
}
