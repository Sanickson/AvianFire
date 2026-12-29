package avianfire

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dialog
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.Window
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JTextField
import javax.swing.KeyStroke

/*
 * Выбор записи из списка плитками вместо выпадающего списка: в форме поле с названием и кнопка «…», по ней окно с теми же плитками, что в разделе окна «Базы данных»,
 * и кнопками «Добавить», «Изменить», «Удалить», «Справка»; двойной щелчок и Enter выбирают запись.
 */

/** Кто использует запись: разделы (заголовок и названия). */
typealias UsageGroups = List<Pair<String, List<String>>>

/** Описание списка записей типа [T] для окна выбора. [id] связывает запись с плиткой. */
class Choice<T : Any>(
    val title: String,
    val rows: () -> List<T>,
    val tile: (T) -> Tile,
    val add: (Window?) -> T?,
    val edit: (Window?, T) -> Unit,
    /** Удаляет запись (сам спрашивает подтверждение); `true`, если удалил. */
    val delete: (Window?, T) -> Boolean,
    /** Новая запись по образцу выбранной (окно добавления с её данными); `null`, если отменили. */
    val clone: (Window?, T) -> T?,
    /** Где используется запись. */
    val usage: (T) -> UsageGroups,
    val empty: String,
    val id: (T) -> String,
) {
    /** Тот же список с другим набором записей (например, без самой правимой). */
    fun withRows(r: () -> List<T>) = Choice(title, r, tile, add, edit, delete, clone, usage, empty, id)
}

