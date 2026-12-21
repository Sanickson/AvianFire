package avianfire

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JTextField
import javax.swing.SwingWorker
import javax.swing.Timer

/**
 * Проверка подключения (кнопка «Тест подключения»): результат и отсчёт времени идут в [report] (текст и цвет); подключение ограничено
 * временем из настроек ([ConnectGuard]), пока идёт проверка, [button] работает как «Отмена».
 */
fun testConnection(profile: ConnectionProfile, button: JButton, report: (String, Color) -> Unit) {
    val seconds = ConnectGuard.seconds
    val started = System.nanoTime()
    val watch = ConnectGuard.Stopwatch()
    report(watch.caption(seconds), Color.GRAY)
    val timer = Timer(1000) { report(watch.caption(seconds), Color.GRAY) }.apply { start() }
    lateinit var restore: () -> Unit
    val worker = object : SwingWorker<String, Unit>() {
        override fun doInBackground(): String {
            val db = ConnectGuard.run(seconds) { Db(profile) }
            return try { db.connection.metaData.databaseProductVersion ?: "Firebird" } finally { runCatching { db.close() } }
        }

        override fun done() {
            if (isCancelled) return
            timer.stop()
            restore()
            try {
                report(t("db.test.ok", get(), (System.nanoTime() - started) / 1_000_000), Color(0x2E7D32))
            } catch (e: Exception) {
                report(t("db.test.failed", errorMessage(e.cause ?: e).lineSequence().firstOrNull { it.isNotBlank() } ?: ""), Color(0xC62828))
            }
        }
    }
    // пока идёт проверка, кнопка работает как «Отмена»
    restore = swapToCancel(button) {
        timer.stop()
        restore()
        report(t("check.cancelled"), Color.GRAY)
        worker.cancel(true)
    }
    worker.execute()
}

/** Скачивает [d] с показом процента на [button]; по окончании обновляет список движков [engines] и выбирает скачанный. */
fun downloadDriver(d: DownloadableDriver, button: JButton, engines: JComboBox<Engine>) {
    val caption = button.text
    button.isEnabled = false
    button.text = t("driver.downloading", "0")
    object : SwingWorker<Unit, Int>() {
        override fun doInBackground() {
            DriverDownloads.download(d) { done, total -> if (total > 0) publish((done * 100 / total).toInt()) }
        }

        override fun process(chunks: List<Int>) {
            button.text = t("driver.downloading", chunks.last().toString())
        }

        override fun done() {
            try {
                get()
                Engines.reload()
                engines.removeAllItems()
                Engines.all().forEach { engines.addItem(it) }
                Engines.all().firstOrNull { it.id == d.id }?.let { engines.selectedItem = it }
                button.isVisible = false
                JOptionPane.showMessageDialog(button, t("driver.download.done", d.title), "AvianFire", JOptionPane.INFORMATION_MESSAGE)
            } catch (e: Exception) {
                button.text = caption
                button.isEnabled = true
                val cause = (e as? java.util.concurrent.ExecutionException)?.cause ?: e
                val manual = t("driver.download.manual", d.url, DriverDownloads.target(d).parent.toString())
                JOptionPane.showMessageDialog(button, t("driver.download.failed", cause.message ?: cause.toString()) + "\n\n" + manual, t("common.error"), JOptionPane.ERROR_MESSAGE)
            }
        }
    }.execute()
}

/**
 * Поля подключения к базе: сервер и порт, «Локальный сервер» (тогда путь выбирается из файлов), путь, пользователь и пароль, кодировка
 * (по желанию), драйвер с кнопкой скачивания. Нужны там, где базу указывают, не регистрируя (например, перенос настроек из IBExpert).
 * [owner] даёт окно-родителя для выбора файла.
 */
class ConnectionForm(private val owner: () -> Component?, showCharset: Boolean = true) {
    val host = JTextField("localhost")
    val port = JTextField("3050").apply { columns = 6 }
    val path = JTextField()
    val user = JTextField("SYSDBA")
    val password = Ui.passwordField()
    val charset = JComboBox(CONNECTION_CHARSETS).apply { isEditable = true; selectedItem = "UTF8" }
    val engines = JComboBox(Engines.all().toTypedArray())
    val testButton = JButton(t("db.test")).apply { toolTipText = t("db.test.tip") }
    private val local = JCheckBox(t("db.localServer"), true).apply { toolTipText = t("db.localServer.note") }
    private val browse = JButton(t("action.browse"))

