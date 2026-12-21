package avianfire

import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Правила и хранимые функции замены rfunc против эталона `src/test/resources/rfunc-golden.tsv`: результаты самой библиотеки на сервере 2.5,
 * снятые тестом [RfuncDifferentialTest] (`build/rfunc-golden.tsv`; обновлять, когда меняются или добавляются правила). Здесь сервер 2.5 не нужен:
 * выражения и хранимые функции выполняются на временной базе Firebird 5 (`AVF_RFUNC_FB5_PATH`, пустая, в неё создаются функции `RFUNC_*`).
 */
class RfuncGoldenTest {
    private fun mac(s: String) = s.replace("NS", "cast(null as varchar(100))").replace("NI", "cast(null as integer)")
        .replace("ND", "cast(null as double precision)").replace("NT", "cast(null as timestamp)")

    /** [loose]: UDF SOFTROUND возвращает неокруглённое число с шумом в последнем знаке (0.6000000000000001), замена отдаёт его как есть: сравнение с точностью 1e-13 для любых чисел. */
    private fun same(a: String, b: String, loose: Boolean = false): Boolean {
        if (a == b) return true
        fun norm(v: String) = v.replace(Regex("(\\d{2}:\\d{2}:\\d{2})\\.0+$"), "$1")
        if (norm(a) == norm(b)) return true
        if (a != a.trim() || b != b.trim()) return false
        return try {
            val x = BigDecimal(a)
            val y = BigDecimal(b)
            x.compareTo(y) == 0 || ((loose || (x.precision() >= 12 && y.precision() >= 12)) && x.subtract(y).abs() <= x.abs().max(y.abs()).multiply(BigDecimal("1e-13")))
        } catch (_: NumberFormatException) { false }
    }

    @Test
    fun rulesMatchRecordedLibraryResults() {
        val path = System.getenv("AVF_RFUNC_FB5_PATH") ?: return println("RfuncGoldenTest skipped")
        val db = Db(ConnectionProfile(port = (System.getenv("AVF_RFUNC_FB5_PORT") ?: "3050").toInt(), path = path, password = "masterkey", charset = "WIN1251", engine = Engines.DEFAULT_ID))
        RfuncHelpers.names.forEach { n -> db.connection.createStatement().use { it.execute(RfuncHelpers.source(n)) } }
        val lines = RfuncGoldenTest::class.java.getResourceAsStream("/rfunc-golden.tsv")?.readBytes()?.toString(Charsets.UTF_8)?.lines()?.filter { it.isNotBlank() } ?: return println("RfuncGoldenTest skipped: no rfunc-golden.tsv")
        val bad = ArrayList<String>()
        for (line in lines) {
            val (call, expectedRaw) = line.split('\t', limit = 2)
            val expected = expectedRaw.replace("\\r", "\r").replace("\\n", "\n")
            val name = call.substringBefore('(').trim()
            val rewritten = UdfRewriter(RfuncRules.rules, FbVersion.V5_0).rewrite(call, setOf(name))
            if (rewritten.problems.isNotEmpty() || !rewritten.changed) { bad += "$call: нет замены ${rewritten.problems.firstOrNull()?.reason}"; continue }
            val got = try {
                db.connection.createStatement().use { st -> st.executeQuery("select ${rewritten.text} from rdb\$database").use { rs -> rs.next(); rs.getString(1) ?: "<NULL>" } }
            } catch (e: java.sql.SQLException) { "ERR " + e.message?.lineSequence()?.firstOrNull() }
            if (!same(expected, got, loose = name == "SOFTROUND")) bad += "$call => UDF=«$expected», замена=«$got»  [${rewritten.text}]"
        }
        // функции, которых нет в проверенной сборке rfunc: известные значения (EAN-13, EAN-8, UPC-A) и форма GUID
        fun eval(sql: String) = db.connection.createStatement().use { st -> st.executeQuery("select $sql from rdb\$database").use { rs -> rs.next(); rs.getString(1) } }
        for ((code, digit) in listOf("400638133393" to "1", "9638507" to "4", "03600029145" to "2", "4607001234567" to "-1")) {
            val got = eval("RFUNC_BCCHECKDIGIT('$code')")
            if (digit != "-1" && got != digit) bad += "BCCHECKDIGIT($code) = $got, ожидалось $digit"
        }
        if (eval("RFUNC_BCCHECKDIGIT('12a4')") != null || eval("RFUNC_BCCHECKDIGIT('')") != null) bad += "BCCHECKDIGIT на не цифры должен давать NULL"
        val guid = eval(UdfRewriter(RfuncRules.rules, FbVersion.V5_0).rewrite("CREATEGUID()", setOf("CREATEGUID")).text)!!
        if (!Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}").matches(guid)) bad += "CREATEGUID: «$guid» не похоже на GUID строчными"
        println("RfuncGoldenTest: ${lines.size} вызовов, расхождений ${bad.size}")
        assertTrue(bad.isEmpty(), bad.take(30).joinToString("\n"))
    }

