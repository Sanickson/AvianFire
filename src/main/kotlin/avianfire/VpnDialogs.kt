package avianfire

import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Window
import java.awt.event.KeyEvent
import javax.swing.BorderFactory
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JFileChooser
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.SwingWorker

private fun html(text: String, width: Int = 420) = "<html><body style='width:${width}px'>$text</body></html>"

internal fun browse(url: String) {
    runCatching { java.awt.Desktop.getDesktop().browse(java.net.URI.create(url)) }
}

/** Выбор программы vpn2port, если она не в обычном месте. */
internal fun chooseProgram(owner: Window): Boolean {
    val chooser = FileChoosers.create("vpnTool").apply { fileSelectionMode = JFileChooser.FILES_AND_DIRECTORIES }
    val file = FileChoosers.open(owner, "vpnTool", chooser) ?: return false
    return runCatching { SettingsStore.rememberVpn2port(VpnTools.appOf(file).absolutePath) }
        .onFailure { JOptionPane.showMessageDialog(owner, errorMessage(it)) }.isSuccess
}

private fun JDialog.closeOnEscape() =
    rootPane.registerKeyboardAction({ dispose() }, KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), JComponent.WHEN_IN_FOCUSED_WINDOW)

/** Что такое vpn2port и зачем он AvianFire; подробности по ссылке на его описание. */
class VpnAboutDialog(owner: Window?) : JDialog(Ui.modalOwner(owner), t("vpn.app.about"), ModalityType.APPLICATION_MODAL) {
    init {
        add(JLabel(html(t("vpn.app.about.text"), 440)).apply { border = BorderFactory.createEmptyBorder(16, 18, 6, 18) }, BorderLayout.CENTER)
        val close = JButton(t("action.close")).apply { addActionListener { dispose() } }
        add(JPanel(BorderLayout()).apply {
            add(JPanel(FlowLayout(FlowLayout.LEFT, 16, 10)).apply {
                add(JButton(t("vpn.app.about.more")).apply { addActionListener { browse(VpnTools.ABOUT) } })
            }, BorderLayout.WEST)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 16, 10)).apply { add(close) }, BorderLayout.EAST)
        }, BorderLayout.SOUTH)
        rootPane.defaultButton = close
        closeOnEscape()
        pack()
        isResizable = false
        setLocationRelativeTo(owner)
    }
}

/** Выбор VPN из списка приложения vpn2port; в нём же VPN заводят, правят и разрешают AvianFire. */
class VpnPickDialog private constructor(owner: Window?, private val current: VpnEntry?) :
    JDialog(Ui.modalOwner(owner), t("vpn.pick"), ModalityType.APPLICATION_MODAL) {
    private class Row(val id: String, val name: String) {
        override fun toString() = name
    }

    private var result: VpnEntry? = null
    private val model = DefaultListModel<Row>()
    private val list = JList(model).apply { selectionMode = ListSelectionModel.SINGLE_SELECTION }
    private val status = JLabel(" ")
    private val ok = JButton(t("srv.pick.ok")).apply { isEnabled = false; addActionListener { choose() } }

    init {
        val body = JPanel(BorderLayout(0, 8)).apply {
            border = BorderFactory.createEmptyBorder(12, 14, 4, 14)
            add(JLabel(html(t("vpn.app.pick.note"), 380)), BorderLayout.NORTH)
            add(JScrollPane(list), BorderLayout.CENTER)
            add(status, BorderLayout.SOUTH)
        }
        list.addListSelectionListener { ok.isEnabled = list.selectedValue != null }
        list.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) { if (e.clickCount == 2) choose() }
        })
        val left = JPanel(FlowLayout(FlowLayout.LEFT, 6, 10)).apply {
            add(JButton(t("vpn.app.open")).apply { addActionListener { background({ Vpns.app.show() }) {} } })
            add(JButton(t("vpn.app.refresh")).apply { addActionListener { load() } })
            add(JButton(t("vpn.tool.choose")).apply { addActionListener { if (chooseProgram(this@VpnPickDialog)) load() } })
        }
        val right = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 10)).apply {
            add(ok)
            add(JButton(t("common.cancel")).apply { addActionListener { dispose() } })
        }
        add(body, BorderLayout.CENTER)
        add(JPanel(BorderLayout()).apply { add(left, BorderLayout.WEST); add(right, BorderLayout.EAST) }, BorderLayout.SOUTH)
        rootPane.defaultButton = ok
        closeOnEscape()
        pack()
        setSize(maxOf(width, 560), maxOf(height, 340))
        setLocationRelativeTo(owner)
        load()
    }

    /** Запрос к приложению в фоне: он может запускать программу и ждать разрешения доступа. */
    private fun <T> background(work: () -> T, done: (T) -> Unit) {
        status.text = t("vpn.app.asking")
        object : SwingWorker<T, Unit>() {
            override fun doInBackground() = work()
            override fun done() {
                if (!isDisplayable) return
                try {
                    val r = get()
                    status.text = " "
                    done(r)
                } catch (e: Exception) {
                    status.text = if (e.cause is VpnCancelled) " " else html(errorMessage(e.cause ?: e), 380)
                }
            }
        }.execute()
    }

    private fun load() = background({ Vpns.app.list() }) { vpns ->
        model.clear()
        vpns.sortedBy { it.name.lowercase() }.forEach { model.addElement(Row(it.id, it.name)) }
        if (vpns.isEmpty()) status.text = html(t("vpn.app.pick.empty"), 380)
        (0 until model.size()).firstOrNull { model[it].id == current?.appId }?.let { list.selectedIndex = it }
    }

    private fun choose() {
        val row = list.selectedValue ?: return
        result = Servers.linkVpn(row.id, row.name)
        dispose()
    }

    companion object {
        fun pick(owner: Window?, current: VpnEntry?): VpnEntry? = VpnPickDialog(owner, current).also { it.isVisible = true }.result
    }
}

