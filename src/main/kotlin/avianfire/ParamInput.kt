package avianfire

import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridLayout
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.math.BigDecimal
import java.math.BigInteger
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.ResolverStyle
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JFormattedTextField
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JTextField
import javax.swing.SwingConstants
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.text.AttributeSet
import javax.swing.text.DocumentFilter
import javax.swing.text.MaskFormatter
import javax.swing.text.PlainDocument

/** Тип значения параметра для ввода: определяется по реальному типу поля (в том числе через домен или колонку таблицы). */
enum class ValueKind { INTEGER, DECIMAL, FLOAT, DATE, TIME, TIMESTAMP, BOOLEAN, TEXT }

/** Как вводить и проверять значение: [bits] разрядность целого, [precision] и [scale] для NUMERIC/DECIMAL, [maxLength] для строк. */
class InputSpec(val kind: ValueKind, val bits: Int = 0, val precision: Int? = null, val scale: Int = 0, val maxLength: Int? = null)

/** Поле ввода значения параметра, подходящее его типу: числа без букв, дата с маской и календарём, время, логический тип. */
class ParamEditor(private val spec: InputSpec) {
    val component: JComponent
    private val listeners = ArrayList<() -> Unit>()
    private val enterListeners = ArrayList<() -> Unit>()
    private val textFields = ArrayList<JTextField>()
    private var comboBox: JComboBox<String>? = null

    private var dateField: JFormattedTextField? = null
    private var timeField: JFormattedTextField? = null

    private companion object {
        val DATE_UI = DateTimeFormatter.ofPattern("dd.MM.uuuu").withResolverStyle(ResolverStyle.STRICT)
        val TIME_UI = DateTimeFormatter.ofPattern("HH:mm:ss").withResolverStyle(ResolverStyle.STRICT)
        const val DATE_EMPTY = "__.__.____"
        const val TIME_EMPTY = "__:__:__"
    }

    init {
        component = when (spec.kind) {
            ValueKind.INTEGER -> filtered(Regex("[+-]?\\d*"), 15, normalize = ::numberText)
            ValueKind.DECIMAL -> filtered(Regex("[+-]?\\d*[.,]?\\d*"), 15, normalize = ::numberText) { text -> spec.scale > 0 || !text.contains(Regex("[.,]")) }
            ValueKind.FLOAT -> filtered(Regex("[+-]?\\d*[.,]?\\d*([eE][+-]?\\d*)?"), 15, normalize = ::numberText)
            ValueKind.TEXT -> filtered(null, 15, spec.maxLength, ::lineText)
            ValueKind.BOOLEAN -> JComboBox(arrayOf("TRUE", "FALSE")).also { comboBox = it; it.addActionListener { fire() } }
            ValueKind.DATE -> dateWithPicker().first
            ValueKind.TIME -> masked("##:##:##", TIME_EMPTY).also { timeField = it }
            ValueKind.TIMESTAMP -> {
                val (panel, _) = dateWithPicker()
                panel.add(masked("##:##:##", TIME_EMPTY).also { timeField = it })
                panel
            }
        }
    }

    private fun fire() = listeners.toList().forEach { it() }

    /** Пусто ли поле (маска без цифр тоже пусто); текст и логический тип пустыми не считаются. */
    fun isEmpty(): Boolean = when (spec.kind) {
        ValueKind.TEXT, ValueKind.BOOLEAN -> false
        ValueKind.DATE -> raw(dateField, DATE_EMPTY).isEmpty()
        ValueKind.TIME -> raw(timeField, TIME_EMPTY).isEmpty()
        ValueKind.TIMESTAMP -> raw(dateField, DATE_EMPTY).isEmpty() && raw(timeField, TIME_EMPTY).isEmpty()
        else -> textFields.firstOrNull()?.text.isNullOrEmpty()
    }

    /** Вызывается при любой правке значения пользователем. */
    fun onEdited(l: () -> Unit) { listeners += l }

    fun onEnter(l: () -> Unit) { enterListeners += l }

    /** Все вложенные компоненты ввода (для обработчиков мыши и фокуса). */
    fun inputs(): List<Component> = textFields + listOfNotNull(comboBox)

