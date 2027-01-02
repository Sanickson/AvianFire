package avianfire

import com.formdev.flatlaf.FlatClientProperties
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Toolkit
import java.awt.event.KeyEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.util.IdentityHashMap
import java.util.function.BiConsumer
import javax.swing.BorderFactory
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JMenu
import javax.swing.JMenuBar
import javax.swing.JMenuItem
import javax.swing.JOptionPane
import javax.swing.JSplitPane
import javax.swing.JPanel
import javax.swing.JTabbedPane
import javax.swing.KeyStroke
import javax.swing.SwingWorker
import kotlin.system.exitProcess

private const val RENDER_TITLE = "avianfire.renderTitle"

/** Пока вкладка выполняется: её обычное название и время выполнения (в заголовке время заменяет название, в дереве открытых вкладок стоят оба). */
private const val RUN_BASE_TITLE = "avianfire.runBaseTitle"
private const val RUN_TIME = "avianfire.runTime"
private const val DB_AREA = "db"
private const val SERVER_AREA = "ssh"
private const val WELCOME_AREA = "welcome"

class MainWindow : JFrame("AvianFire"), ObjectActions {
    /** Когда в последний раз нажато сочетание закрытия вкладки: по нему пункт меню «Закрыть вкладку» отличает клавиши от щелчка по меню. */
    @Volatile private var closeKeyAt = 0L
    // вкладки сгруппированы по базам; tabs это панель вкладок показанной сейчас базы
    private val dbTabs = DbTabs { pane, index -> closeTab(pane, index) }
    private val lostReasons = HashMap<DbEntry, String>()
    private val lossLabel = javax.swing.JLabel()
    private val lossButton = javax.swing.JButton(t("loss.reconnect")).apply {
        isFocusable = false
        addActionListener { dbTabs.activeEntry?.let { explorer.reconnectEntry(it) } }
    }

    /** Базы, к которым идёт переподключение, и когда оно началось: вместо кнопки полоса показывает ожидание со счётчиком секунд. */
    private val reconnectStarted = HashMap<DbEntry, ConnectGuard.Stopwatch>()
    private val busyLabel = javax.swing.JLabel().apply { foreground = java.awt.Color(0x8C1D18) }
    private val lossEast = JPanel(java.awt.CardLayout()).apply {
        isOpaque = false
        add(lossButton, "button")
        add(JPanel(BorderLayout(10, 0)).apply {
            isOpaque = false
            add(busyLabel, BorderLayout.CENTER)
            add(javax.swing.JProgressBar().apply { isIndeterminate = true; preferredSize = java.awt.Dimension(110, 8) }, BorderLayout.EAST)
        }, "busy")
    }
    private val reconnectTimer = javax.swing.Timer(500) { updateLossBanner() }
    private val lossBanner = JPanel(BorderLayout(10, 0)).apply {
        background = java.awt.Color(0xFDECEA)
        border = javax.swing.BorderFactory.createCompoundBorder(
            javax.swing.BorderFactory.createMatteBorder(0, 0, 1, 0, java.awt.Color(0xF2B8B5)),
            javax.swing.BorderFactory.createEmptyBorder(5, 12, 5, 8),
        )
        lossLabel.foreground = java.awt.Color(0x8C1D18)
        add(lossLabel, BorderLayout.CENTER)
        add(lossEast, BorderLayout.EAST)
        isVisible = false
    }

    private val tabs: ProxyTabs get() = dbTabs.active

    // ---------- серверы SSH (терминал и файлы) ----------

    private val serverPanels = LinkedHashMap<String, ServerPanel>()
    private val serverCards = JPanel(java.awt.CardLayout())
    private val centralCards = JPanel(java.awt.CardLayout())

    /** Сервер SSH, чья область показана сейчас; `null`: показана область базы. */
    private var serverShown: String? = null

    private fun showDbArea() {
        serverShown = null
        updateCentral()
    }

    /** Держатель встроенного реестра («Подключения» без окна): показывается, пока не открыта ни одна база и ни один сервер SSH. */
    private val registryHolder = JPanel(BorderLayout())
    private var registryEmbedded = false

    /** Выбирает карточку центральной области: сервер SSH, экран приветствия (ничего не открыто) или область базы. */
    private fun updateCentral() {
        // закрылась последняя база, а сервер SSH открыт: показывается он, а не «Подключения»
        if (serverShown == null && dbTabs.activeEntry == null) dbTabs.lastServer()?.takeIf { it in serverPanels }?.let { return showServer(it) }
        val card = when {
            serverShown != null -> SERVER_AREA
            dbTabs.activeEntry == null -> WELCOME_AREA
            else -> DB_AREA
        }
        // реестр встраивается при переходе на экран «ничего не открыто» и освобождается при уходе с него (повторные вызовы его не перестраивают)
        if (card == WELCOME_AREA && !registryEmbedded) {
            registryEmbedded = true
            registryHolder.removeAll()
            registryHolder.add(explorer.inlineRegistry(), BorderLayout.CENTER)
            registryHolder.revalidate()
            (centralCards.layout as java.awt.CardLayout).show(centralCards, card)
            explorer.arrangeInlineRegistry()
        } else if (card != WELCOME_AREA && registryEmbedded) {
            registryEmbedded = false
            explorer.releaseInlineRegistry()
            registryHolder.removeAll()
        }
        (centralCards.layout as java.awt.CardLayout).show(centralCards, card)
        // пока реестр встроен в окно, верхняя строка (кнопки баз и кнопка подключений) не нужна
        val stripShown = card != WELCOME_AREA
        if (dbTabs.strip.isVisible != stripShown) { dbTabs.strip.isVisible = stripShown; contentPane.revalidate(); contentPane.repaint() }
        updateMenus()
    }

    private fun showServer(id: String) {
        val panel = serverPanels[id] ?: return
        serverShown = id
        (serverCards.layout as java.awt.CardLayout).show(serverCards, id)
        // updateCentral показывает область сервера и возвращает верхнюю строку, спрятанную на экране «Подключения» (ничего не открыто)
        updateCentral()
        dbTabs.selectServer(id)
        javax.swing.SwingUtilities.invokeLater { panel.requestFocusInWindow() }
    }

    /** Открывает рабочую область сервера SSH (терминал и файлы) в верхней строке окна; открытый сервер только выбирается. */
    fun openServer(server: Server, kind: SshKind = SshKind.TERMINAL) {
        if (serverPanels[server.id] == null) {
            val panel = ServerPanel(server)
            serverPanels[server.id] = panel
            serverCards.add(panel, server.id)
            panel.onLostChanged = { dbTabs.setServerLost(server.id, it) }
            dbTabs.addServer(server.id, server.name, server.color?.let { runCatching { java.awt.Color.decode(it) }.getOrNull() })
            panel.open(kind)
            panel.connect()
        } else serverPanels[server.id]?.open(kind)
        if (!isVisible) isVisible = true
        showServer(server.id)
    }

    /** Закрывает область сервера (спрашивает о несохранённых файлах); после неё показывается база или другой сервер. */
    private fun closeServer(id: String) {
        val panel = serverPanels[id] ?: return
        if (!panel.close()) return
        serverPanels.remove(id)
        serverCards.remove(panel)
        dbTabs.removeServer(id)
        if (serverShown == id) {
            // serverShown сбрасывает showDbArea: если обнулить его раньше, activate не переключит карточку на область базы
            val db = dbTabs.activeEntry
            val next = serverPanels.keys.firstOrNull()
            when {
                db != null -> { dbTabs.activate(db); showDbArea() }
                next != null -> showServer(next)
                else -> showDbArea()
            }
        }
    }

    private fun serverMenu(id: String): javax.swing.JPopupMenu {
        val panel = serverPanels[id]
        return javax.swing.JPopupMenu().apply {
            add(Ui.item(t("ssh.newTerminal")) { panel?.open(SshKind.TERMINAL); showServer(id) })
            add(Ui.item(t("ssh.newFiles")) { panel?.open(SshKind.FILES); showServer(id) })
            addSeparator()
            add(Ui.item(t("ssh.close")) { closeServer(id) })
        }
    }

    /** Сервер SSH, через который идёт туннель базы [entry]; `null`, если туннеля нет. Для пунктов «Терминал» и «Файлы» меню базы. */
    fun sshServerOf(entry: DbEntry): Server? = Servers.sshServerOf(entry)

    /** Где был фокус внутри каждой вкладки (по компоненту вкладки): после закрытия соседней он возвращается туда, а не на первый элемент. */
    private val lastFocus = java.util.WeakHashMap<java.awt.Component, java.lang.ref.WeakReference<java.awt.Component>>()

    // Меню: «Файл», «Инструменты», «Окно», «Справка» всегда; «Правка» и меню вкладки (SQL, Процедура, Таблица…) по выбранной вкладке.
    private val contextMenus = HashMap<String, JMenu>()
    private val fileMenuItems = HashMap<String, JMenuItem>()
    /** Пункты меню «Окно», которые работают только с открытой базой. */
    private val dbWindowItems = mutableListOf<javax.swing.JMenuItem>()
    private var fileMenu: JMenu? = null
    private var editMenu: JMenu? = null
    /** Пункты «Правки»: поиск (нужен любой текст) и правка (только редактируемый текст); меню показано всегда, доступность по вкладке. */
    private val editSearchItems = mutableListOf<JMenuItem>()
    private val editChangeItems = mutableListOf<JMenuItem>()
    /** Меню «Вкладка»: заголовок один, состав пунктов зависит от типа выбранной вкладки. */
    private val tabMenu = JMenu(t("menu.tabMenu"))
    private var tabMenuKey: String? = null
    private var windowMenuKey: String? = null
    private var toolsMenu: JMenu? = null
    private var windowMenu: JMenu? = null
    private var helpMenu: JMenu? = null

    /** Рабочая область: дерево объектов слева, вкладки справа; строка заголовков вкладок над или под ними (по настройке). */
    private val workspace = JPanel(BorderLayout())

    /** Уведомления окна без вкладки-источника (лог изменений, рабочий стол): всегда на виду, 5 с (docs/SPEC.md). */
    private val windowNotices = TabNotices(workspace, true, topInset = {
        // при вкладках сверху плашки ложатся под строку заголовков, а не поверх неё
        if (SettingsStore.current.placement.bottom) 0
        else dbTabs.tabStrip.let { javax.swing.SwingUtilities.convertPoint(it, 0, it.height, workspace).y.coerceAtLeast(0) }
    })
    private val backgroundBar = BackgroundBar { this }
    private var split: JSplitPane? = null
    private var loadingOverlay: LoadingOverlay? = null
    private var dividerLocation = 280
    private val editorCounters = IdentityHashMap<DbEntry, Int>()
    private val scriptCounters = IdentityHashMap<DbEntry, Int>()
    private val explorer = DbExplorer(this, ::addEditor, ::confirmDisconnect, this)

    fun removeVpns(vpns: List<VpnEntry>) = explorer.removeVpns(vpns)

    // рабочий стол: базы, у которых вкладки прошлого раза уже восстановлены (до этого сохранять нельзя: затрётся сохранённое)
    private val workspaceReady = java.util.Collections.newSetFromMap(IdentityHashMap<DbEntry, Boolean>())
    private val workspaceSaved = IdentityHashMap<DbEntry, WorkspaceDb>()

