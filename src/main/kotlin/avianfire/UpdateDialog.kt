package avianfire

import java.awt.*
import javax.swing.*

/**
 * Окно «Приложение → Обновление…»: текущая и последняя версия на GitHub (ссылка на страницу выпуска), «Проверить сейчас»,
 * «Пропустить эту версию» (о ней больше не напоминают) и галочка автоматической проверки. Изменения применяются сразу.
 */
class UpdateDialog(owner: Window?) : JDialog(Ui.modalOwner(owner), t("update.title"), Dialog.ModalityType.APPLICATION_MODAL) {
    private val currentLabel = JLabel(UpdateCheck.label(AppVersion.VERSION)).apply { font = font.deriveFont(Font.BOLD) }

    /** Последняя версия: ссылка на страницу её выпуска. */
    private val latestLabel = JLabel().apply {
        font = font.deriveFont(Font.BOLD)
        addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) { UpdateCheck.latest?.let { UpdateCheck.open(it) } }
        })
    }
    private val statusLabel = JLabel()
    private val checkButton = JButton(t("update.check")).apply { addActionListener { UpdateCheck.checkNow() } }
    private val skipButton = JButton().apply { addActionListener { toggleSkip() } }
    private val auto = JCheckBox(t("update.auto")).apply {
        isSelected = SettingsStore.current.checkUpdates
        toolTipText = "<html><body style='width:380px'>${t("update.auto.note")}</body></html>"
        addActionListener { UpdateCheck.setAuto(isSelected) }
    }
    private val skipRow = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0))
    private val refresh = { update() }

    init {
        val form = JPanel(GridBagLayout())
        fun row(y: Int, label: String, value: JComponent, extra: JComponent? = null) {
            form.add(JLabel(label).apply { foreground = Color.GRAY }, GridBagConstraints().apply { gridx = 0; gridy = y; anchor = GridBagConstraints.WEST; insets = Insets(3, 0, 3, 16) })
            form.add(value, GridBagConstraints().apply { gridx = 1; gridy = y; anchor = GridBagConstraints.WEST; insets = Insets(3, 0, 3, 12) })
            if (extra != null) form.add(extra, GridBagConstraints().apply { gridx = 2; gridy = y; anchor = GridBagConstraints.WEST; weightx = 1.0; insets = Insets(3, 0, 3, 0) })
        }
        row(0, t("update.current"), currentLabel)
        row(1, t("update.latest"), latestLabel)
        form.add(statusLabel, GridBagConstraints().apply { gridx = 0; gridy = 2; gridwidth = 3; anchor = GridBagConstraints.WEST; insets = Insets(8, 0, 0, 0) })

        // постоянная ширина окна, чтобы оно не прыгало при смене состояния
        form.add(Box.createHorizontalStrut(400), GridBagConstraints().apply { gridx = 0; gridy = 3; gridwidth = 3 })
        skipRow.add(skipButton)
        val close = JButton(t("common.close")).apply { addActionListener { dispose() } }
        val body = JPanel(BorderLayout(0, 14)).apply {
            border = BorderFactory.createEmptyBorder(16, 20, 12, 20)
            add(form, BorderLayout.NORTH)
            add(JPanel(BorderLayout(0, 12)).apply { add(skipRow, BorderLayout.NORTH); add(auto, BorderLayout.CENTER) }, BorderLayout.CENTER)
            // «Проверить сейчас» слева в одной линии с «Закрыть»
            add(JPanel(BorderLayout()).apply { add(checkButton, BorderLayout.WEST); add(close, BorderLayout.EAST) }, BorderLayout.SOUTH)
        }
        contentPane = body
        rootPane.defaultButton = close
        rootPane.registerKeyboardAction({ dispose() }, KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), JComponent.WHEN_IN_FOCUSED_WINDOW)
        UpdateCheck.onChange(refresh)
        addWindowListener(object : java.awt.event.WindowAdapter() {
            override fun windowClosed(e: java.awt.event.WindowEvent) { UpdateCheck.removeListener(refresh) }
        })
        update()
        pack()
        minimumSize = size
        setLocationRelativeTo(owner)
        // окно открыто при включённой проверке: обновить сведения, если давно не проверяли
        UpdateCheck.checkIfStale()
    }

    private fun toggleSkip() {
        val v = UpdateCheck.newer ?: return
        UpdateCheck.skip(if (UpdateCheck.isSkipped(v.version)) "" else v.version)
    }

    private fun update() {
        val latest = UpdateCheck.latest
        val newer = UpdateCheck.newer
        val checking = UpdateCheck.status == UpdateCheck.Status.CHECKING
        val linkColor = UIManager.getColor("Component.linkColor") ?: Color(0x2675BF)
        if (latest != null) {
            latestLabel.text = "<html><u>${UpdateCheck.label(latest.version)}</u></html>"
            latestLabel.foreground = linkColor
            latestLabel.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        } else {
            latestLabel.text = "—"
            latestLabel.foreground = UIManager.getColor("Label.foreground")
            latestLabel.cursor = Cursor.getDefaultCursor()
        }
        // наша версия: зелёная, если она последняя, жёлтая, если есть новее
        currentLabel.foreground = when {
            newer != null -> Color(0xD08A00)
            latest != null -> Color(0x2E7D32)
            else -> UIManager.getColor("Label.foreground")
        }
        statusLabel.text = when {
            !UpdateCheck.comparable -> t("update.status.dev")
            checking -> t("update.status.checking")
            UpdateCheck.status == UpdateCheck.Status.FAILED -> t("update.status.failed")
            newer != null && UpdateCheck.isSkipped(newer.version) -> t("update.status.skipped")
            newer != null -> t("update.status.new")
            latest != null -> ""
            else -> t("update.status.never")
        }
        statusLabel.isVisible = statusLabel.text.isNotEmpty()
        statusLabel.foreground = if (newer != null && !UpdateCheck.isSkipped(newer.version)) Color(0xC26A00) else Color.GRAY
        checkButton.isEnabled = UpdateCheck.comparable && !checking
        skipButton.isVisible = newer != null
        skipRow.isVisible = newer != null
        skipButton.text = if (newer != null && UpdateCheck.isSkipped(newer.version)) t("update.unskip") else t("update.skip")
        auto.isSelected = SettingsStore.current.checkUpdates
        pack()
    }
}
