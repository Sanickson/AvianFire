package avianfire

import com.formdev.flatlaf.FlatClientProperties
import com.jediterm.core.util.TermSize
import com.jediterm.terminal.model.StyleState
import com.jediterm.terminal.model.TerminalTextBuffer
import com.jediterm.terminal.ui.JediTermWidget
import com.jediterm.terminal.ui.TerminalAction
import com.jediterm.terminal.ui.TerminalActionPresentation
import com.jediterm.terminal.ui.TerminalPanel
import com.jediterm.terminal.ui.settings.SettingsProvider
import com.jediterm.terminal.ui.TerminalWidget
import com.jediterm.terminal.ui.TerminalWidgetListener
import com.jediterm.terminal.ui.settings.DefaultSettingsProvider
import org.fife.ui.rtextarea.RTextScrollPane
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Component
import java.awt.FlowLayout
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.function.BiConsumer
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.JSplitPane
import javax.swing.JTabbedPane
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import kotlin.concurrent.thread

/** Что открыть на сервере SSH: терминал или вкладку SFTP. */
enum class SshKind { TERMINAL, FILES }

/**
 * Рабочая область сервера SSH (проект рядом с базами в верхней строке окна): вкладки как у базы, на них терминалы, файлы (две панели
 * как в Termius: компьютер и сервер, [SftpTab]) и открытые удалённые файлы. Кнопки справа от вкладок открывают новый терминал или
 * новую вкладку файлов. Цепочка SSH одна на сервер ([SshConnection]) и держится, пока панель открыта; обрыв показывается полосой с
 * кнопкой «Переподключиться» (открытые терминалы после обрыва остаются с выведенным текстом, но уже не работают).
 */
