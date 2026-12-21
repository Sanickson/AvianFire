package avianfire

import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.TableRowSorter

/** Модель только для чтения: заголовки и готовые строки. */
class ReadOnlyModel(private val columns: List<String>, rows: List<List<Any?>> = emptyList(), private val columnClasses: Map<Int, Class<*>> = emptyMap()) : AbstractTableModel() {
    var rows: List<List<Any?>> = rows
        set(value) { field = value; fireTableDataChanged() }

    override fun getRowCount() = rows.size
    override fun getColumnCount() = columns.size
    override fun getColumnName(column: Int) = columns[column]
    override fun getValueAt(rowIndex: Int, columnIndex: Int): Any? = rows[rowIndex].getOrNull(columnIndex)
    override fun getColumnClass(columnIndex: Int): Class<*> =
        columnClasses[columnIndex] ?: rows.firstOrNull()?.getOrNull(columnIndex)?.javaClass ?: String::class.java
}

/** Таблица с сеткой, чередованием строк и жирными заголовками: пустые ячейки не сливаются. */
open class ZebraTable(model: javax.swing.table.TableModel) : JTable(model) {
    private val stripe = Color(0xF4F7FB)

    /** Свои пункты контекстного меню для строки (null в списке: разделитель). Копирование добавляется всегда. */
    var menu: ((row: Int) -> List<javax.swing.JMenuItem?>)? = null

    /** То же, но с известной ячейкой (строка и столбец в координатах таблицы; -1, если щёлкнули мимо ячеек). */
    var cellMenu: ((row: Int, column: Int) -> List<javax.swing.JMenuItem?>)? = null

    /** Свои пункты копирования вместо стандартных «Копировать ячейку / строку / всё». */
    var copyMenu: ((row: Int, column: Int) -> List<javax.swing.JMenuItem?>)? = null

    /** Горячие клавиши действий над элементами таблицы; работают, когда в таблице фокус и она не в режиме правки ячейки. */
    var hot: Map<HotkeyAction, () -> Unit> = emptyMap()

    override fun processKeyBinding(ks: javax.swing.KeyStroke, e: java.awt.event.KeyEvent, condition: Int, pressed: Boolean): Boolean {
        // Enter начинает правку выбранной ячейки (по умолчанию он просто двигает выделение вниз)
        if (pressed && condition == WHEN_FOCUSED && !isEditing && ks.keyCode == java.awt.event.KeyEvent.VK_ENTER && ks.modifiers == 0 &&
            selectedRow >= 0 && selectedColumn >= 0 && isCellEditable(selectedRow, selectedColumn)
        ) {
            startEditing(selectedRow, selectedColumn)
            return true
        }
        if (pressed && condition == WHEN_FOCUSED && hot.isNotEmpty() && !isEditing) {
            for ((action, run) in hot) {
                if (Hotkeys.stroke(action) == ks || (action == HotkeyAction.ITEM_DELETE && Hotkeys.isDeleteAlias(ks))) { run(); return true }
            }
        }
        return super.processKeyBinding(ks, e, condition, pressed)
    }

