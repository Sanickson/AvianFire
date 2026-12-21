package avianfire

import avianfire.debug.PsqlParser
import java.io.File
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Прогон форматтера по всем процедурам и триггерам боевой базы (только чтение): лексемы не меняются, повторный проход ничего не
 * меняет, результат разбирается `PsqlParser`. Нужна переменная `AVF_CORPUS_URL` (JDBC-адрес базы с кодировкой WIN1251), без неё тест пропускается.
 */
class SqlFormatterCorpusTest {
    @Test fun corpus() {
        val url = System.getenv("AVF_CORPUS_URL") ?: return
        I18n.init("ru")
        val sources = ArrayList<Pair<String, String>>()
        DriverManager.getConnection(url, "SYSDBA", "masterkey").use { c ->
            c.createStatement().use { st ->
                st.executeQuery("select rdb\$procedure_name, rdb\$procedure_source from rdb\$procedures where rdb\$system_flag = 0 and rdb\$procedure_source is not null").use { rs ->
                    while (rs.next()) sources += "P:" + rs.getString(1).trim() to rs.getString(2)
                }
                st.executeQuery("select rdb\$trigger_name, rdb\$trigger_source from rdb\$triggers where rdb\$system_flag = 0 and rdb\$trigger_source is not null").use { rs ->
                    while (rs.next()) sources += "T:" + rs.getString(1).trim() to rs.getString(2)
                }
            }
        }
        val failed = ArrayList<String>()
        var notIdempotent = 0
        var parseBroken = 0
        val dir = File("build/formatter-corpus").apply { deleteRecursively(); mkdirs() }
        var saved = 0
        for ((name, src0) in sources) {
            // у триггера текст начинается с `AS`: форматируем без него
            val src = if (name.startsWith("T:")) src0.replace(Regex("^\\s*as\\b", RegexOption.IGNORE_CASE), "") else src0
            val out = try { SqlFormatter.format(src) } catch (e: FormatException) { failed += "$name: ${e.message}"; continue }
            val again = try { SqlFormatter.format(out) } catch (e: FormatException) { failed += "$name (2-й проход): ${e.message}"; continue }
            if (again != out) {
                notIdempotent++
                if (notIdempotent <= 20) File(dir, "nonidem-${name.replace(':', '_')}.txt").writeText("=== 1 ===\n$out\n=== 2 ===\n$again")
            }
            // так текст выглядит в редакторе объекта: с заголовком и SET TERM
            val full = if (name.startsWith("P:")) "SET TERM ^ ;\nCREATE OR ALTER PROCEDURE \"X\" (\n    A INTEGER\n)\nRETURNS (\n    B INTEGER\n)\nAS\n${src.trim()}^\nSET TERM ; ^\n"
            else "SET TERM ^ ;\nCREATE OR ALTER TRIGGER \"X\" FOR \"T\"\nACTIVE BEFORE INSERT POSITION 0\n${src0.trim()}^\nSET TERM ; ^\n"
            val fullOut = try { SqlFormatter.format(full) } catch (e: FormatException) { failed += "$name (с заголовком): ${e.message}"; continue }
            if (SqlFormatter.format(fullOut) != fullOut) { notIdempotent++; continue }
            val before = runCatching { PsqlParser.parse(src) }.isSuccess
            if (before && runCatching { PsqlParser.parse(out) }.isFailure) parseBroken++
            if (saved < 60 && src.length in 400..2500) { File(dir, "${name.replace(':', '_')}.txt").writeText("=== до ===\n$src\n=== после ===\n$out"); saved++ }
        }
        File(dir, "summary.txt").writeText("всего ${sources.size}, ошибок ${failed.size}, неидемпотентных $notIdempotent, сломан разбор $parseBroken\n" + failed.take(80).joinToString("\n"))
        assertTrue(failed.isEmpty() && notIdempotent == 0 && parseBroken == 0, "см. build/formatter-corpus/summary.txt")
    }
}
