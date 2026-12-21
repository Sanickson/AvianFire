package avianfire

import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.GridLayout
import java.awt.Insets
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import javax.swing.AbstractAction
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JSeparator
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.KeyStroke
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.text.AttributeSet
import javax.swing.text.DocumentFilter

/**
 * Поле ввода значения столбца по его типу. [text] это значение в виде, который понимает [DataSupport.parse]: даты `2026-10-14`,
 * время `13:35:07`, числа с точкой, логические `true`/`false`; пустая строка: значение не задано (сервер подставит умолчание или NULL).
 */
abstract class ValueInput {
    abstract val component: JComponent
    abstract var text: String

    /** Куда ставить фокус при открытии формы. */
    open val focusTarget: JComponent get() = component
}

private fun filtered(field: JTextField, accept: (String) -> Boolean) {
    (field.document as javax.swing.text.AbstractDocument).documentFilter = object : DocumentFilter() {
        private fun next(fb: FilterBypass, offset: Int, length: Int, insert: String?): String =
            fb.document.getText(0, fb.document.length).replaceRange(offset, offset + length, insert.orEmpty())

        override fun insertString(fb: FilterBypass, offset: Int, string: String?, attr: AttributeSet?) {
            if (accept(next(fb, offset, 0, string))) super.insertString(fb, offset, string, attr)
        }

        override fun replace(fb: FilterBypass, offset: Int, length: Int, text: String?, attrs: AttributeSet?) {
            if (accept(next(fb, offset, length, text))) super.replace(fb, offset, length, text, attrs)
        }
    }
}

/** Строка: не длиннее [maxLength] символов (CHAR и VARCHAR). */
class TextInput(maxLength: Int?) : ValueInput() {
    private val edit = JTextField(12).also { f -> if (maxLength != null) filtered(f) { it.length <= maxLength } }
    override val component: JComponent get() = edit
    override var text: String
        get() = edit.text
        set(value) { edit.text = value }
}

/** Длинный текст (BLOB SUB_TYPE TEXT): несколько строк. */
class MemoInput : ValueInput() {
    private val area = JTextArea(4, 12).apply { lineWrap = true; wrapStyleWord = true }
    private val scroll = JScrollPane(area)
    override val component: JComponent get() = scroll
    override val focusTarget: JComponent get() = area
    override var text: String
        get() = area.text
        set(value) { area.text = value; area.caretPosition = 0 }
}

/** Число: разрешены только допустимые для типа знаки (целое, дробное с нужным числом знаков, с порядком), запятая считается точкой. */
class NumberInput(kind: Kind, precision: Int? = null, scale: Int? = null) : ValueInput() {
    enum class Kind { INTEGER, FIXED, FLOAT }

    private val edit = JTextField(10).apply { horizontalAlignment = SwingConstants.RIGHT }
    private val pattern: Regex = when (kind) {
        Kind.INTEGER -> Regex("[-+]?\\d{0,19}")
        Kind.FIXED -> Regex("[-+]?\\d*([.,]\\d{0,${(scale ?: 0).coerceAtLeast(0)}})?")
        Kind.FLOAT -> Regex("[-+]?\\d*([.,]\\d*)?([eE][-+]?\\d{0,4})?")
    }

    init {
        filtered(edit) { s -> pattern.matches(s) && (precision == null || s.count { it.isDigit() } <= precision) }
    }

    override val component: JComponent get() = edit
    override var text: String
        get() = edit.text.trim().replace(',', '.')
        set(value) { edit.text = value }
}

/** Логическое значение: не задано, TRUE или FALSE. */
class BoolInput : ValueInput() {
    private val box = JComboBox(arrayOf("", "TRUE", "FALSE"))
    override val component: JComponent get() = box
    override var text: String
        get() = when (box.selectedIndex) { 1 -> "true"; 2 -> "false"; else -> "" }
        set(value) { box.selectedIndex = when (value.trim().lowercase()) { "true", "1", "t" -> 1; "false", "0", "f" -> 2; else -> 0 } }
}