class ServerPanel(val server: Server, private val request: () -> TunnelRequest = { Servers.requestOf(server) }) : JPanel(CardLayout()) {
    private var connection: SshConnection? = null
    private val pane = ProxyTabs(ContentHost(), closeOnHoverOnly = true).also { p ->
        Ui.cardTabs(p.strip); Ui.indentFirstTab(p.strip); Ui.matchTabHeight(p.strip)
        p.strip.putClientProperty(FlatClientProperties.TABBED_PANE_TAB_INSETS, java.awt.Insets(3, 8, 3, 8))
        p.strip.putClientProperty(FlatClientProperties.TABBED_PANE_MINIMUM_TAB_WIDTH, 0)
        p.strip.putClientProperty(FlatClientProperties.TABBED_PANE_TAB_CLOSABLE, true)
        p.strip.putClientProperty(FlatClientProperties.TABBED_PANE_TAB_CLOSE_CALLBACK, BiConsumer<JTabbedPane, Int> { _, i -> closeTab(i) })
        p.strip.isRequestFocusEnabled = false
        p.closeLeft = SettingsStore.current.closeOnLeft
        p.fitHeightToTabs()
        // средняя кнопка закрывает вкладку, как у баз
        p.strip.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseReleased(e: java.awt.event.MouseEvent) {
                if (!SwingUtilities.isMiddleMouseButton(e)) return
                p.strip.indexAtLocation(e.x, e.y).takeIf { it >= 0 }?.let { closeTab(it) }
            }
        })
    }
    private val hint = JLabel(t("ssh.noTabs"), SwingConstants.CENTER).apply { foreground = Color.GRAY }
    private val content = JPanel(CardLayout())
    private val connectingLabel = JLabel(t("ssh.connecting", server.name), SwingConstants.CENTER)
    private val errorLabel = JLabel("", SwingConstants.CENTER).apply { foreground = Color(0x8C1D18) }
    private val lossLabel = JLabel().apply { foreground = Color(0x8C1D18) }
    private val lossBar = JPanel(BorderLayout(10, 0)).apply {
        background = Color(0xFDECEA)
        border = BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, Color(0xF2B8B5)), BorderFactory.createEmptyBorder(5, 12, 5, 8))
        add(lossLabel, BorderLayout.CENTER)
        add(JButton(t("loss.reconnect")).apply { isFocusable = false; addActionListener { reconnect() } }, BorderLayout.EAST)
        isVisible = false
    }
    private val noteLabel = JLabel(" ").apply { foreground = Color(0x8C1D18); border = BorderFactory.createEmptyBorder(2, 8, 2, 8); isVisible = false }
    private var terminalCount = 0

    /** Цепочка оборвалась или восстановлена (для красной точки на кнопке). */
    var onLostChanged: (Boolean) -> Unit = {}

    @Volatile private var closed = false

    private val terminalIcon = Icons.action("terminal")
    private val filesIcon = Icons.action("files")
    private val fileIcon = Icons.action("script")

    init {
        val buttons = JPanel(FlowLayout(FlowLayout.RIGHT, 2, 2)).apply {
            isOpaque = false
            add(Ui.toolButton("terminal", t("ssh.newTerminal")) { newTerminal() })
            add(Ui.toolButton("files", t("ssh.newFiles")) { newFiles() })
        }
        // кнопки внутри полосы вкладок справа: линия под вкладками идёт до края окна
        pane.strip.putClientProperty(FlatClientProperties.TABBED_PANE_TRAILING_COMPONENT, buttons)
        // небольшой зазор под заголовками вкладок, как у вкладок базы
        content.border = BorderFactory.createEmptyBorder(4, 0, 0, 0)
        content.add(hint, "hint")
        content.add(pane.host, "tabs")
        val ready = JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                add(lossBar, BorderLayout.NORTH)
                add(pane.strip, BorderLayout.CENTER)
            }, BorderLayout.NORTH)
            add(content, BorderLayout.CENTER)
            add(noteLabel, BorderLayout.SOUTH)
        }
        add(JPanel(BorderLayout(0, 12)).apply {
            add(connectingLabel, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.CENTER)).apply { add(JProgressBar().apply { isIndeterminate = true; preferredSize = java.awt.Dimension(160, 8) }) }, BorderLayout.SOUTH)
            border = BorderFactory.createEmptyBorder(0, 0, 200, 0)
        }, CONNECTING)
        add(JPanel(BorderLayout(0, 12)).apply {
            add(errorLabel, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.CENTER)).apply { add(JButton(t("ssh.retry")).apply { addActionListener { connect() } }) }, BorderLayout.SOUTH)
            border = BorderFactory.createEmptyBorder(0, 0, 200, 0)
        }, ERROR)
        add(ready, READY)
        pane.addChangeListener { updateContent(); SwingUtilities.invokeLater { (pane.selectedComponent as? Focusable)?.focusContent() } }
    }

    private fun card(name: String) = (layout as CardLayout).show(this, name)

    private fun updateContent() = (content.layout as CardLayout).show(content, if (pane.tabCount == 0) "hint" else "tabs")

    private val noteTimer = javax.swing.Timer(7000) { noteLabel.text = " "; noteLabel.isVisible = false; revalidate() }.apply { isRepeats = false }

    /** Короткое сообщение об ошибке под вкладками (исчезает само). */
    private fun note(text: String) = SwingUtilities.invokeLater { noteLabel.text = text; noteLabel.toolTipText = text; noteLabel.isVisible = true; revalidate(); noteTimer.restart() }

    /** Поднимает цепочку SSH (в фоне; диалоги доверия хосту и пароля показывает [Tunnels.ui]); после успеха открывает первый терминал. */
    fun connect() {
        card(CONNECTING)
        thread(isDaemon = true, name = "ssh-connect") {
            try {
                val c = ConnectGuard.run { SshConnection.open(server, request()) }
                if (closed) { c.close(); return@thread }
                c.onBroken.add { reason -> SwingUtilities.invokeLater { if (!closed) setLost(reason) } }
                SwingUtilities.invokeLater {
                    if (closed) { c.close(); return@invokeLater }
                    connection = c
                    card(READY)
                    open(pending ?: SshKind.TERMINAL)
                    pending = null
                }
            } catch (e: Throwable) {
                SwingUtilities.invokeLater {
                    if (closed) return@invokeLater
                    errorLabel.text = "<html><body style='width:480px;text-align:center'>${(e.message ?: e.toString()).replace("<", "&lt;")}</body></html>"
                    card(ERROR)
                }
            }
        }
    }

    private var pending: SshKind? = null

    /** Открывает вкладку выбранного вида; пока идёт подключение, запоминает выбор и откроет её после него. */
    fun open(kind: SshKind) {
        if (connection == null) { pending = kind; return }
        if (kind == SshKind.TERMINAL) newTerminal() else newFiles()
    }

    private fun setLost(reason: String?) {
        lossBar.isVisible = reason != null
        lossLabel.text = reason?.let { t("ssh.lost", server.name, it) } ?: ""
        onLostChanged(reason != null)
        revalidate()
    }

    private fun reconnect() {
        val c = connection ?: return connect()
        lossLabel.text = t("ssh.reconnecting")
        thread(isDaemon = true, name = "ssh-reconnect") {
            try {
                c.session() // чинит цепочку от первого мёртвого звена (свои пределы времени, ждёт диалоги)
                SwingUtilities.invokeLater { setLost(null); files().forEach { it.reload() } }
            } catch (e: Throwable) {
                SwingUtilities.invokeLater { setLost(e.message ?: e.toString()) }
            }
        }
    }

    // ---------- вкладки ----------

    /** Вкладка, которой можно вернуть фокус содержимого. */
    interface Focusable { fun focusContent() }

    private fun tabComponents(): List<Component> = (0 until pane.tabCount).map { pane.getComponentAt(it) }

    private fun files(): List<SftpTab> = tabComponents().filterIsInstance<SftpTab>()

    private fun addTab(title: String, icon: javax.swing.Icon?, c: Component, tip: String? = null) {
        pane.addTab(title, icon, c, tip)
        pane.selectedIndex = pane.indexOfComponent(c)
        updateContent()
    }

    private fun closeTab(index: Int) {
        if (index < 0 || index >= pane.tabCount) return
        val c = pane.getComponentAt(index)
        if (c is FileEditTab && !c.confirmClose(this)) return
        pane.removeTabAt(index)
        (c as? TerminalTab)?.dispose()
        (c as? SftpTab)?.dispose()
        updateContent()
    }

    /** Закрывает выбранную вкладку (Cmd+W при показанной области сервера). */
    fun cycleTab(delta: Int) { if (pane.tabCount > 0) pane.selectedIndex = (pane.selectedIndex + delta + pane.tabCount) % pane.tabCount }
    fun closeSelectedTab() { if (pane.selectedIndex >= 0) closeTab(pane.selectedIndex) }

    private fun titleChanged(c: Component, title: String) {
        val i = pane.indexOfComponent(c)
        if (i >= 0) pane.setTitleAt(i, title)
    }

    fun newTerminal() {
        val c = connection ?: return
        val n = ++terminalCount
        val tab = TerminalTab(c, "${t("ssh.terminal")} $n") { term -> if (!closed) SwingUtilities.invokeLater { endTerminal(term) } }
        addTab(tab.title, terminalIcon, tab)
        tab.start()
    }

    private var filesCount = 0

    /** Новая вкладка файлов: слева компьютер, справа сервер. */
    fun newFiles() {
        val c = connection ?: return
        val n = ++filesCount
        val tab = SftpTab(server.id, { c }, ::openFile)
        addTab(if (n == 1) t("ssh.files") else "${t("ssh.files")} $n", filesIcon, tab)
        tab.start()
    }

    /** Оболочка закрылась: после обычного выхода вкладка убирается, после обрыва связи остаётся с текстом. */
    private fun endTerminal(tab: TerminalTab) {
        if (pane.indexOfComponent(tab) < 0) return
        if (connection?.brokenReason != null || !(connection?.alive ?: false)) {
            tab.notice(t("ssh.terminalLost"))
            return
        }
        closeTab(pane.indexOfComponent(tab))
    }

    /**
     * Открывает файл панели «SFTP» по правилам из настроек: во встроенном редакторе, программой системы или другой программой.
     * Файл сервера для внешней программы скачивается во временную папку, пока панель открыта, правки возвращаются на сервер.
     * Без подходящего правила текст до 20 МБ открывается встроенным редактором, двоичный и большой файл программой системы.
     */
    private fun openFile(remote: Boolean, e: FsEntry) {
        val c = connection ?: return
        val path = e.path
        if (remote) {
            val existing = tabComponents().filterIsInstance<FileEditTab>().firstOrNull { it.remote && it.path == path }
            if (existing != null) { pane.selectedComponent = existing; return }
        } else {
            val existing = tabComponents().filterIsInstance<FileEditTab>().firstOrNull { !it.remote && it.path == path }
            if (existing != null) { pane.selectedComponent = existing; return }
        }
        val sftpSettings = SettingsStore.current.sftp
        val rule = sftpSettings.openerFor(e.name)
        // правило для типа файла, иначе программа по умолчанию; пусто (встроенный редактор по умолчанию) это проверка ниже
        val configured: String? = rule?.program ?: sftpSettings.defaultProgram.takeIf { it.isNotBlank() }
        thread(isDaemon = true, name = "sftp-open") {
            try {
                var program: String? = configured   // null: правила и программы по умолчанию нет (встроенный редактор с запасным путём)
                var head: ByteArray? = null
                if (program == null) {
                    // встроенный редактор по умолчанию: двоичный или слишком большой файл открывается программой системы
                    program = if (e.size > FileOpeners.MAX_EDIT) "system" else {
                        head = if (remote) c.files().read(path).use { it.readNBytes(8000) } else File(path).inputStream().use { it.readNBytes(8000) }
                        if (FileOpeners.looksBinary(head)) "system" else ""
                    }
                }
                when {
                    program.isEmpty() -> {
                        if (e.size > FileOpeners.MAX_EDIT) { note(t("ssh.fileTooBig", e.name, FileOpeners.MAX_EDIT / (1024 * 1024))); return@thread }
                        val store: ByteStore = if (remote) RemoteStore(c, path) else LocalStore(File(path))
                        val bytes = store.read()
                        SwingUtilities.invokeLater {
                            val tab = FileEditTab(store, e.name, bytes, { note(it) })
                            tab.remote = remote
                            tab.onTitle = { titleChanged(tab, it) }
                            addTab(tab.title, fileIcon, tab, path)
                        }
                    }
                    !remote -> FileOpeners.launch(program, File(path))
                    else -> {
                        val dir = Files.createTempDirectory("avianfire-sftp").toFile().also { it.deleteOnExit() }
                        val local = File(dir, e.name).also { it.deleteOnExit() }
                        c.files().read(path).use { input -> local.outputStream().use { input.copyTo(it) } }
                        FileOpeners.launch(program, local)
                        FileOpeners.watch(local, { !closed }, { bytes -> RemoteStore(c, path).write(bytes) }, { note(it) })
                    }
                }
            } catch (ex: Throwable) {
                if (remote) c.resetFiles()
                note(ex.message ?: ex.toString())
            }
        }
    }

    // ---------- закрытие ----------

    /** Есть ли несохранённые удалённые файлы. */
    fun hasUnsaved(): Boolean = tabComponents().any { (it as? FileEditTab)?.modified == true }

    /** Спрашивает о несохранённых удалённых файлах (false: пользователь отказался); сама ничего не закрывает. */
    fun confirmClose(): Boolean {
        for (c in tabComponents()) if (c is FileEditTab && !c.confirmClose(this)) return false
        return true
    }

    /** Закрывает панель: спрашивает о несохранённом (false: пользователь отказался), закрывает терминалы, файлы и цепочку SSH. */
    fun close(): Boolean {
        if (!confirmClose()) return false
        closed = true
        for (c in tabComponents()) { (c as? TerminalTab)?.dispose(); (c as? SftpTab)?.dispose() }
        val c = connection
        connection = null
        if (c != null) thread(isDaemon = true, name = "ssh-close") { runCatching { c.close() } }
        return true
    }

    override fun requestFocusInWindow(): Boolean = (pane.selectedComponent as? Focusable)?.let { it.focusContent(); true } ?: super.requestFocusInWindow()

    private companion object {
        const val CONNECTING = "connecting"
        const val ERROR = "error"
        const val READY = "ready"
        const val MAX_EDIT = 20L * 1024 * 1024
    }
}