    init {
        addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mousePressed(e: java.awt.event.MouseEvent) = maybeShowMenu(e)
            override fun mouseReleased(e: java.awt.event.MouseEvent) = maybeShowMenu(e)
        })
        setShowGrid(true)
        gridColor = Color(0xD5DAE1)
        rowHeight = 22
        intercellSpacing = Dimension(1, 1)
        fillsViewportHeight = true
        tableHeader.font = tableHeader.font.deriveFont(Font.BOLD)
    }

    init {
        javax.swing.ToolTipManager.sharedInstance().registerComponent(this)
    }

    private fun maybeShowMenu(e: java.awt.event.MouseEvent) {
        if (!e.isPopupTrigger) return
        val row = rowAtPoint(e.point)
        val column = columnAtPoint(e.point)
        if (row >= 0 && !isRowSelected(row)) setRowSelectionInterval(row, row)
        val popup = javax.swing.JPopupMenu()
        val own = menu?.invoke(row).orEmpty().let { first ->
            val second = cellMenu?.invoke(row, column).orEmpty()
            if (first.isNotEmpty() && second.isNotEmpty()) first + listOf(null) + second else first + second
        }
        own.forEach { if (it == null) popup.addSeparator() else popup.add(it) }
        if (own.isNotEmpty()) popup.addSeparator()
        val copy = copyMenu
        if (copy != null) {
            copy(row, column).forEach { if (it == null) popup.addSeparator() else popup.add(it) }
        } else {
        if (row >= 0 && column >= 0) {
            popup.add(Ui.item(t("copy.cell")) { Ui.copyToClipboard(getValueAt(row, column)?.toString().orEmpty()) })
            popup.add(Ui.item(t("copy.row")) { Ui.copyToClipboard((0 until columnCount).joinToString("\t") { getValueAt(row, it)?.toString().orEmpty() }) })
        }
        popup.add(Ui.item(t("copy.all")) {
            val header = (0 until columnCount).joinToString("\t") { getColumnName(it).replace(Regex("<[^>]*>"), "") }
            val rows = (0 until rowCount).joinToString("\n") { r -> (0 until columnCount).joinToString("\t") { getValueAt(r, it)?.toString().orEmpty() } }
            Ui.copyToClipboard("$header\n$rows")
        })
        }
        popup.show(e.component, e.x, e.y)
    }

    /** Выделяет ячейку, ставит в неё курсор и начинает правку. */
    fun startEditing(row: Int, column: Int) {
        changeSelection(row, column, false, false)
        requestFocusInWindow()
        if (editCellAt(row, column)) {
            javax.swing.SwingUtilities.invokeLater { (editorComponent as? javax.swing.JComponent)?.requestFocusInWindow() }
        }
    }

    /** Подсказка с полным текстом ячейки, если она не помещается в колонку. */
    override fun getToolTipText(event: java.awt.event.MouseEvent): String? {
        val row = rowAtPoint(event.point)
        val column = columnAtPoint(event.point)
        if (row < 0 || column < 0) return null
        val value = getValueAt(row, column) ?: return null
        if (value is Boolean || value is javax.swing.Icon) return null
        val needed = prepareRenderer(getCellRenderer(row, column), row, column).preferredSize.width
        if (needed <= getCellRect(row, column, false).width) return null
        return tooltipText(value.toString())
    }

    override fun createDefaultTableHeader(): javax.swing.table.JTableHeader = object : javax.swing.table.JTableHeader(columnModel) {
        override fun getToolTipText(event: java.awt.event.MouseEvent): String? {
            val index = columnAtPoint(event.point)
            if (index < 0) return null
            this@ZebraTable.headerTooltip(index)?.let { return it }
            val column = columnModel.getColumn(index)
            val raw = column.headerValue?.toString() ?: return null
            val needed = defaultRenderer.getTableCellRendererComponent(this@ZebraTable, column.headerValue, false, false, -1, index).preferredSize.width
            val plain = if (raw.contains("<s>NULL")) "NOT NULL" else raw.replace(Regex("<[^>]*>"), "")
            return if (needed > column.width || raw.contains("<s>NULL")) tooltipText(plain) else null
        }
    }

    /** Своя подсказка для заголовка колонки; null: обычная (полный текст, если он усечён). */
    protected open fun headerTooltip(column: Int): String? = null

    private fun tooltipText(text: String): String {
        val escaped = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\n", "<br>")
        return if (text.length > 70) "<html><div style='width:420px'>$escaped</div></html>" else "<html>$escaped</html>"
    }

    override fun prepareRenderer(renderer: javax.swing.table.TableCellRenderer, row: Int, column: Int): Component {
        val c = super.prepareRenderer(renderer, row, column)
        if (!isRowSelected(row)) c.background = if (row % 2 == 1) stripe else background
        // Текущая ячейка (в которую попадёт правка и ввод): рамка цветом акцента и более светлый фон, чем у остальной выделенной строки.
        if (isRowSelected(row) && row == selectionModel.leadSelectionIndex && column == columnModel.selectionModel.leadSelectionIndex && c is javax.swing.JComponent) {
            val accent = javax.swing.UIManager.getColor("Component.focusColor") ?: Color(0x2F6FDE)
            c.border = javax.swing.BorderFactory.createLineBorder(accent, 2)
            val base = c.background
            c.background = Color((base.red + 255) / 2, (base.green + 255) / 2, (base.blue + 255) / 2)
            c.foreground = foreground
        }
        return c
    }
}