/** Окно выбора записи ([Choice]). Возвращает выбранную запись или `null`, если окно закрыли без выбора. */
object ChoiceDialog {
    fun <T : Any> pick(parent: Window?, choice: Choice<T>, current: T?): T? {
        var result: T? = null
        val dialog = JDialog(Ui.modalOwner(parent), choice.title, Dialog.ModalityType.APPLICATION_MODAL)
        var snapshot: List<T> = emptyList()
        val grid = TileGrid()
        var refreshRef: () -> Unit = {}
        val filter = TileFilter { refreshRef() }
        val hint = JLabel("<html><body style='width:420px'>${choice.empty}</body></html>").apply {
            foreground = Color.GRAY; border = BorderFactory.createEmptyBorder(14, 16, 0, 0); verticalAlignment = javax.swing.SwingConstants.TOP
        }
        fun selected(): T? = grid.selected?.let { t -> snapshot.firstOrNull { choice.tile(it).id == t.id } }
        val ok = JButton(t("srv.pick.ok"))
        lateinit var editButton: javax.swing.AbstractButton
        lateinit var deleteButton: javax.swing.AbstractButton
        lateinit var cloneButton: javax.swing.AbstractButton
        lateinit var usageButton: javax.swing.AbstractButton
        fun updateButtons() { val has = selected() != null; editButton.isEnabled = has; deleteButton.isEnabled = has; cloneButton.isEnabled = has; usageButton.isEnabled = has; ok.isEnabled = has }
        fun refresh(select: T? = null) {
            val all = choice.rows()
            snapshot = all.filter { filter.matches(choice.tile(it)) }
            grid.highlight = filter.field.text.trim()
            grid.setTiles(snapshot.map(choice.tile))
            select?.let { grid.select(choice.tile(it).id) }
            hint.text = "<html><body style='width:420px'>${if (all.isNotEmpty()) t("srv.filter.none") else choice.empty}</body></html>"
            hint.isVisible = snapshot.isEmpty()
            updateButtons()
        }
        refreshRef = { refresh() }
        fun choose() { selected()?.let { result = it; dialog.dispose() } }
        editButton = Ui.toolButton("edit", t("action.edit")) { selected()?.let { choice.edit(dialog, it); refresh(it) } }
        deleteButton = Ui.toolButton("delete", t("action.delete")) { selected()?.let { if (choice.delete(dialog, it)) refresh() } }
        cloneButton = Ui.toolButton("clone", t("srv.clone")) { selected()?.let { x -> choice.clone(dialog, x)?.let { refresh(it) } } }
        usageButton = Ui.toolButton("depends", t("srv.usage")) { selected()?.let { x -> ServerTiles.showUsage(dialog, choice.tile(x).title, choice.usage(x)) } }
        val addButton = Ui.toolButton("add", t("action.add")) { choice.add(dialog)?.let { refresh(it) } }
        grid.onSelect = { updateButtons() }
        grid.onActivate = { choose() }
        grid.onDelete = { deleteButton.doClick() }
        grid.menuFor = {
            JPopupMenu().apply {
                add(Ui.item(t("srv.pick.ok")) { choose() })
                addSeparator()
                add(Ui.item(t("action.edit")) { editButton.doClick() })
                add(Ui.item(t("srv.clone")) { cloneButton.doClick() })
                add(Ui.item(t("srv.usage")) { usageButton.doClick() })
                add(Ui.item(t("action.delete")) { deleteButton.doClick() })
            }
        }
        val buttons = JPanel(FlowLayout(FlowLayout.LEFT, 2, 0)).apply {
            add(addButton); add(editButton); add(cloneButton); add(deleteButton)
            add(javax.swing.JSeparator(javax.swing.SwingConstants.VERTICAL).apply { preferredSize = java.awt.Dimension(10, 24) })
            add(usageButton)
        }
        val bar = JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(10, 10, 6, 10)
            add(buttons, BorderLayout.WEST)
            add(filter.withHelp(sectionHelpButton(choice.empty)), BorderLayout.EAST)
        }
        val scroll = JScrollPane(JPanel(BorderLayout()).apply { add(grid, BorderLayout.NORTH); add(hint, BorderLayout.CENTER) }).apply {
            border = BorderFactory.createEmptyBorder()
            horizontalScrollBarPolicy = javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        }
        val cancel = JButton(t("common.cancel")).apply { addActionListener { dialog.dispose() } }
        ok.addActionListener { choose() }
        val bottom = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 6)).apply { add(cancel); add(ok) }
        dialog.contentPane.layout = BorderLayout()
        dialog.contentPane.add(bar, BorderLayout.NORTH)
        dialog.contentPane.add(scroll, BorderLayout.CENTER)
        dialog.contentPane.add(bottom, BorderLayout.SOUTH)
        dialog.rootPane.defaultButton = ok
        dialog.rootPane.registerKeyboardAction({ dialog.dispose() }, KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), JComponent.WHEN_IN_FOCUSED_WINDOW)
        dialog.defaultCloseOperation = javax.swing.WindowConstants.DISPOSE_ON_CLOSE
        refresh(current)
        dialog.setSize(760, 460)
        dialog.setLocationRelativeTo(parent)
        dialog.isVisible = true
        return result
    }
}

/**
 * Поле выбора записи: название выбранной (или подсказка [noneText]), справа кнопка «…». Если [optional], в поле есть крестик, возвращающий «ничего не выбрано».
 * [owner] окно-родитель окна выбора, [onChange] вызывается после смены выбора.
 */