/** Панель терминала, умеющая перечитать шрифт из настроек на лету (метод у JediTerm защищённый). */
private class AvianTermPanel(settings: SettingsProvider, buffer: TerminalTextBuffer, style: StyleState) : TerminalPanel(settings, buffer, style) {
    /** Дополнительные пункты меню правого щелчка (после стандартных); вызывается при каждом показе меню. */
    var extraActions: () -> List<TerminalAction> = { emptyList() }
    fun refreshFont() = reinitFontAndResize()
    override fun getActions(): List<TerminalAction> = super.getActions() + extraActions()
}

private class AvianTermWidget(settings: SettingsProvider) : JediTermWidget(100, 30, settings) {
    override fun createTerminalPanel(settings: SettingsProvider, style: StyleState, buffer: TerminalTextBuffer): TerminalPanel = AvianTermPanel(settings, buffer, style)
    fun refreshFont() { (terminalPanel as? AvianTermPanel)?.refreshFont() }
    fun extraActions(provider: () -> List<TerminalAction>) { (terminalPanel as? AvianTermPanel)?.extraActions = provider }
}

/** Вкладка терминала: JediTerm поверх канала shell. Канал открывается в фоне, пока идёт подключение, виден пустой терминал. */
class TerminalTab(private val connection: SshConnection, val title: String, private val ended: (TerminalTab) -> Unit) : JPanel(BorderLayout()), ServerPanel.Focusable {
    private val settings = object : DefaultSettingsProvider() {
        override fun getTerminalFont(): java.awt.Font = EditorFont.create().deriveFont(java.awt.Font.PLAIN)
        override fun getTerminalFontSize(): Float = SettingsStore.current.editorFontSize.toFloat()
        override fun audibleBell() = false

        // названия пунктов меню правого щелчка JediTerm зашиты в его настройках по умолчанию (по-английски): подменяем текст, сочетания клавиш прежние
        private fun named(base: com.jediterm.terminal.ui.TerminalActionPresentation, key: String) =
            com.jediterm.terminal.ui.TerminalActionPresentation(t(key), base.keyStrokes)
        override fun getOpenUrlActionPresentation() = named(super.getOpenUrlActionPresentation(), "ssh.term.openUrl")
        override fun getCopyActionPresentation() = named(super.getCopyActionPresentation(), "ssh.term.copy")
        override fun getPasteActionPresentation() = named(super.getPasteActionPresentation(), "ssh.term.paste")
        override fun getClearBufferActionPresentation() = named(super.getClearBufferActionPresentation(), "ssh.term.clear")
        override fun getPageUpActionPresentation() = named(super.getPageUpActionPresentation(), "ssh.term.pageUp")
        override fun getPageDownActionPresentation() = named(super.getPageDownActionPresentation(), "ssh.term.pageDown")
        override fun getLineUpActionPresentation() = named(super.getLineUpActionPresentation(), "ssh.term.lineUp")
        override fun getLineDownActionPresentation() = named(super.getLineDownActionPresentation(), "ssh.term.lineDown")
        override fun getFindActionPresentation() = named(super.getFindActionPresentation(), "ssh.term.find")
        override fun getSelectAllActionPresentation() = named(super.getSelectAllActionPresentation(), "ssh.term.selectAll")
    }
    private val widget = AvianTermWidget(settings)
    @Volatile private var disposed = false

