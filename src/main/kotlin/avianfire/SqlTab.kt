package avianfire

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import org.fife.ui.rsyntaxtextarea.SyntaxConstants
import org.fife.ui.rtextarea.RTextScrollPane
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Font
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.sql.Blob
import java.sql.Connection
import java.sql.SQLException
import java.sql.Statement
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.Box
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTabbedPane
import javax.swing.JTable
import java.sql.Types
import javax.swing.JTextArea
import javax.swing.JToolBar
import javax.swing.SwingUtilities
import javax.swing.SwingWorker
import javax.swing.text.BadLocationException



/** Ответ [SqlTab.restartChoice]: запуск отменён. */
internal const val RESTART_CANCELLED = -1
internal const val TAB_TEXT = 0

internal class QueryResult(val columns: List<GridColumn>, val rows: ArrayList<Array<Any?>>, val end: ReadEnd, val cursor: ResultCursor?)

internal class Outcome(
    val result: QueryResult?,
    val text: String,
    val perf: PerfResult? = null,
    /** Классический и подробный план оператора. */
    val plan: Pair<String?, String?>? = null,
    /** Почему статистика недоступна. */
    val perfNote: String? = null,
    /** Курсор ещё открыт: счётчики таблиц появятся после его закрытия. */
    val perfPending: Boolean = false,
)

internal sealed interface Step { val stmt: SqlStatement; val ms: Long }
internal class Ok(override val stmt: SqlStatement, override val ms: Long, val outcome: Outcome) : Step
internal class Failed(override val stmt: SqlStatement, override val ms: Long, val error: Throwable) : Step

private val leadingNoise = Regex("^(?:\\s+|--[^\\n]*|/\\*.*?\\*/)+", RegexOption.DOT_MATCHES_ALL)
private val isqlCommand = Regex(
    "^(set\\s+(names|sql\\s+dialect|autoddl|stats|count|list|plan|bail|echo|blobdisplay|heading|width|time(?!\\s+zone)|warnings)|connect|show|input|output|shell|quit|exit)\\b",
)
private val readOnlyStart = Regex("^(select|with)\\b")
private val errorPosition = Regex("line (\\d+), column (\\d+)")
private val clock = DateTimeFormatter.ofPattern("HH:mm:ss")

/** Подсказки по `EXECUTE BLOCK` под курсором (переменные, локальные подпрограммы) разбирают весь текст; в тексте длиннее они не работают. */
private const val BLOCK_PARSE_LIMIT = 5_000_000

private fun stripped(sql: String) = sql.replaceFirst(leadingNoise, "").lowercase()

private fun oneLine(sql: String) = sql.replace(Regex("\\s+"), " ").trim().take(200)

internal fun errorText(e: Throwable): String = errorParts(e).first


/**
 * Общая основа вкладок SQL: редактор запросов ([QueryTab]) и редактор скриптов ([ScriptTab]). У вкладки своё соединение и своя транзакция.
 * Здесь всё, что у них одинаково: соединение, транзакция, выполнение операторов по порядку, результат, ошибки, ход работы, файл, перенос
 * в другую базу. Различия (что выполняется, как показывается результат, какие вкладки и кнопки) даёт наследник через переопределяемые точки.
 *
 * Подкласс обязан вызвать [finishInit] последним в своём `init`: кнопки и вкладки собираются из его полей, которых в конструкторе базы ещё нет.
 */