/** Поле, которое вводом не заполняется (двоичные данные, массивы). */
class DisabledInput(note: String) : ValueInput() {
    private val edit = JTextField(note).apply { isEnabled = false }
    override val component: JComponent get() = edit
    override var text: String = ""
}

/** Время `ЧЧ:ММ[:СС[.ммм]]`: вводятся только цифры, двоеточие и точка. */
private fun timeField(): JTextField = JTextField(9).also { f ->
    filtered(f) { s -> Regex("[0-9:.]{0,12}").matches(s) }
    f.toolTipText = "HH:mm:ss"
}

private val isoTime = Regex("(\\d{1,2}):(\\d{1,2})(?::(\\d{1,2})(\\.(\\d{1,4}))?)?")

/** Время в виде для сервера `HH:mm:ss[.ffff]`; недописанное время возвращается как есть, чтобы разбор показал ошибку. */
fun normalizeTime(s: String): String {
    val m = isoTime.matchEntire(s.trim()) ?: return s.trim()
    val (h, min, sec) = Triple(m.groupValues[1], m.groupValues[2], m.groupValues[3].ifEmpty { "0" })
    return "%02d:%02d:%02d".format(h.toInt(), min.toInt(), sec.toInt()) + (if (m.groupValues[5].isNotEmpty()) "." + m.groupValues[5] else "")
}

class TimeInput : ValueInput() {
    private val edit = timeField()
    override val component: JComponent get() = edit
    override var text: String
        get() = edit.text.trim().let { if (it.isEmpty()) "" else normalizeTime(it) }
        set(value) { edit.text = value }
}

/** Даты вводятся в формате настроек (по умолчанию `ДД.ММ.ГГГГ`), понимается и `ГГГГ-ММ-ДД`; рядом кнопка календаря. */
class DateInput(private val withTime: Boolean, private val compact: Boolean = false) : ValueInput() {
    private val dateField = JTextField(10)
    private val timeField = if (withTime) timeField() else null
    private val shown: DateTimeFormatter = formatter(SettingsStore.current.grid.dateFormat)
    private val parsers = listOf(shown, DateTimeFormatter.ISO_LOCAL_DATE, DateTimeFormatter.ofPattern("dd.MM.yyyy"), DateTimeFormatter.ofPattern("d.M.yyyy"))
    // в ячейке таблицы поля тянутся по ширине столбца, в форме идут по порядку слева
    private val panel = JPanel(if (compact) GridBagLayout() else FlowLayout(FlowLayout.LEFT, 4, 0))

    init {
        dateField.toolTipText = SettingsStore.current.grid.dateFormat
        val calendar = JButton(Icons.action("calendar")).apply {
            toolTipText = t("input.calendar")
            isFocusable = false
            addActionListener { showCalendar(this, parseDate(dateField.text) ?: LocalDate.now()) { picked -> dateField.text = shown.format(picked) } }
        }
        if (compact) {
            panel.add(dateField, GridBagConstraints().apply { gridx = 0; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL })
            panel.add(calendar, GridBagConstraints().apply { gridx = 1; insets = Insets(0, 2, 0, 2) })
            timeField?.let { panel.add(it, GridBagConstraints().apply { gridx = 2 }) }
        } else {
            panel.add(dateField)
            panel.add(calendar)
            timeField?.let { panel.add(it) }
        }
    }

    private fun formatter(p: String) = try { DateTimeFormatter.ofPattern(p) } catch (_: Exception) { DateTimeFormatter.ISO_LOCAL_DATE }

    private fun parseDate(s: String): LocalDate? {
        val v = s.trim()
        for (f in parsers) try { return LocalDate.parse(v, f) } catch (_: Exception) { }
        return null
    }