    /** Смена шрифта в настройках применяется к открытым терминалам сразу. */
    private val fontListener: () -> Unit = { SwingUtilities.invokeLater { if (!disposed) widget.refreshFont() } }

    /**
     * JediTerm рисует мигающий курсор прямо на поверхности окна; когда терминал сдвигается или скрывается (открылась вкладка, закрылась
     * соседняя, поменялся размер), след курсора на прежнем месте оставался чёрной полоской под вкладками. Окно перерисовывается целиком
     * (не чаще раза в 120 мс).
     */
    private val cleanup = javax.swing.Timer(120) { rootPane?.repaint() ?: parent?.repaint() }.apply { isRepeats = false }

    init {
        add(widget, BorderLayout.CENTER)
        val repaintAround = object : java.awt.event.ComponentAdapter() {
            override fun componentMoved(e: java.awt.event.ComponentEvent) = cleanup.restart()
            override fun componentResized(e: java.awt.event.ComponentEvent) = cleanup.restart()
            override fun componentShown(e: java.awt.event.ComponentEvent) = cleanup.restart()
            override fun componentHidden(e: java.awt.event.ComponentEvent) { rootPane?.repaint(); cleanup.restart() }
        }
        widget.addComponentListener(repaintAround)
        addComponentListener(repaintAround)
        SettingsStore.addListener(fontListener)
        widget.extraActions { passwordActions() }
        widget.addListener(object : TerminalWidgetListener {
            override fun allSessionsClosed(w: TerminalWidget) { if (!disposed) ended(this@TerminalTab) }
        })
    }