    private fun watch(field: JTextField) {
        textFields += field
        field.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = fire()
            override fun removeUpdate(e: DocumentEvent) = fire()
            override fun changedUpdate(e: DocumentEvent) = Unit
        })
        field.addActionListener { enterListeners.toList().forEach { it() } }
    }

    /** Число из буфера обмена: пробелы по краям и внутри (разделители тысяч, перевод строки) убираются. */
    private fun numberText(s: String) = s.filter { !it.isWhitespace() && it != '\u00a0' }

    /** Текст из буфера обмена в однострочное поле: переводы строк в конце убираются, остальные становятся пробелами. */
    private fun lineText(s: String) = s.replace(Regex("[\\r\\n]+$"), "").replace(Regex("[\\r\\n]+"), " ")

    private fun filtered(pattern: Regex?, columns: Int, maxLength: Int? = null, normalize: (String) -> String = { it }, extra: (String) -> Boolean = { true }): JTextField {
        val field = JTextField(columns)
        (field.document as PlainDocument).documentFilter = object : DocumentFilter() {
            private fun ok(result: String) = (maxLength == null || result.length <= maxLength) && (pattern == null || pattern.matches(result)) && extra(result)

            /** Вставляемый текст приводится к виду поля; не помещающийся в длину хвост отрезается (вставка не пропадает целиком). */
            private fun fit(current: String, removed: Int, added: String): String {
                val clean = normalize(added)
                val room = if (maxLength == null) Int.MAX_VALUE else (maxLength - (current.length - removed)).coerceAtLeast(0)
                return if (clean.length > room) clean.take(room) else clean
            }
            override fun insertString(fb: FilterBypass, offset: Int, string: String?, attr: AttributeSet?) {
                val current = fb.document.getText(0, fb.document.length)
                val s = fit(current, 0, string ?: return)
                if (s.isEmpty()) return
                if (ok(StringBuilder(current).insert(offset, s).toString())) super.insertString(fb, offset, s, attr)
            }
            override fun replace(fb: FilterBypass, offset: Int, length: Int, text: String?, attrs: AttributeSet?) {
                val current = fb.document.getText(0, fb.document.length)
                val s = fit(current, length, text ?: "")
                val result = StringBuilder(current).replace(offset, offset + length, s).toString()
                if (ok(result)) super.replace(fb, offset, length, s, attrs)
            }
        }
        watch(field)
        return field
    }

    private fun masked(mask: String, empty: String): JFormattedTextField {
        val formatter = MaskFormatter(mask).apply { placeholderCharacter = '_'; allowsInvalid = false; overwriteMode = true }
        val field = object : JFormattedTextField(formatter) {
            // дату и время из буфера обмена (в том числе в формате `2026-10-13 12:34:56`, как в таблицах результатов) принимает целиком
            override fun paste() { if (!pasteValue()) super.paste() }
        }
        field.columns = if (mask.length > 8) 10 else 8
        field.text = empty
        field.focusLostBehavior = JFormattedTextField.COMMIT
        watch(field)
        return field
    }

    private fun dateWithPicker(): Pair<JPanel, JFormattedTextField> {
        val field = masked("##.##.####", DATE_EMPTY)
        dateField = field
        val button = JButton("…").apply {
            toolTipText = t("param.pickDate")
            margin = java.awt.Insets(1, 6, 1, 6)
            isFocusable = false
            addActionListener {
                val initial = parseDate(field.text) ?: LocalDate.now()
                CalendarPopup(initial) { picked -> field.text = picked.format(DATE_UI); fire() }.show(this, 0, height)
            }
        }
        val panel = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
            isOpaque = false
            add(field); add(javax.swing.Box.createHorizontalStrut(4)); add(button); add(javax.swing.Box.createHorizontalStrut(6))
        }
        return panel to field
    }

    private fun parseDate(text: String): LocalDate? = try { LocalDate.parse(text, DATE_UI) } catch (_: Exception) { null }

    /** Дата в формате поля или ISO (`2026-10-13`, с временем после неё или без). */
    private fun parseAnyDate(text: String): LocalDate? = parseDate(text.trim().take(10)) ?: parseIsoDate(text)

    /** Вставляет из буфера обмена дату, время или то и другое; false, если в буфере не это (тогда обычная вставка). */
    private fun pasteValue(): Boolean {
        val text = runCatching { Toolkit.getDefaultToolkit().systemClipboard.getData(DataFlavor.stringFlavor) as String }.getOrNull()?.trim() ?: return false
        val parts = text.split(Regex("\\s+"), 2)
        val ok = when (spec.kind) {
            ValueKind.DATE -> parseAnyDate(parts[0]) != null
            ValueKind.TIME -> parseTime(text.take(8)) != null
            ValueKind.TIMESTAMP -> parseAnyDate(parts[0]) != null
            else -> false
        }
        if (!ok) return false
        setValue(text)
        fire()
        return true
    }

    private fun parseTime(text: String): LocalTime? = try { LocalTime.parse(text, TIME_UI) } catch (_: Exception) { null }

    fun setValue(value: String) {
        when (spec.kind) {
            ValueKind.BOOLEAN -> comboBox?.selectedItem = if (value.equals("false", true)) "FALSE" else "TRUE"
            ValueKind.DATE -> dateField?.text = parseAnyDate(value)?.format(DATE_UI) ?: DATE_EMPTY
            ValueKind.TIME -> timeField?.text = parseTime(value.trim().take(8))?.format(TIME_UI) ?: TIME_EMPTY
            ValueKind.TIMESTAMP -> {
                val parts = value.trim().split(Regex("\\s+"), 2)
                dateField?.text = parseAnyDate(parts[0])?.format(DATE_UI) ?: DATE_EMPTY
                timeField?.text = parts.getOrNull(1)?.let { parseTime(it.take(8)) }?.format(TIME_UI) ?: TIME_EMPTY
            }
            else -> textFields.firstOrNull()?.text = value
        }
    }

    private fun parseIsoDate(text: String): LocalDate? = try { LocalDate.parse(text.trim().take(10)) } catch (_: Exception) { null }

    private fun raw(field: JFormattedTextField?, empty: String): String = field?.text?.takeIf { it != empty }.orEmpty()

    /** Сообщение об ошибке ввода или null, если значение допустимо. */
    fun validate(): String? {
        val text = textFields.firstOrNull()?.text.orEmpty()
        return when (spec.kind) {
            ValueKind.TEXT, ValueKind.BOOLEAN -> null
            ValueKind.INTEGER -> {
                val v = text.takeIf { it.isNotEmpty() && it != "+" && it != "-" }?.let { runCatching { BigInteger(it.removePrefix("+")) }.getOrNull() }
                    ?: return t("param.err.required")
                val limit = BigInteger.ONE.shiftLeft(spec.bits - 1)
                if (v >= limit || v < limit.negate()) t("param.err.range", limit.negate(), limit - BigInteger.ONE) else null
            }
            ValueKind.DECIMAL -> {
                val v = text.replace(',', '.').takeIf { it.isNotEmpty() }?.let { runCatching { BigDecimal(it.removePrefix("+")) }.getOrNull() }
                    ?: return t("param.err.required")
                val intDigits = v.abs().toBigInteger().toString().let { if (it == "0") 0 else it.length }
                if (v.stripTrailingZeros().scale() > spec.scale) t("param.err.scale", spec.scale)
                else if (intDigits > (spec.precision ?: 18) - spec.scale) t("param.err.precision", spec.precision ?: 18, spec.scale) else null
            }
            ValueKind.FLOAT -> if (text.replace(',', '.').toDoubleOrNull() == null) t("param.err.required") else null
            ValueKind.DATE -> if (parseDate(raw(dateField, DATE_EMPTY)) == null) t("param.err.date") else null
            ValueKind.TIME -> if (parseTime(raw(timeField, TIME_EMPTY)) == null) t("param.err.time") else null
            ValueKind.TIMESTAMP -> when {
                parseDate(raw(dateField, DATE_EMPTY)) == null -> t("param.err.date")
                raw(timeField, TIME_EMPTY).isNotEmpty() && parseTime(raw(timeField, TIME_EMPTY)) == null -> t("param.err.time")
                else -> null
            }
        }
    }

    /** Значение для передачи серверу строкой (даты и числа в нейтральном формате). Вызывать после успешной [validate]. */
    fun sqlValue(): String = when (spec.kind) {
        ValueKind.BOOLEAN -> (comboBox?.selectedItem as? String ?: "TRUE").lowercase()
        ValueKind.DATE -> parseDate(raw(dateField, DATE_EMPTY))!!.toString()
        ValueKind.TIME -> raw(timeField, TIME_EMPTY)
        ValueKind.TIMESTAMP -> parseDate(raw(dateField, DATE_EMPTY))!!.toString() + " " + raw(timeField, TIME_EMPTY).ifEmpty { "00:00:00" }
        ValueKind.DECIMAL, ValueKind.FLOAT -> textFields.first().text.replace(',', '.').removePrefix("+")
        ValueKind.INTEGER -> textFields.first().text.removePrefix("+")
        ValueKind.TEXT -> textFields.first().text
    }

    fun focus() { (inputs().firstOrNull() as? JComponent)?.requestFocusInWindow() }
}

