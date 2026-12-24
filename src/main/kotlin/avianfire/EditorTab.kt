package avianfire

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import org.fife.ui.rsyntaxtextarea.SyntaxConstants
import org.fife.ui.rtextarea.RTextScrollPane
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.sql.Connection
import java.util.concurrent.Executors
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.WindowConstants

/**
 * Переводит фокус в содержимое вкладки (первый компонент, который принимает фокус): после переключения вкладки сочетанием клавиш
 * можно сразу набирать текст, даже если фокус был в дереве объектов. Откладывается, пока вкладка не окажется на экране.
 */
fun focusInside(component: java.awt.Component?) {
    val root = component as? java.awt.Container ?: return
    focusLater {
        val target = root.focusTraversalPolicy?.getFirstComponent(root) ?: root
        target.requestFocusInWindow()
    }
}

/**
 * Выполняет [action] после того, как окно вернуло фокус на прежнее место: пункт меню (на macOS системное меню) закрывается уже
 * после вызова обработчика и возвращает фокус компоненту, где он был (дереву), поэтому запрос фокуса сразу теряется.
 */
fun focusLater(action: () -> Unit) {
    javax.swing.SwingUtilities.invokeLater { javax.swing.SwingUtilities.invokeLater(action) }
}

/** Подсказки вкладок внутри объекта: полное описание и, если у вкладки есть горячая клавиша, её сочетание в скобках. */
object TabTips {
    fun text(key: String?, hotkey: HotkeyAction? = null): String? =
        key?.let {
            // перенос строки в тексте подсказки это <br>; если строк несколько, первая жирная (заголовок)
            val lines = t("tab.tip.$it").split('\n').map { l -> l.replace("&", "&amp;").replace("<", "&lt;") }
            val body = if (lines.size > 1) "<b>" + lines[0] + "</b><br>" + lines.drop(1).joinToString("<br>") else lines[0]
            "<html>" + body + (hotkey?.let { h -> " (" + Hotkeys.html(Hotkeys.display(h)) + ")" } ?: "") + "</html>"
        }
}

/** Любая вкладка рабочей области, привязанная к зарегистрированной БД. */
/** Вкладки внутри объекта по их назначению (горячие клавиши переключения); у объекта есть не все. */
enum class InnerTab { TEXT, RESULTS, HISTORY, ANALYSIS, DETAILS, PLAN, DEPENDENCIES, DESCRIPTION, GRANTS }

/** Раздел, который показывает вкладка с назначением [tab] (null: у вкладки нет раздела). */
fun sectionOf(tab: InnerTab): Class<out Section>? = when (tab) {
    InnerTab.DEPENDENCIES -> DependenciesSection::class.java
    InnerTab.DESCRIPTION -> DescriptionSection::class.java
    InnerTab.GRANTS -> GrantsSection::class.java
    else -> null
}

/** Переключает вкладку [pane] на [delta] вперёд или назад по кругу, пропуская недоступные. */
fun cycleTabs(pane: javax.swing.JTabbedPane, delta: Int) {
    val n = pane.tabCount
    if (n == 0) return
    var i = pane.selectedIndex
    repeat(n) {
        i = ((i + delta) % n + n) % n
        if (pane.isEnabledAt(i)) { pane.selectedIndex = i; return }
    }
}

interface EditorTab {
    val entry: DbEntry
    fun hasPendingChanges(): Boolean

    /** Есть незафиксированная транзакция или непримённые правки данных: вкладка помечается в заголовке, когда она не на виду. */
    fun hasUncommitted(): Boolean = false
    fun dispose()

    // Действия горячих клавиш; по умолчанию вкладка их не поддерживает.
    /** F9: выполнить запрос или запустить процедуру. */
    fun onRun() {}

    /** Cmd/Ctrl+Enter: выполнить (SQL) или скомпилировать (процедура, триггер). */
    fun onCompile() {}

    /** Shift+F9: запустить и дочитать результат порциями (редактор процедуры и функции). */
    fun onRunFetch() {}

    /** Cmd/Ctrl+Shift+Enter (SQL) или Cmd/Ctrl+Shift+F9 (процедура): запустить и прочитать весь результат одним куском. */
    fun onRunAll() {}