    /**
     * Пункты «Вставить пароль» (вход по SSH, если это пароль) и «Вставить пароль sudo» (если задан в сервере): пароль уходит прямо в PTY,
     * без буфера обмена и без Enter (на запросе `sudo` ввод не отображается и в историю оболочки не попадает).
     */
    private fun passwordActions(): List<TerminalAction> {
        val server = connection.server
        val list = ArrayList<TerminalAction>()
        fun add(name: String, secret: () -> String?) {
            val action = TerminalAction(TerminalActionPresentation(name, emptyList<javax.swing.KeyStroke>())) {
                secret()?.takeIf { it.isNotEmpty() }?.let { @Suppress("DEPRECATION") widget.terminalStarter?.sendString(it, false) }
                widget.requestFocusInWindow()
                true
            }
            list += action.separatorBefore(list.isEmpty())
        }
        if (server.login.auth == Auth.PASSWORD) {
            val has = Servers.hasSecret(server.login)
            if (has) add(t("ssh.pastePassword")) { Servers.secretOf(server.login) }
        }
        if (server.sudoSecretId.isNotEmpty() && SecretStore.app.has(server.sudoSecretId)) add(t("ssh.pasteSudoPassword")) { SecretStore.app.get(server.sudoSecretId) }
        return list
    }