    init {
        java.awt.Toolkit.getDefaultToolkit().addAWTEventListener({ e ->
            val k = e as? java.awt.event.KeyEvent
            if (k != null && k.id == java.awt.event.KeyEvent.KEY_PRESSED && k.keyCode == Hotkeys.stroke(HotkeyAction.CLOSE_TAB).keyCode &&
                (k.isMetaDown || k.isControlDown)) closeKeyAt = System.currentTimeMillis()
        }, java.awt.AWTEvent.KEY_EVENT_MASK)
        AppIcon.install(this)
        defaultCloseOperation = DO_NOTHING_ON_CLOSE
        size = Dimension(1300, 840)
        setLocationRelativeTo(null)

        contentPane.layout = BorderLayout()
        contentPane.add(dbTabs.strip, BorderLayout.NORTH)
        contentPane.add(workspace, BorderLayout.CENTER)
        layoutWorkspace()
        var shownPlacement = SettingsStore.current.placement
        SettingsStore.addListener { javax.swing.SwingUtilities.invokeLater { if (SettingsStore.current.placement != shownPlacement) { shownPlacement = SettingsStore.current.placement; layoutWorkspace() } } }
        FileDrop.install(rootPane) { openSqlFiles(it) }
        jMenuBar = buildMenu()
        SettingsStore.addListener { javax.swing.SwingUtilities.invokeLater { jMenuBar = buildMenu() } }

        // Cmd+Q и завершение по сигналу не проходят через windowClosing; closeAll безопасно вызывать повторно.
        Runtime.getRuntime().addShutdownHook(Thread { explorer.closeAll(); Vpns.closeAll() })

        explorer.preferredEntry = { dbTabs.activeEntry }
        explorer.onHint = { windowNotices.warning(it, always = true) }
        explorer.onImportIbe = { importFromIbExpert() }
        // База-проект: объекты слева и вкладки справа переключаются вместе
        explorer.onLoadingChanged = { updateLoadingOverlay() }
        explorer.onEntryEdited = { dbTabs.updateAppearance(it) }
        explorer.onProjectChanged = { entry ->
            updateLoadingOverlay()
            if (entry != null) { dbTabs.paneFor(entry); dbTabs.activate(entry); updateCentral() }
            else javax.swing.SwingUtilities.invokeLater { updateCentral() }
        }
        dbTabs.onSelected = { explorer.showProject(it) }
        dbTabs.onContextChanged = { updateMenus(); updateLossBanner(); explorer.refreshOpenTabs() }
        explorer.openTabs = ::openTabsOf
        explorer.onTabSelect = { entry, c -> dbTabs.paneOrNull(entry)?.let { pane -> pane.indexOfComponent(c).takeIf { it >= 0 }?.let { pane.selectedIndex = it } } }
        explorer.onTabClose = { entry, c -> dbTabs.paneOrNull(entry)?.let { pane -> closeTab(pane, pane.indexOfComponent(c)) } }
        explorer.onTabMenu = { entry, c -> dbTabs.paneOrNull(entry)?.let { pane -> pane.indexOfComponent(c).takeIf { it >= 0 }?.let { tabMenu(pane, it, withClose = false) } } }
        explorer.onRegistryClosed = { nudgeMenuBar() }
        dbTabs.onOpenDatabases = { explorer.showDatabases() }
        dbTabs.menuFor = { explorer.menuFor(it) }
        dbTabs.tabMenuFor = { pane, index -> tabMenu(pane, index) }
        dbTabs.onCloseProject = {
            // крестик базы, нажатый из области сервера, оставляет на сервере, а не переключает на соседнюю базу
            val server = serverShown
            explorer.disconnectEntry(it)
            if (server != null && server in serverPanels) showServer(server)
        }
        dbTabs.onServerSelected = { showServer(it) }
        dbTabs.onServerClose = { closeServer(it) }
        dbTabs.serverMenuFor = { serverMenu(it) }
        dbTabs.onDbShown = {
            showDbArea()
            // при возврате на базу фокус встаёт туда, где он был во вкладке (или в её содержимое)
            javax.swing.SwingUtilities.invokeLater {
                val shown = tabs.selectedComponent
                if (shown != null) {
                    val saved = lastFocus[shown]?.get()
                    if (saved != null && saved.isShowing && saved.isFocusable) saved.requestFocusInWindow()
                    else (shown as? EditorTab)?.focusContent()
                }
            }
        }
        explorer.onOpenServer = { server, kind -> openServer(server, kind) }
        java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().addPropertyChangeListener("permanentFocusOwner") { e ->
            var c = e.newValue as? java.awt.Component
            while (c != null && c.parent !is ContentHost) c = c.parent
            if (c != null) lastFocus[c] = java.lang.ref.WeakReference(e.newValue as java.awt.Component)
        }

        // Рабочий стол сохраняется раз в несколько секунд, если что-то изменилось, и при выходе и отключении базы
        // пометка «есть незафиксированное» в заголовках не выбранных вкладок: состояние меняется во многих местах, поэтому опрос
        javax.swing.Timer(500) {
            editorTabs().forEach { ((it as? javax.swing.JComponent)?.getClientProperty(RENDER_TITLE) as? Runnable)?.run() }
        }.apply { isRepeats = true; start() }
        javax.swing.Timer(3000) { saveWorkspaces() }.apply { isRepeats = true; start() }
        if (java.awt.Desktop.isDesktopSupported() && java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.APP_QUIT_HANDLER)) {
            java.awt.Desktop.getDesktop().setQuitHandler { _, response ->
                val ask = {
                    if (!confirmExit()) response.cancelQuit()
                    else { saveWorkspaces(); hideAllWindows(); explorer.closeAll(); response.performQuit() }
                }
                if (javax.swing.SwingUtilities.isEventDispatchThread()) ask() else javax.swing.SwingUtilities.invokeLater(ask)
            }
        }

