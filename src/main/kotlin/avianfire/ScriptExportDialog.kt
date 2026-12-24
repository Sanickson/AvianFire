package avianfire

import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.io.File
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.JScrollPane
import javax.swing.JSpinner
import javax.swing.JTabbedPane
import javax.swing.JTextField
import javax.swing.SpinnerNumberModel
import javax.swing.SwingWorker
import javax.swing.table.AbstractTableModel

/** Последние настройки выгрузки в скрипт; помнятся, пока приложение запущено (имя таблицы и отметки полей не помнятся). */
private object ScriptPrefs {
    var target = 0
    var kind = 0
    var encoding = 0
    var options = ScriptOptions()
}

/** Таблица полей: флаги (I; U и W; I и M), название и тип. Число флагов зависит от вида скрипта. */
private class FieldsModel(val fields: List<ScriptField>) : AbstractTableModel() {
    var kind = ScriptKind.INSERT
        set(value) { field = value; fireTableStructureChanged() }

    val flagCount: Int get() = if (kind == ScriptKind.UPDATE || kind == ScriptKind.UPDATE_OR_INSERT) 2 else 1

    override fun getRowCount() = fields.size
    override fun getColumnCount() = flagCount + 2

    override fun getColumnName(column: Int): String = when {
        column == flagCount -> t("script.col.name")
        column == flagCount + 1 -> t("script.col.type")
        column == 0 -> if (kind == ScriptKind.UPDATE) "U" else "I"
        else -> if (kind == ScriptKind.UPDATE) "W" else "M"
    }

    override fun getColumnClass(column: Int): Class<*> = if (column < flagCount) Boolean::class.javaObjectType else String::class.java
    override fun isCellEditable(row: Int, column: Int) = column < flagCount

    override fun getValueAt(row: Int, column: Int): Any = when {
        column == 0 -> fields[row].include
        column == 1 && flagCount == 2 -> fields[row].key
        column == flagCount -> fields[row].column.label
        else -> fields[row].column.typeText
    }

    override fun setValueAt(value: Any?, row: Int, column: Int) {
        if (column == 0) fields[row].include = value as Boolean else if (column == 1 && flagCount == 2) fields[row].key = value as Boolean
        fireTableRowsUpdated(row, row)
    }

    fun setAll(flag: Int, on: Boolean) {
        fields.forEach { if (flag == 0) it.include = on else it.key = on }
        fireTableDataChanged()
    }

    fun allOn(flag: Int) = fields.all { if (flag == 0) it.include else it.key }
}

/**
 * Выгрузка данных таблицы в скрипт: INSERT, UPDATE, UPDATE OR INSERT или EXECUTE PROCEDURE. Скрипт открывается новой вкладкой
 * редактора скриптов, кладётся в буфер обмена или пишется в файл. Имя таблицы и поля-ключи (W и M) пользователь задаёт сам.
 */