    override val component: JComponent get() = panel
    override val focusTarget: JComponent get() = dateField
    override var text: String
        get() {
            val d = dateField.text.trim()
            val date = if (d.isEmpty()) "" else parseDate(d)?.toString() ?: d
            val time = timeField?.text?.trim().orEmpty()
            return when {
                !withTime -> date
                date.isEmpty() && time.isEmpty() -> ""
                time.isEmpty() -> "$date 00:00:00"
                else -> "$date ${normalizeTime(time)}"
            }
        }
        set(value) {
            val parts = value.trim().split(' ', 'T', limit = 2)
            dateField.text = parts[0].takeIf { it.isNotEmpty() }?.let { p -> try { shown.format(LocalDate.parse(p)) } catch (_: Exception) { p } }.orEmpty()
            timeField?.text = parts.getOrNull(1)?.let { it.removeSuffix(".0") }.orEmpty()
        }
}

/**
 * Дата и время одним полем (для ячейки таблицы): в формате настроек (по умолчанию `ДД.ММ.ГГГГ ЧЧ:ММ:СС`), понимается и сокращённый
 * ввод (`ДД.ММ.ГГГГ`, `ЧЧ:ММ`) и `ГГГГ-ММ-ДД ЧЧ:ММ:СС`; кнопка календаря меняет дату и оставляет время. Дробная часть секунд сохраняется.
 */