object Ui {
    /**
     * Владелец для модального окна первого уровня (открывается из главного окна). На macOS такое окно создаётся без владельца: тогда корнем
     * цепочки вложенных окон (диалог → диалог) служит оно само, а не главное окно. Иначе при открытии вложенного окна JDK сначала выводит наверх
     * корневого владельца (главное окно), потом снова поднимает дочерние, и родительский диалог изредка (около 2% открытий) пропадает на 1–2 кадра.
     * Вложенные окна по-прежнему принадлежат родителю-диалогу, положение по центру родителя задаётся [java.awt.Window.setLocationRelativeTo].
     * Проверено на macOS 27 (JDK 17 и 21): стенд из 200 открытий, 4 мигания против 0; порядок окон после Dock, переключения рабочих столов, клики
     * по заблокированным окнам и полноэкранный режим главного окна в порядке. На других ОС владелец остаётся прежним: там этой проблемы нет, а окна
     * без владельца ведут себя иначе (панель задач, поверх владельца), и это не проверялось.
     */
    fun modalOwner(parent: java.awt.Window?): java.awt.Window? =
        if (parent is java.awt.Frame && System.getProperty("os.name").startsWith("Mac")) { AppFront.install(); null } else parent

    /** Таблица с сортировкой по заголовку и одиночным выбором строки. */
    /** Кнопка с подсказкой «Название (клавиши)». */
    fun hotButton(text: String, hotkey: HotkeyAction, action: () -> Unit) = HotButton(text, hotkey).apply { addActionListener { action() } }

    private val textIcons: Map<String, String> by lazy {
        mapOf(
            t("action.add") to "add", t("action.edit") to "edit", t("action.delete") to "delete", t("menu.moveUp") to "up", t("menu.moveDown") to "down",
            t("action.apply") to "commit", t("action.refresh") to "refresh", t("menu.refresh") to "refresh", t("copy.cell") to "copy", t("copy.row") to "copy", t("copy.all") to "copy",
            t("menu.copyName") to "copy", t("history.copySql") to "copy", t("action.copy") to "copy", t("action.open") to "open", t("menu.open") to "open",
            t("action.save") to "save", t("action.compile") to "compile", t("routine.run") to "run", t("sql.run") to "run", t("sql.stop") to "stop",
            t("sql.commit") to "commit", t("sql.rollback") to "rollback", t("menu.dropObject") to "delete", t("menu.removeFromList") to "delete",
            t("menu.deleteFolder") to "delete", t("menu.properties") to "edit", t("menu.rename") to "edit", t("monitor.kill") to "delete",
            t("menu.registerDb") to "register-db", t("menu.createDb") to "create-db", t("menu.newFolder") to "new-folder",
            t("menu.newEditor") to "sql", t("menu.newScript") to "script", t("menu.selectStar") to "sql",
            t("menu.connectOpen") to "connect", t("menu.openProject") to "open-db", t("menu.disconnect") to "disconnect", t("menu.cloneDb") to "copy",
        )
    }

    /** Значок действия по тексту кнопки или пункта меню (ведущие символы вроде ▶ отбрасываются). */
    fun iconFor(text: String): javax.swing.Icon? =
        textIcons[text.replace(Regex("^[^\\p{L}\\p{N}]+"), "").trim()]?.let { Icons.action(it) }

    /** Кнопка только со значком и подсказкой «Название (клавиши)». */
    fun iconButton(icon: String, label: String, hotkey: HotkeyAction?, action: () -> Unit) = HotButton("", hotkey, label).apply {
        this.icon = Icons.action(icon)
        addActionListener { action() }
    }