class PickField<T : Any>(
    private val choice: Choice<T>, private val owner: () -> Window?, private val optional: Boolean = false, noneText: String = "",
    initial: T? = null, private val onChange: () -> Unit = {},
) {
    var value: T? = initial
        private set
    private var updating = false
    private val state = JTextField().apply {
        // поле «редактируемое» только ради крестика очистки (его FlatLaf рисует у редактируемых): ввод с клавиатуры отклоняется
        (document as javax.swing.text.AbstractDocument).documentFilter = object : javax.swing.text.DocumentFilter() {
            override fun insertString(fb: FilterBypass, offset: Int, string: String?, attr: javax.swing.text.AttributeSet?) { if (updating) super.insertString(fb, offset, string, attr) }
            override fun replace(fb: FilterBypass, offset: Int, length: Int, text: String?, attrs: javax.swing.text.AttributeSet?) { if (updating) super.replace(fb, offset, length, text, attrs) }
            override fun remove(fb: FilterBypass, offset: Int, length: Int) { if (updating) super.remove(fb, offset, length) }
        }
        putClientProperty(com.formdev.flatlaf.FlatClientProperties.PLACEHOLDER_TEXT, noneText)
        if (optional) {
            putClientProperty(com.formdev.flatlaf.FlatClientProperties.TEXT_FIELD_SHOW_CLEAR_BUTTON, true)
            putClientProperty(com.formdev.flatlaf.FlatClientProperties.TEXT_FIELD_CLEAR_CALLBACK, java.util.function.Consumer<javax.swing.text.JTextComponent> { set(null); onChange() })
        }
    }
    private val button = JButton("…").apply { toolTipText = choice.title }
    val panel = JPanel(GridBagLayout()).apply {
        isOpaque = false
        add(state, GridBagConstraints().apply { gridx = 0; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL })
        add(button, GridBagConstraints().apply { gridx = 1; insets = Insets(0, 6, 0, 0) })
    }

    init {
        // двойной щелчок по полю тоже открывает список
        state.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) { if (state.isEnabled && e.clickCount == 2) button.doClick() }
        })
        button.addActionListener {
            val chosen = ChoiceDialog.pick(owner(), choice, value)
            if (chosen != null) { set(chosen); onChange() }
        }
        show()
    }

    /** Выбирает [v] без вызова [onChange]. */
    fun set(v: T?) { value = v; show() }

    /** Меняет подсказку пустого поля; она же всплывающая, если текст не помещается. */
    fun hint(text: String) {
        state.putClientProperty(com.formdev.flatlaf.FlatClientProperties.PLACEHOLDER_TEXT, text)
        state.toolTipText = text.ifEmpty { null }
        state.repaint()
    }

    fun setEnabled(on: Boolean) { button.isEnabled = on; state.isEnabled = on }

    private fun show() {
        updating = true
        try { state.text = value?.let { choice.tile(it).title }.orEmpty() } finally { updating = false }
        panel.revalidate(); panel.repaint()
    }
}

/** Поле фильтра плиток: оставляет плитки, в чьих названии и пояснении (две строки на экране) есть введённый текст (без учёта регистра). */
class TileFilter(private val onChange: () -> Unit) {
    val field = JTextField(16).apply {
        putClientProperty(com.formdev.flatlaf.FlatClientProperties.PLACEHOLDER_TEXT, t("srv.filter"))
        putClientProperty(com.formdev.flatlaf.FlatClientProperties.TEXT_FIELD_SHOW_CLEAR_BUTTON, true)
        toolTipText = t("srv.filter.tip")
        document.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent?) = onChange()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent?) = onChange()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent?) = onChange()
        })
    }

    fun matches(tile: Tile): Boolean {
        val q = field.text.trim()
        return q.isEmpty() || "${tile.title}\n${tile.subtitle}".contains(q, ignoreCase = true)
    }

    /** Справа на панели кнопок: поле фильтра и, если есть, кнопка справки. */
    fun withHelp(help: javax.swing.AbstractButton?): JPanel = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply {
        isOpaque = false
        add(field)
        help?.let { add(it) }
    }
}

/** Плитки записей раздела «Серверы» и их удаление: общие для разделов окна «Базы данных» и окон выбора. */
object ServerTiles {
    /** Все базы реестра и сохранение после удаления: ставит окно реестра (нужны для счёта ссылок и копирования данных при удалении). */
    var entries: () -> List<DbEntry> = { emptyList() }
    var changed: () -> Unit = {}

    private val serverColor = Color(0x1F5FA8)
    private val serverJumpColor = Color(0x2A9DA8)
    // цвет значка сервера БД по способу подключения: прямой, локальный, через туннель, через прокси
    private val dbColor = Color(0xDD7A1F)
    private val dbLocalColor = Color(0x5B9E32)
    private val dbTunnelColor = Color(0x2A9DA8)
    private val dbProxyColor = Color(0xB5517F)
    private val keyColor = Color(0x6B5BA6)
    private val passwordColor = Color(0xB07D1E)
    private val agentColor = Color(0x3E8E7E)
    private val proxyColor = Color(0xB5517F)
    private val proxyHttpColor = Color(0x7E57C2)