    /** F5: перечитать из базы. */
    fun onRefresh() {}

    /** Cmd/Ctrl+Alt+L: отформатировать код. */
    fun onFormat() {}

    /** Cmd/Ctrl+.: остановить выполнение. */
    fun onStop() {}

    /** Cmd/Ctrl+K и Cmd/Ctrl+Shift+K: подтвердить или отменить открытую транзакцию вкладки (SQL-редактор, запуск процедуры). */
    fun onCommit() {}
    fun onRollback() {}

    /** Фокус в содержимое выбранной вкладки (после щелчка мышью по заголовку вкладки объекта), чтобы сразу набирать текст. */
    fun focusContent() {}

    /** Команды отладчика (меню «Отладка»); поддерживает только вкладка отладки процедуры. */
    fun onDebug(command: DebugCommand) {}

    /** Горячая клавиша вкладки по назначению: перейти на вкладку [tab], если она есть и доступна. */
    fun onInnerTab(tab: InnerTab) {}

    /** Следующая ([delta] = 1) или предыдущая (-1) вкладка внутри объекта. */
    fun onCycleInnerTab(delta: Int) {}

    /**
     * Закрывает собственные соединения вкладки; новые откроются при следующей работе (у них нет кэша метаданных сервера, который
     * мог устареть после DDL). У вкладки без своих соединений ничего не делает.
     */
    fun reopenConnection(): Reopen = Reopen.NOTHING

    /**
     * Связь с базой потеряна и восстановлена переподключением: все соединения базы закрыты, а транзакции, открытые на них, сервер откатил.
     * Вкладка забывает свои соединения и состояние «есть изменения».
     */
    fun connectionLost() {}

    /** Итог [reopenConnection]: NOTHING соединения не было, DONE закрыто, SKIPPED не тронуто (идёт запуск, открыт курсор или есть незавершённые изменения). */
    enum class Reopen { NOTHING, DONE, SKIPPED }
}

/** Всё, что редакторам объектов нужно от окна приложения. */
class EditorHost(
    val entry: DbEntry,
    val dbProvider: () -> Db?,
    val objectsProvider: () -> List<CategoryData>?,
    /** Короткое сообщение «почему ничего не произошло» (окно показывает временной плашкой). */
    val hint: (String) -> Unit,
    val openObject: (Kind, String) -> Unit,
    val openSql: (String?) -> Unit,
    /** Открыть вкладку отладки процедуры ([Kind.PROCEDURES]) или хранимой функции ([Kind.INTERNAL_FUNCTIONS]). */
    val openDebugger: (Kind, String) -> Unit,
    /** Открыть текст в новой вкладке редактора скриптов этой же базы. */
    val openScript: (String) -> Unit,
    /** Создать новый объект [Kind]; второй параметр: таблица для нового триггера. */
    val newObject: (Kind, String?) -> Unit,
    /** Сообщить дереву, что набор объектов изменился (после DDL). */
    val objectsChanged: () -> Unit,
    /** Удалить объект (показывает скрипт `DROP` на подтверждение, закрывает вкладки объекта). */
    val dropObject: (Kind, String) -> Unit,
    /** Записать успешно выполненные DDL-операторы в лог изменений. */
    val ddlExecuted: (List<String>) -> Unit,
    /** Открыть процедуру, функцию или триггер и поставить курсор на строку и колонку ошибки (из текста ошибки). */
    val openObjectAt: (Kind, String, Int, Int) -> Unit = { kind, name, _, _ -> openObject(kind, name) },
    /** Объект удалён на сервере: убрать его из дерева и закрыть все его вкладки без вопросов. */
    val objectGone: (Kind, String) -> Unit = { _, _ -> },
    /** Открыть таблицу на вкладке «Ограничения» с выбранным ограничением (таблица, ограничение). */
    val openConstraint: (String, String) -> Unit = { table, _ -> openObject(Kind.TABLES, table) },
    /** Открыть вкладку мастера отказа от внешних функций (UDF) этой базы. */
    val openUdfWizard: () -> Unit = {},
    /** Сохранить запись базы в реестре после правки её свойств из вкладки (свои замены UDF). */
    val saveEntry: () -> Unit = {},
) {
    /** Версия сервера базы для подсветки и подсказок (последняя известная, пока база не подключена). */
    val version: () -> FbVersion = { dbProvider()?.version ?: FbVersion.LATEST }
}


