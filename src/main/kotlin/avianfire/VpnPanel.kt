package avianfire

import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Window
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.SwingUtilities
import javax.swing.SwingWorker
import javax.swing.Timer

/**
 * Раздел «VPN L2TP» окна «Базы данных»: связь с программой vpn2port. Показывает VPN, используемые в AvianFire, и остальные, разрешённые
 * ему в vpn2port; пока связи нет, говорит, что поставить. Настраивают, включают и выключают VPN в самом vpn2port.
 */
class VpnPanel(private val parent: () -> Window?) : JPanel(BorderLayout()) {
    private val used = TileGrid()
    private val other = TileGrid()
    private val usedTitle = title("vpn.app.used")
    private val otherTitle = title("vpn.app.available")
    private val intro = wrapped(t("vpn.app.intro")).apply { border = BorderFactory.createEmptyBorder(8, 0, 0, 0) }
    /** Что нашлось на компьютере; до первого поиска [searched] ложно. */
    internal var program: VpnTools.Program? = null
    internal var searched = false
    private val programState = JLabel(" ")
    private val programField = javax.swing.JTextField().apply {
        toolTipText = t("vpn.app.command.tip")
        // в поле всегда сохранённое: пустое означает «искать самим», найденное тогда видно подсказкой
        text = SettingsStore.current.vpn2portPath
        putClientProperty(com.formdev.flatlaf.FlatClientProperties.TEXT_FIELD_SHOW_CLEAR_BUTTON, true)
        // сохраняется сразу: приложение могут закрыть, не уводя курсор из поля
        document.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent?) = saveCommand()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent?) = saveCommand()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent?) = saveCommand()
        })
        // а программа ищется, когда ввод закончен
        addActionListener { probe() }
        addFocusListener(object : java.awt.event.FocusAdapter() {
            override fun focusLost(e: java.awt.event.FocusEvent) { if (!e.isTemporary) probe() }
        })
    }
    /** Что идёт сейчас или почему не вышло: под командой запуска, чтобы было видно сразу после нажатия. */
    private val status = wrapped("")
    /** Ответ приложения; `null`, пока не спрашивали или спросить не удалось. */
    internal var remote: List<VpnRemote>? = null
    private var asking = false

    private val openButton = Ui.toolButton("view-tabs", t("vpn.app.open")) { ask({ Vpns.app.show() }) {} }
    /** Одна кнопка: ищет программу заново, связывается с ней (при необходимости запускает) и читает список. */
    private val refreshButton = Ui.toolButton("check-link", t("vpn.app.connect")) { probe(); load(true) }
    private val migrateButton = Ui.toolButton("export", t("vpn.app.transfer")) {
        VpnMigrationDialog(parent()) { list -> list.forEach { Servers.removeVpn(it.id, ServerTiles.entries()) }; ServerTiles.changed() }.isVisible = true
        load(false)
    }

    private fun title(key: String) = JLabel(t(key)).apply {
        font = font.deriveFont(java.awt.Font.BOLD)
        border = BorderFactory.createEmptyBorder(8, 16, 0, 0)
    }

    /** Обычный текст с переносом по ширине окна: у подписи с HTML ширину пришлось бы задавать числом. */
    private fun wrapped(text: String) = javax.swing.JTextArea(text).apply {
        lineWrap = true; wrapStyleWord = true; isEditable = false; isFocusable = false; isOpaque = false
        font = javax.swing.UIManager.getFont("Label.font")
        // без своих полей у текстовой области строки начинаются вровень с названием
        margin = java.awt.Insets(0, 0, 0, 0); border = BorderFactory.createEmptyBorder()
        // высота зависит от ширины, а та известна только после раскладки
        addComponentListener(object : java.awt.event.ComponentAdapter() {
            private var width = 0
            override fun componentResized(e: java.awt.event.ComponentEvent) {
                if (e.component.width != width) { width = e.component.width; SwingUtilities.invokeLater { revalidate() } }
            }
        })
    }

    /** Верхний блок: название, версия и действия в одну строку, под ними команда запуска. */
    private fun programBlock() = JPanel(GridBagLayout()).apply {
        border = BorderFactory.createCompoundBorder(
            BorderFactory.createMatteBorder(0, 0, 1, 0, javax.swing.UIManager.getColor("Component.borderColor") ?: Color.LIGHT_GRAY),
            BorderFactory.createEmptyBorder(8, 16, 10, 16),
        )
        val at = GridBagConstraints().apply { gridx = 0; weightx = 1.0; anchor = GridBagConstraints.WEST; fill = GridBagConstraints.HORIZONTAL }
        add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
            add(JLabel("vpn2port").apply { font = font.deriveFont(java.awt.Font.BOLD, font.size2D + 4f) })
            add(javax.swing.Box.createHorizontalStrut(10))
            add(programState)
            add(javax.swing.Box.createHorizontalStrut(14))
            add(refreshButton); add(openButton)
            add(Ui.toolButton("download", t("vpn.app.download")) { browse(VpnTools.DOWNLOAD) })
            add(Ui.toolButton("info", t("vpn.app.about")) { VpnAboutDialog(parent()).isVisible = true })
        }, at)
        add(JPanel(BorderLayout(6, 0)).apply {
            add(programField, BorderLayout.CENTER)
            add(JButton("…").apply {
                toolTipText = t("vpn.tool.choose")
                addActionListener { SwingUtilities.getWindowAncestor(this)?.let { if (chooseProgram(it)) { programField.text = SettingsStore.current.vpn2portPath; probe(); load(true) } } }
            }, BorderLayout.EAST)
        }, at.apply { insets = java.awt.Insets(4, 0, 0, 0) })
        add(status, at.apply { insets = java.awt.Insets(4, 0, 0, 0) })
        add(intro, at.apply { insets = java.awt.Insets(0, 0, 0, 0) })
    }

    private fun say(text: String, color: Color) {
        status.text = text
        status.foreground = color
        status.isVisible = text.isNotEmpty()
        revalidate(); repaint()
    }

    private fun saveCommand() {
        val typed = programField.text.trim()
        if (typed == SettingsStore.current.vpn2portPath) return
        runCatching { SettingsStore.rememberVpn2port(typed) }.onFailure { say(errorMessage(it), Color(0xC62828)) }
        if (!Vpns.app.connected) say("", Color.GRAY)
    }

    /** Ищет программу в фоне: версию спрашивает запуск консольной. */
    private fun probe() {
        searched = false
        render()
        object : SwingWorker<Pair<VpnTools.Program?, String>, Unit>() {
            override fun doInBackground() = VpnTools.program() to VpnTools.defaultPath().orEmpty()
            override fun done() {
                val (found, auto) = runCatching { get() }.getOrNull() ?: return
                program = found
                searched = true
                programField.putClientProperty(com.formdev.flatlaf.FlatClientProperties.PLACEHOLDER_TEXT, auto.ifEmpty { t("vpn.app.command.tip") })
                programField.repaint()
                render()
            }
        }.execute()
    }

    /**
     * Рядом с названием версия программы из поля; когда получить её не удалось или она стара, значок ошибки с причиной в подсказке.
     * Запущена при этом может быть другая (связь идёт с запущенной): тогда сказано и это.
     */
    private fun showProgram() {
        val connected = Vpns.app.connected
        val running = Vpns.app.appVersion.takeIf { connected && it.isNotEmpty() }
        val chosen = program?.version
        val version = chosen ?: running.takeIf { !searched }
        val other = running != null && searched && running != chosen
        val problem = when {
            !searched -> null
            chosen == null -> t(if (program == null) "vpn.app.program.missing" else "vpn.app.program.noVersion")
            VpnTools.tooOld(chosen) -> t("vpn.app.program.old", chosen, VpnTools.MIN_VERSION)
            else -> null
        }
        val text = listOfNotNull(version?.let { t("vpn.tool.version", it) }, running?.takeIf { other }?.let { t("vpn.app.program.running", it) })
        programState.text = if (text.isEmpty() && !searched) t("vpn.app.program.searching") else text.joinToString(" · ")
        programState.icon = problem?.let { Icons.large("fail", 16) }
        programState.toolTipText = problem ?: if (other) t("vpn.app.program.other") else if (connected) t("vpn.app.program.connected") else null
        programState.foreground = when {
            problem != null -> Color(0xC62828)
            other -> Color(0xB07800)
            connected -> Color(0x2E9E5B)
            else -> Color.GRAY
        }
        openButton.isVisible = connected
        status.isVisible = status.text.isNotBlank()
        intro.isVisible = !connected && !Vpns.paired
    }

    init {
        val listBar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            border = BorderFactory.createEmptyBorder(8, 10, 0, 6)
            add(migrateButton)
        }
        val top = JPanel(BorderLayout()).apply { add(programBlock(), BorderLayout.NORTH); add(listBar, BorderLayout.CENTER) }
        val body = JPanel(GridBagLayout())
        val at = GridBagConstraints().apply { gridx = 0; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; anchor = GridBagConstraints.NORTHWEST }
        listOf<JComponent>(usedTitle, used, otherTitle, other).forEach { body.add(it, at) }
        at.weighty = 1.0
        body.add(JPanel(), at)
        add(top, BorderLayout.NORTH)
        add(JScrollPane(body).apply {
            border = BorderFactory.createEmptyBorder()
            horizontalScrollBarPolicy = javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        }, BorderLayout.CENTER)

        used.onSelect = { tile -> if (tile != null) other.select(null); updateButtons() }
        other.onSelect = { tile -> if (tile != null) used.select(null); updateButtons() }
        used.onDelete = { selected()?.let { remove(it) } }
        used.onActivate = { selected()?.let { ServerTiles.showUsage(parent(), it.name, usage(it)) } }
        used.menuFor = {
            selected()?.let { v ->
                JPopupMenu().apply {
                    add(Ui.item(t("srv.usage")) { ServerTiles.showUsage(parent(), v.name, usage(v)) })
                    add(Ui.item(t("vpn.app.remove")) { remove(v) })
                }
            }
        }
        render()
        // состояния меняются в vpn2port: пока раздел на экране и связь есть, переспрашиваем
        val timer = Timer(3000) { if (isShowing && Vpns.app.connected) load(false, quiet = true) }.apply { start() }
        addHierarchyListener {
            if (it.changeFlags and java.awt.event.HierarchyEvent.DISPLAYABILITY_CHANGED.toLong() != 0L && !isDisplayable) timer.stop()
        }
    }

    private fun selected(): VpnEntry? = used.selected?.let { Servers.vpn(it.id as String) }

    private fun usage(v: VpnEntry): UsageGroups = listOf(
        t("srv.used.list.forwards") to Servers.forwards.filter { it.vpnId == v.id }.map { it.name },
        t("srv.used.list.sshServers") to Servers.servers.filter { it.vpnId == v.id }.map { it.name },
        t("srv.used.list.dbServers") to Servers.dbServers.filter { it.vpnId == v.id }.map { it.name },
    )

    private fun remove(v: VpnEntry) {
        val usage = Servers.Usage(dbServers = Servers.dbServers.count { it.vpnId == v.id }, servers = Servers.servers.count { it.vpnId == v.id }, forwards = Servers.forwards.count { it.vpnId == v.id })
        if (!ServerDialogs.confirmDelete(parent(), v.name, usage, "vpn.confirmDeleteUsed")) return
        Servers.removeVpn(v.id, ServerTiles.entries())
        ServerTiles.changed()
        render()
    }

    /** Показ раздела: спрашивает приложение, только если доступ уже давали. */
    fun refresh() {
        probe()
        render()
        if (Vpns.paired) load(false)
    }

    private fun load(requested: Boolean, quiet: Boolean = false) {
        if (!requested && !Vpns.paired) return render()
        ask({ Vpns.app.list() }, quiet) { remote = it }
    }

    private fun <T> ask(work: () -> T, quiet: Boolean = false, done: (T) -> Unit) {
        if (asking) return
        asking = true
        if (!quiet) { say(t("vpn.app.asking"), Color.GRAY); refreshButton.isEnabled = false }
        object : SwingWorker<T, Unit>() {
            override fun doInBackground() = work()
            override fun done() {
                asking = false
                refreshButton.isEnabled = true
                try {
                    done(get())
                    say("", Color.GRAY)
                } catch (e: Exception) {
                    remote = null
                    say(if (e.cause is VpnCancelled) "" else errorMessage(e.cause ?: e), Color(0xC62828))
                }
                render()
            }
        }.execute()
    }

    private var signature = ""

    internal fun render() {
        val known = remote
        val entries = Servers.vpns.sortedBy { it.name.lowercase() }
        val usedTiles = entries.map { v ->
            val r = known?.firstOrNull { it.id == v.appId }
            val count = usage(v).sumOf { it.second.size }
            val where = if (count == 0) t("vpn.app.unused") else t("vpn.app.usedBy", count)
            val sub = when {
                v.legacy -> t("vpn.app.legacy")
                known != null && r == null -> t("vpn.app.noAccess")
                r != null && r.name != v.name -> t("vpn.app.remoteName", r.name) + " · " + where
                else -> where
            }
            val bad = v.legacy || known != null && r == null
            Tile(v.id, v.name, sub, TileGlyph.SHIELD, colorOf(r?.status, bad), badge = if (bad) "!" else null)
        }
        val otherTiles = known.orEmpty().filter { r -> entries.none { it.appId == r.id } }.sortedBy { it.name.lowercase() }
            .map { Tile(it.id, it.name, t("vpn.app.state.${it.status.ifEmpty { "off" }}"), TileGlyph.SHIELD, colorOf(it.status, false)) }
        showProgram()
        usedTitle.isVisible = usedTiles.isNotEmpty()
        used.isVisible = usedTiles.isNotEmpty()
        otherTitle.isVisible = otherTiles.isNotEmpty()
        other.isVisible = otherTiles.isNotEmpty()
        val sig = (usedTiles + otherTiles).joinToString("|") { "${it.id}/${it.title}/${it.subtitle}/${it.accent.rgb}" } + "#${usedTiles.size}"
        if (sig != signature) {
            signature = sig
            val inOther = other.selectedId
            used.setTiles(usedTiles)
            other.setTiles(otherTiles)
            // выделение одно на два списка
            if (inOther != null && otherTiles.any { it.id == inOther }) { other.select(inOther); used.select(null) } else if (usedTiles.isNotEmpty()) other.select(null)
            revalidate(); repaint()
        }
        updateButtons()
    }

    private fun colorOf(status: String?, bad: Boolean) = Color(
        when {
            bad -> 0xC62828
            status == "connected" -> 0x2E9E5B
            status == "connecting" || status == "waiting" -> 0xE0A800
            status == "failed" -> 0xC62828
            else -> 0x9AA0A6
        },
    )

    private fun updateButtons() {
        migrateButton.isVisible = Servers.vpns.any { it.legacy }
        // панель у списка нужна только ради переноса
        migrateButton.parent?.isVisible = migrateButton.isVisible
    }
}