    /** Номер Jaybird из названия драйвера («Jaybird 6 (Firebird 3-5)» → 6). */
    private fun jaybirdNumber(engineId: String): String? = Regex("""Jaybird\s+(\d+)""").find(Engines.byId(engineId).title)?.groupValues?.get(1)

    fun server(s: Server): Tile {
        // значок по способу доступа (напрямую, через прокси, через другой сервер), метка по входу: P пароль, K ключ, A агент
        val (glyph, color) = when {
            s.viaId.isNotEmpty() -> TileGlyph.SERVER_JUMP to serverJumpColor
            s.proxyId.isNotEmpty() -> TileGlyph.SERVER_PROXY to dbProxyColor
            else -> TileGlyph.SERVER to serverColor
        }
        val badge = runCatching { Servers.effective(s.login).auth }.getOrNull()?.let { when (it) { Auth.PASSWORD -> "P"; Auth.KEY -> "K"; Auth.AGENT -> "A" } }
        val through = Servers.vpn(s.vpnId)?.let { " · L2TP ${it.name}" }.orEmpty()
        return Tile(s.id, s.name, "${s.host}:${s.sshPort}$through", glyph, color, badge = badge)
    }

    fun proxy(p: ProxyEntry): Tile {
        // тип прокси виден по значку, вход не показывается: только адрес и порт
        val sub = "${p.host}:${p.port}"
        return if (p.kind == ProxyKind.HTTP) Tile(p.id, p.name, sub, TileGlyph.PROXY_HTTP, proxyHttpColor)
        else Tile(p.id, p.name, sub, TileGlyph.PROXY_SOCKS, proxyColor)
    }

    fun dbServer(d: DbServer): Tile {
        // адрес Firebird (у туннеля настоящий адрес за ним) и драйвер: Jaybird с номером, как в метке значка
        val target = "${Servers.hostOf(d)}:${Servers.portOf(d)}"
        val driver = " · " + Engines.byId(d.engine).title.substringBefore(" (")
        // значок по способу подключения, метка по драйверу (Jaybird 5 или 6)
        val (glyph, color) = when {
            d.forwardId.isNotEmpty() -> TileGlyph.DATABASE_TUNNEL to dbTunnelColor
            d.proxyId.isNotEmpty() -> TileGlyph.DATABASE_PROXY to dbProxyColor
            Servers.isLocal(d) -> TileGlyph.DATABASE_LOCAL to dbLocalColor
            else -> TileGlyph.DATABASE to dbColor
        }
        val through = Servers.vpn(d.vpnId)?.let { " · L2TP ${it.name}" }.orEmpty()
        return Tile(d.id, d.name, "$target$driver$through", glyph, color, badge = jaybirdNumber(d.engine))
    }

    fun keychain(e: KeychainEntry): Tile {
        val how = when (e.credential.auth) {
            Auth.PASSWORD -> t("srv.auth.password"); Auth.KEY -> t("srv.auth.key"); Auth.AGENT -> t("srv.auth.agent")
        }.lowercase()
        val (glyph, color) = when (e.credential.auth) {
            Auth.PASSWORD -> TileGlyph.KEY_PASSWORD to passwordColor
            Auth.KEY -> TileGlyph.KEY to keyColor
            Auth.AGENT -> TileGlyph.KEY_AGENT to agentColor
        }
        return Tile(e.id, e.name, if (e.credential.user.isBlank()) how else "$how · ${e.credential.user}", glyph, color)
    }

