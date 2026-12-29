package avianfire

import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Window
import java.text.SimpleDateFormat
import java.util.Date
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane

/**
 * Разделы окна «Базы данных»: прокси, серверы, серверы БД, связка ключей, известные хосты (docs/ssh/servers-tunnels.md). Каждый раздел это таблица
 * с кнопками «Добавить», «Изменить», «Удалить» (двойной щелчок и Delete работают, как в других списках).
 * [owner] окно-родитель вложенных диалогов, [entries] все базы реестра (для счёта ссылок и копирования данных при удалении),
 * [onEntriesChanged] вызывается, когда удаление или правка изменила записи баз (реестр нужно сохранить и перерисовать карточку).
 */
/** Основное действие записи раздела (у сервера SSH открыть терминал или SFTP): кнопка и пункт меню; двойной щелчок выполняет первое. */
class OpenAction<T>(val icon: String, val label: String, val action: (T) -> Unit)

class ServersView(
    private val owner: () -> Window?,
    private val entries: () -> List<DbEntry>,
    private val onEntriesChanged: () -> Unit,
    /** Открыть рабочую область сервера SSH (терминал и файлы); окно баз закрывает вызывающий. */
    private val onOpenServer: (Server, SshKind) -> Unit = { _, _ -> },
) {
    /** Страница раздела плитками (как хосты в Termius): те же кнопки «Добавить», «Изменить», «Удалить», двойной щелчок меняет, правая кнопка даёт меню. */
    private inner class TilePage<T : Any>(
        val rows: () -> List<T>,
        val tile: (T) -> Tile,
        /** Окно новой записи; `null`: записи создаются не здесь, кнопки «Добавить» нет. */
        val onAdd: (() -> Unit)?,
        /** Окно правки; `null`: запись не правится, кнопки нет. */
        val onEdit: ((T) -> Unit)?,
        val onDelete: (T) -> Unit,
        val empty: String,
        /** Текст справки: кнопка «?» справа на панели кнопок; `null`: кнопки нет. */
        val help: String? = null,
        /** Открывает окно новой записи с данными выбранной; `null`: кнопки «Клонировать» нет. */
        val onClone: ((T) -> Unit)? = null,
        /** Показывает, где используется выбранная запись (или сведения о ней: [usageIcon], [usageTip]); по двойному щелчку, если правки нет. */
        val onUsage: ((T) -> Unit)? = null,
        val usageIcon: String = "depends",
        val usageTip: String = t("srv.usage"),
        /** Подпись кнопки и пункта меню удаления (для отпечатков хостов это «Забыть»). */
        val deleteTip: String = t("action.delete"),
        /** Основное действие записи (у сервера SSH открыть терминал и файлы): двойной щелчок и кнопка «Открыть»; `null`: двойной щелчок правит. */
        val openActions: List<OpenAction<T>> = emptyList(),
    ) {
        private var snapshot: List<T> = emptyList()
        private val filter = TileFilter { refresh() }
        private val grid = TileGrid()
        val panel = JPanel(BorderLayout())
        private val hint = javax.swing.JLabel("<html><body style='width:420px'>$empty</body></html>").apply {
            foreground = java.awt.Color.GRAY; border = BorderFactory.createEmptyBorder(14, 16, 0, 0); verticalAlignment = javax.swing.SwingConstants.TOP
        }

        private fun selected(): T? = grid.selected?.let { t -> snapshot.firstOrNull { tile(it).id == t.id } }

        fun refresh() {
            // фильтр по тексту плитки; выбранная запись, не прошедшая фильтр, остаётся выбранной только в списке, на экране её нет
            val all = rows()
            snapshot = all.filter { filter.matches(tile(it)) }
            grid.highlight = filter.field.text.trim()
            grid.setTiles(snapshot.map(tile))
            // пусто совсем: справка раздела; пусто из-за фильтра: «ничего не найдено»
            hint.text = "<html><body style='width:420px'>${if (all.isNotEmpty()) t("srv.filter.none") else empty}</body></html>"
            hint.isVisible = snapshot.isEmpty()
            updateButtons()
        }

        private val openButtons: List<javax.swing.AbstractButton> = openActions.map { a -> Ui.toolButton(a.icon, a.label) { selected()?.let(a.action) } }
        private val editButton: javax.swing.AbstractButton? = onEdit?.let { e -> Ui.toolButton("edit", t("action.edit")) { selected()?.let { e(it); refresh() } } }
        private val usageButton: javax.swing.AbstractButton? = onUsage?.let { u -> Ui.toolButton(usageIcon, usageTip) { selected()?.let(u) } }
        private val cloneButton: javax.swing.AbstractButton? = onClone?.let { c -> Ui.toolButton("clone", t("srv.clone")) { selected()?.let { c(it); refresh() } } }
        private val deleteButton = Ui.toolButton("delete", deleteTip) { selected()?.let { onDelete(it); refresh() } }
        private fun updateButtons() { val has = selected() != null; editButton?.isEnabled = has; deleteButton.isEnabled = has; cloneButton?.isEnabled = has; usageButton?.isEnabled = has; openButtons.forEach { it.isEnabled = has } }

        init {
            grid.onSelect = { updateButtons() }
            grid.onActivate = { (openButtons.firstOrNull() ?: editButton ?: usageButton)?.doClick() }
            grid.onDelete = { deleteButton.doClick() }
            grid.menuFor = {
                JPopupMenu().apply {
                    if (openButtons.isNotEmpty()) {
                        openActions.forEachIndexed { i, a -> add(Ui.item(a.label) { openButtons[i].doClick() }.apply { icon = Icons.action(a.icon) }) }
                        addSeparator()
                    }
                    editButton?.let { b -> add(Ui.item(t("action.edit")) { b.doClick() }) }
                    cloneButton?.let { b -> add(Ui.item(t("srv.clone")) { b.doClick() }) }
                    usageButton?.let { b -> add(Ui.item(usageTip) { b.doClick() }) }
                    add(Ui.item(deleteTip) { deleteButton.doClick() })
                }
            }
            val buttons = JPanel(FlowLayout(FlowLayout.LEFT, 2, 0)).apply {
                if (openButtons.isNotEmpty()) {
                    openButtons.forEach { add(it) }
                    add(javax.swing.JSeparator(javax.swing.SwingConstants.VERTICAL).apply { preferredSize = java.awt.Dimension(10, 24) })
                }
                onAdd?.let { a -> add(Ui.toolButton("add", t("action.add")) { a(); refresh() }) }
                editButton?.let { add(it) }; cloneButton?.let { add(it) }; add(deleteButton)
                usageButton?.let { add(javax.swing.JSeparator(javax.swing.SwingConstants.VERTICAL).apply { preferredSize = java.awt.Dimension(10, 24) }); add(it) }
            }
            val bar = JPanel(BorderLayout()).apply {
                border = BorderFactory.createEmptyBorder(10, 10, 6, 10)
                add(buttons, BorderLayout.WEST)
                add(filter.withHelp(help?.let { sectionHelpButton(it) }), BorderLayout.EAST)
            }
            val scroll = JScrollPane(JPanel(BorderLayout()).apply { add(grid, BorderLayout.NORTH); add(hint, BorderLayout.CENTER) }).apply {
                border = BorderFactory.createEmptyBorder()
                horizontalScrollBarPolicy = javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            }
            panel.add(bar, BorderLayout.NORTH)
            panel.add(scroll, BorderLayout.CENTER)
        }
    }

    private val servers = TilePage<Server>(
        { Servers.servers.sortedBy { it.name.lowercase() } }, ServerTiles::server,
        { ServerDialogs.editServer(owner(), null) },
        { ServerDialogs.editServer(owner(), it) },
        { ServerTiles.deleteServer(owner(), it) },
        t("srv.empty.servers"),
        help = t("srv.empty.servers"),
        onClone = { ServerDialogs.editServer(owner(), null, it) },
        onUsage = { ServerTiles.showUsage(owner(), it.name, ServerTiles.usageOfServer(it)) },
        openActions = listOf(
            OpenAction("terminal", t("ssh.openTerminal")) { onOpenServer(it, SshKind.TERMINAL) },
            OpenAction("files", t("ssh.openFiles")) { onOpenServer(it, SshKind.FILES) },
        ),
    )

    private val proxies = TilePage<ProxyEntry>(
        { Servers.proxies.sortedBy { it.name.lowercase() } }, ServerTiles::proxy,
        { ServerDialogs.editProxy(owner(), null) },
        { ServerDialogs.editProxy(owner(), it) },
        { ServerTiles.deleteProxy(owner(), it) },
        t("srv.empty.proxies"),
        help = t("srv.empty.proxies"),
        onClone = { ServerDialogs.editProxy(owner(), null, it) },
        onUsage = { ServerTiles.showUsage(owner(), it.name, ServerTiles.usageOfProxy(it)) },
    )

    private val dbServers = TilePage<DbServer>(
        { Servers.dbServers.sortedBy { it.name.lowercase() } }, ServerTiles::dbServer,
        { ServerDialogs.editDbServer(owner(), null) },
        { ServerDialogs.editDbServer(owner(), it) },
        { ServerTiles.deleteDbServer(owner(), it) },
        t("srv.empty.dbServers"),
        help = t("srv.empty.dbServers"),
        onClone = { ServerDialogs.editDbServer(owner(), null, it) },
        onUsage = { ServerTiles.showUsage(owner(), it.name, ServerTiles.usageOfDbServer(it)) },
    )

    private val keychain = TilePage<KeychainEntry>(
        { Servers.keychain.sortedBy { it.name.lowercase() } }, ServerTiles::keychain,
        { ServerDialogs.editKeychain(owner(), null) },
        { ServerDialogs.editKeychain(owner(), it) },
        { ServerTiles.deleteKeychain(owner(), it) },
        t("srv.empty.keychain"),
        help = t("srv.empty.keychain"),
        onClone = { ServerDialogs.editKeychain(owner(), null, it) },
        onUsage = { ServerTiles.showUsage(owner(), it.name, ServerTiles.usageOfKeychain(it)) },
    )

    private val hostColor = java.awt.Color(0x5F6B7A)

    /** Названия серверов SSH, чей адрес совпадает с адресом отпечатка. */
    private fun serversOf(h: KnownHost): List<String> =
        Servers.servers.filter { it.host.equals(h.host, true) && it.sshPort == h.port }.map { it.name }.sortedBy { it.lowercase() }

    private val knownHosts = TilePage<KnownHost>(
        { Servers.book().knownHosts.sortedBy { it.host.lowercase() } },
        { h ->
            // первая строка: сервер SSH с этим адресом (или сам адрес, если такого сервера нет), вторая: адрес и тип ключа
            val names = serversOf(h)
            Tile(h.key, if (names.isEmpty()) h.key else names.joinToString(", "), if (names.isEmpty()) h.type else "${h.key} · ${h.type}", TileGlyph.SHIELD, hostColor)
        },
        null, null,
        { h ->
            if (JOptionPane.showConfirmDialog(owner(), t("srv.confirm.forgetHost", h.host, h.port), t("srv.forget"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) == JOptionPane.OK_OPTION) Servers.forgetHost(h.host, h.port)
        },
        t("srv.empty.knownHosts"),
        help = t("srv.empty.knownHosts"),
        onUsage = { h -> showHostInfo(h) },
        usageIcon = "info", usageTip = t("srv.hostInfo"), deleteTip = t("srv.forget"),
    )

    /** Сведения об отпечатке: сервер SSH, адрес, тип ключа, отпечаток (текст выделяется и копируется) и дата. */
    private fun showHostInfo(h: KnownHost) {
        val names = serversOf(h)
        val lines = buildList {
            if (names.isNotEmpty()) add(t("srv.hostServers") + ": " + names.joinToString(", "))
            add(t("srv.host") + ": " + h.key)
            add(t("srv.hostKeyType") + ": " + h.type)
            add(t("srv.fingerprint") + ": " + h.fingerprint)
            if (h.added > 0) add(t("srv.added") + ": " + SimpleDateFormat("yyyy-MM-dd HH:mm").format(Date(h.added)))
        }
        val area = javax.swing.JTextArea(lines.joinToString("\n\n")).apply {
            isEditable = false; isOpaque = false; lineWrap = true; wrapStyleWord = false
            border = BorderFactory.createEmptyBorder(6, 2, 2, 2)
        }
        val scroll = JScrollPane(area).apply { preferredSize = java.awt.Dimension(460, 190) }
        JOptionPane.showMessageDialog(owner(), scroll, t("srv.hostInfo.title", h.key), JOptionPane.INFORMATION_MESSAGE)
    }

    val serversPanel: JPanel get() = servers.panel
    val proxiesPanel: JPanel get() = proxies.panel
    val dbServersPanel: JPanel get() = dbServers.panel
    val keychainPanel: JPanel get() = keychain.panel
    val knownHostsPanel: JPanel get() = knownHosts.panel

    fun refreshAll() { proxies.refresh(); servers.refresh(); dbServers.refresh(); keychain.refresh(); knownHosts.refresh() }
}
