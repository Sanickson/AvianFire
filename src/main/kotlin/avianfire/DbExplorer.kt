package avianfire

import com.formdev.flatlaf.FlatClientProperties
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.Dimension
import java.awt.Font
import java.awt.GridLayout
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.IdentityHashMap
import javax.swing.DropMode
import javax.swing.BorderFactory
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JRadioButton
import javax.swing.JTabbedPane
import javax.swing.JComponent
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JMenu
import javax.swing.JMenuItem
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JTextField
import javax.swing.JTree
import javax.swing.SwingUtilities
import javax.swing.SwingWorker
import javax.swing.Timer
import javax.swing.TransferHandler
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeCellRenderer
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

private class Category(val kind: Kind, val count: Int) {
    override fun toString() = kind.title
}

private class DbObject(val name: String, val kind: Kind) {
    override fun toString() = name
}

/** Строка-пояснение в дереве базы вместо списка объектов: идёт загрузка или она не удалась (двойной щелчок или Enter повторяют). */
private class TreeNote(val text: String, val failed: Boolean) {
    override fun toString() = text
}

private val selectable = setOf(Kind.TABLES, Kind.VIEWS, Kind.SYSTEM_TABLES)

/** Что дерево просит сделать с объектами базы. */
interface ObjectActions {
    fun open(entry: DbEntry, kind: Kind, name: String)

    /** Открыть объект вкладкой в фоне: текущая вкладка и фокус остаются на месте (средний щелчок в дереве). */
    fun openInBackground(entry: DbEntry, kind: Kind, name: String) = open(entry, kind, name)

    fun create(entry: DbEntry, kind: Kind)
    fun drop(entry: DbEntry, kind: Kind, name: String)
    fun tool(entry: DbEntry, tool: DbTool)

    /** Массовое действие над всеми процедурами, функциями или триггерами базы ([kind]). */
    fun bulk(entry: DbEntry, kind: Kind, action: BulkAction) {}

    /** База подключена и её объекты прочитаны: можно открывать вкладки прошлого раза. */
    fun connected(entry: DbEntry) {}

    /** База отключена или удалена из списка: связанные с ней вкладки закрываются. */
    fun disconnected(entry: DbEntry)

    /** Закрыть соединения вкладок и общее соединение базы, они откроются заново при следующей работе. */
    fun reopenConnections(entry: DbEntry) {}

    /** Связь с базой потеряна ([reason]) или восстановилась (null). Вызывается в потоке интерфейса. */
    fun lossChanged(entry: DbEntry, reason: String?) {}

    /** Переподключение началось ([running] = true) или закончилось (успехом или отказом): полоса «Связь потеряна» показывает ожидание. */
    fun reconnecting(entry: DbEntry, running: Boolean) {}

    /** Переподключение после потери связи удалось: соединения вкладок закрыты, незафиксированное откатилось на сервере. */
    fun reconnected(entry: DbEntry) {}
}

/** Кодировки соединения Firebird, которые чаще всего нужны. */
private val connectionCharsets = ConnectionForm.CONNECTION_CHARSETS

private val creatable = setOf(
    Kind.TABLES, Kind.VIEWS, Kind.PROCEDURES, Kind.INTERNAL_FUNCTIONS, Kind.TRIGGERS, Kind.DOMAINS, Kind.GENERATORS,
    Kind.EXCEPTIONS, Kind.INDEXES, Kind.PACKAGES, Kind.FUNCTIONS, Kind.USERS, Kind.ROLES,
)

private val droppable = creatable


/**
 * Левая панель: реестр баз с папками произвольной вложенности, подключения и объекты подключённых баз.
 * Структура реестра сохраняется в `databases.json` в папке настроек (`AppDirs`) после каждого изменения.
 */