    /** Альтернативы (выражения на встроенных функциях, годятся и для 2.5) против того же эталона: вызовы функций, у которых альтернатива есть. */
    /** Аргументы вызова `ИМЯ(a, b, ...)` по запятым верхнего уровня (скобки и строки в кавычках не делятся). */
    private fun topLevelArgs(call: String): List<String> {
        val body = call.substringAfter('(').substringBeforeLast(')')
        val out = ArrayList<String>()
        var depth = 0
        var quote = false
        val cur = StringBuilder()
        for (c in body) {
            when {
                c == '\'' -> { quote = !quote; cur.append(c) }
                quote -> cur.append(c)
                c == '(' -> { depth++; cur.append(c) }
                c == ')' -> { depth--; cur.append(c) }
                c == ',' && depth == 0 -> { out += cur.toString(); cur.setLength(0) }
                else -> cur.append(c)
            }
        }
        out += cur.toString()
        return out
    }

    private val NULL_DATE_FUNCTIONS = setOf(
        "EXTRACTYEAR", "EXTRACTMONTH", "EXTRACTDAY", "EXTRACTHOUR", "EXTRACTMINUTE", "EXTRACTSECOND", "EXTRACTDATE", "EXTRACTTIME", "DOW", "WEEK_DAY",
        "DAYSBETWEEN", "MINDATE", "MAXDATE", "DTEQUAL", "DTIF", "FIRSTDAYMONTH", "LASTDAYMONTH", "TIMETODOUBLE",
    )

    @Test
    fun alternativesMatchRecordedLibraryResults() {
        val path = System.getenv("AVF_RFUNC_FB5_PATH") ?: return println("RfuncGoldenTest.alternatives skipped")
        val db = Db(ConnectionProfile(port = (System.getenv("AVF_RFUNC_FB5_PORT") ?: "3050").toInt(), path = path, password = "masterkey", charset = "WIN1251", engine = Engines.DEFAULT_ID))
        val lines = RfuncGoldenTest::class.java.getResourceAsStream("/rfunc-golden.tsv")?.readBytes()?.toString(Charsets.UTF_8)?.lines()?.filter { it.isNotBlank() } ?: return println("RfuncGoldenTest skipped: no rfunc-golden.tsv")
        val bad = ArrayList<String>()
        var checked = 0
        for (line in lines) {
            val (call, expectedRaw) = line.split('\t', limit = 2)
            val expected = expectedRaw.replace("\\r", "\r").replace("\\n", "\n")
            val name = call.substringBefore('(').trim()
            val rule = RfuncRules.rules[name] ?: continue
            val template = rule.alternative?.template ?: continue
            // заведомо неточные альтернативы описаны в пояснениях: INCDATE и INCDATETIME без «последнего дня месяца» и ошибки времени, STRSTUFF без странной отрицательной длины
            if (name == "INCDATE" || name == "INCDATETIME") continue
            // NULL-дата: UDF считает её 17.11.1858 00:00:00, выражение даёт NULL (описано в пояснении альтернативы udf.alt.nullDate); RFUNC_* совпадает точно (первый тест)
            if (name in NULL_DATE_FUNCTIONS && Regex("cast\\(null as timestamp\\)").containsMatchIn(call)) continue
            // LASTDAYMONTH в декабре 9999 года и ENCODEDATE у границ диапазона: выражение выходит за диапазон дат (udf.alt.lastday, udf.alt.encodedate)
            if (name == "LASTDAYMONTH" && call.contains("9999-12-31")) continue
            // PAD*: пустой или NULL заполнитель и длина от 255 у выражения иные (пояснение udf.alt.expr.pad), RFUNC_PAD* совпадает с UDF (первый тест)
            if (name.endsWith("PADLEFT") || name.endsWith("PADRIGHT")) topLevelArgs(call).let { a ->
                val fill = a.getOrNull(2)?.trim().orEmpty()
                val n = a.getOrNull(1)?.trim()?.toIntOrNull()
                if (fill == "''" || fill.contains("null") || (n != null && n >= 255)) continue
            }
            if (name == "ENCODEDATE" && topLevelArgs(call).let { a -> a.getOrNull(2)?.trim().let { it == "0" || it == "9999" || it == "1" || it?.contains("null") == true } || a.getOrNull(0)?.trim() == "32" }) continue
            // SETBIT: альтернатива не трогает бит 31 (у UDF он знаковый, число становится отрицательным), биты 0..30 и вне 0..31 совпадают
            if (name == "SETBIT" && topLevelArgs(call).getOrNull(1)?.trim() == "31") continue
            if ((name == "STRSTUFF" || name == "LONGSTRSTUFF") && topLevelArgs(call).getOrNull(2)?.trim()?.startsWith("-") == true) continue
            val rewritten = UdfRewriter(RfuncRules.rules + (name to UdfTemplate.rule(name, rule.arity, template)), FbVersion.V5_0).rewrite(call, setOf(name))
            if (rewritten.problems.isNotEmpty() || !rewritten.changed) { bad += "$call: нет замены"; continue }
            checked++
            val got = try {
                db.connection.createStatement().use { st -> st.executeQuery("select ${rewritten.text} from rdb\$database").use { rs -> rs.next(); rs.getString(1) ?: "<NULL>" } }
            } catch (e: java.sql.SQLException) { "ERR " + e.message?.lineSequence()?.firstOrNull() }
            if (!same(expected, got)) bad += "$call => UDF=«$expected», альтернатива=«$got»  [${rewritten.text}]"
        }
        println("RfuncGoldenTest.alternatives: $checked вызовов, расхождений ${bad.size}")
        assertTrue(checked > 0 && bad.isEmpty(), bad.take(30).joinToString("\n"))
    }

