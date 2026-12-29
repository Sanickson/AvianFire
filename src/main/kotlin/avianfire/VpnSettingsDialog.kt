package avianfire

import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.Window
import java.awt.event.KeyEvent
import java.io.File
import javax.swing.BorderFactory
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JFileChooser
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.JSeparator
import javax.swing.JTextField
import javax.swing.KeyStroke
import javax.swing.SwingConstants
import javax.swing.SwingWorker

/** Настройки раздела «VPN L2TP»: чем поднимать VPN и есть ли эти программы на компьютере. Изменения сохраняются сразу. */
class VpnSettingsDialog(owner: Window?) : JDialog(Ui.modalOwner(owner), t("vpn.settings"), ModalityType.APPLICATION_MODAL) {
    private val choices = VpnEngine.entries.associateWith { JRadioButton(t("vpn.engine.${it.name.lowercase()}"), it == VpnTools.engine) }
    private val v2pState = JLabel(t("vpn.tool.checking"))
    private val v2pPath = pathField()
    private val dockerState = JLabel(t("vpn.tool.checking"))
    private val dockerPath = pathField()
    private val v2pReset = smallButton("close", t("vpn.tool.auto")) { save(vpn2port = ""); probe() }
    private val dockerReset = smallButton("close", t("vpn.tool.auto")) { save(docker = ""); probe() }

    private fun pathField() = JTextField(46).apply { isEditable = false }

    private fun smallButton(icon: String?, tip: String, text: String = "", action: () -> Unit) = JButton(text).apply {
        if (icon != null) this.icon = Icons.large(icon, 16)
        toolTipText = tip
        putClientProperty(com.formdev.flatlaf.FlatClientProperties.BUTTON_TYPE, com.formdev.flatlaf.FlatClientProperties.BUTTON_TYPE_TOOLBAR_BUTTON)
        addActionListener { action() }
    }

    init {
        ButtonGroup().also { g -> choices.values.forEach { g.add(it) } }
        choices.forEach { (engine, button) -> button.addActionListener { save(engine = engine) } }

        val body = JPanel(GridBagLayout()).apply { border = BorderFactory.createEmptyBorder(14, 16, 8, 16) }
        val at = GridBagConstraints().apply { gridx = 0; anchor = GridBagConstraints.WEST; fill = GridBagConstraints.HORIZONTAL; weightx = 1.0 }
        fun put(c: JComponent, top: Int = 0) { at.insets = Insets(top, 0, 0, 0); body.add(c, at) }

        /** Название (и значок при нём) слева, «найден или нет» у правого края. */
        fun header(name: String, state: JLabel, extra: JButton? = null) = JPanel(BorderLayout(10, 0)).apply {
            add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
                add(JLabel(name).apply { font = font.deriveFont(java.awt.Font.BOLD) })
                extra?.let { add(javax.swing.Box.createHorizontalStrut(4)); add(it) }
            }, BorderLayout.WEST)
            add(state.apply { horizontalAlignment = SwingConstants.RIGHT }, BorderLayout.CENTER)
        }

        /** Путь к программе, справа выбор файла и, если он выбран вручную, возврат к поиску. */
        fun fileRow(path: JTextField, reset: JButton, chosen: (String) -> Unit) = JPanel(BorderLayout(4, 0)).apply {
            add(path, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0)).apply {
                add(reset)
                add(JButton("…").apply { toolTipText = t("vpn.tool.choose"); addActionListener { choose(chosen) } })
            }, BorderLayout.EAST)
        }

        put(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
            add(JLabel(t("vpn.engine")))
            choices.values.forEach { add(javax.swing.Box.createHorizontalStrut(10)); add(it) }
        })
        put(JSeparator(), 10)
        put(header("vpn2port", v2pState, smallButton("download", t("vpn.tool.download")) { browse() }), 8)
        put(fileRow(v2pPath, v2pReset) { save(vpn2port = it); probe() }, 4)
        put(header("Docker", dockerState), 14)
        put(fileRow(dockerPath, dockerReset) { save(docker = it); probe() }, 4)

        val close = JButton(t("action.close")).apply { addActionListener { dispose() } }
        add(body, BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.RIGHT, 16, 10)).apply { add(close) }, BorderLayout.SOUTH)
        rootPane.defaultButton = close
        rootPane.registerKeyboardAction({ dispose() }, KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), JComponent.WHEN_IN_FOCUSED_WINDOW)
        pack()
        setSize(maxOf(width, 620), height)
        isResizable = false
        setLocationRelativeTo(owner)
        probe()
    }

    private fun save(engine: VpnEngine? = null, vpn2port: String? = null, docker: String? = null) {
        val s = SettingsStore.current
        try {
            SettingsStore.rememberVpnTools(engine ?: VpnTools.engine, vpn2port ?: s.vpn2portPath, docker ?: s.dockerPath)
        } catch (e: Exception) {
            JOptionPane.showMessageDialog(this, errorMessage(e), title, JOptionPane.ERROR_MESSAGE)
        }
    }

    /** Ищет программы в фоне: `docker info` отвечает не сразу. */
    private fun probe() {
        v2pState.text = t("vpn.tool.checking"); dockerState.text = t("vpn.tool.checking")
        v2pReset.isVisible = SettingsStore.current.vpn2portPath.isNotBlank()
        dockerReset.isVisible = SettingsStore.current.dockerPath.isNotBlank()
        object : SwingWorker<Pair<VpnTools.Vpn2port?, VpnTools.Docker>, Unit>() {
            override fun doInBackground() = VpnTools.vpn2port() to VpnTools.docker()
            override fun done() { runCatching { get() }.getOrNull()?.let { (own, docker) -> show(own, docker) } }
        }.execute()
    }

    internal fun show(own: VpnTools.Vpn2port?, docker: VpnTools.Docker) {
        val good = Color(0x2E9E5B); val bad = Color(0xC62828); val warn = Color(0xB07800)
        when {
            own == null -> { v2pState.text = t("vpn.tool.missing"); v2pState.foreground = bad }
            own.version == null -> { v2pState.text = t("vpn.tool.wrong"); v2pState.foreground = bad }
            !own.usable -> { v2pState.text = t("vpn.tool.old", own.version, VpnTools.MIN_VERSION); v2pState.foreground = warn }
            else -> { v2pState.text = t("vpn.tool.version", own.version); v2pState.foreground = good }
        }
        v2pPath.text = own?.path.orEmpty(); v2pPath.caretPosition = 0
        dockerState.text = t("vpn.docker.${docker.state.name.lowercase()}")
        dockerState.foreground = when (docker.state) { VpnTools.DockerState.RUNNING -> good; VpnTools.DockerState.STOPPED -> warn; else -> bad }
        dockerPath.text = docker.path.orEmpty(); dockerPath.caretPosition = 0
    }

    private fun choose(chosen: (String) -> Unit) {
        val chooser = FileChoosers.create("vpnTool").apply { fileSelectionMode = JFileChooser.FILES_AND_DIRECTORIES }
        val file: File = FileChoosers.open(this, "vpnTool", chooser) ?: return
        chosen(VpnTools.resolve(file).absolutePath)
    }

    private fun browse() {
        runCatching { java.awt.Desktop.getDesktop().browse(java.net.URI.create(VpnTools.DOWNLOAD)) }
    }
}
