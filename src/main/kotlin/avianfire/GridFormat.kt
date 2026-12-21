package avianfire

import java.awt.Color
import java.awt.Component
import java.awt.Font
import java.math.BigDecimal
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAccessor
import java.util.Locale
import javax.swing.JTable
import javax.swing.SwingConstants
import javax.swing.table.DefaultTableCellRenderer

/** Форматирование значений таблицы по [GridSettings]; шаблоны с ошибкой заменяются шаблонами по умолчанию. */
class GridFormat(private val s: GridSettings, language: String) {
    private val symbols = DecimalFormatSymbols.getInstance(Locale.forLanguageTag(language))
    private val defaults = GridSettings()
    private val intFormat = decimal(s.intFormat, defaults.intFormat)
    private val decExact = decimal(s.decFormat, defaults.decFormat)
    private val decFormat = (decExact.clone() as DecimalFormat).also { it.maximumFractionDigits = maxOf(it.minimumFractionDigits, s.maxFraction.coerceIn(0, 30)) }
    /** Число целиком, без округления: для подсказки к ячейке (знаков после запятой сколько есть у значения, но не меньше, чем по шаблону). */
    private val exactFormat = (decExact.clone() as DecimalFormat).also { it.maximumFractionDigits = 340 }
    private val scaled = HashMap<Int, DecimalFormat>()
    private val dateTime = pattern(s.dateTimeFormat, defaults.dateTimeFormat)
    private val date = pattern(s.dateFormat, defaults.dateFormat)
    private val time = pattern(s.timeFormat, defaults.timeFormat)
    val nullText: String = s.nullText
    val nullColor: Color = DefaultEditorColors.parse(s.nullColor, defaults.nullColor)
    val notNullBold: Boolean = s.notNullBold
    val stringWidth: Int = s.stringWidth

    private fun decimal(pattern: String, fallback: String) =
        try { DecimalFormat(pattern, symbols) } catch (_: Exception) { DecimalFormat(fallback, symbols) }

    private fun pattern(pattern: String, fallback: String) =
        try { DateTimeFormatter.ofPattern(pattern) } catch (_: Exception) { DateTimeFormatter.ofPattern(fallback) }

    private fun withScale(scale: Int) = scaled.getOrPut(scale) {
        (intFormat.clone() as DecimalFormat).also { it.minimumFractionDigits = scale; it.maximumFractionDigits = scale }
    }

    fun integer(n: Long): String = intFormat.format(n)

    /** Среднее: число знаков после запятой по шаблону дробных чисел. */
    fun average(v: BigDecimal): String = decExact.format(v)

    /** Текст значения (не NULL) для показа в ячейке. */
    fun text(col: GridColumn, v: Any): String = try {
        when (col.kind) {
            ColType.INT -> intFormat.format(v)
            ColType.DEC -> when {
                v is BigDecimal && s.useScale && col.fixedScale -> withScale(v.scale().coerceAtLeast(0)).format(v)
                v is BigDecimal && col.fixedScale && col.scale == 0 -> intFormat.format(v)
                v is Number -> decFormat.format(v)
                else -> v.toString()
            }
            ColType.TIMESTAMP -> temporal(v)?.let { dateTime.format(it) } ?: v.toString()
            ColType.DATE -> temporal(v)?.let { date.format(it) } ?: v.toString()
            ColType.TIME -> temporal(v)?.let { time.format(it) } ?: v.toString()
            ColType.BOOL -> v.toString().uppercase()
            else -> v.toString()
        }
    } catch (_: Exception) {
        v.toString()
    }

    /**
     * Число ячейки целиком, без округления (подсказка при наведении); null, если это не число с дробной частью или показанный текст
     * уже совпадает с полным значением. У `DOUBLE` это самое короткое десятичное представление двоичного значения, например `998438.4` вместо `998438.3999999999`
     * там, где оно есть; если значение и правда такое, оно показывается как есть.
     */
    fun exact(col: GridColumn, v: Any): String? = try {
        if (col.kind != ColType.DEC) null
        else {
            val full = when (v) {
                // свои знаки у самого значения: сколько их записано, столько и показывается
                is BigDecimal -> withScale(v.scale().coerceAtLeast(0)).format(v)
                is Double -> if (v.isNaN() || v.isInfinite()) null else exactFormat.format(BigDecimal(v.toString()))
                is Float -> if (v.isNaN() || v.isInfinite()) null else exactFormat.format(BigDecimal(v.toString()))
                else -> null
            }
            full?.takeIf { it != text(col, v) }
        }
    } catch (_: Exception) {
        null
    }

    /** Значение ячейки в виде, пригодном для сравнения с введённым пользователем (числа: BigDecimal, даты: java.time, остальное: текст). */
    fun comparable(col: GridColumn, v: Any): Comparable<Any>? = try {
        @Suppress("UNCHECKED_CAST")
        when (col.kind) {
            ColType.INT, ColType.DEC -> when (v) {
                is BigDecimal -> v
                is java.math.BigInteger -> BigDecimal(v)
                is Double -> BigDecimal.valueOf(v)
                is Float -> BigDecimal.valueOf(v.toDouble())
                is Number -> BigDecimal.valueOf(v.toLong())
                else -> null
            }
            ColType.DATE -> (temporal(v) as? java.time.LocalDate) ?: (temporal(v) as? java.time.LocalDateTime)?.toLocalDate()
            ColType.TIME -> (temporal(v) as? java.time.LocalTime) ?: (temporal(v) as? java.time.LocalDateTime)?.toLocalTime()
            ColType.TIMESTAMP -> (temporal(v) as? java.time.LocalDateTime) ?: (temporal(v) as? java.time.LocalDate)?.atStartOfDay()
            else -> v.toString().lowercase()
        } as Comparable<Any>?
    } catch (_: Exception) {
        null
    }