/** Календарь на месяц во всплывающем окне: стрелки листают месяцы, клик по дню выбирает дату. */
private class CalendarPopup(initial: LocalDate, private val picked: (LocalDate) -> Unit) : JPopupMenu() {
    private var month = initial.withDayOfMonth(1)
    private val title = JLabel("", SwingConstants.CENTER)
    private val grid = JPanel(GridLayout(0, 7, 2, 2))
    private val selected = initial

    init {
        border = BorderFactory.createEmptyBorder(6, 6, 6, 6)
        val header = JPanel(BorderLayout()).apply {
            add(JButton("◀").apply { isFocusable = false; addActionListener { month = month.minusMonths(1); fill() } }, BorderLayout.WEST)
            add(title, BorderLayout.CENTER)
            add(JButton("▶").apply { isFocusable = false; addActionListener { month = month.plusMonths(1); fill() } }, BorderLayout.EAST)
        }
        layout = BorderLayout(0, 4)
        add(header, BorderLayout.NORTH)
        add(grid, BorderLayout.CENTER)
        add(JButton(t("param.today")).apply { isFocusable = false; addActionListener { picked(LocalDate.now()); isVisible = false } }, BorderLayout.SOUTH)
        fill()
    }

    private fun fill() {
        title.text = month.month.getDisplayName(TextStyle.FULL_STANDALONE, Locale.forLanguageTag(SettingsStore.current.language)).replaceFirstChar { it.uppercase() } + " " + month.year
        grid.removeAll()
        for (d in listOf(java.time.DayOfWeek.MONDAY, java.time.DayOfWeek.TUESDAY, java.time.DayOfWeek.WEDNESDAY, java.time.DayOfWeek.THURSDAY, java.time.DayOfWeek.FRIDAY, java.time.DayOfWeek.SATURDAY, java.time.DayOfWeek.SUNDAY)) {
            grid.add(JLabel(d.getDisplayName(TextStyle.SHORT_STANDALONE, Locale.forLanguageTag(SettingsStore.current.language)), SwingConstants.CENTER).apply { foreground = java.awt.Color.GRAY })
        }
        repeat(month.dayOfWeek.value - 1) { grid.add(JLabel()) }
        for (day in 1..month.lengthOfMonth()) {
            val date = month.withDayOfMonth(day)
            grid.add(JButton(day.toString()).apply {
                isFocusable = false
                margin = java.awt.Insets(2, 2, 2, 2)
                preferredSize = Dimension(34, 26)
                if (date == selected) font = font.deriveFont(java.awt.Font.BOLD)
                if (date == LocalDate.now()) foreground = java.awt.Color(0x1A4FD6)
                addActionListener { picked(date); this@CalendarPopup.isVisible = false }
            })
        }
        grid.revalidate(); grid.repaint()
        pack()
    }
}
