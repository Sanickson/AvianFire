package avianfire

import java.io.File
import java.math.BigDecimal
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test

/**
 * Аудит замен rfunc на крайних значениях (только чтение: `select ... from rdb$database`). Группы функций задаёт `AVF_AUDIT_GROUPS`
 * (через запятую: `strings`, `bits`). Нужны `AVF_FB25_JAR`, `AVF_FB25_PATH` (база 2.5 с объявленными UDF rfunc), `AVF_FB25_PORT`
 * и `AVF_RFUNC_FB5_PATH` (пустая временная база FB5). Каждый вызов UDF сначала дописывается в `build/rfunc-audit-calls.log`, потом выполняется
 * с таймаутом; при потере соединения или таймауте тест останавливается, последняя строка журнала это виновный вызов.
 * Результаты: `build/rfunc-audit-bad.txt` (расхождения), `build/rfunc-audit-golden.tsv` (строки для эталона).
 */
class RfuncAuditScratchTest {
    private val strs = listOf("''", "' '", "'a'", "'abc'", "'  ab  '", "'привет'", "'ÀB'", "'it''s'", "cast('ab  ' as char(4))", "'a,b;c'", "'ab ab ab'", "NS")
    private val longStr = "'" + "x".repeat(255) + "'"
    private val longStr2 = "'" + "y".repeat(300) + "'"
    private val ints = listOf("0", "1", "-1", "2", "3", "5", "10", "255", "256", "NI")
    private val bitInts = listOf("0", "1", "-1", "2", "5", "12", "255", "256", "65535", "2147483647", "-2147483648", "NI")

