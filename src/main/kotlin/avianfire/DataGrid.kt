package avianfire

import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import java.awt.Graphics
import javax.swing.RowSorter
import javax.swing.SortOrder
import javax.swing.SwingUtilities
import javax.swing.table.TableColumn
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.table.TableRowSorter

/** Ширина столбца галочек: в подвале под ним помещается число отмеченных строк. */
private const val CHECK_WIDTH = 52

/**
 * Таблица данных: типизированная модель [GridModel], форматы по настройкам, сортировка по заголовку с учётом типа,
 * локальный фильтр (быстрый поиск по всем столбцам и условия по столбцам; действуют только на уже загруженные строки).
 * Дальше сюда добавляются футер с итогами, группировка и правка ячеек.
 */
/** Чем строки находятся при правке; [NONE]: ключ не получен, правка недоступна. */
internal enum class RowKeyMode { PK, DBKEY, NONE }

/** Непрочитанный остаток запроса для выгрузки «до конца»: [available] есть ли он (курсор открыт и свободен), [open] берёт курсор на время записи. */
class RemainingRows(val available: () -> Boolean, val open: () -> RowTail?)

class DataGrid : JPanel(BorderLayout()) {
    val table: ZebraTable = object : ZebraTable(GridModel(emptyList())) {
        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            paintGroupRows(g)
        }

        // таблица не уже окна: строки групп и фон идут до правого края, а не обрываются на последнем столбце
        override fun getScrollableTracksViewportWidth(): Boolean {
            val viewport = SwingUtilities.getUnwrappedParent(this) as? javax.swing.JViewport ?: return super.getScrollableTracksViewportWidth()
            return autoResizeMode != JTable.AUTO_RESIZE_OFF || viewport.width > preferredSize.width
        }

        // у ячейки с несохранённой правкой в подсказке старое и новое значения
        override fun getToolTipText(event: java.awt.event.MouseEvent): String? {
            val vr = rowAtPoint(event.point)
            val vc = columnAtPoint(event.point)
            val own = if (vr >= 0 && vc >= 0) cellTip?.let { f -> dataRowAt(vr)?.let { r -> f(r, convertColumnIndexToModel(vc)) } } else null
            return (if (vr >= 0 && vc >= 0) pendingTip(vr, vc) else null) ?: own ?: (if (vr >= 0 && vc >= 0) exactTip(vr, vc) else null) ?: super.getToolTipText(event)
        }

        // подсказка заголовка столбца от владельца таблицы
        override fun createDefaultTableHeader(): javax.swing.table.JTableHeader = object : javax.swing.table.JTableHeader(columnModel) {
            override fun getToolTipText(event: java.awt.event.MouseEvent): String? {
                val vc = columnAtPoint(event.point)
                val own = if (vc >= 0) headerTip?.invoke(table.convertColumnIndexToModel(vc)) else null
                return own ?: super.getToolTipText(event)
            }
        }

