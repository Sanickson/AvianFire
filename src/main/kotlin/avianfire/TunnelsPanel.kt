package avianfire

import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.SwingWorker
import javax.swing.Timer

/**
 * Раздел «Туннели» окна «Базы данных»: проброс портов через SSH как самостоятельная запись (сервер, локальный порт, куда) и состояние каждого:
 * открыт ли он сейчас, на каком порту и сколько баз приложения идёт через него. Добавить, изменить и удалить проброс можно здесь же.
 * Двойной щелчок по закрытому или оборванному туннелю открывает его вручную: он остаётся, пока его не закроют вручную, в том числе когда все
 * базы отключились (локальный порт можно использовать из других программ). Список обновляется раз в секунду, пока раздел виден.
 */
class TunnelsPanel(
    private val parent: () -> java.awt.Window?,
    private val entries: () -> List<DbEntry>,
    private val onEntriesChanged: () -> Unit,
) : JPanel(BorderLayout()) {
    /** Строка списка: проброс записи или открытый туннель без записи (ретранслятор прокси сервера БД или запись удалена, пока он открыт). */
    private class Item(val key: String, val title: String, val forward: PortForward?)

    private val grid = TileGrid()
    private val filter = TileFilter { signature = null; refresh() }
    private val hint = JLabel("<html><body style='width:420px'>${t("tunnels.empty")}</body></html>").apply {
        foreground = Color.GRAY; border = BorderFactory.createEmptyBorder(14, 16, 0, 0); verticalAlignment = javax.swing.SwingConstants.TOP
    }
    /** Идущие сейчас подключения вручную: отсчёт времени и сама задача (её можно отменить). */
    private class Attempt(val progress: ConnectGuard.Progress = ConnectGuard.Progress(), var worker: SwingWorker<*, *>? = null)
    private val busy = HashMap<String, Attempt>()
    private var items: List<Item> = emptyList()
    private var signature: String? = null

    private val addButton = Ui.toolButton("add", t("action.add")) { ServerDialogs.editForward(parent(), null)?.let { refresh() } }
    private val editButton = Ui.toolButton("edit", t("action.edit")) { selectedItem()?.forward?.let { f -> ServerDialogs.editForward(parent(), f); refresh() } }
    private val cloneButton = Ui.toolButton("clone", t("srv.clone")) { selectedItem()?.forward?.let { f -> ServerDialogs.editForward(parent(), null, f); refresh() } }
    private val usageButton = Ui.toolButton("depends", t("srv.usage")) { selectedItem()?.forward?.let { f -> ServerTiles.showUsage(parent(), f.name, ServerTiles.usageOfForward(f)) } }
    private val deleteButton = Ui.toolButton("delete", t("action.delete")) { selectedItem()?.let { delete(it) } }
    private val openButton = Ui.toolButton("connect", t("tunnels.open")) { selectedItem()?.let { activate(it) } }
    private val closeButton = Ui.toolButton("disconnect", t("tunnels.close")) { selectedItem()?.let { close(it) } }
    private val copyButton = Ui.toolButton("copy", t("tunnels.copy")) { selectedItem()?.let { copyAddress(it) } }

    init {
        val buttons = JPanel(FlowLayout(FlowLayout.LEFT, 2, 0)).apply {
            add(addButton); add(editButton); add(cloneButton); add(deleteButton)
            add(javax.swing.JSeparator(javax.swing.SwingConstants.VERTICAL).apply { preferredSize = java.awt.Dimension(10, 24) })
            add(usageButton)
            add(javax.swing.JSeparator(javax.swing.SwingConstants.VERTICAL).apply { preferredSize = java.awt.Dimension(10, 24) })
            add(openButton); add(closeButton); add(copyButton)
        }
        val bar = JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(10, 10, 6, 10)
            add(buttons, BorderLayout.WEST)
            add(filter.withHelp(sectionHelpButton(t("tunnels.empty"))), BorderLayout.EAST)
        }
        grid.onActivate = { tile -> items.firstOrNull { it.key == tile.id }?.let { activate(it) } }
        grid.onDelete = { tile -> items.firstOrNull { it.key == tile.id }?.let { delete(it) } }
        grid.onSelect = { updateButtons() }
        grid.menuFor = { tile ->
            val item = items.firstOrNull { it.key == tile.id }
            if (item == null) null else JPopupMenu().apply {
                add(Ui.item(t("tunnels.open")) { activate(item) })
                val held = Tunnels.list().firstOrNull { it.key == item.key }?.let { it.manual && it.users > 0 } == true
                add(Ui.item(t(if (held) "tunnels.releaseManual" else "tunnels.close")) { close(item) })
                add(Ui.item(t("tunnels.copy")) { copyAddress(item) })
                if (item.forward != null) {
                    addSeparator()
                    add(Ui.item(t("action.edit")) { editButton.doClick() })
                    add(Ui.item(t("srv.clone")) { cloneButton.doClick() })
                    add(Ui.item(t("srv.usage")) { usageButton.doClick() })
                    add(Ui.item(t("action.delete")) { delete(item) })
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
        // плитки пересоздаются только при изменении: иначе двойной щелчок попадал бы на уже заменённую плитку
        val timer = Timer(1000) { if (isShowing) refresh() }.apply { start() }
        addHierarchyListener { if (it.changeFlags and java.awt.event.HierarchyEvent.DISPLAYABILITY_CHANGED.toLong() != 0L && !isDisplayable) timer.stop() }
    }

    private fun collect(): List<Item> {
        val result = LinkedHashMap<String, Item>()
        for (f in Servers.forwards.sortedBy { it.name.lowercase() }) result["fwd:${f.id}"] = Item("fwd:${f.id}", f.name, f)
        for (info in Tunnels.list()) result.putIfAbsent(info.key, Item(info.key, info.title, null))
        return result.values.toList()
    }

    private fun tileOf(item: Item, infos: Map<String, TunnelInfo>): Tile =
        ServerTiles.tunnel(
            item.key, item.title, item.forward, infos[item.key],
            busy[item.key]?.let { a ->
                a.progress.preparing?.let { t("vpn.state.preparing", it.what, it.seconds()) } ?: t("tunnels.connecting.time", a.progress.watch.seconds(), ConnectGuard.seconds)
            },
        )

    /** Перечитывает проброс и туннели; плитки заменяются, только если что-то изменилось. */
    fun refresh() {
        val infos = Tunnels.list().associateBy { it.key }
        // фильтр по тексту плитки (название и вторая строка)
        val all = collect().map { it to tileOf(it, infos) }
        val shown = all.filter { filter.matches(it.second) }
        grid.highlight = filter.field.text.trim()
        items = shown.map { it.first }
        val tiles = shown.map { it.second }
        val sig = tiles.joinToString("|") { "${it.id}/${it.title}/${it.subtitle}/${it.extra}/${it.status?.rgb}/${it.glyph}/${it.accent.rgb}/${it.badge}" }
        if (sig != signature) { signature = sig; grid.setTiles(tiles) }
        // пусто совсем: справка раздела; пусто из-за фильтра: «ничего не найдено»
        hint.text = "<html><body style='width:420px'>${if (all.isNotEmpty()) t("srv.filter.none") else t("tunnels.empty")}</body></html>"
        hint.isVisible = tiles.isEmpty()
        updateButtons()
    }

    private fun selectedItem(): Item? = grid.selected?.let { t -> items.firstOrNull { it.key == t.id } }

    private fun updateButtons() {
        val item = selectedItem()
        val info = item?.let { i -> Tunnels.list().firstOrNull { it.key == i.key } }
        editButton.isEnabled = item?.forward != null
        cloneButton.isEnabled = item?.forward != null
        usageButton.isEnabled = item?.forward != null
        deleteButton.isEnabled = item?.forward != null
        openButton.isEnabled = item?.forward != null && item.key !in busy && (info == null || info.state == TunnelState.BROKEN || !info.manual)
        closeButton.isEnabled = info != null || item?.key in busy
        copyButton.isEnabled = info != null && info.state == TunnelState.OPEN
    }

    /** Двойной щелчок: закрытый, оборванный или открытый только базами туннель открывается вручную, открытый вручную закрывается (или теряет ручной режим, если его держат базы). */
    private fun activate(item: Item) {
        val info = Tunnels.list().firstOrNull { it.key == item.key }
        // идёт подключение: повторный двойной щелчок его отменяет
        if (item.key in busy) { cancel(item); return }
        if (info != null && info.state == TunnelState.OPEN && info.manual) { close(item); return }
        open(item)
    }

    private fun open(item: Item) {
        val req = item.forward?.let { runCatching { Servers.requestOf(it) } }
        if (req == null || req.isFailure) {
            JOptionPane.showMessageDialog(parent(), req?.exceptionOrNull()?.message ?: t("tunnels.cantOpen"), t("tunnels.title"), JOptionPane.WARNING_MESSAGE)
            return
        }
        if (item.key in busy) return
        val attempt = Attempt()
        busy[item.key] = attempt
        refresh()
        attempt.worker = object : SwingWorker<Tunnel, Unit>() {
            override fun doInBackground(): Tunnel = ConnectGuard.run(ConnectGuard.seconds, attempt.progress) { ManualOpen(req.getOrThrow()) }.tunnel
            override fun done() {
                // отменённая попытка уже снята с учёта и ничего не показывает; туннель, который она успеет открыть, закроет ManualOpen.close
                if (isCancelled) return
                if (busy[item.key] === attempt) busy.remove(item.key)
                try { get() } catch (e: Exception) {
                    JOptionPane.showMessageDialog(parent(), errorMessage(e.cause ?: e), t("tunnels.title"), JOptionPane.ERROR_MESSAGE)
                }
                refresh()
            }
        }.also { it.execute() }
    }

    /** Отменяет подключение, которое идёт сейчас: туннель, который успеет подняться позже, сразу закроется (ручной режим снимается). */
    private fun cancel(item: Item) {
        val attempt = busy.remove(item.key) ?: return
        attempt.worker?.cancel(true)
        refresh()
    }

    /**
     * Открытие вручную в виде [AutoCloseable] для [ConnectGuard.run] (время ограничено, как при подключении базы). [close] вызывается только для
     * брошенной попытки (отмена, истёк срок), когда она всё же закончилась: ручной режим снимается, туннель без баз закрывается, а у того, что держат базы, остаётся.
     */
    private class ManualOpen(private val req: TunnelRequest) : AutoCloseable {
        val tunnel: Tunnel = Tunnels.openManual(req)
        override fun close() { Tunnels.releaseManual(req.key) }
    }

    private fun close(item: Item) {
        if (item.key in busy) { cancel(item); return }
        val info = Tunnels.list().firstOrNull { it.key == item.key } ?: return
        // открыт вручную и его держат базы: только снимаем ручной режим, туннель закроется вместе с последней базой
        if (info.manual && info.users > 0) {
            object : SwingWorker<Unit, Unit>() {
                override fun doInBackground() { Tunnels.releaseManual(item.key) }
                override fun done() = refresh()
            }.execute()
            return
        }
        if (!info.manual && info.users > 0 && JOptionPane.showConfirmDialog(parent(), t("tunnels.confirmClose", item.title, info.users), t("tunnels.close"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
        object : SwingWorker<Unit, Unit>() {
            override fun doInBackground() { Tunnels.closeManual(item.key) }
            override fun done() = refresh()
        }.execute()
    }

    private fun delete(item: Item) {
        val f = item.forward ?: return
        ServerTiles.deleteForward(parent(), f)
        refresh()
    }

    private fun copyAddress(item: Item) {
        val info = Tunnels.list().firstOrNull { it.key == item.key } ?: return
        java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection("127.0.0.1:${info.port}"), null)
    }
}
