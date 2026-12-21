package avianfire

import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.io.File
import javax.swing.BorderFactory
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.JRadioButton
import javax.swing.JTextField
import javax.swing.SwingWorker

enum class ExportTarget { FILE, CLIPBOARD }

/** Выбор последних настроек выгрузки: помнятся, пока приложение запущено. */
private object ExportPrefs {
    var target = ExportTarget.FILE
    var fileFormat = 0
    var delimiter = 0
    var encoding = 0
    var header = true
    var clipboardFormat = 0
    var plainControl = false
    var quoteStrings = false
    var crlf = false
    var pretty = true
    var dateTime: String? = null
    var date: String? = null
    var time: String? = null
    var decimal = ","
}

/** Буфер обмена: простой текст и, если есть, HTML; вставка в Excel или почту берёт HTML, в редактор текста берёт текст. */
private class HtmlSelection(private val html: String, private val plain: String) : Transferable {
    private val htmlFlavor = DataFlavor("text/html;class=java.lang.String")
    override fun getTransferDataFlavors() = arrayOf(htmlFlavor, DataFlavor.stringFlavor)
    override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == htmlFlavor || flavor == DataFlavor.stringFlavor
    override fun getTransferData(flavor: DataFlavor): Any = when (flavor) {
        htmlFlavor -> html
        DataFlavor.stringFlavor -> plain
        else -> throw java.awt.datatransfer.UnsupportedFlavorException(flavor)
    }
}

/**
 * Выгрузка данных таблицы: какие строки (текущая, выделенные, все) и куда (файл Excel или CSV, буфер обмена текстом,
 * HTML или JSON). Выделенные строки предлагаются по умолчанию, если их несколько, иначе все.
 */