    /**
     * Где UDF отвечает ошибкой (проверено на 2.5.9), хранимая функция бросает исключение RFUNC_ERROR: время суток в ENCODEDATETIME вне 0..86399 секунд
     * (24:00:00, 23:60:00, -1 секунда; а -1 час и 60 минут, 23:59:59 допустимы) и время суток INCDATETIME ниже 00:00:00 (с переходом через сутки вверх допустимо).
     */
    @Test
    fun helpersRaiseWhereTheUdfFails() {
        val path = System.getenv("AVF_RFUNC_FB5_PATH") ?: return println("RfuncGoldenTest.errors skipped")
        val db = Db(ConnectionProfile(port = (System.getenv("AVF_RFUNC_FB5_PORT") ?: "3050").toInt(), path = path, password = "masterkey", charset = "WIN1251", engine = Engines.DEFAULT_ID))
        RfuncHelpers.names.forEach { n -> db.connection.createStatement().use { it.execute(RfuncHelpers.source(n)) } }
        fun run(expr: String) = try {
            db.connection.createStatement().use { st -> st.executeQuery("select $expr from rdb\$database").use { rs -> rs.next(); rs.getString(1) } }
        } catch (e: java.sql.SQLException) { "ERR " + e.message.orEmpty() }
        val failing = listOf(
            "RFUNC_ENCODEDATETIME(15, 3, 2024, 24, 0, 0)", "RFUNC_ENCODEDATETIME(15, 3, 2024, 23, 59, 60)", "RFUNC_ENCODEDATETIME(15, 3, 2024, 23, 60, 0)",
            "RFUNC_ENCODEDATETIME(15, 3, 2024, 0, 0, -1)", "RFUNC_ENCODEDATETIME(15, 3, 2024, 1, -61, 0)", "RFUNC_ENCODEDATETIME(15, 3, 2024, 100, 0, 0)",
            "RFUNC_INCDATETIME(cast('2024-03-15 10:20:30' as timestamp), 0, 0, 0, -11, 0, 0)", "RFUNC_INCDATETIME(cast('2024-03-15 10:20:30' as timestamp), 1, 0, 0, 0, 0, -37231)",
            "RFUNC_INCDATETIME(cast('2024-03-15 00:00:00' as timestamp), 0, 0, 0, 0, 0, -1)", "RFUNC_INCDATETIME(cast('2024-03-15 10:20:30.5' as timestamp), 0, 0, 0, 0, 0, -37231)",
        )
        for (e in failing) assertTrue(run(e).let { it.startsWith("ERR") && "RFUNC_ERROR" in it }, "должно быть исключение: $e => ${run(e)}")
        val fine = listOf(
            "RFUNC_ENCODEDATETIME(15, 3, 2024, 23, 59, 59)", "RFUNC_ENCODEDATETIME(15, 3, 2024, -1, 60, 0)", "RFUNC_ENCODEDATETIME(15, 3, 2024, cast(null as integer), cast(null as integer), cast(null as integer))",
            "RFUNC_INCDATETIME(cast('2024-03-15 10:20:30' as timestamp), 0, 0, 0, 13, 40, 0)", "RFUNC_INCDATETIME(cast('2024-03-15 10:20:30.5' as timestamp), 0, 0, 0, 0, 0, -37230)",
        )
        for (e in fine) assertTrue(!run(e).startsWith("ERR"), "ошибки быть не должно: $e => ${run(e)}")
        // NULL-дата как у UDF это 17.11.1858 00:00:00: результат не NULL и равен результату для этой даты
        assertTrue(run("RFUNC_INCDATETIME(cast(null as timestamp), 1, 1, 1, 1, 1, 1)") == run("RFUNC_INCDATETIME(cast('1858-11-17 00:00:00' as timestamp), 1, 1, 1, 1, 1, 1)"), "NULL-дата это 17.11.1858")
        // у UDF отрицательное дробное значение DOUBLETODATE и DOUBLETOTIME это ошибка, отрицательное целое допустимо
        for (e in listOf("RFUNC_DOUBLETODATE(-0.5)", "RFUNC_DOUBLETODATE(-2.25)", "RFUNC_DOUBLETOTIME(-1.5)", "RFUNC_DOUBLETOTIME(-0.0001)"))
            assertTrue(run(e).let { it.startsWith("ERR") && "RFUNC_ERROR" in it }, "должно быть исключение: $e => ${run(e)}")
        assertTrue(run("RFUNC_DOUBLETODATE(-1)")?.startsWith("1858-11-16 00:00:00") == true, "целое отрицательное допустимо: ${run("RFUNC_DOUBLETODATE(-1)")}")
    }
}