/**
 * Основа вкладки-редактора объекта: собственное соединение, последовательная очередь запросов в фоне,
 * выполнение DDL с предпросмотром скрипта.
 */
abstract class ObjectTab(
    protected val host: EditorHost,
    val kind: Kind,
    /** Имя объекта; null для нового, ещё не созданного. */
    var objectName: String?,
) : JPanel(BorderLayout()), EditorTab {
    override val entry: DbEntry get() = host.entry

    /** Значок вкладки, если он не значок вида объекта (null: по виду). */
    open val tabIcon: javax.swing.Icon? get() = null

    /** Временные уведомления вкладки вместо строки состояния (docs/SPEC.md). */
    val notices = TabNotices(this)

    /** Ряд вкладок внутри объекта, по которому ходят «следующая» и «предыдущая» (null: нет). */
    protected open val innerTabs: javax.swing.JTabbedPane? get() = null

    override fun onCycleInnerTab(delta: Int) { innerTabs?.let { cycleTabs(it, delta) } }

    override fun focusContent() {
        if (!isDebugger) focusInside(innerTabs?.selectedComponent)
    }

    /** Зависимости, описание и права есть у многих объектов, поэтому переход общий: вкладка с нужным разделом (текст: первая вкладка). */
    override fun onInnerTab(tab: InnerTab) {
        val pane = innerTabs ?: return
        // «Текст / Редактор» у объектов без текста это их первая вкладка (поля, определение, сведения, список), как редактор у процедуры
        if (tab == InnerTab.TEXT) {
            if (!isDebugger && pane.tabCount > 0) { pane.selectedIndex = 0; focusInside(pane.getComponentAt(0)) }
            return
        }
        val section = sectionOf(tab) ?: return
        (0 until pane.tabCount).firstOrNull { section.isInstance(pane.getComponentAt(it)) }?.let { pane.selectedIndex = it; focusInside(pane.getComponentAt(it)) }
    }

    /** Вкладка отладки процедуры: у неё те же вид и имя объекта, что у редактора, но это другая вкладка. */
    open val isDebugger: Boolean get() = false

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "avianfire-editor").apply { isDaemon = true } }
    @Volatile private var disposed = false

    /** Панель ошибки внизу вкладки (вместо модального окна): имена объектов в тексте подсвечены и открываются двойным щелчком. */
    protected val errorPanel = ErrorPanel({ host.objectsProvider() }, { kind, name -> host.openObject(kind, name) }, openAt = { kind, name, line, col -> host.openObjectAt(kind, name, line, col) })

    /**
     * Полоска выполнения под панелью кнопок (её ставит каждый редактор между шапкой и вкладками, [headerWithStripe]) и пометка в
     * заголовке вкладки: пока идёт запрос к базе. Полоска появляется не сразу, быстрые фоновые чтения её не мигают.
     */
    protected val stripe = RunStripe(4, 300) { RunStripe.accentFor(entry) }
    val activity = RunActivity({ isShowing }) { stripe.busy = it }
    private var active = 0
    private var activeFailed = false

    private fun activityBegin() {
        if (isDebugger) return
        if (active++ == 0) { activeFailed = false; activity.begin() }
    }

    private fun activityEnd(failed: Boolean) {
        if (isDebugger) return
        if (failed) activeFailed = true
        if (--active == 0) { if (activeFailed) activity.fail(); activity.end() }
    }

    /** Отладка: «идёт выполнение» это время между запуском и остановкой, а не запросы к базе; включает и выключает полоску и пометку. */
    protected fun setRunBusy(on: Boolean) { if (on) activity.begin() else activity.end() }

    /** Отладка остановилась на точке останова или шаге: зелёная пометка паузы. */
    protected fun markRunPaused() = activity.pause()

    /** Выполнение закончилось ошибкой: вместо галочки красная пометка. */
    protected fun markRunFailed() = activity.fail()

    /** Шапка редактора и под ней полоска выполнения (4 px вместо прежнего нижнего зазора шапки). */
    protected fun headerWithStripe(header: java.awt.Component): JPanel = JPanel(BorderLayout()).apply {
        add(header, BorderLayout.CENTER)
        add(stripe, BorderLayout.SOUTH)
    }

    init {
        add(errorPanel, BorderLayout.SOUTH)
        // вкладка снова на виду: пометка о завершении в заголовке больше не нужна
        addHierarchyListener { e ->
            if (e.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && isShowing) activity.seen()
        }
    }

    protected fun <T> async(work: (Metadata, Connection) -> T, onDone: (Result<T>) -> Unit) = async(TxKind.DATA, work, onDone)

    /** [kind]: чьи параметры транзакции брать (изменение объектов идёт с настройками скриптов). */
    protected fun <T> async(kind: TxKind, work: (Metadata, Connection) -> T, onDone: (Result<T>) -> Unit) {
        val db = host.dbProvider()
        if (db == null) {
            onDone(Result.failure(IllegalStateException(t("sql.notConnected", entry.name))))
            return
        }
        // Вкладка не держит своего соединения: работа идёт на общем соединении из пула базы (автокоммит) на время одного вызова.
        pending++
        startLoadingVeil()
        activityBegin()
        executor.execute {
            val result = runCatching { db.pooled(entry.readOnly, kind, work) }
            SwingUtilities.invokeLater {
                // учёт выполнения закрывается до обработчика: он может открыть модальное окно (форма создания), и счётчик не должен идти, пока оно открыто
                activityEnd(result.isFailure)
                if (--pending == 0) stopLoadingVeil()
                if (!disposed) onDone(result)
            }
        }
    }

    // Первая загрузка вкладки (на удалённой базе долгая): пока данных нет, поверх вкладки крутится индикатор; позже не показывается.
    private var pending = 0
    private var veilDone = false
    private var veilShown = false
    private var veilAngle = 0
    private val veilTimer = javax.swing.Timer(60) { veilAngle = (veilAngle + 30) % 360; repaint() }
    private val veilDelay = javax.swing.Timer(250) { if (!veilDone) { veilShown = true; veilTimer.start(); repaint() } }.apply { isRepeats = false }

    private fun startLoadingVeil() { if (!veilDone && !veilDelay.isRunning && !veilShown) veilDelay.start() }

    private fun stopLoadingVeil() {
        veilDone = true
        veilDelay.stop()
        veilTimer.stop()
        if (veilShown) { veilShown = false; repaint() }
    }

    override fun isOptimizedDrawingEnabled() = !veilShown

    override fun paintChildren(g: java.awt.Graphics) {
        super.paintChildren(g)
        if (!veilShown) return
        val g2 = g.create() as java.awt.Graphics2D
        try {
            g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = Color(background.red, background.green, background.blue, 215)
            g2.fillRect(0, 0, width, height)
            val cx = width / 2
            val cy = height / 2 - 10
            val fg = RunStripe.accentFor(entry) ?: foreground // крутилка в цвет метки базы
            for (i in 0 until 12) {
                val a = Math.toRadians((veilAngle - i * 30).toDouble())
                val alpha = 255 - i * 20
                g2.color = Color(fg.red, fg.green, fg.blue, alpha.coerceAtLeast(30))
                val x = cx + (Math.cos(a) * 16).toInt()
                val y = cy + (Math.sin(a) * 16).toInt()
                g2.fillOval(x - 3, y - 3, 6, 6)
            }
            g2.color = foreground
            val text = t("common.loading")
            g2.drawString(text, cx - g2.fontMetrics.stringWidth(text) / 2, cy + 40)
        } finally {
            g2.dispose()
        }
    }

    /** Отдельное соединение для вручную управляемой транзакции (запуск процедур): коммит и откат делает пользователь. */
    private var txConn: Connection? = null
    private var txDb: Db? = null

    /** Как [async], но на соединении с отключённым автокоммитом; транзакция остаётся открытой до явного коммита или отката. */
    protected fun <T> userAsyncTx(work: (Connection) -> T, onDone: (Result<T>) -> Unit) {
        errorPanel.reset()
        asyncTx(work) { r -> r.onSuccess { errorPanel.clear() }; onDone(r) }
    }

    protected fun <T> asyncTx(work: (Connection) -> T, onDone: (Result<T>) -> Unit) {
        val db = host.dbProvider()
        if (db == null) {
            onDone(Result.failure(IllegalStateException(t("sql.notConnected", entry.name))))
            return
        }
        activityBegin()
        executor.execute {
            val result = runCatching {
                val existing = txConn
                val c = if (existing != null && txDb === db && !existing.isClosed) existing else {
                    existing?.let { txDb?.release(it) }
                    db.openConnection().also { it.isReadOnly = entry.readOnly; it.autoCommit = false; txConn = it; txDb = db }
                }
                work(c)
            }
            SwingUtilities.invokeLater {
                activityEnd(result.isFailure)
                if (!disposed) onDone(result)
            }
        }
    }

    // ---------- собственное соединение вкладки (для данных таблицы) ----------

    private class OwnConn(val db: Db, val connection: Connection, val metadata: Metadata)

    private val ownExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "avianfire-editor-own").apply { isDaemon = true } }
    /** Меняется только в потоке [ownExecutor]; [ownOpen] для чтения из любого потока. */
    private var own: OwnConn? = null
    @Volatile private var ownOpen = false
    @Volatile private var ownLastUse = 0L
    /** На собственном соединении открыт курсор (данные таблицы читаются порциями): по простою оно не закрывается. */
    @Volatile protected var ownHeld = false
    private var ownPending = 0 // только в потоке интерфейса
    private val ownIdleTimer = javax.swing.Timer(30_000) {
        if (ownPending == 0 && !ownHeld && System.currentTimeMillis() - ownLastUse > OWN_IDLE_MS) ownExecutor.execute { closeOwn() }
        if (!ownOpen) (it.source as javax.swing.Timer).stop()
    }

    /**
     * Как [async], но на собственном соединении вкладки (автокоммит), а не на общем из пула: долгое чтение данных не задерживает другие
     * вкладки, а они его. Соединение открывается при первом вызове и закрывается через минуту простоя, при закрытии вкладки и в
     * «Переоткрыть соединения»; транзакции у него между вызовами нет (запись идёт через `atomically`).
     */
    protected fun <T> asyncOwn(work: (Metadata, Connection) -> T, onDone: (Result<T>) -> Unit) {
        val db = host.dbProvider()
        if (db == null) {
            onDone(Result.failure(IllegalStateException(t("sql.notConnected", entry.name))))
            return
        }
        pending++
        ownPending++
        startLoadingVeil()
        activityBegin()
        if (!ownIdleTimer.isRunning) ownIdleTimer.start()
        ownExecutor.execute {
            val result = runCatching {
                val o = ownConnection(db)
                try {
                    work(o.metadata, o.connection)
                } catch (e: Throwable) {
                    db.noteFailure(e)
                    if (runCatching { o.connection.isClosed || !o.connection.isValid(3) }.getOrDefault(true)) closeOwn()
                    throw e
                } finally {
                    ownLastUse = System.currentTimeMillis()
                }
            }
            SwingUtilities.invokeLater {
                activityEnd(result.isFailure)
                ownPending--
                if (--pending == 0) stopLoadingVeil()
                if (!disposed) onDone(result)
            }
        }
    }

    private fun ownConnection(db: Db): OwnConn {
        own?.let { if (it.db === db && !it.connection.isClosed) return it }
        closeOwn()
        val c = db.openConnection(TxKind.DATA)
        return try {
            c.isReadOnly = entry.readOnly
            OwnConn(db, c, db.engine.metadata(c)).also { own = it; ownOpen = true }
        } catch (e: Throwable) {
            db.release(c)
            throw e
        }
    }

    private fun closeOwn() {
        own?.let { it.db.release(it.connection) }
        own = null
        ownOpen = false
    }

    override fun reopenConnection(): EditorTab.Reopen {
        if (!ownOpen) return EditorTab.Reopen.NOTHING
        if (ownPending > 0 || ownHeld) return EditorTab.Reopen.SKIPPED
        ownExecutor.execute { closeOwn() }
        return EditorTab.Reopen.DONE
    }

    override fun connectionLost() {
        ownHeld = false
        ownExecutor.execute { closeOwn() }
    }

    protected val window: Component? get() = SwingUtilities.getWindowAncestor(this)

    /**
     * Действие пользователя в фоне (выполнить, компилировать, сохранить): в начале текст прежней ошибки стирается, а если действие
     * прошло без ошибки, панель закрывается; ошибку покажет вызывающий через [showError].
     */
    protected fun <T> userAsync(work: (Metadata, Connection) -> T, onDone: (Result<T>) -> Unit) = userAsync(TxKind.DATA, work, onDone)

    protected fun <T> userAsync(kind: TxKind, work: (Metadata, Connection) -> T, onDone: (Result<T>) -> Unit) {
        errorPanel.reset()
        async(kind, work) { r -> r.onSuccess { errorPanel.clear() }; onDone(r) }
    }

    protected fun showError(e: Throwable) {
        notices.error(t("notice.error"), always = false)
        errorView(e).let { (text, full) -> errorPanel.show(text, full) }
    }

    /** Проверяет режим «только чтение»; сообщает пользователю, если правка запрещена. */
    protected fun checkWritable(): Boolean {
        if (!entry.readOnly) return true
        JOptionPane.showMessageDialog(window, t("editor.readOnly", entry.name), t("common.error"), JOptionPane.WARNING_MESSAGE)
        return false
    }

    /**
     * Показывает скрипт для проверки и правки, затем выполняет его по одному оператору (каждый фиксируется сразу,
     * как в isql с AUTODDL). После успеха сообщает об изменении схемы и вызывает [onSuccess].
     */
    protected fun applyScript(title: String, script: String, onSuccess: () -> Unit = {}) {
        if (!checkWritable()) return
        val sql = ScriptDialog.edit(window, title, host.entry.ending.apply(script), EditorLinks(host.objectsProvider, host.openObject, host.version, host.dbProvider)) ?: return
        executeStatements(ScriptParser.parse(sql).map { it.text }, onSuccess)
    }

    protected fun executeStatements(raw: List<String>, onSuccess: () -> Unit = {}) {
        if (raw.isEmpty() || !checkWritable()) return
        // операторы пишутся в базу и в лог с переносом строк этой базы
        val statements = raw.map { host.entry.ending.apply(it) }
        userAsync(TxKind.SCRIPT, { _, c ->
            var done = 0
            try {
                for (st in statements) {
                    c.createStatement().use { it.execute(st) }
                    done++
                }
            } catch (e: Exception) {
                throw ScriptFailure(done, statements.getOrNull(done) ?: "", e)
            } finally {
                if (done > 0) SwingUtilities.invokeLater { host.ddlExecuted(statements.take(done)) }
            }
        }) { r ->
            r.onSuccess {
                notices.success(t("notice.done"), always = true)
                host.objectsChanged()
                onSuccess()
            }.onFailure {
                host.objectsChanged()
                showError(it)
            }
        }
    }

    abstract fun reload()

    override fun onRefresh() = refreshChecked()

    /** «Обновить»: сначала проверка, что объект ещё есть на сервере (иначе вкладка закрывается), потом [reload]. */
    fun refreshChecked() = ensureExists { reload() }

    /** Текст, который можно предложить открыть в редакторе скриптов, когда объект удалён (null: у вкладки своего текста нет). */
    protected open fun rescueText(): String? = null

    /**
     * Вызывает [then], если объект на сервере есть (или проверить нельзя). Если его удалили, пока вкладка была открыта, вкладка
     * закрывается, а объект убирается из дерева: правка и компиляция заново создали бы его, а пользователь мог забыть об удалении.
     * У вкладки с текстом ([rescueText]) спрашивают, открыть ли этот текст в редакторе скриптов.
     */
    protected fun ensureExists(then: () -> Unit) {
        val name = objectName
        if (name == null || name == "*" || isDebugger) return then()
        async({ m, _ -> m.objectExists(kind, name) }) { r ->
            val exists = r.getOrNull()
            if (exists != false) return@async then()
            val text = rescueText()?.takeIf { it.isNotBlank() }
            // вопрос задаётся до закрытия: у закрытой вкладки уже нет окна-владельца
            val rescue = if (text != null) JOptionPane.showConfirmDialog(window, t("object.gone.rescue", kind.single, name), t("object.gone.title"), JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE) == JOptionPane.YES_OPTION
            else { JOptionPane.showMessageDialog(window, t("object.gone.message", kind.single, name), t("object.gone.title"), JOptionPane.INFORMATION_MESSAGE); false }
            host.objectGone(kind, name)
            if (rescue && text != null) host.openScript(text)
        }
    }

    override fun hasPendingChanges() = false

    override fun dispose() {
        disposed = true
        veilDelay.stop()
        veilTimer.stop()
        executor.execute {
            txConn?.let { c -> txDb?.release(c) }
            txConn = null
        }
        executor.shutdown()
        ownIdleTimer.stop()
        ownExecutor.execute { closeOwn() }
        ownExecutor.shutdown()
    }

    private companion object {
        const val OWN_IDLE_MS = 60_000L
    }
}