class DateTimeInput : ValueInput() {
    private val edit = JTextField(18)
    private val pattern = SettingsStore.current.grid.dateTimeFormat
    private val shown: DateTimeFormatter = try { DateTimeFormatter.ofPattern(pattern) } catch (_: Exception) { DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss") }
    private val parsers: List<DateTimeFormatter> = listOf(
        shown, "dd.MM.yyyy HH:mm:ss.SSS", "dd.MM.yyyy HH:mm:ss", "dd.MM.yyyy HH:mm", "d.M.yyyy H:mm:ss", "d.M.yyyy H:mm",
        "yyyy-MM-dd HH:mm:ss.SSS", "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd HH:mm",
    ).map { if (it is String) DateTimeFormatter.ofPattern(it) else it as DateTimeFormatter }
    private val dateParsers = listOf("dd.MM.yyyy", "d.M.yyyy", "yyyy-MM-dd").map { DateTimeFormatter.ofPattern(it) }
    private val panel = JPanel(BorderLayout(2, 0))

    init {
        filtered(edit) { s -> Regex("[0-9.:\\- T]{0,30}").matches(s) }
        edit.toolTipText = pattern
        val calendar = JButton(Icons.action("calendar")).apply {
            toolTipText = t("input.calendar")
            isFocusable = false
            addActionListener {
                val current = parse(edit.text)
                showCalendar(this, current?.toLocalDate() ?: LocalDate.now()) { picked ->
                    edit.text = format(java.time.LocalDateTime.of(picked, current?.toLocalTime() ?: LocalTime.MIDNIGHT))
                }
            }
        }
        panel.add(edit, BorderLayout.CENTER)
        panel.add(calendar, BorderLayout.EAST)
    }

    private fun parse(s: String): java.time.LocalDateTime? {
        val v = s.trim()
        if (v.isEmpty()) return null
        for (f in parsers) try { return java.time.LocalDateTime.parse(v, f) } catch (_: Exception) { }
        for (f in dateParsers) try { return LocalDate.parse(v, f).atStartOfDay() } catch (_: Exception) { }
        return null
    }

    private fun format(v: java.time.LocalDateTime): String =
        shown.format(v) + if (v.nano != 0 && !pattern.contains("S")) ".%03d".format(v.nano / 1_000_000) else ""

    override val component: JComponent get() = panel
    override val focusTarget: JComponent get() = edit
    override var text: String
        get() {
            val v = edit.text.trim()
            if (v.isEmpty()) return ""
            val parsed = parse(v) ?: return v
            return DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").format(parsed) + if (parsed.nano != 0) ".%03d".format(parsed.nano / 1_000_000) else ""
        }
        set(value) {
            val v = value.trim()
            edit.text = if (v.isEmpty()) "" else try {
                format(java.time.LocalDateTime.parse(v.replace(' ', 'T')))
            } catch (_: Exception) { v }
        }
}

/** Календарь во всплывающем окне: месяц с днями, переходы по месяцам и годам, «Сегодня». */
fun showCalendar(anchor: Component, initial: LocalDate, onPick: (LocalDate) -> Unit) {
    val popup = JPopupMenu()
    var month = YearMonth.from(initial)
    val title = JLabel("", SwingConstants.CENTER).apply { font = font.deriveFont(java.awt.Font.BOLD) }
    val grid = JPanel(GridLayout(0, 7, 2, 2))
    val locale = Locale.forLanguageTag(SettingsStore.current.language)
    val today = LocalDate.now()

    fun fill() {
        grid.removeAll()
        title.text = month.month.getDisplayName(TextStyle.FULL_STANDALONE, locale) + " " + month.year
        for (i in 0 until 7) {
            val day = java.time.DayOfWeek.MONDAY.plus(i.toLong())
            grid.add(JLabel(day.getDisplayName(TextStyle.SHORT, locale), SwingConstants.CENTER).apply { foreground = java.awt.Color.GRAY })
        }
        val first = month.atDay(1)
        repeat(first.dayOfWeek.value - 1) { grid.add(JLabel()) }
        for (d in 1..month.lengthOfMonth()) {
            val date = month.atDay(d)
            grid.add(JButton(d.toString()).apply {
                margin = Insets(2, 4, 2, 4)
                isFocusable = false
                if (date == initial) font = font.deriveFont(java.awt.Font.BOLD)
                if (date == today) foreground = java.awt.Color(0x1F6FEB)
                addActionListener { popup.isVisible = false; onPick(date) }
            })
        }
        grid.revalidate(); grid.repaint()
        popup.pack()
    }

    fun nav(text: String, months: Long) = JButton(text).apply {
        margin = Insets(1, 6, 1, 6)
        isFocusable = false
        addActionListener { month = month.plusMonths(months); fill() }
    }

    val header = JPanel(BorderLayout(4, 0)).apply {
        add(JPanel(FlowLayout(FlowLayout.LEFT, 2, 0)).apply { add(nav("«", -12)); add(nav("‹", -1)) }, BorderLayout.WEST)
        add(title, BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.RIGHT, 2, 0)).apply { add(nav("›", 1)); add(nav("»", 12)) }, BorderLayout.EAST)
    }
    val todayButton = JButton(t("input.today")).apply {
        isFocusable = false
        addActionListener { popup.isVisible = false; onPick(today) }
    }
    popup.add(JPanel(BorderLayout(0, 4)).apply {
        border = BorderFactory.createEmptyBorder(6, 6, 6, 6)
        add(header, BorderLayout.NORTH)
        add(grid, BorderLayout.CENTER)
        add(todayButton, BorderLayout.SOUTH)
        preferredSize = Dimension(280, 250)
    })
    fill()
    popup.show(anchor, 0, anchor.height)
}

/** Подходящее поле ввода по описанию столбца таблицы. */
fun valueInputFor(info: ColumnInfo, compact: Boolean = false): ValueInput = when (info.baseType.uppercase()) {
    "SMALLINT", "INTEGER", "BIGINT", "INT128" -> NumberInput(NumberInput.Kind.INTEGER)
    "NUMERIC", "DECIMAL" -> NumberInput(NumberInput.Kind.FIXED, info.precision, info.scale)
    "FLOAT", "DOUBLE PRECISION", "DECFLOAT" -> NumberInput(NumberInput.Kind.FLOAT)
    "DATE" -> DateInput(withTime = false, compact = compact)
    "TIMESTAMP" -> if (compact) DateTimeInput() else DateInput(withTime = true)
    "TIME" -> TimeInput()
    "BOOLEAN" -> BoolInput()
    "CHAR", "VARCHAR" -> TextInput(info.length)
    "BLOB" -> if (info.subType == 1) MemoInput() else DisabledInput(t("input.binary"))
    else -> if (info.baseType.contains("TIME ZONE", true) || info.typeText.contains("[")) DisabledInput(t("input.unsupported")) else TextInput(null)
}

