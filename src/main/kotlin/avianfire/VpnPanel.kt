package avianfire

import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import java.awt.Window
import javax.swing.BorderFactory
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JSeparator
import javax.swing.JTextArea
import javax.swing.SwingConstants
import javax.swing.SwingWorker
import javax.swing.Timer

/** Раздел «VPN» окна «Базы данных»: записи L2TP/IPsec, подключение и отключение двойным щелчком, состояние на плитке. */
class VpnPanel(private val parent: () -> Window?) : JPanel(BorderLayout()) {
    private val grid = TileGrid()
    private val filter = TileFilter { signature = null; refresh() }
    private val hint = JLabel().apply {
        foreground = Color.GRAY; border = BorderFactory.createEmptyBorder(14, 16, 0, 0); verticalAlignment = SwingConstants.TOP
    }
    private var statuses: Map<String, VpnStatus> = emptyMap()
    private val disconnecting = HashSet<String>()
    private var polling = false
    private var signature: String? = null

    private val addButton = Ui.toolButton("add", t("action.add")) { edit(null) }
    private val editButton = Ui.toolButton("edit", t("action.edit")) { selected()?.let { edit(it) } }
    private val cloneButton = Ui.toolButton("clone", t("srv.clone")) { selected()?.let { edit(null, it) } }
    private val deleteButton = Ui.toolButton("delete", t("action.delete")) { selected()?.let { delete(it) } }
    private val connectButton = Ui.toolButton("connect", t("vpn.connect")) { selected()?.let { connect(it) } }
    private val disconnectButton = Ui.toolButton("disconnect", t("vpn.disconnect")) { selected()?.let { disconnect(it) } }
    private val copyButton = Ui.toolButton("copy", t("vpn.copy")) { selected()?.let { copy(it) } }
    private val logButton = Ui.toolButton("info", t("vpn.log")) { selected()?.let { showLog(it) } }
    private val settingsButton = Ui.toolButton("settings", t("vpn.settings")) { VpnSettingsDialog(parent()).isVisible = true }