class ExportDialog(owner: Component?, private val grid: DataGrid, private val name: String, initial: ExportTarget = ExportPrefs.target) :
    JDialog(Ui.modalOwner(javax.swing.SwingUtilities.getWindowAncestor(owner)), t("export.title"), ModalityType.APPLICATION_MODAL) {

    private val scopePanel = ScopePanel(grid)

    private val targetFile = JRadioButton(t("export.target.file"))
    private val targetClipboard = JRadioButton(t("export.target.clipboard"))
    private val cards = JPanel(CardLayout())

    private val fileFormat = JComboBox(arrayOf("Excel (*.xlsx)", "CSV")).apply { selectedIndex = ExportPrefs.fileFormat }
    private val delimiter = JComboBox(arrayOf(";", ",", t("export.tab"))).apply { selectedIndex = ExportPrefs.delimiter }
    private val encodings = listOf("UTF-8 (BOM)" to "UTF-8", "UTF-8" to "UTF-8", "Windows-1251" to "windows-1251")
    private val encoding = JComboBox(encodings.map { it.first }.toTypedArray()).apply { selectedIndex = ExportPrefs.encoding }
    private val destination = JTextField(34)
    private val fileHeader = JCheckBox(t("export.header")).apply { isSelected = ExportPrefs.header }

    private val clipboardFormat = JComboBox(arrayOf(t("export.clip.text"), "HTML", "JSON")).apply { selectedIndex = ExportPrefs.clipboardFormat }
    private val clipHeader = JCheckBox(t("export.header")).apply { isSelected = ExportPrefs.header }
    private val plainControl = JCheckBox(t("export.clip.plain")).apply { isSelected = ExportPrefs.plainControl }
    private val quoteStrings = JCheckBox(t("export.clip.quote")).apply { isSelected = ExportPrefs.quoteStrings }
    private val crlf = JCheckBox(t("export.clip.crlf")).apply { isSelected = ExportPrefs.crlf }
    private val pretty = JCheckBox(t("export.clip.pretty")).apply { isSelected = ExportPrefs.pretty }

    private val dateTimeFormat = JTextField(ExportPrefs.dateTime ?: SettingsStore.current.grid.dateTimeFormat, 18)
    private val dateFormat = JTextField(ExportPrefs.date ?: SettingsStore.current.grid.dateFormat, 18)
    private val timeFormat = JTextField(ExportPrefs.time ?: SettingsStore.current.grid.timeFormat, 18)
    private val decimal = JTextField(ExportPrefs.decimal, 2)
    private val formatsPanel = JPanel(GridBagLayout())

    init {
        ButtonGroup().apply { add(targetFile); add(targetClipboard) }
        (if (initial == ExportTarget.CLIPBOARD) targetClipboard else targetFile).isSelected = true

        destination.text = File(SettingsStore.current.lastDirs["export"] ?: System.getProperty("user.home"), "$name${if (fileFormat.selectedIndex == 0) ".xlsx" else ".csv"}").path

        cards.add(filePanel(), ExportTarget.FILE.name)
        cards.add(clipboardPanel(), ExportTarget.CLIPBOARD.name)

        val targetPanel = JPanel(FlowLayout(FlowLayout.LEFT, 12, 0)).apply { add(JLabel(t("export.target"))); add(targetFile); add(targetClipboard) }
        fillFormats()
        val ok = JButton(t("export.run")).apply { addActionListener { run() } }
        val cancel = JButton(t("common.cancel")).apply { addActionListener { dispose() } }
        contentPane.layout = BorderLayout(0, 6)
        contentPane.add(JPanel(BorderLayout(0, 4)).apply {
            border = BorderFactory.createEmptyBorder(10, 12, 0, 12)
            add(scopePanel, BorderLayout.NORTH)
            add(JPanel(BorderLayout(0, 4)).apply { add(targetPanel, BorderLayout.NORTH); add(cards, BorderLayout.CENTER); add(formatsPanel, BorderLayout.SOUTH) }, BorderLayout.CENTER)
        }, BorderLayout.CENTER)
        contentPane.add(JPanel(FlowLayout(FlowLayout.RIGHT)).apply { add(ok); add(cancel) }, BorderLayout.SOUTH)
        rootPane.defaultButton = ok
        targetFile.addActionListener { sync() }
        targetClipboard.addActionListener { sync() }
        fileFormat.addActionListener { sync(); fixExtension() }
        clipboardFormat.addActionListener { sync() }
        sync()
        pack()
        setLocationRelativeTo(javax.swing.SwingUtilities.getWindowAncestor(owner))
    }

    private fun row(panel: JPanel, y: Int, label: String, field: Component) {
        panel.add(JLabel(label), GridBagConstraints().apply { gridx = 0; gridy = y; anchor = GridBagConstraints.WEST; insets = Insets(3, 0, 3, 10) })
        panel.add(field, GridBagConstraints().apply { gridx = 1; gridy = y; anchor = GridBagConstraints.WEST; fill = GridBagConstraints.HORIZONTAL; weightx = 1.0; insets = Insets(3, 0, 3, 0) })
    }

    private fun filePanel() = JPanel(GridBagLayout()).apply {
        border = BorderFactory.createEmptyBorder(4, 0, 4, 0)
        row(this, 0, t("export.format"), fileFormat)
        row(this, 1, t("export.file"), JPanel(BorderLayout(4, 0)).apply {
            add(destination, BorderLayout.CENTER)
            add(JButton("…").apply { addActionListener { choose() } }, BorderLayout.EAST)
        })
        row(this, 2, t("export.delimiter"), delimiter)
        row(this, 3, t("export.encoding"), encoding)
        row(this, 4, "", fileHeader)
    }

    private fun clipboardPanel() = JPanel(GridBagLayout()).apply {
        border = BorderFactory.createEmptyBorder(4, 0, 4, 0)
        row(this, 0, t("export.format"), clipboardFormat)
        row(this, 1, "", clipHeader)
        row(this, 2, "", plainControl)
        row(this, 3, "", quoteStrings)
        row(this, 4, "", crlf)
        row(this, 5, "", pretty)
    }

    private fun fillFormats() {
        formatsPanel.border = BorderFactory.createTitledBorder(t("export.formats"))
        row(formatsPanel, 0, t("export.dateTime"), dateTimeFormat)
        row(formatsPanel, 1, t("export.date"), dateFormat)
        row(formatsPanel, 2, t("export.time"), timeFormat)
        row(formatsPanel, 3, t("export.decimal"), decimal)
    }

    private val target: ExportTarget get() = if (targetClipboard.isSelected) ExportTarget.CLIPBOARD else ExportTarget.FILE
    private val isCsv: Boolean get() = fileFormat.selectedIndex == 1
    private val clipFormat: Int get() = clipboardFormat.selectedIndex

    /** Показывает настройки выбранного назначения и включает только те поля, которые нужны формату. */
    private fun sync() {
        (cards.layout as CardLayout).show(cards, target.name)
        val file = target == ExportTarget.FILE
        delimiter.isEnabled = isCsv
        encoding.isEnabled = isCsv
        val textual = if (file) isCsv else clipFormat != 2
        listOf(dateTimeFormat, dateFormat, timeFormat, decimal).forEach { it.isEnabled = textual }
        plainControl.isEnabled = clipFormat == 0
        quoteStrings.isEnabled = clipFormat == 0
        crlf.isEnabled = clipFormat == 0
        pretty.isEnabled = clipFormat == 2
    }

    private fun fixExtension() {
        val path = destination.text
        val ext = if (isCsv) ".csv" else ".xlsx"
        val dot = path.lastIndexOf('.')
        if (dot > path.lastIndexOf(File.separatorChar)) destination.text = path.substring(0, dot) + ext
    }

    private fun choose() {
        val chooser = FileChoosers.create("export").apply { selectedFile = File(destination.text) }
        FileChoosers.save(this, "export", chooser)?.let { destination.text = it.path }
    }

    private fun formats() = ExportFormats(dateTimeFormat.text.trim(), dateFormat.text.trim(), timeFormat.text.trim(), decimal.text.trim().firstOrNull() ?: ',')

    private fun remember() {
        ExportPrefs.target = target
        ExportPrefs.fileFormat = fileFormat.selectedIndex
        ExportPrefs.delimiter = delimiter.selectedIndex
        ExportPrefs.encoding = encoding.selectedIndex
        ExportPrefs.header = if (target == ExportTarget.FILE) fileHeader.isSelected else clipHeader.isSelected
        ExportPrefs.clipboardFormat = clipboardFormat.selectedIndex
        ExportPrefs.plainControl = plainControl.isSelected
        ExportPrefs.quoteStrings = quoteStrings.isSelected
        ExportPrefs.crlf = crlf.isSelected
        ExportPrefs.pretty = pretty.isSelected
        ExportPrefs.dateTime = dateTimeFormat.text
        ExportPrefs.date = dateFormat.text
        ExportPrefs.time = timeFormat.text
        ExportPrefs.decimal = decimal.text
    }

    private fun run() {
        remember()
        val data = grid.exportData(scopePanel.scope)
        if (data.rows.isEmpty()) {
            JOptionPane.showMessageDialog(this, t("export.empty"), t("export.title"), JOptionPane.INFORMATION_MESSAGE)
            return
        }
        val formats = formats()
        if (target == ExportTarget.CLIPBOARD) {
            clipboard(data, formats)
        } else {
            file(data, formats)
        }
    }

    private fun clipboard(data: ExportData, formats: ExportFormats) {
        val header = clipHeader.isSelected
        val options = GridExport.TextOptions(header, plainControl.isSelected, quoteStrings.isSelected, crlf.isSelected)
        val clip = java.awt.Toolkit.getDefaultToolkit().systemClipboard
        try {
            when (clipFormat) {
                0 -> clip.setContents(java.awt.datatransfer.StringSelection(GridExport.text(data, options, formats)), null)
                1 -> clip.setContents(HtmlSelection(GridExport.html(data, header, formats), GridExport.text(data, options, formats)), null)
                else -> clip.setContents(java.awt.datatransfer.StringSelection(GridExport.json(data, pretty.isSelected)), null)
            }
        } catch (e: Throwable) {
            JOptionPane.showMessageDialog(this, e.message ?: e.toString(), t("export.title"), JOptionPane.ERROR_MESSAGE)
            return
        }
        grid.setInfoTemporary(t("export.copied", data.rows.size))
        dispose()
    }

    private fun file(data: ExportData, formats: ExportFormats) {
        val target = File(destination.text.trim())
        if (destination.text.isBlank()) return
        if (target.exists() && JOptionPane.showConfirmDialog(this, t("export.overwrite", target.name), t("export.title"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
        target.parentFile?.let { SettingsStore.rememberDir("export", it) }
        val header = fileHeader.isSelected
        val csv = isCsv
        val sep = when (delimiter.selectedIndex) { 0 -> ';'; 1 -> ','; else -> '\t' }
        val bom = encoding.selectedIndex == 0
        val charset = java.nio.charset.Charset.forName(encodings[encoding.selectedIndex].second)
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val progress = JDialog(this, t("export.title"), ModalityType.APPLICATION_MODAL).apply {
            contentPane.layout = BorderLayout(0, 8)
            contentPane.add(JLabel(t("export.running", data.rows.size)).apply { border = BorderFactory.createEmptyBorder(12, 16, 0, 16) }, BorderLayout.NORTH)
            contentPane.add(JProgressBar().apply { isIndeterminate = true; border = BorderFactory.createEmptyBorder(0, 16, 0, 16) }, BorderLayout.CENTER)
            contentPane.add(JPanel(FlowLayout(FlowLayout.RIGHT)).apply { add(JButton(t("common.cancel")).apply { addActionListener { cancelled.set(true) } }) }, BorderLayout.SOUTH)
            defaultCloseOperation = DO_NOTHING_ON_CLOSE
            setSize(360, 140)
            setLocationRelativeTo(this@ExportDialog)
        }
        val worker = object : SwingWorker<Unit, Unit>() {
            override fun doInBackground() {
                target.outputStream().buffered().use { out ->
                    if (csv) {
                        val w = java.io.OutputStreamWriter(out, charset)
                        if (bom) w.write("﻿")
                        GridExport.csv(data, w, sep, header, formats) { cancelled.get() }
                        w.flush()
                    } else {
                        GridExport.xlsx(data, out, header) { cancelled.get() }
                    }
                }
            }

            override fun done() {
                progress.dispose()
                val failure = runCatching { get() }.exceptionOrNull()?.let { it.cause ?: it }
                if (failure != null) {
                    runCatching { target.delete() }
                    if (failure !is java.util.concurrent.CancellationException) JOptionPane.showMessageDialog(this@ExportDialog, (failure.message ?: failure.toString()), t("export.title"), JOptionPane.ERROR_MESSAGE)
                    return
                }
                grid.setInfoTemporary(t("export.saved", data.rows.size, target.name))
                dispose()
            }
        }
        worker.execute()
        progress.isVisible = true
    }
}