    /** Разбирает текст, введённый пользователем, в то же представление, что и [comparable]; null, если текст не подходит столбцу. */
    fun parse(col: GridColumn, input: String): Comparable<Any>? {
        val text = input.trim()
        @Suppress("UNCHECKED_CAST")
        return try {
            when (col.kind) {
                ColType.INT, ColType.DEC -> BigDecimal(text.replace(",", ".").replace("\u00A0", "").replace(" ", ""))
                ColType.DATE -> firstOf(text, listOf(date, DateTimeFormatter.ISO_LOCAL_DATE)) { java.time.LocalDate.parse(text, it) }
                ColType.TIME -> firstOf(text, listOf(time, DateTimeFormatter.ISO_LOCAL_TIME)) { java.time.LocalTime.parse(text, it) }
                ColType.TIMESTAMP -> firstOf(text, listOf(dateTime, DateTimeFormatter.ISO_LOCAL_DATE_TIME, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))) { java.time.LocalDateTime.parse(text, it) }
                    ?: firstOf(text, listOf(date, DateTimeFormatter.ISO_LOCAL_DATE)) { java.time.LocalDate.parse(text, it).atStartOfDay() }
                else -> text.lowercase()
            } as Comparable<Any>?
        } catch (_: Exception) {
            null
        }
    }

    private fun <T> firstOf(text: String, formats: List<DateTimeFormatter>, parse: (DateTimeFormatter) -> T): T? {
        for (f in formats) try { return parse(f) } catch (_: Exception) { }
        return null
    }

    /** Текст ячейки для поиска подстроки: даты в отображаемом виде, остальное как значение. */
    fun searchText(col: GridColumn, v: Any): String = when (col.kind) {
        ColType.DATE, ColType.TIME, ColType.TIMESTAMP -> text(col, v)
        else -> v.toString()
    }

    private fun temporal(v: Any): TemporalAccessor? = when (v) {
        is java.sql.Timestamp -> v.toLocalDateTime()
        is java.sql.Date -> v.toLocalDate()
        is java.sql.Time -> v.toLocalTime()
        is TemporalAccessor -> v
        else -> null
    }

    companion object {
        private var cached: Pair<Settings, GridFormat>? = null

        /** Формат по текущим настройкам; пересоздаётся, когда настройки применены заново. */
        fun current(): GridFormat {
            val settings = SettingsStore.current
            cached?.let { if (it.first === settings) return it.second }
            return GridFormat(settings.grid, settings.language).also { cached = settings to it }
        }
    }
}

/** Отрисовка ячеек результата: форматы по типу, выравнивание чисел, NULL цветом, поля NOT NULL жирным. */
class GridRenderer(private val highlight: () -> String = { "" }) : DefaultTableCellRenderer() {
    private var needle = ""
    private var boldBase: Font? = null
    private var bold: Font? = null

    override fun getTableCellRendererComponent(table: JTable, value: Any?, selected: Boolean, focus: Boolean, row: Int, column: Int): Component {
        val model = table.model as? GridColumns
        val col = model?.columns?.getOrNull(table.convertColumnIndexToModel(column))
        val f = GridFormat.current()
        super.getTableCellRendererComponent(table, null, selected, focus, row, column)
        if (col == null) {
            text = value?.toString().orEmpty()
            return this
        }
        // setForeground у DefaultTableCellRenderer запоминает цвет как цвет невыделенных ячеек, поэтому его нужно возвращать явно
        needle = if (value == null) "" else highlight()
        if (value == null) {
            text = f.nullText
            foreground = f.nullColor
        } else {
            text = f.text(col, value)
            if (!selected) foreground = table.foreground
        }
        horizontalAlignment = if (col.kind.numeric) SwingConstants.RIGHT else SwingConstants.LEFT
        font = if (col.notNull && f.notNullBold) boldOf(table.font) else table.font
        return this
    }

    /** Найденный быстрым поиском текст отмечается полупрозрачным маркером поверх ячейки. */
    override fun paintComponent(g: java.awt.Graphics) {
        super.paintComponent(g)
        val t = text
        if (needle.isEmpty() || t.isNullOrEmpty()) return
        var i = t.indexOf(needle, 0, ignoreCase = true)
        if (i < 0) return
        val fm = getFontMetrics(font)
        val x0 = if (horizontalAlignment == SwingConstants.RIGHT) width - insets.right - fm.stringWidth(t) else insets.left
        g.color = Color(255, 214, 0, 130)
        while (i >= 0) {
            g.fillRect(x0 + fm.stringWidth(t.substring(0, i)), 2, fm.stringWidth(t.substring(i, i + needle.length)), height - 4)
            i = t.indexOf(needle, i + needle.length, ignoreCase = true)
        }
    }

    private fun boldOf(base: Font): Font {
        if (boldBase != base) { boldBase = base; bold = base.deriveFont(Font.BOLD) }
        return bold!!
    }
}