/**
 * Настройки VPN из прежних версий: перенести в vpn2port (здесь останутся название и связь) или удалить. Показывается при запуске, пока
 * такие есть.
 */
class VpnMigrationDialog(owner: Window?, private val remove: (List<VpnEntry>) -> Unit) :
    JDialog(Ui.modalOwner(owner), t("vpn.title"), ModalityType.APPLICATION_MODAL) {
    private val text = JLabel()
    private val transfer = JButton(t("vpn.app.transfer")).apply { addActionListener { transfer() } }
    private val delete = JButton(t("vpn.app.delete")).apply { addActionListener { delete() } }

    private fun legacy() = Servers.vpns.filter { it.legacy }

    init {
        update()
        val body = JPanel(BorderLayout(0, 10)).apply {
            border = BorderFactory.createEmptyBorder(16, 18, 4, 18)
            add(text, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
                add(JButton(t("vpn.app.download")).apply { addActionListener { browse(VpnTools.DOWNLOAD) } })
                add(javax.swing.Box.createHorizontalStrut(6))
                add(JButton(t("vpn.tool.choose")).apply { addActionListener { chooseProgram(this@VpnMigrationDialog) } })
            }, BorderLayout.SOUTH)
        }
        add(body, BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.RIGHT, 8, 12)).apply {
            add(transfer); add(delete)
            add(JButton(t("vpn.app.later")).apply { addActionListener { dispose() } })
        }, BorderLayout.SOUTH)
        rootPane.defaultButton = transfer
        closeOnEscape()
        pack()
        isResizable = false
        setLocationRelativeTo(owner)
    }

    private fun update() {
        val names = legacy().joinToString("") { "<li>" + it.name.replace("&", "&amp;").replace("<", "&lt;") + "</li>" }
        text.text = html(t("vpn.app.migrate") + "<ul>$names</ul>" + t("vpn.app.migrate.choice"))
    }

    private fun busy(on: Boolean) { transfer.isEnabled = !on; delete.isEnabled = !on }

    private fun transfer() {
        val list = legacy()
        busy(true)
        object : SwingWorker<Map<VpnEntry, String>, Unit>() {
            override fun doInBackground() = Vpns.transfer(list) { SecretStore.app.get(it) }
            override fun done() {
                busy(false)
                try {
                    val ids = get()
                    Servers.linkVpns(ids)
                    JOptionPane.showMessageDialog(this@VpnMigrationDialog, t("vpn.app.transferred", ids.size, list.size), title, JOptionPane.INFORMATION_MESSAGE)
                    if (legacy().isEmpty()) dispose() else { update(); pack() }
                } catch (e: Exception) {
                    if (e.cause !is VpnCancelled) JOptionPane.showMessageDialog(this@VpnMigrationDialog, html(errorMessage(e.cause ?: e), 360), title, JOptionPane.ERROR_MESSAGE)
                }
            }
        }.execute()
    }

    private fun delete() {
        val list = legacy()
        val forwards = Servers.forwards.filter { f -> list.any { it.id == f.vpnId } }.size
        val answer = JOptionPane.showConfirmDialog(
            this, html(t("vpn.app.delete.confirm", list.size, forwards), 360), title, JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE,
        )
        if (answer != JOptionPane.OK_OPTION) return
        remove(list)
        dispose()
    }
}