    val panel = JPanel(GridBagLayout())
    private var row = 0

    init {
        browse.addActionListener {
            val chooser = FileChoosers.create("db").apply {
                dialogTitle = t("db.path")
                fileFilter = javax.swing.filechooser.FileNameExtensionFilter(t("db.fileFilter"), "fdb", "gdb", "fb")
                path.text.trim().takeIf { it.isNotEmpty() }?.let { selectedFile = java.io.File(it) }
            }
            FileChoosers.open(owner(), "db", chooser)?.let { path.text = it.absolutePath }
        }
        fun applyLocal() {
            host.isEnabled = !local.isSelected
            if (local.isSelected) host.text = "localhost"
            browse.isEnabled = local.isSelected
        }
        local.addActionListener { applyLocal() }
        applyLocal()

        fun pair(first: Component, secondLabel: String, second: Component, secondWeight: Double = 0.0) = JPanel(GridBagLayout()).apply {
            add(first, GridBagConstraints().apply { gridx = 0; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL })
            add(JLabel(secondLabel), GridBagConstraints().apply { gridx = 1; insets = Insets(0, 14, 0, 8) })
            add(second, GridBagConstraints().apply { gridx = 2; weightx = secondWeight; fill = if (secondWeight > 0) GridBagConstraints.HORIZONTAL else GridBagConstraints.NONE })
        }
        // «Локальный сервер» своей строкой справа, над портом, как в форме регистрации
        alone(JPanel(BorderLayout()).apply { isOpaque = false; add(local, BorderLayout.EAST) }, 0)
        labelled(t("db.host"), pair(host, t("db.port"), port), 2)
        labelled(t("db.path"), JPanel(BorderLayout(6, 0)).apply { add(path, BorderLayout.CENTER); add(browse, BorderLayout.EAST) })
        labelled(t("db.user"), pair(user, t("db.password"), password, 1.0))
        if (showCharset) labelled(t("db.charset"), JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { add(charset) })
        val missing = DriverDownloads.all.filter { !DriverDownloads.installed(it) }
        if (Engines.all().size > 1 || missing.isNotEmpty()) labelled(t("db.engine"), JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { add(engines) })
        for (d in missing) {
            alone(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
                add(JButton(t("driver.download", d.title)).apply {
                    toolTipText = t("driver.download.note", d.note)
                    addActionListener { downloadDriver(d, this, engines) }
                })
            }, 4)
        }
    }

    private fun labelled(label: String, field: Component, top: Int = 8) {
        panel.add(JLabel(label), GridBagConstraints().apply { gridx = 0; gridy = row; anchor = GridBagConstraints.WEST; insets = Insets(top, 0, 0, 12) })
        panel.add(field, GridBagConstraints().apply { gridx = 1; gridy = row; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; anchor = GridBagConstraints.WEST; insets = Insets(top, 0, 0, 0) })
        row++
    }

    private fun alone(component: Component, top: Int = 6) {
        panel.add(component, GridBagConstraints().apply { gridx = 1; gridy = row; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; anchor = GridBagConstraints.WEST; insets = Insets(top, 0, 0, 0) })
        row++
    }

    /** Ещё одна строка «подпись: поле» в конце формы (поле прижато к левому краю, по своей ширине). */
    fun addRow(label: String, field: Component) = labelled(label, JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { add(field) })

    /** Путь указан; иначе проверка и чтение невозможны. */
    fun hasPath() = path.text.isNotBlank()

    fun profile(): ConnectionProfile = ConnectionProfile(
        host.text.trim().ifEmpty { "localhost" }, port.text.trim().toIntOrNull() ?: 3050, path.text.trim(), user.text.trim(), String(password.password),
        (charset.selectedItem as? String)?.trim().orEmpty().ifEmpty { "UTF8" }, (engines.selectedItem as? Engine)?.id ?: Engines.DEFAULT_ID,
    )

    /** Кнопка «Тест подключения»: проверяет подключение с текущими значениями полей. */
    fun test(report: (String, Color) -> Unit) {
        if (!hasPath()) { report(t("db.pathRequired"), Color(0xC62828)); return }
        testConnection(profile(), testButton, report)
    }

    companion object {
        val CONNECTION_CHARSETS = arrayOf("UTF8", "WIN1251", "WIN1252", "NONE", "DOS866", "KOI8R", "ISO8859_1", "UNICODE_FSS")
    }
}