    /**
     * Плитка туннеля, одна для раздела «Туннели» и окна выбора: [f] запись проброса (`null`: открытый туннель без записи), [info] его состояние (`null`: закрыт), [busyText] текст второй строки, пока идёт подъём (`null`: подъёма нет).
     * Значок показывает состояние: закрыт (серый, пунктир), подключается (жёлтый), открыт (зелёный), оборван (красный);
     * метка в углу: M открыт вручную (держится, пока не закроют), A открыт базами (закроется с последней базой), MA и то и другое, ! обрыв.
     */
    fun tunnel(key: String, title: String, f: PortForward?, info: TunnelInfo?, busyText: String?): Tile {
        // маршрут: локальный порт → сервер[:порт] или сервер → адрес:порт, если проброс идёт не на сам сервер
        fun route(local: String): String = if (f == null) local else Servers.describeForward(f, local)
        val sub: String; val glyph: TileGlyph; val color: Color; val badge: String?
        when {
            busyText != null -> { sub = busyText; glyph = TileGlyph.TUNNEL; color = Color(0xE0A800); badge = null }
            info == null -> { sub = f?.let { route(if (it.auto) t("srv.port.auto") else it.localPort) } ?: t("tunnels.closed"); glyph = TileGlyph.TUNNEL_OFF; color = Color(0x9AA0A6); badge = null }
            info.state == TunnelState.BROKEN -> { sub = info.reason ?: t("tunnels.broken"); glyph = TileGlyph.TUNNEL; color = Color(0xC62828); badge = "!" }
            else -> {
                sub = route(info.port.toString()) + " · " + t("tunnels.users", info.users); glyph = TileGlyph.TUNNEL; color = Color(0x2E9E5B)
                badge = when { info.manual && info.users > 0 -> "MA"; info.manual -> "M"; else -> "A" }
            }
        }
        return Tile(key, title, sub, glyph, color, badge = badge, mark = f?.let { if (it.vpnId.isEmpty()) "SSH" else "L2TP" })
    }

    fun forward(f: PortForward): Tile = tunnel("fwd:${f.id}", f.name, f, Tunnels.list().firstOrNull { it.key == "fwd:${f.id}" }, null)

    /** Кто использует запись: разделы (заголовок и названия), пустые пропускаются при показе. */
    fun usageOfServer(s: Server): UsageGroups {
        val fw = Servers.forwards.filter { it.serverId == s.id }
        val dbServers = Servers.dbServers.filter { d -> fw.any { it.id == d.forwardId } }
        return listOf(
            t("srv.used.list.forwards") to fw.map { it.name },
            t("srv.used.list.servers") to Servers.servers.filter { it.viaId == s.id }.map { it.name },
            t("srv.used.list.dbServers") to dbServers.map { it.name },
            t("srv.used.list.dbs") to fw.flatMap { Servers.dbsOfForward(it.id, entries()) }.distinct().map { it.name },
        )
    }

    fun usageOfForward(f: PortForward): UsageGroups = listOf(
        t("srv.used.list.dbServers") to Servers.dbServers.filter { it.forwardId == f.id }.map { it.name },
        t("srv.used.list.dbs") to Servers.dbsOfForward(f.id, entries()).map { it.name },
    )

    fun usageOfDbServer(d: DbServer): UsageGroups = listOf(t("srv.used.list.dbs") to Servers.dbsOf(d.id, entries()).map { it.name })

    fun usageOfProxy(p: ProxyEntry): UsageGroups = listOf(
        t("srv.used.list.sshServers") to Servers.servers.filter { it.proxyId == p.id }.map { it.name },
        t("srv.used.list.dbServers") to Servers.dbServers.filter { it.proxyId == p.id }.map { it.name },
    )

    fun usageOfKeychain(e: KeychainEntry): UsageGroups = listOf(
        t("srv.used.list.sshServers") to Servers.servers.filter { it.login.keychainId == e.id }.map { it.name },
        t("srv.used.list.proxies") to Servers.proxies.filter { it.keychainId == e.id }.map { it.name },
        t("vpn.title") to Servers.vpns.filter { it.keychainId == e.id }.map { it.name },
        t("srv.used.list.dbServers") to Servers.dbServers.filter { it.login.keychainId == e.id }.map { it.name },
        t("srv.used.list.dbs") to entries().filter { it.keychainId == e.id }.map { it.name },
    )