    /** Плоская кнопка панели инструментов со значком увеличенного размера (как в шапке редактора процедур); [detail] идёт в подсказку под названием. */
    fun toolButton(icon: String, tip: String, hotkey: HotkeyAction? = null, detail: String? = null, action: () -> Unit): HotButton =
        iconButton(icon, tip, hotkey, action).apply {
            this.icon = Icons.large(icon)
            tipDetail = detail
            putClientProperty(com.formdev.flatlaf.FlatClientProperties.BUTTON_TYPE, com.formdev.flatlaf.FlatClientProperties.BUTTON_TYPE_TOOLBAR_BUTTON)
            isFocusable = false
        }

    /** Поле пароля с кнопкой «показать пароль» справа (глаз во FlatLaf). */
    fun passwordField(columns: Int = 0, text: String = ""): javax.swing.JPasswordField =
        javax.swing.JPasswordField(text, columns).apply {
            putClientProperty(com.formdev.flatlaf.FlatClientProperties.STYLE, "showRevealButton: true")
            // Swing по умолчанию запрещает копирование и вырезание из поля пароля; здесь пароль можно скопировать (Cmd+C)
            putClientProperty("JPasswordField.cutCopyAllowed", true)
        }

    fun item(text: String, hotkey: HotkeyAction? = null, action: () -> Unit) = javax.swing.JMenuItem(text).apply {
        iconFor(text)?.let { icon = it }
        if (hotkey != null) accelerator = Hotkeys.stroke(hotkey)
        addActionListener { action() }
    }

    fun table(model: javax.swing.table.TableModel, resizeOff: Boolean = false): ZebraTable = ZebraTable(model).apply {
        selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
        autoCreateRowSorter = false
        rowSorter = TableRowSorter(model)
        fillsViewportHeight = true
        autoResizeMode = if (resizeOff) JTable.AUTO_RESIZE_OFF else JTable.AUTO_RESIZE_SUBSEQUENT_COLUMNS
    }

    /**
     * Подгоняет ширину столбцов под значения ячеек (первые [sample] строк), не шире [maxWidth]. При [includeHeader] = false
     * заголовок не учитывается и может обрезаться. Столбцы из [capToHeader] не шире своего заголовка.
     */
    fun fitColumns(table: JTable, maxWidth: Int = 420, sample: Int = 300, capToHeader: Set<Int> = emptySet(), includeHeader: Boolean = true) {
        for (c in 0 until table.columnCount) {
            val column = table.columnModel.getColumn(c)
            val header = table.tableHeader.defaultRenderer.getTableCellRendererComponent(table, column.headerValue, false, false, -1, c).preferredSize.width
            var content = 0
            for (r in 0 until minOf(table.rowCount, sample)) {
                content = maxOf(content, table.prepareRenderer(table.getCellRenderer(r, c), r, c).preferredSize.width)
            }
            var width = if (includeHeader) maxOf(header, content) else content
            if (c in capToHeader) width = minOf(width, header)
            column.preferredWidth = (width + 14).coerceIn(30, maxWidth)
        }
    }

    /** Разделитель панелей без точек-«ползунка» и собственной рамки: двигать можно за узкий промежуток между областями. */
    fun quietDivider(split: javax.swing.JSplitPane) {
        split.putClientProperty(com.formdev.flatlaf.FlatClientProperties.STYLE, "style: plain")
        split.dividerSize = 3
        split.border = null
    }

    /** Вкладки в виде карточек с рамкой: чётко видно, что это вкладки. */
    fun cardTabs(tabs: javax.swing.JTabbedPane) {
        tabs.putClientProperty(com.formdev.flatlaf.FlatClientProperties.TABBED_PANE_TAB_TYPE, com.formdev.flatlaf.FlatClientProperties.TABBED_PANE_TAB_TYPE_CARD)
        tabs.putClientProperty(com.formdev.flatlaf.FlatClientProperties.TABBED_PANE_MINIMUM_TAB_WIDTH, 84)
        // внутренние вкладки редакторов красятся в цвет метки базы, в панели которой лежат (при добавлении и переносе в другую базу)
        tabs.putClientProperty(CARD_TABS, true)
        tabs.addHierarchyListener { e ->
            if (e.changeFlags and (java.awt.event.HierarchyEvent.PARENT_CHANGED or java.awt.event.HierarchyEvent.DISPLAYABILITY_CHANGED).toLong() != 0L) markTabs(tabs)
        }
    }