        if (java.awt.Desktop.isDesktopSupported() && java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.APP_ABOUT)) {
            java.awt.Desktop.getDesktop().setAboutHandler { showAbout() }
        }

        addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent) {
                if (!confirmExit()) return
                saveWorkspaces()
                hideAllWindows()
                explorer.closeAll()
                dispose()
                exitProcess(0)
            }
        })
    }

    /** Выход подтверждён: окна скрываются сразу, соединения закрываются уже за кадром (до нескольких секунд, если сервер не отвечает). */
    private fun hideAllWindows() = java.awt.Window.getWindows().forEach { it.isVisible = false }

    private fun updateLoadingOverlay() {
        loadingOverlay?.setLoading(explorer.projectEntry?.let { explorer.isTreeLoading(it) } == true)
    }

    private fun layoutWorkspace() {
        split?.let { dividerLocation = it.dividerLocation }
        workspace.removeAll()
        val place = SettingsStore.current.placement
        val side = if (place.bottom) BorderLayout.SOUTH else BorderLayout.NORTH
        val newSplit = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, JPanel(BorderLayout()).apply { border = javax.swing.BorderFactory.createEmptyBorder(4, 0, 0, 0); add(explorer) }, dbTabs).apply { dividerLocation = this@MainWindow.dividerLocation }
        split = newSplit
        // пока читается системная информация базы, рабочая область закрыта накладкой с крутилкой
        loadingOverlay?.setLoading(false)
        val overlay = LoadingOverlay({ explorer.projectEntry?.name }, { explorer.projectEntry?.let { RunStripe.accentFor(it) } }).also { loadingOverlay = it }
        val area = overlay.wrap(newSplit)
        updateLoadingOverlay()
        // строка вкладок на всю ширину окна: над или под деревом объектов и областью редактора
        // полоса «Связь потеряна» над строкой вкладок (при вкладках внизу она всё равно сверху)
        // вкладки снизу: небольшой зазор над строкой заголовков, чтобы она не сливалась с краем содержимого (как зазор под заголовками при вкладках сверху)
        dbTabs.tabStrip.border = null
        // индикатор фоновых задач в узкой полосе: внизу окна, а при вкладках снизу вместо зазора над строкой заголовков
        val tabsAndArea = JPanel(BorderLayout()).apply {
            add(if (place.bottom) JPanel(BorderLayout()).apply { add(backgroundBar, BorderLayout.NORTH); add(dbTabs.tabStrip, BorderLayout.CENTER) } else dbTabs.tabStrip, side)
            add(area, BorderLayout.CENTER)
        }
        // рабочая область базы и области серверов SSH лежат карточками одна на другой: показана область выбранной кнопки верхней строки
        val dbArea = JPanel(BorderLayout()).apply { add(lossBanner, BorderLayout.NORTH); add(tabsAndArea, BorderLayout.CENTER) }
        centralCards.removeAll()
        centralCards.add(dbArea, DB_AREA)
        centralCards.add(serverCards, SERVER_AREA)
        centralCards.add(registryHolder, WELCOME_AREA)
        updateCentral()
        workspace.add(centralCards, BorderLayout.CENTER)
        // без строки состояния содержимое упиралось бы в нижний край окна (на macOS ещё и в скруглённые углы): узкая серая полоса, как зазоры
        // под заголовками; при вкладках снизу такой зазор уже есть под ними
        if (!place.bottom) workspace.add(backgroundBar, BorderLayout.SOUTH)
        backgroundBar.background = javax.swing.UIManager.getColor("Panel.background")
        workspace.revalidate(); workspace.repaint()
    }

    /**
     * Подготовка к запуску: при первом запуске предлагает взять базы из IBExpert. Окно «Подключения» само не открывается: главное окно
     * показывается сразу с экраном приветствия (недавние базы и серверы, кнопка «Подключения»).
     */
    fun prepareStart() {
        // первый запуск: ни настроек, ни баз; предлагаем взять их из IBExpert (отказ запоминается, пункт остаётся в меню «Файл»)
        if (!SettingsStore.existedAtStart && explorer.allEntries().isEmpty()) {
            if (JOptionPane.showConfirmDialog(null, t("ibe.offer.message"), t("ibe.title.db"), JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE) == JOptionPane.YES_OPTION) importFromIbExpert(null)
            SettingsStore.saveCurrent()
        }
        updateCentral()
    }

    /** Окно, над которым открывать диалоги: то, что сейчас активно (например, «Базы данных»), иначе главное; окно главного окна, скрытое или заблокированное, оставило бы диалог позади. */
    private fun activeWindow(): java.awt.Window = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow ?: this

    private fun importFromIbExpert() = importFromIbExpert(activeWindow())

    /** Перенос реестра баз и клавиатурных шаблонов из User Database IBExpert ([IbeImportDialog]). */
    private fun importFromIbExpert(owner: java.awt.Window?) {
        val dialog = IbeImportDialog(owner, IbeImportDialog.Mode.DATABASES, explorer.allEntries(), emptyList())
        dialog.isVisible = true
        val selection = dialog.result ?: return
        if (selection.items.isNotEmpty()) explorer.addImported(selection.items)
    }

    // ---------- вкладки ----------

    private fun host(entry: DbEntry) = EditorHost(
        entry = entry,
        dbProvider = { explorer.dbOf(entry) },
        objectsProvider = { explorer.objectsOf(entry) },
        hint = { windowNotices.warning(it, always = true) },
        openObject = { kind, name -> open(entry, kind, name) },
        openSql = { text -> addEditor(entry, text?.let { generated(entry, it) }) },
        openScript = { text -> addEditor(entry, generated(entry, text), true) },
        openDebugger = { kind, name -> openDebugger(entry, kind, name) },
        newObject = { kind, table -> create(entry, kind, table) },
        dropObject = { kind, name -> drop(entry, kind, name) },
        objectsChanged = { explorer.refreshEntry(entry) },
        objectGone = { kind, name -> objectGone(entry, kind, name) },
        ddlExecuted = { statements -> ChangeLog.record(entry, statements, explorer.dbOf(entry))?.let { windowNotices.error(t("log.failed", it), always = true) } },
        openObjectAt = { kind, name, line, col -> openAt(entry, kind, name, line, col) },
        openConstraint = { table, constraint -> openConstraint(entry, table, constraint) },
        openUdfWizard = { openUdfWizard(entry) },
        saveEntry = { explorer.saveRegistry() },
    )

    /** Вкладка мастера отказа от UDF: одна на базу. */
    private fun openUdfWizard(entry: DbEntry) {
        val pane = dbTabs.paneOrNull(entry)
        val existing = pane?.let { p -> (0 until p.tabCount).map { p.getComponentAt(it) } }?.firstOrNull { it is UdfRetireWizardTab && it.entry === entry }
        if (existing != null) {
            dbTabs.activate(entry)
            pane.selectedComponent = existing
            return
        }
        addObjectTab(UdfRetireWizardTab(host(entry)), t("udf.wiz.title"))
    }

    /** Вкладка «Анализ планов»: одна на базу; при повторном открытии только переключается на неё (проверка заново кнопкой на вкладке). */
    private fun openPlanAnalysis(entry: DbEntry) {
        val pane = dbTabs.paneOrNull(entry)
        val existing = pane?.let { p -> (0 until p.tabCount).map { p.getComponentAt(it) } }?.firstOrNull { it is PlanAnalysisTab && it.entry === entry }
        if (existing != null) {
            dbTabs.activate(entry)
            pane.selectedComponent = existing
            return
        }
        addObjectTab(PlanAnalysisTab(host(entry)), t("tool.plans.tab"))
    }

    /** Тексты, которые приложение формирует само (DDL, выгрузка, скрипты сравнения), открываются в SQL-вкладке с переносом строк базы; текст самой вкладки при восстановлении не меняется. */
    private fun generated(entry: DbEntry, text: String) = entry.ending.apply(text)

    /** Текст последней закрытой вкладки запросов по базе: следующая новая вкладка запросов получает его сразу (случайно закрытый запрос не надо искать). */
    private val lastClosedQuery = HashMap<DbEntry, String>()

    private fun addEditor(entry: DbEntry, text: String?, script: Boolean = false, title: String? = null): SqlTab {
        val counters = if (script) scriptCounters else editorCounters
        val n = if (title != null) 0 else (counters[entry] ?: 0) + 1
        if (title == null) counters[entry] = n
        // база вкладки может смениться (перенос в другую открытую базу), поэтому всё берётся через tab.entry
        var self: SqlTab? = null
        val dbOf: () -> Db? = { self?.entry?.let { explorer.dbOf(it) } }
        val objectsOf: () -> List<CategoryData>? = { self?.entry?.let { explorer.objectsOf(it) } }
        val openObj: (Kind, String) -> Unit = { kind, name -> self?.entry?.let { open(it, kind, name) } }
        val committed: (List<String>) -> Unit = { statements ->
            self?.entry?.let { e ->
                // редактор скриптов лог не ведёт: скрипты это ручная работа с файлами, текст уже лежит в них
                if (!script) ChangeLog.record(e, statements, explorer.dbOf(e))?.let { windowNotices.error(t("log.failed", it), always = true) }
                explorer.refreshEntry(e)
            }
        }
        val databases: () -> List<DbEntry> = { explorer.connectedEntries() }
        val onMove: (DbEntry) -> Unit = { target -> self?.let { moveTab(it, target) } }
        val openScript: (String) -> Unit = { text -> self?.entry?.let { addEditor(it, generated(it, text), true) } }
        val openAt: (Kind, String, Int, Int) -> Unit = { kind, name, line, col -> self?.entry?.let { openAt(it, kind, name, line, col) } }
        val tab: SqlTab = if (script) ScriptTab(
            entry, dbOf, objectsOf, openObj, committed, databases, onMove, openScript,
            openFileHere = { self?.let { openFileInto(it) } },
            reopenConnections = { self?.entry?.let { reopenConnections(it) } },
            openObjectAt = openAt,
        ) else QueryTab(
            entry, dbOf, objectsOf, openObj, committed, databases, onMove, openScript,
            openBlockDebugger = { text -> self?.entry?.let { openBlockDebugger(it, text) } },
            openObjectAt = openAt,
        )
        self = tab
        tab.onFileSaved = { file ->
            dbTabs.paneOrNull(tab.entry)?.let { p -> p.indexOfComponent(tab).takeIf { it >= 0 }?.let { p.setTitleAt(it, file.name) } }
        }
        bindActivity(tab, tab.activity)
        FileDrop.install(tab.editor) { openSqlFiles(it) }
        if (text != null) { tab.editor.text = text; tab.editor.discardAllEdits(); tab.editor.caretPosition = 0 }
        else if (!script) lastClosedQuery.remove(entry)?.let { old ->
            // новая пустая вкладка запросов: возвращается текст закрытой (один раз; если эту вкладку закроют, текст запомнится снова)
            tab.editor.text = old
            tab.editor.discardAllEdits()
            tab.editor.caretPosition = old.length
        }
        val pane = dbTabs.paneFor(entry)
        pane.addTab(title ?: t(if (script) "tab.scriptTitle" else "tab.title", entry.name, n), Icons.action(if (script) "script" else "sql"), tab, null)
        dbTabs.activate(entry)
        pane.selectedComponent = tab
        if (explorer.projectEntry !== entry) explorer.showProject(entry)
        // фокус после того, как вкладка показана и меню закрылось (сразу фокус перехватывает дерево или заголовок вкладки)
        javax.swing.SwingUtilities.invokeLater { tab.editor.requestFocusInWindow() }
        return tab
    }

    /** Переносит вкладку запроса или скрипта в другую открытую базу. */
    private fun moveTab(tab: SqlTab, target: DbEntry) {
        if (target === tab.entry) return
        if (explorer.dbOf(target) == null) { windowNotices.warning(t("explorer.selectDb"), always = true); return }
        if (tab.hasOpenTransaction() && JOptionPane.showConfirmDialog(
                this, t("sql.move.rollback", target.name), t("sql.database"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE,
            ) != JOptionPane.OK_OPTION
        ) return
        val oldPane = dbTabs.paneOrNull(tab.entry)
        oldPane?.let { it.remove(tab) }
        tab.moveTo(target)
        val title = if (tab.fileName != null) tab.fileName!! else {
            val counters = if (tab.scriptMode) scriptCounters else editorCounters
            val n = (counters[target] ?: 0) + 1
            counters[target] = n
            t(if (tab.scriptMode) "tab.scriptTitle" else "tab.title", target.name, n)
        }
        val pane = dbTabs.paneFor(target)
        pane.addTab(title, Icons.action(if (tab.scriptMode) "script" else "sql"), tab, null)
        dbTabs.activate(target)
        pane.selectedComponent = tab
        dbTabs.refresh()
        if (explorer.projectEntry !== target) explorer.showProject(target)
    }

    /**
     * Заголовок вкладки по состоянию [activity]: пока выполнение идёт дольше порога, вместо значка вращение, вместо названия время;
     * по окончании на скрытой вкладке галочка или красная пометка до её показа. Вкладка ищется по месту каждый раз (её могут
     * перенести в другую базу).
     */
    private fun bindActivity(tab: EditorTab, activity: RunActivity) {
        var baseTitle: String? = null
        var baseIcon: javax.swing.Icon? = null
        var current = RunActivity.Badge.NONE
        var currentTime = ""
        var currentFrame = 0
        var iconBeforePending: javax.swing.Icon? = null
        // заголовок и значок по состоянию; подкраска фона только у невыбранной вкладки: она подсказывает, что в фоне что-то идёт
        fun render() {
            val p = dbTabs.paneOrNull(tab.entry)
            val i = p?.indexOfComponent(tab as java.awt.Component) ?: -1
            if (p == null || i < 0) return
            // пока вкладка выполняется, на месте значка только вращение, без крестика закрытия
            p.setCloseHiddenAt(i, current == RunActivity.Badge.RUNNING)
            val jc = tab as javax.swing.JComponent
            if (current == RunActivity.Badge.NONE) {
                jc.putClientProperty(RUN_BASE_TITLE, null); jc.putClientProperty(RUN_TIME, null)
                baseTitle?.let { p.setTitleAt(i, it) }
                baseIcon?.let { p.setIconAt(i, it) }
                baseTitle = null; baseIcon = null
                // не на виду и есть незафиксированное: оранжевая галочка вместо значка и бледная подкраска, пока не вернутся и не решат
                if (p.selectedComponent !== tab && tab.hasUncommitted()) {
                    if (iconBeforePending == null) iconBeforePending = p.getIconAt(i)
                    p.setIconAt(i, Icons.uncommittedMark())
                    p.strip.setBackgroundAt(i, tabTint(java.awt.Color(0xC25A00), 0.10))
                } else {
                    iconBeforePending?.let { p.setIconAt(i, it) }
                    iconBeforePending = null
                    p.strip.setBackgroundAt(i, null)
                }
                return
            }
            iconBeforePending = null
            if (baseTitle == null) { baseTitle = p.getTitleAt(i); baseIcon = p.getIconAt(i) }
            jc.putClientProperty(RUN_BASE_TITLE, baseTitle); jc.putClientProperty(RUN_TIME, currentTime)
            // время дополняется пробелами до ширины названия, чтобы вкладка не сужалась и соседние не сдвигались
            p.setTitleAt(i, padToWidth(currentTime, baseTitle ?: currentTime, p.strip.getFontMetrics(p.strip.font)))
            val accent = RunStripe.colorFor(tab.entry)
            val (icon, tint) = when (current) {
                RunActivity.Badge.RUNNING -> Icons.spinner(currentFrame, accent) to accent
                RunActivity.Badge.OK -> Icons.action("commit") to java.awt.Color(0x2E7D32)
                RunActivity.Badge.PAUSED -> Icons.pausedMark() to java.awt.Color(0x2E7D32)
                else -> Icons.failedMark() to java.awt.Color(0xD32F2F)
            }
            p.setIconAt(i, icon)
            p.strip.setBackgroundAt(i, if (p.selectedComponent === tab) null else tabTint(tint, 0.10))
        }
        activity.onChange = { badge, time, frame -> current = badge; currentTime = time; currentFrame = frame; render() }
        (tab as javax.swing.JComponent).putClientProperty(RENDER_TITLE, Runnable { render() })
        // переход на другую вкладку и обратно: подкраска появляется, когда вкладка уходит из виду, и пропадает, когда её открывают
        dbTabs.paneFor(tab.entry).addChangeListener { javax.swing.SwingUtilities.invokeLater { render() } }
    }

    /** Время для заголовка вкладки: по центру ширины обычного названия (пробелы слева и справа), вкладка не сужается. */
    private fun padToWidth(text: String, base: String, fm: java.awt.FontMetrics): String {
        val nbsp = '\u00A0'
        val unit = fm.charWidth(nbsp).coerceAtLeast(1)
        val missing = (fm.stringWidth(base) - fm.stringWidth(text)).coerceAtLeast(0)
        val side = nbsp.toString().repeat((missing / 2 + unit - 1) / unit)
        return "$side$text$side"
    }

    /** Бледный фон вкладки, по которому видны её границы: [color] с долей [share] поверх фона панели. */
    private fun tabTint(color: java.awt.Color, share: Double): java.awt.Color {
        val bg = javax.swing.UIManager.getColor("Panel.background") ?: java.awt.Color.WHITE
        fun mix(a: Int, b: Int) = (a * share + b * (1 - share)).toInt().coerceIn(0, 255)
        return java.awt.Color(mix(color.red, bg.red), mix(color.green, bg.green), mix(color.blue, bg.blue))
    }

    private fun addObjectTab(tab: ObjectTab, title: String) {
        bindActivity(tab, tab.activity)
        val pane = dbTabs.paneFor(tab.entry)
        // у вкладки отладки значок жука, чтобы её не путали с самим объектом
        pane.addTab(title, if (tab.isDebugger) Icons.action("debug") else tab.tabIcon ?: Icons.of(tab.kind), tab, null)
        dbTabs.activate(tab.entry)
        pane.selectedComponent = tab
        if (explorer.projectEntry !== tab.entry) explorer.showProject(tab.entry)
    }

    private fun editorTabs() = dbTabs.allTabs().mapNotNull { it as? EditorTab }

    private fun tabsOf(entry: DbEntry?) = editorTabs().filter { entry == null || it.entry === entry }

    /** Спрашивает подтверждение, если во вкладках базы [entry] (или любых, если null) есть несохранённые изменения. */
    /** Выход из приложения: незафиксированные правки, затем, если подключена хоть одна база, подтверждение выхода. */
    private fun confirmExit(): Boolean {
        if (!confirmClose(null)) return false
        if (!serverPanels.values.toList().all { it.confirmClose() }) return false
        val open = explorer.connectedEntries()
        if (open.isEmpty()) return true
        return JOptionPane.showConfirmDialog(
            this, t("exit.message", open.size), t("exit.title"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE,
        ) == JOptionPane.OK_OPTION
    }

    private fun confirmClose(entry: DbEntry?): Boolean {
        val pending = tabsOf(entry).filter { it.hasPendingChanges() }
        if (pending.isEmpty()) return true
        val ok = JOptionPane.showConfirmDialog(
            this, t("pending.message", pending.size), t("pending.title"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE,
        )
        return ok == JOptionPane.OK_OPTION
    }

    /** Перед отключением базы: подтверждение незафиксированных изменений и пропадающего текста SQL, который не сохранён в файл. */
    private fun confirmDisconnect(entry: DbEntry): Boolean {
        if (!confirmClose(entry)) return false
        val tabsOfDb = tabsOf(entry)
        // при включённом рабочем столе текст запросов и скриптов запоминается и не пропадёт
        val unsaved = if (SettingsStore.current.restoreWorkspace) 0 else tabsOfDb.filterIsInstance<SqlTab>().count { it.editor.text.isNotBlank() && it.fileName == null }
        if (unsaved == 0) return true
        return JOptionPane.showConfirmDialog(
            this, t("disconnect.closeTabs", entry.name, tabsOfDb.size, unsaved), t("menu.disconnect"),
            JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE,
        ) == JOptionPane.OK_OPTION
    }

    /**
     * Закрывает соединения вкладок запросов и скриптов и общее соединение базы (служебное соединение дерева остаётся): новые не помнят
     * кэша метаданных сервера, который мог устареть после DDL из другого соединения. Вкладки с незавершёнными изменениями не трогаются.
     */
    override fun reopenConnections(entry: DbEntry) {
        val db = explorer.dbOf(entry) ?: return
        val results = tabsOf(entry).map { it to it.reopenConnection() }
        db.resetPool()
        val done = results.count { it.second == EditorTab.Reopen.DONE }
        windowNotices.success(t("reopen.done", entry.name, done), always = true)
        val skipped = results.filter { it.second == EditorTab.Reopen.SKIPPED }.map { it.first }
        if (skipped.isEmpty()) return
        val pane = dbTabs.paneOrNull(entry)
        val names = skipped.map { tab ->
            val i = pane?.indexOfComponent(tab as? java.awt.Component) ?: -1
            if (i >= 0) pane!!.getTitleAt(i).removeSuffix(" *").trim() else "?"
        }
        JOptionPane.showMessageDialog(this, t("reopen.skipped", names.joinToString("\n") { "  • $it" }), t("menu.reopenConnections"), JOptionPane.INFORMATION_MESSAGE)
    }

    // ---------- потеря связи ----------

    /** Полоса «Связь с базой потеряна» над рабочей областью: показывается для выбранной базы. */
    private fun updateLossBanner() {
        val entry = dbTabs.activeEntry
        val reason = entry?.let { lostReasons[it] }
        lossBanner.isVisible = reason != null
        if (entry != null && reason != null) lossLabel.text = t("loss.banner", entry.name, reason)
        val since = entry?.let { reconnectStarted[it] }
        // время подъёма VPN в предел подключения не входит, поэтому и в счётчике его нет: пока он идёт, отсчёт свой
        val vpnSeconds = Vpns.connectingSeconds()
        if (since != null) busyLabel.text = if (vpnSeconds != null) t("vpn.state.connectingFor", vpnSeconds) else t("loss.reconnectingTimer", since.seconds(), ConnectGuard.seconds)
        (lossEast.layout as java.awt.CardLayout).show(lossEast, if (since != null) "busy" else "button")
        if (reconnectStarted.isEmpty()) reconnectTimer.stop() else if (!reconnectTimer.isRunning) reconnectTimer.start()
        lossBanner.revalidate(); lossBanner.repaint()
    }

    override fun lossChanged(entry: DbEntry, reason: String?) {
        if (reason == null) lostReasons.remove(entry) else lostReasons[entry] = reason
        dbTabs.setLost(entry, reason != null)
        updateLossBanner()
    }

    override fun reconnecting(entry: DbEntry, running: Boolean) {
        if (running) reconnectStarted[entry] = ConnectGuard.Stopwatch() else reconnectStarted.remove(entry)
        updateLossBanner()
    }

    /** Переподключились: вкладки забывают закрытые соединения и откатившиеся транзакции. */
    override fun reconnected(entry: DbEntry) {
        tabsOf(entry).forEach { it.connectionLost() }
    }

    /** База подключена: открываются вкладки, которые были открыты в прошлый раз. */
    override fun connected(entry: DbEntry) {
        nudgeMenuBar()
        val saved = if (SettingsStore.current.restoreWorkspace) WorkspaceStore.default.get(WorkspaceStore.key(entry)) else null
        if (saved == null || saved.tabs.isEmpty() || (dbTabs.paneOrNull(entry)?.tabCount ?: 0) > 0) {
            workspaceReady += entry
            return
        }
        try {
            restoreWorkspace(entry, saved)
        } catch (e: Exception) {
            windowNotices.warning(t("workspace.failed", e.message ?: e.toString()), always = true)
            workspaceReady += entry
        }
    }

    /** База отключена: вкладки, которые с ней работали (таблицы, процедуры, SQL-редакторы), закрываются. */
    override fun disconnected(entry: DbEntry) {
        lostReasons.remove(entry)
        updateLossBanner()
        saveWorkspace(entry)
        workspaceReady -= entry
        workspaceSaved.remove(entry)
        val pane = dbTabs.paneOrNull(entry) ?: return
        for (i in pane.tabCount - 1 downTo 0) {
            (pane.getComponentAt(i) as? EditorTab)?.dispose()
            pane.removeTabAt(i)
        }
        dbTabs.removeProject(entry)
    }

    // ---------- рабочий стол ----------

    private fun tabState(c: java.awt.Component): WorkspaceTab? = when (c) {
        is LazyTab -> c.state
        is DebugTab -> c.objectName?.let { WorkspaceTab("debug", kind = c.kind.name, name = it, breakpoints = c.breakpointList()) }
        is ObjectTab -> c.objectName?.let { WorkspaceTab("object", kind = c.kind.name, name = it, items = (c as? ObjectListTab)?.itemNames() ?: listOfNotNull((c as? SecurityTab)?.currentKey())) }
        is SqlTab -> {
            val byFile = c.filePath != null && !c.fileModified
            val text = c.editor.text
            if (!byFile && text.length > WorkspaceStore.MAX_TEXT) null
            else WorkspaceTab("sql", script = c.scriptMode, text = if (byFile) null else text, file = if (byFile) c.filePath else null, caret = c.editor.caretPosition, encoding = if (byFile) c.fileCharsetName else null)
        }
        else -> null
    }

    /** Открытые вкладки базы; вкладки без имени (новый ещё не созданный объект) и слишком большие тексты пропускаются. */
    private fun snapshot(entry: DbEntry): WorkspaceDb? {
        val pane = dbTabs.paneOrNull(entry) ?: return null
        val states = ArrayList<WorkspaceTab>()
        var selected = -1
        for (i in 0 until pane.tabCount) {
            val state = tabState(pane.getComponentAt(i)) ?: continue
            states += state
            if (i == pane.selectedIndex) selected = states.size - 1
        }
        return WorkspaceDb(states, selected)
    }

    private fun saveWorkspace(entry: DbEntry) {
        if (entry !in workspaceReady) return
        val snap = snapshot(entry) ?: return
        if (workspaceSaved[entry] == snap) return
        WorkspaceStore.default.put(WorkspaceStore.key(entry), snap)
        workspaceSaved[entry] = snap
    }

    private fun saveWorkspaces() = explorer.connectedEntries().forEach { runCatching { saveWorkspace(it) } }

    /**
     * Открывает вкладки прошлого раза по одной, каждую в своём такте обработки событий: окно остаётся живым, а загрузка вкладок
     * идёт через общие соединения пула базы по очереди. Объекты, которых в базе больше нет, и файлы, которых нет на диске,
     * пропускаются. Сохранять рабочий стол можно только после этого ([workspaceReady]): иначе недооткрытый набор затёр бы сохранённый.
     */
    private fun restoreWorkspace(entry: DbEntry, saved: WorkspaceDb) {
        val known = explorer.objectsOf(entry)
        fun exists(kind: Kind, name: String) = name == "*" || name == "MON\$" || known?.firstOrNull { it.kind == kind }?.names?.contains(name) == true
        val restored = arrayOfNulls<java.awt.Component>(saved.tabs.size)
        val missing = ArrayList<String>()

        fun finish() {
            val pane = dbTabs.paneOrNull(entry)
            fun live(c: java.awt.Component?) = (c as? LazyTab)?.replacement ?: c
            val target = live(restored.getOrNull(saved.selected)) ?: restored.filterNotNull().firstOrNull()?.let(::live)
            if (pane != null) hookLazy(pane)
            if (pane != null && target != null && pane.indexOfComponent(target) >= 0) pane.selectedComponent = target
            if (pane != null) loadSelectedLazy(pane)
            workspaceReady += entry
            if (missing.isNotEmpty()) windowNotices.warning(t("workspace.missing", missing.size, missing.distinct().joinToString(", ")), always = true)
        }

        fun step(i: Int) {
            if (explorer.dbOf(entry) == null) return // базу отключили, пока вкладки открывались
            if (i >= saved.tabs.size) return finish()
            val st = saved.tabs[i]
            restored[i] = runCatching {
                when (st.type) {
                    "object" -> {
                        val kind = Kind.values().firstOrNull { it.name == st.kind }
                        val name = st.name
                        if (kind != null && name != null && exists(kind, name)) addLazy(entry, st, objectTitle(kind, name), Icons.of(kind))
                        else { if (name != null && name != "*") missing += name; null }
                    }
                    "debug" -> {
                        val name = st.name
                        val debugKind = debugKindOf(st)
                        if (name != null && exists(debugKind, name)) addLazy(entry, st, t("debug.tabTitle", name), Icons.action("debug"))
                        else { if (name != null) missing += t("debug.tabTitle", name); null }
                    }
                    "sql" -> restoreSql(entry, st)
                    else -> null
                }
            }.getOrNull()
            javax.swing.SwingUtilities.invokeLater { step(i + 1) }
        }
        step(0)
    }

    private fun debugKindOf(st: WorkspaceTab) = when (st.kind) { Kind.INTERNAL_FUNCTIONS.name -> Kind.INTERNAL_FUNCTIONS; Kind.TRIGGERS.name -> Kind.TRIGGERS; else -> Kind.PROCEDURES }

    /** Вкладка объекта или отладки без содержимого: оно создаётся, когда вкладку выбирают ([materialize]). */
    private fun addLazy(entry: DbEntry, st: WorkspaceTab, title: String, icon: javax.swing.Icon?): java.awt.Component {
        val lazy = LazyTab(entry, st, title, icon)
        dbTabs.paneFor(entry).addTab(title, icon, lazy, null)
        dbTabs.activate(entry)
        if (explorer.projectEntry !== entry) explorer.showProject(entry)
        return lazy
    }

    private val lazyHooked = java.util.Collections.newSetFromMap(IdentityHashMap<ProxyTabs, Boolean>())

    /** Выбор вкладки-заглушки превращает её в настоящую вкладку. */
    private fun hookLazy(pane: ProxyTabs) {
        if (!lazyHooked.add(pane)) return
        pane.addChangeListener { loadSelectedLazy(pane) }
    }

    private fun loadSelectedLazy(pane: ProxyTabs) {
        val lazy = pane.selectedComponent as? LazyTab ?: return
        if (lazy.started) return
        // не в самом событии выбора: заглушка успевает показаться, а вкладки не меняются внутри обработки выбора
        javax.swing.SwingUtilities.invokeLater { materialize(pane, lazy) }
    }

    private fun materializeWhere(entry: DbEntry, match: (WorkspaceTab) -> Boolean) {
        val pane = dbTabs.paneOrNull(entry) ?: return
        val lazy = (0 until pane.tabCount).map { pane.getComponentAt(it) }.filterIsInstance<LazyTab>().firstOrNull { !it.started && match(it.state) } ?: return
        materialize(pane, lazy)
    }

    /** Создаёт настоящую вкладку на месте заглушки; если объекта уже нет, заглушка убирается. */
    private fun materialize(pane: ProxyTabs, lazy: LazyTab) {
        if (lazy.started) return
        lazy.started = true
        val index = pane.indexOfComponent(lazy)
        if (index < 0) return
        val entry = lazy.entry
        val st = lazy.state
        val real: ObjectTab? = try {
            when (st.type) {
                "debug" -> st.name?.let { name ->
                    DebugTab(host(entry), name, debugKindOf(st)).also { it.restoreBreakpoints(st.breakpoints) }
                }
                else -> Kind.values().firstOrNull { it.name == st.kind }?.let { kind ->
                    createTab(entry, kind, st.name)?.also { tab ->
                        (tab as? ObjectListTab)?.restore(st.items)
                        (tab as? SecurityTab)?.let { sec -> st.items.firstOrNull()?.let(Principal::fromKey)?.let(sec::show) }
                    }
                }
            }
        } catch (e: Exception) {
            windowNotices.warning(t("workspace.failed", e.message ?: e.toString()), always = true)
            null
        }
        val wasSelected = pane.selectedComponent === lazy
        if (real != null) {
            bindActivity(real, real.activity)
            pane.insertTab(lazy.title, lazy.icon, real, null, index)
            lazy.replacement = real
            pane.replaceInHistory(lazy, real)
        }
        // вставка перед заглушкой сдвигает выбор вместе с ней; убирается она сама
        pane.removeTabAt(pane.indexOfComponent(lazy))
        if (real != null && wasSelected) pane.selectedComponent = real
        dbTabs.refresh()
    }

    private fun restoreSql(entry: DbEntry, st: WorkspaceTab): java.awt.Component? {
        val file = st.file?.let { java.io.File(it) }
        if (file != null) {
            if (!file.exists()) return null
            addEditor(entry, null, true)
            val pane = dbTabs.paneFor(entry)
            val tab = pane.selectedComponent as? SqlTab ?: return null
            val remembered = st.encoding?.let { runCatching { java.nio.charset.Charset.forName(it) }.getOrNull() }
            if (!tab.openFile(file, remembered)) { closeTab(pane, pane.indexOfComponent(tab)); return null }
            pane.setTitleAt(pane.indexOfComponent(tab), file.name)
            tab.editor.caretPosition = st.caret.coerceIn(0, tab.editor.text.length)
            return tab
        }
        addEditor(entry, st.text ?: "", st.script)
        val tab = dbTabs.paneFor(entry).selectedComponent as? SqlTab ?: return null
        tab.editor.caretPosition = st.caret.coerceIn(0, tab.editor.text.length)
        return tab
    }

    // доступ для автоматических проверок рабочего стола
    internal fun entryForTest(name: String) = explorer.entryNamed(name)
    internal fun connectForTest(entry: DbEntry) = explorer.showProject(entry)
    internal fun isReadyForTest(entry: DbEntry) = entry in workspaceReady
    internal fun openForTest(entry: DbEntry, kind: Kind, name: String) = open(entry, kind, name)
    internal fun addSqlForTest(entry: DbEntry, text: String, script: Boolean) = addEditor(entry, text, script)
    internal fun openDebuggerForTest(entry: DbEntry, name: String) = openDebugger(entry, Kind.PROCEDURES, name)
    internal fun workspaceForTest(entry: DbEntry): WorkspaceDb? = snapshot(entry)
    internal fun saveWorkspacesForTest() = saveWorkspaces()
    internal fun lazyTabsForTest(entry: DbEntry): Int = dbTabs.paneOrNull(entry)?.let { p -> (0 until p.tabCount).count { p.getComponentAt(it) is LazyTab } } ?: 0
    internal fun selectTabForTest(entry: DbEntry, index: Int) { dbTabs.paneOrNull(entry)?.selectedIndex = index }
    internal fun closeConnectionsForTest() = explorer.closeAll()

    private fun closeTab(index: Int) = closeTab(tabs, index)

    /** Правый щелчок по вкладке: скопировать имя (у вкладки объекта имя объекта) и у файла скрипта полный путь. */
    /** Открытые вкладки базы для левой панели: порядок групп (запросы, скрипты, отладка, виды объектов), внутри группы порядок вкладок. */
    private fun openTabsOf(entry: DbEntry): List<OpenTab> {
        val pane = dbTabs.paneOrNull(entry) ?: return emptyList()
        val selected = pane.selectedComponent
        class Item(val order: Int, val tab: OpenTab)
        val items = (0 until pane.tabCount).map { i ->
            val c = pane.getComponentAt(i)
            val kind: Kind? = when (c) {
                is LazyTab -> if (c.state.type == "debug") null else Kind.values().firstOrNull { it.name == c.state.kind }
                is ObjectTab -> c.kind
                else -> null
            }
            val debug = (c is ObjectTab && c.isDebugger) || (c is LazyTab && c.state.type == "debug")
            val (order, key, title, icon) = when {
                c is SqlTab && !c.scriptMode -> listOf<Any?>(0, "queries", t("openTabs.queries"), Icons.action("sql"))
                c is SqlTab -> listOf<Any?>(1, "scripts", t("openTabs.scripts"), Icons.action("script"))
                debug -> listOf<Any?>(2, "debug", t("openTabs.debug"), Icons.action("run"))
                c is PlanAnalysisTab || c is UdfRetireWizardTab -> listOf<Any?>(3 + Kind.values().size, "other", t("openTabs.other"), Icons.action("settings"))
                kind != null -> listOf<Any?>(3 + kind.ordinal, kind.name, kind.title, Icons.of(kind))
                else -> listOf<Any?>(0, "queries", t("openTabs.queries"), Icons.action("sql"))
            }
            // у выполняющейся вкладки в заголовке только время: в дереве время стоит у значка, правее название
            val jc = c as? javax.swing.JComponent
            val base = jc?.getClientProperty(RUN_BASE_TITLE) as? String
            val time = (jc?.getClientProperty(RUN_TIME) as? String)?.trim().orEmpty()
            val shown = if (base != null && time.isNotEmpty()) "$time  $base" else pane.getTitleAt(i)
            Item(order as Int, OpenTab(shown, pane.getIconAt(i), key as String, title as String, icon as javax.swing.Icon?, c, c === selected))
        }
        return items.sortedBy { it.order }.map { it.tab }
    }

    private fun tabMenu(pane: ProxyTabs, index: Int, withClose: Boolean = true): javax.swing.JPopupMenu {
        val tab = pane.getComponentAt(index)
        val file = (tab as? SqlTab)?.fileName
        val objectName = (tab as? ObjectTab)?.objectName?.takeIf { it.isNotBlank() && it != "*" }
        val name = file ?: objectName ?: pane.getTitleAt(index).removeSuffix(" *").trim()
        return javax.swing.JPopupMenu().apply {
            add(Ui.item(t("tab.copyName")) { Ui.copyToClipboard(name) })
            (tab as? SqlTab)?.filePath?.let { path -> add(Ui.item(t("tab.copyPath")) { Ui.copyToClipboard(path) }) }
            if (!withClose) return@apply
            addSeparator()
            // подменю «Закрыть»: эта вкладка, все слева и справа от неё, все
            val all = (0 until pane.tabCount).map { pane.getComponentAt(it) }
            add(javax.swing.JMenu(t("menu.close")).apply {
                add(Ui.item(t("tab.close.this")) { closeTab(pane, index) })
                addSeparator()
                add(Ui.item(t("tab.close.left")) { closeTabs(pane, all.take(index)) }.apply { isEnabled = index > 0 })
                add(Ui.item(t("tab.close.right")) { closeTabs(pane, all.drop(index + 1)) }.apply { isEnabled = index < all.size - 1 })
                add(Ui.item(t("tab.close.others")) { closeTabs(pane, all.filter { it !== tab }) }.apply { isEnabled = all.size > 1 })
                addSeparator()
                add(Ui.item(t("tab.close.all")) { closeTabs(pane, all) })
            })
        }
    }

    /** Во вкладке идёт выполнение (запрос, запуск процедуры, загрузка). */
    private fun isRunning(tab: EditorTab?) = when (tab) {
        is SqlTab -> tab.activity.running
        is ObjectTab -> tab.activity.running
        else -> false
    }

    /**
     * Закрывает вкладку. Если в ней идёт выполнение: щелчок по меню спрашивает «Прервать и закрыть?», а закрытие клавишами
     * ([fromKeyboard]) только пишет причину в строку состояния (случайное нажатие не должно ничего прерывать).
     */
    private fun closeTab(pane: ProxyTabs, index: Int, fromKeyboard: Boolean = false, force: Boolean = false): Boolean {
        if (index < 0 || index >= pane.tabCount) return false
        val tab = pane.getComponentAt(index) as? EditorTab
        val wasSelected = index == pane.selectedIndex
        // после закрытия выбранной вкладки фокус уходит в содержимое той, что открылась вместо неё
        fun focusNext() {
            if (!wasSelected) return
            fun focus() {
                val shown = pane.selectedComponent ?: return
                val saved = lastFocus[shown]?.get()
                if (saved != null && saved.isShowing && saved.isFocusable) saved.requestFocusInWindow()
                else (shown as? EditorTab)?.focusContent()
            }
            focusLater { focus() }
            // удалённый компонент с фокусом заставляет Swing самому искать, кому его отдать, и это может случиться позже запроса:
            // если спустя мгновение фокус не внутри выбранной вкладки, просим ещё раз
            javax.swing.Timer(150) {
                val owner = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
                val shown = pane.selectedComponent
                val saved = shown?.let { lastFocus[it]?.get() }?.takeIf { it.isShowing && it.isFocusable }
                if (shown != null && (owner == null || (saved != null && owner !== saved) || !javax.swing.SwingUtilities.isDescendingFrom(owner, shown))) focus()
            }.apply { isRepeats = false; start() }
        }
        if (force) {
            // объект удалён: правки терять не жалко, вопросов нет
            if (isRunning(tab)) tab?.onStop()
            tab?.dispose()
            pane.removeTabAt(index)
            dbTabs.refresh()
            focusNext()
            return true
        }
        if (isRunning(tab)) {
            if (fromKeyboard) { windowNotices.warning(t("tab.closeRunning.status"), always = true); return false }
            if (JOptionPane.showConfirmDialog(this, t("tab.closeRunning.message"), t("tab.closeRunning.title"), JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE) != JOptionPane.YES_OPTION) return false
            tab?.onStop()
        }
        if (tab != null && tab.hasPendingChanges() && !confirmClose(tab.entry)) return false
        // текст запроса запоминается до закрытия вкладки: он вернётся в следующую новую вкладку запросов этой базы
        (tab as? SqlTab)?.takeIf { !it.scriptMode }?.let { q -> q.editor.text.takeIf { it.isNotBlank() }?.let { lastClosedQuery[q.entry] = it } }
        tab?.dispose()
        pane.removeTabAt(index)
        dbTabs.refresh()
        focusNext()
        return true
    }

    /** Закрывает вкладки [victims] по одной с обычными вопросами; отказ в одной из них останавливает остальные. */
    private fun closeTabs(pane: ProxyTabs, victims: List<java.awt.Component>) {
        for (c in victims) if (!closeTab(pane, pane.indexOfComponent(c))) return
    }

    private fun currentTab() = tabs.selectedComponent as? SqlTab

    /** Открывает файл скрипта в текущей вкладке, если она пустая, иначе в новой вкладке той же базы. */
    private fun openSqlFile() {
        // в редакторе скриптов файл открывается в этой же вкладке
        currentTab()?.takeIf { it.scriptMode }?.let { return openFileInto(it) }
        val (file, charset) = chooseSqlFile() ?: return
        openSqlFile(file, charset)
    }

    /**
     * Окно выбора файла скрипта со строкой «Кодировка» (по умолчанию автоопределение): выбранная кодировка применяется без вопросов.
     * Возвращает файл и кодировку (null: определить самому) или null при отмене.
     */
    private fun chooseSqlFile(): Pair<java.io.File, java.nio.charset.Charset?>? {
        val auto = t("file.autoDetect")
        val combo = javax.swing.JComboBox((listOf(auto) + FileEncoding.choices).toTypedArray()).apply { isEditable = true; selectedItem = auto }
        val chooser = FileChoosers.create("sql").apply { fileFilter = javax.swing.filechooser.FileNameExtensionFilter("SQL", "sql", "txt") }
        FileChoosers.addRow(chooser, t("file.charset") + ":", combo)
        val file = FileChoosers.open(this, "sql", chooser) ?: return null
        val name = (combo.selectedItem as? String)?.trim().orEmpty()
        if (name.isEmpty() || name == auto) return file to null
        val charset = runCatching { java.nio.charset.Charset.forName(name) }.getOrNull()
            ?: return run { JOptionPane.showMessageDialog(this, t("file.badCharset"), t("common.error"), JOptionPane.ERROR_MESSAGE); null }
        return file to charset
    }

    /**
     * Выбирает файл и открывает его в [tab] (редактор скриптов), чтобы не закрывать вкладку ради другого скрипта. Если в тексте есть
     * несохранённое, спрашивает: заменить его или открыть файл в новой вкладке.
     */
    private fun openFileInto(tab: SqlTab) {
        val (file, charset) = chooseSqlFile() ?: return
        if (tab.hasUnsavedText) {
            val here = t("file.replace.here")
            val answer = JOptionPane.showOptionDialog(
                this, t("file.replace.ask"), t("file.open"), JOptionPane.YES_NO_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE,
                null, arrayOf(here, t("file.replace.newTab"), t("common.cancel")), here,
            )
            when (answer) {
                0 -> {}
                1 -> return openSqlFile(file, charset)
                else -> return
            }
        }
        if (tab.openFile(file, charset, explicit = charset != null)) tabs.indexOfComponent(tab).takeIf { it >= 0 }?.let { tabs.setTitleAt(it, file.name) }
    }

    /** Файлы скриптов, брошенные на окно или в редактор: каждый открывается в редакторе скриптов выбранной базы. */
    private fun openSqlFiles(files: List<java.io.File>) {
        val sql = files.filter { it.isFile && it.extension.lowercase() in SQL_EXTENSIONS }
        if (sql.isEmpty()) return run { windowNotices.warning(t("file.dropIgnored"), always = true) }
        sql.forEach { openSqlFile(it) }
    }

    private fun openSqlFile(file: java.io.File, charset: java.nio.charset.Charset? = null) {
        val current = tabs.selectedComponent as? EditorTab
        val entry = current?.entry ?: explorer.selectedEntry() ?: return run { windowNotices.warning(t("explorer.selectDb"), always = true) }
        // Файл открывается в редакторе скриптов
        val sqlTab = (current as? SqlTab)?.takeIf { it.scriptMode && it.editor.text.isBlank() && it.fileName == null }
        val tab = sqlTab ?: run { addEditor(entry, null, true); tabs.selectedComponent as SqlTab }
        if (tab.openFile(file, charset, explicit = charset != null)) {
            tabs.setTitleAt(tabs.indexOfComponent(tab), file.name)
        } else if (sqlTab == null) {
            closeTab(tabs.indexOfComponent(tab))
        }
    }

    private fun withTab(action: (SqlTab) -> Unit) {
        currentTab()?.let(action) ?: run { windowNotices.warning(t("status.noEditor"), always = true) }
    }

    // ---------- ObjectActions ----------

    override fun open(entry: DbEntry, kind: Kind, name: String) {
        // триггер ограничения CHECK (`CHECK_157`) это не отдельный объект, а часть таблицы: в списке триггеров дерева его нет, открывается вкладка «Ограничения» его таблицы
        val db = if (kind == Kind.TRIGGERS) explorer.dbOf(entry) else null
        val listed = explorer.objectsOf(entry)?.firstOrNull { it.kind == Kind.TRIGGERS }?.names
        if (db != null && listed != null && name !in listed) {
            Thread({
                val owner = runCatching { db.pooled(entry.readOnly) { m, _ -> m.checkTriggerOwner(name) } }.getOrNull()
                javax.swing.SwingUtilities.invokeLater { if (owner != null) openConstraint(entry, owner.first, owner.second) else openDirect(entry, kind, name) }
            }, "avianfire-check-trigger").apply { isDaemon = true }.start()
            return
        }
        openDirect(entry, kind, name)
    }

    private fun openDirect(entry: DbEntry, kind: Kind, name: String) {
        // у генераторов, исключений и UDF одна вкладка-список на базу: объект добавляется в неё и выбирается
        val security = kind == Kind.USERS || kind == Kind.ROLES
        val tabName = if (kind in ObjectKinds.listed || security) "*" else name
        // системные таблицы открываются тем же редактором таблицы (вид TABLES), монитор — своя вкладка
        val tabKind = when { kind == Kind.ROLES -> Kind.USERS; kind == Kind.SYSTEM_TABLES && name != "MON\$" -> Kind.TABLES; else -> kind }
        // такая вкладка могла быть восстановлена заглушкой: сначала она превращается в настоящую
        materializeWhere(entry) { it.type == "object" && it.kind == tabKind.name && it.name == tabName }
        val pane = dbTabs.paneOrNull(entry)
        val existing = pane?.let { p -> (0 until p.tabCount).map { p.getComponentAt(it) } }
            ?.firstOrNull { it is ObjectTab && !it.isDebugger && it.entry === entry && it.kind == tabKind && it.objectName == tabName }
        if (existing != null) {
            dbTabs.activate(entry)
            pane.selectedComponent = existing
            if (name != "*") (existing as? ObjectListTab)?.show(name)
            if (name != "*" && security) (existing as? SecurityTab)?.show(Principal(name, if (kind == Kind.ROLES) PrincipalType.ROLE else PrincipalType.USER))
            (existing as? EditorTab)?.focusContent()
            return
        }
        val tab = createTab(entry, kind, name)
        if (tab == null) {
            windowNotices.warning(t("editor.unsupported", kind.title), always = true)
            return
        }
        addObjectTab(tab, objectTitle(kind, name))
        // фокус в содержимое: иначе остаётся в дереве, хотя курсор мигает в редакторе
        (tab as? EditorTab)?.focusContent()
    }

    /**
     * Добавляет вкладку объекта, не выбирая её: пока вкладку не откроют, это заглушка ([LazyTab]). Объекты, которые открываются
     * общей вкладкой-списком (генераторы, исключения, UDF, пользователи) и монитор открываются как обычно. Уже открытый объект не трогается.
     */
    override fun openInBackground(entry: DbEntry, kind: Kind, name: String) {
        val tabKind = if (kind == Kind.SYSTEM_TABLES && name != "MON\$") Kind.TABLES else kind
        if (kind in ObjectKinds.listed || kind == Kind.USERS || kind == Kind.ROLES || (kind == Kind.SYSTEM_TABLES && name == "MON\$")) return open(entry, kind, name)
        val pane = dbTabs.paneOrNull(entry)
        val exists = pane != null && (0 until pane.tabCount).map { pane.getComponentAt(it) }.any {
            (it is ObjectTab && !it.isDebugger && it.entry === entry && it.kind == tabKind && it.objectName == name) ||
                (it is LazyTab && it.state.type == "object" && it.state.kind == tabKind.name && it.state.name == name)
        }
        if (exists) return
        val lazy = LazyTab(entry, WorkspaceTab("object", tabKind.name, name), objectTitle(kind, name), Icons.of(kind))
        val target = dbTabs.paneFor(entry)
        hookLazy(target)
        target.addTab(lazy.title, lazy.icon, lazy, null)
    }

    /** Открывает таблицу на вкладке «Ограничения» и выбирает в ней [constraint]. */
    private fun openConstraint(entry: DbEntry, table: String, constraint: String) {
        openDirect(entry, Kind.TABLES, table)
        val pane = dbTabs.paneOrNull(entry) ?: return
        (0 until pane.tabCount).map { pane.getComponentAt(it) }
            .firstOrNull { it is TableEditorTab && it.entry === entry && it.kind == Kind.TABLES && it.objectName == table }
            ?.let { (it as TableEditorTab).showConstraint(constraint) }
    }

    /** Открывает процедуру, функцию или триггер и ставит курсор на строку и колонку ошибки (отсчёт от начала оператора `CREATE`). */
    private fun openAt(entry: DbEntry, kind: Kind, name: String, line: Int, col: Int) {
        open(entry, kind, name)
        val pane = dbTabs.paneOrNull(entry) ?: return
        val tab = (0 until pane.tabCount).map { pane.getComponentAt(it) }
            .firstOrNull { it is RoutineEditorTab && !it.isDebugger && it.entry === entry && it.kind == kind && it.objectName == name } as? RoutineEditorTab
        tab?.goTo(line, col)
    }

    private fun objectTitle(kind: Kind, name: String) =
        when { kind == Kind.SYSTEM_TABLES && name == "MON$" -> t("tool.monitor"); kind in ObjectKinds.listed -> kind.title; kind == Kind.USERS || kind == Kind.ROLES -> t("tool.users"); else -> name }

    private val blockCounters = IdentityHashMap<DbEntry, Int>()

    /** Вкладка отладки `EXECUTE BLOCK` из редактора запросов; каждый запуск открывает новую вкладку. */
    private fun openBlockDebugger(entry: DbEntry, text: String) {
        val block = try { avianfire.debug.ExecuteBlockParser.parse(text) } catch (e: avianfire.debug.PsqlParseException) { null } ?: return
        val n = (blockCounters[entry] ?: 0) + 1
        blockCounters[entry] = n
        addObjectTab(DebugTab(host(entry), "EXECUTE BLOCK", Kind.PROCEDURES, block), t("debug.blockTab", n))
    }

    /** Вкладка отладки процедуры или функции; если уже открыта, переключает на неё. */
    private fun openDebugger(entry: DbEntry, kind: Kind, name: String) {
        materializeWhere(entry) { it.type == "debug" && it.kind == kind.name && it.name == name }
        val pane = dbTabs.paneOrNull(entry)
        val existing = pane?.let { p -> (0 until p.tabCount).map { p.getComponentAt(it) } }
            ?.firstOrNull { it is DebugTab && it.entry === entry && it.kind == kind && it.objectName == name }
        if (existing != null) {
            dbTabs.activate(entry)
            pane.selectedComponent = existing
            return
        }
        addObjectTab(DebugTab(host(entry), name, kind), t("debug.tabTitle", name))
    }

    private fun createTab(entry: DbEntry, kind: Kind, name: String?): ObjectTab? {
        val h = host(entry)
        return when (kind) {
            Kind.TABLES -> name?.let { TableEditorTab(h, it, false) }
            Kind.VIEWS -> name?.let { TableEditorTab(h, it, true) }
            Kind.PROCEDURES, Kind.INTERNAL_FUNCTIONS, Kind.TRIGGERS -> RoutineEditorTab(h, kind, name)
            Kind.DOMAINS -> name?.let { DomainEditorTab(h, it) }
            Kind.EXCEPTIONS -> ExceptionListTab(h, name?.takeIf { it != "*" })
            Kind.FUNCTIONS -> UdfListTab(h, name?.takeIf { it != "*" })
            Kind.INDEXES -> name?.let { IndexEditorTab(h, it) }
            Kind.PACKAGES -> name?.let { PackageEditorTab(h, it) }
            Kind.SYSTEM_TABLES -> if (name == "MON\$") MonitorTab(h) else name?.let { TableEditorTab(h, it, false) }
            Kind.GENERATORS -> GeneratorListTab(h, name?.takeIf { it != "*" })
            Kind.USERS, Kind.ROLES -> SecurityTab(h, name?.takeIf { it != "*" }?.let { Principal(it, if (kind == Kind.ROLES) PrincipalType.ROLE else PrincipalType.USER) })
        }
    }

    override fun create(entry: DbEntry, kind: Kind) = create(entry, kind, null)

    override fun tool(entry: DbEntry, tool: DbTool) = runTool(entry, tool)

    override fun bulk(entry: DbEntry, kind: Kind, action: BulkAction) {
        val db = explorer.dbOf(entry) ?: return
        val names = explorer.objectsOf(entry)?.firstOrNull { it.kind == kind }?.names.orEmpty()
        if (names.isEmpty()) return windowNotices.warning(t("bulk.empty"), always = true)
        if (action == BulkAction.RECOMPILE) {
            if (entry.readOnly) return windowNotices.warning(t("bulk.readOnly"), always = true)
            val ok = JOptionPane.showConfirmDialog(this, t("bulk.recompile.confirm", names.size, kind.title), t(action.key), JOptionPane.OK_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE)
            if (ok == JOptionPane.OK_OPTION) RecompileDialog.show(this, entry, db, kind, names) { k, n -> open(entry, k, n) }
            return
        }
        // вкладка скрипта открывается сразу и показывает ход работы (полоска и пометка в заголовке), текст появляется, когда скрипт построен
        val tab = addEditor(entry, null, true, "${t(action.key)}: ${kind.title}")
        tab.loading(true)
        BackgroundTasks.run(t(action.key), entry.name, { BulkRoutines.script(db, entry.readOnly, kind, names, action) }, BackgroundTasks.Kind.ACTION) { r ->
            tab.loading(false)
            r.onSuccess { plan ->
                if (plan.count == 0) { windowNotices.warning(t("bulk.nothing"), always = true); tab.setGeneratedText("-- ${t("bulk.nothing")}\n") }
                else tab.setGeneratedText(generated(entry, "-- ${t(action.key)}: ${kind.title}, ${plan.count}\n\n" + plan.script))
            }.onFailure { windowNotices.error(it.message ?: it.toString(), always = true); tab.setGeneratedText("-- ${it.message ?: it}\n") }
        }
    }

    /** База, с которой работают инструменты из общего меню: открытая слева, иначе база активной вкладки. */
    private fun currentEntry(): DbEntry? = explorer.projectEntry ?: dbTabs.activeEntry

    /**
     * Запуск инструмента. Окна с выбором базы (выгрузка, сравнение, статистика, копия, восстановление) открываются и без базы:
     * [entry] подставляется в них, если есть. Инструментам во вкладках (мониторинг, пользователи, генераторы) база нужна подключённой:
     * без неё она выбирается из реестра.
     */
    private fun runTool(entry: DbEntry?, tool: DbTool) {
        if (entry != null && tool.unsupportedOnLegacy() && legacyServer(entry)) {
            JOptionPane.showMessageDialog(this, t("tool.legacy", t(tool.key)), t(tool.key), JOptionPane.WARNING_MESSAGE)
            return
        }
        when (tool) {
            DbTool.EXTRACT -> extract(entry)
            DbTool.COMPARE -> compare(entry)
            DbTool.STATS, DbTool.BACKUP, DbTool.RESTORE ->
                ServiceDialog(
                    this, entry, explorer::passwordOrAsk, tool, { explorer.connectedEntries().map { it.path } }, { explorer.connectedEntries().toSet() }, explorer::pickDatabase, ::legacyServer,
                ).isVisible = true
            DbTool.MONITOR, DbTool.USERS, DbTool.PLANS -> {
                val target = entry ?: explorer.pickDatabase(this, null) ?: return
                if (explorer.dbOf(target) == null) return explorer.connectThen(target) { openTabTool(target, tool) }
                openTabTool(target, tool)
            }
        }
    }

    private fun legacyServer(entry: DbEntry) = isLegacyServer(entry, explorer.dbOf(entry)?.version)

    private fun openTabTool(entry: DbEntry, tool: DbTool) {
        when (tool) {
            DbTool.MONITOR -> open(entry, Kind.SYSTEM_TABLES, "MON$")
            DbTool.USERS -> open(entry, Kind.USERS, "*")
            DbTool.PLANS -> openPlanAnalysis(entry)
            else -> {}
        }
    }

    private fun extract(initial: DbEntry?) {
        val request = ExtractDialog.ask(this, initial, { explorer.connectedEntries().toSet() }, explorer::pickDatabase) ?: return
        val entry = request.entry
        val password = if (explorer.dbOf(entry) == null) explorer.passwordOrAsk(entry) ?: return else null
        object : SwingWorker<String, String>() {
            override fun doInBackground(): String =
                BackgroundTasks.track(BackgroundTasks.Kind.ACTION, t("bg.extract"), entry.name) { runCatching { extractText() } }.getOrThrow()

            private fun extractText(): String {
                val existing = explorer.dbOf(entry)
                val db = existing ?: Db(entry.profile(password!!), entry.name)
                try {
                    val data = (if (existing != null) explorer.objectsOf(entry) else null) ?: db.objects()
                    val c = db.openConnection(TxKind.NONE)
                    try {
                        return entry.ending.apply(Extractor.generate(db.engine.metadata(c), data, request.options, entry.name) { publish(it) })
                    } finally {
                        db.release(c)
                    }
                } finally {
                    if (existing == null) runCatching { db.close() }
                }
            }

            override fun done() {
                val text = try { get() } catch (e: Exception) {
                    JOptionPane.showMessageDialog(this@MainWindow, errorMessage(e.cause ?: e), t("common.error"), JOptionPane.ERROR_MESSAGE)
                    return
                }
                when {
                    request.toFile || text.length > 3_000_000 -> saveScript(entry, text)
                    explorer.dbOf(entry) != null -> addEditor(entry, text, true)
                    // редактору скриптов нужна подключённая база
                    else -> explorer.connectThen(entry) { addEditor(entry, text, true) }
                }
            }
        }.execute()
    }

    private fun saveScript(entry: DbEntry, text: String) {
        val chooser = FileChoosers.create("sql").apply { selectedFile = java.io.File(currentDirectory, "${entry.name.replace(Regex("[^A-Za-z0-9_.-]"), "_")}-metadata.sql") }
        if (FileChoosers.save(this, "sql", chooser) == null) return
        val file = chooser.selectedFile
        if (file.exists() && JOptionPane.showConfirmDialog(this, t("data.overwrite", file.name), t("extract.toFile"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
        try {
            val charset = java.nio.charset.Charset.forName(entry.logCharset)
            val lost = FileEncoding.unmappable(text, charset)
            if (lost.isNotEmpty() && JOptionPane.showConfirmDialog(this, t("file.unmappable", charset.name(), lost.take(10).joinToString(" ")), t("file.save"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
            file.writeBytes(text.replace("\r\n", "\n").replace("\n", "\r\n").toByteArray(charset))
            windowNotices.success(t("data.exported", file.name), always = true)
        } catch (e: Exception) {
            JOptionPane.showMessageDialog(this, e.message ?: e.toString(), t("common.error"), JOptionPane.ERROR_MESSAGE)
        }
    }

    private fun compare(entry: DbEntry?) {
        // из окна «Базы данных» (оно модальное) окна сравнения должны принадлежать ему, иначе они будут заблокированы
        val owner: java.awt.Window = java.awt.Window.getWindows().firstOrNull { it is javax.swing.JDialog && it.isModal && it.isShowing } ?: this
        val request = CompareDialog.show(owner, explorer.connectedEntries().toSet(), entry, explorer::pickDatabase) ?: return
        val host = CompareHost(
            owner = owner, dbOf = explorer::dbOf, objectsOf = explorer::objectsOf, password = explorer::passwordOrAsk,
            openScript = { e, text -> explorer.connectThen(e) { explorer.showProject(e); isVisible = true; addEditor(e, generated(e, text), true) } },
        )
        CompareRunner.start(host, request)
    }

    private fun create(entry: DbEntry, kind: Kind, table: String?) {
        if (kind == Kind.PROCEDURES || kind == Kind.INTERNAL_FUNCTIONS || kind == Kind.TRIGGERS) {
            val tab = RoutineEditorTab(host(entry), kind, null, table)
            tab.onNamed = { name ->
                dbTabs.paneOrNull(entry)?.let { p -> p.indexOfComponent(tab).takeIf { it >= 0 }?.let { p.setTitleAt(it, name) } }
            }
            addObjectTab(tab, t("routine.new"))
            return
        }
        if (kind == Kind.DOMAINS) return createDomain(entry)
        if (kind == Kind.FUNCTIONS) return createUdf(entry)
        if (kind == Kind.USERS || kind == Kind.ROLES) {
            open(entry, Kind.USERS, "*")
            (dbTabs.paneOrNull(entry)?.selectedComponent as? SecurityTab)?.let { if (kind == Kind.USERS) it.createUser() else it.createRole() }
            return
        }
        if (kind == Kind.TABLES) return createTable(entry)
        val template = Templates.newObject(kind, table) ?: return run { windowNotices.warning(t("editor.unsupported", kind.title), always = true) }
        runScript(entry, t("menu.create", kind.title), template) { statements ->
            Templates.createdName(kind, statements)?.let { open(entry, kind, it) }
        }
    }

    private fun createDomain(entry: DbEntry) = withFieldData(entry) { data ->
        val script = DomainDialog.show(this, data.charsets, data.collations, entry.editMode == EditMode.LAZY, linksFor(entry), data.version) ?: return@withFieldData
        executeScript(entry, script) { statements ->
            Templates.createdName(Kind.DOMAINS, statements)?.let { open(entry, Kind.DOMAINS, it) }
        }
    }

    private fun createUdf(entry: DbEntry) {
        if (checkWritable(entry)) return
        val script = UdfDialog.show(this, entry.editMode == EditMode.LAZY, linksFor(entry)) ?: return
        executeScript(entry, script) { statements ->
            Templates.createdName(Kind.FUNCTIONS, statements)?.let { open(entry, Kind.FUNCTIONS, it) }
        }
    }

    private fun createTable(entry: DbEntry) = withFieldData(entry) { data ->
        val form = TableCreateForm(data, entry.tableTemplate, entry.nameTemplates) { entry.tableTemplate = it; explorer.saveRegistry() }
        val script = CreateDialog.show(this, t("menu.create", Kind.TABLES.title), form.component, entry.editMode == EditMode.LAZY, java.awt.Dimension(1180, 640), form.nameField, linksFor(entry)) { form.script() } ?: return@withFieldData
        executeScript(entry, script) { statements ->
            Templates.createdName(Kind.TABLES, statements)?.let { open(entry, Kind.TABLES, it) }
        }
    }

    /** Читает домены, кодировки и сортировки базы (для форм создания объектов) и вызывает [then] в потоке окна. */
    private fun withFieldData(entry: DbEntry, then: (FieldDialogData) -> Unit) {
        if (checkWritable(entry)) return
        val db = explorer.dbOf(entry) ?: return run { windowNotices.warning(t("sql.notConnected", entry.name), always = true) }
        db.typeData?.let { return then(it) }
        object : SwingWorker<FieldDialogData, Unit>() {
            override fun doInBackground(): FieldDialogData {
                val c = db.openConnection(TxKind.NONE)
                try {
                    val m = db.engine.metadata(c)
                    return FieldDialogData(m.allDomains(), m.charsetNames(), m.collationsByCharset(), m.serverVersion)
                } finally {
                    db.release(c)
                }
            }

            override fun done() {
                val data = runCatching { get() }.getOrElse {
                    JOptionPane.showMessageDialog(this@MainWindow, errorMessage(it.cause ?: it), t("common.error"), JOptionPane.ERROR_MESSAGE)
                    return
                }
                db.typeData = data
                then(data)
            }
        }.execute()
    }

    override fun drop(entry: DbEntry, kind: Kind, name: String) {
        runScript(entry, t("menu.dropObject"), Ddl.drop(kind, name)) { objectGone(entry, kind, name) }
    }

    /** Объекта больше нет в базе (удалён отсюда или другим пользователем): из дерева он убирается, вкладки закрываются без вопросов. */
    private fun objectGone(entry: DbEntry, kind: Kind, name: String) {
        explorer.forget(entry, kind, name)
        run {
            dbTabs.paneOrNull(entry)?.let { p ->
                (0 until p.tabCount).map { p.getComponentAt(it) }
                    .filter { it is ObjectTab && it.entry === entry && it.kind == kind && it.objectName == name }
                    .forEach { closeTab(p, p.indexOfComponent(it), force = true) }
                (0 until p.tabCount).map { p.getComponentAt(it) }
                    .filter { it is ObjectListTab && it.entry === entry && it.kind == kind }
                    .forEach { (it as ObjectListTab).forget(name) }
                (0 until p.tabCount).map { p.getComponentAt(it) }
                    .filter { it is SecurityTab && it.entry === entry }
                    .forEach { (it as SecurityTab).forget() }
            }
        }
    }

    /** Показывает скрипт на проверку, выполняет его в отдельном соединении, обновляет дерево и ведёт лог. */
    private fun runScript(entry: DbEntry, title: String, script: String, onSuccess: (List<String>) -> Unit) {
        if (checkWritable(entry)) return
        if (explorer.dbOf(entry) == null) return run { windowNotices.warning(t("sql.notConnected", entry.name), always = true) }
        val sql = ScriptDialog.edit(this, title, entry.ending.apply(script), linksFor(entry)) ?: return
        executeScript(entry, sql, onSuccess)
    }

    /** Объекты базы для подсветки имён и открытия двойным кликом в окнах DDL. */
    private fun linksFor(entry: DbEntry) = EditorLinks({ explorer.objectsOf(entry) }, { kind, name -> open(entry, kind, name) }, { explorer.dbOf(entry)?.version ?: FbVersion.LATEST }, { explorer.dbOf(entry) })

    /** true (с сообщением), если база открыта только для чтения и DDL выполнять нельзя. */
    private fun checkWritable(entry: DbEntry): Boolean {
        if (!entry.readOnly) return false
        JOptionPane.showMessageDialog(this, t("editor.readOnly", entry.name), t("common.error"), JOptionPane.WARNING_MESSAGE)
        return true
    }

    /** Выполняет уже проверенный скрипт в отдельном соединении, обновляет дерево и ведёт лог. */
    private fun executeScript(entry: DbEntry, sql: String, onSuccess: (List<String>) -> Unit) {
        val db = explorer.dbOf(entry) ?: return run { windowNotices.warning(t("sql.notConnected", entry.name), always = true) }
        val statements = ScriptParser.parse(sql).map { entry.ending.apply(it.text) }
        if (statements.isEmpty()) return
        object : SwingWorker<Int, Unit>() {
            private var done = 0

            override fun doInBackground(): Int =
                BackgroundTasks.track(BackgroundTasks.Kind.ACTION, t("bg.script"), entry.name) { runCatching { runStatements() } }.getOrThrow()

            private fun runStatements(): Int {
                val c = db.openConnection(TxKind.SCRIPT)
                try {
                    for (st in statements) {
                        c.createStatement().use { it.execute(st) }
                        done++
                    }
                } catch (e: Exception) {
                    throw ScriptFailure(done, statements.getOrNull(done) ?: "", e)
                } finally {
                    db.release(c)
                }
                return done
            }

            override fun done() {
                val failure = runCatching { get() }.exceptionOrNull()?.let { it.cause ?: it }
                if (done > 0) {
                    ChangeLog.record(entry, statements.take(done), explorer.dbOf(entry))?.let { windowNotices.error(t("log.failed", it), always = true) }
                    explorer.refreshEntry(entry)
                }
                if (failure != null) {
                    JOptionPane.showMessageDialog(this@MainWindow, errorMessage(failure), t("common.error"), JOptionPane.ERROR_MESSAGE)
                } else {
                    onSuccess(statements)
                }
            }
        }.execute()
    }

    // ---------- меню ----------

    private fun currentEditorTab() = tabs.selectedComponent as? EditorTab

    private fun withEditorTab(action: (EditorTab) -> Unit) {
        currentEditorTab()?.let(action) ?: run { windowNotices.warning(t("status.noEditor"), always = true) }
    }

    /**
     * Меню с горячими клавишами из [Hotkeys] (по умолчанию Cmd на macOS, Ctrl на остальных ОС; меняются в настройках).
     * Все сочетания заданы пунктами меню, поэтому работают из любого места окна и видны в меню.
     */
    fun showAbout() {
        // из системного меню macOS окно может быть вызвано при открытом модальном окне (например, «Базы данных»): родителем берётся оно,
        // иначе «О программе» оказывается под ним и недоступно, пока не щёлкнуть по тому окну
        val active = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow?.takeIf { it.isVisible }
        val modal = java.awt.Window.getWindows().lastOrNull { it is java.awt.Dialog && it.isVisible && it.isModal }
        val owner = active ?: modal ?: this
        val body = t("about.text", AppVersion.NAME, AppVersion.VERSION, System.getProperty("java.version"), AppVersion.BUILT)
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val text = JLabel("<html>" + esc(body).replace("\n", "<br>") + "</html>")
        // адрес почты это ссылка: щелчок открывает почтовую программу, если её нет, адрес копируется
        val link = javax.swing.UIManager.getColor("Component.linkColor") ?: java.awt.Color(0x2675BF)
        val mail = JLabel("<html><u>${esc(AppVersion.CONTACT)}</u></html>").apply {
            foreground = link
            cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
            toolTipText = t("about.mail.tip")
            addMouseListener(object : java.awt.event.MouseAdapter() {
                override fun mouseClicked(e: java.awt.event.MouseEvent) {
                    val opened = runCatching {
                        java.awt.Desktop.getDesktop().takeIf { it.isSupported(java.awt.Desktop.Action.MAIL) }?.mail(java.net.URI("mailto:" + AppVersion.CONTACT)) != null
                    }.getOrDefault(false)
                    if (!opened) { Ui.copyToClipboard(AppVersion.CONTACT); toolTipText = t("about.mail.copied") }
                }
            })
        }
        val mailRow = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0)).apply { add(JLabel(t("about.mail") + " ")); add(mail) }
        val content = JPanel().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
            isOpaque = false
            text.alignmentX = 0f; mailRow.alignmentX = 0f
            // пустая строка перед почтой (завершающий `<br>` в HTML-метке игнорируется, поэтому отступ распоркой высотой в строку)
            add(text); add(javax.swing.Box.createVerticalStrut(text.getFontMetrics(text.font).height)); add(mailRow)
        }
        javax.swing.JOptionPane.showMessageDialog(owner, content, t("menu.about"), javax.swing.JOptionPane.INFORMATION_MESSAGE)
    }

    private fun menuItem(text: String, action: HotkeyAction? = null, run: () -> Unit) = JMenuItem(text).apply {
        if (action != null) accelerator = Hotkeys.stroke(action)
        addActionListener { run() }
    }

    private fun buildMenu(): JMenuBar {
        contextMenus.clear()
        fileMenuItems.clear()
        tabMenu.text = t("menu.tabMenu")
        tabMenuKey = null
        fileMenu = JMenu(t("menu.file")).apply {
            fileMenuItems["newEditor"] = menuItem(t("menu.newEditor"), HotkeyAction.NEW_EDITOR) { explorer.newEditor() }.also { add(it) }
            fileMenuItems["newScript"] = menuItem(t("menu.newScript"), HotkeyAction.NEW_SCRIPT) { explorer.newScript() }.also { add(it) }
            addSeparator()
            fileMenuItems["open"] = menuItem(t("file.open"), HotkeyAction.OPEN_FILE) { openSqlFile() }.also { add(it) }
            fileMenuItems["save"] = menuItem(t("file.save"), HotkeyAction.SAVE) { withTab { it.saveFile(false) } }.also { add(it) }
            fileMenuItems["saveAs"] = menuItem(t("file.saveAs"), HotkeyAction.SAVE_AS) { withTab { it.saveFile(true) } }.also { add(it) }
            fileMenuItems["reopen"] = menuItem(t("file.reopen")) { withTab { it.reopenWithCharset() } }.also { add(it) }
        }
        editSearchItems.clear()
        editChangeItems.clear()
        editMenu = JMenu(t("menu.edit")).apply {
            editSearchItems += menuItem(t("find.find"), HotkeyAction.FIND) { FindReplace.show(replace = false) }.also { add(it) }
            editSearchItems += menuItem(t("find.next"), HotkeyAction.FIND_NEXT) { FindReplace.findNext(true) }.also { add(it) }
            editSearchItems += menuItem(t("find.prev"), HotkeyAction.FIND_PREV) { FindReplace.findNext(false) }.also { add(it) }
            editChangeItems += menuItem(t("find.replace"), HotkeyAction.REPLACE) { FindReplace.show(replace = true) }.also { add(it) }
            editSearchItems += menuItem(t("goto.menu"), HotkeyAction.GOTO_LINE) { FindReplace.goToLine() }.also { add(it) }
            addSeparator()
            editChangeItems += menuItem(t("menu.duplicate"), HotkeyAction.DUPLICATE) {
                EditorEnhancements.duplicate(java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner)
            }.also { add(it) }
        }
        toolsMenu = JMenu(t("menu.tools")).apply {
            // те же инструменты, что в меню базы; работают с открытой базой, окна выбора базы предлагают её сразу
            listOf(listOf(DbTool.EXTRACT, DbTool.COMPARE), listOf(DbTool.STATS, DbTool.BACKUP, DbTool.RESTORE), listOf(DbTool.MONITOR, DbTool.USERS, DbTool.PLANS)).forEachIndexed { i, group ->
                if (i > 0) addSeparator()
                group.forEach { tool -> add(menuItem(t(tool.key)) { runTool(currentEntry(), tool) }) }
            }
        }
        dbWindowItems.clear()
        windowMenuKey = null
        windowMenu = JMenu(t("menu.windowDb"))
        // «О программе» стоит в этом меню на всех ОС (на macOS есть ещё и в системном меню приложения)
        helpMenu = JMenu(t("menu.help")).apply {
            add(menuItem(t("menu.settings")) { SettingsDialog(this@MainWindow).isVisible = true })
            add(menuItem(t("menu.backgroundTasks")) { backgroundBar.showWindow(null) })
            add(menuItem(t("menu.update")) { UpdateDialog(this@MainWindow).isVisible = true })
            addSeparator()
            add(menuItem(t("menu.about")) { showAbout() })
        }
        return JMenuBar().also { composeMenus(it) }
    }

    private var nudgeScheduled = false

    /**
     * macOS: после модального окна без владельца («Базы данных») и подключения нативное меню остаётся серым, пока приложение не потеряет и не вернёт
     * активность или не откроется и не закроется любое другое модальное окно. Это известная ошибка JDK (JDK-8196655, JDK-8329229, JDK-8263959):
     * экранное меню (`apple.laf.useScreenMenuBar`) не получает обратно включённое состояние после диалога. Обход: заново установить строку меню и
     * попросить систему вывести приложение на передний план (`Desktop.requestForeground`, действие `APP_REQUEST_FOREGROUND`); запасной способ
     * (`-Davianfire.menuFix=ghost`) открывает и сразу закрывает невидимый модальный диалог, это мигает. Вызывается после закрытия окна баз и после
     * подключения; на других ОС ничего не делает.
     */
    fun nudgeMenuBar() {
        if (!System.getProperty("os.name").startsWith("Mac") || nudgeScheduled) return
        nudgeScheduled = true
        javax.swing.Timer(350) {
            nudgeScheduled = false
            val modalOpen = java.awt.Window.getWindows().any { it is javax.swing.JDialog && it.isModal && it.isShowing }
            if (!isActive || modalOpen) return@Timer
            if (System.getProperty("avianfire.menuFix") == "ghost") return@Timer ghostNudge()
            val bar = jMenuBar ?: return@Timer
            jMenuBar = null
            jMenuBar = bar
            val desktop = runCatching { if (java.awt.Desktop.isDesktopSupported()) java.awt.Desktop.getDesktop() else null }.getOrNull()
            if (desktop != null && desktop.isSupported(java.awt.Desktop.Action.APP_REQUEST_FOREGROUND)) runCatching { desktop.requestForeground(true) }
        }.apply { isRepeats = false; start() }
    }

    /** Запасной способ: невидимый модальный диалог 1×1, его цикл блокировки и разблокировки заставляет систему перечитать меню (мигает). */
    private fun ghostNudge() {
        val ghost = javax.swing.JDialog(null as java.awt.Window?, "", java.awt.Dialog.ModalityType.APPLICATION_MODAL).apply {
            isUndecorated = true
            setSize(1, 1)
            runCatching { opacity = 0f }
        }
        javax.swing.Timer(20) { ghost.dispose() }.apply { isRepeats = false; start() }
        ghost.setLocationRelativeTo(this)
        ghost.isVisible = true
        toFront()
    }

    /** Пересобирает строку меню под выбранную вкладку (вызывается при смене вкладки или базы). */
    private fun updateMenus() {
        jMenuBar?.let { composeMenus(it) }
    }

    /**
     * Меню «БД» или «Сервер» (по тому, с чем работаем): переключение баз и серверов, отключение, вкладки области и в конце то, что относится только
     * к ней (фокус на дерево и фильтр у базы, новый терминал и вкладка SFTP у сервера). Содержимое пересобирается при смене области.
     */
    private fun fillWindowMenu(onServer: Boolean) {
        val menu = windowMenu ?: return
        val key = if (onServer) "server" else "db"
        if (key == windowMenuKey) return
        windowMenuKey = key
        menu.text = t(if (onServer) "menu.windowServer" else "menu.windowDb")
        menu.removeAll()
        dbWindowItems.clear()
        menu.add(menuItem(t("menu.databases"), HotkeyAction.SHOW_DATABASES) { explorer.showDatabases() })
        fileMenuItems["closeDb"] = menuItem(t("menu.disconnectCurrent"), HotkeyAction.CLOSE_DATABASE) {
            serverShown?.let { closeServer(it) } ?: explorer.disconnectCurrent()
        }.also { menu.add(it) }
        fileMenuItems["prev"] = menuItem(t("menu.prevProject"), HotkeyAction.PREV_PROJECT) {
            when (val target = dbTabs.previousTarget()) {
                is DbEntry -> dbTabs.activate(target)
                is String -> showServer(target)
            }
        }.also { menu.add(it) }
        menu.addSeparator()
        fileMenuItems["nextTab"] = menuItem(t("menu.nextTab"), HotkeyAction.NEXT_TAB) { cycleTab(1) }.also { menu.add(it) }
        fileMenuItems["prevTab"] = menuItem(t("menu.prevTab"), HotkeyAction.PREV_TAB) { cycleTab(-1) }.also { menu.add(it) }
        fileMenuItems["close"] = menuItem(t("menu.closeTab"), HotkeyAction.CLOSE_TAB) {
            val server = serverShown?.let { serverPanels[it] }
            if (server != null) server.closeSelectedTab()
            else if (tabs.selectedIndex >= 0) closeTab(tabs, tabs.selectedIndex, fromKeyboard = System.currentTimeMillis() - closeKeyAt < 600)
        }.also { menu.add(it) }
        menu.addSeparator()
        if (onServer) {
            fileMenuItems["newEditor"] = menuItem(t("ssh.newTerminal"), HotkeyAction.NEW_EDITOR) { serverShown?.let { serverPanels[it] }?.newTerminal() }.also { menu.add(it) }
            fileMenuItems["newScript"] = menuItem(t("ssh.newFiles"), HotkeyAction.NEW_SCRIPT) { serverShown?.let { serverPanels[it] }?.newFiles() }.also { menu.add(it) }
        } else {
            dbWindowItems += menuItem(t("menu.focusTree"), HotkeyAction.FOCUS_TREE) { explorer.focusTree() }.also { menu.add(it) }
            dbWindowItems += menuItem(t("menu.focusFilter"), HotkeyAction.FOCUS_FILTER) { explorer.focusFilter() }.also { menu.add(it) }
        }
    }

    /** Следующая или предыдущая вкладка в показанной области: сервера SSH или базы. */
    private fun cycleTab(delta: Int) {
        val server = serverShown?.let { serverPanels[it] }
        if (server != null) server.cycleTab(delta)
        else if (tabs.tabCount > 0) tabs.selectedIndex = (tabs.selectedIndex + delta + tabs.tabCount) % tabs.tabCount
    }

    private fun composeMenus(bar: JMenuBar) {
        val onServer = serverShown != null
        val onDb = !onServer && dbTabs.activeEntry != null
        // ничего не открыто (встроен реестр «Подключения»): в строке остаётся только «Приложение». Отключённое меню на macOS всё равно открывается
        // с серыми пунктами, поэтому меню убираются из строки совсем. Область сервера SSH: только «Файл» (терминал и файлы), «Окно» и «Приложение»;
        // «Правка», меню вкладки и «Инструменты» относятся к базе, и их пункты работали бы со скрытой вкладкой базы
        val wanted = when {
            onServer -> listOfNotNull(windowMenu, helpMenu)
            onDb -> listOfNotNull(fileMenu, editMenu, tabMenu, toolsMenu, windowMenu, helpMenu)
            else -> listOfNotNull(helpMenu)
        }
        if (bar.components.toList() != wanted) {
            bar.removeAll()
            wanted.forEach { bar.add(it) }
            bar.revalidate()
            bar.repaint()
        }
        if (onServer || onDb) fillWindowMenu(onServer)
        val selected = if (onDb) tabs.selectedComponent else null
        // «Правка» в строке всегда при открытой базе (чтобы меню не перестраивалось при переключении вкладок), пункты по вкладке
        val writable = selected is SqlTab || selected is RoutineEditorTab || selected is PackageEditorTab
        editSearchItems.forEach { it.isEnabled = writable || selected is DebugTab }
        editChangeItems.forEach { it.isEnabled = writable }
        fillTabMenu(selected)
        val sql = selected is SqlTab
        listOf("save", "saveAs", "reopen").forEach { fileMenuItems[it]?.isEnabled = sql }
        fileMenuItems["newEditor"]?.isEnabled = onDb || onServer
        fileMenuItems["newScript"]?.isEnabled = onDb || onServer
        fileMenuItems["open"]?.isEnabled = onDb
        fileMenuItems["close"]?.isEnabled = (onDb && selected != null) || onServer
        fileMenuItems["closeDb"]?.isEnabled = onDb || onServer
        fileMenuItems["prev"]?.isEnabled = dbTabs.previousTarget() != null
        fileMenuItems["nextTab"]?.isEnabled = onDb || onServer
        fileMenuItems["prevTab"]?.isEnabled = onDb || onServer
        dbWindowItems.forEach { it.isEnabled = onDb }
    }

    /** Наполняет меню «Вкладка» пунктами выбранной вкладки (SQL, процедура, таблица…); без вкладок меню пустое и недоступно. */
    private fun fillTabMenu(selected: java.awt.Component?) {
        // вкладки без вида объекта (мастер отказа от UDF, анализ планов): меню «Вкладка» только с «Обновить», без внутренних вкладок
        val other = selected is PlanAnalysisTab || selected is UdfRetireWizardTab
        val key = if (other) "other" else when (selected) {
            is SqlTab -> if (selected.scriptMode) "script" else "sql"
            is DebugTab -> "debug"
            is RoutineEditorTab -> "routine-${selected.kind}"
            is ObjectTab -> "object-${selected.kind}"
            else -> "none"
        }
        if (key == tabMenuKey) return
        tabMenuKey = key
        // название меню по тому, с чем работает выбранная вкладка: «Запрос», «Скрипт», «Процедура», «Таблица», «Отладка»…
        tabMenu.text = if (other) t("menu.tabMenu") else when (selected) {
            is SqlTab -> t(if (selected.scriptMode) "menu.tab.script" else "menu.tab.sql")
            is DebugTab -> t("menu.tab.debug")
            is RoutineEditorTab -> selected.kind.single
            is ObjectTab -> selected.kind.single
            else -> t("menu.tabMenu")
        }
        // меню включается до наполнения: на macOS нативные пункты берут состояние у родителя в момент добавления, и пункты, добавленные в выключенное
        // (пустое до выбора первой вкладки) меню, остаются серыми, пока система не перечитает меню (например, после модального окна)
        tabMenu.isEnabled = true
        tabMenu.removeAll()
        if (selected != null && !other) {
            // внутренние вкладки объекта (текст, результат, зависимости…) в начале меню
            tabMenu.add(JMenu(t("menu.innerTabs")).apply {
                add(menuItem(t("menu.innerNext"), HotkeyAction.INNER_NEXT) { withEditorTab { it.onCycleInnerTab(1) } })
                add(menuItem(t("menu.innerPrev"), HotkeyAction.INNER_PREV) { withEditorTab { it.onCycleInnerTab(-1) } })
                addSeparator()
                listOf(
                    InnerTab.TEXT to HotkeyAction.TAB_TEXT, InnerTab.RESULTS to HotkeyAction.TAB_RESULTS,
                    InnerTab.HISTORY to HotkeyAction.TAB_HISTORY, InnerTab.ANALYSIS to HotkeyAction.TAB_ANALYSIS, InnerTab.DETAILS to HotkeyAction.TAB_DETAILS,
                    InnerTab.PLAN to HotkeyAction.TAB_PLAN, InnerTab.DEPENDENCIES to HotkeyAction.TAB_DEPENDENCIES,
                    InnerTab.DESCRIPTION to HotkeyAction.TAB_DESCRIPTION, InnerTab.GRANTS to HotkeyAction.TAB_GRANTS,
                ).forEach { (tab, action) -> add(menuItem(action.title, action) { withEditorTab { it.onInnerTab(tab) } }) }
            })
            tabMenu.addSeparator()
        }
        when (selected) {
            is SqlTab -> fillSqlMenu(selected.scriptMode)
            is DebugTab -> fillDebugMenu()
            is RoutineEditorTab -> fillRoutineMenu(selected.kind)
            is ObjectTab -> tabMenu.add(menuItem(t("menu.refreshTab"), HotkeyAction.REFRESH) { withEditorTab { it.onRefresh() } })
            else -> Unit
        }
        tabMenu.isEnabled = tabMenu.itemCount > 0
    }

    private fun fillSqlMenu(script: Boolean) = tabMenu.apply {
        // три запуска на F9 (как в редакторе процедуры); Cmd+Enter: в скриптах ещё один вариант запуска с дочитыванием, в запросах план
        add(menuItem(t("menu.run"), HotkeyAction.RUN_ROUTINE) { withTab { it.onRun() } })
        add(menuItem(t("sql.exec"), HotkeyAction.RUN_FETCH) { withTab { it.onRunFetch() } })
        if (!script) add(menuItem(t("menu.runFetchAll"), HotkeyAction.RUN_ALL) { withTab { it.onRunAll() } })
        if (script) add(menuItem(t("menu.apply.sql"), HotkeyAction.RUN_COMPILE) { withTab { it.onCompile() } })
        add(menuItem(t("menu.abort"), HotkeyAction.STOP) { withTab { it.onStop() } })
        if (!script) add(menuItem(t("menu.plan"), HotkeyAction.RUN_COMPILE) { withTab { it.plan() } })
        add(menuItem(t("menu.format"), HotkeyAction.FORMAT) { withTab { it.onFormat() } })
        addSeparator()
        add(menuItem(t("menu.complete"), HotkeyAction.COMPLETE) { withTab { it.complete() } })
        addSeparator()
        add(menuItem(t("menu.commit"), HotkeyAction.COMMIT) { withTab { it.commit() } })
        add(menuItem(t("menu.rollback"), HotkeyAction.ROLLBACK) { withTab { it.rollback() } })
    }

    private fun fillRoutineMenu(kind: Kind) = tabMenu.apply {
        add(menuItem(t("menu.apply.compile"), HotkeyAction.RUN_COMPILE) { withEditorTab { it.onCompile() } })
        // у триггера нет вкладки запуска
        if (kind != Kind.TRIGGERS) {
            add(menuItem(t("debug.run"), HotkeyAction.RUN_ROUTINE) { withEditorTab { it.onRun() } })
            add(menuItem(t("routine.runFetch"), HotkeyAction.RUN_FETCH) { withEditorTab { it.onRunFetch() } })
            add(menuItem(t("routine.runAll"), HotkeyAction.RUN_ALL) { withEditorTab { it.onRunAll() } })
            add(menuItem(t("menu.abort"), HotkeyAction.STOP) { withEditorTab { it.onStop() } })
            add(menuItem(t("menu.commit"), HotkeyAction.COMMIT) { withEditorTab { it.onCommit() } })
            add(menuItem(t("menu.rollback"), HotkeyAction.ROLLBACK) { withEditorTab { it.onRollback() } })
        }
        add(menuItem(t("menu.refreshTab"), HotkeyAction.REFRESH) { withEditorTab { it.onRefresh() } })
        add(menuItem(t("menu.format"), HotkeyAction.FORMAT) { withEditorTab { it.onFormat() } })
    }

    private fun fillDebugMenu() = tabMenu.apply {
        add(menuItem(t("debug.run"), HotkeyAction.RUN_ROUTINE) { withEditorTab { it.onRun() } })
        add(menuItem(t("debug.into"), HotkeyAction.DEBUG_INTO) { withEditorTab { it.onDebug(DebugCommand.INTO) } })
        add(menuItem(t("debug.over"), HotkeyAction.DEBUG_OVER) { withEditorTab { it.onDebug(DebugCommand.OVER) } })
        add(menuItem(t("debug.toCursor"), HotkeyAction.DEBUG_TO_CURSOR) { withEditorTab { it.onDebug(DebugCommand.TO_CURSOR) } })
        add(menuItem(t("debug.skip"), HotkeyAction.DEBUG_SKIP) { withEditorTab { it.onDebug(DebugCommand.SKIP) } })
        addSeparator()
        add(menuItem(t("debug.breakpoint"), HotkeyAction.DEBUG_BREAKPOINT) { withEditorTab { it.onDebug(DebugCommand.TOGGLE_BREAKPOINT) } })
        add(menuItem(t("debug.stop"), HotkeyAction.STOP) { withEditorTab { it.onStop() } })
        addSeparator()
        add(menuItem(t("menu.apply.query"), HotkeyAction.RUN_COMPILE) { withEditorTab { it.onCompile() } })
    }
}

/** Расширения файлов, которые открываются в редакторе скриптов при перетаскивании на окно. */
private val SQL_EXTENSIONS = setOf("sql")