        // ячейки с несохранёнными правками подсвечиваются
        override fun prepareRenderer(renderer: javax.swing.table.TableCellRenderer, row: Int, column: Int): java.awt.Component {
            val c = super.prepareRenderer(renderer, row, column)
            if ((model as? GridColumns)?.isChanged(convertRowIndexToModel(row), convertColumnIndexToModel(column)) == true) {
                // в выбранной строке правка тоже видна: насыщеннее и с тёмным текстом, чтобы не слиться с цветом выделения
                if (isRowSelected(row)) { c.background = Color(0xE9C75A); c.foreground = Color(0x202020) } else c.background = Color(0xFFF1B8)
            }
            return c
        }
    }.apply {
        autoResizeMode = JTable.AUTO_RESIZE_OFF
        autoCreateColumnsFromModel = false
        setDefaultRenderer(Any::class.java, GridRenderer { quick.text.trim() })
    }
    /** Подсказка ячейки от владельца: номер строки данных (в модели) и столбца модели; null: обычная подсказка таблицы. */
    var cellTip: ((row: Int, column: Int) -> String?)? = null

    /** Подсказка заголовка столбца от владельца: номер столбца модели. */
    var headerTip: ((column: Int) -> String?)? = null

    /**
     * Сортировка выполняется сервером (владелец перечитывает данные с `ORDER BY`): по щелчку на заголовке вызывается этот обработчик
     * с номером столбца, локальная сортировка выключена. Нужна, когда прочитана только часть таблицы.
     */
    var serverSort: ((column: Int) -> Unit)? = null

    /** Столбец и направление сортировки сервера (стрелка в заголовке). */
    var serverSortState: Pair<Int, Boolean>? = null
        set(value) { field = value; table.tableHeader.repaint() }

    /**
     * Столбец модели с галочками выбора строк (значения `true`/`false`, их кладёт владелец), -1: галочек нет. Задаётся до [setModel]. Таблица сама
     * рисует галочки, ставит в заголовке галочку «все показанные» (при частичной отметке «неопределённо»), не сортирует по этому столбцу, в подвале
     * вместо итога показывает число отмеченных строк и добавляет в меню ячейки «Отметить все показанные» и «Снять все отметки».
     */
    var checkColumn: Int = -1

    /** Можно ли отметить строку (номер в [GridModel.rows]); у остальных галочка недоступна. */
    var rowCheckable: (row: Int) -> Boolean = { true }

    /** Попытка отметить строку, которую отметить нельзя: владелец объясняет причину. */
    var onCheckRejected: (row: Int) -> Unit = {}

    /** Набор отмеченных строк изменился. */
    var onCheckedChanged: () -> Unit = {}

    /** Фильтр «= значение» из меню ячейки выполняется владельцем (например, условием в запросе), а не локально. */
    var cellFilter: ((column: Int, value: Any?) -> Unit)? = null

    /** Свои пункты меню ячейки: номер строки в [GridModel.rows] (null: строка группы) и столбца модели. */
    var extraCellMenu: ((row: Int?, column: Int) -> List<javax.swing.JMenuItem?>)? = null

    /** Данные результата; в таблице они либо напрямую (с [sorter]), либо через [grouped]. */
    private var base = GridModel(emptyList())
    private var grouped: GroupedModel? = null
    private val groupColumns = ArrayList<Int>()
    private val hiddenColumns = HashMap<Int, TableColumn>()
    /** Порядок столбцов (номера в модели) на момент, когда группировка включилась: по нему столбцы возвращаются на место. */
    private var columnOrder: List<Int> = emptyList()
    private var groupSortKeys: List<RowSorter.SortKey> = emptyList()
    private val scroll = JScrollPane(table)
    private val settingsListener = { table.repaint() }
    private val conditions = ArrayList<GridCondition>()
    private var sorter: TableRowSorter<GridModel>? = null
    private var resetting = false

    /** Результат прочитан не весь: фильтр видит только загруженное, об этом пометка рядом со счётчиком. */
    var partial: Boolean = false
        set(value) { field = value; updateCount() }

    private val quick = JTextField(22).apply {
        putClientProperty("JTextField.placeholderText", t("filter.placeholder"))
        putClientProperty("JTextField.showClearButton", true)
        toolTipText = t("filter.quick.tip")
        document.addDocumentListener(object : javax.swing.event.DocumentListener {
            private val timer = javax.swing.Timer(300) { if (!resetting) applyFilter() }.apply { isRepeats = false }
            override fun insertUpdate(e: javax.swing.event.DocumentEvent) = timer.restart()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent) = timer.restart()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent) = Unit
        })
    }
    internal val footer = GridFooter(this, scroll).apply { isVisible = false }
    private val footerButton = javax.swing.JToggleButton(Icons.action("sigma")).apply {
        toolTipText = t("footer.toggle")
        addActionListener { footer.isVisible = isSelected }
    }
    /** Показывает строку итогов сразу, с заданными итогами по столбцам (номера в модели); вызывать после [setModel]. */
    fun showFooter(totals: Map<Int, Aggregate>) {
        footerButton.isSelected = true
        footer.isVisible = true
        footer.restore(totals)
    }

    private val groupChips = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply { isOpaque = false }
    private val expandAll = Ui.iconButton("expand-all", t("group.expandAll"), null) { grouped?.expandAll() }
    private val collapseAll = Ui.iconButton("collapse-all", t("group.collapseAll"), null) { grouped?.collapseAll() }
    private val groupBar = JPanel(BorderLayout(8, 0)).apply {
        border = javax.swing.BorderFactory.createCompoundBorder(
            javax.swing.BorderFactory.createMatteBorder(1, 0, 1, 0, Color(0xD5DAE1)), javax.swing.BorderFactory.createEmptyBorder(3, 6, 3, 6),
        )
        background = Color(0xEDEFF3)
        add(horizontalScroll(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { isOpaque = false; add(groupChips) }), BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.RIGHT, 4, 0)).apply { isOpaque = false; add(expandAll); add(collapseAll) }, BorderLayout.EAST)
    }
    private val chips = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply { isOpaque = false }
    private val chipsScroll = horizontalScroll(chips)
    private val count = JLabel(" ")
    private val info = JLabel(" ")

    /**
     * Таблица базы, с которой связана таблица на экране. Если она задана, у неё есть первичный ключ и он целиком в результате,
     * строки можно править, добавлять, клонировать и удалять (см. [RowEditor]). Задаётся владельцем до [setModel].
     */
    var editSource: EditSource? = null
    private var editor: RowEditor? = null
    private val addRowButton = Ui.iconButton("add", t("action.add"), HotkeyAction.ITEM_ADD) { editor?.takeIf { it.ready }?.add() }
    private val deleteRowButton = Ui.iconButton("delete", t("action.delete"), HotkeyAction.ITEM_DELETE) { currentCell()?.first?.let { editor?.takeIf { e -> e.ready }?.delete(it) } }
    private val saveButton = Ui.iconButton("commit", t("data.save"), null) { editor?.save() }
    private val cancelButton = Ui.iconButton("rollback", t("data.discard"), null) { editor?.discard() }
    /**
     * Чем строки находятся при правке: зелёное «PK» (первичный ключ), жёлтое «$K» (`RDB$DB_KEY`, у таблицы без ключа: адрес записи
     * может смениться, если таблицу меняют другие) или серое перечёркнутое «PK» (ключ не получен: правка недоступна, причина в подсказке).
     */
    private val modeBadge = object : JLabel() {
        var mode = RowKeyMode.PK
        override fun getPreferredSize() = java.awt.Dimension(42, 18)
        override fun getMaximumSize() = preferredSize
        override fun paintComponent(g: java.awt.Graphics) {
            val g2 = g.create() as java.awt.Graphics2D
            try {
                g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING, java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                val w = 26; val h = 16; val x = 8; val y = (height - h) / 2
                val text = if (mode == RowKeyMode.DBKEY) "\$K" else "PK"
                g2.font = font.deriveFont(java.awt.Font.BOLD, 10.5f)
                val fm = g2.fontMetrics
                val tx = x + (w - fm.stringWidth(text)) / 2
                val ty = y + (h + fm.ascent - fm.descent) / 2
                when (mode) {
                    RowKeyMode.NONE -> {
                        g2.color = Color(0xE6E8EB); g2.fillRoundRect(x, y, w, h, 6, 6)
                        g2.color = Color(0x9AA0A8); g2.drawString(text, tx, ty)
                        g2.stroke = java.awt.BasicStroke(1.2f)
                        g2.drawLine(x + 4, y + h - 4, x + w - 4, y + 4)
                    }
                    else -> {
                        // жёлтый это предупреждение (красный в приложении цвет ошибки): текст тёмный, на жёлтом белый плохо читается
                        g2.color = if (mode == RowKeyMode.DBKEY) Color(0xF2C230) else Color(0x3FA34D)
                        g2.fillRoundRect(x, y, w, h, 6, 6)
                        g2.color = if (mode == RowKeyMode.DBKEY) Color(0x4A3A00) else Color.WHITE
                        g2.drawString(text, tx, ty)
                    }
                }
            } finally {
                g2.dispose()
            }
        }
    }
    private val editButtons: List<javax.swing.JComponent> = listOf(modeBadge, addRowButton, deleteRowButton, saveButton, cancelButton)
    private var pendingSuffix = ""

    /** Редактор строк (для автоматических проверок). */
    internal val rowEditor: RowEditor? get() = editor

    /** Есть правки ячеек, ещё не записанные в базу. */
    val hasPending: Boolean get() = editor?.hasPending == true

    /** Выполняет [action], когда несохранённых правок нет (при их наличии спрашивает «Сохранить?»). */
    fun resolvePending(action: () -> Unit) { editor?.resolvePending(action) ?: action() }

    /** Редактор строк сообщает, что изменилось состояние: кнопки правки, число несохранённых строк в сведениях. */
    fun editorStateChanged() {
        val e = editor
        val ready = e?.ready == true
        editButtons.forEach { it.isVisible = ready }
        val noKey = e?.noKeyReason
        modeBadge.mode = if (ready) (if (e.byDbKey) RowKeyMode.DBKEY else RowKeyMode.PK) else RowKeyMode.NONE
        modeBadge.toolTipText = when (modeBadge.mode) { RowKeyMode.PK -> t("data.mode.pk"); RowKeyMode.DBKEY -> t("data.mode.dbkey"); RowKeyMode.NONE -> noKey }
        modeBadge.isVisible = ready || noKey != null
        modeBadge.repaint()
        refreshLead()
        val pending = e?.takeIf { it.hasPending }?.let { model.changes.size } ?: 0
        saveButton.isEnabled = pending > 0
        cancelButton.isEnabled = pending > 0
        val blocked = e?.takeIf { it.ready }?.blockedReason != null
        pendingSuffix = (if (pending > 0) "  ·  " + t("data.pending", pending) else "") + (if (blocked) "  ·  " + t("data.editBlocked.short") else "")
        info.text = savedInfo + pendingSuffix
        toolbar.revalidate()
    }
    private val resetButton = JButton(Icons.action("delete")).apply {
        isVisible = false
        toolTipText = t("filter.clear")
        addActionListener { clearFilter() }
    }
    /** Условия фильтра, сведения «Показано N из M» и сброс: отдельная строка под инструментами, только пока фильтр включён. */
    private val filterBar = JPanel(BorderLayout(8, 0)).apply {
        border = javax.swing.BorderFactory.createCompoundBorder(
            javax.swing.BorderFactory.createMatteBorder(1, 0, 1, 0, Color(0xD5DAE1)), javax.swing.BorderFactory.createEmptyBorder(3, 6, 3, 6),
        )
        background = Color(0xF5F7FA)
        add(chipsScroll, BorderLayout.CENTER)
        // сведения и сброс по вертикали по центру строки (плашка выше текста, у FlowLayout они прижимались к верху)
        add(JPanel(java.awt.GridBagLayout()).apply {
            isOpaque = false
            val gc = java.awt.GridBagConstraints().apply { insets = java.awt.Insets(0, 6, 0, 0); anchor = java.awt.GridBagConstraints.CENTER }
            add(count, gc)
            add(resetButton, gc)
        }, BorderLayout.EAST)
        isVisible = false
    }
    private val toolbar = javax.swing.JToolBar().apply { isFloatable = false }
    private var leadingCount = 0

    /** Зазор и разделитель перед кнопкой итогов Σ: нужны, только если слева что-то есть (кнопки владельца, правки, надпись, сведения о строках). */

    private fun refreshLead() {
        val any = leadingCount > 0 || editButtons.any { it.isVisible } || caption.isVisible || info.text.isNotBlank()
        toolbar.revalidate()
    }

    /** Надпись слева от сведений о строках (например, «Результат вызова ИМЯ»); пустая не показывается. */
    private val caption = JLabel().apply { isVisible = false; border = javax.swing.BorderFactory.createEmptyBorder(0, 6, 0, 10) }

    /** Текст надписи без разметки (для тестов). */
    var captionText = ""
        private set

    /** [text] обычным шрифтом, затем [bold] жирным (имя объекта базы), затем [suffix] обычным; всё пустое: надписи нет. */
    fun setCaption(text: String, bold: String = "", suffix: String = "") {
        val parts = listOf(text, bold, suffix).filter { it.isNotEmpty() }
        captionText = parts.joinToString(" ")
        caption.text = if (parts.isEmpty()) "" else "<html>" + listOf(text to false, bold to true, suffix to false).filter { it.first.isNotEmpty() }
            .joinToString(" ") { (v, b) -> if (b) "<b>${escapeHtml(v)}</b>" else escapeHtml(v) } + "</html>"
        caption.isVisible = caption.text.isNotEmpty()
        // иначе строка инструментов отдаёт надписи всё свободное место, и «Строк: N» уезжает вправо
        caption.maximumSize = caption.preferredSize
        refreshLead()
    }

    private fun escapeHtml(v: String) = v.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    val model: GridModel get() = base

    private val topPanel = JPanel(BorderLayout())

    /** Верхняя панель (кнопки, сведения о строках, поиск, условия фильтра и группировка); для маленьких списков, где она не нужна, выключается (итоги Σ при этом открывает [showFooter]). */
    var toolbarVisible: Boolean
        get() = topPanel.isVisible
        set(value) { topPanel.isVisible = value }

    init {
        // одна строка: кнопки владельца (например, «Ещё порция»), сведения о строках, итоги Σ, плашки условий, справа поиск
        quick.maximumSize = java.awt.Dimension(240, quick.preferredSize.height)
        editButtons.forEach { it.isVisible = false; toolbar.add(it) }
        toolbar.add(caption)
        toolbar.add(info)
        toolbar.add(javax.swing.Box.createHorizontalGlue())
        toolbar.add(footerButton)
        toolbar.add(javax.swing.Box.createHorizontalStrut(6))
        toolbar.add(quick)
        refreshLead()
        add(topPanel.apply {
            add(toolbar, BorderLayout.NORTH)
            add(JPanel(BorderLayout()).apply { add(filterBar, BorderLayout.NORTH); add(groupBar, BorderLayout.CENTER) }, BorderLayout.CENTER)
        }, BorderLayout.NORTH)
        groupBar.isVisible = false
        add(scroll, BorderLayout.CENTER)
        add(footer, BorderLayout.SOUTH)
        SettingsStore.addListener(settingsListener)
        table.cellMenu = { row, column -> cellMenu(row, column) }
        table.hot = mapOf(
            HotkeyAction.ITEM_ADD to { editor?.takeIf { it.ready }?.add() },
            HotkeyAction.ITEM_DELETE to { currentCell()?.first?.let { editor?.takeIf { e -> e.ready }?.delete(it) } },
            HotkeyAction.SET_NULL to { currentCell()?.let { (r, c) -> editor?.takeIf { e -> e.ready }?.setNull(r, c) } },
            HotkeyAction.FIT_COLUMNS to { fitAllColumns() },
        )
        table.copyMenu = { row, column -> listOf(copySubmenu(row, column), exportSubmenu()) }
        // Cmd+C копирует текущую ячейку, а не всю строку
        table.actionMap.put("copy", object : javax.swing.AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent) {
                val r = table.selectionModel.leadSelectionIndex
                val c = table.columnModel.selectionModel.leadSelectionIndex
                if (r >= 0 && c >= 0 && r < table.rowCount && c < table.columnCount) copyCell(r, c)
            }
        })
        table.tableHeader.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mousePressed(e: java.awt.event.MouseEvent) = headerMenu(e)
            override fun mouseReleased(e: java.awt.event.MouseEvent) = headerMenu(e)
            override fun mouseClicked(e: java.awt.event.MouseEvent) = headerClicked(e)
        })
        table.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                val gm = grouped ?: return
                if (e.button != java.awt.event.MouseEvent.BUTTON1) return
                val row = table.rowAtPoint(e.point)
                if (row >= 0 && gm.isGroup(row)) gm.toggle(row)
            }
        })
        val toggleKey = "toggleGroup"
        val defaultEnter = table.actionMap.get("selectNextRowCell")
        table.actionMap.put(toggleKey, object : javax.swing.AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent) {
                val gm = grouped
                val row = table.selectedRow
                if (gm != null && row >= 0 && gm.isGroup(row)) gm.toggle(row) else defaultEnter?.actionPerformed(e)
            }
        })
        table.inputMap.put(javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ENTER, 0), toggleKey)
        table.inputMap.put(javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_SPACE, 0), toggleKey)
        val plainHeader = table.tableHeader.defaultRenderer
        table.tableHeader.defaultRenderer = javax.swing.table.TableCellRenderer { tbl, value, sel, focus, row, column ->
            val c = plainHeader.getTableCellRendererComponent(tbl, value, sel, focus, row, column)
            val mc = tbl.convertColumnIndexToModel(column)
            val key = grouped?.let { gm -> gm.sortKeys.firstOrNull { it.column == mc && it.sortOrder != SortOrder.UNSORTED } }
            val server = serverSortState?.takeIf { it.first == mc }
            if (key != null && c is JLabel) c.text = "${c.text} ${if (key.sortOrder == SortOrder.ASCENDING) "▲" else "▼"}"
            else if (server != null && c is JLabel) c.text = "${c.text} ${if (server.second) "▼" else "▲"}"
            c
        }
    }

    /** Ряд плашек, который не помещается, прокручивается по горизонтали (колесо мыши тоже). */
    private fun horizontalScroll(content: JPanel): JScrollPane = object : JScrollPane(content, VERTICAL_SCROLLBAR_NEVER, HORIZONTAL_SCROLLBAR_AS_NEEDED) {
        private var wanted = 0

        // высота ряда: плашки и, когда они не помещаются, ещё полоса прокрутки (иначе она рисуется поверх плашек)
        override fun getPreferredSize(): java.awt.Dimension {
            val d = super.getPreferredSize()
            return if (wanted > d.height) java.awt.Dimension(d.width, wanted) else d
        }

        override fun doLayout() {
            super.doLayout()
            val bar = horizontalScrollBar
            val need = (viewport.view?.preferredSize?.height ?: 0) + (if (bar.isVisible) bar.height else 0)
            if (need != wanted && need > 0) { wanted = need; revalidate() }
        }
    }.apply {
        border = null
        isOpaque = false
        viewport.isOpaque = false
        horizontalScrollBar.unitIncrement = 24
        horizontalScrollBar.putClientProperty("JScrollBar.showButtons", false)
        minimumSize = java.awt.Dimension(60, 24)
        addMouseWheelListener { e -> horizontalScrollBar.value += e.wheelRotation * 40 }
    }

    /** После добавления плашки видна последняя, то есть только что добавленная. */
    private fun scrollToEnd(pane: JScrollPane) {
        SwingUtilities.invokeLater { pane.horizontalScrollBar.value = pane.horizontalScrollBar.maximum }
    }

    /** Кнопка владельца слева в строке инструментов (по порядку добавления). */
    fun addLeading(component: java.awt.Component) {
        toolbar.add(component, leadingCount++)
        refreshLead()
    }

    /** Сведения о прочитанных строках слева от поиска. */
    fun setInfo(text: String) {
        savedInfo = text
        info.text = text + pendingSuffix
        refreshLead()
    }

    override fun removeNotify() {
        SettingsStore.removeListener(settingsListener)
        super.removeNotify()
    }

    override fun addNotify() {
        super.addNotify()
        SettingsStore.removeListener(settingsListener)
        SettingsStore.addListener(settingsListener)
    }

    /**
     * Показывает новую модель: сортировщик с компараторами по типам, ширины столбцов по первым строкам. Фильтр, группировка и итоги
     * сбрасываются, кроме случая [keepView]: данные тех же столбцов перечитаны (сортировка на сервере, «Обновить», «Ещё порция»),
     * тогда группировка, развёрнутые группы, условия фильтра, поиск и итоги остаются.
     */
    fun setModel(m: GridModel, keepView: Boolean = false) {
        val same = keepView && base.columns.isNotEmpty() && base.columns.map { it.label } == m.columns.map { it.label }
        val keptGroups = if (same) groupColumns.toList() else emptyList()
        val keptExpanded = if (same) grouped?.expandedKeys else null
        val keptConditions = if (same) conditions.toList() else emptyList()
        val keptQuick = if (same) quick.text else ""
        val keptTotals = if (same) footer.selected.toMap() else emptyMap()
        resetting = true
        quick.text = ""
        resetting = false
        conditions.clear()
        groupColumns.clear()
        hiddenColumns.clear()
        grouped = null
        table.rowSorter = null
        base = m
        table.model = m
        table.createDefaultColumnsFromModel()
        sorter = newSorter(m)
        table.rowSorter = sorter
        m.addTableModelListener {
            grouped?.rebuild()
            updateCount()
            footer.schedule()
        }
        fitColumns(m)
        footer.reset()
        refreshChips()
        refreshGroupBar()
        updateCount()
        editor = editSource?.let { RowEditor(this, m, it) }
        editorStateChanged()
        editor?.attach()
        decorateCheckColumn(m)
        if (same) {
            conditions.addAll(keptConditions)
            if (keptQuick.isNotEmpty()) { resetting = true; quick.text = keptQuick; resetting = false }
            if (keptConditions.isNotEmpty() || keptQuick.isNotEmpty()) applyFilter()
            if (keptGroups.isNotEmpty()) {
                setGroups(keptGroups)
                keptExpanded?.let { grouped?.expandedKeys = it; grouped?.rebuild() }
            }
            if (keptTotals.isNotEmpty()) footer.restore(keptTotals)
        }
        // фокус просили, пока данных ещё не было (вкладку только что выбрали): выделение первой ячейки показывает, где курсор
        if (selectOnLoad || table.isFocusOwner) { selectFirstCellIfNone(); selectOnLoad = false }
    }

    private fun newSorter(m: GridModel) = TableRowSorter(m).apply {
        m.columns.forEachIndexed { i, c -> setComparator(i, comparatorOf(c)); if (serverSort != null || i == checkColumn) setSortable(i, false) }
    }

    fun clearFilter() {
        resetting = true
        quick.text = ""
        resetting = false
        conditions.clear()
        applyFilter()
    }

    fun addCondition(c: GridCondition) {
        conditions += c
        applyFilter()
    }

    private fun applyFilter() {
        val filter = currentFilter()
        val gm = grouped
        if (gm != null) {
            gm.filter = filter?.let { f -> { row: Array<Any?> -> f.accepts(row) } }
            gm.rebuild()
        } else {
            sorter?.rowFilter = filter
        }
        refreshChips()
        updateCount()
        footer.schedule()
        table.repaint()
    }

    private fun currentFilter(): GridRowFilter? =
        if (conditions.isEmpty() && quick.text.isBlank()) null else GridRowFilter(conditions.toList(), quick.text, base.columns)

    private fun refreshChips() {
        chips.removeAll()
        conditions.toList().forEach { c ->
            chips.add(JButton(c.describe() + "  ✕").apply {
                putClientProperty("JButton.buttonType", "roundRect")
                toolTipText = t("filter.chip.remove")
                addActionListener { conditions.remove(c); applyFilter() }
            })
        }
        filterBar.isVisible = conditions.isNotEmpty() || quick.text.isNotBlank()
        chips.revalidate()
        chips.repaint()
        scrollToEnd(chipsScroll)
        revalidate()
    }

    private fun updateCount() {
        val total = model.rowCount
        val shown = visibleCount
        val filtered = shown != total
        count.text = when {
            total == 0 -> " "
            filtered -> t("filter.shown", shown, total) + if (partial) t("filter.partial") else ""
            else -> " "
        }
        filterBar.isVisible = conditions.isNotEmpty() || quick.text.isNotBlank()
    }

    private fun cellMenu(viewRow: Int, viewColumn: Int): List<javax.swing.JMenuItem?> {
        val rows = editor?.takeIf { it.ready }
        if (viewRow < 0 || viewColumn < 0) return if (rows != null) listOf(Ui.item(t("action.add"), HotkeyAction.ITEM_ADD) { rows.add() }) else emptyList()
        if (grouped?.isGroup(viewRow) == true) return emptyList()
        val mc = table.convertColumnIndexToModel(viewColumn)
        val col = model.columns[mc]
        val value = table.getValueAt(viewRow, viewColumn)
        val items = ArrayList<javax.swing.JMenuItem?>()
        if (value == null) {
            items += Ui.item(t("filter.cell.null")) { cellFilter?.invoke(mc, null) ?: addCondition(GridCondition.create(mc, col, FilterOp.IS_NULL, "")!!) }
        } else {
            val shown = GridFormat.current().text(col, value).take(40)
            GridCondition.ofValue(mc, col, FilterOp.EQ, value)?.let { items += Ui.item(t("filter.cell.eq", shown)) { cellFilter?.invoke(mc, value) ?: addCondition(it) } }
        }
        items += Ui.item(t("filter.column")) { askCondition(mc) }
        items += Ui.item(t("grid.fitColumns"), HotkeyAction.FIT_COLUMNS) { fitAllColumns() }
        val row = dataRowAt(viewRow)
        if (rows != null) {
            items += null
            items += Ui.item(t("action.add"), HotkeyAction.ITEM_ADD) { rows.add() }
            if (row != null) {
                items += Ui.item(t("data.clone")) { rows.clone(row) }
                items += Ui.item(t("action.delete"), HotkeyAction.ITEM_DELETE) { rows.delete(row) }
                if (model.editable?.invoke(mc) == true) items += Ui.item(t("data.setNull"), HotkeyAction.SET_NULL) { rows.setNull(row, mc) }
            }
        }
        if (checkColumn >= 0) {
            items += null
            items += Ui.item(t("grid.checkShown")) { setChecked(visibleCheckableRows(), true) }
            items += Ui.item(t("grid.uncheckAll")) { setChecked(base.rows.indices.toList(), false) }
        }
        extraCellMenu?.invoke(row, mc)?.takeIf { it.isNotEmpty() }?.let { items += null; items += it }
        return items
    }

    /** Текущая ячейка (с рамкой): номер строки в [GridModel.rows] и столбец модели; null, если её нет или это строка группы. */
    fun currentCell(): Pair<Int, Int>? {
        val r = table.selectionModel.leadSelectionIndex
        val c = table.columnModel.selectionModel.leadSelectionIndex
        if (r !in 0 until table.rowCount || c !in 0 until table.columnCount) return null
        return (dataRowAt(r) ?: return null) to table.convertColumnIndexToModel(c)
    }

    /** Строка в [GridModel.rows], на которой стоит выбор (null: ничего не выбрано или это строка группы). */
    fun selectedModelRow(): Int? = table.selectedRow.takeIf { it >= 0 }?.let { dataRowAt(it) }

    /** Свои редакторы ячеек для столбцов модели (например, ввод значения с кнопкой выбора для внешнего ключа). */
    fun installCellEditors(editors: Map<Int, javax.swing.table.TableCellEditor>) {
        for ((modelColumn, editor) in editors) {
            val visible = (0 until table.columnModel.columnCount).map { table.columnModel.getColumn(it) }.firstOrNull { it.modelIndex == modelColumn }
            (visible ?: hiddenColumns[modelColumn])?.cellEditor = editor
        }
    }

    /** Выбирает и показывает строку [row] из [GridModel.rows] (например, только что добавленную), если она видна при текущем фильтре. */
    fun revealRow(row: Int) {
        if (grouped != null) return
        val view = table.convertRowIndexToView(row)
        if (view < 0) return
        table.setRowSelectionInterval(view, view)
        table.scrollRectToVisible(table.getCellRect(view, 0, true))
    }

    // ---------- галочки выбора строк ----------

    /** Номера строк в [GridModel.rows], отмеченные галочкой. */
    fun checkedRows(): List<Int> = if (checkColumn < 0) emptyList() else base.rows.indices.filter { base.rows[it][checkColumn] == true }

    /** Показанные сейчас (с учётом фильтра и групп) строки, которые можно отметить. */
    fun visibleCheckableRows(): List<Int> = (0 until table.rowCount).mapNotNull { dataRowAt(it) }.filter(rowCheckable)

    /** Ставит или снимает галочку у строк [rows]; недоступные для отметки строки при постановке пропускаются. */
    fun setChecked(rows: Collection<Int>, on: Boolean) {
        if (checkColumn < 0) return
        if (!on) {
            for (r in rows) if (r in base.rows.indices) base.rows[r][checkColumn] = false
        } else {
            // доступность строки может зависеть от отмеченных (UDF, которую удаляют раньше): повторяем, пока что-то добавляется
            var changed = true
            while (changed) {
                changed = false
                for (r in rows) if (r in base.rows.indices && base.rows[r][checkColumn] != true && rowCheckable(r)) { base.rows[r][checkColumn] = true; changed = true }
            }
        }
        if (base.rowCount > 0) base.fireTableRowsUpdated(0, base.rowCount - 1)
        checkChanged()
    }

    /** Галочка в заголовке: если не все показанные отмечены, отмечает их, иначе снимает. */
    fun toggleVisibleChecks() {
        val rows = (0 until table.rowCount).mapNotNull { dataRowAt(it) }
        if (rows.isEmpty()) return
        val unchecked = rows.filter { base.rows[it][checkColumn] != true }
        if (unchecked.isNotEmpty()) {
            val before = checkedRows().size
            setChecked(rows, true)
            if (checkedRows().size > before) return
        }
        setChecked(rows, false)
    }

    private fun checkChanged() {
        table.tableHeader.repaint()
        footer.schedule()
        onCheckedChanged()
    }

    /** Галочка в ячейке: строку, которую отметить нельзя, таблица не принимает и сообщает владельцу. */
    private fun editCheck(row: Int, on: Boolean) {
        if (on && !rowCheckable(row)) { onCheckRejected(row); base.fireTableCellUpdated(row, checkColumn); return }
        base.setValue(row, checkColumn, on)
        checkChanged()
    }

    /** Вид и правка столбца галочек; ставится заново после каждой смены модели: таблица создаёт столбцы заново. */
    private fun decorateCheckColumn(m: GridModel) {
        if (checkColumn !in 0 until m.columnCount) return
        val prevEditable = m.editable
        val prevOnEdit = m.onEdit
        m.editable = { c -> c == checkColumn || prevEditable?.invoke(c) == true }
        m.onEdit = { row, c, text -> if (c == checkColumn) editCheck(row, text.equals("true", ignoreCase = true)) else prevOnEdit?.invoke(row, c, text) }
        val columns = table.columnModel
        for (i in 0 until columns.columnCount) {
            val column = columns.getColumn(i)
            if (column.modelIndex != checkColumn) continue
            column.preferredWidth = CHECK_WIDTH; column.minWidth = CHECK_WIDTH; column.maxWidth = CHECK_WIDTH
            column.cellRenderer = javax.swing.table.TableCellRenderer { t, value, selected, _, row, _ ->
                javax.swing.JCheckBox().apply {
                    horizontalAlignment = javax.swing.SwingConstants.CENTER
                    isSelected = value == true
                    isEnabled = dataRowAt(row)?.let(rowCheckable) == true
                    isOpaque = true
                    background = if (selected) t.selectionBackground else if (row % 2 == 1) Color(0xF4F7FB) else t.background
                }
            }
            column.cellEditor = javax.swing.DefaultCellEditor(javax.swing.JCheckBox().apply { horizontalAlignment = javax.swing.SwingConstants.CENTER })
            column.headerRenderer = javax.swing.table.TableCellRenderer { _, _, _, _, _, _ ->
                val rows = visibleCheckableRows()
                val marked = rows.count { base.rows[it][checkColumn] == true }
                JPanel(BorderLayout()).apply {
                    border = javax.swing.UIManager.getBorder("TableHeader.cellBorder")
                    background = javax.swing.UIManager.getColor("TableHeader.background")
                    toolTipText = t("grid.checkHeader.tip")
                    add(javax.swing.JCheckBox().apply {
                        horizontalAlignment = javax.swing.SwingConstants.CENTER
                        isOpaque = false
                        isSelected = rows.isNotEmpty() && marked == rows.size
                        if (marked in 1 until rows.size) putClientProperty(com.formdev.flatlaf.FlatClientProperties.SELECTED_STATE, com.formdev.flatlaf.FlatClientProperties.SELECTED_STATE_INDETERMINATE)
                        isEnabled = rows.isNotEmpty()
                    }, BorderLayout.CENTER)
                }
            }
        }
    }

    // ---------- выгрузка ----------

    /** Имя по умолчанию для файла выгрузки. */
    var exportName: String = "export"

    /**
     * Таблица, из которой взяты столбцы результата, если она одна (имя сообщает сервер, псевдоним таблицы не мешает;
     * вычисляемые столбцы не считаются); при столбцах из нескольких таблиц null.
     */
    val singleTable: String? get() = GridColumn.singleTable(base.columns)

    /** Открывает текст скриптом в редакторе скриптов (задаёт владелец); null: такой возможности нет. */
    var openScript: ((String) -> Unit)? = null

    /** Выделенных строк с записями (строки-заголовки групп не считаются). */
    val selectedDataRowCount: Int get() = table.selectedRows.count { dataRowAt(it) != null }

    /** Есть текущая строка с записью (на ней рамка). */
    val hasCurrentRow: Boolean get() = table.selectionModel.leadSelectionIndex.let { it in 0 until table.rowCount && dataRowAt(it) != null }

    /** Данные для выгрузки: столбцы в порядке на экране, строки в порядке показа (с сортировкой и фильтром). */
    fun exportData(scope: ExportScope): ExportData {
        val viewColumns = (0 until table.columnCount).map { table.convertColumnIndexToModel(it) }
        val modelRows: List<Int> = when (scope) {
            ExportScope.CURRENT -> listOfNotNull(table.selectionModel.leadSelectionIndex.takeIf { it in 0 until table.rowCount }?.let { dataRowAt(it) })
            ExportScope.SELECTED -> table.selectedRows.toList().sorted().mapNotNull { dataRowAt(it) }
            // «до конца»: все загруженные строки в порядке запроса (без фильтра и сортировки таблицы), потом остаток из курсора
            ExportScope.FULL -> base.rows.indices.toList()
            ExportScope.ALL -> grouped?.visibleRows?.toList() ?: (0 until table.rowCount).map { table.convertRowIndexToModel(it) }
        }
        val opener = if (scope == ExportScope.FULL) remaining?.let { r -> { r.open()?.mapped(viewColumns) } } else null
        return ExportData(viewColumns.map { base.columns[it] }, modelRows.map { r -> Array(viewColumns.size) { base.rows[r][viewColumns[it]] } }, opener)
    }

    private var infoRestore: javax.swing.Timer? = null

    /** Короткое сообщение на месте сведений о строках; через несколько секунд возвращается прежний текст. */
    fun setInfoTemporary(text: String) {
        infoRestore?.stop()
        info.text = text
        infoRestore = javax.swing.Timer(5000) { info.text = savedInfo + pendingSuffix; infoRestore = null }.apply { isRepeats = false; start() }
    }

    private var savedInfo = " "

    /** Остаток запроса для выгрузки «до конца»; null: таблица не от запроса или читать нечего. */
    var remaining: RemainingRows? = null

    /** Включены условия фильтра, поиск или группировка: выгрузка «до конца» к непрочитанным строкам их применить не может. */
    val viewRestricted: Boolean get() = conditions.isNotEmpty() || quick.text.isNotBlank() || grouped != null

    private fun exportSubmenu(): javax.swing.JMenu = javax.swing.JMenu(t("export.sub")).apply {
        icon = Icons.action("export")
        add(Ui.item(t("export.file")) { ExportDialog(this@DataGrid, this@DataGrid, exportName).isVisible = true })
        add(Ui.item(t("script.menu")) { ScriptExportDialog(this@DataGrid, this@DataGrid).isVisible = true })
    }

    // ---------- копирование ----------

    /** Номер строки в [GridModel.rows] для строки таблицы; null для строки-заголовка группы. */
    /** Фокус в таблицу. */
    fun focusTable() {
        table.requestFocusInWindow()
        if (table.rowCount > 0) { selectFirstCellIfNone(); selectOnLoad = false } else selectOnLoad = true
    }

    /** Фокус в таблицу просили, а строк в ней ещё нет: первая ячейка выделится, когда данные придут. */
    private var selectOnLoad = false

    /** Без выделения фокус в таблице не виден и стрелки начинают с неясного места: если строки есть, выделяется первая ячейка. */
    private fun selectFirstCellIfNone() {
        if (table.selectedRow < 0 && table.rowCount > 0 && table.columnCount > 0) table.changeSelection(0, 0, false, false)
    }

    internal fun dataRowAt(viewRow: Int): Int? {
        val gm = grouped
        return if (gm != null) (if (gm.isGroup(viewRow)) null else gm.dataRow(viewRow)) else table.convertRowIndexToModel(viewRow)
    }

    /** Подсказка к числу: значение целиком, без округления, если в ячейке оно показано округлённым. */
    private fun exactTip(viewRow: Int, viewColumn: Int): String? {
        val row = dataRowAt(viewRow) ?: return null
        val mc = table.convertColumnIndexToModel(viewColumn)
        val v = base.getValueAt(row, mc) ?: return null
        return GridFormat.current().exact(base.columns[mc], v)
    }

    /** Подсказка к ячейке с несохранённой правкой: что было, что стало; null, если правки в ячейке нет. */
    private fun pendingTip(viewRow: Int, viewColumn: Int): String? {
        val row = dataRowAt(viewRow) ?: return null
        val mc = table.convertColumnIndexToModel(viewColumn)
        if (!base.isChanged(row, mc)) return null
        val f = GridFormat.current()
        val col = base.columns[mc]
        fun shown(v: Any?) = (if (v == null) f.nullText else f.text(col, v)).replace("&", "&amp;").replace("<", "&lt;").take(200)
        return t("data.pending.tip", shown(base.originalAt(row, mc)), shown(base.getValueAt(row, mc)))
    }

    private fun plain(v: Any?) = v?.toString().orEmpty().replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')

    /** Свой текст для копирования ячейки (номер строки в [GridModel.rows], столбец модели): например, запрос с переносами строк при одной строке в ячейке; null: копируется значение. */
    var copyText: ((row: Int, column: Int) -> String?)? = null

    internal fun cellCopyText(viewRow: Int, viewColumn: Int): String? {
        val row = dataRowAt(viewRow) ?: return null
        copyText?.invoke(row, table.convertColumnIndexToModel(viewColumn))?.let { return it }
        return base.getValueAt(row, table.convertColumnIndexToModel(viewColumn))?.toString().orEmpty()
    }

    private fun copyCell(viewRow: Int, viewColumn: Int) {
        cellCopyText(viewRow, viewColumn)?.let { Ui.copyToClipboard(it) }
    }

    /** Значения строки по видимым столбцам в порядке на экране, через табуляцию. */
    private fun rowText(row: Int): String =
        (0 until table.columnCount).joinToString("\t") { plain(base.getValueAt(row, table.convertColumnIndexToModel(it))) }

    internal fun selectedCopyText(): String = table.selectedRows.toList().mapNotNull { dataRowAt(it) }.joinToString("\n") { rowText(it) }

    private fun copySelected() = Ui.copyToClipboard(selectedCopyText())

    /** Вся таблица с заголовками: прошедшие фильтр записи в порядке показа, включая свёрнутые группы. */
    internal fun tableCopyText(): String {
        val header = (0 until table.columnCount).joinToString("\t") { base.columns[table.convertColumnIndexToModel(it)].label }
        val rows = StringBuilder(header)
        val gm = grouped
        if (gm != null) gm.visibleRows.forEach { rows.append('\n').append(rowText(it)) }
        else for (vr in 0 until table.rowCount) rows.append('\n').append(rowText(table.convertRowIndexToModel(vr)))
        return rows.toString()
    }

    private fun copyTable() = Ui.copyToClipboard(tableCopyText())

    private fun copySubmenu(viewRow: Int, viewColumn: Int): javax.swing.JMenu = javax.swing.JMenu(t("copy.sub")).apply {
        icon = Icons.action("copy")
        val dataRow = viewRow >= 0 && viewColumn >= 0 && dataRowAt(viewRow) != null
        if (dataRow) {
            add(Ui.item(t("copy.cellOnly")) { copyCell(viewRow, viewColumn) }.apply {
                accelerator = javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_C, java.awt.Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx)
            })
            add(Ui.item(t("copy.rowOnly")) { Ui.copyToClipboard(rowText(dataRowAt(viewRow)!!)) })
        }
        if (table.selectedRowCount > 1) add(Ui.item(t("copy.selected")) { copySelected() })
        add(Ui.item(t("copy.table")) { copyTable() })
    }

    private fun headerMenu(e: java.awt.event.MouseEvent) {
        if (!e.isPopupTrigger) return
        val vc = table.columnAtPoint(e.point)
        if (vc < 0) return
        val mc = table.convertColumnIndexToModel(vc)
        val popup = JPopupMenu()
        popup.add(Ui.item(t("filter.column")) { askCondition(mc) })
        popup.add(Ui.item(t("grid.fitColumns"), HotkeyAction.FIT_COLUMNS) { fitAllColumns() })
        if (mc !in groupColumns) popup.add(Ui.item(t("group.by")) { setGroups(groupColumns + mc) })
        if (conditions.any { it.column == mc }) popup.add(Ui.item(t("filter.column.clear")) { conditions.removeAll { it.column == mc }; applyFilter() })
        if (conditions.isNotEmpty() || quick.text.isNotBlank()) popup.add(Ui.item(t("filter.clear")) { clearFilter() })
        popup.show(e.component, e.x, e.y)
    }

    /** Диалог условия по столбцу: оператор и значение; значение проверяется по типу столбца. */
    private fun askCondition(mc: Int) {
        val col = model.columns[mc]
        val ops = JComboBox(FilterOp.entries.map { t(it.key) }.toTypedArray()).apply {
            selectedIndex = if (col.kind == ColType.TEXT) FilterOp.CONTAINS.ordinal else FilterOp.EQ.ordinal
        }
        val value = JTextField(22)
        // курсор сразу в поле значения
        value.addAncestorListener(object : javax.swing.event.AncestorListener {
            override fun ancestorAdded(e: javax.swing.event.AncestorEvent) { SwingUtilities.invokeLater { value.requestFocusInWindow() } }
            override fun ancestorRemoved(e: javax.swing.event.AncestorEvent) = Unit
            override fun ancestorMoved(e: javax.swing.event.AncestorEvent) = Unit
        })
        ops.addActionListener { value.isEnabled = FilterOp.entries[ops.selectedIndex].needsValue }
        while (true) {
            if (!Forms.confirm(this, t("filter.dialog.title", col.label), Forms.grid(t("filter.operator") to ops, t("filter.value") to value))) return
            val op = FilterOp.entries[ops.selectedIndex]
            val c = GridCondition.create(mc, col, op, value.text)
            if (c != null) { addCondition(c); return }
            JOptionPane.showMessageDialog(this, t("filter.invalid", value.text, col.label), t("filter.column"), JOptionPane.WARNING_MESSAGE)
        }
    }

    /** Сколько записей показано (после фильтра), без строк-заголовков групп. */
    val visibleCount: Int get() = grouped?.dataRowCount ?: table.rowCount

    /** Обходит показанные (прошедшие фильтр) записи; свёрнутые группы тоже входят. */
    fun forEachVisible(action: (Array<Any?>) -> Unit) {
        val gm = grouped
        if (gm != null) {
            for (r in gm.visibleRows) action(base.rows[r])
        } else {
            for (vr in 0 until table.rowCount) action(base.rows[table.convertRowIndexToModel(vr)])
        }
    }

    /** Список столбцов группировки (номера в модели) по порядку вложенности; пустой: без группировки. */
    fun setGroups(columns: List<Int>) {
        val before = groupColumns.toList()
        if (before.isEmpty() && columns.isNotEmpty()) columnOrder = (0 until table.columnModel.columnCount).map { table.columnModel.getColumn(it).modelIndex }
        groupColumns.clear()
        groupColumns.addAll(columns)
        val back = before - columns.toSet()
        back.forEach { showColumn(it) }
        if (back.isNotEmpty()) restoreColumnOrder()
        for (mc in columns - before.toSet()) hideColumn(mc)
        if (columns.isEmpty()) {
            leaveGrouping()
        } else {
            val gm = grouped ?: enterGrouping()
            gm.groupColumns = groupColumns.toList()
            gm.rebuild()
        }
        refreshGroupBar()
        updateCount()
        footer.schedule()
    }

    private fun enterGrouping(): GroupedModel {
        groupSortKeys = sorter?.sortKeys.orEmpty()
        table.rowSorter = null
        val gm = GroupedModel(base, groupColumns.toList(), groupSortKeys) { c -> comparatorOf(base.columns[c]) }
        gm.filter = currentFilter()?.let { f -> { row: Array<Any?> -> f.accepts(row) } }
        grouped = gm
        table.model = gm
        return gm
    }

    private fun leaveGrouping() {
        val keys = grouped?.sortKeys.orEmpty()
        grouped = null
        table.model = base
        sorter = newSorter(base).also { it.rowFilter = currentFilter() }
        table.rowSorter = sorter
        sorter?.sortKeys = keys
    }

    private fun hideColumn(mc: Int) {
        val cm = table.columnModel
        for (i in 0 until cm.columnCount) {
            val tc = cm.getColumn(i)
            if (tc.modelIndex == mc) { hiddenColumns[mc] = tc; cm.removeColumn(tc); return }
        }
    }

    private fun showColumn(mc: Int) {
        hiddenColumns.remove(mc)?.let { table.columnModel.addColumn(it) }
    }

    /** Ставит видимые столбцы в порядок, который был до группировки. */
    private fun restoreColumnOrder() {
        val cm = table.columnModel
        var target = 0
        for (mc in columnOrder) {
            val current = (0 until cm.columnCount).firstOrNull { cm.getColumn(it).modelIndex == mc } ?: continue
            if (current != target) cm.moveColumn(current, target)
            target++
        }
    }

    private fun refreshGroupBar() {
        groupChips.removeAll()
        groupColumns.toList().forEach { mc ->
            val label = base.columns[mc].label
            groupChips.add(JButton("$label  ✕").apply {
                putClientProperty("JButton.buttonType", "roundRect")
                toolTipText = t("group.remove", label)
                addActionListener { setGroups(groupColumns - mc) }
            })
        }
        groupBar.isVisible = groupColumns.isNotEmpty()
        expandAll.isVisible = groupColumns.isNotEmpty()
        collapseAll.isVisible = groupColumns.isNotEmpty()
        groupBar.revalidate()
        groupBar.repaint()
        (groupChips.parent?.parent?.parent as? JScrollPane)?.let { scrollToEnd(it) }
    }

    /** В сгруппированном виде сортировка заголовком своя: по возрастанию, по убыванию, без сортировки. */
    private fun headerClicked(e: java.awt.event.MouseEvent) {
        if (checkColumn >= 0 && e.button == java.awt.event.MouseEvent.BUTTON1 && !e.isPopupTrigger) {
            val vc = table.columnAtPoint(e.point)
            if (vc >= 0 && table.convertColumnIndexToModel(vc) == checkColumn) { toggleVisibleChecks(); return }
        }
        if (javax.swing.SwingUtilities.isMiddleMouseButton(e)) {
            val vc = table.columnAtPoint(e.point)
            if (vc >= 0) fitColumnByValues(table.convertColumnIndexToModel(vc))
            return
        }
        serverSort?.let { handler ->
            if (e.button != java.awt.event.MouseEvent.BUTTON1 || e.isPopupTrigger) return
            val vc = table.columnAtPoint(e.point)
            if (vc >= 0) handler(table.convertColumnIndexToModel(vc))
            return
        }
        val gm = grouped ?: return
        if (e.button != java.awt.event.MouseEvent.BUTTON1 || e.isPopupTrigger) return
        val vc = table.columnAtPoint(e.point)
        if (vc < 0) return
        val mc = table.convertColumnIndexToModel(vc)
        if (mc == checkColumn) return
        val current = gm.sortKeys.firstOrNull { it.column == mc }?.sortOrder ?: SortOrder.UNSORTED
        val next = when (current) { SortOrder.UNSORTED -> SortOrder.ASCENDING; SortOrder.ASCENDING -> SortOrder.DESCENDING; else -> SortOrder.UNSORTED }
        gm.sortKeys = if (next == SortOrder.UNSORTED) emptyList() else listOf(RowSorter.SortKey(mc, next))
        gm.rebuild()
        table.tableHeader.repaint()
    }

    /** Строки-заголовки групп рисуются поверх всей ширины строки: значок, столбец, значение и число записей. */
    private fun paintGroupRows(g: Graphics) {
        val gm = grouped ?: return
        if (gm.rowCount == 0) return
        val clip = g.clipBounds ?: return
        val first = table.rowAtPoint(java.awt.Point(0, clip.y)).coerceAtLeast(0)
        val last = table.rowAtPoint(java.awt.Point(0, clip.y + clip.height - 1)).let { if (it < 0) gm.rowCount - 1 else it }
        val f = GridFormat.current()
        val bold = table.font.deriveFont(java.awt.Font.BOLD)
        val fm = table.getFontMetrics(bold)
        for (r in first..last) {
            if (r >= gm.rowCount) break
            if (!gm.isGroup(r)) continue
            val info = gm.group(r)
            val y = r * table.rowHeight
            val selected = table.isRowSelected(r)
            g.color = if (selected) table.selectionBackground else Color(0xE3EAF5)
            g.fillRect(0, y, table.width, table.rowHeight)
            g.color = Color(0xC4CEDD)
            g.drawLine(0, y + table.rowHeight - 1, table.width, y + table.rowHeight - 1)
            g.color = if (selected) table.selectionForeground else table.foreground
            g.font = bold
            val col = gm.columns[info.column]
            val value = info.value?.let { f.text(col, it) } ?: f.nullText
            val text = (if (gm.isExpanded(info)) "▾ " else "▸ ") + col.label + ": " + value + "  (" + f.integer(info.count.toLong()) + ")"
            // итоги из футера (кнопка Σ) выводятся в ячейках своих столбцов; название группы не заходит на них
            var limit = table.width
            val sums = ArrayList<Pair<java.awt.Rectangle, String>>()
            if (footer.isVisible) {
                for ((mc, agg) in footer.selected) {
                    val vc = table.convertColumnIndexToView(mc)
                    if (vc < 0 || mc == info.column) continue
                    val rect = table.getCellRect(r, vc, false)
                    sums += rect to "${agg.symbol} ${gm.groupTotal(info, mc, agg, f)}"
                    limit = minOf(limit, rect.x)
                }
            }
            val g2 = g.create(0, y, limit.coerceAtLeast(0), table.rowHeight)
            g2.font = bold
            g2.color = g.color
            g2.drawString(text, 8 + info.level * 20, (table.rowHeight + fm.ascent - fm.descent) / 2)
            g2.dispose()
            for ((rect, sum) in sums) {
                // итог не выходит за свой столбец: если он шире, он прижимается к левому краю и обрезается
                val cell = g.create(rect.x, y, rect.width, table.rowHeight)
                cell.font = bold
                cell.color = g.color
                val x = maxOf(4, rect.width - 6 - fm.stringWidth(sum))
                cell.drawString(sum, x, (table.rowHeight + fm.ascent - fm.descent) / 2)
                cell.dispose()
            }
        }
    }

    /** Итоги футера изменились (или пересчитались): строки групп перерисовываются со свежими значениями. */
    fun totalsChanged() {
        grouped?.clearTotals()
        table.repaint()
    }

    fun comparatorOf(col: GridColumn): Comparator<Any?> =
        if (col.kind == ColType.TEXT) Comparator { a, b -> a.toString().compareTo(b.toString(), ignoreCase = true) }
        else Comparator { a, b ->
            try {
                @Suppress("UNCHECKED_CAST")
                (a as Comparable<Any>).compareTo(b as Any)
            } catch (_: Exception) {
                a.toString().compareTo(b.toString())
            }
        }

    /**
     * Подогнать ширину всех столбцов под значения (Cmd+0): по первым 1000 строкам, подписи не учитываются
     * (у столбца-флажка значение в один знак, а название длинное; подпись обрежется), заданная в настройках ширина текста тоже.
     */
    fun fitAllColumns() {
        for (i in 0 until model.columnCount) fitColumnByValues(i)
    }

    /** То же для одного столбца модели [i] (средний щелчок по заголовку). */
    private fun fitColumnByValues(i: Int) {
        val m = model
        val f = GridFormat.current()
        val fm = table.getFontMetrics(if (f.notNullBold) table.font.deriveFont(java.awt.Font.BOLD) else table.font)
        val col = m.columns[i]
        var width = 0
        for (r in 0 until minOf(m.rowCount, 1000)) {
            val v = m.rows[r][i]
            width = maxOf(width, fm.stringWidth(if (v == null) f.nullText else f.text(col, v)) + 14)
        }
        val viewIndex = table.convertColumnIndexToView(i)
        if (viewIndex < 0) return
        table.columnModel.getColumn(viewIndex).apply { preferredWidth = width.coerceIn(36, 420); this.width = preferredWidth }
    }

    private fun fitColumns(m: GridModel) {
        val fm = table.getFontMetrics(table.font)
        val bold = table.getFontMetrics(table.font.deriveFont(java.awt.Font.BOLD))
        val f = GridFormat.current()
        val sample = minOf(m.rowCount, 200)
        for (i in 0 until m.columnCount) {
            val col = m.columns[i]
            var width = bold.stringWidth(col.label) + 28
            if (col.kind == ColType.TEXT && f.stringWidth > 0) {
                width = maxOf(width, f.stringWidth * fm.charWidth('0') + 12)
            } else {
                for (r in 0 until sample) {
                    val v = m.rows[r][i]
                    width = maxOf(width, bold.stringWidth(if (v == null) f.nullText else f.text(col, v)) + 14)
                }
            }
            table.columnModel.getColumn(i).apply { preferredWidth = width.coerceIn(50, 420); this.width = preferredWidth }
        }
    }
}