    /** Клиентское свойство панели вкладок базы (`DbTabs`): запись базы, чья метка красит вкладки внутри неё. */
    const val DB_ENTRY = "avianfire.dbEntry"
    private const val CARD_TABS = "avianfire.cardTabs"
    private const val MARK_STYLE = "avianfire.markStyle"

    /** Линия выбранной вкладки в цвет метки базы, в чьей панели лежат вкладки (без метки яркая линия темы; один цвет и при фокусе на заголовках, и без него); вне панели базы остаётся как в теме. */
    fun markTabs(tabs: javax.swing.JTabbedPane) {
        var c: java.awt.Container? = tabs.parent
        var entry: DbEntry? = null
        while (c != null && entry == null) {
            entry = (c as? javax.swing.JComponent)?.getClientProperty(DB_ENTRY) as? DbEntry
            c = c.parent
        }
        if (entry == null) return
        val hex = String.format("#%06X", RunStripe.colorFor(entry).rgb and 0xFFFFFF)
        val style: String? = "underlineColor: $hex; inactiveUnderlineColor: $hex"
        if (tabs.getClientProperty(MARK_STYLE) == (style ?: "")) return
        tabs.putClientProperty(MARK_STYLE, style ?: "")
        tabs.putClientProperty(com.formdev.flatlaf.FlatClientProperties.STYLE, style)
        tabs.updateUI()
        tabs.repaint()
    }

    /** Перекрашивает все внутренние вкладки внутри [root] (метка базы изменилась). */
    fun markTabsIn(root: java.awt.Container) {
        for (child in root.components) {
            if (child is javax.swing.JTabbedPane && child.getClientProperty(CARD_TABS) == true) markTabs(child)
            if (child is java.awt.Container) markTabsIn(child)
        }
    }

    /** Высота (видимой части) вкладок: у вкладок открытых объектов и у внутренних вкладок редакторов одна, как у кнопок баз над ними. */
    const val TAB_HEIGHT = 30

    /** Привести высоту вкладок к [TAB_HEIGHT] (внутренние отступы остаются стандартными). */
    fun matchTabHeight(tabs: javax.swing.JTabbedPane) {
        tabs.putClientProperty(com.formdev.flatlaf.FlatClientProperties.TABBED_PANE_TAB_HEIGHT, TAB_HEIGHT)
    }

    /** Небольшой отступ слева у первой вкладки: ряд вкладок не упирается в левую границу, линия под вкладками идёт от самого края. */
    fun indentFirstTab(tabs: javax.swing.JTabbedPane) {
        tabs.putClientProperty(com.formdev.flatlaf.FlatClientProperties.TABBED_PANE_TAB_AREA_INSETS, java.awt.Insets(0, 6, 0, 0))
    }

    fun buttons(vararg buttons: JComponent): JPanel = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4)).apply { buttons.forEach { add(it) } }

    fun button(text: String, action: () -> Unit) = JButton(text).apply { iconFor(text)?.let { icon = it; iconTextGap = 6 }; addActionListener { action() } }

    /** Индекс выделенной строки в модели (с учётом сортировки) или -1. */
    fun selectedModelRow(table: JTable): Int = table.selectedRow.let { if (it < 0) -1 else table.convertRowIndexToModel(it) }

    fun copyToClipboard(text: String) = Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)

    /** Список с множественным выбором столбцов; выбранные идут в порядке списка. */
    fun columnPicker(items: List<String>, selected: Collection<String> = emptyList()): JList<String> =
        JList(items.toTypedArray()).apply {
            selectionMode = ListSelectionModel.MULTIPLE_INTERVAL_SELECTION
            val idx = items.withIndex().filter { it.value in selected }.map { it.index }.toIntArray()
            selectedIndices = idx
            visibleRowCount = 8
        }

    /** Отображает null серым и курсивом. */
    object NullAwareRenderer : DefaultTableCellRenderer() {
        private fun readResolve(): Any = NullAwareRenderer

        override fun getTableCellRendererComponent(
            table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int,
        ): Component {
            super.getTableCellRendererComponent(table, value ?: "[null]", isSelected, hasFocus, row, column)
            if (value == null) {
                font = table.font.deriveFont(Font.ITALIC)
                if (!isSelected) foreground = Color.GRAY
            } else {
                font = table.font
            }
            return this
        }
    }
}