    private fun groups(): Map<String, List<String>> {
        val strings = ArrayList<String>()
        for (fn in listOf("C", "LONGC", "LTRIM", "RTRIM", "TRIM", "LONGLTRIM", "LONGRTRIM", "LONGTRIM", "RUPPER", "RLOWER", "LONGRUPPER", "LONGRLOWER", "STRLEN"))
            for (s in strs + listOf(longStr, longStr2)) strings += "$fn | $s"
        for (fn in listOf("ORD")) for (s in strs) strings += "$fn | $s"
        for (i in listOf("0", "1", "32", "65", "127", "128", "200", "255", "256", "-1", "NI")) strings += "CHR | $i"
        for (fn in listOf("PADLEFT", "PADRIGHT", "LONGPADLEFT", "LONGPADRIGHT"))
            for (s in strs) for (n in listOf("0", "1", "2", "5", "-1", "255", "256", "NI")) for (p in listOf("'0'", "' '", "'ab'", "''", "NS")) strings += "$fn | $s | $n | $p"
        for (fn in listOf("STRREPEAT", "LONGSTRREPEAT")) for (s in strs) for (n in listOf("0", "1", "2", "3", "-1", "50", "NI")) strings += "$fn | $s | $n"
        strings += listOf("STRREPEAT | 'abc' | 100", "STRREPEAT | 'abc' | 86", "STRREPEAT | 'abc' | 85")
        for (fn in listOf("STRREPLACE", "LONGSTRREPLACE")) for (s in strs.take(11)) for (a in listOf("''", "'a'", "'ab'", "' '", "NS", "'b'")) for (b in listOf("''", "'X'", "'XYZ'", "NS", "' '")) strings += "$fn | $s | $a | $b"
        for (fn in listOf("REPEATTRIM", "LONGREPEATTRIM")) for (s in strs) for (t in listOf("''", "' '", "'a'", "'ab'", "','", "NS")) strings += "$fn | $s | $t"
        for (s in strs) for (t in strs) strings += "STRPOS | $s | $t"
        for (fn in listOf("RLATIN", "RTRANSLIT", "LONGRLATIN", "LONGRTRANSLIT")) for (s in strs + listOf("'Щёлково, Ёж'", "'ЪЬЫ'", "'№ « »'")) strings += "$fn | $s"
        for (s in listOf("'a,b,c'", "''", "NS", "' a  b '", "'a;b,c'")) for (d in listOf("','", "' '", "';,'", "''", "NS")) for (f in listOf("0", "1", "2", "NI")) {
            strings += "WORDCOUNT | $s | $d | $f"
            for (i in listOf("-1", "0", "1", "2", "3", "NI")) strings += "WORDNUM | $s | $i | $d | $f"
        }
        for (s in strs) for (a in strs.take(6)) for (b in listOf("'x'", "''", "'xy'")) strings += "CONVERTSYMBOLS | $s | $a | $b"
        val bits = ArrayList<String>()
        for (fn in listOf("BITAND", "BITOR", "BITXOR")) for (a in bitInts) for (b in bitInts) bits += "$fn | $a | $b"
        for (a in bitInts) bits += "BITNOT | $a"
        for (a in bitInts) for (n in listOf("-1", "0", "1", "7", "30", "31", "32", "NI")) bits += "GETBIT | $a | $n"
        for (a in bitInts) for (n in listOf("-1", "0", "1", "7", "30", "31", "32", "NI")) for (v in listOf("0", "1", "2", "NI")) bits += "SETBIT | $a | $n | $v"
        val stamps = listOf("1858-11-17 00:00:00", "1858-11-16 23:59:59", "1899-12-30 00:00:00", "1900-01-01 00:00:00", "0001-01-01 00:00:00", "9999-12-31 23:59:59", "2000-02-29 12:00:00", "2023-02-28 23:59:59", "2024-03-15 10:20:30.5", "1970-01-01 00:00:00", "2024-12-31 00:00:00", "1999-12-31 23:59:59.9999")
        val ts = stamps.map { "cast('$it' as timestamp)" } + "NT"
        val dates = ArrayList<String>()
        for (fn in listOf("EXTRACTYEAR", "EXTRACTMONTH", "EXTRACTDAY", "EXTRACTHOUR", "EXTRACTMINUTE", "EXTRACTSECOND", "EXTRACTDATE", "EXTRACTTIME", "DOW", "WEEK_DAY", "FIRSTDAYMONTH", "LASTDAYMONTH", "DATETODOUBLE", "TIMETODOUBLE")) for (t in ts) dates += "$fn | $t"
        for (y in listOf("0", "1", "4", "100", "400", "1900", "2000", "2023", "2024", "2100", "9999", "10000", "-4", "-1", "NI")) dates += "ISLEAPYEAR | $y"
        for (v in listOf("0", "1", "-1", "45356.5", "60374.25", "1e6", "2958465", "-693593", "-693594", "1e10", "0.999999", "-0.5", "100.125", "ND")) { dates += "DOUBLETODATE | cast($v as double precision)".replace("cast(ND as double precision)", "ND"); dates += "DOUBLETOTIME | cast($v as double precision)".replace("cast(ND as double precision)", "ND") }
        for (a in ts) for (b in ts) { dates += "MINDATE | $a | $b"; dates += "MAXDATE | $a | $b"; dates += "DTEQUAL | $a | $b"; dates += "DAYSBETWEEN | $a | $b" }
        for (c in listOf("0", "1", "2", "-1", "NI")) for (a in ts.take(4) + "NT") dates += "DTIF | $c | $a | ${ts[6]}"
        for (t in ts) for (d in listOf("0", "1", "-1", "NI")) for (m in listOf("0", "1", "-1", "NI")) for (y in listOf("0", "1", "NI")) dates += "INCDATE | $t | $d | $m | $y"
        for (t in ts) for (d in listOf("0", "1", "NI")) for (m in listOf("0", "1", "NI")) for (y in listOf("0", "NI")) for (h in listOf("0", "5", "NI")) for (mi in listOf("0", "30", "NI")) for (sec in listOf("0", "59", "NI")) dates += "INCDATETIME | $t | $d | $m | $y | $h | $mi | $sec"
        for (v in listOf("-1.5", "-2.25", "-100.75", "-0.25", "-693593.5", "-0.0001")) { dates += "DOUBLETODATE | cast($v as double precision)"; dates += "DOUBLETOTIME | cast($v as double precision)" }
        for (d in listOf("1", "15", "28", "29", "30", "31", "0", "-1", "32", "NI")) for (m in listOf("1", "2", "12", "0", "13", "NI")) for (y in listOf("2024", "2023", "1900", "1", "9999", "0", "NI")) dates += "ENCODEDATE | $d | $m | $y"
        for (t in ts) for (f in listOf("%d.%m.%Y", "%d.%m.%Y %H:%M:%S", "%Y", "%A %B", "")) dates += "DATETOSTR | $t | '$f'"
        val dbl = listOf("0", "1", "-1", "0.5", "-0.5", "2.5", "-2.5", "1.5", "0.1", "1e15", "-1e15", "1e-10", "123456789.987654321", "1e300", "-1e300", "4.9999999999", "0.49999999999")
        val nums = ArrayList<String>()
        for (fn in listOf("ABS", "Z", "FLOOR", "CEIL", "SIGN")) { for (v in dbl) nums += "$fn | cast($v as double precision)"; for (v in listOf("cast(7 as integer)", "cast(-7 as integer)", "cast(-7.25 as numeric(9,2))", "cast(0 as integer)", "cast(2147483647 as integer)", "cast(-2147483648 as integer)", "cast(9223372036854775807 as bigint)", "NI", "ND")) nums += "$fn | $v" }
        for (v in dbl) for (n in listOf("-3", "-1", "0", "1", "2", "3", "8", "15", "NI")) nums += "ROUND | cast($v as double precision) | $n"
        for (v in listOf("2.5", "-2.5", "0.125", "1234.5678", "NI")) for (n in listOf("0", "2")) nums += "ROUND | cast($v as numeric(18,4)) | $n"
        for (a in dbl.take(10)) for (b in dbl.take(10)) { nums += "MAXNUM | cast($a as double precision) | cast($b as double precision)"; nums += "MINNUM | cast($a as double precision) | cast($b as double precision)" }
        for (c in listOf("0", "1", "2", "-1", "NI")) for (v in listOf("5.5", "NI", "ND")) { nums += "DIF | $c | $v | 7.5"; nums += "RIIF | $c | ${if (v == "5.5") "5" else v} | 7" }
        for (a in listOf("0", "1", "-1", "2147483647", "-2147483648", "NI")) for (b in listOf("0", "1", "-1", "2147483647", "NI")) nums += "IEQUAL | $a | $b"
        for (a in listOf("6", "7", "-7", "0", "1", "ND", "NI")) for (b in listOf("3", "2", "-3", "0.5", "1", "-1", "1e-10")) nums += "DZERO | $a | $b | 99"
        for (a in listOf("2", "-2", "0.5", "10", "1", "0", "-8", "2.5")) for (b in listOf("0", "1", "2", "-1", "0.5", "10", "-0.5", "3", "100")) nums += "POWER | cast($a as double precision) | cast($b as double precision)"
        for (n in listOf("0", "1", "-1", "2147483647", "-2147483648", "255")) for (f in listOf("%d", "%x", "%X", "%o", "%u", "%5d", "%-5d|", "%05d", "%+d", "%c")) nums += "INTTOSTR | $n | '$f'"
        for (c in listOf("0", "1", "2", "-1", "NI")) for (a in strs.take(5)) for (b in strs.take(5)) { nums += "CIF | $c | $a | $b"; nums += "LONGCIF | $c | $a | $b" }
        val misc = ArrayList<String>()
        for (v in strs + longStr + ("'" + "z".repeat(1000) + "'")) misc += "MD5SUM | $v"
        for (n in listOf("0", "1", "-1", "11", "12", "21", "101", "999999999", "1000000000", "2147483647", "-2147483648")) for (g in listOf("N", "M", "F", "P")) misc += "NUMINWORDS | $n | '$g'"
        // SOFTROUND: положительное X * 10^N не меньше 1 округляется, остальное (и все отрицательные) остаётся как есть
        val soft = ArrayList<String>()
        val softValues = dbl.filter { it != "1e300" && it != "-1e300" } + listOf("0.6", "0.9", "0.99", "0.15", "0.25", "0.35", "0.45", "0.05", "0.005", "0.0051", "0.0049", "-0.05", "-0.15", "-0.6", "-1.4", "-1.6", "-3.14159", "1.2", "1.4", "1.6", "12.5", "-12.5", "100.5", "-100.5", "3.14159", "1234.5678", "-1234.5678", "2.675", "0.00051", "0.001", "0.01", "0.1", "9.9999999")
        for (v in softValues) for (n in listOf("-3", "-2", "-1", "0", "1", "2", "3", "4", "8", "15", "NI")) soft += "SOFTROUND | cast($v as double precision) | $n"
        for (v in listOf("2.5", "-2.5", "0.125", "1234.5678", "0.5")) for (n in listOf("0", "1", "2")) soft += "SOFTROUND | cast($v as numeric(18,4)) | $n"
        soft += "SOFTROUND | ND | 2"
        soft += "SOFTROUND | ND | NI"
        soft += "SOFTROUND | cast(2.675 as double precision) | NI"
        return mapOf("strings" to strings, "bits" to bits, "dates" to dates, "numbers" to nums, "misc" to misc, "softround" to soft)
    }