abstract class SqlTab(
    internal var entryRef: DbEntry,
    internal val dbProvider: () -> Db?,
    internal val objectsProvider: () -> List<CategoryData>?,
    internal val openObject: (Kind, String) -> Unit,
    internal val ddlCommitted: (List<String>) -> Unit,
    /** Открытые базы, в которые можно перенести вкладку, и действие переноса (его выполняет окно). */
    internal val databases: () -> List<DbEntry> = { emptyList() },
    internal val onMove: (DbEntry) -> Unit = {},
    /** Открыть текст в новой вкладке редактора скриптов той же базы (выгрузка данных в скрипт). */
    internal val openScript: (String) -> Unit = {},
    /** Открыть объект на строке ошибки (по тексту ошибки в панели). */
    internal val openObjectAt: (Kind, String, Int, Int) -> Unit = { kind, name, _, _ -> openObject(kind, name) },
) : JPanel(BorderLayout()), EditorTab {
    /** Редактор скриптов (массовая работа с метаданными) или редактор запросов (команда за командой, в основном данные). */
    abstract val scriptMode: Boolean

    /** Какие параметры транзакции брать из настроек базы: для скриптов свои, для запросов и данных свои. */
    internal abstract val txKind: TxKind

    /** Временные уведомления вкладки вместо строки состояния (docs/SPEC.md). */
    val notices = TabNotices(this)

    override val entry: DbEntry get() = entryRef
    val editor = CodeEditor(14, 80, EditorContext(objectsProvider, openObject, { dbProvider()?.version ?: FbVersion.LATEST }, dbProvider, { notices.warning(it, always = true) }), folding = true, normalizeEol = false)
    internal val dataGrid = DataGrid()

    /** `EXECUTE BLOCK` под курсором (его параметры, переменные и локальные подпрограммы в позиции курсора) для подсказок после `:`; null, если курсор не в блоке. */
    /** Где описана переменная или параметр [name] выполняемого блока: внутри локальной подпрограммы сначала её собственные, затем блока (`DECLARE VARIABLE`), затем параметры в заголовке. Смещение в тексте редактора. */
    internal fun blockDeclaration(name: String): Int? {
        val text = editor.text
        val caret = editor.caretPosition
        if (text.length > BLOCK_PARSE_LIMIT) return declarationOffset(text, name)
        val st = ScriptParser.parse(text).firstOrNull { caret >= it.offset && caret <= it.offset + it.text.length } ?: return declarationOffset(text, name)
        // тело блока разобрано по тексту без `\r`: смещение пересчитывается обратно
        fun toEditor(pos: Int): Int {
            var seen = 0
            var i = 0
            while (i < st.text.length && seen < pos) { if (st.text[i] != '\r') seen++; i++ }
            return st.offset + i
        }
        blockScope()?.let { (def, _, offset) -> LocalScopes.declarationAt(def.body, offset, name)?.let { return toEditor(it) } }
        return declarationOffset(st.text, name)?.let { st.offset + it }
    }

    internal fun blockScope(): Triple<avianfire.debug.BlockDef, LocalScopes.Scope, Int>? {
        val text = editor.text
        // разбор всего текста ради блока под курсором: на скрипте в сотни мегабайт это секунды в потоке интерфейса при каждой правке
        if (text.length > BLOCK_PARSE_LIMIT) return null
        val caret = editor.caretPosition
        val st = ScriptParser.parse(text).firstOrNull { caret >= it.offset && caret <= it.offset + it.text.length } ?: return null
        val def = try { avianfire.debug.ExecuteBlockParser.parse(st.text) } catch (_: Exception) { null } ?: return null
        // тело блока разобрано по тексту с переносами `\n`: сдвиг курсора надо пересчитать, если в редакторе `\r\n`
        val rel = (caret - st.offset).coerceIn(0, st.text.length)
        val offset = rel - st.text.substring(0, rel).count { it == '\r' }
        val scope = LocalScopes.at(def.body, offset) ?: return null
        return Triple(def, scope, offset)
    }

    internal fun blockVariables(): List<Pair<String, String>> {
        val (def, scope, _) = blockScope() ?: return emptyList()
        scope.vars?.let { return it.map { v -> v.first to t("completion.variable") + " : " + v.second } }
        return def.inputs.map { it.name to t("completion.input") + " : " + it.type } + def.outputs.map { it.name to t("completion.output") + " : " + it.type } +
            scope.rootVars.map { it.first to t("completion.variable") + " : " + it.second }
    }

    /** Ошибка записи правок результата: панель под таблицей результата. */
    internal val resultErrors = ErrorPanel(objectsProvider, openObject, openAt = openObjectAt)
    private val resultPanel = dataGrid.apply { exportName = "result"; openScript = this@SqlTab.openScript }
    /** Таблица записей истории (редактор запросов) или хода выполнения (редактор скриптов): тот же [DataGrid], что и у результата. */
    internal val historyGrid = DataGrid().apply { exportName = "history" }
    internal val historyTable: ZebraTable get() = historyGrid.table
    internal val historyModel: GridModel get() = historyGrid.model

    /** Строки таблицы записей: время, мс, результат, запрос в одну строку; в том же порядке, что [historySql] и [historyDetails]. */
    private val historyRows = ArrayList<Array<Any?>>()
    /** В таблице есть столбец «Результат» (ход выполнения скрипта); у истории запросов его нет: она нужна, чтобы найти сам запрос. */
    internal open val historyShowsResult: Boolean get() = true

    private fun historyColumns() = listOfNotNull(
        GridColumn(t(if (historyShowsResult) "sql.col.time" else "sql.col.datetime"), Types.VARCHAR, 0, false, "VARCHAR"),
        GridColumn(t("sql.col.ms"), Types.BIGINT, 0, false, "BIGINT"),
        if (historyShowsResult) GridColumn(t("sql.col.result"), Types.VARCHAR, 0, false, "VARCHAR") else null,
        GridColumn(t("sql.col.sql"), Types.VARCHAR, 0, false, "VARCHAR"),
    )

    internal val historySql = ArrayList<String>()

    /** Полный текст каждой записи истории (текст ошибки целиком или результат), в том же порядке, что строки таблицы. */
    internal val historyDetails = ArrayList<String>()
    internal val runButton = Ui.toolButton("run", t("sql.run"), HotkeyAction.RUN_ROUTINE, t("sql.run.tip")) { run() }
    internal val applyButton = Ui.toolButton("run-apply", t("sql.exec"), HotkeyAction.RUN_FETCH, t("sql.exec.tip")) { onRunFetch() }
    internal val stopButton = Ui.toolButton("abort", t("sql.stop"), HotkeyAction.STOP, t("sql.stop.tip")) { onStop() }.apply { isEnabled = false }
    internal val formatButton = Ui.toolButton("format", t("sql.format"), HotkeyAction.FORMAT, t("sql.format.detail")) { formatText() }
    internal val commitButton = Ui.toolButton("commit", t("sql.commit"), HotkeyAction.COMMIT) { finishTransaction(true) }
    internal val rollbackButton = Ui.toolButton("rollback", t("sql.rollback"), HotkeyAction.ROLLBACK) { finishTransaction(false) }
    internal val txLabel = JLabel()

    /** Полоска под панелью инструментов: бежит, пока что-то выполняется или читается (на удалённой базе это заметно). */
    internal val runProgress = RunStripe(4, 0) { RunStripe.accentFor(entryRef) }
    internal var updatingDbBox = false
    internal val dbBox = javax.swing.JComboBox<DbEntry>().apply {
        toolTipText = t("sql.database.tip")
        renderer = object : javax.swing.DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: javax.swing.JList<*>?, value: Any?, index: Int, selected: Boolean, focus: Boolean): java.awt.Component {
                super.getListCellRendererComponent(list, (value as? DbEntry)?.name ?: "", index, selected, focus)
                icon = Icons.database(true, (value as? DbEntry)?.let { RunStripe.accentFor(it) })
                return this
            }
        }
        maximumSize = java.awt.Dimension(220, preferredSize.height)
    }

    @Volatile internal var conn: Connection? = null
    @Volatile internal var connDb: Db? = null
    /**
     * Номер транзакции вкладки: растёт, когда она закончилась (коммит, откат, новое соединение). Статистика запроса приходит
     * в фоне и может запоздать: если за это время транзакция закончилась, она уже не говорит об изменениях в текущей
     * ([markDirtyByStats]); иначе после отката «Есть неподтверждённые изменения» возвращалось само.
     */
    @Volatile internal var txEpoch = 0
    @Volatile internal var dirty = false
        set(value) { if (!value) txEpoch++; field = value }
    /** После DDL в открытой транзакции ещё не было коммита (для предупреждения на Firebird 2.5, [confirmAfterDdl]). */
    @Volatile internal var ddlOpen = false
    @Volatile internal var currentStmt: Statement? = null

    internal var running = false
        private set

    /** Признак «были изменения» на момент начала выполнения: пока запрос идёт, его собственные изменения ещё не известны. */
    internal var dirtyAtRunStart = false

    /** Полоска под кнопками (у скрипта её нет: ход показывает накладка) и пометка в заголовке вкладки, пока что-то выполняется ([RunActivity]). */
    val activity = RunActivity({ isShowing }) { if (!blocksWhileRunning) runProgress.busy = it }

    internal var file: java.io.File? = null
    internal var fileBytes: ByteArray? = null
    internal var fileBom = 0
    internal var fileCharset: java.nio.charset.Charset = Charsets.UTF_8
    internal var crlf = true
    internal var fileDirty = false
    internal var loadingFile = false
    internal val pendingDdl = ArrayList<String>()

    internal val editorScroll = RTextScrollPane(editor)
    // Компонент может иметь только одного родителя: editorScroll кладётся либо прямо в holder, либо в разделитель со структурой
    internal val editorHolder = JPanel(BorderLayout()).apply { add(editorScroll, BorderLayout.CENTER) }

    /** Подсветка строки с ошибкой (убирается при продолжении). */
    internal var errorMark: Any? = null

    internal val resultPage = JPanel(BorderLayout()).apply {
        add(resultPanel, BorderLayout.CENTER)
        add(resultErrors, BorderLayout.SOUTH)
    }

    /** Ошибка выполнения: панель внизу вкладки «Текст» (имена объектов подсвечены и открываются двойным щелчком). */
    internal val errorPanel = ErrorPanel(objectsProvider, openObject, openAt = openObjectAt)
    /** «Итого» после запроса без результата, если в настройках выбрано остаться на вкладке запроса. */
    internal val summaryPanel = ErrorPanel(objectsProvider, openObject, "sql.summary.title", Color(0x2E7D32), "sql.summary.copy")
    internal val textPage = JPanel(BorderLayout()).apply {
        border = TabGap.gapBorder() // зазор под вкладкой: под заголовком редактор другого цвета
        add(editorHolder, BorderLayout.CENTER)
        add(JPanel(BorderLayout()).apply { add(summaryPanel, BorderLayout.NORTH); add(errorPanel, BorderLayout.SOUTH) }, BorderLayout.SOUTH)
    }

    /** История: таблица запросов и под ней подробности выбранной записи (ошибка целиком или результат, запрос). */
    internal val historyDetail = ObjectTextArea(objectsProvider, openObject, openObjectAt)
    internal val historyPage = javax.swing.JSplitPane(javax.swing.JSplitPane.VERTICAL_SPLIT, historyGrid, JScrollPane(historyDetail)).apply {
        resizeWeight = 0.65
    }

    /** Вкладки в одном ряду; какие именно и в каком порядке, решает наследник. */
    /** Накладка на вкладки, пока выполняется пакет операторов ([blocksWhileRunning]): правка и переключение вкладок недоступны, виден ход. */
    internal val runOverlay = RunOverlay { RunStripe.accentFor(entryRef) }
    internal val pages = JTabbedPane().apply { Ui.cardTabs(this); Ui.indentFirstTab(this); Ui.matchTabHeight(this) }
    internal val historyHolder = JPanel(BorderLayout()).apply { border = TabGap.gapBorder(); add(historyPage) }

    internal fun addTextTab() {
        pages.addTab(t("sql.tab.text"), null, textPage, TabTips.text("sql.text", HotkeyAction.TAB_TEXT))
    }

    internal fun addResultTab() {
        TabGap.mark(resultPage)
        pages.addTab(t("sql.tab.result"), null, resultPage, TabTips.text("sql.result", HotkeyAction.TAB_RESULTS))
    }

    /** История запросов (редактор запросов) или ход выполнения (редактор скриптов): одна и та же таблица с подробностями под ней. */
    internal fun addHistoryTab(titleKey: String, tipKey: String) {
        pages.addTab(t(titleKey), null, historyHolder, TabTips.text(tipKey, HotkeyAction.TAB_HISTORY))
    }

    internal val tabResult: Int get() = pages.indexOfComponent(resultPage)
    internal val tabHistory: Int get() = pages.indexOfComponent(historyHolder)

    // ---------- точки расширения: чем различаются редактор запросов и редактор скриптов ----------

    /** Кнопки панели инструментов до общего хвоста (состояние транзакции и список баз); [JToolBar.Separator] это разделитель. */
    internal abstract fun toolbarItems(): List<java.awt.Component>

    /** Операторы, которые выполнит запуск выделенного текста (или всего текста, если [selected] пусто); null: запускать нечего, причина уже показана. */
    internal abstract fun statementsToRun(selected: String?): List<SqlStatement>?

    /** Запись о выполненном операторе: в историю базы (запросы) или в ход выполнения (скрипты). */
    /** [failed]: оператор закончился ошибкой; [event]: не оператор скрипта, а событие (коммит, откат). */
    internal abstract fun addHistory(time: String, ms: Long, result: String, sql: String, detail: String, failed: Boolean = false, event: Boolean = false)

    /** Двойной щелчок и пункт меню в таблице записей вставляют запрос в текст (у хода выполнения скрипта нет: скрипт и так в тексте). */
    internal open val historyInsertable: Boolean get() = false

    /** Один оператор выполняется с замером статистики, и его курсор остаётся открытым для дочитывания; скрипт читает результат весь. */
    internal open val analyzesSingle: Boolean get() = false
    internal open val keepsCursor: Boolean get() = false
    internal open val readsAll: Boolean get() = false
    /** Есть ли вкладка «Результат» (редактор запросов); у скриптов нет: строки запросов внутри скрипта не показываются, число строк идёт в ход выполнения. */
    internal open val showsResult: Boolean get() = true
    /** Пока идёт запуск, содержимое вкладки закрыто накладкой с ходом выполнения (скрипты: пакетное действие). */
    internal open val blocksWhileRunning: Boolean get() = false

    /** Идёт дочитывание результата порциями (кнопка остановки чтения доступна, остановка запроса нет). */
    internal open val reading: Boolean get() = false
    internal open val hasOpenCursor: Boolean get() = false
    internal open val monitorOpen: Boolean get() = false

    /** Над вкладкой висит сообщение «метаданные изменены», поэтому уведомления о коммите не нужны. */
    internal open val metadataBannerShown: Boolean get() = false

    /** Сообщение под панелью инструментов (у скриптов: «метаданные изменены»). */
    internal open fun banner(): javax.swing.JComponent? = null

    internal open fun refreshExtraControls() {}
    internal open fun pageChanged() {}

    /** Номер вкладки анализа, подробностей или плана (у скриптов их нет: -1). */
    internal open fun extraTab(tab: InnerTab): Int = -1

    /** Останавливает дочитывание, если оно идёт; false: читать нечего, значит отменяется выполняющийся запрос. */
    internal open fun stopReading(): Boolean = false
    internal open fun closeCursor() {}
    internal open fun releaseMonitor() {}
    internal open fun forgetMonitor() {}
    internal open fun abandonCursor() {}
    internal open fun disposeExtras() {}
    internal open fun onNewConnection() {}
    internal open fun onTextReplaced() {}
    internal open fun onMoved() {}
    internal open fun runStarting(resume: Boolean) {}
    internal open fun afterStatements(c: Connection, steps: List<Step>) {}
    internal open fun reportSuccess() { notices.success(t("notice.done"), always = false) }
    internal open fun runFinished(failed: Failed?) {}
    internal open fun afterRun(failed: Failed?, readRest: Boolean) {}
    internal open fun executeMeasured(c: Connection, sql: String, d: Db, keepOpen: Boolean, fetchAll: Boolean): Outcome = throw UnsupportedOperationException()
    internal open fun prepareResult(r: QueryResult) {}
    internal open fun resultShown(r: QueryResult) {}
    internal open fun noResult(step: Ok) {}
    internal open fun showAnalysis(step: Ok) {}
    internal open fun statementFailed(stmt: SqlStatement) {}
    internal open fun ddlFlushed() {}
    internal open fun afterFinish() {}

    /** Место ошибки показано в тексте: наследник может показать его и в структуре скрипта (дерево слева). */
    internal open fun revealInStructure(offset: Int) {}

    /** Подкласс вызывает это последним в своём `init`, когда его поля и вкладки уже готовы. */
    internal fun finishInit() {
        // вкладка снова на виду: пометка о завершении в заголовке больше не нужна
        addHierarchyListener { e ->
            if (e.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && isShowing) activity.seen()
        }
        editor.variables = { blockVariables() }
        editor.goToDeclaration = { name -> blockDeclaration(name)?.let { editor.showNearTop(it) } }
        editor.localRoutines = { blockScope()?.second?.routines.orEmpty() }
        val toolbar = JToolBar().apply {
            isFloatable = false
            toolbarItems().forEach { add(it) }
            add(javax.swing.Box.createHorizontalStrut(10))
            add(txLabel)
            add(Box.createHorizontalGlue())
            add(JLabel(t("sql.database")))
            add(javax.swing.Box.createHorizontalStrut(4))
            add(dbBox)
        }
        add(JPanel(BorderLayout()).apply {
            add(toolbar, BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply { add(runProgress, BorderLayout.NORTH); banner()?.let { add(it, BorderLayout.SOUTH) } }, BorderLayout.SOUTH)
        }, BorderLayout.NORTH)
        add(runOverlay.wrap(pages), BorderLayout.CENTER)
        // при возврате на вкладку текста курсор сразу в редакторе
        pages.addChangeListener {
            if (pages.selectedIndex == TAB_TEXT) SwingUtilities.invokeLater { editor.requestFocusInWindow() }
            pageChanged()
        }

        fillDatabases()
        dbBox.addPopupMenuListener(object : javax.swing.event.PopupMenuListener {
            override fun popupMenuWillBecomeVisible(e: javax.swing.event.PopupMenuEvent) {
                val selected = dbBox.selectedItem
                fillDatabases()
                dbBox.selectedItem = selected
            }
            override fun popupMenuWillBecomeInvisible(e: javax.swing.event.PopupMenuEvent) = Unit
            override fun popupMenuCanceled(e: javax.swing.event.PopupMenuEvent) = Unit
        })
        dbBox.addActionListener {
            val chosen = dbBox.selectedItem as? DbEntry
            if (!updatingDbBox && chosen != null && chosen !== entryRef) {
                // возвращаем показ к текущей базе; фактически перенос выполнит окно (оно может отказаться)
                updatingDbBox = true; dbBox.selectedItem = entryRef; updatingDbBox = false
                onMove(chosen)
            }
        }
        historyTable.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showHistoryDetail() }
        historyTable.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                // в ходе выполнения скрипта запись не вставляется обратно в текст: он и так в файле
                if (e.clickCount != 2 || !historyInsertable) return
                val row = historyTable.rowAtPoint(e.point).takeIf { it >= 0 }?.let { historyGrid.dataRowAt(it) } ?: return
                insertHistorySql(row)
            }
        })
        refreshHistory()
        // в ячейке запрос в одну строку, а копируется целиком, с переносами строк
        historyGrid.copyText = { row, column -> if (column == historyColumns().size - 1) historySql.getOrNull(row) else null }
        editor.document.addDocumentListener(object : javax.swing.event.DocumentListener {
            private fun changed() { if (file != null && !loadingFile) fileDirty = true }
            override fun insertUpdate(e: javax.swing.event.DocumentEvent) = changed()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent) = changed()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent) = Unit
        })
        updateControls()
    }

    override fun hasPendingChanges() = dirty || fileDirty || dataGrid.hasPending

    override fun hasUncommitted() = dirty || dataGrid.hasPending

    /**
     * Что делать при обычном запуске, когда прошлый запуск остановился с ошибкой: `null` запустить как обычно,
     * [RESTART_CANCELLED] отказаться, иначе смещение, с которого продолжить. Спрашивает только редактор скриптов.
     */
    internal open fun restartChoice(): Int? = null

    /** F9 «Запустить»: результат читается порциями. */
    override fun onRun() = run()

    /** Cmd+Enter «Применить (Выполнить)»: после первой порции остальное дочитывается сразу, порциями (до предела из настроек). */
    override fun onCompile() = run(readRest = true)
    override fun onRunFetch() = run(readRest = true)

    /** «Выполнить и прочитать все строки»: весь результат одним куском. */
    override fun onRunAll() = run(fetchAll = true)

    override fun onInnerTab(tab: InnerTab) {
        val index = when (tab) {
            InnerTab.TEXT -> TAB_TEXT
            InnerTab.RESULTS -> tabResult
            InnerTab.HISTORY -> tabHistory
            InnerTab.ANALYSIS, InnerTab.DETAILS, InnerTab.PLAN -> extraTab(tab)
            InnerTab.DEPENDENCIES, InnerTab.DESCRIPTION, InnerTab.GRANTS -> return
        }
        if (index < 0 || index >= pages.tabCount) return
        pages.selectedIndex = index
        // фокус в содержимое вкладки: из дерева объектов сразу можно набирать запрос
        if (tab == InnerTab.TEXT) focusLater { editor.requestFocusInWindow() } else focusInside(pages.getComponentAt(index))
    }

    override fun onCycleInnerTab(delta: Int) = cycleTabs(pages, delta)

    override fun focusContent() {
        if (pages.selectedIndex == TAB_TEXT) focusLater { editor.requestFocusInWindow() } else focusInside(pages.selectedComponent)
    }


    /** ⌘.: пока идёт дочитывание, то же, что «Остановить чтение» (прочитанное остаётся, ошибки нет), иначе отмена выполняющегося запроса. */
    override fun onStop() {
        if (!stopReading()) currentStmt?.let { runCatching { it.cancel() } }
    }

    val fileName: String? get() = file?.name

    /** Скрипт сохранён в файл (в том числе новый или «Сохранить как»): окно ставит имя файла в заголовок вкладки. */
    var onFileSaved: ((java.io.File) -> Unit)? = null

    /** Полный путь открытого файла (для рабочего стола) и есть ли в редакторе правки, не сохранённые в него. */
    val filePath: String? get() = file?.absolutePath
    val fileModified: Boolean get() = fileDirty

    /** В тексте есть то, чего нет ни в каком файле: правки открытого файла или текст вкладки без файла. Замена текста потеряла бы его. */
    val hasUnsavedText: Boolean get() = fileDirty || (file == null && editor.text.isNotBlank())

    /** Кодировка, в которой прочитан открытый файл (для рабочего стола). */
    val fileCharsetName: String? get() = if (file != null) fileCharset.name() else null

    /** Загружает файл скрипта; кодировка определяется сама, при сомнении предлагается выбрать (кодировка, выбранная пользователем в окне открытия, [explicit], принимается без вопросов). Возвращает false при отмене. */
    fun openFile(f: java.io.File, preferred: java.nio.charset.Charset? = null, explicit: Boolean = false): Boolean {
        if (f.length() > 20_000_000 && JOptionPane.showConfirmDialog(this, t("file.tooBig", f.length() / 1_000_000), t("file.open"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return false
        val bytes = try { f.readBytes() } catch (e: Exception) {
            JOptionPane.showMessageDialog(this, e.message ?: e.toString(), t("common.error"), JOptionPane.ERROR_MESSAGE)
            return false
        }
        val detected = FileEncoding.detect(bytes)
        // кодировка, запомненная вместе с вкладкой (восстановление рабочего стола), принимается без вопроса, пока текст ею читается
        var charset = preferred ?: detected.charset
        var text = FileEncoding.decode(bytes, charset, if (preferred == null || preferred == detected.charset) detected.bomLength else 0)
        if (!explicit && (preferred == null && detected.guess || FileEncoding.looksBroken(text))) {
            charset = FileEncoding.ask(this, bytes, charset, detected.bomLength) ?: return false
            text = FileEncoding.decode(bytes, charset, detected.bomLength)
        }
        crlf = text.contains("\r\n")
        loadingFile = true
        editor.text = LineEnding.unify(text)
        editor.discardAllEdits()
        editor.caretPosition = 0
        loadingFile = false
        file = f; fileBytes = bytes; fileBom = detected.bomLength; fileCharset = charset; fileDirty = false
        // прежние ошибка, место остановки и ход выполнения относились к другому тексту
        onTextReplaced()
        errorSpot = null
        editor.removeAllLineHighlights()
        errorPanel.reset()
        updateControls()
        return true
    }

    /** Перечитывает открытый файл в другой кодировке (предлагается выбор с предпросмотром). */
    fun reopenWithCharset() {
        val bytes = fileBytes ?: return run { notices.warning(t("file.noFile"), always = true) }
        if (fileDirty && JOptionPane.showConfirmDialog(this, t("file.discard"), t("file.reopen"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
        val chosen = FileEncoding.ask(this, bytes, fileCharset, fileBom) ?: return
        val detected = FileEncoding.detect(bytes)
        val skip = if (detected.bomLength > 0 && detected.charset == chosen) detected.bomLength else 0
        loadingFile = true
        val text = FileEncoding.decode(bytes, chosen, skip)
        editor.text = LineEnding.unify(text)
        editor.discardAllEdits()
        editor.caretPosition = 0
        loadingFile = false
        fileCharset = chosen
        fileDirty = false
    }

    /** Сохраняет скрипт. [saveAs] или отсутствие файла вызывает диалог выбора файла и кодировки. */
    fun saveFile(saveAs: Boolean): Boolean {
        var target = file
        var charset = fileCharset
        if (target == null || saveAs) {
            // кодировка выбирается тут же, в окне сохранения: у файла свою, у нового файла кодировка файлов базы (`logCharset`)
            val initial = if (file != null) fileCharset.name() else entryRef.logCharset.takeIf { it.isNotBlank() } ?: fileCharset.name()
            val combo = javax.swing.JComboBox((FileEncoding.choices + initial).distinct().toTypedArray()).apply { isEditable = true; selectedItem = initial }
            val chooser = FileChoosers.create("sql").apply {
                selectedFile = target ?: java.io.File(currentDirectory, "script.sql")
                val sql = javax.swing.filechooser.FileNameExtensionFilter("SQL (*.sql)", "sql")
                val txt = javax.swing.filechooser.FileNameExtensionFilter(t("file.textFiles") + " (*.txt)", "txt")
                addChoosableFileFilter(sql)
                addChoosableFileFilter(txt)
                fileFilter = if (target?.extension.equals("txt", true)) txt else sql
            }
            FileChoosers.addRow(chooser, t("file.charset") + ":", combo)
            if (FileChoosers.save(this, "sql", chooser) == null) return false
            target = chooser.selectedFile
            // без расширения: добавляется по выбранному типу файлов (при «All Files» не трогается)
            val ext = (chooser.fileFilter as? javax.swing.filechooser.FileNameExtensionFilter)?.extensions?.firstOrNull()
            if (ext != null && target.extension.isEmpty()) target = java.io.File(target.parentFile, target.name + "." + ext)
            if (target.exists() && target != file && JOptionPane.showConfirmDialog(this, t("data.overwrite", target.name), t("file.save"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return false
            charset = runCatching { java.nio.charset.Charset.forName((combo.selectedItem as String).trim()) }.getOrNull()
                ?: return run { JOptionPane.showMessageDialog(this, t("file.badCharset"), t("common.error"), JOptionPane.ERROR_MESSAGE); false }
        }
        val text = editor.text
        val lost = FileEncoding.unmappable(text, charset)
        if (lost.isNotEmpty() && JOptionPane.showConfirmDialog(this, t("file.unmappable", charset.name(), lost.take(10).joinToString(" ")), t("file.save"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return false
        return try {
            val eol = if (crlf || file == null) "\r\n" else "\n"
            val bom = FileEncoding.bomFor(charset, fileBom > 0)
            // в редакторе бывает и `\r\n` (сгенерированный скрипт), поэтому сначала все переносы к `\n`: иначе `\r\n` превратился бы в `\r\r\n`
            val bytes = bom + LineEnding.unify(text).replace("\n", eol).toByteArray(charset)
            target.writeBytes(bytes)
            file = target; fileBytes = bytes; fileBom = bom.size; fileCharset = charset; fileDirty = false
            notices.success(t("notice.fileSaved"), always = true)
            onFileSaved?.invoke(target)
            true
        } catch (e: Exception) {
            JOptionPane.showMessageDialog(this, e.message ?: e.toString(), t("common.error"), JOptionPane.ERROR_MESSAGE)
            false
        }
    }

    /** Есть ли открытая транзакция с изменениями (при переносе в другую базу она откатится). */
    fun hasOpenTransaction() = dirty

    /** Переносит вкладку в другую открытую базу: соединение закрывается (изменения откатываются), дальше работа идёт с новой. */
    fun moveTo(target: DbEntry) {
        if (target === entryRef) return
        closeCursor()
        releaseMonitor()
        conn?.let { connDb?.release(it) }
        conn = null
        connDb = null
        dirty = false
        ddlOpen = false
        pendingDdl.clear()
        entryRef = target
        EditorEnhancements.rehighlight(editor)
        onMoved()
        selectDatabaseInBox()
        updateControls()
    }
    /**
     * Закрывает соединение вкладки и соединение статистики: следующий запуск откроет новые. Вкладка не трогается, если идёт запуск,
     * открыт курсор результата (его чтение пришлось бы оборвать) или есть изменения без коммита (они бы откатились).
     */
    override fun reopenConnection(): EditorTab.Reopen {
        if (running || hasOpenCursor || hasOpenTransaction()) return EditorTab.Reopen.SKIPPED
        if (conn == null && !monitorOpen) return EditorTab.Reopen.NOTHING
        releaseMonitor()
        conn?.let { connDb?.release(it) }
        conn = null
        connDb = null
        ddlOpen = false
        pendingDdl.clear()
        updateControls()
        return EditorTab.Reopen.DONE
    }

    /**
     * Связь с базой потеряна и восстановлена переподключением: соединения закрыты вместе со всеми остальными соединениями базы, а транзакцию
     * сервер откатил. Открытый курсор закрывается без ожидания (мёртвый сокет мог бы повесить закрытие), несохранённые изменения помечаются
     * сообщением на вкладке.
     */
    override fun connectionLost() {
        val hadChanges = dirty
        abandonCursor()
        conn = null; connDb = null
        forgetMonitor()
        ddlOpen = false
        pendingDdl.clear()
        dirty = false
        updateControls()
        if (hadChanges) showError(t("loss.tabRolledBack"))
    }

    /** Список открытых баз обновляется при каждом раскрытии: базы подключают и отключают в процессе работы. */
    internal fun fillDatabases() {
        updatingDbBox = true
        try {
            val all = databases().ifEmpty { listOf(entryRef) }
            dbBox.removeAllItems()
            all.forEach { dbBox.addItem(it) }
            if (all.none { it === entryRef }) dbBox.addItem(entryRef)
            dbBox.selectedItem = entryRef
        } finally {
            updatingDbBox = false
        }
    }

    internal fun selectDatabaseInBox() = fillDatabases()

    /** Закрывает соединение вкладки; незафиксированные изменения откатываются. */
    override fun dispose() {
        disposeExtras()
        val c = conn ?: return
        connDb?.release(c)
        conn = null
        connDb = null
    }

    fun complete() = editor.complete()


    fun commit() = finishTransaction(true)
    override fun onCommit() = commit()
    override fun onRollback() = rollback()

    fun rollback() = finishTransaction(false)


    /**
     * [fetchAll]: весь результат читается сразу, одним куском (таблица появляется, когда прочитано всё; остановка теряет прочитанное);
     * [readRest]: первая порция читается как обычно, а остальное дочитывается сразу же порциями в фоне (строки видны по мере чтения).
     */
    fun run(fromOffset: Int? = null, fetchAll: Boolean = false, readRest: Boolean = false) {
        if (running) return
        // несохранённые правки результата: спрашиваем, прежде чем заменить его новым
        if (dataGrid.hasPending) return dataGrid.resolvePending { run(fromOffset, fetchAll, readRest) }
        var fromOffset = fromOffset
        if (fromOffset == null) {
            val point = restartChoice()
            if (point == RESTART_CANCELLED) return
            fromOffset = point
        }
        closeCursor()
        errorPanel.reset()
        resultErrors.clear()
        val d = dbProvider() ?: return notConnected()
        val selected = if (fromOffset == null) editor.selectedText?.takeIf { it.isNotBlank() } else null
        // Продолжение с ошибки: разбираем весь текст (чтобы не потерять SET TERM) и берём операторы с места остановки.
        val statements = if (fromOffset != null) ScriptParser.parse(editor.text).filter { it.offset + it.text.length > fromOffset }
            else statementsToRun(selected) ?: return
        if (statements.isEmpty()) return
        // продолжение с ошибки: снимается только подсветка ошибки
        if (fromOffset == null) editor.removeAllLineHighlights() else errorMark?.let { editor.removeLineHighlight(it) }
        errorMark = null
        // продолжение с ошибки это тот же запуск: ход выполнения не очищается
        runStarting(resume = fromOffset != null)
        setRunning(true)
        if (blocksWhileRunning) runOverlay.start(statements.map { it.text.length })
        val started = System.nanoTime()
        val steps = CopyOnWriteArrayList<Step>()
        val analyze = analyzesSingle && statements.size == 1

        object : SwingWorker<Unit, Step>() {
            override fun doInBackground() {
                val c = ensureConnection(d)
                for ((n, stmt) in statements.withIndex()) {
                    if (blocksWhileRunning) runOverlay.step(n, stmt.text)
                    val t0 = System.nanoTime()
                    val step = try {
                        Ok(stmt, elapsed(t0), execute(c, stmt.text, if (analyze) d else null, keepOpen = keepsCursor && stmt === statements.last(), fetchAll = fetchAll || readsAll))
                    } catch (e: Exception) {
                        d.noteFailure(e)
                        Failed(stmt, elapsed(t0), e)
                    }
                    steps += step
                    publish(step)
                    if (step is Failed) break
                }
                afterStatements(c, steps)
            }

            override fun process(chunks: List<Step>) = chunks.forEach(::show)

            override fun done() {
                runOverlay.stop()
                setRunning(false)
                try {
                    get()
                } catch (e: Exception) {
                    showFailure(e.cause ?: e) { t("sql.failed", it) }
                    notices.error(t("notice.errorRun"), always = false)
                    return
                }
                val failed = steps.lastOrNull() as? Failed
                // выполнилось без ошибки: прежний текст ошибки стёрт, панель закрыта
                if (failed == null) errorPanel.clear()
                if (failed == null) reportSuccess() else notices.error(t("notice.errorRun"), always = false)
                runFinished(failed)
                updateControls()
                afterRun(failed, readRest)
            }
        }.execute()
    }

    internal fun elapsed(t0: Long) = (System.nanoTime() - t0) / 1_000_000

    internal fun ensureConnection(d: Db): Connection {
        d.lost?.let { throw ConnectionLostException(it) } // на мёртвом соединении запрос повис бы
        val current = conn
        if (current != null && connDb === d && !current.isClosed) return current
        current?.let { connDb?.release(it) }
        val fresh = d.openConnection(txKind)
        fresh.isReadOnly = entry.readOnly
        fresh.autoCommit = false
        ddlOpen = false
        onNewConnection()
        SwingUtilities.invokeLater { pendingDdl.clear() } // незафиксированное старого соединения откатилось
        conn = fresh
        connDb = d
        dirty = false
        return fresh
    }

    /** DDL выполняется без замера и разбора плана; после него в транзакции есть незафиксированная схема ([ddlOpen]). */
    internal fun executeDdl(c: Connection, sql: String): Outcome {
        c.createStatement().use { st ->
            currentStmt = st
            try { st.execute(sql) } finally { currentStmt = null }
        }
        ddlOpen = true
        return Outcome(null, t("sql.done"))
    }

    internal class GuardCancelled : Exception(t("sql.ddlGuard.cancelled"))

    /**
     * Firebird 2.5: после незафиксированного DDL в той же транзакции нельзя пользоваться созданным (вызов процедуры, пишущей в только что
     * созданную таблицу, повреждает базу, см. `docs/NUANCES.md`). Перед оператором, который не DDL, спрашивает: зафиксировать, продолжить как есть или остановиться.
     * Вызывается из рабочего потока, вопрос показывается в потоке интерфейса. На других версиях ничего не спрашивает.
     */
    internal fun confirmAfterDdl(c: Connection) {
        if (connDb?.version != FbVersion.V2_5) { ddlOpen = false; return }
        var answer = JOptionPane.CLOSED_OPTION
        SwingUtilities.invokeAndWait {
            val commit = t("sql.ddlGuard.commit")
            answer = JOptionPane.showOptionDialog(
                this, t("sql.ddlGuard.message"), t("sql.ddlGuard.title"), JOptionPane.YES_NO_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE,
                null, arrayOf(commit, t("sql.ddlGuard.without"), t("common.cancel")), commit,
            )
        }
        when (answer) {
            0 -> { c.commit(); dirty = false; ddlOpen = false; SwingUtilities.invokeLater { flushDdl() } }
            1 -> ddlOpen = false
            else -> throw GuardCancelled()
        }
    }

    internal fun execute(c: Connection, sql: String, analyzeDb: Db? = null, keepOpen: Boolean = false, fetchAll: Boolean = false): Outcome {
        val head = stripped(sql)
        val word = head.takeWhile { it.isLetter() }
        when {
            word == "commit" || word == "rollback" -> {
                if (word == "commit") c.commit() else c.rollback()
                dirty = false
                ddlOpen = false
                return Outcome(null, if (word == "commit") t("sql.committed") else t("sql.rolledBack"))
            }
            isqlCommand.containsMatchIn(head) -> return Outcome(null, t("sql.skipped"))
        }
        val ddl = ChangeLog.isDdl(sql)
        if (ddlOpen && !ddl) confirmAfterDdl(c)
        if (!readOnlyStart.containsMatchIn(head)) dirty = true
        if (ddl) return executeDdl(c, sql)
        if (analyzeDb != null) return executeMeasured(c, sql, analyzeDb, keepOpen, fetchAll)
        val st = c.createStatement()
        var kept = false
        try {
            currentStmt = st
            return if (!st.execute(sql)) {
                val n = st.updateCount
                Outcome(null, if (n > 0) t("sql.rowsChanged", n) else t("sql.done"))
            } else {
                readFirst(st, st.resultSet, keepOpen, fetchAll).also { kept = it.result?.cursor != null }
            }
        } finally {
            currentStmt = null
            if (!kept) runCatching { st.close() }
        }
    }

    /** Читает первую порцию результата; курсор остаётся открытым, только если можно дочитывать ([keepOpen]). */
    internal fun readFirst(st: Statement, rs: java.sql.ResultSet, keepOpen: Boolean, fetchAll: Boolean): Outcome {
        val meta = rs.metaData
        val columns = (1..meta.columnCount).map { GridColumn.of(meta, it) }
        val cur = ResultCursor(st, rs, columns.size)
        val settings = SettingsStore.current
        val rows = ArrayList<Array<Any?>>()
        val end = try {
            cur.read(if (fetchAll) Int.MAX_VALUE else settings.fetchChunk, settings.maxResultRows, rows)
        } catch (e: Exception) {
            cur.close()
            throw e
        }
        val open = keepOpen && end == ReadEnd.MORE
        if (!open) cur.close()
        return Outcome(QueryResult(columns, rows, end, if (open) cur else null), rowsText(rows.size, end))
    }

    internal fun rowsText(n: Int, end: ReadEnd) = rowsInfo(n, end)

    /** Отображает результат одного оператора (в потоке интерфейса). */
    internal fun show(step: Step) {
        val time = LocalTime.now().format(clock)
        summaryPanel.clear()
        when (step) {
            is Ok -> {
                step.outcome.result?.takeIf { showsResult }?.let { r ->
                    prepareResult(r)
                    dataGrid.setModel(GridModel(r.columns, r.rows))
                    resultShown(r)
                    dataGrid.setInfo(rowsText(r.rows.size, r.end))
                    dataGrid.partial = r.end != ReadEnd.END
                    pages.selectedIndex = tabResult
                } ?: noResult(step)
                showAnalysis(step)
                trackDdl(step.stmt.text)
                addHistory(time, step.ms, step.outcome.text, step.stmt.text, step.outcome.text)
            }
            is Failed -> {
                val (text, full) = errorParts(step.error)
                showError(text, full)
                addHistory(time, step.ms, t("sql.log.error", text.lineSequence().first()), step.stmt.text, text, failed = true)
                statementFailed(step.stmt)
                jumpToError(step.stmt, text)
            }
        }
        updateControls()
    }

    /** DDL попадает в лог изменений только после фиксации транзакции. */
    internal fun trackDdl(sql: String) {
        val head = stripped(sql)
        when {
            head.startsWith("commit") -> flushDdl()
            head.startsWith("rollback") -> pendingDdl.clear()
            ChangeLog.isDdl(sql) -> pendingDdl += sql
        }
    }

    internal fun flushDdl() {
        if (pendingDdl.isEmpty()) return
        val statements = pendingDdl.toList()
        pendingDdl.clear()
        ddlCommitted(statements)
        ddlFlushed()
    }

    /** Вставляет запись истории в список на позицию [index] (0 это верх); таблица обновляется вызовом [refreshHistory]. */
    internal fun pushHistoryRow(index: Int, time: String, ms: Long, result: String, sql: String, detail: String) {
        historyRows.add(index, arrayOf(time, ms, result, oneLine(sql)))
        historySql.add(index, sql)
        historyDetails.add(index, if (sql.isBlank()) detail else detail + "\n\n" + sql.trim())
    }

    internal fun removeHistoryRow(index: Int) {
        historyRows.removeAt(index)
        historySql.removeAt(index)
        historyDetails.removeAt(index)
    }

    internal fun clearHistoryRows() {
        historyRows.clear()
        historySql.clear()
        historyDetails.clear()
    }

    /** Переносит список записей в таблицу (фильтр, поиск и группировка остаются); выбор снимается. */
    internal fun refreshHistory() {
        historyGrid.setModel(GridModel(historyColumns(), ArrayList(if (historyShowsResult) historyRows else historyRows.map { arrayOf(it[0], it[1], it[3]) })), keepView = true)
        showHistoryDetail()
    }

    /** Выбирает запись [index] (номер в списке) и показывает её, если она видна при текущем фильтре. */
    internal fun selectHistoryRow(index: Int) = historyGrid.revealRow(index)

    /** Двойной щелчок по записи: запрос встаёт в начало текста, от прежнего текста его отделяет пустая строка; вставленное выделено, чтобы сразу запустить. */
    internal fun insertHistorySql(row: Int) {
        val sql = historySql.getOrNull(row)?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val old = editor.text
        editor.insert(if (old.isBlank()) sql else sql + "\n\n", 0)
        editor.select(0, sql.length)
        pages.selectedIndex = TAB_TEXT
        editor.requestFocusInWindow()
    }

    /** Подробности выбранной записи истории под таблицей. */
    internal fun showHistoryDetail() {
        val row = historyGrid.selectedModelRow()
        historyDetail.setContent(row?.let { historyDetails.getOrNull(it) }.orEmpty())
    }

    internal fun jumpToError(stmt: SqlStatement, text: String) {
        // у ошибки без «line N, column M» (например, «Error while parsing function … BLR») курсор встаёт на начало самого оператора:
        // иначе в скрипте на сто тысяч строк место остановки не найти
        val m = errorPosition.find(text)
        val line = m?.groupValues?.get(1)?.toInt() ?: 1
        val col = m?.groupValues?.get(2)?.toInt() ?: 1
        rememberErrorSpot(stmt.offset)
        try {
            val absLine = editor.getLineOfOffset(stmt.offset) + line - 1
            if (absLine >= editor.lineCount) return
            val lineStart = editor.getLineStartOffset(absLine)
            val lineEnd = editor.getLineEndOffset(absLine)
            val pos = if (line == 1) stmt.offset + col - 1 else lineStart + col - 1
            editor.caretPosition = pos.coerceIn(lineStart, lineEnd)
            rememberErrorSpot(editor.caretPosition)
            errorMark = editor.addLineHighlight(absLine, Color(0xFFD9D9))
            editor.requestFocusInWindow()
        } catch (_: BadLocationException) {
        }
        revealInStructure(errorSpot?.offset ?: stmt.offset)
    }

    /** Место ошибки в тексте: позиция двигается вместе с правками, поэтому к нему можно вернуться после прокрутки и правок в другом месте. */
    internal var errorSpot: javax.swing.text.Position? = null

    private fun rememberErrorSpot(offset: Int) {
        errorSpot = runCatching { editor.document.createPosition(offset.coerceIn(0, editor.document.length)) }.getOrNull()
        errorPanel.goTo = { goToError() }
    }

    /** Кнопка в шапке панели ошибки: на вкладку текста, курсор на место, где остановилось выполнение. */
    internal fun goToError() {
        val offset = errorSpot?.offset ?: return
        pages.selectedIndex = TAB_TEXT
        showStatement(offset)
        revealInStructure(offset)
        editor.requestFocusInWindow()
    }

    /** Ставит курсор на [offset] и прокручивает текст так, чтобы место было видно с запасом строк ниже. */
    internal fun showStatement(offset: Int) {
        try {
            val pos = offset.coerceIn(0, editor.document.length)
            editor.caretPosition = pos
            val r = editor.modelToView2D(pos)
            if (r != null) editor.scrollRectToVisible(java.awt.Rectangle(r.bounds.x, (r.bounds.y - 40).coerceAtLeast(0), 10, r.bounds.height + 200))
        } catch (_: BadLocationException) {
        }
    }

    // ---------- план ----------

    /** План запроса показывает редактор запросов; в скрипте его нет. */
    open fun plan() {
        if (running) return
        notices.warning(t("sql.planNotInScript"), always = true)
    }

    // ---------- транзакции ----------

    internal fun finishTransaction(commit: Boolean) {
        val c = conn
        if (running || c == null) return
        closeCursor()
        setRunning(true)
        errorPanel.reset()
        async({ if (commit) c.commit() else c.rollback() }) { r ->
            setRunning(false)
            r.onSuccess {
                errorPanel.clear()
                dirty = false
                ddlOpen = false
                if (commit) flushDdl() else pendingDdl.clear()
                addEvent(if (commit) t("sql.committed") else t("sql.rolledBack"), if (commit) "COMMIT" else "ROLLBACK")
                // после коммита DDL панель «Метаданные изменены» уже говорит, что произошло
                if (!(commit && metadataBannerShown)) { if (commit) notices.success(t("notice.committed"), always = true) else notices.warning(t("notice.rolledBack"), always = true) }
                // запрос разобран по анализу, дальше обычно новый: возвращаемся к тексту
                afterFinish()
            }.onFailure {
                showFailure(it)
                notices.error(t("notice.error"), always = false)
            }
            updateControls()
        }
    }

    // ---------- служебное ----------

    internal fun <T> async(work: () -> T, onDone: (Result<T>) -> Unit) {
        object : SwingWorker<T, Unit>() {
            override fun doInBackground() = work()

            override fun done() {
                onDone(runCatching { get() }.recoverCatching { throw it.cause ?: it })
            }
        }.execute()
    }

    internal fun notConnected() {
        notices.warning(t("sql.notConnected", entry.name), always = true)
    }

    /** Вкладка ждёт, пока текст построит фоновая работа ([MainWindow.bulk]): полоска и пометка в заголовке идут, запуск недоступен. */
    fun loading(on: Boolean) = setRunning(on)

    /** Подставляет построенный скрипт как исходный текст вкладки (отмена правки его не стирает). */
    fun setGeneratedText(text: String) {
        errorSpot = null
        editor.text = LineEnding.unify(text) // перенос выбирается при сохранении (новый файл: CRLF)
        editor.discardAllEdits()
        editor.caretPosition = 0
    }

    /** Идёт чтение объектов для вкладки «Сравнение» (не запуск: кнопки остаются доступными, но пометка в заголовке общая с запуском). */
    internal var compareBusy = false

    /** Чтение для сравнения началось или закончилось: счётчик времени и пометка в заголовке вкладки, как при выполнении. */
    internal fun compareWork(busy: Boolean, failed: Boolean) {
        compareBusy = busy
        if (busy) {
            activity.begin(silent = true) // у панели сравнения своя полоска, вторая под кнопками не нужна
        } else {
            if (failed) activity.fail()
            if (!running) activity.end()
        }
    }

    internal fun setRunning(value: Boolean) {
        if (value && !running) {
            dirtyAtRunStart = dirty
            activity.begin()
        } else if (!value && !compareBusy) {
            activity.end()
        }
        running = value
        updateControls()
        runningChanged(value)
    }

    /** Запуск начался или закончился (накладка с ходом показана или убрана). */
    internal open fun runningChanged(running: Boolean) {}

    internal fun updateControls() {
        runButton.isEnabled = !running
        applyButton.isEnabled = !running
        // прервать запрос можно, пока он выполняется и результата ещё нет; дочитывание останавливает «Остановить чтение» над таблицей
        stopButton.isEnabled = running && !reading
        refreshExtraControls()
        dataGrid.editorStateChanged() // правка в таблице недоступна, пока в транзакции вкладки есть изменения
        commitButton.isEnabled = !running && dirty
        rollbackButton.isEnabled = !running && dirty
        txLabel.text = when {
            // запрос ещё идёт, а изменения были только от него самого: сказать «есть изменения» рано
            running && dirty && !dirtyAtRunStart -> if (blocksWhileRunning) " " else t("sql.tx.running") // у скрипта о ходе говорит накладка
            dirty -> t("sql.tx.dirty")
            else -> " "
        }
        txLabel.foreground = if (dirty && !(running && !dirtyAtRunStart)) Color(0xC25A00) else Color.GRAY
    }

    /**
     * Форматирует выделенные строки или весь текст ([SqlFormatter]); одним шагом отмены. Если текст не удалось отформатировать
     * или результат отличается по лексемам, он не меняется, причина показывается в панели ошибки.
     */
    fun formatText() {
        val failure = EditorFormat.apply(editor, EditorFormat.objectNames(objectsProvider))
        if (failure != null) showError(t("sql.format.failed", failure)) else errorPanel.clear()
    }

    override fun onFormat() = formatText()

    /** Ошибка (не оператора): панель внизу вкладки «Текст», вкладка выбирается, чтобы её было видно. */
    /** Ошибка исключением: по частям и целиком (см. [errorParts]); [wrap] оформляет оба текста одинаково. */
    internal fun showFailure(e: Throwable, wrap: (String) -> String = { it }) {
        connDb?.noteFailure(e) // обрыв связи переводит базу в состояние «потеряна» (кнопка «Переподключиться»)
        val (text, full) = errorParts(e)
        showError(wrap(text), full?.let(wrap))
    }

    internal fun showError(text: String, full: String? = null) {
        activity.fail()
        errorPanel.goTo = null // ошибка не оператора: места в тексте нет (его задаёт jumpToError после этого вызова)
        errorPanel.show(text, full)
        pages.selectedIndex = TAB_TEXT
    }

    /** Событие без запроса пользователя (коммит, откат) для истории. */
    internal fun addEvent(result: String, sql: String) = addHistory(LocalTime.now().format(clock), 0, result, sql, result, event = true)
}