class ScriptFailure(val executed: Int, val statement: String, cause: Throwable) : Exception(cause)

/** Скрывает значения паролей в тексте, который показывается пользователю. */
fun maskSecrets(text: String): String = text.replace(Regex("(?i)(password\\s+)'(?:[^']|'')*'"), "$1'***'")

fun errorMessage(e: Throwable): String {
    val root = (e as? ScriptFailure)?.cause ?: e
    val parts = ArrayList<String>()
    fun add(message: String?) {
        val m = message?.trim().orEmpty()
        // Сообщение Jaybird уже склеено из частей цепочки; часть, уже вошедшая в другое сообщение, не повторяется.
        if (m.isNotEmpty() && parts.none { it.contains(m) }) {
            parts.removeAll { m.contains(it) }
            parts += m
        }
    }
    var t: Throwable? = root
    while (t != null) {
        if (t is java.sql.SQLException && t.nextException != null) {
            // Цепочка нагляднее склеенной строки: код исключения, его имя, текст, место в процедуре.
            var next = t.nextException
            val chain = ArrayList<String>()
            while (next != null) { next.message?.let { chain += it.trim() }; next = next.nextException }
            chain.forEach { add(it) }
            Regex("\\[SQLState:[^\\]]*\\]").find(t.message.orEmpty())?.value?.let { add(it) }
        } else {
            add(t.message)
        }
        t = t.cause?.takeIf { it !== t }
    }
    val text = maskSecrets(parts.joinToString("\n"))
    return if (e is ScriptFailure) {
        t("editor.failedAt", e.executed, maskSecrets(e.statement).lineSequence().take(3).joinToString("\n").take(300)) + "\n\n" + text
    } else {
        text
    }
}