    fun start() {
        thread(isDaemon = true, name = "ssh-terminal") {
            try {
                val tty = connection.openShell(TermSize(100, 30))
                SwingUtilities.invokeLater {
                    if (disposed) { tty.close(); return@invokeLater }
                    widget.ttyConnector = tty
                    widget.start()
                    widget.requestFocusInWindow()
                }
            } catch (e: Throwable) {
                SwingUtilities.invokeLater { if (!disposed) notice(t("ssh.terminalFailed", e.message ?: e.toString())) }
            }
        }
    }

    /** Пишет в терминал служебную строку (после обрыва или ошибки открытия). */
    fun notice(text: String) {
        runCatching { widget.terminal.nextLine(); widget.terminal.writeCharacters("[$text]"); widget.terminal.nextLine() }
    }

    fun dispose() {
        disposed = true
        SettingsStore.removeListener(fontListener)
        val root = rootPane
        runCatching { widget.close() }
        // курсор мог дорисовать след в последний момент: окно перерисовывается и после закрытия
        javax.swing.Timer(200) { root?.repaint() }.apply { isRepeats = false; start() }
    }

    override fun focusContent() { widget.requestFocusInWindow() }
}

/** Вкладка файла сервера или этого компьютера: редактор текста, сохранение (Cmd+S и кнопка), «Перечитать». Кодировка определяется по содержимому. */
class FileEditTab(private val store: ByteStore, val fileName: String, bytes: ByteArray, private val fail: (String) -> Unit) : JPanel(BorderLayout()), ServerPanel.Focusable {
    private val detected = FileEncoding.detect(bytes)
    private var charset: Charset = detected.charset
    private var bom: ByteArray = bytes.copyOf(detected.bomLength)
    private val editor = CodeEditor(30, 100, null, editable = true, plain = true, templates = false, completion = false, normalizeEol = false)
    private val saveButton: JButton
    var modified = false
        private set