/** Изменяемая таблица строк для ленивого режима и мелких диалогов. Последние [hidden] ячеек строки скрыты. */
class RowsModel(private val cols: List<String>, private val boolCols: Set<Int> = emptySet(), private val hidden: Int = 0) : AbstractTableModel() {
    val rows = ArrayList<Array<Any?>>()
    var onChange: (() -> Unit)? = null

    override fun getRowCount() = rows.size
    override fun getColumnCount() = cols.size
    override fun getColumnName(column: Int) = cols[column]
    override fun getColumnClass(columnIndex: Int): Class<*> = if (columnIndex in boolCols) Boolean::class.javaObjectType else String::class.java
    override fun isCellEditable(rowIndex: Int, columnIndex: Int) = true
    override fun getValueAt(rowIndex: Int, columnIndex: Int): Any? = rows[rowIndex][columnIndex]

    override fun setValueAt(aValue: Any?, rowIndex: Int, columnIndex: Int) {
        rows[rowIndex][columnIndex] = aValue
        fireTableCellUpdated(rowIndex, columnIndex)
        onChange?.invoke()
    }

    fun newRow(vararg cells: Any?): Array<Any?> = arrayOfNulls<Any?>(cols.size + hidden).also { cells.forEachIndexed { i, c -> it[i] = c } }

    fun set(items: List<Array<Any?>>) {
        rows.clear(); rows.addAll(items)
        fireTableDataChanged()
    }

    fun add(row: Array<Any?>) {
        rows += row
        fireTableRowsInserted(rows.size - 1, rows.size - 1)
        onChange?.invoke()
    }

    fun removeAt(i: Int) {
        rows.removeAt(i)
        fireTableRowsDeleted(i, i)
        onChange?.invoke()
    }

    fun move(i: Int, delta: Int): Int {
        val j = i + delta
        if (j < 0 || j >= rows.size) return i
        val r = rows.removeAt(i)
        rows.add(j, r)
        fireTableDataChanged()
        onChange?.invoke()
        return j
    }
}

/**
 * Окно первого уровня на macOS создаётся без владельца ([Ui.modalOwner]), поэтому оно не связано с главным окном, и при возврате приложения на
 * передний план (клик по диалогу, Dock, Cmd+Tab) macOS поднимает только его, а главное окно остаётся позади других приложений. Здесь при возврате
 * приложения на передний план главное окно поднимается первым, затем диалог первого уровня и его вложенные окна (родитель, потом дети),
 * то есть порядок такой же, как был при связи владельцем. Действует только пока открыт такой диалог.
 */
private object AppFront {
    private var installed = false

    fun install() {
        if (installed) return
        installed = true
        val desktop = runCatching { if (java.awt.Desktop.isDesktopSupported()) java.awt.Desktop.getDesktop() else null }.getOrNull() ?: return
        if (!desktop.isSupported(java.awt.Desktop.Action.APP_EVENT_FOREGROUND)) return
        desktop.addAppEventListener(object : java.awt.desktop.AppForegroundListener {
            override fun appRaisedToForeground(e: java.awt.desktop.AppForegroundEvent) { javax.swing.SwingUtilities.invokeLater { bringTogether() } }
            override fun appMovedToBackground(e: java.awt.desktop.AppForegroundEvent) {}
        })
    }

    private fun bringTogether() {
        val windows = java.awt.Window.getWindows().filter { it.isShowing }
        // диалог первого уровня: модальный, владелец не показан на экране (нет владельца или скрытый общий)
        val roots = windows.filterIsInstance<javax.swing.JDialog>().filter { it.isModal && it.owner?.isShowing != true }
        if (roots.isEmpty()) return
        val frames = windows.filterIsInstance<java.awt.Frame>()
        for (f in frames) runCatching { f.toFront() }
        for (d in roots) raiseTree(d)
    }

    private fun raiseTree(w: java.awt.Window) {
        runCatching { w.toFront() }
        for (child in w.ownedWindows) if (child.isShowing) raiseTree(child)
    }
}