/**
 * Текст ошибки двумя видами: по частям (по строке на сообщение каждого вложенного исключения) и целиком (сообщение верхнего исключения).
 * Jaybird кладёт в верхнее сообщение весь текст цепочки, а вложенные исключения дают его по кусочкам; если куски целиком входят в верхнее
 * сообщение, по частям показываются они, иначе все сообщения без повторов. Второе значение null, когда вид один.
 */
fun errorParts(e: Throwable): Pair<String, String?> {
    val all = ArrayList<String>()
    var t: Throwable? = e
    while (t != null) {
        t.message?.trim()?.takeIf { it.isNotEmpty() }?.let { all += it }
        if (t is java.sql.SQLException) {
            var next = t.nextException
            while (next != null) { next.message?.trim()?.takeIf { it.isNotEmpty() }?.let { all += it }; next = next.nextException }
        }
        t = t.cause?.takeIf { it !== t }
    }
    val top = all.firstOrNull() ?: return "" to null
    val nested = LinkedHashSet(all.drop(1)).filter { it != top }
    // вложенных сообщений нет (в панель пришла уже склеенная строка Jaybird): исключение разбирается по формату
    if (nested.isEmpty()) splitException(top)?.let { return it.joinToString("\n") to top }
    if (nested.isNotEmpty() && nested.all { top.contains(it) }) return nested.filter { n -> nested.none { it != n && it.contains(n) } }.joinToString("\n") to top
    val distinct = ArrayList<String>()
    for (m in all) { if (distinct.any { it.contains(m) }) continue; distinct.removeAll { m.contains(it) }; distinct += m }
    return distinct.joinToString("\n") to null
}