/** Строка формы: подпись, поле ввода и, если нужно, кнопка рядом (выбор из связанной таблицы). */
class FormRow(val label: String, val required: Boolean, val input: ValueInput, val extra: JComponent? = null)

/**
 * Окно формы ввода: поля в столбик на всю ширину, прокрутка только по вертикали, внизу полоса-разделитель и кнопки «ОК» и «Отмена».
 * Возвращает true, если нажали «ОК».
 */
object FormDialog {
    fun show(owner: Component?, title: String, rows: List<FormRow>): Boolean {
        val (dialog, accepted) = create(owner, title, rows)
        dialog.isVisible = true
        return accepted()
    }

    /** Окно формы без показа и признак, что нажали «ОК» (для показа и для автоматических проверок). */
    internal fun create(owner: Component?, title: String, rows: List<FormRow>): Pair<JDialog, () -> Boolean> {
        val window = owner?.let { SwingUtilities.getWindowAncestor(it) ?: it as? java.awt.Window }
        val dialog = JDialog(Ui.modalOwner(window), title, java.awt.Dialog.ModalityType.APPLICATION_MODAL)
        var accepted = false
        val form = JPanel(GridBagLayout()).apply { border = BorderFactory.createEmptyBorder(10, 14, 10, 14) }
        rows.forEachIndexed { i, r ->
            val label = JLabel(if (r.required) "${r.label} *" else r.label).apply { if (r.required) font = font.deriveFont(java.awt.Font.BOLD) }
            form.add(label, GridBagConstraints().apply { gridx = 0; gridy = i; anchor = GridBagConstraints.NORTHWEST; insets = Insets(5, 0, 5, 12) })
            form.add(r.input.component, GridBagConstraints().apply {
                gridx = 1; gridy = i; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; anchor = GridBagConstraints.WEST; insets = Insets(3, 0, 3, 0)
            })
            r.extra?.let { form.add(it, GridBagConstraints().apply { gridx = 2; gridy = i; anchor = GridBagConstraints.NORTHWEST; insets = Insets(3, 6, 3, 0) }) }
        }
        val scroll = JScrollPane(form, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER).apply {
            border = BorderFactory.createEmptyBorder()
            viewport.border = null
            verticalScrollBar.unitIncrement = 24
        }
        val ok = JButton(t("common.ok")).apply { addActionListener { accepted = true; dialog.dispose() } }
        val cancel = JButton(t("common.cancel")).apply { addActionListener { dialog.dispose() } }
        val bottom = JPanel(BorderLayout()).apply {
            add(JSeparator(), BorderLayout.NORTH)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 8, 8)).apply { add(ok); add(cancel) }, BorderLayout.CENTER)
        }
        dialog.contentPane.layout = BorderLayout()
        dialog.contentPane.add(scroll, BorderLayout.CENTER)
        dialog.contentPane.add(bottom, BorderLayout.SOUTH)
        dialog.rootPane.defaultButton = ok
        dialog.rootPane.inputMap.put(KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), "close")
        dialog.rootPane.actionMap.put("close", object : AbstractAction() { override fun actionPerformed(e: java.awt.event.ActionEvent) = dialog.dispose() })
        val ownerHeight = window?.height ?: 700
        // ширина по содержимому (подписи и кнопки справа не обрезаются), но не шире экрана
        val screen = java.awt.Toolkit.getDefaultToolkit().screenSize.width
        val width = (form.preferredSize.width + 60).coerceIn(620, (screen * 0.9).toInt())
        dialog.setSize(width, minOf(660, ownerHeight - 40).coerceAtMost(110 + rows.size * 40).coerceAtLeast(240))
        dialog.setLocationRelativeTo(window)
        SwingUtilities.invokeLater { rows.firstOrNull()?.input?.focusTarget?.requestFocusInWindow() }
        return dialog to { accepted }
    }
}