    /** Файл лежит на сервере (иначе на этом компьютере): для поиска уже открытой вкладки. */
    var remote = false
    val path: String get() = store.path
    var onTitle: (String) -> Unit = {}
    private var loading = true

    val title: String get() = (if (modified) "* " else "") + fileName

    init {
        editor.text = FileEncoding.decode(bytes, charset, detected.bomLength)
        editor.caretPosition = 0
        editor.discardAllEdits()
        loading = false
        saveButton = Ui.toolButton("save", t("ssh.save")) { save() }
        val bar = JPanel(FlowLayout(FlowLayout.LEFT, 4, 2)).apply {
            add(saveButton)
            add(Ui.toolButton("refresh", t("ssh.reread")) { reread() })
            add(JLabel(store.path).apply { foreground = Color.GRAY; border = BorderFactory.createEmptyBorder(0, 8, 0, 0) })
            add(JLabel(charset.displayName()).apply { foreground = Color.GRAY; border = BorderFactory.createEmptyBorder(0, 8, 0, 0) })
        }
        add(bar, BorderLayout.NORTH)
        add(RTextScrollPane(editor), BorderLayout.CENTER)
        saveButton.isEnabled = false
        editor.document.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent?) = changed()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent?) = changed()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent?) {}
        })
        val key = javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_S, java.awt.Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx)
        editor.inputMap.put(key, "remote-save")
        editor.actionMap.put("remote-save", object : javax.swing.AbstractAction() { override fun actionPerformed(e: java.awt.event.ActionEvent?) = save() })
    }

    private fun changed() {
        if (loading || modified) return
        modified = true
        saveButton.isEnabled = true
        onTitle(title)
    }

    private fun setClean() {
        modified = false
        saveButton.isEnabled = false
        onTitle(title)
    }

    fun save() {
        if (!modified) return
        val text = editor.text
        val bad = FileEncoding.unmappable(text, charset)
        if (bad.isNotEmpty()) { fail(t("ssh.unmappable", charset.displayName(), bad.take(5).joinToString(" "))); return }
        val data = bom + text.toByteArray(charset)
        thread(isDaemon = true, name = "sftp-save") {
            try {
                store.write(data)
                SwingUtilities.invokeLater { setClean() }
            } catch (e: Throwable) {
                SwingUtilities.invokeLater { fail(e.message ?: e.toString()) }
            }
        }
    }

    private fun reread() {
        if (modified && JOptionPane.showConfirmDialog(this, t("ssh.reread.confirm", fileName), t("ssh.reread"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
        thread(isDaemon = true, name = "sftp-reread") {
            try {
                val data = store.read()
                SwingUtilities.invokeLater {
                    val d = FileEncoding.detect(data)
                    charset = d.charset
                    bom = data.copyOf(d.bomLength)
                    loading = true
                    editor.text = FileEncoding.decode(data, charset, d.bomLength)
                    editor.caretPosition = 0
                    editor.discardAllEdits()
                    loading = false
                    setClean()
                }
            } catch (e: Throwable) {
                SwingUtilities.invokeLater { fail(e.message ?: e.toString()) }
            }
        }
    }

    /** Закрытие вкладки: при несохранённых правках спрашивает «Сохранить / Не сохранять / Отмена»; false: отмена. */
    fun confirmClose(owner: Component): Boolean {
        if (!modified) return true
        val answer = JOptionPane.showOptionDialog(
            owner, t("ssh.unsaved", fileName), fileName, JOptionPane.YES_NO_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE, null,
            arrayOf(t("ssh.unsaved.save"), t("ssh.unsaved.discard"), t("common.cancel")), t("ssh.unsaved.save"),
        )
        return when (answer) {
            0 -> { saveAndWait(); !modified }
            1 -> true
            else -> false
        }
    }

    private fun saveAndWait() {
        val text = editor.text
        val data = bom + text.toByteArray(charset)
        try {
            store.write(data)
            setClean()
        } catch (e: Throwable) {
            fail(e.message ?: e.toString())
        }
    }

    override fun focusContent() { editor.requestFocusInWindow() }
}