    /** Окно «Использование»: где используется запись [name] (только списки, без пояснений). */
    fun showUsage(owner: Window?, name: String, groups: UsageGroups) {
        JOptionPane.showMessageDialog(owner, listPanel(null, groups), t("srv.usage.title", name), JOptionPane.INFORMATION_MESSAGE)
    }

    private fun listPanel(header: String?, groups: UsageGroups): JPanel {
        val text = groups.filter { it.second.isNotEmpty() }.joinToString("\n\n") { (title, names) ->
            title + ":\n" + names.sortedBy { it.lowercase() }.joinToString("\n") { "  • $it" }
        }.ifEmpty { t("srv.usage.none") }
        val area = javax.swing.JTextArea(text).apply { isEditable = false; isOpaque = false; border = BorderFactory.createEmptyBorder(6, 2, 2, 2) }
        return JPanel(BorderLayout(0, 8)).apply {
            header?.let { add(JLabel("<html><body style='width:380px'>$it</body></html>"), BorderLayout.NORTH) }
            add(JScrollPane(area).apply { preferredSize = java.awt.Dimension(420, 180) }, BorderLayout.CENTER)
        }
    }

    /** Окно «удалять нельзя»: пояснение [header] и списки названий тех, кто использует запись (разделы [groups]: заголовок и имена, пустые пропускаются). */
    private fun showBlocked(owner: Window?, header: String, groups: UsageGroups) {
        JOptionPane.showMessageDialog(owner, listPanel(header, groups), t("action.delete"), JOptionPane.INFORMATION_MESSAGE)
    }

    fun deleteServer(owner: Window?, s: Server): Boolean {
        val usage = usageOfServer(s)
        // блокируют туннели и цепочки через сервер; серверы СУБД и базы за ними показаны для справки
        if (usage[0].second.isNotEmpty() || usage[1].second.isNotEmpty()) { showBlocked(owner, t("srv.err.serverUsed", s.name), usage); return false }
        if (!ServerDialogs.confirmDelete(owner, s.name, Servers.usageOfServer(s.id, entries()))) return false
        Servers.removeServer(s.id, entries()); changed(); return true
    }

    fun deleteProxy(owner: Window?, p: ProxyEntry): Boolean {
        if (!ServerDialogs.confirmDelete(owner, p.name, Servers.usageOfProxy(p.id), "srv.confirm.deleteProxyUsed")) return false
        Servers.removeProxy(p.id); changed(); return true
    }

    fun deleteDbServer(owner: Window?, d: DbServer): Boolean {
        val dbs = usageOfDbServer(d)
        if (dbs.any { it.second.isNotEmpty() }) { showBlocked(owner, t("srv.err.dbServerUsed", dbs.sumOf { it.second.size }), dbs); return false }
        if (!ServerDialogs.confirmDelete(owner, d.name, Servers.usageOfDbServer(d.id, entries()))) return false
        Servers.removeDbServer(d.id, entries()); changed(); return true
    }

    fun deleteKeychain(owner: Window?, e: KeychainEntry): Boolean {
        if (!ServerDialogs.confirmDelete(owner, e.name, Servers.usageOfKeychain(e.id, entries()))) return false
        Servers.removeKeychain(e.id, entries()); changed(); return true
    }

    fun deleteForward(owner: Window?, f: PortForward): Boolean {
        val usage = usageOfForward(f)
        if (usage.any { it.second.isNotEmpty() }) { showBlocked(owner, t("srv.err.forwardUsed", f.name), usage); return false }
        if (!ServerDialogs.confirmDelete(owner, f.name, Servers.usageOfForward(f.id, entries()))) return false
        Tunnels.closeManual("fwd:${f.id}")
        Servers.removeForward(f.id, entries()); changed(); return true
    }

    // ------------------------------------------------------------------------------------------ описания списков для окон выбора

