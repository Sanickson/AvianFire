package avianfire

import java.io.OutputStream
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** С какими строками работает выгрузка. */
/** FULL: все строки запроса до конца: загруженные и затем непрочитанные из открытого курсора, которые читаются прямо во время записи ([RowTail]). */
enum class ExportScope { CURRENT, SELECTED, ALL, FULL }

/**
 * Непрочитанный остаток запроса: строки берутся из открытого курсора по одной во время записи, в таблицу не добавляются.
 * [read] вызывается из потока записи и возвращает null, когда строк больше нет; [cancelRead] прерывает запрос с любого потока;
 * [finishRead] вызывается в потоке интерфейса после записи (курсор закрывается), его параметр: остаток прочитан до конца.
 */
class RowTail(private val read: () -> Array<Any?>?, private val cancelRead: () -> Unit, private val finishRead: (ended: Boolean) -> Unit) {
    @Volatile private var ended = false

    fun next(): Array<Any?>? = read().also { if (it == null) ended = true }
    fun cancel() = cancelRead()
    fun finish() = finishRead(ended)

    /** Те же строки с выбором и порядком столбцов по [columns] (номера столбцов модели). */
    fun mapped(columns: List<Int>) = RowTail({ next()?.let { r -> Array(columns.size) { r[columns[it]] } } }, cancelRead, finishRead)
}

/**
 * Что выгружается: столбцы в порядке на экране и значения строк в том же порядке. У выгрузки «до конца» после [rows] идёт остаток
 * запроса ([openTail]): его читают по ходу записи ([sequence]), поэтому число строк заранее неизвестно ([hasTail]).
 */
class ExportData(val columns: List<GridColumn>, val rows: List<Array<Any?>>, private val openTail: (() -> RowTail?)? = null) {
    private var tail: RowTail? = null
    val hasTail: Boolean get() = openTail != null

    /** Открывает остаток запроса (в потоке интерфейса, перед записью); без него выгружаются только [rows]. */
    fun open() { if (tail == null) tail = openTail?.invoke() }
    fun cancel() { tail?.cancel() }

    /** Закрывает остаток запроса (в потоке интерфейса, после записи, успешной или нет). */
    fun close() { tail?.finish(); tail = null }

    /** Все строки по порядку: сначала загруженные, затем остаток запроса. */
    fun sequence(): Sequence<Array<Any?>> = sequence {
        yieldAll(rows)
        val t = tail
        if (t != null) while (true) yield(t.next() ?: break)
    }

    /** Все строки в памяти: для приёмников, которым нужен список целиком (текст, HTML и JSON в буфер обмена). */
    fun drained(cancelled: () -> Boolean, progress: (Int) -> Unit): ExportData {
        val all = ArrayList<Array<Any?>>()
        sequence().forEachIndexed { i, r ->
            if (i % 1000 == 0) { progress(i); if (cancelled()) throw java.util.concurrent.CancellationException() }
            all.add(r)
        }
        return ExportData(columns, all)
    }
}