private val exceptionFormat = Regex("""^(exception \d+); ([^;\n]+); (.*?); (At .*?)\s*(?:\[SQLState.*\])?$""", RegexOption.DOT_MATCHES_ALL)

/** `exception N; ИМЯ; текст; At procedure …` на строки: код, имя, текст, места; null, если сообщение другого вида. */
private fun splitException(message: String): List<String>? {
    val m = exceptionFormat.find(message.trim()) ?: return null
    return listOf(m.groupValues[1], m.groupValues[2], m.groupValues[3]) + m.groupValues[4].lines().map { it.trim() }.filter { it.isNotEmpty() }
}

/** Текст ошибки для панели: по частям и целиком (см. [errorParts]), с маскированием паролей и описанием упавшего оператора скрипта. */
fun errorView(e: Throwable): Pair<String, String?> {
    val root = (e as? ScriptFailure)?.cause ?: e
    val (parts, full) = errorParts(root)
    fun prefix(text: String) = if (e is ScriptFailure) t("editor.failedAt", e.executed, maskSecrets(e.statement).lineSequence().take(3).joinToString("\n").take(300)) + "\n\n" + text else text
    return prefix(maskSecrets(parts)) to full?.let { prefix(maskSecrets(it)) }
}

/** Откуда редакторам в диалогах брать объекты базы для подсветки и чем их открывать (двойной клик). */
class EditorLinks(val objects: () -> List<CategoryData>?, val open: (Kind, String) -> Unit, val version: () -> FbVersion = { FbVersion.LATEST }, val db: (() -> Db?)? = null)