    init {
        fun gap() = JSeparator(SwingConstants.VERTICAL).apply { preferredSize = java.awt.Dimension(10, 24) }
        val buttons = JPanel(FlowLayout(FlowLayout.LEFT, 2, 0)).apply {
            add(addButton); add(editButton); add(cloneButton); add(deleteButton); add(gap())
            add(connectButton); add(disconnectButton); add(copyButton); add(logButton); add(gap()); add(settingsButton)
        }
        val bar = JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(10, 10, 6, 10)
            add(buttons, BorderLayout.WEST)
            add(filter.withHelp(sectionHelpButton(Vpns.help())), BorderLayout.EAST)
        }
        grid.onActivate = { tile -> entry(tile)?.let { activate(it) } }
        grid.onDelete = { tile -> entry(tile)?.let { delete(it) } }
        grid.onSelect = { updateButtons() }
        grid.menuFor = { tile ->
            entry(tile)?.let { v ->
                JPopupMenu().apply {
                    add(Ui.item(t("vpn.connect")) { connect(v) }.apply { isEnabled = canConnect(v) })
                    add(Ui.item(t(if (held(v)) "tunnels.releaseManual" else "vpn.disconnect")) { disconnect(v) }.apply { isEnabled = stateOf(v) == VpnState.ON || stateOf(v) == VpnState.BROKEN })
                    add(Ui.item(t("vpn.copy")) { copy(v) }.apply { isEnabled = stateOf(v) == VpnState.ON })
                    add(Ui.item(t("vpn.log")) { showLog(v) })
                    addSeparator()
                    add(Ui.item(t("action.edit")) { edit(v) }.apply { isEnabled = stateOf(v) == VpnState.OFF })
                    add(Ui.item(t("srv.clone")) { edit(null, v) })
                    add(Ui.item(t("action.delete")) { delete(v) }.apply { isEnabled = stateOf(v) == VpnState.OFF })
                }
            }
        }
        val scroll = JScrollPane(JPanel(BorderLayout()).apply { add(grid, BorderLayout.NORTH); add(hint, BorderLayout.CENTER) }).apply {
            border = BorderFactory.createEmptyBorder()
            horizontalScrollBarPolicy = javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        }
        add(bar, BorderLayout.NORTH)
        add(scroll, BorderLayout.CENTER)
        refresh()
        // раз в секунду отсчёт времени подключения, раз в три секунды опрос состояния
        var tick = 0
        val timer = Timer(1000) { if (isShowing) { refresh(); if (++tick % 3 == 0) poll() } }.apply { start() }
        addHierarchyListener {
            if (it.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && isShowing) poll()
            if (it.changeFlags and java.awt.event.HierarchyEvent.DISPLAYABILITY_CHANGED.toLong() != 0L && !isDisplayable) timer.stop()
        }
    }

    private fun entry(tile: Tile): VpnEntry? = Servers.vpns.firstOrNull { it.id == tile.id }
    private fun selected(): VpnEntry? = grid.selected?.let { entry(it) }

    private fun stateOf(v: VpnEntry): VpnState =
        if (v.id in disconnecting) VpnState.DISCONNECTING else if (Vpns.connecting(v.id) != null) VpnState.CONNECTING else statuses[v.id]?.state ?: VpnState.OFF

    private fun tileOf(v: VpnEntry): Tile {
        // состояние показывает цвет значка, как у туннелей: серый, жёлтый, зелёный, красный; метка в углу: кто поднял
        val sub: String; val color: Color; val badge: String?
        when (stateOf(v)) {
            VpnState.OFF -> { sub = "${v.loginUser}@${v.host}"; color = Color(0x9AA0A6); badge = null }
            VpnState.CONNECTING -> { sub = t("vpn.state.connecting", Vpns.connecting(v.id) ?: 0); color = Color(0xE0A800); badge = null }
            VpnState.DISCONNECTING -> { sub = t("vpn.state.disconnecting"); color = Color(0xE0A800); badge = null }
            VpnState.ON -> {
                // без подключений и без ручного режима VPN ждёт отключения: отсчёт вместо адреса
                val left = Vpns.idleLeft(v.id)
                sub = when {
                    left == null -> t("vpn.state.on", (statuses[v.id]?.port ?: 0).toString()) + " · " + Vpns.via(v.id)
                    left > 0 -> t("vpn.state.idle", left)
                    else -> t("vpn.state.disconnecting")
                }
                color = Color(if (left == null) 0x2E9E5B else 0xE0A800)
                badge = if (left == null) Vpns.badge(v.id) else "A"
            }
            VpnState.BROKEN -> { sub = t("vpn.state.broken") + " · " + Vpns.via(v.id); color = Color(0xC62828); badge = "!" }
        }
        return Tile(v.id, v.name, sub, TileGlyph.SHIELD, color, badge = badge)
    }

    fun refresh() {
        val all = Servers.vpns.sortedBy { it.name.lowercase() }.map { tileOf(it) }
        val tiles = all.filter { filter.matches(it) }
        grid.highlight = filter.field.text.trim()
        val sig = tiles.joinToString("|") { "${it.id}/${it.title}/${it.subtitle}/${it.accent.rgb}/${it.badge}" }
        if (sig != signature) { signature = sig; grid.setTiles(tiles) }
        hint.text = "<html><body style='width:420px'>${if (all.isNotEmpty()) t("srv.filter.none") else Vpns.help()}</body></html>"
        hint.isVisible = tiles.isEmpty()
        updateButtons()
    }

    /** Опрос состояния VPN в фоне; пока предыдущий не ответил, новый не запускается. */
    private fun poll() {
        if (polling || Servers.vpns.isEmpty()) return
        polling = true
        object : SwingWorker<Map<String, VpnStatus>, Unit>() {
            override fun doInBackground() = Vpns.statuses()
            override fun done() {
                polling = false
                statuses = get().filterKeys { it !in disconnecting }
                refresh()
            }
        }.execute()
    }

    private fun updateButtons() {
        val v = selected()
        val state = v?.let { stateOf(it) }
        editButton.isEnabled = state == VpnState.OFF
        cloneButton.isEnabled = v != null
        deleteButton.isEnabled = state == VpnState.OFF
        connectButton.isEnabled = v != null && canConnect(v)
        disconnectButton.isEnabled = state == VpnState.ON || state == VpnState.BROKEN
        copyButton.isEnabled = state == VpnState.ON
        logButton.isEnabled = v != null
    }

    /** Отключён, оборван или поднят только подключениями (тогда «Подключить» включает ручной режим). */
    private fun canConnect(v: VpnEntry): Boolean = when (stateOf(v)) {
        VpnState.OFF, VpnState.BROKEN -> true
        VpnState.ON -> Vpns.idleLeft(v.id)?.let { it > 0 } ?: !Vpns.isManual(v.id)
        else -> false
    }

    /** Включён вручную и им пользуются подключения: закрыть можно только ручной режим. */
    private fun held(v: VpnEntry): Boolean = stateOf(v) == VpnState.ON && Vpns.isManual(v.id) && Vpns.users(v.id) > 0

    /** Двойной щелчок, как у туннелей: выключенный и оборванный подключаются, у остальных переключается ручной режим. */
    private fun activate(v: VpnEntry) {
        if (canConnect(v)) connect(v) else if (stateOf(v) == VpnState.ON) disconnect(v)
    }

    private fun connect(v: VpnEntry) {
        if (!canConnect(v)) return
        if (stateOf(v) == VpnState.ON) { Vpns.keep(v.id); refresh(); return }
        statuses = statuses - v.id
        // секреты читаются здесь, в потоке интерфейса: хранилище может спросить мастер-пароль
        val password = SecretStore.app.get(v.loginSecretId)
        val psk = SecretStore.app.get(v.pskSecretId)
        if (password == null || psk == null) return error(SecretStore.app.lastError ?: t("vpn.err.secret"))
        object : SwingWorker<Int, Unit>() {
            override fun doInBackground() = Vpns.connect(v, password, psk)
            override fun done() {
                try {
                    statuses = statuses + (v.id to VpnStatus(VpnState.ON, get()))
                } catch (e: Exception) {
                    statuses = statuses - v.id
                    error(errorMessage(e.cause ?: e))
                }
                refresh()
            }
        }.execute()
        // отметка «подключение» появляется, когда фоновый поток начал работу
        Timer(100) { refresh() }.apply { isRepeats = false; start() }
    }

    private fun disconnect(v: VpnEntry) {
        // включённый вручную, которым пользуются: снимается только ручной режим, отключится вместе с последним подключением
        if (held(v)) { Vpns.unkeep(v.id); refresh(); return }
        val users = Vpns.users(v.id)
        if (users > 0 && JOptionPane.showConfirmDialog(parent(), t("vpn.confirmDisconnect", v.name, users), t("vpn.disconnect"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
        if (!disconnecting.add(v.id)) return
        refresh()
        object : SwingWorker<Unit, Unit>() {
            override fun doInBackground() { Vpns.disconnect(v.id) }
            override fun done() {
                disconnecting -= v.id
                try { get(); statuses = statuses - v.id } catch (e: Exception) { error(errorMessage(e.cause ?: e)) }
                refresh()
            }
        }.execute()
    }

    private fun error(text: String) = JOptionPane.showMessageDialog(parent(), text, t("vpn.title"), JOptionPane.ERROR_MESSAGE)

    private fun copy(v: VpnEntry) {
        val port = statuses[v.id]?.port ?: return
        java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection("127.0.0.1:$port"), null)
    }

    private fun showLog(v: VpnEntry) {
        // записи сторожа читаются из контейнера: в фоне
        object : SwingWorker<String, Unit>() {
            override fun doInBackground() = listOf(Vpns.log(v.id).trim(), Vpns.watchLog(v.id).trim()).filter { it.isNotEmpty() }.joinToString("\n\n")
            override fun done() {
                val area = JTextArea(get().ifBlank { t("vpn.log.empty") }, 22, 80).apply { isEditable = false }
                JOptionPane.showMessageDialog(parent(), JScrollPane(area), "${t("vpn.log")}: ${v.name}", JOptionPane.PLAIN_MESSAGE)
            }
        }.execute()
    }

    private fun delete(v: VpnEntry) {
        if (stateOf(v) != VpnState.OFF) return
        if (ServerTiles.deleteVpn(parent(), v)) refresh()
    }

    private fun edit(existing: VpnEntry?, template: VpnEntry? = null) {
        if (existing != null && stateOf(existing) != VpnState.OFF) return
        if (ServerDialogs.editVpn(parent(), existing, template) != null) refresh()
    }
}