    val servers = Choice<Server>(
        t("srv.pick.server"), { Servers.servers.sortedBy { it.name.lowercase() } }, ::server,
        { ServerDialogs.editServer(it, null) }, { w, s -> ServerDialogs.editServer(w, s) }, ::deleteServer, { w, x -> ServerDialogs.editServer(w, null, x) }, ::usageOfServer, t("srv.empty.servers"), { it.id },
    )

    val proxies = Choice<ProxyEntry>(
        t("srv.pick.proxy"), { Servers.proxies.sortedBy { it.name.lowercase() } }, ::proxy,
        { ServerDialogs.editProxy(it, null) }, { w, p -> ServerDialogs.editProxy(w, p) }, ::deleteProxy, { w, x -> ServerDialogs.editProxy(w, null, x) }, ::usageOfProxy, t("srv.empty.proxies"), { it.id },
    )

    val vpns = Choice<VpnEntry>(
        t("vpn.pick"), { Servers.vpns.sortedBy { it.name.lowercase() } }, ::vpn,
        { ServerDialogs.editVpn(it, null) }, { w, v -> ServerDialogs.editVpn(w, v) }, ::deleteVpn, { w, x -> ServerDialogs.editVpn(w, null, x) }, ::usageOfVpn, Vpns.help(), { it.id },
    )

    fun vpn(v: VpnEntry): Tile = Tile(v.id, v.name, "${v.loginUser}@${v.host}", TileGlyph.SHIELD, Color(0x2F7D4F))

    fun usageOfVpn(v: VpnEntry): UsageGroups = listOf(
        t("srv.used.list.forwards") to Servers.forwards.filter { it.vpnId == v.id }.map { it.name },
        t("srv.used.list.sshServers") to Servers.servers.filter { it.vpnId == v.id }.map { it.name },
        t("srv.used.list.dbServers") to Servers.dbServers.filter { it.vpnId == v.id }.map { it.name },
    )

    fun deleteVpn(owner: Window?, v: VpnEntry): Boolean {
        val usage = Servers.Usage(dbServers = Servers.dbServers.count { it.vpnId == v.id }, servers = Servers.servers.count { it.vpnId == v.id }, forwards = Servers.forwards.count { it.vpnId == v.id })
        if (!ServerDialogs.confirmDelete(owner, v.name, usage, "vpn.confirmDeleteUsed")) return false
        Servers.removeVpn(v.id, entries())
        // контейнер мог остаться поднятым туннелями: убирается в фоне
        Thread { runCatching { Vpns.disconnect(v.id) } }.start()
        changed()
        return true
    }

    val dbServers = Choice<DbServer>(
        t("srv.pick.dbServer"), { Servers.dbServers.sortedBy { it.name.lowercase() } }, ::dbServer,
        { ServerDialogs.editDbServer(it, null) }, { w, d -> ServerDialogs.editDbServer(w, d) }, ::deleteDbServer, { w, x -> ServerDialogs.editDbServer(w, null, x) }, ::usageOfDbServer, t("srv.empty.dbServers"), { it.id },
    )

    /** Записи связки; для Firebird только со способом «Пароль». */
    fun keychain(firebirdOnly: Boolean) = Choice<KeychainEntry>(
        t("srv.pick.keychain"), { Servers.keychain.filter { !firebirdOnly || it.credential.auth == Auth.PASSWORD }.sortedBy { it.name.lowercase() } }, ::keychain,
        { ServerDialogs.editKeychain(it, null) }, { w, e -> ServerDialogs.editKeychain(w, e) }, ::deleteKeychain, { w, x -> ServerDialogs.editKeychain(w, null, x) }, ::usageOfKeychain, t("srv.empty.keychain"), { it.id },
    )

    val forwards = Choice<PortForward>(
        t("srv.pick.forward"), { Servers.forwards.sortedBy { it.name.lowercase() } }, ::forward,
        { ServerDialogs.editForward(it, null) }, { w, f -> ServerDialogs.editForward(w, f) }, ::deleteForward, { w, x -> ServerDialogs.editForward(w, null, x) }, ::usageOfForward, t("tunnels.empty"), { it.id },
    )
}