/** Как записывать значения в текстовых форматах (CSV, текст, HTML); Excel и JSON пишут значения с типами. */
class ExportFormats(
    var dateTime: String = SettingsStore.current.grid.dateTimeFormat,
    var date: String = SettingsStore.current.grid.dateFormat,
    var time: String = SettingsStore.current.grid.timeFormat,
    var decimalSeparator: Char = ',',
) {
    private fun pattern(p: String, fallback: DateTimeFormatter) = try { DateTimeFormatter.ofPattern(p) } catch (_: Exception) { fallback }
    private val dtf = pattern(dateTime, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
    private val df = pattern(date, DateTimeFormatter.ISO_LOCAL_DATE)
    private val tf = pattern(time, DateTimeFormatter.ISO_LOCAL_TIME)

    /** Значение для текстового вывода: числа без разделителей групп, даты по шаблонам, NULL пустой строкой. */
    fun text(col: GridColumn, v: Any?): String = when (v) {
        null -> ""
        is BigDecimal -> number(v.toPlainString())
        is Double -> if (v.isFinite()) number(BigDecimal.valueOf(v).toPlainString()) else v.toString()
        is Float -> if (v.isFinite()) number(BigDecimal.valueOf(v.toDouble()).toPlainString()) else v.toString()
        is java.sql.Timestamp -> dtf.format(v.toLocalDateTime())
        is java.sql.Date -> df.format(v.toLocalDate())
        is java.sql.Time -> tf.format(v.toLocalTime())
        is LocalDateTime -> dtf.format(v)
        is LocalDate -> df.format(v)
        is LocalTime -> tf.format(v)
        is Boolean -> if (v) "TRUE" else "FALSE"
        else -> v.toString()
    }

    private fun number(plain: String) = if (decimalSeparator == '.') plain else plain.replace('.', decimalSeparator)
}

/** Записывает выгрузку; [cancelled] проверяется по ходу работы, при отмене бросается [java.util.concurrent.CancellationException]. */
object GridExport {
    private fun check(cancelled: () -> Boolean, i: Int, progress: (Int) -> Unit = {}) {
        if (i % 1000 == 0) {
            progress(i)
            if (cancelled()) throw java.util.concurrent.CancellationException()
        }
    }

    // ---------- CSV ----------

    fun csv(data: ExportData, out: java.io.Writer, delimiter: Char, header: Boolean, formats: ExportFormats, cancelled: () -> Boolean = { false }, progress: (Int) -> Unit = {}): Int {
        fun cell(s: String) = if (s.any { it == delimiter || it == '"' || it == '\n' || it == '\r' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
        if (header) out.write(data.columns.joinToString(delimiter.toString()) { cell(it.label) } + "\r\n")
        var n = 0
        data.sequence().forEachIndexed { i, row ->
            check(cancelled, i, progress)
            out.write(data.columns.indices.joinToString(delimiter.toString()) { cell(formats.text(data.columns[it], row[it])) })
            out.write("\r\n")
            n = i + 1
        }
        return n
    }

    // ---------- буфер обмена: текст, HTML, JSON ----------

    class TextOptions(var header: Boolean = true, var plainControl: Boolean = false, var quoteStrings: Boolean = false, var crlf: Boolean = false)

    fun text(data: ExportData, o: TextOptions, formats: ExportFormats): String {
        val eol = if (o.crlf) "\r\n" else "\n"
        fun cell(col: GridColumn, v: Any?): String {
            var s = formats.text(col, v)
            if (o.plainControl) s = s.map { if (it.isISOControl()) ' ' else it }.joinToString("")
            else s = s.replace("\t", " ")
            return if (o.quoteStrings && col.kind == ColType.TEXT && v != null) "\"" + s.replace("\"", "\"\"") + "\"" else s
        }
        return buildString {
            if (o.header) append(data.columns.joinToString("\t") { it.label }).append(eol)
            data.rows.forEachIndexed { i, row ->
                if (i > 0) append(eol)
                append(data.columns.indices.joinToString("\t") { cell(data.columns[it], row[it]) })
            }
        }
    }

    private fun html(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\n", "<br>")

    fun html(data: ExportData, header: Boolean, formats: ExportFormats): String = buildString {
        append("<table border=\"1\" cellspacing=\"0\" cellpadding=\"3\">\n")
        if (header) append("<thead><tr>").append(data.columns.joinToString("") { "<th>${html(it.label)}</th>" }).append("</tr></thead>\n")
        append("<tbody>\n")
        for (row in data.rows) {
            append("<tr>")
            data.columns.forEachIndexed { i, c ->
                val align = if (c.kind.numeric) " align=\"right\"" else ""
                append("<td$align>").append(html(formats.text(c, row[i]))).append("</td>")
            }
            append("</tr>\n")
        }
        append("</tbody></table>")
    }

    private fun jsonString(s: String): String = buildString {
        append('"')
        for (ch in s) when {
            ch == '"' -> append("\\\"")
            ch == '\\' -> append("\\\\")
            ch == '\n' -> append("\\n")
            ch == '\r' -> append("\\r")
            ch == '\t' -> append("\\t")
            ch < ' ' -> append("\\u%04x".format(ch.code))
            else -> append(ch)
        }
        append('"')
    }

    private fun jsonValue(v: Any?): String = when (v) {
        null -> "null"
        is Boolean -> v.toString()
        is BigDecimal -> v.toPlainString()
        is Double -> if (v.isFinite()) BigDecimal.valueOf(v).toPlainString() else "null"
        is Float -> if (v.isFinite()) BigDecimal.valueOf(v.toDouble()).toPlainString() else "null"
        is Number -> v.toString()
        is java.sql.Timestamp -> jsonString(v.toLocalDateTime().toString())
        is java.sql.Date -> jsonString(v.toLocalDate().toString())
        is java.sql.Time -> jsonString(v.toLocalTime().toString())
        else -> jsonString(v.toString())
    }

    /** Массив объектов «столбец: значение»; числа и булевы значения с типами, даты по ISO, повторяющиеся имена столбцов получают номер. */
    fun json(data: ExportData, pretty: Boolean): String {
        val seen = HashMap<String, Int>()
        val names = data.columns.map { c -> val n = seen.merge(c.label, 1, Int::plus)!!; if (n == 1) c.label else "${c.label}_$n" }
        val nl = if (pretty) "\n" else ""
        val i1 = if (pretty) "  " else ""
        val i2 = if (pretty) "    " else ""
        return buildString {
            append("[").append(nl)
            data.rows.forEachIndexed { r, row ->
                append(i1).append("{").append(nl)
                names.forEachIndexed { i, n ->
                    append(i2).append(jsonString(n)).append(if (pretty) ": " else ":").append(jsonValue(row[i]))
                    if (i < names.size - 1) append(",")
                    append(nl)
                }
                append(i1).append("}")
                if (r < data.rows.size - 1) append(",")
                append(nl)
            }
            append("]")
        }
    }

    // ---------- Excel (xlsx) ----------

    private const val XML = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
    private val epoch = LocalDate.of(1899, 12, 30)

    private fun xml(s: String): String = buildString {
        for (ch in s) when {
            ch == '&' -> append("&amp;")
            ch == '<' -> append("&lt;")
            ch == '>' -> append("&gt;")
            ch == '"' -> append("&quot;")
            ch < ' ' && ch != '\n' && ch != '\t' && ch != '\r' -> Unit
            else -> append(ch)
        }
    }

    private fun letters(index: Int): String {
        var n = index
        val sb = StringBuilder()
        do { sb.append('A' + n % 26); n = n / 26 - 1 } while (n >= 0)
        return sb.reverse().toString()
    }

    private fun serial(date: LocalDate) = ChronoUnit.DAYS.between(epoch, date).toDouble()
    private fun fraction(time: LocalTime) = time.toNanoOfDay() / 86_400_000_000_000.0

    /** Стили: 0 обычный, 1 заголовок, 2 дата и время, 3 дата, 4 время, дальше числа с фиксированным числом знаков по порядку [scales]. */
    private fun styles(scales: List<Int>): String = buildString {
        append(XML).append("<styleSheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">")
        val formats = listOf("dd.mm.yyyy hh:mm:ss", "dd.mm.yyyy", "hh:mm:ss") + scales.map { if (it <= 0) "0" else "0." + "0".repeat(it) }
        append("<numFmts count=\"${formats.size}\">")
        formats.forEachIndexed { i, f -> append("<numFmt numFmtId=\"${164 + i}\" formatCode=\"${xml(f)}\"/>") }
        append("</numFmts>")
        append("<fonts count=\"2\"><font><sz val=\"11\"/><name val=\"Calibri\"/></font><font><b/><sz val=\"11\"/><name val=\"Calibri\"/></font></fonts>")
        append("<fills count=\"2\"><fill><patternFill patternType=\"none\"/></fill><fill><patternFill patternType=\"gray125\"/></fill></fills>")
        append("<borders count=\"1\"><border><left/><right/><top/><bottom/><diagonal/></border></borders>")
        append("<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>")
        append("<cellXfs count=\"${2 + formats.size}\">")
        append("<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"/>")
        append("<xf numFmtId=\"0\" fontId=\"1\" fillId=\"0\" borderId=\"0\" xfId=\"0\" applyFont=\"1\"/>")
        formats.indices.forEach { append("<xf numFmtId=\"${164 + it}\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\" applyNumberFormat=\"1\"/>") }
        append("</cellXfs><cellStyles count=\"1\"><cellStyle name=\"Normal\" xfId=\"0\" builtinId=\"0\"/></cellStyles></styleSheet>")
    }

    /**
     * Книга Excel без сторонних библиотек: числа, даты, логические значения пишутся с типами, строки как текст.
     * Заголовок жирный, закреплён и с автофильтром. Целые больше 2^53 пишутся текстом, чтобы Excel не потерял цифры.
     */
    fun xlsx(data: ExportData, out: OutputStream, header: Boolean, cancelled: () -> Boolean = { false }, progress: (Int) -> Unit = {}): Int {
        val maxRows = 1_048_576 - if (header) 1 else 0
        require(data.hasTail || data.rows.size <= maxRows) { t("export.xlsx.tooMany", data.rows.size) }
        var count = 0
        val scales = data.columns.filter { it.fixedScale && it.scale > 0 }.map { it.scale }.distinct().sorted()
        // стили: 0 обычный, 1 заголовок, 2 дата и время, 3 дата, 4 время, затем числа с масштабом (индекс cellXfs = 2 + номер формата)
        fun styleOf(c: GridColumn, v: Any?): Int = when (v) {
            is java.sql.Timestamp, is LocalDateTime -> 2
            is java.sql.Date, is LocalDate -> 3
            is java.sql.Time, is LocalTime -> 4
            is BigDecimal -> if (c.fixedScale && c.scale > 0) 5 + scales.indexOf(c.scale) else 0
            else -> 0
        }
        ZipOutputStream(out).use { zip ->
            fun entry(name: String, body: (java.io.Writer) -> Unit) {
                zip.putNextEntry(ZipEntry(name))
                val w = java.io.BufferedWriter(java.io.OutputStreamWriter(zip, Charsets.UTF_8), 1 shl 16)
                body(w)
                w.flush()
                zip.closeEntry()
            }
            entry("[Content_Types].xml") {
                it.write(XML + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
                    "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>" +
                    "<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>" +
                    "<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/></Types>")
            }
            entry("_rels/.rels") {
                it.write(XML + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/></Relationships>")
            }
            entry("xl/workbook.xml") {
                it.write(XML + "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><sheets><sheet name=\"Data\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>")
            }
            entry("xl/_rels/workbook.xml.rels") {
                it.write(XML + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/><Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/></Relationships>")
            }
            entry("xl/styles.xml") { it.write(styles(scales)) }
            entry("xl/worksheets/sheet1.xml") { w ->
                w.write(XML + "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">")
                if (header) w.write("<sheetViews><sheetView workbookViewId=\"0\"><pane ySplit=\"1\" topLeftCell=\"A2\" activePane=\"bottomLeft\" state=\"frozen\"/></sheetView></sheetViews>")
                w.write("<cols>")
                data.columns.forEachIndexed { i, c ->
                    var width = c.label.length + 2
                    for (r in 0 until minOf(data.rows.size, 200)) width = maxOf(width, (data.rows[r][i]?.toString()?.length ?: 0) + 2)
                    w.write("<col min=\"${i + 1}\" max=\"${i + 1}\" width=\"${width.coerceIn(8, 60)}\" customWidth=\"1\"/>")
                }
                w.write("</cols><sheetData>")
                var rowNo = 0
                if (header) {
                    rowNo++
                    w.write("<row r=\"$rowNo\">")
                    data.columns.forEachIndexed { i, c -> w.write("<c r=\"${letters(i)}$rowNo\" t=\"inlineStr\" s=\"1\"><is><t>${xml(c.label)}</t></is></c>") }
                    w.write("</row>")
                }
                data.sequence().forEachIndexed { r, row ->
                    check(cancelled, r, progress)
                    require(r < maxRows) { t("export.xlsx.tooMany", r + 1) }
                    count = r + 1
                    rowNo++
                    w.write("<row r=\"$rowNo\">")
                    data.columns.forEachIndexed { i, c ->
                        val ref = "${letters(i)}$rowNo"
                        when (val v = row[i]) {
                            null -> Unit
                            is Boolean -> w.write("<c r=\"$ref\" t=\"b\"><v>${if (v) 1 else 0}</v></c>")
                            is Int, is Short, is Byte -> w.write("<c r=\"$ref\"><v>$v</v></c>")
                            is Long -> if (kotlin.math.abs(v) > 9_007_199_254_740_992L) w.write("<c r=\"$ref\" t=\"inlineStr\"><is><t>$v</t></is></c>") else w.write("<c r=\"$ref\"><v>$v</v></c>")
                            is java.math.BigInteger -> w.write(if (v.bitLength() > 52) "<c r=\"$ref\" t=\"inlineStr\"><is><t>$v</t></is></c>" else "<c r=\"$ref\"><v>$v</v></c>")
                            is BigDecimal -> w.write("<c r=\"$ref\" s=\"${styleOf(c, v)}\"><v>${v.toPlainString()}</v></c>")
                            is Double -> if (v.isFinite()) w.write("<c r=\"$ref\"><v>${BigDecimal.valueOf(v).toPlainString()}</v></c>")
                            is Float -> if (v.isFinite()) w.write("<c r=\"$ref\"><v>${BigDecimal.valueOf(v.toDouble()).toPlainString()}</v></c>")
                            is java.sql.Timestamp -> w.write("<c r=\"$ref\" s=\"2\"><v>${BigDecimal.valueOf(serial(v.toLocalDateTime().toLocalDate()) + fraction(v.toLocalDateTime().toLocalTime())).toPlainString()}</v></c>")
                            is LocalDateTime -> w.write("<c r=\"$ref\" s=\"2\"><v>${BigDecimal.valueOf(serial(v.toLocalDate()) + fraction(v.toLocalTime())).toPlainString()}</v></c>")
                            is java.sql.Date -> w.write("<c r=\"$ref\" s=\"3\"><v>${serial(v.toLocalDate()).toLong()}</v></c>")
                            is LocalDate -> w.write("<c r=\"$ref\" s=\"3\"><v>${serial(v).toLong()}</v></c>")
                            is java.sql.Time -> w.write("<c r=\"$ref\" s=\"4\"><v>${BigDecimal.valueOf(fraction(v.toLocalTime())).toPlainString()}</v></c>")
                            is LocalTime -> w.write("<c r=\"$ref\" s=\"4\"><v>${BigDecimal.valueOf(fraction(v)).toPlainString()}</v></c>")
                            else -> w.write("<c r=\"$ref\" t=\"inlineStr\"><is><t xml:space=\"preserve\">${xml(v.toString().take(32_767))}</t></is></c>")
                        }
                    }
                    w.write("</row>")
                }
                w.write("</sheetData>")
                if (header && data.columns.isNotEmpty()) w.write("<autoFilter ref=\"A1:${letters(data.columns.size - 1)}${rowNo.coerceAtLeast(1)}\"/>")
                w.write("</worksheet>")
            }
        }
        return count
    }
}
