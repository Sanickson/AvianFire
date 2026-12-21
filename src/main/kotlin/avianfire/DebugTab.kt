package avianfire

import avianfire.debug.BlockDef
import avianfire.debug.DebugListener
import avianfire.debug.DebugResult
import avianfire.debug.DebugSession
import avianfire.debug.FrameView
import avianfire.debug.LocalParam
import avianfire.debug.LocalView
import avianfire.debug.PauseInfo
import avianfire.debug.ProcDef
import avianfire.debug.ProcParam
import avianfire.debug.PsqlParser
import avianfire.debug.StepMode
import avianfire.debug.TypeResolver
import avianfire.debug.VarView
import avianfire.debug.isSelectable
import avianfire.debug.normalizeName
import avianfire.debug.statementLines
import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import org.fife.ui.rtextarea.GutterIconInfo
import org.fife.ui.rtextarea.RTextScrollPane
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.Point
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap
import javax.swing.DefaultListModel
import javax.swing.Icon
import javax.swing.JCheckBox
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JList
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.ToolTipManager
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

/** Команды меню «Отладка». */
enum class DebugCommand { INTO, OVER, TO_CURSOR, SKIP, TOGGLE_BREAKPOINT }

private class VarModel(private val canEdit: () -> Boolean, private val onEdit: (VarView, String) -> Unit) : AbstractTableModel() {
    var rows: List<VarView> = emptyList()
        set(value) { field = value; fireTableDataChanged() }

    /** Значение можно изменить, пока выполнение остановлено; большие бинарные значения не правятся. */
    override fun isCellEditable(row: Int, column: Int) = column == 2 && canEdit() && rows.getOrNull(row)?.value !is ByteArray

    override fun setValueAt(value: Any?, row: Int, column: Int) {
        if (column == 2) rows.getOrNull(row)?.let { onEdit(it, value?.toString() ?: "") }
    }

    override fun getRowCount() = rows.size
    override fun getColumnCount() = 3
    override fun getColumnName(column: Int) = when (column) { 0 -> t("col.name"); 1 -> t("col.type"); else -> t("debug.col.value") }
    override fun getValueAt(row: Int, column: Int): Any? = rows[row].let { when (column) { 0 -> it.name; 1 -> it.type ?: ""; else -> formatValue(it.value) } }
}

/** Цветной кружок состояния отладки. */
private class DotIcon(private val color: Color) : Icon {
    override fun getIconWidth() = 12
    override fun getIconHeight() = 12
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as java.awt.Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.color = color
        g2.fillOval(x + 1, y + 1, 10, 10)
        g2.dispose()
    }
}

private val DOT_IDLE = DotIcon(Color(0x9E9E9E))
private val DOT_RUNNING = DotIcon(Color(0xF9A825))
private val DOT_DONE = DotIcon(Color(0x2E7D32))
private val DOT_STOPPED = DotIcon(Color(0xC62828))
private val DOT_STEP = DotIcon(Color(0x1565C0))

/** Значок роли переменной: стрелка внутрь (входной параметр), наружу (выходной) или точка (локальная переменная). */
private class RoleIcon(private val role: avianfire.debug.VarRole) : Icon {
    override fun getIconWidth() = 14
    override fun getIconHeight() = 14
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as java.awt.Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.stroke = java.awt.BasicStroke(1.8f, java.awt.BasicStroke.CAP_ROUND, java.awt.BasicStroke.JOIN_ROUND)
        when (role) {
            avianfire.debug.VarRole.INPUT -> {
                g2.color = Color(0x2E7D32)
                g2.drawLine(x + 1, y + 7, x + 11, y + 7); g2.drawLine(x + 7, y + 3, x + 11, y + 7); g2.drawLine(x + 7, y + 11, x + 11, y + 7)
                g2.drawLine(x + 12, y + 2, x + 12, y + 12)
            }
            avianfire.debug.VarRole.OUTPUT -> {
                g2.color = Color(0x1565C0)
                g2.drawLine(x + 2, y + 2, x + 2, y + 12)
                g2.drawLine(x + 3, y + 7, x + 13, y + 7); g2.drawLine(x + 9, y + 3, x + 13, y + 7); g2.drawLine(x + 9, y + 11, x + 13, y + 7)
            }
            avianfire.debug.VarRole.LOCAL -> {
                g2.color = Color(0x757575)
                g2.fillOval(x + 4, y + 4, 6, 6)
            }
        }
        g2.dispose()
    }
}

/** Делит панель пополам, когда у неё впервые появился размер (до этого положение разделителя берётся из предпочтительных размеров). */
private fun JSplitPane.halveOnFirstShow(share: Double = 0.5) {
    addComponentListener(object : java.awt.event.ComponentAdapter() {
        override fun componentResized(e: java.awt.event.ComponentEvent) {
            if (height > 0) { removeComponentListener(this); setDividerLocation(share) }
        }
    })
}

/** Тип столбца по значениям: интерпретатор отдаёт имена и значения без метаданных, а общей таблице нужны типы. */
private fun inferredColumn(label: String, values: List<Any?>): GridColumn {
    val v = values.firstOrNull { it != null }
    return when (v) {
        is Boolean -> GridColumn(label, java.sql.Types.BOOLEAN, 0, false, "BOOLEAN")
        is Short, is Int -> GridColumn(label, java.sql.Types.INTEGER, 0, false, "INTEGER")
        is Long, is java.math.BigInteger -> GridColumn(label, java.sql.Types.BIGINT, 0, false, "BIGINT")
        is java.math.BigDecimal -> GridColumn(label, java.sql.Types.NUMERIC, v.scale().coerceAtLeast(0), false, "NUMERIC")
        is Float, is Double -> GridColumn(label, java.sql.Types.DOUBLE, 0, false, "DOUBLE PRECISION")
        is java.sql.Timestamp, is java.time.LocalDateTime, is java.time.OffsetDateTime, is java.time.ZonedDateTime -> GridColumn(label, java.sql.Types.TIMESTAMP, 0, false, "TIMESTAMP")
        is java.sql.Date, is java.time.LocalDate -> GridColumn(label, java.sql.Types.DATE, 0, false, "DATE")
        is java.sql.Time, is java.time.LocalTime -> GridColumn(label, java.sql.Types.TIME, 0, false, "TIME")
        else -> GridColumn(label, java.sql.Types.VARCHAR, 0, false, "VARCHAR")
    }
}

private fun gridModelOf(columns: List<String>, rows: List<List<Any?>>): GridModel {
    val cols = columns.mapIndexed { i, c -> inferredColumn(c, rows.map { it.getOrNull(i) }) }
    return GridModel(cols, ArrayList(rows.map { r -> Array<Any?>(cols.size) { i -> ResultCursor.cell(r.getOrNull(i)) } }))
}

private fun formatValue(v: Any?): String = when (v) {
    null -> "NULL"
    is java.math.BigDecimal -> v.toPlainString()
    is ByteArray -> "<${v.size} bytes>"
    else -> v.toString()
}

/** Красный круг в поле слева от строки: точка останова. */
private class BreakpointIcon : Icon {
    override fun getIconWidth() = 12
    override fun getIconHeight() = 12
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as java.awt.Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.color = Color(0xD32F2F)
        g2.fillOval(x + 1, y + 1, 10, 10)
        g2.dispose()
    }
}

/** Синяя стрелка: строка, на которой остановлено выполнение (или оператор вызова в выбранном кадре стека). */
private class CurrentLineIcon : Icon {
    override fun getIconWidth() = 12
    override fun getIconHeight() = 12
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as java.awt.Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.color = Color(0x1A73E8)
        g2.fillPolygon(intArrayOf(x + 1, x + 1, x + 11), intArrayOf(y + 1, y + 11, y + 6), 3)
        g2.dispose()
    }
}

/**
 * Вкладка отладки хранимой процедуры: пошаговое выполнение интерпретатором ([DebugSession]), точки останова слева от строк,
 * переменные и стек вызовов, результат, вычисление выражений. Выполняется на отдельном соединении, изменения по умолчанию
 * откатываются в конце.
 */