class DbExplorer(
    private val owner: JFrame,
    private val openEditor: (DbEntry, String?, Boolean) -> Unit,
    private val canClose: (DbEntry) -> Boolean,
    private val actions: ObjectActions,
) : JPanel(BorderLayout()) {
    // Реестр баз (папки и базы) показывается в модальном окне; в левой панели только объекты открытой базы (проект).
    private val rootNode = DefaultMutableTreeNode("root")
    private val model = DefaultTreeModel(rootNode, true)
    private val registryTree = JTree(model)
    private val emptyModel = DefaultTreeModel(DefaultMutableTreeNode(), true)
    private val tree = JTree(emptyModel)
    private var registryDialog: javax.swing.JDialog? = null

    /** Раздел окна баз и серверов, выбранный в последний раз (имя карточки страницы); при запуске приложения «Базы данных». */
    private var lastNavKey = "0"

    init {
        // диалоги туннелей (доверие отпечатку, пароль) показываются поверх активного окна
        Vpns.ui = VpnWaiting
        Tunnels.ui = SwingTunnelUi { java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow ?: owner }
    }

    /** Окно «Базы данных» закрылось (macOS: окно без владельца оставляет меню серым, главное окно просит систему перечитать меню). */
    var onRegistryClosed: () -> Unit = {}

    /**
     * Первые мгновения после показа окна баз: окно ещё не активно и фокуса в дереве нет, но выбранная строка уже должна быть синей.
     * Иначе она рисуется серой (дерево без фокуса) и через несколько кадров синеет. Гасится, когда окно получило фокус.
     */
    private var registryWarm = false
    private val warmUis = mutableListOf<WarmTreeUI>()

    private fun endRegistryWarm() {
        if (!registryWarm) return
        registryWarm = false
        warmUis.forEach { it.sync() }
        registryTree.repaint()
        filteredTree.repaint()
    }

    /** Дерево, у которого неактивное выделение на время [registryWarm] такое же, как активное. */
    private inner class WarmTreeUI : com.formdev.flatlaf.ui.FlatTreeUI() {
        private var inactiveBackground: Color? = null
        private var inactiveForeground: Color? = null

        override fun installDefaults() {
            super.installDefaults()
            inactiveBackground = selectionInactiveBackground
            inactiveForeground = selectionInactiveForeground
            sync()
        }

        fun sync() {
            if (registryWarm) {
                selectionInactiveBackground = selectionBackground
                selectionInactiveForeground = selectionForeground
            } else {
                selectionInactiveBackground = inactiveBackground
                selectionInactiveForeground = inactiveForeground
            }
        }
    }

    private fun warmUp(tree: JTree) {
        val ui = WarmTreeUI()
        warmUis.add(ui)
        tree.ui = ui
    }

    /** Компоновка окна баз до показа (положение разделителя, выбор базы, карточка): иначе окно открывается пустым и перестраивается на глазах. */
    private var arrangeRegistry: () -> Unit = {}

    // поиск в окне «Базы данных»: пока строка не пуста, показывается копия реестра только с подходящими базами и папками
    private val searchField = JTextField().apply {
        putClientProperty(FlatClientProperties.PLACEHOLDER_TEXT, t("registry.search"))
        putClientProperty(FlatClientProperties.TEXT_FIELD_SHOW_CLEAR_BUTTON, true)
    }
    private var searchQuery = ""
    private val filteredModel = DefaultTreeModel(DefaultMutableTreeNode("filtered"), true)
    private val filteredTree = JTree(filteredModel)
    private val registryCards = JPanel(java.awt.CardLayout())
    private val cardPanel = WidthTrackingPanel()

    // быстрый список последних баз под полем поиска: появляется при фокусе на пустом поле, клик открывает базу
    private val recentModel = javax.swing.DefaultListModel<DbEntry>()
    private val recentList = javax.swing.JList(recentModel).apply {
        isFocusable = false
        selectionMode = javax.swing.ListSelectionModel.SINGLE_SELECTION
        fixedCellHeight = 32
    }
    private val recentPopup = JPanel(BorderLayout()).apply {
        isVisible = false
        border = BorderFactory.createLineBorder(Color(0xB9BEC6))
    }
    private val recentCount = 5
    private var spinnerPhase = 0
    private var cardConnectLabel: javax.swing.AbstractButton? = null
    private var cardConnectEntry: DbEntry? = null
    private var lastCardWidth = 0
    private var restoringRegistry = false
    private var registryBoundsSnapshot: java.awt.Rectangle? = null

    private val connections = IdentityHashMap<DbEntry, Db>()
    /** Идущая попытка подключения: повторный щелчок по базе отменяет её и начинает новую (старая могла зависнуть на недоступном порту). */
    private class Attempt { val progress = ConnectGuard.Progress(); @Volatile var cancelled = false; var worker: javax.swing.SwingWorker<*, *>? = null }

    private val connecting = IdentityHashMap<DbEntry, Attempt>()
    private val sessionPasswords = IdentityHashMap<DbEntry, String>()
    private var dragged: DefaultMutableTreeNode? = null
    private val objectData = IdentityHashMap<DbEntry, List<CategoryData>>()

    // у каждой открытой базы своя модель дерева объектов
    private val projectModels = IdentityHashMap<DbEntry, DefaultTreeModel>()
    private val expandedKinds = IdentityHashMap<DbEntry, MutableSet<String>>()

    /** База, объекты которой показаны слева; null, пока нет открытых баз. */
    var projectEntry: DbEntry? = null
        private set

    /** Показана другая база (или ни одной): окно переключает вкладки редакторов. */
    var onProjectChanged: (DbEntry?) -> Unit = {}

    /** Началось или закончилось первое чтение списка объектов какой-либо базы: окно показывает или убирает накладку загрузки. */
    var onLoadingChanged: () -> Unit = {}

    /** Свойства базы сохранены: окно обновляет имя и цвет её кнопки и вкладок. */
    var onEntryEdited: (DbEntry) -> Unit = {}

    /** Открыть рабочую область сервера SSH (терминал и файлы): из раздела «Серверы SSH» окна баз и из меню базы. */
    var onOpenServer: (Server, SshKind) -> Unit = { _, _ -> }

    /** Короткая подсказка «почему ничего не произошло» (главное окно показывает её временной плашкой). */
    var onHint: (String) -> Unit = {}

    /** Плашки окна баз: оно модальное и закрывает рабочую область главного окна, поэтому подсказки при открытом реестре показываются в нём. */
    private var registryNotices: TabNotices? = null

    private fun hint(text: String) {
        val n = registryNotices
        if (n != null && registryDialog?.isVisible == true) n.warning(text, always = true) else onHint(text)
    }

    /** Кнопка окна баз «Импорт баз из IBExpert». */
    var onImportIbe: () -> Unit = {}

    private val loadingTree = HashSet<DbEntry>()

    /** Идёт первое чтение списка объектов базы (системная информация), дерева ещё нет. */
    fun isTreeLoading(entry: DbEntry) = entry in loadingTree
    private var restoringExpansion = false

    private val scroll = JScrollPane()
    private val filterField = JTextField().apply {
        putClientProperty(FlatClientProperties.PLACEHOLDER_TEXT, t("explorer.filter"))
        putClientProperty(FlatClientProperties.TEXT_FIELD_SHOW_CLEAR_BUTTON, true)
    }
    private val filterBackground: Color = filterField.background

    // Переключатель левой панели: все объекты базы или её открытые вкладки (деревом по видам)
    var openTabs: (DbEntry) -> List<OpenTab> = { emptyList() }
    var onTabSelect: (DbEntry, Component) -> Unit = { _, _ -> }
    var onTabClose: (DbEntry, Component) -> Unit = { _, _ -> }
    var onTabMenu: (DbEntry, Component) -> JPopupMenu? = { _, _ -> null }
    private val tabsView = OpenTabsTree(
        { projectEntry?.let(openTabs).orEmpty() },
        { c -> projectEntry?.let { onTabSelect(it, c) } },
        { c -> projectEntry?.let { onTabClose(it, c) } },
        { c -> projectEntry?.let { onTabMenu(it, c) } },
    )
    private var showTabs = false
    private val modeButton = JButton(Icons.action("view-objects")).apply {
        putClientProperty(FlatClientProperties.BUTTON_TYPE, FlatClientProperties.BUTTON_TYPE_TOOLBAR_BUTTON)
        isFocusable = false
        toolTipText = t("explorer.mode.toTabs")
        addActionListener { setTabsMode(!showTabs) }
    }

    /** Список открытых вкладок изменился (вызывает окно); дерево вкладок обновляется, только если оно показано. */
    fun refreshOpenTabs() { if (showTabs) tabsView.refresh() }

    /**
     * Новая модель хранения: у каждой базы выбран сервер БД. Если в реестре есть базы без сервера, перед преобразованием показывается
     * сообщение (что будет сделано), делаются копии файлов настроек, базы привязываются к серверам, реестр сохраняется.
     */
    private fun convertToDbServers(loaded: Registry) {
        val all = RegistryStore.entries(loaded.items)
        val plan = ServerMigration.plan(all)
        if (plan.databases > 0) {
            // тесты работают с отдельной папкой настроек (свойство avianfire.dir) и окон не ждут
            if (!java.awt.GraphicsEnvironment.isHeadless() && System.getProperty("avianfire.dir") == null) {
                val list = plan.newServers.joinToString("\n") { "  • $it" }
                JOptionPane.showMessageDialog(null, t("srv.migrate.text", plan.databases, plan.newServers.size, list), t("srv.migrate.title"), JOptionPane.INFORMATION_MESSAGE)
            }
            ServerMigration.backup()
            ServerMigration.assign(all)
            RegistryStore.save(loaded)
        }
        ServerMigration.seedDefaultKeychain(ServerMigration.ensureLocal())
    }

    private fun activeTree(): JTree = if (showTabs) tabsView.tree else tree

    private fun setTabsMode(on: Boolean) {
        if (showTabs == on) return
        showTabs = on
        modeButton.icon = Icons.action(if (on) "view-tabs" else "view-objects")
        modeButton.toolTipText = t(if (on) "explorer.mode.toObjects" else "explorer.mode.toTabs")
        scroll.setViewportView(activeTree())
        filterField.putClientProperty(FlatClientProperties.PLACEHOLDER_TEXT, t(if (on) "explorer.filterTabs" else "explorer.filter"))
        if (on) tabsView.filter(filterField.text) else projectEntry?.let { renderObjects(it) }
    }
    private val filterTimer = Timer(200) { applyFilter() }.apply { isRepeats = false }

    init {
        val loaded = RegistryStore.load()
        convertToDbServers(loaded)
        if (RegistryStore.entries(loaded.items).any { it.savedPassword != null }) {
            val (_, failure) = RegistryStore.migratePasswords(loaded, SecretStore.app)
            if (failure != null) javax.swing.SwingUtilities.invokeLater {
                JOptionPane.showMessageDialog(null, t("secret.migrateFailed", failure), "AvianFire", JOptionPane.WARNING_MESSAGE)
            }
        }
        loaded.items.forEach { rootNode.add(nodeFor(it)) }
        model.reload()

        registryTree.apply {
            isRootVisible = false
            showsRootHandles = true
            selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
            dragEnabled = true
            dropMode = DropMode.ON_OR_INSERT
            transferHandler = MoveHandler()
            cellRenderer = RegistryRenderer()
            rowHeight = 30
            font = font.deriveFont(14f)
        }
        warmUp(registryTree)
        warmUp(filteredTree)
        for (tr in listOf(registryTree, filteredTree)) tr.addFocusListener(object : java.awt.event.FocusAdapter() {
            override fun focusGained(e: java.awt.event.FocusEvent) = endRegistryWarm()
        })
        filteredTree.apply {
            isRootVisible = false
            showsRootHandles = true
            selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
            cellRenderer = RegistryRenderer()
            rowHeight = 30
            font = font.deriveFont(14f)
        }
        registryTree.addTreeSelectionListener { updateCard() }
        filteredTree.addTreeSelectionListener { updateCard() }
        restoreFolderExpansion()
        // раскрытие и сворачивание папок запоминается в реестре
        registryTree.addTreeExpansionListener(object : javax.swing.event.TreeExpansionListener {
            override fun treeExpanded(e: javax.swing.event.TreeExpansionEvent) = rememberFolder(e, true)
            override fun treeCollapsed(e: javax.swing.event.TreeExpansionEvent) = rememberFolder(e, false)
        })
        // реестр изменился (добавили, удалили, переименовали): отфильтрованная копия строится заново
        model.addTreeModelListener(object : javax.swing.event.TreeModelListener {
            private fun changed() {
                if (searchQuery.isNotEmpty()) SwingUtilities.invokeLater { rebuildFiltered() }
                SwingUtilities.invokeLater { updateCard() }
            }
            override fun treeNodesChanged(e: javax.swing.event.TreeModelEvent) = changed()
            override fun treeNodesInserted(e: javax.swing.event.TreeModelEvent) = changed()
            override fun treeNodesRemoved(e: javax.swing.event.TreeModelEvent) = changed()
            override fun treeStructureChanged(e: javax.swing.event.TreeModelEvent) = changed()
        })
        tree.apply {
            isRootVisible = false
            showsRootHandles = true
            selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
            cellRenderer = Renderer()
            rowHeight = 22
        }
        scroll.setViewportView(tree)
        // Enter в дереве выполняет то же, что двойной клик (по умолчанию он только раскрывает узел)
        for (t in listOf(tree, registryTree, filteredTree)) {
            t.inputMap.put(javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ENTER, 0), "avianfire.activate")
            t.actionMap.put("avianfire.activate", object : javax.swing.AbstractAction() {
                override fun actionPerformed(e: java.awt.event.ActionEvent) { (t.lastSelectedPathComponent as? DefaultMutableTreeNode)?.let { activate(it) } }
            })
        }
        // Delete / Cmd+Backspace удаляет выбранный объект базы (скрипт показывается на проверку)
        for (key in listOf(Hotkeys.stroke(HotkeyAction.ITEM_DELETE), javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_BACK_SPACE, java.awt.Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx))) {
            tree.inputMap.put(key, "avianfire.drop")
        }
        tree.actionMap.put("avianfire.drop", object : javax.swing.AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent) {
                val node = tree.lastSelectedPathComponent as? DefaultMutableTreeNode ?: return
                val obj = node.userObject as? DbObject ?: return
                val entry = ownerNode(node)?.userObject as? DbEntry ?: return
                if (obj.kind in droppable) actions.drop(entry, obj.kind, obj.name)
            }
        })
        // стрелка вниз из строки фильтра переходит в дерево
        filterField.addKeyListener(object : java.awt.event.KeyAdapter() {
            override fun keyPressed(e: java.awt.event.KeyEvent) {
                if (e.keyCode == java.awt.event.KeyEvent.VK_DOWN || e.keyCode == java.awt.event.KeyEvent.VK_ENTER) {
                    val t = activeTree()
                    t.requestFocusInWindow()
                    if (t.selectionCount == 0 && t.rowCount > 0) t.setSelectionRow(0)
                    e.consume()
                }
            }
        })
        filterField.putClientProperty(FlatClientProperties.TEXT_FIELD_LEADING_COMPONENT, modeButton)
        add(filterField, BorderLayout.NORTH)
        add(scroll, BorderLayout.CENTER)
        // раскрытые категории базы запоминаются, чтобы при возврате к ней дерево выглядело так же
        tree.addTreeExpansionListener(object : javax.swing.event.TreeExpansionListener {
            private fun remember(e: javax.swing.event.TreeExpansionEvent, open: Boolean) {
                val entry = projectEntry ?: return
                if (restoringExpansion) return
                val node = e.path.lastPathComponent as? DefaultMutableTreeNode ?: return
                val cat = node.userObject as? Category ?: return
                val set = expandedKinds.getOrPut(entry) { mutableSetOf() }
                if (open) set += cat.kind.name else set -= cat.kind.name
            }
            override fun treeExpanded(e: javax.swing.event.TreeExpansionEvent) = remember(e, true)
            override fun treeCollapsed(e: javax.swing.event.TreeExpansionEvent) = remember(e, false)
        })
        preferredSize = Dimension(280, 600)
        filterField.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = filterTimer.restart()
            override fun removeUpdate(e: DocumentEvent) = filterTimer.restart()
            override fun changedUpdate(e: DocumentEvent) = filterTimer.restart()
        })

        val mouse = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = maybePopup(e)
            override fun mouseReleased(e: MouseEvent) = maybePopup(e)
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && SwingUtilities.isLeftMouseButton(e)) doubleClick(e)
                else if (SwingUtilities.isMiddleMouseButton(e)) middleClick(e)
            }
        }
        tree.addMouseListener(mouse)
        scroll.viewport.addMouseListener(mouse)
        registryTree.addMouseListener(mouse)
        filteredTree.addMouseListener(mouse)
    }

    fun dbOf(entry: DbEntry): Db? = connections[entry]

    /** Зарегистрированная база по имени (для автоматических проверок). */
    internal fun entryNamed(name: String): DbEntry? = allDbNodes().map { it.userObject as DbEntry }.firstOrNull { it.name == name }

    /** Сохраняет реестр после правки записи базы вне диалога свойств (например, шаблона таблицы). */
    fun saveRegistry() = save()

    /** Пароль подключённой базы (нужен службам сервера: статистика, резервная копия). */
    fun passwordFor(entry: DbEntry): String? = Servers.savedPassword(entry) ?: sessionPasswords[entry]

    /** База, которой принадлежит выделенный в дереве узел. */
    fun selectedEntry(): DbEntry? = (ownerNode(selectedNode())?.userObject as? DbEntry) ?: projectEntry

    fun focusFilter() { filterField.requestFocusInWindow(); filterField.selectAll() }

    fun focusTree() { activeTree().requestFocusInWindow() }

    /** Меню базы (для кнопки базы в верхней строке окна): редакторы, обновление, инструменты, свойства, отключение. */
    fun menuFor(entry: DbEntry): JPopupMenu = projectMenu(entry)

    /** Все зарегистрированные базы (по порядку реестра), подключённые и нет. */
    fun allEntries(): List<DbEntry> = allDbNodes().map { it.userObject as DbEntry }

    /** Удаляет VPN; базы, ходившие через пробросы над ними, переходят на прямой адрес, поэтому реестр сохраняется. */
    fun removeVpns(vpns: List<VpnEntry>) {
        vpns.forEach { Servers.removeVpn(it.id, allEntries()) }
        save()
    }

    /** Пароль базы: сохранённый или введённый в этом сеансе, иначе спрашивает; null при отказе. */
    fun passwordOrAsk(entry: DbEntry): String? = passwordFor(entry) ?: askPassword(entry)

    /** Подключает базу (если она ещё не подключена) и вызывает [then] в потоке окна. */
    fun connectThen(entry: DbEntry, then: () -> Unit) = connect(entry, then)

    fun connectedEntries(): List<DbEntry> = connections.keys.toList().sortedBy { it.name.lowercase() }

    /** Перечитывает объекты подключённой базы (после DDL из редакторов); строку состояния не трогает: там остаётся сообщение редактора («Скомпилировано»). */
    fun refreshEntry(entry: DbEntry) = refresh(entry, quiet = true)

    /** Убирает один объект из дерева, не перечитывая базу (его удалили). */
    fun forget(entry: DbEntry, kind: Kind, name: String) {
        val current = objectData[entry] ?: return
        showObjects(entry, current.map { if (it.kind == kind) CategoryData(kind, it.names.filter { n -> n != name }) else it })
    }

    /** Полный (без фильтра) список объектов подключённой базы для автодополнения. */
    fun objectsOf(entry: DbEntry): List<CategoryData>? = objectData[entry]

    /**
     * Закрывает все базы при выходе: закрытие начинается у всех сразу, ждём не дольше [CLOSE_WAIT_MS] всего (зависшие соединения
     * рвутся принудительно, см. [Db.startClose]). Окна к этому времени уже скрыты, поэтому ожидание пользователь не видит.
     */
    fun closeAll() {
        BackgroundTasks.shuttingDown = true
        val workers = connections.values.toList().flatMap { runCatching { it.startClose() }.getOrDefault(emptyList()) }
        connections.clear()
        awaitClosed(workers)
    }

    fun registerDb() = registerDb(registrySelected())

    fun newFolder() = newFolder(registrySelected())

    /** Открывает редактор для базы, которой принадлежит выделенный узел; при необходимости сначала подключает. */
    fun newEditor(text: String? = null) = newEditor(selectedNode(), text)

    /** Модальное окно «Базы данных»: реестр с папками, открыть базу, добавить, изменить, удалить. */
    fun showDatabases() {
        // реестр уже встроен в главное окно (ничего не открыто): только переводим на него фокус
        if (registryInline) return focusInlineRegistry()
        // окно создаётся заново при каждом показе: старое окно привязано к рабочему столу, где оно создавалось (macOS, полноэкранный режим)
        val dialog = buildRegistryDialog().also { registryDialog = it }
        projectEntry?.let { e -> registryNode(e)?.let { registryTree.selectionPath = TreePath(it.path) } }
        dialog.setLocationRelativeTo(owner)
        arrangeRegistry()
        registryWarm = true
        warmUis.forEach { it.sync() }
        dialog.isVisible = true
        endRegistryWarm()
        onRegistryClosed()
    }

    // ---------- реестр, встроенный в главное окно ----------

    /** Реестр показан в главном окне (пока не открыты ни база, ни сервер), а не в модальном окне. */
    private var registryInline = false
    private var inlineOpen: JButton? = null
    /** Кнопка «Открыть» реестра: видна, когда выбрана база (или идёт поиск). */
    private var openButton: JButton? = null

    /**
     * Содержимое окна «Подключения» для встраивания в главное окно: те же разделы, дерево и карточка, что в модальном окне, но без кнопки
     * «Закрыть» и без окна. Содержимое строится заново при каждом показе (компоненты дерева и карточки общие и переезжают с родителем).
     * Освобождается [releaseInlineRegistry], когда открывается база или сервер.
     */
    fun inlineRegistry(): JComponent {
        registryInline = true
        return buildRegistry(null) as JComponent
    }

    /** Вызывать после того, как встроенный реестр добавлен в окно и получил размер. */
    fun arrangeInlineRegistry() = arrangeRegistry()

    fun releaseInlineRegistry() {
        if (!registryInline) return
        registryInline = false
        hideRecent()
        if (owner.rootPane.defaultButton === inlineOpen) owner.rootPane.defaultButton = null
        inlineOpen = null
    }

    private fun focusInlineRegistry() {
        val first: Component = if (projectEntry != null || recentEntries().isNotEmpty()) registryTree else searchField
        first.requestFocusInWindow()
    }

    private fun buildRegistryDialog(): javax.swing.JDialog = buildRegistry(javax.swing.JDialog(Ui.modalOwner(owner), t("explorer.databases.title"), java.awt.Dialog.ModalityType.APPLICATION_MODAL)) as javax.swing.JDialog

    /** Строит реестр: с [dialog] это содержимое модального окна (возвращается оно само), без него встраиваемая панель. */
    private fun buildRegistry(dialog: javax.swing.JDialog?): java.awt.Container {
        // в модальном окне снизу такой же зазор 4 px, как у главного окна (там это полоса индикатора задач)
        val root = JPanel(BorderLayout()).apply { if (dialog != null) border = BorderFactory.createEmptyBorder(0, 0, 4, 0) }
        val windowOf: () -> java.awt.Window = { dialog ?: owner }
        registryNotices = dialog?.let { TabNotices(it.contentPane as javax.swing.JComponent, true) }
        val open = JButton(t("menu.openProject")).apply { addActionListener { openChosen() } }

        // вверху поиск и значки «зарегистрировать», «создать», «новая папка»; внизу «Открыть» и «Закрыть»
        searchField.text = ""
        searchQuery = ""
        wireSearchOnce()
        (dialog?.layeredPane ?: owner.layeredPane).add(recentPopup, javax.swing.JLayeredPane.POPUP_LAYER)
        fun tool(icon: String, tip: String, action: () -> Unit) = Ui.toolButton(icon, tip, null, null, action)
        val top = JPanel(BorderLayout(8, 0)).apply {
            border = BorderFactory.createEmptyBorder(6, 10, 6, 10)
            add(JPanel(FlowLayout(FlowLayout.LEFT, 2, 0)).apply {
                add(tool("expand-all", t("registry.expandAll")) { setAllFolders(true) })
                add(tool("collapse-all", t("registry.collapseAll")) { setAllFolders(false) })
            }, BorderLayout.WEST)
            add(searchField, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 2, 0)).apply {
                add(tool("register-db", t("menu.registerDb")) { registerDb(registrySelected()) })
                add(tool("create-db", t("menu.createDb")) { createDb(registrySelected()) })
                add(tool("new-folder", t("menu.newFolder")) { newFolder(registrySelected()) })
            }, BorderLayout.EAST)
        }
        // «Открыть» (и «Закрыть» в окне) под карточкой справа, чтобы список баз тянулся до низа окна; для папки «Открыть» скрыта (`updateCard`)
        openButton = open
        // низ кнопок на одной линии с нижним краем меню слева и списка баз
        val buttons = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply {
            if (dialog != null) add(JButton(t("common.close")).apply { addActionListener { closeRegistry() } })
            add(open)
            border = BorderFactory.createEmptyBorder(6, 0, 0, 6)
            preferredSize = Dimension(0, open.preferredSize.height + 6)
        }
        registryCards.removeAll()
        registryCards.add(JScrollPane(registryTree), "tree")
        registryCards.add(JScrollPane(filteredTree), "filtered")
        (registryCards.layout as java.awt.CardLayout).show(registryCards, "tree")
        // набор текста в дереве переходит в поиск
        for (t in listOf(registryTree, filteredTree)) {
            t.addKeyListener(object : java.awt.event.KeyAdapter() {
                override fun keyTyped(e: java.awt.event.KeyEvent) {
                    if (e.isControlDown || e.isMetaDown || e.isAltDown || e.keyChar.isISOControl() || e.keyChar == ' ' && searchField.text.isEmpty()) return
                    searchField.requestFocusInWindow()
                    searchField.replaceSelection(e.keyChar.toString())
                }
            })
        }
        val dbsPage = JPanel(BorderLayout())
        dbsPage.add(top, BorderLayout.NORTH)
        // слева реестр, справа карточка выбранной базы или папки
        // карточка всегда по ширине окна без горизонтальной прокрутки: при сужении шестерёнка остаётся на месте, длинный текст обрезается
        val cardScroll = JScrollPane(cardPanel, javax.swing.ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER).apply {
            border = BorderFactory.createEmptyBorder()
            minimumSize = Dimension(150, 0)
        }
        val cardColumn = JPanel(BorderLayout()).apply { add(cardScroll, BorderLayout.CENTER); add(buttons, BorderLayout.SOUTH) }
        val split = javax.swing.JSplitPane(javax.swing.JSplitPane.HORIZONTAL_SPLIT, registryCards, cardColumn).apply {
            resizeWeight = 1.0
            isOneTouchExpandable = false
            // отступ слева от меню такой же, как между поиском и списком; снизу дерево доходит до края, как меню
            border = BorderFactory.createEmptyBorder(0, 6, 0, 0)
        }
        dbsPage.add(split, BorderLayout.CENTER)
        // ширина карточки изменилась (потянули разделитель): значения с переносом строятся заново под новую ширину
        cardPanel.addComponentListener(object : java.awt.event.ComponentAdapter() {
            override fun componentResized(e: java.awt.event.ComponentEvent) {
                if (kotlin.math.abs(cardPanel.width - lastCardWidth) > 24) { lastCardWidth = cardPanel.width; SwingUtilities.invokeLater { updateCard() } }
            }
        })
        updateCard()
        // слева разделы (как у Termius): базы, прокси, серверы, серверы БД, связка ключей, известные хосты (docs/ssh/servers-tunnels.md)
        ServerTiles.entries = { allEntries() }; ServerTiles.changed = { save(); updateCard() }
        val serversView = ServersView(windowOf, { allEntries() }, { save(); updateCard() }, { s, kind -> closeRegistry(); onOpenServer(s, kind) })
        val tunnelsPanel = TunnelsPanel(windowOf, { allEntries() }, { save(); updateCard() })
        val vpnPanel = VpnPanel(windowOf)
        // порядок разделов по зависимостям: прокси, серверы (выбирают прокси), на них туннели (проброс портов), серверы БД выбирают туннель или прокси, базы выбирают сервер БД
        val pages = JPanel(java.awt.CardLayout()).apply {
            add(dbsPage, "0"); add(serversView.proxiesPanel, "1"); add(serversView.serversPanel, "2"); add(tunnelsPanel, "3")
            add(serversView.dbServersPanel, "4"); add(serversView.keychainPanel, "5"); add(serversView.knownHostsPanel, "6"); add(vpnPanel, "7")
        }
        // пункты меню со значками тех же рисунков и цветов, что у плиток разделов
        // порядок пунктов: сначала серверы СУБД, затем базы (серверы настраивают до баз), потом остальные разделы; ключ это имя карточки страницы
        val navKeys = listOf("4", "0", "1", "7", "2", "3", "5", "6")
        val navIcons = listOf(
            TileIcon(TileGlyph.DATABASE, Color(0xDD7A1F)), TileIcon(TileGlyph.DATABASE, Color(0x3B7DD8)), TileIcon(TileGlyph.PROXY_SOCKS, Color(0xB5517F)), TileIcon(TileGlyph.SHIELD, Color(0x2F7D4F)), TileIcon(TileGlyph.SERVER, Color(0x1F5FA8)),
            TileIcon(TileGlyph.TUNNEL, Color(0x2E7D6B)), TileIcon(TileGlyph.KEY, Color(0x6B5BA6)), TileIcon(TileGlyph.SHIELD, Color(0x5E6B7A)),
        )
        val nav = javax.swing.JList(arrayOf(t("srv.nav.dbServers"), t("srv.nav.dbs"), t("srv.nav.proxies"), t("srv.nav.vpn"), t("srv.nav.servers"), t("srv.nav.tunnels"), t("srv.nav.keychain"), t("srv.nav.knownHosts"))).apply {
            selectionMode = javax.swing.ListSelectionModel.SINGLE_SELECTION
            border = BorderFactory.createEmptyBorder(8, 6, 8, 6)
            // три группы: серверы СУБД и базы, разделы настроек подключения, служебный раздел (известные хосты); перед второй и третьей зазор с тонкой линией
            val groupStarts = setOf(2, 7)
            val lineColor = javax.swing.UIManager.getColor("Component.borderColor") ?: Color.LIGHT_GRAY
            cellRenderer = object : javax.swing.DefaultListCellRenderer() {
                override fun getListCellRendererComponent(l: javax.swing.JList<*>?, v: Any?, i: Int, sel: Boolean, focus: Boolean): Component {
                    val label = super.getListCellRendererComponent(l, v, i, sel, false) as JLabel
                    label.border = BorderFactory.createEmptyBorder(0, 10, 0, 10)
                    label.icon = navIcons.getOrNull(i)
                    label.iconTextGap = 10
                    label.preferredSize = Dimension(label.preferredSize.width, 36)
                    return JPanel(BorderLayout()).apply {
                        isOpaque = false
                        if (i in groupStarts) add(object : JPanel() {
                            init { isOpaque = false; preferredSize = Dimension(10, 17) }
                            override fun paintComponent(g: java.awt.Graphics) {
                                g.color = lineColor
                                g.drawLine(10, height / 2, width - 10, height / 2)
                            }
                        }, BorderLayout.NORTH)
                        add(label, BorderLayout.CENTER)
                    }
                }
            }
            addListSelectionListener {
                if (it.valueIsAdjusting) return@addListSelectionListener
                if (selectedIndex < 0) return@addListSelectionListener
                val key = navKeys[selectedIndex]
                lastNavKey = key
                (pages.layout as java.awt.CardLayout).show(pages, key)
                if (key == "3") tunnelsPanel.refresh() else if (key == "7") vpnPanel.refresh() else if (key != "0") serversView.refreshAll()
            }
            // при первом открытии окна «Базы данных», дальше раздел, где были в последний раз
            selectedIndex = navKeys.indexOf(lastNavKey).coerceAtLeast(0)
        }
        // над меню такой же серый зазор, как внизу окна (полоса индикатора задач), иначе белое меню сливается с заголовком окна
        root.add(JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                add(nav, BorderLayout.CENTER)
                add(UpdateBadge(), BorderLayout.SOUTH)
                // рамка со всех сторон, как у дерева объектов базы
                border = BorderFactory.createLineBorder(javax.swing.UIManager.getColor("Component.borderColor") ?: Color.LIGHT_GRAY)
            }, BorderLayout.CENTER)
            border = BorderFactory.createEmptyBorder(4, 0, 0, 0)
            preferredSize = Dimension(200, 0)
        }, BorderLayout.WEST)
        root.add(pages, BorderLayout.CENTER)
        // база, с которой работали: открытая сейчас, иначе последняя по подключению
        fun lastNode() = (projectEntry ?: recentEntries().firstOrNull())?.let { registryNode(it) }
        // Esc сначала скрывает список недавних, потом очищает поиск, потом закрывает окно (во встроенном реестре окна нет: только первые два)
        val escape = {
            if (recentPopup.isVisible) hideRecent() else if (searchField.text.isNotEmpty()) searchField.text = "" else if (dialog != null) closeRegistry()
        }
        if (dialog == null) {
            inlineOpen = open
            owner.rootPane.defaultButton = open
            root.registerKeyboardAction({ escape() }, javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
            registryWarm = false
            arrangeRegistry = {
                // размер даёт главное окно: делим после раскладки
                SwingUtilities.invokeLater {
                    root.validate()
                    split.setDividerLocation(maxOf(300, split.width - 340))
                    lastCardWidth = cardPanel.width
                    updateCard()
                    lastNode()?.let { node ->
                        val path = TreePath(node.path)
                        registryTree.selectionPath = path
                        centerInView(registryTree, path)
                    }
                    focusInlineRegistry()
                }
            }
            return root
        }
        dialog.contentPane = root
        dialog.rootPane.defaultButton = open
        dialog.rootPane.registerKeyboardAction({ escape() }, javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), JComponent.WHEN_IN_FOCUSED_WINDOW)
        restoreRegistryBounds(dialog)
        dialog.defaultCloseOperation = javax.swing.WindowConstants.DISPOSE_ON_CLOSE
        dialog.addComponentListener(object : java.awt.event.ComponentAdapter() {
            private fun remember() { if (dialog.isShowing) registryBoundsSnapshot = dialog.bounds }
            override fun componentResized(e: java.awt.event.ComponentEvent) = remember()
            override fun componentMoved(e: java.awt.event.ComponentEvent) = remember()
        })
        // первым фокус получает дерево (если есть выбранная база), а не поле поиска: иначе при открытии на миг выпадает список недавних баз
        dialog.focusTraversalPolicy = object : javax.swing.LayoutFocusTraversalPolicy() {
            private fun first(): Component = if (lastNode() != null) registryTree else searchField
            override fun getInitialComponent(window: java.awt.Window): Component = first()
            override fun getDefaultComponent(container: java.awt.Container): Component = first()
        }
        arrangeRegistry = {
            // у окна ещё нет родного окна, поэтому без addNotify validate ничего не делает; размер окна уже задан
            dialog.addNotify()
            dialog.validate()
            split.setDividerLocation(maxOf(300, split.width - 340))
            dialog.validate()
            lastCardWidth = cardPanel.width
            updateCard()
            lastNode()?.let { node ->
                val path = TreePath(node.path)
                registryTree.selectionPath = path
                centerInView(registryTree, path)
            }
        }
        dialog.addWindowFocusListener(object : java.awt.event.WindowAdapter() {
            override fun windowGainedFocus(e: java.awt.event.WindowEvent) {
                // фокус запрошен в windowOpened и дойдёт до дерева следом (тогда режим гасится по его focusGained); если он ушёл в другое поле, по таймеру
                javax.swing.Timer(250) { endRegistryWarm() }.apply { isRepeats = false; start() }
            }
        })
        dialog.addWindowListener(object : java.awt.event.WindowAdapter() {
            override fun windowOpened(e: java.awt.event.WindowEvent) {
                // фокус в дереве на выбранной базе; если базы нет, в поле поиска (список недавних при этом не показывается: показывать нечего)
                if (lastNode() != null) registryTree.requestFocusInWindow() else searchField.requestFocusInWindow()
            }
            override fun windowClosed(e: java.awt.event.WindowEvent) {
                registryBoundsSnapshot?.let { SettingsStore.rememberRegistryBounds(it) }
                if (registryDialog === dialog) registryDialog = null
            }
        })
        return dialog
    }

    /** Размер и положение окна баз: прежние, если они ещё на экране, иначе по умолчанию по центру окна приложения. */
    private fun restoreRegistryBounds(dialog: javax.swing.JDialog) {
        val parts = SettingsStore.current.registryBounds.split(',').mapNotNull { it.trim().toIntOrNull() }
        if (parts.size == 4 && parts[2] >= 480 && parts[3] >= 360) {
            val rect = java.awt.Rectangle(parts[0], parts[1], parts[2], parts[3])
            val onScreen = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.any {
                val visible = it.defaultConfiguration.bounds.intersection(rect)
                visible.width >= 200 && visible.height >= 100
            }
            if (onScreen) { dialog.bounds = rect; return }
        }
        // по умолчанию просторнее: слева меню разделов, дереву баз нужна ширина (имя, адрес и файл в одной строке); не больше 85% экрана
        val screen = java.awt.Toolkit.getDefaultToolkit().screenSize
        dialog.size = Dimension(minOf(1240, (screen.width * 0.85).toInt()), minOf(760, (screen.height * 0.85).toInt()))
        dialog.setLocationRelativeTo(owner)
    }

    // ---------- поиск и открытие в окне баз ----------

    private fun matchesQuery(text: String, query: String) = query.lowercase().split(' ').filter { it.isNotEmpty() }.all { text.lowercase().contains(it) }

    private fun searchText(e: DbEntry) = "${e.name} ${Servers.hostOf(e)}:${Servers.portOf(e)} ${e.path} ${Servers.dbServer(e.dbServerId)?.name.orEmpty()}"

    private fun onSearchChanged() {
        searchQuery = searchField.text.trim()
        (registryCards.layout as java.awt.CardLayout).show(registryCards, if (searchQuery.isEmpty()) "tree" else "filtered")
        if (searchQuery.isNotEmpty()) { rebuildFiltered(); hideRecent() }
        else if (searchField.isFocusOwner) registryLayered()?.let { showRecent(it) }
        registryTree.repaint()
    }

    private var searchWired = false

    /** Слушатели поля поиска и списка последних баз ставятся один раз: поле и список общие для всех показов окна. */
    private fun wireSearchOnce() {
        if (searchWired) return
        searchWired = true
        searchField.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = onSearchChanged()
            override fun removeUpdate(e: DocumentEvent) = onSearchChanged()
            override fun changedUpdate(e: DocumentEvent) = Unit
        })
        searchField.addKeyListener(object : java.awt.event.KeyAdapter() {
            override fun keyPressed(e: java.awt.event.KeyEvent) {
                when (e.keyCode) {
                    java.awt.event.KeyEvent.VK_DOWN -> {
                        if (recentPopup.isVisible) moveRecent(1) else focusVisibleTree()
                        e.consume()
                    }
                    java.awt.event.KeyEvent.VK_UP -> if (recentPopup.isVisible) { moveRecent(-1); e.consume() }
                    java.awt.event.KeyEvent.VK_ENTER -> {
                        val recent = if (recentPopup.isVisible) recentList.selectedValue else null
                        if (recent != null) chooseRecent(recent) else openChosen()
                        e.consume()
                    }
                }
            }
        })
        searchField.addFocusListener(object : java.awt.event.FocusAdapter() {
            override fun focusGained(e: java.awt.event.FocusEvent) { registryLayered()?.let { showRecent(it) } }
            override fun focusLost(e: java.awt.event.FocusEvent) = hideRecent()
        })
        setUpRecentContent()
    }

    // ---------- последние базы под полем поиска ----------

    private fun setUpRecentContent() {
        recentList.cellRenderer = object : javax.swing.DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: javax.swing.JList<*>, value: Any?, index: Int, selected: Boolean, focus: Boolean): Component {
                super.getListCellRendererComponent(list, value, index, selected, false)
                val e = value as? DbEntry ?: return this
                icon = Icons.database(connections.containsKey(e), e.color?.let { c -> runCatching { Color.decode(c) }.getOrNull() })
                val file = e.path.substringAfterLast('/').substringAfterLast('\\')
                val detail = e.serverLabel + if (file.isNotEmpty()) "  ·  $file" else ""
                val name = e.name.replace("&", "&amp;").replace("<", "&lt;")
                val shown = if (connections.containsKey(e)) "<b>$name</b>" else name
                text = "<html><nobr>$shown&nbsp;&nbsp;<font color='#6F7580'>${detail.replace("&", "&amp;").replace("<", "&lt;")}</font></nobr></html>"
                border = BorderFactory.createEmptyBorder(0, 8, 0, 8)
                return this
            }
        }
        recentPopup.removeAll()
        recentPopup.add(JLabel(t("registry.recent")).apply {
            foreground = Color.GRAY
            font = font.deriveFont(12f)
            border = BorderFactory.createEmptyBorder(6, 10, 2, 10)
        }, BorderLayout.NORTH)
        recentPopup.add(recentList, BorderLayout.CENTER)
        recentList.addMouseMotionListener(object : java.awt.event.MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) { val i = recentList.locationToIndex(e.point); if (i >= 0 && recentList.getCellBounds(i, i)?.contains(e.point) == true) recentList.selectedIndex = i }
        })
        recentList.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val i = recentList.locationToIndex(e.point)
                if (i >= 0 && recentList.getCellBounds(i, i)?.contains(e.point) == true) { chooseRecent(recentModel.getElementAt(i)) }
            }
        })
    }

    /** Последние [recentCount] баз по времени подключения (только те, к которым подключались). */
    private fun recentEntries(): List<DbEntry> = allEntries().filter { it.lastConnected > 0 }.sortedByDescending { it.lastConnected }.take(recentCount)

    /** Слой для списка недавних: окно баз или, если реестр встроен, слой главного окна. */
    private fun registryLayered(): javax.swing.JLayeredPane? = registryDialog?.layeredPane ?: if (registryInline) owner.layeredPane else null

    private fun showRecent(layered: javax.swing.JLayeredPane) {
        // пока окно только открывается, список не показывается: фокус мог на миг попасть в поле поиска, а потом уйти в дерево, и список мигал бы
        if (registryWarm) return
        if (searchField.text.isNotEmpty()) return hideRecent()
        val entries = recentEntries()
        if (entries.isEmpty()) return hideRecent()
        recentModel.clear()
        entries.forEach { recentModel.addElement(it) }
        recentList.clearSelection()
        val origin = SwingUtilities.convertPoint(searchField.parent, searchField.x, searchField.y + searchField.height, layered)
        val height = 26 + entries.size * recentList.fixedCellHeight + 2
        recentPopup.setBounds(origin.x, origin.y, searchField.width, height)
        recentPopup.isVisible = true
        layered.repaint()
    }

    /**
     * Выбор в списке недавних: открытая база сразу становится рабочей; закрытая только выделяется в дереве (подключение может быть долгим,
     * окно при этом не должно зависать): подключит Enter, двойной щелчок, «Открыть» или ссылка в карточке.
     */
    private fun chooseRecent(entry: DbEntry) {
        hideRecent()
        if (connections.containsKey(entry)) return openFromRegistry(entry)
        registryNode(entry)?.let { node ->
            val path = TreePath(node.path)
            registryTree.selectionPath = path
            registryTree.requestFocusInWindow()
            SwingUtilities.invokeLater { centerInView(registryTree, path) }
        }
    }

    /** Прокручивает дерево так, чтобы строка [path] оказалась посередине окна (а не у самого края, где её режет полоса прокрутки), и сдвигает влево. */
    private fun centerInView(tree: JTree, path: TreePath) {
        val row = tree.getPathBounds(path) ?: return
        val viewport = tree.parent as? javax.swing.JViewport ?: return
        val y = (row.y + row.height / 2 - viewport.height / 2).coerceIn(0, maxOf(0, tree.height - viewport.height))
        viewport.viewPosition = java.awt.Point(0, y)
    }

    private fun hideRecent() {
        if (recentPopup.isVisible) { recentPopup.isVisible = false; recentPopup.parent?.repaint() }
    }

    private fun moveRecent(delta: Int) {
        val n = recentModel.size()
        if (n == 0) return
        recentList.selectedIndex = if (recentList.selectedIndex < 0) (if (delta > 0) 0 else n - 1) else (recentList.selectedIndex + delta).coerceIn(0, n - 1)
    }

    /** Копия реестра только с подходящими базами; папки остаются, если в них есть подходящее (или совпало имя папки: тогда всё содержимое). */
    private fun rebuildFiltered() {
        val q = searchQuery
        fun copyAll(n: DefaultMutableTreeNode): DefaultMutableTreeNode = DefaultMutableTreeNode(n.userObject, n.userObject !is DbEntry).also { c -> childrenOf(n).forEach { c.add(copyAll(it)) } }
        fun copy(n: DefaultMutableTreeNode): DefaultMutableTreeNode? = when (val obj = n.userObject) {
            is DbEntry -> if (matchesQuery(searchText(obj), q)) DefaultMutableTreeNode(obj, false) else null
            is FolderEntry -> if (matchesQuery(obj.name, q)) copyAll(n) else {
                val kids = childrenOf(n).mapNotNull { copy(it) }
                if (kids.isEmpty()) null else DefaultMutableTreeNode(obj, true).also { c -> kids.forEach { c.add(it) } }
            }
            else -> null
        }
        val root = DefaultMutableTreeNode("filtered")
        childrenOf(rootNode).mapNotNull { copy(it) }.forEach { root.add(it) }
        filteredModel.setRoot(root)
        var i = 0
        while (i < filteredTree.rowCount) { filteredTree.expandRow(i); i++ }
        firstDbNode(root)?.let { filteredTree.selectionPath = TreePath(it.path); filteredTree.scrollPathToVisible(TreePath(it.path)) }
    }

    private fun firstDbNode(n: DefaultMutableTreeNode): DefaultMutableTreeNode? =
        if (n.userObject is DbEntry) n else childrenOf(n).firstNotNullOfOrNull { firstDbNode(it) }

    /** Настоящий узел реестра для узла отфильтрованной копии (копии содержат те же записи). */
    private fun realNode(copy: DefaultMutableTreeNode): DefaultMutableTreeNode? {
        val target = copy.userObject
        return rootNode.depthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }.firstOrNull { it.userObject === target }
    }

    private fun focusVisibleTree() {
        val t = if (searchQuery.isEmpty()) registryTree else filteredTree
        t.requestFocusInWindow()
        if (t.selectionCount == 0 && t.rowCount > 0) t.setSelectionRow(0)
    }

    /** «Открыть» и Enter: выбранную базу; в поиске, если выбрана папка, первую найденную. */
    private fun openChosen() {
        val chosen = registrySelected()?.userObject as? DbEntry
            ?: (if (searchQuery.isNotEmpty()) firstDbNode(filteredModel.root as DefaultMutableTreeNode)?.userObject as? DbEntry else null)
        chosen?.let { openFromRegistry(it) }
    }

    // ---------- раскрытые папки реестра ----------

    private fun restoreFolderExpansion() {
        restoringRegistry = true
        try {
            val folders = rootNode.depthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }.filter { it.userObject is FolderEntry }
            folders.filter { (it.userObject as FolderEntry).expanded }.forEach { registryTree.expandPath(TreePath(it.path)) }
            // раскрытие вложенной папки раскрывает и родителей: у свёрнутых состояние возвращается вторым проходом
            folders.filter { !(it.userObject as FolderEntry).expanded }.forEach { registryTree.collapsePath(TreePath(it.path)) }
        } finally { restoringRegistry = false }
    }

    /** Развернуть или свернуть все папки: в реестре (и запомнить), а при поиске в отфильтрованном списке. */
    private fun setAllFolders(open: Boolean) {
        if (searchQuery.isNotEmpty()) {
            if (open) { var i = 0; while (i < filteredTree.rowCount) { filteredTree.expandRow(i); i++ } }
            else for (i in filteredTree.rowCount - 1 downTo 0) filteredTree.collapseRow(i)
            return
        }
        restoringRegistry = true
        try {
            val folders = rootNode.depthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }.filter { it.userObject is FolderEntry }
            // порядок обхода: вложенные папки раньше своих родителей. Сворачивание вложенной папки при свёрнутом родителе снова раскрыло бы родителя
            folders.forEach { if (open) registryTree.expandPath(TreePath(it.path)) else registryTree.collapsePath(TreePath(it.path)) }
            folders.forEach { (it.userObject as FolderEntry).expanded = open }
        } finally { restoringRegistry = false }
        save()
    }

    // ---------- карточка выбранной базы ----------

    private fun updateCard() {
        cardPanel.removeAll()
        val node = registrySelected()
        openButton?.isVisible = node?.userObject is DbEntry || (node == null && searchQuery.isNotEmpty())
        fun at(c: Component, y: Int, span: Int = 2, top: Int = 0) =
            cardPanel.add(c.also { it.minimumSize = Dimension(0, it.minimumSize.height) }, GridBagConstraints().apply { gridx = 0; gridy = y; gridwidth = span; anchor = GridBagConstraints.NORTHWEST; fill = GridBagConstraints.HORIZONTAL; weightx = 1.0; insets = Insets(top, 0, 0, 0) })
        when (val obj = node?.userObject) {
            is DbEntry -> fillDbCard(obj, node, ::at)
            is FolderEntry -> {
                val dbs = allDbNodes(node).map { it.userObject as DbEntry }
                val folderIcon = JLabel(Icons.folder(true)).apply { border = BorderFactory.createEmptyBorder(0, 6, 0, 6) }
                at(propertiesHeader(folderIcon, JLabel(obj.name).apply { font = font.deriveFont(Font.BOLD, 18f); minimumSize = Dimension(0, preferredSize.height) }, node), 0)
                at(JLabel(t("registry.card.folder", dbs.size, dbs.count { connections.containsKey(it) })).apply { foreground = Color.GRAY }, 1, top = 6)
            }
            else -> at(JLabel("<html><body style='width:240px'>${t("registry.card.hint")}</body></html>").apply { foreground = Color.GRAY }, 0)
        }
        // всё прижато вверх
        cardPanel.add(JPanel(), GridBagConstraints().apply { gridx = 0; gridy = 100; weighty = 1.0 })
        cardPanel.border = BorderFactory.createEmptyBorder(16, 16, 16, 16)
        cardPanel.revalidate()
        cardPanel.repaint()
        // прокрутка карточки всегда с начала (иначе при пересборке она могла остаться посередине)
        SwingUtilities.invokeLater { (cardPanel.parent as? javax.swing.JViewport)?.viewPosition = java.awt.Point(0, 0) }
    }

    private fun connectingText(e: DbEntry): String {
        val progress = connecting[e]?.progress
        progress?.preparing?.let { return t("vpn.state.preparing", it.what, it.seconds()) }
        return t("registry.card.connectingTimer", progress?.watch?.seconds() ?: 0, ConnectGuard.seconds)
    }

    /** Крутилка в строке и в карточке, пока идёт подключение; останавливается, когда подключений не осталось. */
    private val connectAnim = Timer(110) {
        if (connecting.isEmpty()) {
            (connectAnimStop)()
            return@Timer
        }
        spinnerPhase = (spinnerPhase + 1) % 8
        registryTree.repaint()
        filteredTree.repaint()
        val label = cardConnectLabel
        val entry = cardConnectEntry
        if (label != null && entry != null) applyStateText(label, entry)
    }
    private val connectAnimStop: () -> Unit = { connectAnim.stop(); registryTree.repaint(); filteredTree.repaint(); updateCard() }

    private fun fillDbCard(e: DbEntry, node: DefaultMutableTreeNode, at: (Component, Int, Int, Int) -> Unit) {
        val connected = connections.containsKey(e)
        val connectingNow = connecting.containsKey(e)
        val color = e.color?.let { c -> runCatching { Color.decode(c) }.getOrNull() }
        // заголовок: значок базы (при наведении превращается в «копировать» и кладёт строку подключения в буфер), имя, справа значок «Свойства»
        val dbIcon = JButton(Icons.database(false, color)).apply {
            rolloverIcon = Icons.action("copy")
            isRolloverEnabled = true
            toolTipText = t("registry.card.copy.tip")
            isFocusable = false
            putClientProperty(FlatClientProperties.BUTTON_TYPE, FlatClientProperties.BUTTON_TYPE_TOOLBAR_BUTTON)
            // без левого отступа: значок стоит у левого края карточки, как строки ниже
            margin = Insets(2, 0, 2, 4)
            addActionListener {
                java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection("${Servers.hostOf(e)}/${Servers.portOf(e)}:${e.path}"), null)
            }
        }
        val title = JLabel(e.name).apply { font = font.deriveFont(Font.BOLD, 18f); minimumSize = Dimension(0, preferredSize.height) }
        at(propertiesHeader(dbIcon, title, node), 0, 2, 0)
        // состояние и есть действие: «Подключить» (и перейти к базе), «Отключить», во время подключения «Отменить»
        val state = JButton().apply {
            isFocusable = false
            isBorderPainted = false
            isContentAreaFilled = false
            horizontalAlignment = javax.swing.SwingConstants.LEFT
            cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
            margin = Insets(0, 0, 0, 0)
            font = font.deriveFont(14f)
            toolTipText = t(if (connectingNow) "registry.card.cancel.tip" else if (connected) "registry.card.disconnect.tip" else "registry.card.connect.tip")
            addActionListener { if (connectingNow) cancelConnect(e) else if (connected) disconnect(e) else openFromRegistry(e) }
        }
        applyStateText(state, e)
        // пока идёт подключение, таймер обновляет крутилку и секунды в этой строке
        cardConnectLabel = if (connectingNow) state else null
        cardConnectEntry = if (connectingNow) e else null
        at(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { isOpaque = false; add(state) }, 1, 2, 4)
        var y = 2
        fun row(label: String, value: String?) {
            if (value.isNullOrBlank()) return
            cardPanel.add(JLabel(label).apply { foreground = Color.GRAY; font = font.deriveFont(12.5f) }, GridBagConstraints().apply {
                gridx = 0; gridy = y; gridwidth = 2; anchor = GridBagConstraints.NORTHWEST; insets = Insets(10, 0, 0, 0)
            })
            y++
            // значение под подписью на всю ширину карточки; длинный путь переносится по символам; его можно выделить и скопировать
            val avail = (cardPanel.width - 36).coerceAtLeast(80)
            val area = javax.swing.JTextArea(value).apply { isEditable = false; lineWrap = true; wrapStyleWord = false; isOpaque = false; border = null; font = font.deriveFont(14.5f); (caret as? javax.swing.text.DefaultCaret)?.updatePolicy = javax.swing.text.DefaultCaret.NEVER_UPDATE }
            val fm = area.getFontMetrics(area.font)
            val lines = maxOf(1, Math.ceil(fm.stringWidth(value).toDouble() / (avail - 8)).toInt())
            area.preferredSize = Dimension(avail, lines * fm.height + 2)
            area.minimumSize = Dimension(0, area.preferredSize.height)
            cardPanel.add(area, GridBagConstraints().apply { gridx = 0; gridy = y; gridwidth = 2; anchor = GridBagConstraints.NORTHWEST; fill = GridBagConstraints.HORIZONTAL; weightx = 1.0 })
            y++
        }
        row(t("registry.card.server"), "${Servers.hostOf(e)}:${Servers.portOf(e)}")
        Servers.dbServer(e.dbServerId)?.let { row(t("registry.card.dbServer"), it.name) }
        row(t("registry.card.tunnel"), Servers.routeText(e))
        row(t("registry.card.file"), e.path)
        row(t("registry.card.user"), Servers.loginUser(e))
        row(t("registry.card.charset"), e.charset)
        row(t("registry.card.engine"), Engines.byId(Servers.engineIdOf(e)).title)
        row(t("registry.card.version"), connections[e]?.let { "Firebird " + it.version.label })
        row(t("registry.card.mode"), listOfNotNull(if (e.readOnly) t("registry.card.readOnly") else null, if (e.editMode == EditMode.LAZY) t("registry.card.lazy") else null).joinToString(", "))
        row(t("registry.card.log"), e.logPath)
        row(
            t("registry.card.last"),
            if (e.lastConnected > 0) java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").format(java.time.LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(e.lastConnected), java.time.ZoneId.systemDefault()))
            else t("registry.card.never"),
        )
    }

    /** Строка заголовка карточки: [leading] (значок), [title] и справа значок «Свойства» узла [node]. */
    private fun propertiesHeader(leading: Component, title: JLabel, node: DefaultMutableTreeNode) = JPanel(BorderLayout(6, 0)).apply {
        isOpaque = false
        add(leading, BorderLayout.WEST)
        add(title, BorderLayout.CENTER)
        add(JButton(Icons.action("edit")).apply {
            toolTipText = t("menu.properties")
            isFocusable = false
            putClientProperty(FlatClientProperties.BUTTON_TYPE, FlatClientProperties.BUTTON_TYPE_TOOLBAR_BUTTON)
            margin = Insets(2, 4, 2, 0)
            addActionListener { editEntry(node) }
        }, BorderLayout.EAST)
    }

    /** Текст и значок строки состояния в карточке: состояние цветом и действие ссылкой (клик по строке выполняет его). */
    private fun applyStateText(button: javax.swing.AbstractButton, e: DbEntry) {
        val link = "#2675BF"
        // в узкой карточке ссылка действия переносится на вторую строку, чтобы не уходить за край
        val gap = if (cardPanel.width in 1..279) "<br>" else " &nbsp; "
        button.text = when {
            // строка короткая, чтобы «Отмена» не уезжала за край: что именно идёт и сколько, в подсказке
            connecting.containsKey(e) -> "<html><font color='#B35900'>${t("registry.card.connecting")}</font>$gap<font color='$link'><u>${t("registry.card.cancel")}</u></font></html>"
            connections.containsKey(e) -> "<html><font color='#2E7D32'>${t("registry.card.connected")}</font>$gap<font color='$link'><u>${t("registry.card.disconnect")}</u></font></html>"
            else -> "<html><font color='#6F7580'>${t("registry.card.notConnected")}</font>$gap<font color='$link'><u>${t("registry.card.connect")}</u></font></html>"
        }
        if (connecting.containsKey(e)) button.toolTipText = "<html>${connectingText(e)}<br>${t("registry.card.cancel.tip")}</html>"
        button.icon = when {
            connecting.containsKey(e) -> Icons.spinner(spinnerPhase, tint = RunStripe.accentFor(e))
            connections.containsKey(e) -> Icons.dot(Color(0x2E7D32))
            else -> Icons.dot(Color(0x6F7580))
        }
        button.iconTextGap = 2
    }

    private fun rememberFolder(e: javax.swing.event.TreeExpansionEvent, open: Boolean) {
        if (restoringRegistry) return
        val folder = (e.path.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? FolderEntry ?: return
        if (folder.expanded != open) { folder.expanded = open; save() }
    }

    /** Закрывает окно баз и возвращает фокус главному окну (иначе в полноэкранном режиме он остаётся на другом рабочем столе). */
    private fun closeRegistry() {
        registryDialog?.dispose()
        registryDialog = null
        owner.toFront()
        owner.requestFocus()
    }

    /** Из окна баз: закрыть окно и открыть базу как проект (с подключением). */
    private fun openFromRegistry(entry: DbEntry) {
        // окно закрывается после успешного подключения: при ошибке или отказе от пароля оно остаётся
        if (connections.containsKey(entry)) {
            closeRegistry()
            showProject(entry)
        } else {
            connect(entry) {
                closeRegistry()
                showProject(entry)
            }
        }
    }

    /** Закрыть базу (отключиться): вкладки базы закрываются, при несохранённых изменениях спрашивается подтверждение. */
    fun disconnectEntry(entry: DbEntry) = disconnect(entry)

    fun reconnectEntry(entry: DbEntry) = reconnect(entry)

    fun disconnectCurrent() { projectEntry?.let { disconnect(it) } }

    /** Родитель для диалогов: окно баз, пока оно показано (иначе его модальность перекрыла бы диалог), иначе главное окно. */
    private val dialogOwner: java.awt.Component get() = pickDialog?.takeIf { it.isVisible } ?: registryDialog?.takeIf { it.isVisible } ?: owner

    private var pickDialog: javax.swing.JDialog? = null

    /**
     * Окно выбора базы из реестра (для сравнения и подобного): то же дерево с папками, можно зарегистрировать новую базу или
     * изменить свойства выбранной. Подключать базу не нужно. Возвращает выбранную запись или null при отмене.
     */
    fun pickDatabase(parent: java.awt.Window?, initial: DbEntry?): DbEntry? {
        val pick = JTree(model).apply {
            isRootVisible = false
            showsRootHandles = true
            selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
            cellRenderer = Renderer()
            rowHeight = 22
        }
        fun expandAll() { var i = 0; while (i < pick.rowCount) { pick.expandRow(i); i++ } }
        expandAll()
        fun nodeOf(e: DbEntry?) = e?.let { x -> allDbNodes().firstOrNull { it.userObject === x } }
        fun select(node: DefaultMutableTreeNode?) {
            expandAll()
            node?.let { pick.selectionPath = TreePath(it.path); pick.scrollPathToVisible(TreePath(it.path)) }
        }
        select(nodeOf(initial))
        fun selectedNode() = pick.lastSelectedPathComponent as? DefaultMutableTreeNode
        fun selectedEntry() = selectedNode()?.userObject as? DbEntry
        var result: DbEntry? = null
        val dialog = javax.swing.JDialog(Ui.modalOwner(parent ?: owner), t("explorer.pickDatabase"), java.awt.Dialog.ModalityType.APPLICATION_MODAL)
        pickDialog = dialog
        val choose = JButton(t("explorer.choose")).apply { addActionListener { selectedEntry()?.let { result = it; dialog.dispose() } } }
        val buttons = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 6, 6)).apply {
            add(JButton(t("menu.registerDb")).apply { addActionListener { registerDb(selectedNode()); select(lastInserted) } })
            add(JButton(t("menu.properties")).apply { addActionListener { selectedNode()?.takeIf { it.userObject is DbEntry }?.let { editEntry(it); select(it) } } })
            add(choose)
            add(JButton(t("common.cancel")).apply { addActionListener { dialog.dispose() } })
        }
        dialog.contentPane.layout = BorderLayout()
        dialog.contentPane.add(JScrollPane(pick), BorderLayout.CENTER)
        dialog.contentPane.add(buttons, BorderLayout.SOUTH)
        dialog.rootPane.defaultButton = choose
        pick.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) { if (e.clickCount == 2 && SwingUtilities.isLeftMouseButton(e)) choose.doClick() }
        })
        dialog.rootPane.registerKeyboardAction({ dialog.dispose() }, javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), JComponent.WHEN_IN_FOCUSED_WINDOW)
        dialog.size = Dimension(480, 520)
        dialog.defaultCloseOperation = javax.swing.WindowConstants.DISPOSE_ON_CLOSE
        dialog.setLocationRelativeTo(parent ?: owner)
        dialog.isVisible = true
        pickDialog = null
        return result
    }

    /** Новый редактор скриптов (структура скрипта, выполнение с продолжением после ошибки). */
    fun newScript(text: String? = null) = newEditor(selectedNode(), text, script = true)

    // ---------- дерево ----------

    // у неподключённой базы раскрывать нечего: узел не показывает стрелку, пока не подключён и не получил категории
    private fun nodeFor(e: Entry): DefaultMutableTreeNode = DefaultMutableTreeNode(e, e !is DbEntry).also { n ->
        if (e is FolderEntry) e.children.forEach { n.add(nodeFor(it)) }
    }

    /** Добавляет перенесённые записи в корень реестра; папка с таким же именем дополняется, а не дублируется. */
    fun addImported(items: List<Entry>) {
        fun merge(parent: DefaultMutableTreeNode, list: List<Entry>) {
            for (e in list) {
                val same = (e as? FolderEntry)?.let { f -> childrenOf(parent).firstOrNull { (it.userObject as? FolderEntry)?.name == f.name } }
                if (same != null) merge(same, e.children) else parent.add(nodeFor(e))
            }
        }
        ServerMigration.assign(RegistryStore.entries(items))
        merge(rootNode, items)
        model.reload()
        restoreFolderExpansion()
        rebuildFiltered()
        save()
    }

    private fun childrenOf(n: DefaultMutableTreeNode) = (0 until n.childCount).map { n.getChildAt(it) as DefaultMutableTreeNode }

    private fun entriesOf(parent: DefaultMutableTreeNode): MutableList<Entry> =
        childrenOf(parent).mapNotNull { n ->
            when (val e = n.userObject) {
                is FolderEntry -> e.also { it.children.clear(); it.children.addAll(entriesOf(n)) }
                is DbEntry -> e
                else -> null
            }
        }.toMutableList()

    private fun save() {
        try {
            RegistryStore.save(Registry(entriesOf(rootNode)))
        } catch (e: Exception) {
            showError(t("explorer.saveFailed", e.message))
        }
    }

    /** Выделенный узел дерева объектов открытой базы. */
    private fun selectedNode() = tree.lastSelectedPathComponent as? DefaultMutableTreeNode

    /** Выделенный узел реестра баз (в окне «Базы данных»). */
    private fun registrySelected(): DefaultMutableTreeNode? =
        if (searchQuery.isNotEmpty()) (filteredTree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.let { realNode(it) }
        else registryTree.lastSelectedPathComponent as? DefaultMutableTreeNode

    private fun ownerNode(node: DefaultMutableTreeNode?): DefaultMutableTreeNode? {
        var n = node
        while (n != null && n.userObject !is DbEntry) n = n.parent as? DefaultMutableTreeNode
        return n
    }

    /** Папка (или корень), в которую попадёт новый элемент при выделенном [node]. */
    private fun containerNode(node: DefaultMutableTreeNode?): DefaultMutableTreeNode {
        var n = node ?: return rootNode
        while (n !== rootNode && n.userObject !is FolderEntry) n = n.parent as? DefaultMutableTreeNode ?: return rootNode
        return n
    }

    private var lastInserted: DefaultMutableTreeNode? = null

    private fun insertEntry(container: DefaultMutableTreeNode, entry: Entry) {
        val node = nodeFor(entry)
        lastInserted = node
        model.insertNodeInto(node, container, container.childCount)
        registryTree.expandPath(TreePath(container.path))
        registryTree.selectionPath = TreePath(node.path)
        registryTree.scrollPathToVisible(TreePath(node.path))
        save()
    }

    // ---------- действия ----------

    private fun newFolder(at: DefaultMutableTreeNode?) {
        val name = JOptionPane.showInputDialog(dialogOwner, t("explorer.folderName"), t("menu.newFolder.title"), JOptionPane.PLAIN_MESSAGE)?.trim()
        if (name.isNullOrEmpty()) return
        insertEntry(containerNode(at), FolderEntry(name))
    }

    /** Копия записи базы: форма регистрации с заполненными значениями образца, запись ложится в ту же папку. */
    private fun cloneDb(node: DefaultMutableTreeNode) {
        val from = node.userObject as? DbEntry ?: return
        val entry = editDb(null, template = from) ?: return
        entry.tableTemplate = from.tableTemplate
        insertEntry(containerNode(node), entry)
    }

    private fun registerDb(at: DefaultMutableTreeNode?) {
        val entry = editDb(null) ?: return
        insertEntry(containerNode(at), entry)
    }

    /** Пароль и размер страницы из последнего диалога [editDb] (в записи пароль хранится только при галочке «сохранить»). */
    private var dialogPassword = ""
    private var dialogPageSize = 8192
    private var dialogDbCharset = "UTF8"

    private fun createDb(at: DefaultMutableTreeNode?) {
        val entry = editDb(null, creating = true) ?: return
        if (!SecretStore.app.has(entry.secretId)) sessionPasswords[entry] = dialogPassword
        insertEntry(containerNode(at), entry)
    }

    fun createDb() = createDb(registrySelected())

    private fun editEntry(node: DefaultMutableTreeNode) {
        when (val e = node.userObject) {
            is FolderEntry -> {
                val name = JOptionPane.showInputDialog(dialogOwner, t("explorer.folderName"), e.name)?.trim()
                if (name.isNullOrEmpty()) return
                e.name = name
            }
            is DbEntry -> {
                val txBefore = e.txData to e.txScript
                editDb(e) ?: return
                if (connections.containsKey(e)) {
                    hint(t("explorer.reconnectNeeded"))
                    // новые параметры транзакций действуют на соединения, открытые после правки: открытые переоткрываются
                    if (txBefore != (e.txData to e.txScript)) {
                        connections[e]?.let { it.txData = e.txData; it.txScript = e.txScript }
                        actions.reopenConnections(e)
                    }
                }
                onEntryEdited(e)
            }
            else -> return
        }
        model.nodeChanged(node)
        save()
    }

    private fun deleteEntry(node: DefaultMutableTreeNode) {
        val dbs = mutableListOf<DbEntry>()
        fun collect(n: DefaultMutableTreeNode) {
            when (val e = n.userObject) {
                is DbEntry -> dbs += e
                is FolderEntry -> childrenOf(n).forEach(::collect)
            }
        }
        collect(node)
        val text = when (val e = node.userObject) {
            is FolderEntry -> t("explorer.delete.folder", e.name, dbs.size)
            else -> t("explorer.delete.db", (node.userObject as DbEntry).name)
        } + "\n" + t("explorer.delete.note")
        if (JOptionPane.showConfirmDialog(dialogOwner, text, t("explorer.delete.title"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
        if (dbs.any { connections.containsKey(it) && !canClose(it) }) return
        dbs.forEach {
            connections.remove(it)?.let { d -> runCatching { d.close() } }
            objectData.remove(it)
            projectModels.remove(it)
            expandedKinds.remove(it)
            if (projectEntry === it) projectEntry = null
            actions.disconnected(it)
        }
        if (projectEntry == null) tree.model = emptyModel
        model.removeNodeFromParent(node)
        save()
    }

    private fun registryNode(entry: DbEntry): DefaultMutableTreeNode? = allDbNodes().firstOrNull { it.userObject === entry }

    private fun connect(entry: DbEntry, onConnected: (() -> Unit)? = null) {
        if (connections.containsKey(entry)) return run { onConnected?.invoke() }
        // повторный щелчок во время подключения: старая попытка (возможно, зависшая) отменяется, начинается новая
        connecting[entry]?.let { old ->
            old.cancelled = true
            old.worker?.cancel(true)
            connecting.remove(entry)
        }
        val password = passwordFor(entry) ?: askPassword(entry) ?: return
        val seconds = ConnectGuard.seconds
        val attempt = Attempt()
        registryNode(entry)?.let { model.nodeChanged(it) }
        // подключение это только открытие соединения: список объектов для дерева читается следом отдельно (refresh), и его ошибка
        // не рвёт подключение
        val worker = object : SwingWorker<Db, Unit>() {
            override fun doInBackground(): Db = ConnectGuard.run(seconds, attempt.progress) { Db(entry.profile(password), entry.name) }

            override fun done() {
                if (attempt.cancelled) {
                    // заменена новой попыткой: если подключение всё же удалось, оно не нужно
                    runCatching { get().close() }
                    return
                }
                connecting.remove(entry)
                val node = registryNode(entry)
                node?.let { model.nodeChanged(it) }
                try {
                    val d = get()
                    if (node == null) return d.close() // запись удалили, пока шло подключение
                    connections[entry] = d
                    d.onLossChanged = { reason -> SwingUtilities.invokeLater { if (connections[entry] === d) actions.lossChanged(entry, reason) } }
                    entry.lastConnected = System.currentTimeMillis()
                    save()
                    if (!SecretStore.app.has(entry.secretId)) sessionPasswords[entry] = password
                    refresh(entry, quiet = true) // actions.connected (вкладки рабочего стола) вызовет, когда объекты загружены
                    onConnected?.invoke()
                } catch (e: Exception) {
                    showError((e.cause ?: e).message ?: e.toString())
                }
            }
        }
        attempt.worker = worker
        connecting[entry] = attempt
        if (!connectAnim.isRunning) connectAnim.start()
        worker.execute()
    }

    /** Отменяет идущее подключение (кнопка в карточке базы): ожидание прекращается, база остаётся неподключённой. */
    private fun cancelConnect(entry: DbEntry) {
        val attempt = connecting.remove(entry) ?: return
        attempt.cancelled = true
        attempt.worker?.cancel(true)
        registryNode(entry)?.let { model.nodeChanged(it) }
    }

    private val reconnectingEntries = HashSet<DbEntry>()

    /**
     * Переподключение после потери связи ([Db.reconnect]): вкладки остаются на месте, их соединения открываются заново при следующей работе,
     * дерево перечитывается. Отказ (связи всё ещё нет) оставляет базу потерянной.
     */
    fun reconnect(entry: DbEntry) {
        val d = connections[entry] ?: return
        if (!reconnectingEntries.add(entry)) return
        actions.reconnecting(entry, true)
        object : SwingWorker<Unit, Unit>() {
            override fun doInBackground() = d.reconnect()

            override fun done() {
                reconnectingEntries.remove(entry)
                actions.reconnecting(entry, false)
                if (connections[entry] !== d) return
                try {
                    get()
                    actions.lossChanged(entry, null)
                    actions.reconnected(entry)
                    refresh(entry, quiet = true)
                } catch (e: Exception) {
                    showError((e.cause ?: e).message ?: e.toString())
                }
            }
        }.execute()
    }

    private fun disconnect(entry: DbEntry) {
        if (!canClose(entry)) return
        teardown(entry, quiet = false)
    }

    /**
     * Убирает соединение и всё, что на нём построено. [abort]: соединение, возможно, повисло, поэтому закрывается в отдельном потоке
     * (закрытие сокета заодно прерывает зависшее чтение).
     */
    private fun teardown(entry: DbEntry, quiet: Boolean, abort: Boolean = false) {
        connections.remove(entry)?.let { d ->
            if (abort) Thread({ runCatching { d.close() } }, "abort-connection").apply { isDaemon = true }.start() else runCatching { d.close() }
        }
        objectData.remove(entry)
        projectModels.remove(entry)
        expandedKinds.remove(entry)
        if (loadingTree.remove(entry)) onLoadingChanged()
        registryNode(entry)?.let { model.nodeChanged(it) }
        actions.disconnected(entry)
        if (projectEntry === entry) {
            projectEntry = null
            val next = connections.keys.firstOrNull()
            if (next != null) showProject(next) else { tree.model = emptyModel; onProjectChanged(null) }
        }
    }

    private val refreshing = HashSet<DbEntry>()
    private val refreshAgain = HashSet<DbEntry>()

    /**
     * Читает список объектов базы и строит дерево. Первое чтение (после подключения или после неудачи) показывает в дереве «загрузка…»
     * или причину ошибки с повтором, не трогая подключение; ошибка обновления уже построенного дерева показывается окном.
     */
    private fun refresh(entry: DbEntry, quiet: Boolean = false) {
        val d = connections[entry] ?: return
        // Скрипт из нескольких DDL просит обновить дерево после каждого оператора: одновременные загрузки сливаются в одну повторную.
        if (!refreshing.add(entry)) { refreshAgain += entry; return }
        val firstLoad = objectData[entry] == null
        if (firstLoad) {
            showNote(entry, TreeNote(t("explorer.treeLoading"), failed = false))
            loadingTree += entry
            onLoadingChanged()
        }
        object : SwingWorker<List<CategoryData>, Unit>() {
            override fun doInBackground() = ConnectGuard.limit { d.objects() }

            override fun done() {
                refreshing.remove(entry)
                if (loadingTree.remove(entry)) onLoadingChanged()
                try {
                    if (connections[entry] === d) finishLoad(entry) { get() }
                } finally {
                    if (refreshAgain.remove(entry)) refresh(entry, quiet)
                }
            }

            private fun finishLoad(entry: DbEntry, result: () -> List<CategoryData>) {
                try {
                    val objects = result()
                    val first = objectData[entry] == null
                    showObjects(entry, objects)
                    if (first) actions.connected(entry)
                } catch (e: Exception) {
                    val cause = e.cause ?: e
                    val message = cause.message ?: cause.toString()
                    d.noteFailure(cause)
                    when {
                        // чтение повисло: оно держит служебное соединение, повтор на нём встал бы в очередь, поэтому база отключается
                        cause is LoadTimeoutException && objectData[entry] == null -> {
                            teardown(entry, quiet = true, abort = true)
                            showError(message)
                        }
                        objectData[entry] == null -> showNote(entry, TreeNote(t("explorer.treeFailed", message), failed = true))
                        else -> showError(message)
                    }
                }
            }
        }.execute()
    }

    /** Заменяет содержимое дерева базы одной строкой-пояснением (пока нет списка объектов). */
    private fun showNote(entry: DbEntry, note: TreeNote) {
        val projectModel = projectModels.getOrPut(entry) { DefaultTreeModel(DefaultMutableTreeNode(entry), true) }
        val root = projectModel.root as DefaultMutableTreeNode
        root.removeAllChildren()
        root.add(DefaultMutableTreeNode(note, false))
        projectModel.nodeStructureChanged(root)
        if (projectEntry === entry && tree.model === projectModel) tree.expandPath(TreePath(root.path))
    }

    private fun showObjects(entry: DbEntry, objects: List<CategoryData>) {
        objectData[entry] = objects
        renderObjects(entry)
    }

    /** Строит категории базы с учётом фильтра: в счётчиках остаются только подходящие объекты. Дерево базы своё, отдельное от реестра. */
    private fun renderObjects(entry: DbEntry) {
        val objects = objectData[entry] ?: return
        val projectModel = projectModels.getOrPut(entry) { DefaultTreeModel(DefaultMutableTreeNode(entry), true) }
        val root = projectModel.root as DefaultMutableTreeNode
        val needle = filterField.text.trim().lowercase()
        root.removeAllChildren()
        for (data in objects) {
            val names = if (needle.isEmpty()) data.names else data.names.filter { it.lowercase().contains(needle) }
            val cat = DefaultMutableTreeNode(Category(data.kind, names.size), names.isNotEmpty())
            names.forEach { cat.add(DefaultMutableTreeNode(DbObject(it, data.kind), false)) }
            root.add(cat)
        }
        projectModel.nodeStructureChanged(root)
        if (projectEntry === entry && tree.model === projectModel) restoreExpansion(entry, root)
    }

    private fun restoreExpansion(entry: DbEntry, root: DefaultMutableTreeNode) {
        restoringExpansion = true
        try {
            tree.expandPath(TreePath(root.path))
            val open = expandedKinds[entry].orEmpty()
            childrenOf(root).filter { (it.userObject as? Category)?.kind?.name in open }.forEach { tree.expandPath(TreePath(it.path)) }
        } finally {
            restoringExpansion = false
        }
    }

    // ---------- проект ----------

    /** Показывает объекты открытой базы [entry]; неподключённая подключается. */
    fun showProject(entry: DbEntry) {
        if (!connections.containsKey(entry)) return connect(entry) { showProject(entry) }
        val projectModel = projectModels[entry] ?: run { renderObjects(entry); projectModels[entry] } ?: return
        val changed = projectEntry !== entry
        projectEntry = entry
        tree.model = projectModel
        renderObjects(entry) // применяет текущий фильтр и раскрытие
        if (changed) { onProjectChanged(entry); refreshOpenTabs() }
    }

    /** База для действий без выбора в дереве (например, «Новый SQL-редактор» из меню): база активной вкладки. */
    var preferredEntry: () -> DbEntry? = { null }

    private fun allDbNodes(n: DefaultMutableTreeNode = rootNode): List<DefaultMutableTreeNode> =
        childrenOf(n).flatMap { if (it.userObject is DbEntry) listOf(it) else allDbNodes(it) }

    /**
     * В какой базе открывать редактор: база выбранного узла, иначе открытая слева, иначе база активной вкладки,
     * иначе единственная подключённая или единственная зарегистрированная; если вариантов несколько, спрашиваем.
     */
    private fun pickEntry(at: DefaultMutableTreeNode?): DbEntry? {
        (ownerNode(at)?.userObject as? DbEntry)?.let { return it }
        projectEntry?.let { return it }
        val all = allDbNodes().map { it.userObject as DbEntry }
        preferredEntry()?.let { e -> all.firstOrNull { it === e }?.let { return it } }
        val connected = all.filter { connections.containsKey(it) }
        if (connected.size == 1) return connected.first()
        if (all.size == 1) return all.first()
        if (all.isEmpty()) return null
        val choices = connected.ifEmpty { all }
        val picked = JOptionPane.showInputDialog(
            this, t("explorer.pickDb"), t("menu.newEditor"), JOptionPane.QUESTION_MESSAGE, null,
            choices.map { it.name }.toTypedArray(), null,
        ) as? String ?: return null
        return choices.firstOrNull { it.name == picked }
    }

    private fun newEditor(at: DefaultMutableTreeNode?, text: String?, script: Boolean = false) {
        val entry = pickEntry(at) ?: return run { hint(t("explorer.selectDb")) }
        connect(entry) { openEditor(entry, text, script) }
    }

    /** Путь строки под курсором по всей ширине строки (а не только над текстом узла); null, если курсор ниже последней строки. */
    private fun pathAtRow(t: JTree, y: Int): TreePath? {
        val path = t.getClosestPathForLocation(0, y) ?: return null
        val bounds = t.getPathBounds(path) ?: return null
        return if (y >= bounds.y && y < bounds.y + bounds.height) path else null
    }

    /** Средняя кнопка на объекте базы: открыть его вкладкой в фоне, не уходя из дерева (чтобы открыть несколько подряд). */
    private fun middleClick(e: MouseEvent) {
        val t = e.component as? JTree ?: return
        val node = pathAtRow(t, e.y)?.lastPathComponent as? DefaultMutableTreeNode ?: return
        val obj = node.userObject as? DbObject ?: return
        val entry = ownerNode(node)?.userObject as? DbEntry ?: return
        if (obj.kind in ObjectKinds.editable) actions.openInBackground(entry, obj.kind, obj.name)
    }

    private fun doubleClick(e: MouseEvent) {
        val t = e.component as? JTree ?: return
        val node = pathAtRow(t, e.y)?.lastPathComponent as? DefaultMutableTreeNode ?: return
        // раскрытие папок и категорий по двойному клику делает сам JTree
        when (node.userObject) {
            is DbEntry, is DbObject, is TreeNote -> activate(node, toggle = false)
        }
    }

    /**
     * Действие по умолчанию над узлом (двойной клик и Enter): подключить базу, открыть объект в редакторе.
     * Для уже подключённой базы, папки и категории Enter раскрывает или сворачивает узел.
     */
    private fun activate(node: DefaultMutableTreeNode, toggle: Boolean = true) {
        // в отфильтрованной копии папки раскрываются в самой копии
        if (node.userObject is FolderEntry && node.root === filteredModel.root) {
            if (toggle) { val p = TreePath(node.path); if (filteredTree.isExpanded(p)) filteredTree.collapsePath(p) else filteredTree.expandPath(p) }
            return
        }
        when (val obj = node.userObject) {
            is DbEntry -> openFromRegistry(obj) // из реестра: открыть базу как проект (с подключением)
            is TreeNote -> if (obj.failed) (ownerNode(node)?.userObject as? DbEntry)?.let { refresh(it) }
            is DbObject -> {
                val entry = (ownerNode(node)?.userObject as? DbEntry)
                if (entry != null && obj.kind in ObjectKinds.editable) actions.open(entry, obj.kind, obj.name)
                else if (obj.kind in selectable) newEditor(node, "select * from ${quote(obj.name)}")
            }
            else -> if (toggle) toggleNode(node)
        }
    }

    private fun toggleNode(node: DefaultMutableTreeNode) {
        if (node.isLeaf) return
        val t = if (node.root === rootNode) registryTree else tree
        val path = TreePath(node.path)
        if (t.isExpanded(path)) t.collapsePath(path) else t.expandPath(path)
    }

    private fun applyFilter() {
        val active = filterField.text.isNotBlank()
        filterField.background = if (active) Color(0xF8C8C8) else filterBackground
        if (showTabs) tabsView.filter(filterField.text) else projectEntry?.let { renderObjects(it) }
    }

    private fun quote(name: String) = quoteIdentifier(name)

    // ---------- меню ----------

    private fun maybePopup(e: MouseEvent) {
        if (!e.isPopupTrigger) return
        val t = e.component as? JTree
        val path = t?.let { pathAtRow(it, e.y) }
        if (t != null) { if (path != null) t.selectionPath = path else t.clearSelection() }
        // в отфильтрованной копии меню строится для настоящего узла реестра
        val node = (path?.lastPathComponent as? DefaultMutableTreeNode)?.let { if (t === filteredTree) realNode(it) else it }
        popup(node, forRegistry = t === registryTree || t === filteredTree).show(e.component, e.x, e.y)
    }

    /** Меню базы-проекта (кнопка «⋮» в шапке): редакторы, обновление, инструменты, отключение, свойства. */
    private fun projectMenu(entry: DbEntry): JPopupMenu {
        val menu = JPopupMenu()
        fun item(text: String, action: () -> Unit) = menu.add(JMenuItem(text).apply { Ui.iconFor(text)?.let { icon = it }; addActionListener { action() } })
        item(t("menu.newEditor")) { newEditor(null, null) }
        item(t("menu.newScript")) { newEditor(null, null, script = true) }
        item(t("menu.refresh")) { refresh(entry) }
        item(t("menu.reopenConnections")) { actions.reopenConnections(entry) }
        menu.add(JMenu(t("menu.tools")).apply {
            val legacy = isLegacyServer(entry, dbOf(entry)?.version)
            DbTool.values().forEach { tool -> add(JMenuItem(t(tool.key)).apply { isEnabled = !(legacy && tool.unsupportedOnLegacy()); addActionListener { actions.tool(entry, tool) } }) }
        })
        // подменю сервера SSH, через который идёт туннель базы: сверху его название, ниже терминал и SFTP
        Servers.sshServerOf(entry)?.let { srv ->
            menu.add(JMenu(t("menu.sshServer")).apply {
                add(JMenuItem(srv.name).apply { isEnabled = false; font = font.deriveFont(java.awt.Font.BOLD) })
                addSeparator()
                add(JMenuItem(t("ssh.openTerminal"), Icons.action("terminal")).apply { addActionListener { onOpenServer(srv, SshKind.TERMINAL) } })
                add(JMenuItem(t("ssh.openFiles"), Icons.action("files")).apply { addActionListener { onOpenServer(srv, SshKind.FILES) } })
            })
        }
        menu.addSeparator()
        item(t("menu.properties")) { registryNode(entry)?.let { editEntry(it) } }
        item(t("menu.disconnect")) { disconnect(entry) }
        return menu
    }

    private fun popup(node: DefaultMutableTreeNode?, forRegistry: Boolean): JPopupMenu {
        val menu = JPopupMenu()
        // значок по тексту пункта; у «Открыть» и «Создать» значок вида объекта, как у вкладки
        fun item(text: String, kindIcon: javax.swing.Icon? = null, action: () -> Unit) =
            menu.add(JMenuItem(text).apply { (kindIcon ?: Ui.iconFor(text))?.let { icon = it }; addActionListener { action() } })
        val dbEntry = ownerNode(node)?.userObject as? DbEntry

        when (val e = node?.userObject) {
            is DbEntry -> {
                if (connections.containsKey(e)) {
                    item(t("menu.openProject")) { openFromRegistry(e) }
                    item(t("menu.disconnect")) { disconnect(e) }
                } else {
                    item(t("menu.connectOpen")) { openFromRegistry(e) }
                }
                // сравнение работает по реестру, подключать базу не нужно
                item(t("tool.compare")) { actions.tool(e, DbTool.COMPARE) }
                menu.addSeparator()
                item(t("menu.properties")) { editEntry(node) }
                item(t("menu.cloneDb")) { cloneDb(node) }
                item(t("menu.removeFromList")) { deleteEntry(node) }
            }
            is FolderEntry -> {
                item(t("menu.rename")) { editEntry(node) }
                item(t("menu.deleteFolder")) { deleteEntry(node) }
            }
            is Category, is DbObject -> if (dbEntry != null) {
                if (e is DbObject) {
                    if (e.kind in ObjectKinds.editable) item(t("menu.open"), Icons.of(e.kind)) { actions.open(dbEntry, e.kind, e.name) }
                    if (e.kind in selectable) item(t("menu.selectStar")) { newEditor(node, "select * from ${quote(e.name)}") }
                    item(t("menu.copyName")) { Ui.copyToClipboard(e.name) }
                    if (e.kind in droppable) item(t("menu.dropObject")) { actions.drop(dbEntry, e.kind, e.name) }.accelerator = Hotkeys.stroke(HotkeyAction.ITEM_DELETE)
                    menu.addSeparator()
                }
                if (e is Category && e.kind in creatable) item(t("menu.create", e.kind.title), Icons.of(e.kind)) { actions.create(dbEntry, e.kind) }
                if (e is DbObject && e.kind in creatable) item(t("menu.create", e.kind.title), Icons.of(e.kind)) { actions.create(dbEntry, e.kind) }
                if (e is Category && e.kind in BulkAction.kinds && e.count > 0) {
                    menu.addSeparator()
                    BulkAction.forKind(e.kind).forEach { act -> item(t(act.key), Icons.action(act.icon)) { actions.bulk(dbEntry, e.kind, act) } }
                    menu.addSeparator()
                }
                item(t("menu.newEditor")) { newEditor(node, null) }
                item(t("menu.newScript")) { newEditor(node, null, script = true) }
                item(t("menu.refresh")) { refresh(dbEntry) }
            }
        }
        if (forRegistry) {
            if (menu.componentCount > 0) menu.addSeparator()
            item(t("menu.registerDb")) { registerDb(node) }
            item(t("menu.createDb")) { createDb(node) }
            item(t("menu.newFolder")) { newFolder(node) }
            menu.addSeparator()
            item(t("menu.importIbe"), Icons.action("import-ibe")) { onImportIbe() }
        } else if (menu.componentCount == 0) {
            projectEntry?.let { entry -> projectMenu(entry).components.toList().forEach { menu.add(it) } }
        }
        return menu
    }

    // ---------- диалоги ----------

    private fun showError(message: String) =
        JOptionPane.showMessageDialog(dialogOwner, message, t("common.error"), JOptionPane.ERROR_MESSAGE)

    private fun askPassword(entry: DbEntry): String? {
        val field = Ui.passwordField(20)
        val panel = JPanel(GridLayout(0, 1, 4, 4)).apply {
            add(JLabel(t("password.prompt", entry.user, entry.name)))
            add(field)
        }
        val ok = JOptionPane.showConfirmDialog(dialogOwner, panel, t("password.title"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE)
        return if (ok == JOptionPane.OK_OPTION) String(field.password) else null
    }

    /** Скачивает драйвер в фоне; по окончании он появляется в списке [engines] и выбирается. */
    /** Диалог свойств БД. Для существующей записи правит её на месте. Возвращает запись или null при отмене. */
    private fun editDb(existing: DbEntry?, creating: Boolean = false, template: DbEntry? = null): DbEntry? {
        // клон: поля заполняются из образца (в том числе сохранённый пароль), а запись создаётся новая
        val src = existing ?: template
        val name = JTextField(src?.name?.let { if (existing == null && template != null) "$it (${t("db.copySuffix")})" else it } ?: "")
        val path = JTextField(src?.path ?: "")
        val user = JTextField(src?.user ?: "SYSDBA")
        val password = Ui.passwordField(0, src?.let { SecretStore.app.get(it.secretId) } ?: "")
        val charset = JComboBox(connectionCharsets).apply { isEditable = true; selectedItem = src?.charset ?: "UTF8" }
        val savePassword = JCheckBox(t("db.savePassword"), src?.let { SecretStore.app.has(it.secretId) } == true)
        // сервер БД из списка серверов обязателен (docs/ssh/servers-tunnels.md): хост, порт, драйвер, туннель, прокси и вход по умолчанию берутся оттуда
        lateinit var onServerChanged: () -> Unit
        val dbServerBox = run {
            val all = Servers.dbServers.sortedBy { it.name.lowercase() }
            val wanted = src?.dbServerId?.takeIf { it.isNotEmpty() }
            PickField(ServerTiles.dbServers, { dialogOwner as? java.awt.Window }, noneText = t("srv.pick.dbServer"),
                initial = all.firstOrNull { it.id == wanted } ?: all.firstOrNull { Servers.isLocal(it) } ?: all.firstOrNull()) { onServerChanged() }
        }
        val ownLoginItem = t("srv.login.own")
        val serverLoginItem = t("srv.login.fromServer")
        val serverLogin = JCheckBox(serverLoginItem)
        val loginHolder = JPanel(BorderLayout()).apply { isOpaque = false }
        val pageSize = JComboBox(arrayOf("4096", "8192", "16384", "32768")).apply { selectedItem = "8192" }
        val dbCharset = JComboBox(connectionCharsets).apply { isEditable = true; selectedItem = "UTF8" }
        val readOnly = JCheckBox(t("db.readOnly"), src?.readOnly == true)
        val browse = JButton(t("action.browse")).apply {
            addActionListener {
                val chooser = FileChoosers.create("db").apply {
                    dialogTitle = t("db.path")
                    fileFilter = javax.swing.filechooser.FileNameExtensionFilter(t("db.fileFilter"), "fdb", "gdb", "fb")
                    path.text.trim().takeIf { it.isNotEmpty() }?.let { selectedFile = java.io.File(it) }
                }
                val file = if (creating) FileChoosers.save(dialogOwner, "db", chooser) else FileChoosers.open(dialogOwner, "db", chooser)
                if (file != null) path.text = file.absolutePath
            }
        }
        val pathPanel = JPanel(BorderLayout(6, 0)).apply { add(path, BorderLayout.CENTER); add(browse, BorderLayout.EAST) }
        // Компактная сетка: узкий столбец подписей, поля тянутся; хост с портом и пользователь с паролем в одной строке.
        val connectionForm = JPanel(GridBagLayout())
        var formRow = 0
        fun gap(top: Int) = Insets(top, 0, 0, 0)
        fun labelled(label: String, field: Component, top: Int = 8) {
            connectionForm.add(JLabel(label), GridBagConstraints().apply { gridx = 0; gridy = formRow; anchor = GridBagConstraints.WEST; insets = Insets(top, 0, 0, 12) })
            connectionForm.add(field, GridBagConstraints().apply { gridx = 1; gridy = formRow; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; anchor = GridBagConstraints.WEST; insets = gap(top) })
            formRow++
        }
        fun alone(component: Component, top: Int = 6) {
            connectionForm.add(component, GridBagConstraints().apply { gridx = 1; gridy = formRow; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; anchor = GridBagConstraints.WEST; insets = gap(top) })
            formRow++
        }
        /** Два поля в одной строке: [first] тянется, у [second] своя подпись и ширина по содержимому. */
        fun pair(first: Component, secondLabel: String, second: Component, secondWeight: Double = 0.0): JPanel = JPanel(GridBagLayout()).apply {
            add(first, GridBagConstraints().apply { gridx = 0; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL })
            add(JLabel(secondLabel), GridBagConstraints().apply { gridx = 1; insets = Insets(0, 14, 0, 8) })
            add(second, GridBagConstraints().apply { gridx = 2; weightx = secondWeight; fill = if (secondWeight > 0) GridBagConstraints.HORIZONTAL else GridBagConstraints.NONE })
        }
        // цвет пометки базы: метка в окне баз и в верхней строке окна
        var color: String? = src?.color
        val colorButton = JButton()
        fun showColor() {
            colorButton.text = color ?: t("db.color.none")
            colorButton.background = color?.let { runCatching { java.awt.Color.decode(it) }.getOrNull() }
        }
        showColor()
        colorButton.addActionListener {
            val chosen = ColorPicker.choose(dialogOwner, t("db.color"), color?.let { runCatching { java.awt.Color.decode(it) }.getOrNull() })
            if (chosen != null) { color = String.format("#%02X%02X%02X", chosen.red, chosen.green, chosen.blue); showColor() }
        }
        val clearColor = JButton(t("db.color.clear")).apply { addActionListener { color = null; showColor() } }
        // без отступа слева (у FlowLayout он равен промежутку), чтобы кнопка стояла вровень с полями
        val colorPanel = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0)).apply { add(colorButton); add(javax.swing.Box.createHorizontalStrut(6)); add(clearColor) }
        labelled(t("db.name"), name, 0)
        // галочка справа: её правый край стоит вровень с полями
        val checkWidth = savePassword.preferredSize.width
        fun rightCheck(box: JCheckBox) = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(JPanel(BorderLayout()).apply { isOpaque = false; preferredSize = Dimension(checkWidth, box.preferredSize.height); add(box, BorderLayout.WEST) }, BorderLayout.EAST)
        }
        labelled(t("db.color"), colorPanel)
        // «только чтение» относится к подключению: под самим цветом, в одной колонке с полями
        alone(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { isOpaque = false; add(readOnly) }, 4)
        labelled(t("srv.dbServer"), dbServerBox.panel)
        labelled(t("db.path"), pathPanel)
        labelled(t("srv.login.fromKeychain"), loginHolder)
        labelled(t("db.user"), pair(user, t("db.password"), password, 1.0))
        savePassword.toolTipText = t("db.savePassword.note")
        alone(rightCheck(savePassword), 4)
        labelled(t("db.charset"), JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { add(charset) })
        // ----- сервер БД, вход и маршрут -----
        var ownUserText = user.text
        fun chosenServer() = dbServerBox.value
        lateinit var applyLoginMode: () -> Unit
        // вход: своё значение (по умолчанию), запись связки или (при выбранном сервере) вход по умолчанию сервера БД; выбор кнопкой, без списка
        val loginBar = PickField(ServerTiles.keychain(true), { dialogOwner as? java.awt.Window }, optional = true, noneText = t("srv.login.manual.hint")) {
            serverLogin.isSelected = false; applyLoginMode()
        }
        serverLogin.addActionListener { if (serverLogin.isSelected) loginBar.set(null); applyLoginMode() }
        loginHolder.add(loginBar.panel, BorderLayout.CENTER)
        loginHolder.add(serverLogin, BorderLayout.SOUTH)
        fun loginSelection(): Any = loginBar.value ?: if (serverLogin.isSelected && chosenServer() != null) serverLoginItem else ownLoginItem
        applyLoginMode = {
            val sel = loginSelection()
            val own = sel === ownLoginItem
            if (own) { if (!user.isEnabled) user.text = ownUserText } else if (user.isEnabled) ownUserText = user.text
            user.isEnabled = own; password.isEnabled = own; savePassword.isEnabled = own
            if (!own) user.text = when (sel) {
                is KeychainEntry -> sel.credential.user
                else -> chosenServer()?.let { Servers.effective(it.login).user }.orEmpty()
            }
        }
        fun applyServerMode() {
            val d = chosenServer()
            browse.isEnabled = d != null && Servers.isLocal(d)
            connectionForm.revalidate()
        }
        run {
            applyServerMode()
            val entry = src?.keychainId?.takeIf { it.isNotEmpty() }?.let { Servers.keychainEntry(it) }
            when {
                entry != null -> loginBar.set(entry)
                src?.useServerLogin == true -> serverLogin.isSelected = true
            }
            applyLoginMode()
        }
        onServerChanged = { applyServerMode(); applyLoginMode() }

        val testResult = JLabel(" ")
        val test = JButton(t("db.test")).apply { toolTipText = t("db.test.tip"); isVisible = !creating }
        test.addActionListener {
            val dbPath = path.text.trim()
            if (dbPath.isEmpty()) { testResult.foreground = java.awt.Color(0xC62828); testResult.text = t("db.pathRequired"); return@addActionListener }
            if (chosenServer() == null) { testResult.foreground = java.awt.Color(0xC62828); testResult.text = t("srv.dbServer.required"); return@addActionListener }
            // проверяется то, что стоит в полях, в том числе сервер БД, вход и маршрут: временная запись, не попадающая в реестр
            val sel = loginSelection()
            val probe = DbEntry("probe").also { p ->
                p.path = dbPath
                p.user = user.text.trim(); p.charset = (charset.selectedItem as? String)?.trim().orEmpty().ifEmpty { "UTF8" }
                p.dbServerId = chosenServer()?.id.orEmpty(); p.keychainId = (sel as? KeychainEntry)?.id.orEmpty()
                p.useServerLogin = chosenServer() != null && sel === serverLoginItem
            }
            val typed = String(password.password)
            val profile = try {
                probe.profile(if (sel === ownLoginItem) typed else Servers.savedPassword(probe).orEmpty())
            } catch (e: Exception) {
                testResult.foreground = java.awt.Color(0xC62828); testResult.text = errorMessage(e); return@addActionListener
            }
            testConnection(profile, test) { text, color -> testResult.foreground = color; testResult.text = text }
        }
        if (creating) {
            labelled(t("db.pageSize"), JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { add(pageSize) })
            labelled(t("db.dbCharset"), JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { add(dbCharset) })
        }
        val connection = JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(14, 16, 10, 16)
            add(connectionForm, BorderLayout.NORTH)
        }

        val normal = JRadioButton(t("db.editMode.normal"), (src?.editMode ?: EditMode.NORMAL) == EditMode.NORMAL)
        val lazy = JRadioButton(t("db.editMode.lazy"), src?.editMode == EditMode.LAZY)
        ButtonGroup().apply { add(normal); add(lazy) }
        val logPath = JTextField(src?.logPath ?: "", 28)
        val logBrowse = JButton(t("action.browse")).apply {
            addActionListener {
                val chooser = FileChoosers.create("log").apply {
                    dialogTitle = t("db.logPath")
                    logPath.text.takeIf { it.isNotBlank() }?.let { selectedFile = java.io.File(it) }
                }
                FileChoosers.save(dialogOwner, "log", chooser)?.let { logPath.text = it.absolutePath }
            }
        }
        val logPathPanel = JPanel(java.awt.BorderLayout(6, 0)).apply { add(logPath, java.awt.BorderLayout.CENTER); add(logBrowse, java.awt.BorderLayout.EAST) }
        val logCommit = javax.swing.JCheckBox(t("db.logCommit"), src?.logCommit ?: false)
        val logStamp = javax.swing.JCheckBox(t("db.logStamp"), src?.logStamp ?: true)
        val logUserDb = javax.swing.JCheckBox(t("db.logUserDb"), src?.logUserDb ?: true)
        val logServer = javax.swing.JCheckBox(t("db.logServer"), src?.logServer ?: false)
        val logOs = javax.swing.JCheckBox(t("db.logOs"), src?.logOs ?: false)
        val logFileHeader = javax.swing.JCheckBox(t("db.logFileHeader"), src?.logFileHeader ?: true)
        val logCharset = JComboBox(arrayOf("UTF-8", "windows-1251")).apply { isEditable = true; selectedItem = src?.logCharset ?: "UTF-8" }
        // первый пункт «авто» (по кодировке подключения), затем явный выбор
        val lineEnding = JComboBox((listOf(t("line.auto")) + LineEnding.values().map { t(it.titleKey) }).toTypedArray()).apply {
            selectedIndex = LineEnding.of(src?.lineEnding)?.let { it.ordinal + 1 } ?: 0
            toolTipText = t("db.lineEnding.tip")
        }
        // пример лога справа в окне параметров записи перерисовывается при каждой галочке (пока окно открыто)
        var refreshLogPreview: () -> Unit = {}
        listOf(logCommit, logFileHeader, logStamp, logUserDb, logServer, logOs).forEach { it.addActionListener { refreshLogPreview() } }
        // что писать в лог: отдельное модальное окно по кнопке справа от кодировки лога; «Отмена» возвращает прежнее
        val logOptions = JButton(t("db.logOptions")).apply {
            toolTipText = t("db.logOptions.tip")
            addActionListener {
                val boxes = listOf(logCommit, logFileHeader, logStamp, logUserDb, logServer, logOs)
                val before = boxes.map { it.isSelected }
                val parent = javax.swing.SwingUtilities.getWindowAncestor(this)
                val dialog = javax.swing.JDialog(parent, t("db.logOptions.title"), java.awt.Dialog.ModalityType.APPLICATION_MODAL)
                var accepted = false
                fun group(title: String, vararg items: JCheckBox) = JPanel(GridLayout(0, 1, 0, 2)).apply {
                    border = BorderFactory.createCompoundBorder(BorderFactory.createTitledBorder(title), BorderFactory.createEmptyBorder(0, 6, 4, 6))
                    items.forEach { add(it) }
                }
                val ok = JButton(t("common.ok")).apply { addActionListener { accepted = true; dialog.dispose() } }
                val cancel = JButton(t("common.cancel")).apply { addActionListener { dialog.dispose() } }
                // пример: настоящий код лога на подставных операторах, значения заголовка из полей формы
                val example = CodeEditor(11, 86, editable = false).apply { highlightCurrentLine = false }
                fun preview() {
                    val sample = DbEntry(name.text.trim(), path = path.text.trim(), user = user.text.trim()).also {
                        it.dbServerId = chosenServer()?.id.orEmpty()
                        it.logCommit = logCommit.isSelected; it.logFileHeader = logFileHeader.isSelected; it.logStamp = logStamp.isSelected
                        it.logUserDb = logUserDb.isSelected; it.logServer = logServer.isSelected; it.logOs = logOs.isSelected
                        it.logCharset = (logCharset.selectedItem as? String)?.trim().orEmpty().ifEmpty { "UTF-8" }
                        it.lineEnding = LineEnding.LF.name
                    }
                    example.text = ChangeLog.preview(sample, "WI-V5.0.1.1469 Firebird 5.0").trimStart('\n')
                    example.caretPosition = 0
                    example.discardAllEdits()
                }
                refreshLogPreview = ::preview
                preview()
                dialog.addWindowListener(object : java.awt.event.WindowAdapter() { override fun windowClosed(e: java.awt.event.WindowEvent) { refreshLogPreview = {} } })
                dialog.contentPane = JPanel(BorderLayout(0, 10)).apply {
                    border = BorderFactory.createEmptyBorder(12, 14, 10, 14)
                    add(
                        JPanel(BorderLayout(12, 0)).apply {
                            add(
                                JPanel(BorderLayout(0, 8)).apply {
                                    add(group(t("db.logFile.group"), logCommit, logFileHeader), BorderLayout.NORTH)
                                    add(group(t("db.logWrite"), logStamp, logUserDb, logServer, logOs), BorderLayout.CENTER)
                                },
                                BorderLayout.WEST,
                            )
                            add(
                                JPanel(BorderLayout()).apply {
                                    border = BorderFactory.createTitledBorder(t("db.logOptions.example"))
                                    add(org.fife.ui.rtextarea.RTextScrollPane(example).apply { lineNumbersEnabled = false }, BorderLayout.CENTER)
                                },
                                BorderLayout.CENTER,
                            )
                        },
                        BorderLayout.CENTER,
                    )
                    add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply { add(cancel); add(ok) }, BorderLayout.SOUTH)
                }
                dialog.rootPane.defaultButton = ok
                dialog.rootPane.registerKeyboardAction({ dialog.dispose() }, javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), javax.swing.JComponent.WHEN_IN_FOCUSED_WINDOW)
                dialog.pack()
                dialog.setLocationRelativeTo(parent)
                dialog.isVisible = true
                if (!accepted) boxes.forEachIndexed { i, box -> box.isSelected = before[i] }
            }
        }
        val modePanel = JPanel(GridLayout(0, 1, 4, 4)).apply {
            border = BorderFactory.createTitledBorder(t("db.editMode"))
            add(normal); add(lazy)
        }
        val editing = JPanel(java.awt.BorderLayout(0, 10)).apply {
            border = BorderFactory.createEmptyBorder(14, 16, 10, 16)
            add(
                JPanel(java.awt.BorderLayout(0, 10)).apply {
                    add(modePanel, java.awt.BorderLayout.NORTH)
                    add(
                        JPanel(java.awt.BorderLayout(0, 10)).apply {
                            add(Forms.grid(t("db.lineEnding") to JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { add(lineEnding) }), java.awt.BorderLayout.NORTH)
                            // лог изменений отдельной группой: файл, кодировка и что писать в заголовки записей
                            add(
                                JPanel(java.awt.BorderLayout(0, 6)).apply {
                                    border = BorderFactory.createCompoundBorder(BorderFactory.createTitledBorder(t("db.log.group")), BorderFactory.createEmptyBorder(2, 8, 8, 8))
                                    add(
                                        Forms.grid(
                                            t("db.logPath") to logPathPanel,
                                            // кодировка слева, кнопка параметров записи справа по краю поля
                                            t("db.logCharset") to JPanel(BorderLayout()).apply { add(logCharset, BorderLayout.WEST); add(logOptions, BorderLayout.EAST) },
                                        ),
                                        java.awt.BorderLayout.NORTH,
                                    )
                                    add(JLabel("<html><body style='width:380px'>" + t("db.logHint") + "</body></html>").apply { foreground = java.awt.Color.GRAY; verticalAlignment = javax.swing.SwingConstants.TOP }, java.awt.BorderLayout.SOUTH)
                                },
                                java.awt.BorderLayout.CENTER,
                            )
                        },
                        java.awt.BorderLayout.CENTER,
                    )
                },
                java.awt.BorderLayout.NORTH,
            )
        }

        val templates = src?.nameTemplates ?: NameTemplates()
        val indexName = JTextField(templates.indexTemplate, 28)
        val pkName = JTextField(templates.primaryKeyTemplate, 28)
        val fkName = JTextField(templates.foreignKeyTemplate, 28)
        val uniqueName = JTextField(templates.uniqueTemplate, 28)
        val checkName = JTextField(templates.checkTemplate, 28)
        val names = JPanel(java.awt.BorderLayout(0, 10)).apply {
            border = BorderFactory.createEmptyBorder(10, 10, 10, 10)
            add(
                Forms.grid(
                    t("db.names.index") to indexName, t("db.names.pk") to pkName, t("db.names.fk") to fkName,
                    t("db.names.unique") to uniqueName, t("db.names.check") to checkName,
                ),
                java.awt.BorderLayout.NORTH,
            )
            add(
                JPanel(java.awt.BorderLayout(0, 8)).apply {
                    add(
                        JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0)).apply {
                            add(
                                JButton(t("db.names.reset")).apply {
                                    addActionListener {
                                        indexName.text = NameTemplates.DEFAULT_INDEX
                                        pkName.text = NameTemplates.DEFAULT_PRIMARY_KEY
                                        fkName.text = NameTemplates.DEFAULT_FOREIGN_KEY
                                        uniqueName.text = NameTemplates.DEFAULT_UNIQUE
                                        checkName.text = NameTemplates.DEFAULT_CHECK
                                    }
                                },
                            )
                        },
                        java.awt.BorderLayout.NORTH,
                    )
                    add(JLabel("<html>" + t("db.names.hint") + "</html>").apply { foreground = java.awt.Color.GRAY }, java.awt.BorderLayout.CENTER)
                },
                java.awt.BorderLayout.CENTER,
            )
        }
        // параметры транзакций: у новой базы ждать блокировку 30 секунд, у зарегистрированной раньше то, что было (ждать без ограничения)
        val tx = TxPanel(src?.txData ?: TxMode.NEW, src?.txScript ?: TxMode.NEW)
        val tabs = JTabbedPane().apply {
            addTab(t("db.tab.connection"), connection)
            addTab(t("db.tab.editing"), editing)
            addTab(t("db.tab.names"), names)
            addTab(t("db.tab.transactions"), tx)
            // размер по самой большой вкладке (строка заголовков сверху), иначе нижние подсказки обрезаются
            // ширина по первым двум вкладкам: на «Именах объектов» подсказка в одну строку и раздувает окно
            val pages = listOf(connection, editing, names, tx)
            preferredSize = Dimension(maxOf(560, connection.preferredSize.width, editing.preferredSize.width), pages.maxOf { it.preferredSize.height } + 36)
        }
        val title = if (creating) t("db.title.create") else if (existing == null) t("db.title.register") else t("db.title.edit")
        while (true) {
            testResult.text = " "
            if (!confirmForm(title, tabs, test.takeIf { !creating }, testResult)) return null

            val dbPath = path.text.trim()
            if (dbPath.isEmpty()) {
                showError(t("db.pathRequired"))
                continue
            }
            if (chosenServer() == null) {
                showError(t("srv.dbServer.required"))
                continue
            }
            val entry = existing ?: DbEntry("")
            entry.name = name.text.trim().ifEmpty { dbPath.substringAfterLast('/').substringAfterLast('\\') }
            val serverChosen = chosenServer()
            val loginSel = loginSelection()
            val ownLogin = loginSel === ownLoginItem
            // адрес, порт, драйвер, туннель и прокси хранит сервер БД, у базы собственных нет
            entry.host = "localhost"; entry.port = 3050; entry.engine = Engines.DEFAULT_ID; entry.forwardId = ""
            entry.dbServerId = serverChosen!!.id
            entry.keychainId = (loginSel as? KeychainEntry)?.id.orEmpty()
            entry.useServerLogin = loginSel === serverLoginItem
            entry.path = dbPath
            if (ownLogin) entry.user = user.text.trim()
            entry.charset = (charset.selectedItem as? String)?.trim().orEmpty().ifEmpty { "UTF8" }
            dialogPassword = if (ownLogin) String(password.password) else Servers.savedPassword(entry).orEmpty()
            dialogPageSize = (pageSize.selectedItem as? String)?.toIntOrNull() ?: 8192
            dialogDbCharset = (dbCharset.selectedItem as? String)?.trim().orEmpty().ifEmpty { "UTF8" }
            // вход по связке или от сервера БД: собственный сохранённый пароль базы стирается
            if (ownLogin && savePassword.isSelected) {
                if (!SecretStore.app.put(entry.secretId, String(password.password))) {
                    JOptionPane.showMessageDialog(this, t("secret.saveFailed", SecretStore.app.lastError ?: ""), "AvianFire", JOptionPane.WARNING_MESSAGE)
                }
            } else SecretStore.app.remove(entry.secretId)
            entry.editMode = if (lazy.isSelected) EditMode.LAZY else EditMode.NORMAL
            entry.readOnly = readOnly.isSelected
            entry.txData = tx.data
            entry.txScript = tx.script
            entry.color = color
            entry.logPath = logPath.text.trim().ifEmpty { null }
            entry.logCommit = logCommit.isSelected
            entry.logStamp = logStamp.isSelected
            entry.logUserDb = logUserDb.isSelected
            entry.logServer = logServer.isSelected
            entry.logOs = logOs.isSelected
            entry.logFileHeader = logFileHeader.isSelected
            entry.logCharset = (logCharset.selectedItem as? String)?.trim().orEmpty().ifEmpty { "UTF-8" }
            entry.lineEnding = if (lineEnding.selectedIndex <= 0) LineEnding.AUTO else LineEnding.values()[lineEnding.selectedIndex - 1].name
            // Сохраняется только отличное от умолчания: так смена умолчаний в программе доходит до баз, где шаблон не правили.
            entry.nameTemplates = NameTemplates(
                NameTemplates.override(indexName.text, NameTemplates.DEFAULT_INDEX), NameTemplates.override(pkName.text, NameTemplates.DEFAULT_PRIMARY_KEY),
                NameTemplates.override(fkName.text, NameTemplates.DEFAULT_FOREIGN_KEY), NameTemplates.override(uniqueName.text, NameTemplates.DEFAULT_UNIQUE),
                NameTemplates.override(checkName.text, NameTemplates.DEFAULT_CHECK),
            )
            if (creating) {
                // Ошибка создания не закрывает диалог: настройки можно поправить и повторить.
                val error = createDatabase(entry, dialogPassword, dialogPageSize, dialogDbCharset)
                if (error != null) {
                    showError(t("db.createFailed", errorMessage(error)))
                    continue
                }
            }
            return entry
        }
    }

    /**
     * Окно с формой и кнопками «Отмена», «OK» справа; [left] (кнопка проверки) прижата к левому краю той же строки, а [status] с результатом
     * проверки стоит над строкой кнопок. Возвращает true по «OK».
     */
    private fun confirmForm(title: String, content: JComponent, left: JComponent?, status: JComponent): Boolean {
        var accepted = false
        val parentWindow = (dialogOwner as? java.awt.Window) ?: javax.swing.SwingUtilities.getWindowAncestor(dialogOwner) ?: owner
        val dialog = javax.swing.JDialog(Ui.modalOwner(parentWindow), title, java.awt.Dialog.ModalityType.APPLICATION_MODAL)
        val ok = JButton(t("common.ok")).apply { addActionListener { accepted = true; dialog.dispose() } }
        val cancel = JButton(t("common.cancel")).apply { addActionListener { dialog.dispose() } }
        val right = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply { add(cancel); add(ok) }
        val buttons = JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(6, 16, 12, 16)
            left?.let { add(it, BorderLayout.WEST) }
            add(right, BorderLayout.EAST)
        }
        val south = JPanel(BorderLayout()).apply {
            add(status.apply { (this as? JLabel)?.border = BorderFactory.createEmptyBorder(0, 16, 0, 16) }, BorderLayout.NORTH)
            add(buttons, BorderLayout.CENTER)
        }
        dialog.contentPane.layout = BorderLayout()
        dialog.contentPane.add(content, BorderLayout.CENTER)
        dialog.contentPane.add(south, BorderLayout.SOUTH)
        dialog.rootPane.defaultButton = ok
        dialog.rootPane.registerKeyboardAction({ dialog.dispose() }, javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), JComponent.WHEN_IN_FOCUSED_WINDOW)
        dialog.defaultCloseOperation = javax.swing.WindowConstants.DISPOSE_ON_CLOSE
        dialog.pack()
        dialog.setLocationRelativeTo(parentWindow)
        dialog.isVisible = true
        return accepted
    }

    /** Создаёт файл базы в фоне под модальной подсказкой. Возвращает ошибку или null. */
    private fun createDatabase(entry: DbEntry, password: String, pageSize: Int, dbCharset: String): Throwable? {
        val engine = Engines.byId(entry.engine)
        val profile = entry.profile(password)
        var error: Throwable? = null
        val wait = javax.swing.JDialog(Ui.modalOwner(dialogOwner as? java.awt.Window), t("db.title.create"), java.awt.Dialog.ModalityType.APPLICATION_MODAL).apply {
            defaultCloseOperation = javax.swing.WindowConstants.DO_NOTHING_ON_CLOSE
            contentPane.add(JLabel(t("explorer.creatingDb", entry.name)).apply { border = BorderFactory.createEmptyBorder(16, 24, 16, 24) })
            pack()
            setLocationRelativeTo(dialogOwner)
        }
        object : SwingWorker<Unit, Unit>() {
            override fun doInBackground() {
                // createDatabaseIfNotExist молча подключается к существующей базе: сначала проверяем, что файла нет.
                Tunnels.with(profile) { p ->
                    if (runCatching { engine.connect(p).close() }.isSuccess) error(t("db.alreadyExists"))
                    engine.connect(p, create = true, pageSize = pageSize, dbCharset = dbCharset).close()
                }
            }

            override fun done() {
                try {
                    get()
                } catch (e: Exception) {
                    error = e.cause ?: e
                }
                wait.dispose()
            }
        }.execute()
        wait.isVisible = true
        return error
    }

    // ---------- отрисовка и перетаскивание ----------

    /**
     * Строки окна «Базы данных»: имя базы или папки (подключённые и папки жирным, совпадения с поиском подчёркнуты) и серым сервер и файл,
     * у базы с цветом рядом со значком точка этого цвета.
     */
    private inner class RegistryRenderer : DefaultTreeCellRenderer() {
        private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

        /** Подчёркивает в [s] слова поиска. */
        private fun marked(s: String): String {
            val words = searchQuery.lowercase().split(' ').filter { it.isNotEmpty() }
            if (words.isEmpty()) return esc(s)
            val lower = s.lowercase()
            val hit = BooleanArray(s.length)
            for (w in words) { var i = lower.indexOf(w); while (i >= 0) { for (k in i until i + w.length) hit[k] = true; i = lower.indexOf(w, i + 1) } }
            val out = StringBuilder()
            var k = 0
            while (k < s.length) {
                var j = k
                while (j < s.length && hit[j] == hit[k]) j++
                val part = esc(s.substring(k, j))
                out.append(if (hit[k]) "<u>$part</u>" else part)
                k = j
            }
            return out.toString()
        }

        override fun getTreeCellRendererComponent(
            tree: JTree, value: Any?, sel: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean,
        ): Component {
            super.getTreeCellRendererComponent(tree, value, sel, expanded, leaf, row, hasFocus)
            // светлый серый только на синем выделении активного дерева; на неактивном (серый фон) и без выделения тёмно-серый
            val detailColor = if (sel && (tree.hasFocus() || registryWarm)) "#D6E4F5" else "#6F7580"
            when (val e = (value as? DefaultMutableTreeNode)?.userObject) {
                is FolderEntry -> {
                    icon = Icons.folder(expanded)
                    text = "<html><nobr><b>${marked(e.name)}</b></nobr></html>"
                }
                is DbEntry -> {
                    val connected = connections.containsKey(e)
                    // подключение идёт: вместо значка крутилка
                    // подключена или нет, показывают жирность имени и зелёный бейдж на значке; цвет значка это цвет базы, у базы без цвета серый
                    icon = if (connecting.containsKey(e)) Icons.spinner(spinnerPhase, light = sel && (tree.hasFocus() || registryWarm), tint = RunStripe.accentFor(e))
                    else Icons.database(connected, e.color?.let { c -> runCatching { java.awt.Color.decode(c) }.getOrNull() })
                    val name = e.name
                    val file = e.path.substringAfterLast('/').substringAfterLast('\\')
                    val detail = e.serverLabel + if (file.isNotEmpty()) "  ·  $file" else ""
                    val shownName = marked(name)
                    // <nobr>: без него длинная строка переносится на вторую и обрезается по высоте строки
                    text = "<html><nobr>" + (if (connected) "<b>$shownName</b>" else shownName) + "&nbsp;&nbsp;<font color=\"$detailColor\">${marked(detail)}</font></nobr></html>"
                }
            }
            return this
        }
    }

    private inner class Renderer : DefaultTreeCellRenderer() {
        override fun getTreeCellRendererComponent(
            tree: JTree, value: Any?, sel: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean,
        ): Component {
            super.getTreeCellRendererComponent(tree, value, sel, expanded, leaf, row, hasFocus)
            var bold = false
            var italic = false
            when (val e = (value as? DefaultMutableTreeNode)?.userObject) {
                is FolderEntry -> {
                    icon = Icons.folder(expanded)
                    bold = true
                }
                is DbEntry -> {
                    val connected = connections.containsKey(e)
                    icon = Icons.database(connected, RunStripe.accentFor(e))
                    bold = connected
                    text = if (connecting.containsKey(e)) t("explorer.connectingSuffix", e.name) else e.name
                }
                is Category -> {
                    icon = Icons.of(e.kind)
                    bold = e.count > 0
                    text = categoryText(e, sel)
                }
                is DbObject -> icon = Icons.of(e.kind)
                is TreeNote -> {
                    icon = null
                    text = if (e.failed) "<html><nobr><font color=\"#CC2222\">${esc(e.text)}</font> <u>${t("explorer.treeRetry")}</u></nobr></html>" else e.text
                    italic = true
                }
            }
            font = tree.font.deriveFont((if (bold) Font.BOLD else Font.PLAIN) or (if (italic) Font.ITALIC else 0))
            return this
        }

        private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

        private fun categoryText(c: Category, selected: Boolean): String {
            if (c.count == 0) return c.kind.title
            if (selected) return "${c.kind.title} (${c.count})"
            val nameColor = if (c.kind == Kind.SYSTEM_TABLES) "#CC2222" else null
            val name = if (nameColor != null) "<font color=\"$nameColor\">${c.kind.title}</font>" else c.kind.title
            return "<html>$name <font color=\"#3B6FD0\">(${c.count})</font></html>"
        }
    }

    /** Перенос папок и баз внутри реестра. Сам перенос идёт через поле [dragged]: передаваемые данные только метка. */
    private inner class MoveHandler : TransferHandler() {
        override fun getSourceActions(c: JComponent) = MOVE

        override fun createTransferable(c: JComponent): Transferable? {
            val node = registrySelected() ?: return null
            if (node.userObject !is FolderEntry && node.userObject !is DbEntry) return null
            dragged = node
            return StringSelection("avianfire-node")
        }

        override fun exportDone(source: JComponent, data: Transferable?, action: Int) {
            dragged = null
        }

        private fun targetOf(support: TransferSupport): DefaultMutableTreeNode {
            val dl = support.dropLocation as JTree.DropLocation
            return dl.path?.lastPathComponent as? DefaultMutableTreeNode ?: rootNode
        }

        override fun canImport(support: TransferSupport): Boolean {
            val moving = dragged ?: return false
            if (!support.isDrop || !support.isDataFlavorSupported(DataFlavor.stringFlavor)) return false
            val target = targetOf(support)
            if (target !== rootNode && target.userObject !is FolderEntry) return false
            return !moving.isNodeDescendant(target)
        }

        override fun importData(support: TransferSupport): Boolean {
            if (!canImport(support)) return false
            val moving = dragged ?: return false
            val dl = support.dropLocation as JTree.DropLocation
            val target = targetOf(support)
            var index = if (dl.path == null || dl.childIndex < 0) target.childCount else dl.childIndex
            val oldParent = moving.parent as DefaultMutableTreeNode
            if (oldParent === target && oldParent.getIndex(moving) < index) index--
            model.removeNodeFromParent(moving)
            model.insertNodeInto(moving, target, index)
            registryTree.expandPath(TreePath(target.path))
            registryTree.selectionPath = TreePath(moving.path)
            save()
            return true
        }
    }
}

/** Панель карточки в прокрутке: ширина всегда равна ширине окна просмотра (горизонтальной прокрутки нет), высота по содержимому. */
private class WidthTrackingPanel : JPanel(GridBagLayout()), javax.swing.Scrollable {
    override fun getPreferredScrollableViewportSize(): Dimension = Dimension(360, 300)
    override fun getScrollableUnitIncrement(visibleRect: java.awt.Rectangle, orientation: Int, direction: Int) = 16
    override fun getScrollableBlockIncrement(visibleRect: java.awt.Rectangle, orientation: Int, direction: Int) = 64
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = false
}