/** Диалог «проверьте и выполните»: редактируемый SQL с подсветкой. */
object ScriptDialog {
    /** Возвращает итоговый текст или null, если пользователь отказался. */
    fun edit(owner: Component?, title: String, script: String, links: EditorLinks? = null): String? {
        val area = CodeEditor(18, 80, EditorContext.of(links)).apply {
            text = script
            caretPosition = 0
        }
        var result: String? = null
        val window = owner?.let { SwingUtilities.getWindowAncestor(it) ?: it as? java.awt.Window }
        val dialog = JDialog(Ui.modalOwner(window), title, java.awt.Dialog.ModalityType.APPLICATION_MODAL)
        val run = JButton(t("editor.execute")).apply { addActionListener { result = area.text; dialog.dispose() } }
        val cancel = JButton(t("common.cancel")).apply { addActionListener { dialog.dispose() } }
        val buttons = JPanel(FlowLayout(FlowLayout.RIGHT)).apply { add(run); add(cancel) }
        dialog.defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
        dialog.contentPane.layout = BorderLayout()
        dialog.contentPane.add(JLabel(t("editor.scriptHint")).apply { border = BorderFactory.createEmptyBorder(8, 8, 4, 8) }, BorderLayout.NORTH)
        dialog.contentPane.add(RTextScrollPane(area), BorderLayout.CENTER)
        dialog.contentPane.add(buttons, BorderLayout.SOUTH)
        dialog.rootPane.defaultButton = run
        dialog.size = Dimension(820, 520)
        dialog.setLocationRelativeTo(owner)
        dialog.isVisible = true
        return result
    }
}

/** Небольшие помощники для форм. */
object Forms {
    fun grid(vararg rows: Pair<String, JComponent>): JPanel = JPanel(GridBagLayout()).apply {
        rows.forEachIndexed { i, (label, field) ->
            add(JLabel(label), GridBagConstraints().apply { gridx = 0; gridy = i; anchor = GridBagConstraints.WEST; insets = Insets(3, 0, 3, 10) })
            add(field, GridBagConstraints().apply { gridx = 1; gridy = i; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; insets = Insets(3, 0, 3, 0) })
        }
    }

    fun confirm(owner: Component?, title: String, content: JComponent): Boolean =
        JOptionPane.showConfirmDialog(owner, content, title, JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION
}