class DebugTab(host: EditorHost, private val procName: String, kind: Kind = Kind.PROCEDURES, private val block: BlockDef? = null) :
    ObjectTab(host, kind, if (block != null) null else procName) {
    override val isDebugger: Boolean get() = true

    private enum class State { LOADING, IDLE, RUNNING, PAUSED }

    private var state = State.LOADING
    private var info: RoutineInfo? = null

    /** Значения по умолчанию параметров, заданные выражением (`current_date`…), вычисленные сервером при загрузке. */
    private var resolvedDefaults: Map<String, String?> = emptyMap()

    // отладка триггера: сам триггер, поля его таблицы, умолчания для вставки (считает сервер) и последний запуск
    private var trigger: TriggerInfo? = null
    private var triggerColumns: List<ColumnInfo> = emptyList()
    private var triggerDefaults: Map<String, String?> = emptyMap()
    private var lastTriggerRun: TriggerRun? = null
    private var presetTriggerRun: TriggerRun? = null
    private var def: ProcDef? = null
    private var session: DebugSession? = null

    /** Соединения `EXECUTE STATEMENT` текущего запуска (внешние транзакции живут вместе с транзакцией отладки). */
    private var externals: avianfire.debug.ConnectionProvider? = null
    @Volatile private var closed = false

    /** Точки останова (процедура в верхнем регистре, строка с 1); общие для всех запусков вкладки. */
    private val breakpoints: MutableSet<Pair<String, Int>> = ConcurrentHashMap.newKeySet()

    // показанный кадр
    private var frames: List<FrameView> = emptyList()
    private var shownProc: String? = null
    private var validLines: Set<Int> = emptySet()
    private val validLinesCache = HashMap<String, Set<Int>>()
    private var highlightTag: Any? = null
    private val gutterIcons = ArrayList<GutterIconInfo>()
    private var arrowIcon: GutterIconInfo? = null
    private var updatingStack = false

    /** Остановка на необработанной ошибке: шаги недоступны, можно смотреть переменные и стек, затем завершить. */
    private var pausedOnError = false

    // ---------- компоненты ----------

    private val titleKey = when { block != null -> "debug.title.block"; kind == Kind.INTERNAL_FUNCTIONS -> "debug.title.function"; kind == Kind.TRIGGERS -> "debug.title.trigger"; else -> "debug.title" }
    // текст по центру строки визуально чуть выше значков (нижние выносные элементы букв у центра не считаются): опущен на полтора пикселя
    private val titleLabel = JLabel(t(titleKey, procName)).apply { font = font.deriveFont(Font.BOLD, 14f); border = javax.swing.BorderFactory.createEmptyBorder(3, 0, 0, 0) }

    /** Подсказка справа в строке заголовка: что даст F7 на текущем операторе. */
    private val hintLabel = JLabel().apply { foreground = Color(0x1565C0) }

    /** Обращения интерпретатора к серверу с начала запуска (справа в первой строке). */
    private val serverLabel = JLabel().apply { foreground = Color.GRAY; toolTipText = t("debug.server.tip") }

    private val stateLabel = JLabel(t("debug.state.loading"), DOT_IDLE, javax.swing.SwingConstants.LEADING).apply { iconTextGap = 6 }

    /** [bold] (имя объекта базы) выделяется жирным и ставится перед [text] через запятую. */
    private fun status(dot: Icon, text: String, bold: String? = null) {
        fun esc(v: String) = v.replace("&", "&amp;").replace("<", "&lt;")
        stateLabel.icon = dot
        stateLabel.text = if (bold == null) text else "<html><b>${esc(bold)}</b>, ${esc(text)}</html>"
    }
    // кнопки панели инструментов, как в редакторе объекта: только значки, подсказка «название (клавиши)»
    private fun toolButton(icon: String, tip: String, hotkey: HotkeyAction? = null, detail: String? = null, action: () -> Unit): HotButton =
        Ui.iconButton(icon, tip, hotkey, action).apply {
            this.icon = Icons.large(icon)
            tipDetail = detail
            putClientProperty(com.formdev.flatlaf.FlatClientProperties.BUTTON_TYPE, com.formdev.flatlaf.FlatClientProperties.BUTTON_TYPE_TOOLBAR_BUTTON)
            isFocusable = false
        }

    private val runButton = toolButton("run", t("debug.run"), HotkeyAction.RUN_ROUTINE, t("debug.run.tip")) { onRun() }
    private val intoButton = toolButton("step-into", t("debug.into"), HotkeyAction.DEBUG_INTO, t("debug.into.tip")) { onDebug(DebugCommand.INTO) }
    private val overButton = toolButton("step-over", t("debug.over"), HotkeyAction.DEBUG_OVER, t("debug.over.tip")) { onDebug(DebugCommand.OVER) }
    private val cursorButton = toolButton("to-cursor", t("debug.toCursor"), HotkeyAction.DEBUG_TO_CURSOR, t("debug.toCursor.tip")) { onDebug(DebugCommand.TO_CURSOR) }
    private val skipButton = toolButton("skip", t("debug.skip"), HotkeyAction.DEBUG_SKIP, t("debug.skip.tip")) { onDebug(DebugCommand.SKIP) }
    private val stopButton = toolButton("stop", t("debug.stop"), HotkeyAction.STOP, t("debug.stop.tip")) { onStop() }
    private val helpButton = toolButton("help", t("debug.help"), null, t("debug.help.tip")) { showHelp() }

    // ---------- режимы: объект отладки, SQL-запрос, процедуры и функции ----------

    private enum class Mode { OBJECT, SQL, ROUTINES }

    private val DML_VERBS = setOf("INSERT", "UPDATE", "DELETE", "MERGE")

    private var mode = Mode.OBJECT

    /** Вызов закончился: следующая остановка это возврат на прежнее место, режим не меняем (он уже возвращён в режим входа). */
    private var stayInRoutines = false

    /** Переключатель режима с подсказкой в форме кнопок панели инструментов: жирное название и пояснение. */
    private class ModeToggle(icon: Icon, private val name: () -> String, private val detail: String) : javax.swing.JToggleButton(icon) {
        init {
            putClientProperty(com.formdev.flatlaf.FlatClientProperties.BUTTON_TYPE, com.formdev.flatlaf.FlatClientProperties.BUTTON_TYPE_TOOLBAR_BUTTON)
            isFocusable = false
            javax.swing.ToolTipManager.sharedInstance().registerComponent(this)
        }

        override fun getToolTipText(): String = HotButton.tipHtml(name(), null, detail)
    }

    private val objectNameKey = when {
        block != null -> "debug.mode.object.block"
        kind == Kind.INTERNAL_FUNCTIONS -> "debug.mode.object.function"
        kind == Kind.TRIGGERS -> "debug.mode.object.trigger"
        else -> "debug.mode.object.procedure"
    }
    private val sqlToggle = ModeToggle(Icons.large("sql"), { t("debug.mode.sql") }, t("debug.mode.sql.tip")).apply { addActionListener { setMode(Mode.SQL) } }
    private val routinesToggle = ModeToggle(Icons.large("depends"), { t("debug.mode.routines") }, t("debug.mode.routines.tip")).apply { addActionListener { setMode(Mode.ROUTINES) } }
    private val objectToggle = ModeToggle(
        if (block != null) Icons.large("block") else Icons.largeOf(if (kind == Kind.INTERNAL_FUNCTIONS || kind == Kind.TRIGGERS) kind else Kind.PROCEDURES),
        { t(objectNameKey) }, t("debug.mode.object.tip"),
    ).apply { isSelected = true; addActionListener { setMode(Mode.OBJECT) } }
    private val modeGroup = javax.swing.ButtonGroup().also { it.add(sqlToggle); it.add(routinesToggle); it.add(objectToggle) }

    /** Содержимое режимов друг над другом: показывается одно, остальные скрыты; клавиши и кнопки чужих режимов не действуют. */
    private val modeCards = java.awt.CardLayout()
    private val modePanel = JPanel(modeCards)
    // у FlowLayout отступ и перед первым компонентом: отрицательный отступ слева убирает его, чтобы зазор у названия слева и справа был одинаковым
    private val objectButtons = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply { isOpaque = false; border = javax.swing.BorderFactory.createEmptyBorder(0, -4, 0, 0) }
    // справка стоит последней во всех режимах (у каждого своя); «Остановить» между действиями режима и справкой общая
    private fun tail() = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply { isOpaque = false; isVisible = false }
    private val objectTail = tail().apply { isVisible = true }
    private val sqlTail = tail()
    private val routinesTail = tail()
    private val sqlButtons = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply { isOpaque = false; isVisible = false; border = javax.swing.BorderFactory.createEmptyBorder(0, -4, 0, 0) }

    private fun setMode(m: Mode) {
        // SQL и процедуры работают внутри остановленной сессии: без неё (запрос — транзакция отладки, вызов — отдельный отладчик) они недоступны
        if (m != Mode.OBJECT && !modesAvailable()) { objectToggle.isSelected = true; return }
        mode = m
        when (m) { Mode.SQL -> sqlToggle; Mode.ROUTINES -> routinesToggle; Mode.OBJECT -> objectToggle }.isSelected = true
        modeCards.show(modePanel, m.name)
        objectButtons.isVisible = m == Mode.OBJECT
        sqlButtons.isVisible = m == Mode.SQL
        objectTail.isVisible = m == Mode.OBJECT
        sqlTail.isVisible = m == Mode.SQL
        routinesTail.isVisible = m == Mode.ROUTINES
        SwingUtilities.invokeLater {
            when (m) { Mode.SQL -> queryArea.requestFocusInWindow(); Mode.ROUTINES -> procField.requestFocusInWindow(); Mode.OBJECT -> editor.requestFocusInWindow() }
        }
    }

    private fun modesAvailable() = state != State.IDLE && state != State.LOADING

    private fun updateModes() {
        val available = modesAvailable()
        sqlToggle.isEnabled = available
        routinesToggle.isEnabled = available
        if (!available && mode != Mode.OBJECT) setMode(Mode.OBJECT)
    }
    private var helpDialog: javax.swing.JDialog? = null

    // анализ производительности: счётчики соединения отладки из MON$ с начала запуска до текущей остановки
    private val perfPages = PerfPages(debug = true)
    private var perfBefore: StatSnapshot? = null
    private var perfAttachment = 0L
    private var perfNote: String? = null
    private var runningNanos = 0L
    private var runningSince = 0L

    private var lastValues: List<String?>? = null

    /** Спрашивать ли параметры формой перед запуском (автоматические проверки подставляют значения сами). */
    private var askForParameters = true

    private val editor = object : CodeEditor(20, 80, EditorContext.of(host), editable = false) {
        override fun getToolTipText(e: MouseEvent): String? = variableTip(e) ?: super.getToolTipText(e)
    }.apply {
        ToolTipManager.sharedInstance().registerComponent(this)
        highlightCurrentLine = false
    }
    private val scroll = RTextScrollPane(editor).apply { lineNumbersEnabled = true; isIconRowHeaderEnabled = true }

    private val varModel = VarModel({ state == State.PAUSED && session != null }, ::editVariable)
    private val varTable = Ui.table(varModel).apply {
        autoResizeMode = JTable.AUTO_RESIZE_LAST_COLUMN
        tableHeader.toolTipText = t("debug.vars.edit.tip")
        // «Установить NULL» на выбранной переменной (так же, как ввод слова NULL в ячейку значения)
        hot = mapOf(HotkeyAction.SET_NULL to { varModel.rows.getOrNull(selectedRow.takeIf { it >= 0 }?.let { convertRowIndexToModel(it) } ?: -1)?.let { v -> if (state == State.PAUSED) editVariable(v, "NULL") } })
    }
    // Стек показывается деревом уровней: сверху отлаживаемая процедура, ниже вызванные из неё, текущая (где остановлено) последняя
    private val stackModel = DefaultListModel<FrameView>()
    private val stackList = JList(stackModel).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        cellRenderer = object : javax.swing.DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>, value: Any?, index: Int, selected: Boolean, focus: Boolean): Component {
                super.getListCellRendererComponent(list, "", index, selected, focus)
                val f = value as? FrameView ?: return this
                val current = index == stackModel.size() - 1
                val indent = "&nbsp;&nbsp;&nbsp;".repeat(index)
                val mark = if (index > 0) "↳&nbsp;" else ""
                val name = htmlEscape(f.label)
                text = "<html>$indent$mark" + if (current) {
                    "▶&nbsp;<b>$name</b>&nbsp;&mdash; ${t("debug.stack.at", f.line)}</html>"
                } else {
                    "$name&nbsp;&mdash; <font color='gray'>${t("debug.stack.call", f.line)}</font></html>"
                }
                return this
            }
        }
    }
    private val resultGrid = DataGrid().apply { setCaption(t("debug.result.of"), procName) }
    private var resultColumns: List<String> = emptyList()
    private val resultRows = ArrayList<List<Any?>>()
    private val log = JTextArea().apply { isEditable = false; font = Font(Font.MONOSPACED, Font.PLAIN, 12) }
    private val queryArea = CodeEditor(4, 60, EditorContext.of(host)).apply {
        highlightCurrentLine = false
        // автодополнение: объекты и столбцы базы, а также переменные выбранного кадра
        variables = { frames.getOrNull(selectedFrameIndex())?.vars?.map { it.name to (it.type ?: "") }.orEmpty() }
    }
    /** Последний выполненный запрос по кадрам стека (номер вызова → текст): при возврате в кадр поле показывает его запрос. */
    private val queryTexts = HashMap<Int, String>()
    // общая таблица результата; editSource не задаётся, поэтому правки данных здесь недоступны, даже если запрос из одной таблицы
    private val queryGrid = DataGrid()
    /** Курсор запроса ещё открыт в сессии: можно дочитать порцию. */
    private var queryMoreAvailable = false
    // lateinit нужен: updateSummaryView может сработать при построении вкладки, раньше присвоения (проверка isInitialized)
    @Suppress("UNNECESSARY_LATEINIT")
    private lateinit var resultTabs: JTabbedPane
    private var queryFetching = false
    private val queryMore = Ui.iconButton("fetch-more", t("sql.fetch.more"), null) { fetchQueryRows(SettingsStore.current.fetchChunk) }.apply { isEnabled = false }
    private val queryAll = Ui.iconButton("fetch-all", t("sql.fetch.all"), null) { fetchQueryRows(Int.MAX_VALUE) }.apply { isEnabled = false }
    private val queryStopFetch = Ui.iconButton("stop", t("sql.fetch.stop"), null) { stopQueryFetch() }.apply { isEnabled = false }
    init { queryGrid.apply { addLeading(queryMore); addLeading(queryAll); addLeading(queryStopFetch) } }

    private fun setQueryCursor(open: Boolean) {
        queryMoreAvailable = open
        queryMore.isEnabled = open && !queryFetching
        queryAll.isEnabled = open && !queryFetching
        queryStopFetch.isEnabled = open && !queryFetching
    }

    /** Дочитывает следующую порцию (но не больше предела из настроек) в уже показанную таблицу. */
    private fun fetchQueryRows(count: Int) {
        val s = session ?: return
        if (!queryMoreAvailable || queryFetching) return
        val model = queryGrid.model
        val room = SettingsStore.current.maxResultRows - model.rowCount
        if (room <= 0) { queryGrid.setInfo(rowsInfo(model.rowCount, ReadEnd.LIMIT)); stopQueryFetch(); return }
        queryFetching = true
        setQueryCursor(true)
        s.fetchQuery(minOf(count, room)) { result ->
            SwingUtilities.invokeLater {
                queryFetching = false
                result.onSuccess { r ->
                    model.append(r.rows.map { it.toTypedArray() })
                    val left = SettingsStore.current.maxResultRows - model.rowCount
                    val end = if (!r.truncated) ReadEnd.END else if (left <= 0) ReadEnd.LIMIT else ReadEnd.MORE
                    queryGrid.setInfo(rowsInfo(model.rowCount, end))
                    queryGrid.partial = end != ReadEnd.END
                    if (end == ReadEnd.LIMIT) { s.closeQuery(); setQueryCursor(false) } else setQueryCursor(r.truncated)
                }.onFailure { e ->
                    setQueryCursor(false)
                    setQueryStatus(errorMessage(e).lineSequence().firstOrNull() ?: t("common.error"), error = true)
                }
            }
        }
    }

    private fun stopQueryFetch() {
        session?.closeQuery()
        setQueryCursor(false)
        queryGrid.setInfo(rowsInfo(queryGrid.model.rowCount, ReadEnd.STOPPED))
        queryGrid.partial = true
    }
    /** Строка состояния под таблицей: выполняется, ошибка, сколько строк изменено, результат обрезан; без сообщения скрыта. */
    private val queryInfo = JLabel().apply { foreground = Color.GRAY; isVisible = false; border = javax.swing.BorderFactory.createEmptyBorder(3, 8, 3, 8) }
    private val queryButton = toolButton("run", t("debug.query.run"), HotkeyAction.RUN_ROUTINE, t("debug.query.run.tip")) { runQuery() }
    private val queryHelp = toolButton("help-note", t("debug.query.help"), null, t("debug.query.help.tip")) { showQueryHelp() }

    // ---------- сводка запроса: изменения по таблицам (счётчики MON$ до и после запроса) ----------

    // как в панели «Итого» SQL-редактора: текст только для чтения, имена таблиц базы окрашены и открываются двойным щелчком
    private val summaryArea = ObjectTextArea({ host.objectsProvider() }, { kind, name -> host.openObject(kind, name) })
    private val summaryCheck = javax.swing.JCheckBox().apply {
        isOpaque = false; isFocusable = false
        // не запоминается: сводка нужна редко и только для анализа, на каждой вкладке отладки она сначала выключена
        isSelected = false
    }
    private val summaryTip = HotButton.tipHtml(t("debug.summary.switch"), null, t("debug.summary.switch.tip"))
    private val summaryTitle = JLabel(t("debug.summary"))

    /** Режим «Сводка» включён: после каждого запроса (любого, в том числе select из процедуры) считаются изменения по таблицам. */
    private val summaryOn: Boolean get() = summaryCheck.isSelected

    private fun updateSummaryView() {
        summaryTitle.foreground = if (summaryOn) javax.swing.UIManager.getColor("Label.foreground") else Color.GRAY
        summaryTitle.font = summaryTitle.font.deriveFont(if (summaryOn) Font.BOLD else Font.PLAIN)
        // выключенная сводка недоступна как вкладка: сначала включить переключатель
        if (::resultTabs.isInitialized) {
            resultTabs.setEnabledAt(1, summaryOn)
            if (!summaryOn && resultTabs.selectedIndex == 1) resultTabs.selectedIndex = 0
        }
        if (!summaryOn) summaryArea.text = t("debug.summary.off")
        else if (summaryArea.text.isBlank() || summaryArea.text == t("debug.summary.off")) summaryArea.text = t("debug.summary.empty")
    }

    /** Заголовок вкладки «Сводка»: переключатель и название; название серое, пока сводка выключена. */
    private fun summaryTabHeader(select: () -> Unit): JPanel = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
        isOpaque = false
        add(summaryCheck); add(summaryTitle)
        // подсказка на всех частях заголовка: у каждой своя, иначе мышь над названием или краем вкладки её не показывает
        toolTipText = summaryTip; summaryCheck.toolTipText = summaryTip; summaryTitle.toolTipText = summaryTip
        summaryCheck.addActionListener {
            updateSummaryView()
            if (summaryOn) select()
        }
        // щелчок по названию выбирает вкладку (компонент в заголовке иначе перехватывает мышь)
        val pick = object : MouseAdapter() { override fun mousePressed(e: MouseEvent) { if (summaryOn) select() } }
        summaryTitle.addMouseListener(pick)
        addMouseListener(pick)
        updateSummaryView()
    }

    private fun setQueryStatus(text: String?, error: Boolean = false) {
        queryInfo.text = text.orEmpty()
        queryInfo.foreground = if (error) Color(0xC0392B) else Color.GRAY
        queryInfo.isVisible = !text.isNullOrEmpty()
    }

    /** Подсказка по окну «Запрос» всплывает под значком вопроса. */
    private fun showQueryHelp() {
        val popup = javax.swing.JPopupMenu()
        popup.border = javax.swing.BorderFactory.createEmptyBorder(8, 10, 8, 10)
        popup.add(JLabel("<html><div style='width:340px'>" + htmlEscape(t("debug.query.hint")) + "</div></html>"))
        popup.show(queryHelp, 0, queryHelp.height)
    }

    private val routinesHelp = toolButton("help-note", t("debug.procs.help"), null, t("debug.procs.help.tip")) { showRoutinesHelp() }

    /** Подсказка по режиму «Процедуры и функции» всплывает под значком вопроса (раньше стояла строкой под списком). */
    private fun showRoutinesHelp() {
        val popup = javax.swing.JPopupMenu()
        popup.border = javax.swing.BorderFactory.createEmptyBorder(8, 10, 8, 10)
        popup.add(JLabel("<html><div style='width:340px'>" + htmlEscape(t("debug.procs.hint.paused") + " " + t("debug.procs.hint.how")) + "</div></html>"))
        popup.show(routinesHelp, 0, routinesHelp.height)
    }

    private enum class RefType { LOCAL_PROC, LOCAL_FUNC, PROC, FUNC }

    /** Подпрограмма в списке «Процедуры и функции»: [dynamic] найдена в тексте `EXECUTE STATEMENT`, а не в зависимостях базы. */
    private class ProcRef(val name: String, val type: RefType, val dynamic: Boolean = false) {
        val isFunction: Boolean get() = type == RefType.LOCAL_FUNC || type == RefType.FUNC
        val isLocal: Boolean get() = type == RefType.LOCAL_PROC || type == RefType.LOCAL_FUNC
    }

    private var procRows: List<ProcRef> = emptyList()
    private val procModel = ReadOnlyModel(
        listOf(t("col.name"), t("col.type"), t("debug.procs.col.local"), t("debug.procs.col.dynamic")), emptyList(),
        mapOf(2 to Boolean::class.javaObjectType, 3 to Boolean::class.javaObjectType),
    )
    private val procTable = ZebraTable(procModel).apply {
        setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        autoResizeMode = JTable.AUTO_RESIZE_SUBSEQUENT_COLUMNS
        fillsViewportHeight = true
        // имя с иконкой объекта, как в дереве
        columnModel.getColumn(0).cellRenderer = object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(table: JTable, value: Any?, selected: Boolean, focus: Boolean, row: Int, column: Int): Component {
                val p = value as? ProcRef
                super.getTableCellRendererComponent(table, p?.name ?: "", selected, focus, row, column)
                icon = p?.let { Icons.of(if (it.isFunction) Kind.INTERNAL_FUNCTIONS else Kind.PROCEDURES) }
                return this
            }
        }
        columnModel.getColumn(1).preferredWidth = 90
        columnModel.getColumn(2).preferredWidth = 80
        columnModel.getColumn(3).preferredWidth = 130
    }
    private val callResultGrid = DataGrid().apply { setCaption(t("debug.call.result") + ":", t("debug.procs.result.none")) }
    private val procField = JTextField(26).apply { toolTipText = t("debug.procs.field.tip") }
    /** Подсказка имён хранимых процедур и функций из дерева объектов при наборе в поле имени. */
    private val procSuggest = NameSuggest(procField, {
        host.objectsProvider()?.filter { it.kind == Kind.PROCEDURES || it.kind == Kind.INTERNAL_FUNCTIONS }?.flatMap { it.names }.orEmpty()
    }, { name ->
        val functions = host.objectsProvider()?.firstOrNull { it.kind == Kind.INTERNAL_FUNCTIONS }?.names.orEmpty()
        Icons.of(if (functions.any { it == name }) Kind.INTERNAL_FUNCTIONS else Kind.PROCEDURES)
    }) { debugProcedure(it) }
    private val procButton = Ui.button(t("debug.procs.debug")) { debugProcedure(procField.text) }.apply { toolTipText = HotButton.tipHtml(t("debug.procs.debug"), null, t("debug.procs.debug.tip")) }
    private val callValues = HashMap<String, List<String?>>()
    @Suppress("UNNECESSARY_LATEINIT") // innerTabs спрашивают из конструктора базового класса, до создания панели
    private lateinit var bottomTabs: JTabbedPane

    /** Идёт выбор вкладки программой, а не пользователем. */
    private var autoSelecting = false

    /** Вкладка, которую пользователь выбрал сам (вернёмся на неё, когда программа переключала вкладки сама, а потом отладка вышла назад). */
    private var userTab = 0

    /** Программа переключила вкладку сама (на «Переменные» при входе в процедуру), пользователь после этого вкладки не трогал. */
    private var autoMoved = false

    /** Глубина стека, с которой началось автопереключение: на выбранную пользователем вкладку возвращаемся, когда отладка снова на этой глубине. */
    private var autoBase = 0


    private fun selectBottomTab(index: Int) {
        if (index < 0 || index >= bottomTabs.tabCount || bottomTabs.selectedIndex == index) return
        autoSelecting = true
        try { bottomTabs.selectedIndex = index } finally { autoSelecting = false }
    }

    private fun bottomTabIndex(title: String) = (0 until bottomTabs.tabCount).firstOrNull { bottomTabs.getTitleAt(it) == title } ?: -1
    override val innerTabs: JTabbedPane? get() = if (::bottomTabs.isInitialized) bottomTabs else null
    private val procLabel = JLabel(t("debug.procs.of", procName)).apply { foreground = Color.GRAY }
    private var procsFor: String? = null
    private val procsCache = HashMap<String, List<ProcRef>>()

    /** Локальные подпрограммы показанного кадра и хранимые процедуры и функции, которые использует его процедура. */
    private var localRefs: List<ProcRef> = emptyList()
    private var storedRefs: List<ProcRef> = emptyList()
    private val breakpointIcon = BreakpointIcon()
    private val currentIcon = CurrentLineIcon()

    init {
        add(headerWithStripe(buildHeader()), BorderLayout.NORTH)
        val bottom = JTabbedPane().also { Ui.cardTabs(it); Ui.indentFirstTab(it); Ui.matchTabHeight(it); bottomTabs = it }.apply {
            // вкладку выбрал пользователь (не программа): автоматический возврат на прежнюю вкладку отменяется
            addChangeListener { if (!autoSelecting) { userTab = selectedIndex; autoMoved = false } }
            // вкладка анализа открыта: снимок статистики берётся сейчас
            addChangeListener { if (perfTabShown() && perfBefore != null && (state == State.PAUSED || session != null)) refreshPerf() }
            addTab(t("debug.vars"), TabGap.wrap(JScrollPane(varTable)))
            addTab(t("debug.stack"), TabGap.wrap(JScrollPane(stackList)))
            addTab(t("debug.result"), JPanel(BorderLayout()).apply {
                add(resultGrid, BorderLayout.CENTER)
            })
            TabGap.mark(perfPages.graphPanel)
            TabGap.mark(perfPages.detailsPanel)
            addTab(t("routine.tab.perf"), perfPages.graphPanel)
            addTab(t("routine.tab.details"), perfPages.detailsPanel)
            addTab(t("debug.messages"), TabGap.wrap(JScrollPane(log)))
            listOf("dbg.vars", "dbg.stack", "dbg.result", "dbg.perf", "dbg.perf", "dbg.messages").forEachIndexed { i, k -> setToolTipTextAt(i, TabTips.text(k)) }
        }
        // режимы переключаются значками в шапке: объект отладки (код и вкладки наблюдения), SQL-запрос, процедуры и функции
        val queryView = JPanel(BorderLayout(0, 0)).apply {
            border = TabGap.gapBorder()
            // поле запроса и таблица результата разделены движком: размер каждого меняется мышью
            // под полем запроса две вкладки: «Результат» (таблица) и «Сводка» (изменения по таблицам) с переключателем на заголовке
            resultTabs = JTabbedPane().also { Ui.cardTabs(it); Ui.matchTabHeight(it) }.apply {
                addTab(t("debug.query.result"), queryGrid)
                addTab(t("debug.summary"), TabGap.wrap(JScrollPane(summaryArea)))
                setTabComponentAt(1, summaryTabHeader { selectedIndex = 1 })
                setToolTipTextAt(0, HotButton.tipHtml(t("debug.query.result"), null, t("debug.query.result.tip")))
                setToolTipTextAt(1, summaryTip)
                setEnabledAt(1, summaryOn)
            }
            add(JSplitPane(JSplitPane.VERTICAL_SPLIT,
                JPanel(BorderLayout()).apply {
                    // слева и справа вплотную, как таблица результата под ним: кнопок рядом с полем больше нет
                    add(JScrollPane(queryArea).apply { minimumSize = Dimension(100, 40) }, BorderLayout.CENTER)
                },
                resultTabs,
            ).apply { resizeWeight = 0.5; Ui.quietDivider(this); halveOnFirstShow() }, BorderLayout.CENTER)
            add(queryInfo, BorderLayout.SOUTH)
        }
        val routinesView = JPanel(BorderLayout(0, 4)).apply {
            border = TabGap.gapBorder()
            add(JPanel(BorderLayout(6, 0)).apply {
                border = javax.swing.BorderFactory.createEmptyBorder(0, 4, 0, 4)
                add(JLabel(t("debug.procs.name")), BorderLayout.WEST)
                add(procField, BorderLayout.CENTER)
                add(procButton, BorderLayout.EAST)
            }, BorderLayout.NORTH)
            add(JSplitPane(JSplitPane.VERTICAL_SPLIT,
                JPanel(BorderLayout(0, 2)).apply { add(procLabel.apply { border = javax.swing.BorderFactory.createEmptyBorder(0, 8, 0, 8) }, BorderLayout.NORTH); add(JScrollPane(procTable), BorderLayout.CENTER) },
                JPanel(BorderLayout(0, 2)).apply { add(callResultGrid, BorderLayout.CENTER) },
            ).apply { resizeWeight = 0.5; Ui.quietDivider(this); halveOnFirstShow() }, BorderLayout.CENTER)
        }
        modePanel.add(JSplitPane(JSplitPane.VERTICAL_SPLIT, scroll, bottom)
            .apply { resizeWeight = 0.55; Ui.quietDivider(this); halveOnFirstShow(0.55) }, Mode.OBJECT.name)
        modePanel.add(queryView, Mode.SQL.name)
        modePanel.add(routinesView, Mode.ROUTINES.name)
        add(modePanel, BorderLayout.CENTER)
        updateModes()

        stackList.addListSelectionListener { if (!it.valueIsAdjusting && !updatingStack && stackList.selectedIndex >= 0) showFrame(selectedFrameIndex()) }
        scroll.gutter.components.forEach { c ->
            c.addMouseListener(object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    if (e.button != MouseEvent.BUTTON1) return
                    val offset = editor.viewToModel2D(Point(0, e.y))
                    val line = runCatching { editor.getLineOfOffset(offset) + 1 }.getOrNull() ?: return
                    toggleBreakpoint(line)
                }
            })
        }
        procTable.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                // выбор из списка это и есть намерение отлаживать: один щелчок сразу входит в отладку (на двойном щелчке не повторяем)
                if (e.clickCount == 1 && e.button == MouseEvent.BUTTON1 && procTable.rowAtPoint(e.point) >= 0) selectedProc()?.let { debugProcedure(it.name) }
            }
        })
        procTable.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) selectedProc()?.let { p -> procField.text = p.name } }
        procField.addActionListener { debugProcedure(procField.text) }
        // Enter на выбранной строке списка тоже входит в отладку (стрелки только выбирают)
        procTable.inputMap.put(javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ENTER, 0), "debugSelected")
        procTable.actionMap.put("debugSelected", object : javax.swing.AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent) { selectedProc()?.let { debugProcedure(it.name) } }
        })
        setState(State.LOADING)
        load()
    }

    private fun buildHeader(): JPanel = JPanel(BorderLayout()).apply {
        fun separator() = javax.swing.JSeparator(javax.swing.SwingConstants.VERTICAL).apply { preferredSize = Dimension(2, 26) }
        add(JPanel(BorderLayout()).apply {
            add(JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
                border = javax.swing.BorderFactory.createEmptyBorder(2, 6, 0, 0)
                // переключатели режимов слева от названия: значок самого объекта отладки ближе всего к тексту
                add(sqlToggle); add(routinesToggle); add(objectToggle)
                add(titleLabel)
                objectButtons.apply { add(runButton); add(separator()); add(intoButton); add(overButton); add(cursorButton); add(skipButton); add(separator()) }
                sqlButtons.apply { add(queryButton); add(separator()) }
                objectTail.apply { add(separator()); add(helpButton) }
                sqlTail.apply { add(separator()); add(queryHelp) }
                routinesTail.apply { add(separator()); add(routinesHelp) }
                // «Остановить отладку» есть в любом режиме: завершить сессию можно, не возвращаясь в режим объекта
                add(objectButtons); add(sqlButtons); add(stopButton); add(objectTail); add(sqlTail); add(routinesTail)
            }, BorderLayout.CENTER)
            add(serverLabel.apply { border = javax.swing.BorderFactory.createEmptyBorder(0, 8, 0, 12) }, BorderLayout.EAST)
        }, BorderLayout.NORTH)
        // строка статуса: состояние отладки и рядом что сделает «Шаг внутрь» на текущем операторе
        add(JPanel(FlowLayout(FlowLayout.LEFT, 14, 0)).apply {
            // сверху отступ от ряда кнопок; снизу ничего: там и так полоска выполнения (4 px) и отступ рамки редактора
            border = javax.swing.BorderFactory.createEmptyBorder(4, 4, 0, 10)
            add(stateLabel)
            add(hintLabel)
        }, BorderLayout.CENTER)
    }

    // ---------- инструкция ----------

    /** Мини-инструкция: чем отладчик отличается от сервера (окно не модальное, одно на вкладку). */
    private fun showHelp() {
        helpDialog?.takeIf { it.isDisplayable }?.let { it.toFront(); return }
        val sections = listOf("engine", "rollback", "autonomous", "external", "queries", "probe", "routines", "triggers", "block", "skip", "unsupported")
        val html = StringBuilder("<html><body style='margin:8px'><p>").append(t("debug.help.intro")).append("</p>")
        for (id in sections) html.append("<h3>").append(t("debug.help.$id.title")).append("</h3><p>").append(t("debug.help.$id.text")).append("</p>")
        html.append("<p><i>").append(t("debug.help.outro")).append("</i></p></body></html>")
        val pane = javax.swing.JEditorPane("text/html", html.toString()).apply {
            isEditable = false
            putClientProperty(javax.swing.JEditorPane.HONOR_DISPLAY_PROPERTIES, true)
            caretPosition = 0
        }
        val dialog = javax.swing.JDialog(SwingUtilities.getWindowAncestor(this), t("debug.help.title"), java.awt.Dialog.ModalityType.MODELESS).apply {
            contentPane.add(JScrollPane(pane), BorderLayout.CENTER)
            contentPane.add(JPanel(FlowLayout(FlowLayout.RIGHT)).apply { add(Ui.button(t("common.close")) { dispose() }) }, BorderLayout.SOUTH)
            size = Dimension(720, 620)
            setLocationRelativeTo(this@DebugTab)
        }
        helpDialog = dialog
        dialog.isVisible = true
    }

    // ---------- загрузка ----------

    private fun load() {
        if (block != null) return loadBlock(block)
        if (kind == Kind.TRIGGERS) return loadTrigger()
        async({ m, c ->
            val routine = if (kind == Kind.INTERNAL_FUNCTIONS) m.function(procName) else m.procedure(procName)
            routine to (routine?.let { ParamValues.resolve(c, it.inputs) } ?: emptyMap())
        }) { r ->
            r.onSuccess { (routine, resolved) ->
                if (routine == null) { fatal("procedure not found"); return@onSuccess }
                info = routine
                resolvedDefaults = resolved
                val parsed = runCatching { ProcDef.from(routine) }
                if (parsed.isFailure) {
                    editor.text = routine.source
                    fatal(parsed.exceptionOrNull()?.message ?: "parse error")
                    return@onSuccess
                }
                def = parsed.getOrThrow()
                resultColumns = def!!.resultColumns
                showResult(top = true)
                showSource(def!!.name, def!!.source, def!!.body)
                showProcedures(def!!.name, def!!.source, emptyList())
                setState(State.IDLE)
            }.onFailure { showError(it); setState(State.IDLE) }
        }
    }

    /** `EXECUTE BLOCK` из редактора запросов: как процедура без объекта в базе, значения входов берутся из заголовка блока. */
    private fun loadBlock(b: BlockDef) {
        val inputs = b.inputs.map { p -> localParamInfo(LocalParam(p.name, p.type, p.default?.takeIf { it != "?" })) }
        val outputs = b.outputs.map { p -> ParamInfo(p.name, p.type, false, null, null) }
        val routine = RoutineInfo(RoutineKind.PROCEDURE, procName, inputs, outputs, null, b.display, null)
        info = routine
        val parsed = runCatching {
            ProcDef(
                procName, b.inputs.map { ProcParam(it.name, it.type, null) }, b.outputs.map { ProcParam(it.name, it.type, null) },
                PsqlParser.parse(b.body), b.display,
            )
        }
        if (parsed.isFailure) {
            editor.text = b.display
            return fatal(parsed.exceptionOrNull()?.message ?: "parse error")
        }
        def = parsed.getOrThrow()
        async({ _, c -> ParamValues.resolve(c, inputs) }) { r ->
            resolvedDefaults = r.getOrDefault(emptyMap())
            resultColumns = def!!.resultColumns
            showResult(top = true)
            showSource(def!!.name, def!!.source, def!!.body)
            showProcedures(def!!.name, def!!.source, emptyList())
            setState(State.IDLE)
        }
    }

    /** Триггер таблицы: как процедура со входами `NEW.*`, `OLD.*` и флагами события; триггеры базы и DDL не отлаживаются. */
    private fun loadTrigger() {
        async({ m, c ->
            val found = m.trigger(procName)
            val relation = found?.relation?.takeIf { !found.isDdl && !found.isDatabase }
            val columns = relation?.let { m.columns(it) }.orEmpty()
            val defaults = relation?.let { runCatching { TriggerRunDialog.serverDefaults(c, it) }.getOrDefault(emptyMap()) }.orEmpty()
            Triple(found, columns, defaults)
        }) { r ->
            r.onSuccess { (found, columns, defaults) ->
                if (found == null) { fatal("trigger not found"); return@onSuccess }
                trigger = found
                if (found.isDdl || found.isDatabase || found.relation == null) {
                    editor.text = found.source
                    fatal(t("debug.cannot.trigger"), raw = true)
                    return@onSuccess
                }
                triggerColumns = columns
                triggerDefaults = defaults
                val parsed = runCatching { ProcDef.fromTrigger(found, columns) }
                if (parsed.isFailure) {
                    editor.text = found.source
                    fatal(parsed.exceptionOrNull()?.message ?: "parse error")
                    return@onSuccess
                }
                def = parsed.getOrThrow()
                resultColumns = def!!.resultColumns
                showResult(top = true)
                showSource(def!!.name, def!!.source, def!!.body)
                showProcedures(def!!.name, def!!.source, emptyList())
                setState(State.IDLE)
            }.onFailure { showError(it); setState(State.IDLE) }
        }
    }

    private fun fatal(message: String, raw: Boolean = false) {
        val shown = if (raw) message else t("debug.cannot", message)
        status(DOT_STOPPED, shown)
        log.append(shown + "\n")
        listOf(runButton, intoButton, overButton, cursorButton, skipButton, stopButton).forEach { it.isEnabled = false }
        state = State.LOADING
    }

    /** Форма ввода параметров; null, если пользователь отказался. Без входных параметров форма не показывается. */
    private fun askParameters(then: (List<String?>) -> Unit) {
        // форма триггера пока модальная
        if (kind == Kind.TRIGGERS) { askTriggerValues()?.let(then); return }
        val inputs = info?.inputs ?: return then(emptyList())
        if (inputs.isEmpty()) return then(emptyList())
        if (!askForParameters) return then(lastValues ?: List(inputs.size) { null })
        // у блока нет постоянного имени, общая история запусков не нужна
        val key = if (block != null) null else RunHistory.key(entry, kind, procName)
        paramsCover.show(window, t("params.title", procName), inputs, lastValues, key, emptyList(), resolvedDefaults, closed = ::focusEditor) { values ->
            lastValues = values
            then(values)
        }
    }

    /** Форма входных параметров на всю вкладку (не модальное окно); пока она открыта, горячие клавиши вкладки не действуют. */
    private val paramsCover by lazy { ParamCover(this) }
    private val paramsOpen get() = paramsCover.open

    private fun focusEditor() { SwingUtilities.invokeLater { editor.requestFocusInWindow() } }

    override fun focusContent() {
        if (paramsCover.restoreFocus()) return
        super.focusContent()
    }

    override fun onCycleInnerTab(delta: Int) { if (!paramsOpen) super.onCycleInnerTab(delta) }
    override fun onInnerTab(tab: InnerTab) { if (!paramsOpen) super.onInnerTab(tab) }

    /** Как форма выбора строки читает базу (запись ей не нужна). */
    private val pickerStore = object : RowStore {
        override fun <T> meta(work: (Metadata) -> T, done: (Result<T>) -> Unit) = async({ m, _ -> work(m) }, done)
        override fun <T> read(work: (Connection) -> T, done: (Result<T>) -> Unit) = async({ _, c -> work(c) }, done)
        override fun <T> write(work: (Connection) -> T, done: (Result<T>) -> Unit) = done(Result.failure(UnsupportedOperationException("read only")))
        override fun fail(e: Throwable) = showError(e)
        override val dialogParent: java.awt.Component? get() = window
        override fun canWrite() = false
    }

    /** Форма запуска триггера; значения в порядке входов [def]: флаги события, поля NEW, поля OLD. */
    private fun askTriggerValues(): List<String?>? {
        val trg = trigger ?: return null
        val top = def ?: return null
        val run = presetTriggerRun ?: TriggerRunDialog.ask(window, trg, triggerColumns, triggerDefaults, pickerStore, lastTriggerRun) ?: return null
        lastTriggerRun = run
        return top.inputs.map { p ->
            when {
                p.name in ProcDef.EVENT_FLAGS -> if (p.name == flagOf(run.event)) "true" else "false"
                p.name.startsWith("NEW.") -> run.new[p.name.removePrefix("NEW.")]
                else -> run.old[p.name.removePrefix("OLD.")]
            }
        }
    }

    private fun flagOf(event: String) = when (event) { "INSERT" -> "INSERTING"; "UPDATE" -> "UPDATING"; else -> "DELETING" }

    // ---------- состояние и кнопки ----------

    private fun setState(s: State) {
        // время, пока выполнение идёт (не стоит на остановке): для анализа производительности
        if (s == State.RUNNING && state != State.RUNNING) { runningSince = System.nanoTime(); setRunBusy(true) }
        if (s != State.RUNNING && state == State.RUNNING) { runningNanos += System.nanoTime() - runningSince; if (s == State.PAUSED) { if (pausedOnError) markRunFailed() else markRunPaused() }; setRunBusy(false) }
        state = s
        // курсор запроса закрывается при продолжении выполнения: дочитывать больше нечего
        if (s != State.PAUSED && queryMoreAvailable) {
            setQueryCursor(false)
            queryGrid.setInfo(rowsInfo(queryGrid.model.rowCount, ReadEnd.STOPPED))
        }
        val idle = s == State.IDLE
        val paused = s == State.PAUSED
        runButton.isEnabled = idle || paused
        runButton.tipName = if (paused && pausedOnError) t("debug.finish") else if (paused) t("debug.continue") else t("debug.run")
        runButton.tipDetail = t(if (paused && pausedOnError) "debug.finish.tip" else if (paused) "debug.continue.tip" else "debug.run.tip")
        val stepping = paused && !pausedOnError
        intoButton.isEnabled = idle || stepping
        overButton.isEnabled = idle || stepping
        cursorButton.isEnabled = stepping
        skipButton.isEnabled = paused
        skipButton.tipName = t(if (paused && pausedOnError) "debug.skipError" else "debug.skip")
        skipButton.tipDetail = t(if (paused && pausedOnError) "debug.skipError.tip" else "debug.skip.tip")
        stopButton.isEnabled = s == State.RUNNING || paused
        if (s == State.IDLE && stateLabel.text == t("debug.state.loading")) status(DOT_IDLE, t("debug.state.idle"))
        if (s == State.RUNNING) status(DOT_RUNNING, t("debug.state.running"))
        if (s != State.PAUSED) hintLabel.text = ""
        if (s == State.IDLE || s == State.LOADING) serverLabel.text = ""
        procButton.isEnabled = paused
        updateModes()
    }

    /** F5: перечитать процедуру (после правки в редакторе); во время выполнения не действует. */
    override fun reload() {
        if (state == State.IDLE && !paramsOpen) load()
    }

    override fun onRun() {
        if (paramsOpen) return
        // в режиме SQL та же клавиша выполняет запрос (как стрелка в шапке), в режиме процедур она не действует
        if (mode == Mode.SQL) return runQuery()
        if (mode != Mode.OBJECT) return
        when (state) {
            State.IDLE -> startRun(true)
            // до следующей точки останова, а если её нет, до конца текущей процедуры: из вызванной это возвращает в вызывающую,
            // из самой верхней (глубина 0 никогда не «выходит» выше) выполняет всё до конца
            State.PAUSED -> resume(StepMode.OUT)
            else -> {}
        }
    }

    override fun onStop() {
        if (paramsOpen) return
        session?.takeIf { it.running }?.stop()
    }

    override fun onDebug(command: DebugCommand) {
        if (paramsOpen) return
        if (mode != Mode.OBJECT) return
        when (command) {
            DebugCommand.TOGGLE_BREAKPOINT -> toggleBreakpoint(editor.caretLineNumber + 1)
            DebugCommand.INTO -> if (state == State.IDLE) startRun(true) else if (!enterQuery()) resume(StepMode.INTO)
            DebugCommand.OVER -> if (state == State.IDLE) startRun(true) else resume(StepMode.OVER)
            DebugCommand.SKIP -> if (state == State.PAUSED) {
                pausedOnError = false
                setState(State.RUNNING)
                clearPosition()
                session?.skip()
            }
            DebugCommand.TO_CURSOR -> if (state == State.PAUSED) {
                val proc = shownProc ?: return
                setState(State.RUNNING)
                clearPosition()
                session?.resume(StepMode.TO_CURSOR, proc, editor.caretLineNumber + 1)
            }
        }
    }

    /** Подсвеченные вызовы процедур в запросе текущего оператора. */
    private val probeTags = ArrayList<Any>()

    /** Процедуры, в которые можно войти из запроса на текущей строке (только остановка на самом вложенном кадре, не на ошибке). */
    private fun probes(): List<avianfire.debug.ProbeView> =
        if (state != State.PAUSED || pausedOnError || selectedFrameIndex() != 0) emptyList() else frames.firstOrNull()?.probes.orEmpty()

    private fun probeText(p: avianfire.debug.ProbeView) = "${p.name}(${p.args})"

    /**
     * F7 на запросе, который вызывает процедуру: вход в неё (если одна; из нескольких выбирается в меню). Возвращает false, если
     * входить некуда и F7 это обычный шаг.
     */
    private fun enterQuery(): Boolean {
        val list = probes()
        if (list.isEmpty()) return false
        if (list.size == 1) { probe(0); return true }
        val menu = JPopupMenu()
        // общий заголовок «Шаг внутрь →», в пунктах только имена с значками процедуры или функции
        menu.add(JLabel(t("debug.into") + " →").apply {
            font = font.deriveFont(Font.BOLD)
            foreground = Color.GRAY
            border = javax.swing.BorderFactory.createEmptyBorder(4, 12, 4, 12)
        })
        list.forEachIndexed { i, p ->
            menu.add(JMenuItem(p.name, Icons.of(if (p.isFunction) Kind.INTERNAL_FUNCTIONS else Kind.PROCEDURES)).apply { addActionListener { probe(i) } })
        }
        menu.addSeparator()
        menu.add(JMenuItem(t("debug.probe.whole")).apply { addActionListener { resume(StepMode.INTO) } })
        val at = runCatching { editor.modelToView2D(lineStartOffset(frames[0].line)) }.getOrNull()
        menu.show(editor, 20, ((at?.y ?: 0.0) + (at?.height ?: 16.0)).toInt())
        return true
    }

    /** Вход в вызов [index]: если все аргументы известны, сразу; иначе форма значений, где известные уже подставлены. */
    private fun probe(index: Int) {
        val s = session ?: return
        val p = probes().getOrNull(index) ?: return
        s.probePlan(index) { r -> SwingUtilities.invokeLater { onProbePlan(s, index, p.name, r) } }
    }

    private fun onProbePlan(s: DebugSession, index: Int, name: String, plan: Result<avianfire.debug.ProbePlanView>) {
        if (closed || state != State.PAUSED || session !== s) return
        val p = plan.getOrElse { e -> log.append(t("debug.call.failed", name, errorMessage(e)) + "\n"); notices.error(errorMessage(e).lineSequence().first(), always = true); return }
        if (p.known.all { it }) { startProbeCall(s, index, name, p.values); return }
        val known = p.values.indices.filter { p.known[it] }.associateWith { ParamValues.text(p.values[it]) }
        callFromPause(normalizeName(name), probeIndex = index, known = known)
    }

    private fun startProbeCall(s: DebugSession, index: Int, name: String, values: List<Any?>) {
        val origin = mode
        clearCallResult()
        pausedOnError = false
        setState(State.RUNNING)
        clearPosition()
        s.probe(index, values) { result -> SwingUtilities.invokeLater { onCallDone(name, result, origin) } }
    }

    private fun resume(mode: StepMode) {
        if (state != State.PAUSED) return
        pausedOnError = false
        setState(State.RUNNING)
        clearPosition()
        session?.resume(mode)
    }

    // ---------- запуск ----------

    private fun startRun(stopAtStart: Boolean) {
        if (paramsOpen) return
        val top = def ?: return
        askParameters { values -> beginRun(top, values, stopAtStart) }
    }

    private fun beginRun(top: ProcDef, values: List<String?>, stopAtStart: Boolean) {
        if (state != State.IDLE) return
        setState(State.RUNNING)
        queryTexts.clear()
        resultRows.clear()
        resultColumns = top.resultColumns
        resultGrid.setModel(gridModelOf(resultColumns, emptyList()))
        resultGrid.setInfo("")
        resultGrid.setCaption(t("debug.result.of"), top.name)
        log.text = ""
        clearCallResult()
        runningNanos = 0
        perfBefore = null
        perfNote = null
        perfPages.show(null, t("debug.perf.empty"))
        val perfDb = host.dbProvider()
        asyncTx({ c ->
            c.rollback()
            endExternals()
            if (perfDb != null) startPerf(c, perfDb)
            c
        }) { r ->
            r.onSuccess { c ->
                launch(c, top, values, stopAtStart)
            }.onFailure { setState(State.IDLE); showError(it) }
        }
    }

    private fun launch(c: Connection, top: ProcDef, values: List<String?>, stopAtStart: Boolean) {
        val db = host.dbProvider() ?: run { setState(State.IDLE); return }
        val m = db.engine.metadata(c)
        val types = TypeResolver(m)
        // кэши процедур и функций используются только рабочим потоком сессии
        val cache = HashMap<String, ProcDef?>()
        val functionCache = HashMap<String, ProcDef?>()
        if (top.returnType == null) cache[normalizeName(top.name)] = top else functionCache[normalizeName(top.name)] = top
        val userFunctions by lazy { m.userFunctionNames().map { normalizeName(it) }.toSet() }
        val loader = { name: String -> cache.getOrPut(name) { m.procedure(name)?.let { ProcDef.from(it) } } }
        val functionLoader = { name: String ->
            if (name !in functionCache && name !in userFunctions) null else functionCache.getOrPut(name) { m.function(name)?.let { ProcDef.from(it) } }
        }
        val listener = object : DebugListener {
            override fun paused(info: PauseInfo) { SwingUtilities.invokeLater { onPaused(info) } }
            override fun row(columns: List<String>, values: List<Any?>) { SwingUtilities.invokeLater { addResultRow(values) } }
            override fun finished(result: DebugResult) { SwingUtilities.invokeLater { onFinished(result) } }
            override fun log(message: String) { SwingUtilities.invokeLater { log.append(message + "\n") } }
            override fun refreshed(info: PauseInfo) { SwingUtilities.invokeLater { frames = info.frames; showFrame(selectedFrameIndex()) } }
        }
        val provider = db.connectionProvider()
        externals = provider
        // имена объектов из дерева: поиск вызовов для F7 не обращается к серверу
        val categories = host.objectsProvider()
        fun names(kind: Kind) = categories?.firstOrNull { it.kind == kind }?.names?.mapTo(HashSet()) { normalizeName(it) }
        val knownProcedures = if (categories == null) null else names(Kind.PROCEDURES).orEmpty()
        val knownFunctions = if (categories == null) null else names(Kind.INTERNAL_FUNCTIONS).orEmpty()
        val s = DebugSession(c, top, loader, types::resolve, values, listener, breakpoints, stopAtStart, provider, functionLoader, knownProcedures, knownFunctions)
        session = s
        s.start()
    }

    /** Строка результата отлаживаемой (верхней) процедуры; на экране сразу, если не показан результат другого кадра. */
    private fun addResultRow(values: List<Any?>) {
        resultRows += values
        if (state != State.PAUSED) showResult(top = true)
    }

    /** Вкладка «Результат»: у верхней процедуры всё, что она вернула за запуск, у кадра стека то, что этот кадр уже выдал. */
    private fun showResult(top: Boolean, frame: FrameView? = null) {
        val name = if (top || frame == null) def?.name ?: procName else frame.procName
        val columns = if (top || frame == null) resultColumns else frame.resultColumns
        val rows = if (top || frame == null) ArrayList(resultRows) else frame.resultRows
        if (columns.isEmpty()) resultGrid.setCaption(t("debug.result.none.pre"), name, t("debug.result.none.post")) else resultGrid.setCaption(t("debug.result.of"), name)
        resultGrid.setModel(gridModelOf(columns, rows))
        resultGrid.setInfo(if (columns.isEmpty()) "" else rowsInfo(rows.size, ReadEnd.END))
    }

    private fun onPaused(info: PauseInfo) {
        pausedOnError = info.reason == avianfire.debug.PauseReason.ERROR
        val deeper = info.frames.size > frames.size && frames.isNotEmpty()
        // выполнение остановилось (шаг, точка останова, вход в вызванную подпрограмму): смотреть нужно на код
        if (stayInRoutines) stayInRoutines = false else setMode(Mode.OBJECT)
        if (autoMoved && info.frames.size <= autoBase) { selectBottomTab(userTab); autoMoved = false }
        // вошли в процедуру (шагом или из запроса): сразу переменные
        if (deeper) {
            if (!autoMoved) { autoMoved = true; autoBase = frames.size }
            selectBottomTab(bottomTabIndex(t("debug.vars")))
        }
        frames = info.frames
        updatingStack = true
        stackModel.clear()
        info.frames.asReversed().forEach { stackModel.addElement(it) }
        stackList.selectedIndex = stackModel.size() - 1
        updatingStack = false
        setState(State.PAUSED)
        stopText = if (pausedOnError) t("debug.state.error", info.error?.lineSequence()?.firstOrNull() ?: "") else ""
        serverLabel.text = if (info.serverCalls > 0) t("debug.server.calls", info.serverCalls, info.serverMillis) else ""
        showFrame(0)
        if (pausedOnError) log.append(t("debug.state.error", info.error ?: "") + "\n")
        refreshPerf()
    }

    /** Начало замера: соединение запуска и снимок счётчиков до первого оператора. Вызывать не из потока интерфейса. */
    private fun startPerf(c: Connection, db: Db) {
        try {
            perfAttachment = Perf.attachmentId(c)
            perfBefore = db.pooled(entry.readOnly) { _, monitor -> Perf.snapshot(monitor, perfAttachment) }
        } catch (e: Exception) {
            perfBefore = null
            perfNote = errorMessage(e).lineSequence().first()
        }
    }

    /** Анализ на текущей остановке (и по окончании): разница счётчиков от начала запуска. */
    private fun refreshPerf(force: Boolean = false) {
        // снимок это несколько запросов к MON$ (на удалённой базе задержка): на остановках только когда вкладка открыта, в конце запуска всегда
        if (!force && !perfTabShown()) return
        val before = perfBefore ?: run { perfNote?.let { perfPages.show(null, t("perf.unavailable", it)) }; return }
        val attachment = perfAttachment
        // последний отрезок работы ещё не закрыт, если выполнение только что закончилось
        val running = (runningNanos + if (state == State.RUNNING) System.nanoTime() - runningSince else 0L) / 1_000_000.0
        async({ _, monitor -> Perf.snapshot(monitor, attachment) }) { r ->
            r.onSuccess { after -> perfPages.show(Perf.result(before, after, 0.0, running, 0.0, 0)) }
                .onFailure { perfPages.show(null, t("perf.unavailable", errorMessage(it).lineSequence().first())) }
        }
    }

    private fun perfTabShown() = bottomTabs.selectedIndex >= 0 && bottomTabs.getTitleAt(bottomTabs.selectedIndex).let { it == t("routine.tab.perf") || it == t("routine.tab.details") }

    private fun onFinished(result: DebugResult) {
        if (closed) return
        session = null
        pausedOnError = false
        clearPosition()
        // результат запроса относился к остановленному состоянию: очищаем вместе со стеком, текст запроса остаётся
        queryGrid.setModel(GridModel(emptyList()))
        queryGrid.setInfo("")
        queryGrid.setCaption("")
        summaryArea.text = if (summaryOn) t("debug.summary.empty") else t("debug.summary.off")
        setQueryCursor(false)
        setQueryStatus(null)
        clearCallResult()
        refreshPerf(force = true)
        // выполнение закончилось: снова показываем саму отлаживаемую процедуру, а не ту, в которую заходили
        def?.let { showSource(it.name, it.source, it.body) }
        frames = emptyList()
        stackModel.clear()
        varModel.rows = emptyList()
        val error = result.error
        if (error != null) {
            status(DOT_STOPPED, t("debug.state.failed"))
            markRunFailed()
            log.append(errorMessage(error) + "\n")
            showError(error)
        } else if (result.stopped) {
            status(DOT_STOPPED, t("debug.state.stopped"))
        } else {
            status(DOT_DONE, t("debug.state.finished", resultRows.size))
            // исполняемая процедура: выходные параметры одной строкой
            if (!isSelectable(def!!) && result.outputs != null && result.outputs.isNotEmpty()) addResultRow(result.outputs.values.toList())
        }
        showResult(top = true)
        // отладка никогда ничего не фиксирует: в конце откат транзакции и внешних соединений `EXECUTE STATEMENT`
        asyncTx({ c -> c.rollback(); endExternals() }) { r ->
            r.onSuccess { setState(State.IDLE); log.append(t("debug.rolledBack") + "\n") }.onFailure { setState(State.IDLE); showError(it) }
        }
    }

    /** Откатывает внешние транзакции и закрывает их соединения. Вызывать не из потока интерфейса. */
    private fun endExternals() {
        val p = externals ?: return
        externals = null
        runCatching { p.rollback() }
        runCatching { p.close() }
    }

    // ---------- показ кадра ----------

    /** Номер выбранного кадра в [frames] (0 самый вложенный, где остановлено); строки списка идут в обратном порядке. */
    private fun selectedFrameIndex(): Int = if (stackList.selectedIndex < 0) 0 else frames.size - 1 - stackList.selectedIndex

    private fun htmlEscape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")


    /** Строка состояния при остановке (где остановились или ошибка): показывается для текущего кадра. */
    private var stopText = ""

    private fun showFrame(index: Int) {
        val f = frames.getOrNull(index) ?: return
        // заголовок описывает показанный кадр: для текущего где остановились, для вызывающего где он вызвал следующую процедуру
        // на остановке синий кружок и место: «строка N» в отлаживаемой процедуре, «имя, строка N» в вызванной; при ошибке красный с её текстом
        val line = t("debug.title.line", f.line)
        val dot = if (pausedOnError && index == 0) DOT_STOPPED else DOT_STEP
        if (pausedOnError && index == 0) status(dot, stopText)
        else if (f.depth == 0) status(dot, line)
        else status(dot, line, f.label)
        hintLabel.text = if (index == 0 && !pausedOnError) f.probes.takeIf { it.isNotEmpty() }?.let { list ->
            if (list.size == 1) t("debug.probe.hint", t("debug.into"), probeText(list[0])) else t("debug.probe.hint.many", t("debug.into"), list.size)
        }.orEmpty() else ""
        // у кадра свой запрос; если в нём ничего не выполняли, остаётся текст из того кадра, откуда пришли
        queryTexts[f.id]?.let { if (queryArea.text != it) queryArea.text = it }
        val body = runCatching { PsqlParser.parse(f.source) }.getOrNull()
        showSource(f.procName, f.source, body)
        showProcedures(f.procName, f.source, f.locals)
        varModel.rows = f.vars
        showResult(top = false, frame = f)
        markLine(f.line, current = index == 0)
        if (index == 0 && !pausedOnError) {
            val painter = javax.swing.text.DefaultHighlighter.DefaultHighlightPainter(Color(21, 101, 192, 60))
            f.probes.forEach { p -> runCatching { probeTags += editor.highlighter.addHighlight(p.start, p.end, painter) } }
        }
        val changed = renderer
        varTable.columnModel.getColumn(2).cellRenderer = changed
        varTable.columnModel.getColumn(0).cellRenderer = nameRenderer
    }

    /** Колонка имён переменных: значок роли (входной, выходной параметр, локальная переменная) и подсказка. */
    private val nameRenderer = object : DefaultTableCellRenderer() {
        private val icons = avianfire.debug.VarRole.values().associateWith { RoleIcon(it) }
        override fun getTableCellRendererComponent(table: JTable, value: Any?, selected: Boolean, focus: Boolean, row: Int, column: Int): Component {
            super.getTableCellRendererComponent(table, value, selected, focus, row, column)
            val role = varModel.rows.getOrNull(table.convertRowIndexToModel(row))?.role ?: avianfire.debug.VarRole.LOCAL
            icon = icons[role]
            iconTextGap = 6
            toolTipText = t("debug.var.role." + role.name.lowercase())
            return this
        }
    }

    private val renderer = object : DefaultTableCellRenderer() {
        override fun getTableCellRendererComponent(table: JTable, value: Any?, selected: Boolean, focus: Boolean, row: Int, column: Int): Component {
            super.getTableCellRendererComponent(table, value, selected, focus, row, column)
            val changed = varModel.rows.getOrNull(table.convertRowIndexToModel(row))?.changed == true
            font = if (changed) table.font.deriveFont(Font.BOLD) else table.font
            if (!selected) foreground = if (changed) Color(0xD35400) else table.foreground
            return this
        }
    }

    /** Показывает текст процедуры [proc] в редакторе (если показана другая) и расставляет значки точек останова. */
    private fun showSource(proc: String, source: String, body: avianfire.debug.Block?) {
        val key = normalizeName(proc)
        if (shownProc == key && editor.text == source) return
        shownProc = key
        editor.text = source
        editor.caretPosition = 0
        editor.discardAllEdits()
        validLines = validLinesCache.getOrPut(key) { body?.let { statementLines(it) } ?: (1..source.lines().size).toSet() }
        refreshBreakpointIcons()
    }

    private fun lineStartOffset(line1: Int): Int = runCatching { editor.getLineStartOffset(line1 - 1) }.getOrDefault(0)

    private fun clearPosition() {
        probeTags.forEach { editor.highlighter.removeHighlight(it) }
        probeTags.clear()
        highlightTag?.let { editor.removeLineHighlight(it) }
        highlightTag = null
        arrowIcon?.let { scroll.gutter.removeTrackingIcon(it) }
        arrowIcon = null
    }

    private fun markLine(line1: Int, current: Boolean) {
        clearPosition()
        if (line1 <= 0) return
        runCatching {
            val color = when {
                current && pausedOnError -> Color(229, 57, 53, 90)
                current -> Color(255, 213, 79, 110)
                else -> Color(120, 144, 156, 70)
            }
            highlightTag = editor.addLineHighlight(line1 - 1, color)
            arrowIcon = scroll.gutter.addLineTrackingIcon(line1 - 1, currentIcon)
        }
        runCatching {
            editor.caretPosition = lineStartOffset(line1)
            val r = editor.modelToView2D(editor.caretPosition)
            editor.scrollRectToVisible(java.awt.Rectangle(0, r.y.toInt() - 40, 10, r.height.toInt() + 80))
        }
    }

    private fun refreshBreakpointIcons() {
        gutterIcons.forEach { scroll.gutter.removeTrackingIcon(it) }
        gutterIcons.clear()
        val proc = shownProc ?: return
        breakpoints.filter { it.first == proc }.forEach { (_, line) ->
            runCatching { gutterIcons += scroll.gutter.addLineTrackingIcon(line - 1, breakpointIcon) }
        }
    }

    private fun toggleBreakpoint(line1: Int) {
        val proc = shownProc ?: return
        val line = validLines.firstOrNull { it >= line1 } ?: run { notices.warning(t("debug.noBreakpointLine"), always = true); return }
        val key = proc to line
        if (!breakpoints.remove(key)) breakpoints += key
        refreshBreakpointIcons()
    }

    // ---------- процедуры, которые использует показанная ----------

    /**
     * Список для процедуры [name] показанного кадра: его локальные подпрограммы [locals], затем хранимые процедуры и функции,
     * на которые ссылается процедура (зависимости в базе плюс имена из текстов `EXECUTE STATEMENT`).
     */
    private fun showProcedures(name: String, source: String, locals: List<LocalView>) {
        val key = normalizeName(name)
        localRefs = locals.map { ProcRef(it.name, if (it.isFunction) RefType.LOCAL_FUNC else RefType.LOCAL_PROC) }
        procLabel.text = t("debug.procs.of", name)
        if (key == procsFor) { fillProcedures(); return }
        procsFor = key
        if (block != null && key == normalizeName(procName)) {
            // у блока нет зависимостей в базе: процедуры и функции, которые он вызывает, ищутся по словам его текста
            val categories = host.objectsProvider()
            val knownProcedures = categories?.firstOrNull { it.kind == Kind.PROCEDURES }?.names.orEmpty().associateBy { it.uppercase() }
            val knownFunctions = categories?.firstOrNull { it.kind == Kind.INTERNAL_FUNCTIONS }?.names.orEmpty().associateBy { it.uppercase() }
            val words = Regex("[A-Za-z_][A-Za-z0-9_$]*").findAll(source).map { it.value.uppercase() }.toSet()
            storedRefs = words.mapNotNull { w -> knownProcedures[w]?.let { ProcRef(it, RefType.PROC) } ?: knownFunctions[w]?.let { ProcRef(it, RefType.FUNC) } }.sortedBy { it.name }
            procsCache[key] = storedRefs
            fillProcedures()
            return
        }
        val cached = procsCache[key]
        if (cached != null) { storedRefs = cached; fillProcedures(); return }
        storedRefs = emptyList()
        fillProcedures()
        val categories = host.objectsProvider()
        val knownProcedures = categories?.firstOrNull { it.kind == Kind.PROCEDURES }?.names.orEmpty().associateBy { it.uppercase() }
        val knownFunctions = categories?.firstOrNull { it.kind == Kind.INTERNAL_FUNCTIONS }?.names.orEmpty().associateBy { it.uppercase() }
        async({ m, _ -> m.dependsOn(name).filter { it.typeCode == 5 || it.typeCode == 15 }.map { it.name to (it.typeCode == 15) }.distinct() }) { r ->
            val direct = r.getOrDefault(emptyList())
            val have = direct.map { it.first.uppercase() }.toSet() + key
            val words = Regex("[A-Za-z_][A-Za-z0-9_$]*").findAll(ExecuteStatements.literals(source)).map { it.value.uppercase() }.toSet()
            val dynamic = words.filter { it !in have }.mapNotNull { w ->
                knownProcedures[w]?.let { ProcRef(it, RefType.PROC, true) } ?: knownFunctions[w]?.let { ProcRef(it, RefType.FUNC, true) }
            }.sortedBy { it.name }
            val list = direct.map { (n, isFunction) -> ProcRef(n, if (isFunction) RefType.FUNC else RefType.PROC) } + dynamic
            procsCache[key] = list
            if (procsFor == key) { storedRefs = list; fillProcedures() }
        }
    }

    /** Обновляет список, только если он изменился (на каждом шаге отладки выбор не должен сбрасываться). */
    private fun fillProcedures() {
        val list = localRefs + storedRefs
        val same = list.size == procRows.size && list.indices.all { i ->
            val a = list[i]
            val b = procRows[i]
            a.name == b.name && a.type == b.type && a.dynamic == b.dynamic
        }
        if (same) return
        procRows = list
        procModel.rows = list.map { p ->
            listOf(p, t(if (p.isFunction) "debug.procs.type.function" else "debug.procs.type.procedure"), p.isLocal, p.dynamic)
        }
    }

    private fun selectedProc(): ProcRef? = procTable.selectedRow.takeIf { it >= 0 }?.let { procRows.getOrNull(procTable.convertRowIndexToModel(it)) }

    private fun clearCallResult() {
        callResultGrid.setModel(GridModel(emptyList()))
        callResultGrid.setInfo("")
        callResultGrid.setCaption(t("debug.call.result") + ":", t("debug.procs.result.none"))
    }

    /**
     * Отладка процедуры или функции [text]. Пока выполнение остановлено, она вызывается под отладкой поверх текущего стека, в
     * транзакции отладки (локальная подпрограмма из области видимости выбранного кадра); иначе открывается обычная отдельная отладка.
     */
    private fun debugProcedure(text: String) {
        val name = text.trim()
        if (name.isEmpty()) return
        val key = normalizeName(name)
        when (state) {
            State.IDLE -> {
                val listed = procRows.firstOrNull { normalizeName(it.name) == key }
                val isFunction = listed?.type == RefType.FUNC ||
                    (listed == null && host.objectsProvider()?.firstOrNull { it.kind == Kind.INTERNAL_FUNCTIONS }?.names.orEmpty().any { normalizeName(it) == key })
                host.openDebugger(if (isFunction) Kind.INTERNAL_FUNCTIONS else Kind.PROCEDURES, key)
            }
            State.PAUSED -> callFromPause(key)
            else -> notices.warning(t("debug.procs.hint.busy"), always = true)
        }
    }

    private fun callFromPause(key: String, probeIndex: Int? = null, known: Map<Int, String?> = emptyMap()) {
        val s = session ?: return
        val frameIndex = selectedFrameIndex()
        val frame = frames.getOrNull(frameIndex)
        val local = frame?.locals?.firstOrNull { normalizeName(it.name) == key }
        if (local != null) {
            val params = local.inputs.map { localParamInfo(it) }
            resolveThen(params) { resolved -> callWithParameters(s, key, frameIndex, params, "${frame.procName}.$key", Kind.PROCEDURES, resolved, probeIndex, known) }
            return
        }
        async({ m, c ->
            val routine = m.procedure(key) ?: m.function(key)
            routine to (routine?.let { ParamValues.resolve(c, it.inputs) } ?: emptyMap())
        }) { r ->
            r.onFailure { showError(it) }.onSuccess { (routine, resolved) ->
                if (routine == null) { notices.warning(t("debug.procs.notFound", key), always = true); return@onSuccess }
                val routineKind = if (routine.kind == RoutineKind.FUNCTION) Kind.INTERNAL_FUNCTIONS else Kind.PROCEDURES
                callWithParameters(s, key, frameIndex, routine.inputs, key, routineKind, resolved, probeIndex, known)
            }
        }
    }

    /** Вычисляет значения по умолчанию, заданные выражением, если они есть, и вызывает [then]. */
    private fun resolveThen(params: List<ParamInfo>, then: (Map<String, String?>) -> Unit) {
        if (params.none { ParamValues.isExpression(it.defaultSource) }) return then(emptyMap())
        async({ _, c -> ParamValues.resolve(c, params) }) { r -> then(r.getOrDefault(emptyMap())) }
    }

    /** Значения, которые можно подставить в параметры вызываемой процедуры: переменные и параметры выбранного кадра. */
    private fun frameSources(frameIndex: Int): List<ParamSource> =
        frames.getOrNull(frameIndex)?.vars?.filter { it.value !is ByteArray }?.map { ParamSource(it.name, it.type, ParamValues.text(it.value)) }.orEmpty()

    /** Форма параметров и вызов в сессии; [historyName] ключ памяти введённых значений. */
    private fun callWithParameters(
        s: DebugSession, key: String, frameIndex: Int, inputs: List<ParamInfo>, historyName: String, historyKind: Kind,
        resolved: Map<String, String?> = emptyMap(), probeIndex: Int? = null, known: Map<Int, String?> = emptyMap(),
    ) {
        if (state != State.PAUSED || session !== s || paramsOpen) return
        when {
            inputs.isEmpty() -> performCall(s, key, frameIndex, historyName, emptyList(), probeIndex)
            !askForParameters && probeIndex == null ->
                performCall(s, key, frameIndex, historyName, callValues[historyName] ?: List(inputs.size) { null }, probeIndex)
            else -> paramsCover.show(
                window, t("params.title", key), inputs, callValues[historyName], RunHistory.key(entry, historyKind, historyName),
                frameSources(frameIndex), resolved, known, closed = ::focusEditor,
            ) { values -> performCall(s, key, frameIndex, historyName, values, probeIndex) }
        }
    }

    private fun performCall(s: DebugSession, key: String, frameIndex: Int, historyName: String, values: List<String?>, probeIndex: Int?) {
        if (state != State.PAUSED || session !== s) return
        callValues[historyName] = values
        // режим входа хранится у самого вызова: вложенные вызовы (вход из вызванной процедуры) его не перезаписывают
        val origin = mode
        clearCallResult()
        pausedOnError = false
        setState(State.RUNNING)
        clearPosition()
        if (probeIndex != null) s.probe(probeIndex, values) { result -> SwingUtilities.invokeLater { onCallDone(key, result, origin) } }
        else s.callProcedure(key, values, frameIndex) { result -> SwingUtilities.invokeLater { onCallDone(key, result, origin) } }
    }

    /** Параметр локальной подпрограммы для формы ввода: поле ввода по типу из объявления. */
    private fun localParamInfo(p: LocalParam): ParamInfo {
        val row = ParamRow()
        ParamTypes.parse(p.type, row)
        val spec = if (row.typeOf) InputSpec(ValueKind.TEXT) else when (row.baseType.uppercase()) {
            "SMALLINT" -> InputSpec(ValueKind.INTEGER, 16)
            "INTEGER" -> InputSpec(ValueKind.INTEGER, 32)
            "BIGINT" -> InputSpec(ValueKind.INTEGER, 64)
            "NUMERIC", "DECIMAL" -> InputSpec(ValueKind.DECIMAL, 64, row.precision.toIntOrNull() ?: 18, row.scale.toIntOrNull() ?: 0)
            "FLOAT", "DOUBLE PRECISION" -> InputSpec(ValueKind.FLOAT)
            "DATE" -> InputSpec(ValueKind.DATE)
            "TIME" -> InputSpec(ValueKind.TIME)
            "TIMESTAMP" -> InputSpec(ValueKind.TIMESTAMP)
            "BOOLEAN" -> InputSpec(ValueKind.BOOLEAN)
            "CHAR", "VARCHAR" -> InputSpec(ValueKind.TEXT, maxLength = row.length.toIntOrNull())
            else -> InputSpec(ValueKind.TEXT)
        }
        return ParamInfo(p.name, p.type, false, p.default?.let { "= $it" }, null, input = spec)
    }

    /** Вызов закончился: его строки или выходные параметры показываются под списком на этой же вкладке, сообщение в «Сообщениях». */
    private fun onCallDone(key: String, result: Result<avianfire.debug.CallResult>, origin: Mode) {
        if (closed) return
        result.onSuccess { r ->
            val rows = r.rows
            callResultGrid.setModel(gridModelOf(r.columns, rows))
            callResultGrid.setInfo(if (r.columns.isEmpty()) "" else rowsInfo(rows.size, ReadEnd.END))
            callResultGrid.setCaption(t("debug.call.result"), r.procName)
            log.append(t("debug.call.done", r.procName, rows.size) + (if (r.columns.size == 1 && rows.size == 1) ": ${r.columns[0]} = ${rows[0][0] ?: "NULL"}" else "") + "\n")
        }.onFailure { e ->
            callResultGrid.setModel(GridModel(emptyList()))
            callResultGrid.setInfo("")
            callResultGrid.setCaption("")
            callResultGrid.setCaption(t("debug.call.failed", key, errorMessage(e).lineSequence().firstOrNull() ?: ""))
            log.append(t("debug.call.failed", key, errorMessage(e)) + "\n")
        }
        // вызов закончился: результат остаётся на вкладке «Процедуры и функции», а сам режим тот, из которого вошли
        setMode(origin)
        // сразу за результатом приходит остановка на прежнем месте: она не должна уводить из этого режима
        stayInRoutines = true
    }

    /** Подсказка под курсором: значение переменной или параметра показанного кадра (пока выполнение остановлено). */
    private fun variableTip(e: MouseEvent): String? {
        val frame = frames.getOrNull(selectedFrameIndex()) ?: return null
        val text = editor.text
        val offset = editor.viewToModel2D(e.point)
        for (m in EditorEnhancements.scanner.findAll(text)) {
            if (offset < m.range.first || offset > m.range.last + 1) continue
            val word = m.groups[1]?.value ?: m.groups[2]?.value ?: return null
            val key = if (m.groups[1] != null) word else word.uppercase()
            val v = frame.vars.firstOrNull { normalizeName(it.name) == key } ?: return null
            // курсор действительно над словом, а не правее конца строки
            val start = runCatching { editor.modelToView2D(m.range.first) }.getOrNull() ?: return null
            val end = runCatching { editor.modelToView2D(m.range.last + 1) }.getOrNull() ?: return null
            if (e.point.y < start.y || e.point.y > start.y + start.height || e.point.x < start.x || e.point.x > end.x) return null
            val value = formatValue(v.value).let { if (it.length > 500) it.take(500) + "…" else it }
            return "<html><b>" + htmlEscape(v.name) + "</b>" + (v.type?.let { " : " + htmlEscape(it) } ?: "") +
                "<br>= " + htmlEscape(value).replace("\n", "<br>") + (if (v.changed) "<br><font color='gray'>" + t("debug.tip.changed") + "</font>" else "") + "</html>"
        }
        return null
    }

    // ---------- правка значений переменных ----------

    /** Значение из таблицы переменных: `NULL` задаёт пустое значение, остальное сервер приводит к типу переменной. */
    private fun editVariable(v: VarView, text: String) {
        val s = session ?: return
        val frameIndex = selectedFrameIndex()
        s.setVariable(frameIndex, v.name, if (text.trim().equals("NULL", true)) null else text) { result ->
            SwingUtilities.invokeLater {
                result.onFailure { e ->
                    val message = errorMessage(e).lineSequence().firstOrNull() ?: t("common.error")
                    log.append(v.name + ": " + errorMessage(e) + "\n")
                    notices.error(v.name + ": " + message, always = true)
                    showFrame(frameIndex) // вернуть прежнее значение в таблице
                }
            }
        }
    }

    // ---------- запрос в транзакции отладки ----------

    override fun onCompile() { if (!paramsOpen && mode == Mode.SQL) runQuery() }

    /** Запрос или выражение в выбранном кадре стека; пока выполнение не остановлено, недоступно. */
    private fun runQuery() {
        val s = session
        val text = queryArea.text.trim()
        if (text.isEmpty()) return
        if (s == null || state != State.PAUSED) { setQueryStatus(t("debug.query.needPause")); return }
        setQueryStatus(t("sql.running"))
        val frameIndex = selectedFrameIndex()
        frames.getOrNull(frameIndex)?.let { queryTexts[it.id] = text }
        val started = System.nanoTime()
        val verb = text.trimStart().takeWhile { it.isLetter() }.uppercase()
        fun send(before: StatSnapshot?, beforeNote: String?) {
            s.query(text, frameIndex) { result ->
                SwingUtilities.invokeLater {
                    val elapsed = (System.nanoTime() - started) / 1_000_000
                    result.onSuccess { r ->
                        val rows = r.rows.map { row -> row.map { v -> v?.let { formatValue(it) } } }
                        queryGrid.setModel(GridModel(r.gridColumns, ArrayList(r.rows.map { it.toTypedArray() })))
                        queryGrid.setInfo(if (r.gridColumns.isEmpty()) "" else rowsInfo(r.rows.size, if (r.truncated) ReadEnd.MORE else ReadEnd.END))
                        queryGrid.partial = r.truncated
                        // без результата в надписи над таблицей статус «Запрос выполнен» (у INSERT/UPDATE/DELETE/MERGE с числом строк); со строками надписи нет
                        queryGrid.setCaption(if (r.gridColumns.isNotEmpty()) "" else if (r.message != null && verb in DML_VERBS) t("debug.query.done.rows", r.message) else t("debug.query.done"))
                        setQueryCursor(r.truncated)
                        setQueryStatus(null)
                        if (r.columns.size == 1 && rows.size == 1) log.append(t("debug.query.value", text.lineSequence().first().take(80), rows[0][0] ?: "NULL") + "\n")
                        showSummary(before, beforeNote, elapsed, r.rows.size, r.truncated)
                        // без строк и со сводкой показываем сводку, иначе таблицу
                        resultTabs.selectedIndex = if (summaryOn && r.gridColumns.isEmpty()) 1 else 0
                    }.onFailure { e ->
                        queryGrid.setModel(GridModel(emptyList()))
                        queryGrid.setInfo("")
                        queryGrid.setCaption("")
                        setQueryCursor(false)
                        setQueryStatus(errorMessage(e).lineSequence().firstOrNull() ?: t("common.error"), error = true)
                        log.append(errorMessage(e) + "\n")
                        if (summaryOn) summaryArea.text = t("debug.summary.failed")
                        resultTabs.selectedIndex = 0
                    }
                }
            }
        }
        if (!summaryOn) { send(null, null); return }
        // сводка включена: счётчики до запроса снимаются сначала (запрос уходит после), любой запрос, а не только изменяющий
        val attachment = perfAttachment
        if (perfBefore == null) { send(null, perfNote ?: t("perf.empty")); return }
        async({ _, monitor -> Perf.snapshot(monitor, attachment) }) { r ->
            r.onSuccess { before -> send(before, null) }.onFailure { send(null, errorMessage(it).lineSequence().first()) }
        }
    }

    /** Сводка после запроса: разница счётчиков `MON$` соединения отладки до и после запроса (снимок «после» берётся здесь). */
    private fun showSummary(before: StatSnapshot?, note: String?, elapsedMs: Long, rows: Int, partial: Boolean) {
        if (!summaryOn) return
        if (before == null) {
            summaryArea.text = PerfSummary.text(null, elapsedMs, "", note)
            return
        }
        val attachment = perfAttachment
        summaryArea.text = t("sql.running")
        async({ _, monitor -> Perf.snapshot(monitor, attachment) }) { r ->
            r.onSuccess { after ->
                val result = Perf.result(before, after, 0.0, elapsedMs.toDouble(), 0.0, rows)
                summaryArea.text = PerfSummary.text(result, elapsedMs, "", null) + if (partial) "\n\n" + t("debug.summary.partial") else ""
            }.onFailure { summaryArea.text = PerfSummary.text(null, elapsedMs, "", errorMessage(it).lineSequence().first()) }
            summaryArea.caretPosition = 0
        }
    }

    /** Точки останова для рабочего стола в виде `ПРОЦЕДУРА:строка` и их возврат. */
    fun breakpointList(): List<String> = breakpoints.map { "${it.first}:${it.second}" }.sorted()

    fun restoreBreakpoints(list: List<String>) {
        list.forEach { item ->
            val i = item.lastIndexOf(':')
            val line = item.substring(i + 1).toIntOrNull()
            if (i > 0 && line != null) breakpoints += item.substring(0, i) to line
        }
        refreshBreakpointIcons()
    }

    // доступ для автоматических проверок интерфейса
    internal val stateName: String get() = state.name
    internal val stackDepth: Int get() = stackModel.size()
    internal val resultRowCount: Int get() = resultRows.size
    internal val logText: String get() = log.text
    internal val resultColumnNames: List<String> get() = (0 until resultGrid.table.columnCount).map { resultGrid.table.getColumnName(it) }
    internal val resultLabelText: String get() = resultGrid.captionText
    internal val shownProcedure: String? get() = shownProc
    internal fun editVariableForTest(name: String, text: String) { varModel.rows.firstOrNull { it.name == name }?.let { editVariable(it, text) } }
    internal fun resultCell(row: Int, col: Int): String? = resultGrid.table.getValueAt(row, col)?.toString()
    internal var queryText: String
        get() = queryArea.text
        set(value) { queryArea.text = value }
    internal fun runQueryNow() = runQuery()
    internal val queryRowCount: Int get() = queryGrid.table.rowCount
    internal fun queryColumn(col: Int): String? = if (col < queryGrid.table.columnCount) queryGrid.table.getColumnName(col) else null
    internal fun queryCell(row: Int, col: Int): String? = queryGrid.table.getValueAt(row, col)?.toString()
    internal fun selectFrame(index: Int) { stackList.selectedIndex = frames.size - 1 - index }
    internal fun variable(name: String): String? = varModel.rows.firstOrNull { it.name == name }?.let { formatValue(it.value) }
    internal fun presetTriggerRunForTest(run: TriggerRun) { presetTriggerRun = run }
    internal fun presetParameters(values: List<String?>) { askForParameters = false; lastValues = values }
    internal val procedureNames: List<String> get() = procRows.map { it.name }
    internal fun callResultColumn(col: Int): String? = if (col < callResultGrid.table.columnCount) callResultGrid.table.getColumnName(col) else null
    internal fun callResultCell(row: Int, col: Int): String? = callResultGrid.table.getValueAt(row, col)?.toString()
    internal fun procedureRow(name: String): List<Any?>? = procRows.indexOfFirst { it.name.equals(name, true) }.takeIf { it >= 0 }?.let { i -> (0 until procModel.columnCount).map { procModel.getValueAt(i, it).let { v -> if (v is ProcRef) v.name else v } } }
    internal fun lastPerf(): PerfResult? = perfPages.shown
    internal fun debugProcedureForTest(name: String) = debugProcedure(name)
    internal fun presetCallValues(name: String, values: List<String?>) { askForParameters = false; callValues[normalizeName(name)] = values }
    internal fun breakpointCount(): Int = breakpoints.size
    internal val paramsOpenForTest: Boolean get() = paramsOpen
    internal fun cancelParamsForTest() = paramsCover.close()
    internal fun shownLine(): Int = frames.firstOrNull()?.line ?: 0

    override fun dispose() {
        closed = true
        helpDialog?.dispose()
        session?.stop()
        Thread { endExternals() }.apply { isDaemon = true; start() }
        super.dispose()
    }
}