class ScriptExportDialog(owner: Component?, private val grid: DataGrid) :
    JDialog(Ui.modalOwner(javax.swing.SwingUtilities.getWindowAncestor(owner)), t("script.title"), ModalityType.APPLICATION_MODAL) {

    private val scopePanel = ScopePanel(grid)
    private val prefs = ScriptPrefs.options
    private val columns = grid.exportData(ExportScope.CURRENT).columns
    private val model = FieldsModel(columns.mapIndexed { i, c -> ScriptField(c, i, include = c.kind != ColType.BINARY) })
    private val fieldsTable = ZebraTable(model).apply { autoResizeMode = javax.swing.JTable.AUTO_RESIZE_LAST_COLUMN }

    private val targets = buildList {
        if (grid.openScript != null) add(t("script.target.editor"))
        add(t("script.target.clipboard")); add(t("script.target.file"))
    }
    private val target = JComboBox(targets.toTypedArray()).apply { selectedIndex = ScriptPrefs.target.coerceIn(0, targets.size - 1) }
    private val file = JTextField(30)
    private val fileButton = JButton("…")
    private val encodings = listOf("UTF-8 (BOM)" to "UTF-8", "UTF-8" to "UTF-8", "Windows-1251" to "windows-1251")
    private val encoding = JComboBox(encodings.map { it.first }.toTypedArray()).apply { selectedIndex = ScriptPrefs.encoding }
    private val kind = JComboBox(ScriptKind.entries.map { t(it.key) }.toTypedArray()).apply { selectedIndex = ScriptPrefs.kind }
    private val nameField = JTextField(grid.singleTable?.let { GridScript.identifier(it) }.orEmpty(), 30)
    private val nameLabel = JLabel()

    private val plainControl = JCheckBox(t("script.opt.plain")).apply { isSelected = prefs.plainControl }
    private val trimStrings = JCheckBox(t("script.opt.trim")).apply { isSelected = prefs.trimStrings }
    private val dateFormat = JTextField(prefs.dateFormat, 14)
    private val dateTimeFormat = JTextField(prefs.dateTimeFormat, 18)
    private val timeFormat = JTextField(prefs.timeFormat, 12)
    private val ansi = JCheckBox(t("script.opt.ansi")).apply { isSelected = prefs.ansiPrefix }
    private val executeBlock = JCheckBox(t("script.opt.block")).apply { isSelected = prefs.executeBlock }
    private val blockRows = JSpinner(SpinnerNumberModel(prefs.blockRows.coerceIn(1, 1000), 1, 1000, 10)).apply { isEnabled = prefs.executeBlock }
    private val commitEvery = JSpinner(SpinnerNumberModel(prefs.commitEvery, 0, 1_000_000, 100))
    private val setNames = JComboBox(arrayOf(t("script.opt.noSetNames"), "WIN1251", "UTF8")).apply {
        selectedIndex = when (prefs.setNames) { "WIN1251" -> 1; "UTF8" -> 2; else -> 0 }
    }

    init {
        file.text = File(SettingsStore.current.lastDirs["export"] ?: System.getProperty("user.home"), "${grid.exportName}.sql").path
        fileButton.addActionListener {
            val chooser = FileChoosers.create("export").apply { selectedFile = File(file.text) }
            FileChoosers.save(this, "export", chooser)?.let { file.text = it.path }
        }
        model.kind = ScriptKind.entries[kind.selectedIndex]
        kind.addActionListener { model.kind = ScriptKind.entries[kind.selectedIndex]; sync() }
        target.addActionListener { sync() }
        fieldsTable.tableHeader.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                val c = fieldsTable.columnAtPoint(e.point)
                if (c in 0 until model.flagCount) model.setAll(c, !model.allOn(c))
            }
        })
        model.addTableModelListener { e -> if (e.type == javax.swing.event.TableModelEvent.HEADER_ROW) narrowFlags() }
        narrowFlags()

        val top = JPanel(GridBagLayout()).apply {
            border = BorderFactory.createEmptyBorder(10, 12, 0, 12)
            fun row(y: Int, label: Component, field: Component) {
                add(label, GridBagConstraints().apply { gridx = 0; gridy = y; anchor = GridBagConstraints.WEST; insets = Insets(3, 0, 3, 10) })
                add(field, GridBagConstraints().apply { gridx = 1; gridy = y; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; insets = Insets(3, 0, 3, 0) })
            }
            row(0, JLabel(t("script.target")), target)
            row(1, JLabel(t("export.file")), JPanel(BorderLayout(4, 0)).apply {
                add(file, BorderLayout.CENTER)
                add(JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply { add(fileButton); add(encoding) }, BorderLayout.EAST)
            })
            row(2, JLabel(t("script.kind")), kind)
            row(3, nameLabel, nameField)
        }
        val tabs = JTabbedPane().apply {
            addTab(t("script.tab.fields"), JScrollPane(fieldsTable))
            addTab(t("script.tab.options"), optionsPanel())
        }
        val ok = JButton(t("script.run")).apply { addActionListener { run() } }
        val cancel = JButton(t("common.cancel")).apply { addActionListener { dispose() } }
        contentPane.layout = BorderLayout(0, 6)
        contentPane.add(JPanel(BorderLayout(0, 4)).apply {
            add(top, BorderLayout.NORTH)
            add(JPanel(BorderLayout(0, 4)).apply {
                border = BorderFactory.createEmptyBorder(0, 12, 0, 12)
                add(scopePanel, BorderLayout.NORTH)
                add(tabs, BorderLayout.CENTER)
            }, BorderLayout.CENTER)
        }, BorderLayout.CENTER)
        contentPane.add(JPanel(FlowLayout(FlowLayout.RIGHT)).apply { add(ok); add(cancel) }, BorderLayout.SOUTH)
        rootPane.defaultButton = ok
        sync()
        // по центру главного окна, не выше него (таблица полей прокручивается)
        val window = javax.swing.SwingUtilities.getWindowAncestor(owner)
        setSize(640, minOf(660, (window?.height ?: 700) - 40))
        setLocationRelativeTo(window)
        javax.swing.SwingUtilities.invokeLater { nameField.requestFocusInWindow() }
    }

    private fun narrowFlags() {
        for (i in 0 until model.flagCount) fieldsTable.columnModel.getColumn(i).apply { maxWidth = 44; preferredWidth = 44; minWidth = 44 }
    }

    private fun optionsPanel() = JPanel(GridBagLayout()).apply {
        border = BorderFactory.createEmptyBorder(12, 12, 12, 12)
        var y = 0
        // флажки идут на всю ширину (длинные подписи не обрезаются), остальное: подпись и поле
        fun check(box: JCheckBox) {
            add(box, GridBagConstraints().apply { gridx = 0; gridy = y; gridwidth = 2; anchor = GridBagConstraints.WEST; insets = Insets(4, 0, 4, 0) })
            y++
        }
        fun row(label: JLabel, field: Component) {
            add(label, GridBagConstraints().apply { gridx = 0; gridy = y; anchor = GridBagConstraints.WEST; insets = Insets(4, 0, 4, 12) })
            add(field, GridBagConstraints().apply { gridx = 1; gridy = y; anchor = GridBagConstraints.WEST; weightx = 1.0; insets = Insets(4, 0, 4, 0) })
            y++
        }
        fun row(label: String, field: Component) = row(JLabel(label), field)
        check(plainControl)
        check(trimStrings)
        // поля форматов не должны сжиматься до узкой полоски, когда ячейке не хватает места
        listOf(dateFormat, dateTimeFormat, timeFormat).forEach { it.minimumSize = it.preferredSize }
        row(t("script.opt.date"), JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { add(dateFormat); add(javax.swing.Box.createHorizontalStrut(6)); add(formatInfo()) })
        row(t("script.opt.dateTime"), dateTimeFormat)
        row(t("script.opt.time"), timeFormat)
        check(ansi)
        executeBlock.addActionListener { blockRows.isEnabled = executeBlock.isSelected }
        add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { add(executeBlock); add(javax.swing.Box.createHorizontalStrut(8)); add(JLabel(t("script.opt.blockRows"))); add(javax.swing.Box.createHorizontalStrut(8)); add(blockRows) },
            GridBagConstraints().apply { gridx = 0; gridy = y; gridwidth = 2; anchor = GridBagConstraints.WEST; insets = Insets(4, 0, 4, 0) })
        y++
        // с блоками число считает блоки, без них записи: при переключении значения меняются местами (у блоков по умолчанию 1: после каждого)
        val commitLabel = JLabel(t(if (executeBlock.isSelected) "script.opt.commit.blocks" else "script.opt.commit"))
        var otherCommit = if (executeBlock.isSelected) 500 else 1
        executeBlock.addActionListener {
            commitLabel.text = t(if (executeBlock.isSelected) "script.opt.commit.blocks" else "script.opt.commit")
            val now = (commitEvery.value as Number).toInt(); commitEvery.value = otherCommit; otherCommit = now
        }
        row(commitLabel, commitEvery)
        row(t("script.opt.setNames"), setNames)
        add(JLabel("<html><div style='width:540px'>" + t("script.opt.note") + "</div></html>").apply { foreground = java.awt.Color.GRAY },
            GridBagConstraints().apply { gridx = 0; gridy = y; gridwidth = 2; anchor = GridBagConstraints.WEST; insets = Insets(10, 0, 0, 0) })
        add(JPanel(), GridBagConstraints().apply { gridx = 0; gridy = 100; weighty = 1.0 })
    }

    private val toFile: Boolean get() = targets[target.selectedIndex] == t("script.target.file")

    private fun sync() {
        file.isEnabled = toFile
        fileButton.isEnabled = toFile
        encoding.isEnabled = toFile
        nameLabel.text = if (ScriptKind.entries[kind.selectedIndex] == ScriptKind.EXECUTE_PROCEDURE) t("script.name.procedure") else t("script.name.table")
    }

    /** Кнопка «i» рядом с форматами: по нажатию окошко с описанием шаблонов даты и времени. */
    private fun formatInfo() = JButton(Icons.info(false)).apply {
        isFocusable = false; isBorderPainted = false; isContentAreaFilled = false
        margin = Insets(0, 2, 0, 2); toolTipText = t("script.opt.formats.tip")
        cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
        addActionListener {
            val popup = javax.swing.JPopupMenu()
            popup.add(JLabel("<html><body style='width: 420px'>" + t("script.opt.formats.help") + "</body></html>").apply { border = BorderFactory.createEmptyBorder(8, 12, 10, 12) })
            popup.show(this, width + 4, 0)
        }
    }

    private fun options(): ScriptOptions = ScriptOptions(
        kind = ScriptKind.entries[kind.selectedIndex], name = nameField.text.trim(),
        plainControl = plainControl.isSelected, trimStrings = trimStrings.isSelected,
        dateFormat = dateFormat.text.trim(), dateTimeFormat = dateTimeFormat.text.trim(), timeFormat = timeFormat.text.trim(),
        ansiPrefix = ansi.isSelected, executeBlock = executeBlock.isSelected, commitEvery = (commitEvery.value as Number).toInt(), blockRows = (blockRows.value as Number).toInt(),
        setNames = when (setNames.selectedIndex) { 1 -> "WIN1251"; 2 -> "UTF8"; else -> "" },
    )

    /** Идёт запись: повторный запуск не нужен. */
    private var busy = false

    private fun run() {
        if (busy) return
        val o = options()
        ScriptPrefs.options = ScriptOptions(o.kind, "", o.plainControl, o.trimStrings, o.dateFormat, o.dateTimeFormat, o.timeFormat, o.ansiPrefix, o.executeBlock, o.commitEvery, o.setNames, o.blockRows)
        ScriptPrefs.target = target.selectedIndex
        ScriptPrefs.kind = kind.selectedIndex
        ScriptPrefs.encoding = encoding.selectedIndex
        GridScript.validate(o, model.fields)?.let {
            JOptionPane.showMessageDialog(this, it, t("script.title"), JOptionPane.WARNING_MESSAGE)
            return
        }
        if (o.kind == ScriptKind.UPDATE_OR_INSERT && model.fields.none { it.key }) {
            val answer = JOptionPane.showConfirmDialog(this, t("script.warn.noMatching"), t("script.title"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE)
            if (answer != JOptionPane.OK_OPTION) return
        }
        var file: File? = null
        if (toFile) {
            if (this.file.text.isBlank()) return
            val f = File(this.file.text.trim())
            if (f.exists() && JOptionPane.showConfirmDialog(this, t("export.overwrite", f.name), t("script.title"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
            f.parentFile?.let { SettingsStore.rememberDir("export", it) }
            file = f
        }
        val data = grid.exportData(scopePanel.scope)
        if (!data.hasTail && data.rows.isEmpty()) {
            JOptionPane.showMessageDialog(this, t("export.empty"), t("script.title"), JOptionPane.INFORMATION_MESSAGE)
            return
        }
        if (file != null) toFile(o, data, file) else toText(o, data)
    }

    private fun toText(o: ScriptOptions, data: ExportData) {
        // число строк «до конца» неизвестно: предупреждение без числа
        val known = if (data.hasTail) null else data.rows.size
        if ((known == null || known > BIG_TEXT) &&
            JOptionPane.showConfirmDialog(this, if (known != null) t("script.big", known) else t("script.big.unknown"), t("script.title"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
        busy = true
        ExportRunner.run(this, t("script.title"), data, { cancelled, progress ->
            val sb = StringBuilder()
            val count = GridScript.write(o, model.fields, data.sequence().asIterable(), sb, cancelled, progress)
            sb.toString() to count
        }) { r ->
            busy = false
            r.onSuccess { (text, count) ->
                if (targets[target.selectedIndex] == t("script.target.editor")) {
                    openInEditor(text)
                    return@onSuccess
                } else {
                    java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(text), null)
                    grid.setInfoTemporary(t("script.copied", count))
                }
                dispose()
            }.onFailure {
                if (it !is java.util.concurrent.CancellationException) JOptionPane.showMessageDialog(this, it.message ?: it.toString(), t("script.title"), JOptionPane.ERROR_MESSAGE)
            }
        }
    }

    /**
     * Текст в редакторе вставляется в потоке интерфейса, иначе нельзя (документ Swing), и на скрипте в десятки мегабайт это секунды без
     * отклика (редактор размечает каждую строку). Поэтому перед вставкой короткое окно объясняет, что происходит; оно рисуется до начала вставки.
     */
    private fun openInEditor(text: String) {
        if (text.length < BIG_OPEN) {
            grid.openScript?.invoke(text)
            dispose()
            return
        }
        val notice = JDialog(this, t("script.title")).apply {
            contentPane.add(JLabel(t("script.opening", "%.0f".format(text.length / 1_000_000.0))).apply { border = BorderFactory.createEmptyBorder(16, 20, 16, 20) })
            defaultCloseOperation = javax.swing.WindowConstants.DO_NOTHING_ON_CLOSE
            pack()
            setLocationRelativeTo(this@ScriptExportDialog)
            isVisible = true
        }
        javax.swing.Timer(150) {
            grid.openScript?.invoke(text)
            notice.dispose()
            dispose()
        }.apply { isRepeats = false; start() }
    }

    private fun toFile(o: ScriptOptions, data: ExportData, target: File) {
        val bom = encoding.selectedIndex == 0
        val charset = java.nio.charset.Charset.forName(encodings[encoding.selectedIndex].second)
        busy = true
        ExportRunner.run(this, t("script.title"), data, { cancelled, progress ->
            java.io.OutputStreamWriter(target.outputStream().buffered(), charset).use { w ->
                if (bom) w.write("\uFEFF")
                GridScript.write(o, model.fields, data.sequence().asIterable(), w, cancelled, progress)
            }
        }) { r ->
            busy = false
            r.onSuccess { count ->
                grid.setInfoTemporary(t("export.saved", count, target.name))
                dispose()
            }.onFailure {
                runCatching { target.delete() }
                if (it !is java.util.concurrent.CancellationException) JOptionPane.showMessageDialog(this, it.message ?: it.toString(), t("script.title"), JOptionPane.ERROR_MESSAGE)
            }
        }
    }

    private companion object {
        const val BIG_TEXT = 100_000
        /** От скольких символов текст, открываемый в редакторе, сопровождается окном «открывается». */
        const val BIG_OPEN = 5_000_000
    }
}