    private fun mac(s: String) = s.replace("NS", "cast(null as varchar(100))").replace("NI", "cast(null as integer)").replace("ND", "cast(null as double precision)").replace("NT", "cast(null as timestamp)")

    private fun same(a: String, b: String): Boolean {
        if (a == b) return true
        if (a.startsWith("ERR:") && b.startsWith("ERR:")) return true
        fun norm(v: String) = v.replace(Regex("(\\d{2}:\\d{2}:\\d{2})\\.0+$"), "$1")
        if (norm(a) == norm(b)) return true
        if (a != a.trim() || b != b.trim()) return false
        return try { BigDecimal(a).compareTo(BigDecimal(b)) == 0 } catch (_: NumberFormatException) { false }
    }

    private val pool = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }

    private fun query(db: Db, expr: String, guarded: Boolean): String {
        val task = Callable {
            try {
                db.connection.createStatement().use { st -> st.executeQuery("select $expr from rdb\$database").use { rs -> rs.next(); rs.getString(1) ?: "<NULL>" } }
            } catch (e: java.sql.SQLException) {
                if (db.connection.isClosed || e.sqlState?.startsWith("08") == true) "LOST"
                else "ERR: " + (e.message?.lineSequence()?.firstOrNull { it.isNotBlank() } ?: "").take(90)
            }
        }
        val r = try { pool.submit(task).get(if (guarded) 15 else 30, TimeUnit.SECONDS) } catch (e: java.util.concurrent.TimeoutException) { "LOST" }
        if (r == "LOST") error("потеряно соединение или таймаут на: $expr")
        return r
    }

    @Test
    fun audit() {
        val jar = System.getenv("AVF_FB25_JAR") ?: return println("RfuncAuditScratchTest skipped")
        val path = System.getenv("AVF_FB25_PATH") ?: return
        val newPath = System.getenv("AVF_RFUNC_FB5_PATH") ?: return
        val wanted = (System.getenv("AVF_AUDIT_GROUPS") ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (wanted.isEmpty()) return println("AVF_AUDIT_GROUPS пуст")
        val dir = File(AppDirs.file("drivers").toString(), "fb25").apply { mkdirs() }
        File(jar).copyTo(File(dir, File(jar).name), overwrite = true)
        val old = Db(ConnectionProfile(port = (System.getenv("AVF_FB25_PORT") ?: "3050").toInt(), path = path, password = "masterkey", charset = "WIN1251", engine = "fb25"))
        val new = Db(ConnectionProfile(port = (System.getenv("AVF_RFUNC_FB5_PORT") ?: "3050").toInt(), path = newPath, password = "masterkey", charset = "WIN1251", engine = Engines.DEFAULT_ID))
        RfuncHelpers.names.forEach { n -> new.connection.createStatement().use { st -> st.execute(RfuncHelpers.source(n)) } }
        val calls = File("build/rfunc-audit-calls.log").apply { parentFile.mkdirs(); writeText("") }
        val bad = ArrayList<String>()
        val golden = ArrayList<String>()
        var n = 0
        var compared = 0
        for (g in wanted) for (line in groups()[g] ?: error("нет группы $g")) {
            val parts = line.split(" | ").map { it.trim() }
            val name = parts[0]
            val udf = "$name(${parts.drop(1).joinToString(", ") { mac(it) }})"
            check(name !in setOf("MOD", "DIV") && !name.startsWith("B_")) { "опасная функция $name" }
            check(name != "DZERO" || parts[2] !in setOf("0", "NI", "ND", "NS")) { "DZERO с нулевым делителем может уронить сервер" }
            calls.appendText(udf + "\n")
            val expected = query(old, udf, true)
            n++
            if (!expected.startsWith("ERR:")) golden += "$udf\t$expected"
            val rule = RfuncRules.rules[name] ?: error("нет правила для $name")
            val targets = buildList {
                if (rule.minVersion <= FbVersion.V2_5) add("2.5" to (old to FbVersion.V2_5))
                add("5.0" to (new to FbVersion.V5_0))
            }
            for ((label, p) in targets) {
                val (db, version) = p
                val r = UdfRewriter(RfuncRules.rules, version).rewrite(udf, setOf(name))
                if (r.problems.isNotEmpty() || !r.changed) { bad += "$udf => нет замены на $label (${r.problems.firstOrNull()?.reason})"; continue }
                val got = query(db, r.text, false)
                compared++
                if (!same(expected, got)) bad += "$udf => UDF=$expected, $label=$got   [${r.text}]"
            }
        }
        File("build/rfunc-audit-bad.txt").writeText(bad.joinToString("\n"))
        File("build/rfunc-audit-golden.tsv").writeText(golden.distinct().joinToString("\n") { it.replace("\r", "\\r").replace("\n", "\\n") } + "\n")
        println("RfuncAuditScratchTest: вызовов UDF $n, сравнений $compared, расхождений ${bad.size}")
        bad.groupBy { it.substringBefore('(') }.forEach { (k, v) -> println("  $k: ${v.size}") }
    }
}
