package avianfire.debug

import avianfire.ExportData
import avianfire.GridColumn
import avianfire.GridScript
import avianfire.ResultCursor
import avianfire.ScriptField
import avianfire.ScriptKind
import avianfire.ScriptOptions
import avianfire.ScriptParser
import java.sql.Connection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Скрипты «Экспорт данных в скрипт» выполняются сервером и дают те же данные: INSERT (обычный, с префиксами ANSI, блоками
 * EXECUTE BLOCK и COMMIT), UPDATE, UPDATE OR INSERT и EXECUTE PROCEDURE на таблице со всеми типами, кириллицей, кавычками и NULL.
 */
class ScriptRoundTripScratchTest {
    private val ddl = "ID integer not null primary key, NAME varchar(120), \"VALUE\" varchar(20), AMT numeric(9,2), F double precision, " +
        "D date, TM time, TS timestamp, B boolean, MEMO blob sub_type text, NOTE char(6)"

    private fun exec(c: Connection, sql: String) = c.createStatement().use { it.execute(sql) }

    /** Выполняет скрипт так, как это делает редактор скриптов: оператор за оператором, команды isql пропускаются. */
    private fun runScript(c: Connection, script: String) {
        for (s in ScriptParser.parse(script)) {
            val text = s.text.trim()
            if (text.isEmpty() || text.startsWith("commit", true) || text.startsWith("set term", true) || text.startsWith("set names", true)) continue
            exec(c, text)
        }
    }

    private fun rows(c: Connection, table: String): List<List<String?>> =
        c.createStatement().use { st ->
            st.executeQuery("select * from $table order by ID").use { rs ->
                val out = ArrayList<List<String?>>()
                while (rs.next()) out += (1..rs.metaData.columnCount).map { ResultCursor.cell(rs.getObject(it))?.toString() }
                out
            }
        }

    private fun source(c: Connection): ExportData = c.createStatement().use { st ->
        st.executeQuery("select * from SRC order by ID").use { rs ->
            val cols = (1..rs.metaData.columnCount).map { GridColumn.of(rs.metaData, it) }
            val data = ArrayList<Array<Any?>>()
            while (rs.next()) data += Array(cols.size) { ResultCursor.cell(rs.getObject(it + 1)) }
            ExportData(cols, data)
        }
    }

    private fun fields(data: ExportData, key: Set<String> = emptySet(), include: (String) -> Boolean = { true }) =
        data.columns.mapIndexed { i, c -> ScriptField(c, i, include = include(c.name), key = c.name in key) }

    private fun script(o: ScriptOptions, data: ExportData, f: List<ScriptField>) = StringBuilder().also { GridScript.write(o, f, data.rows, it) }.toString()

    @Test
    fun generatedScriptsReproduceTheData() {
        if (System.getenv("AVF_SCRATCH_URL") == null) return println("ScriptRoundTripScratchTest skipped: no AVF_SCRATCH_URL")
        val c = ScratchDb.connect()!!
        c.autoCommit = true
        try {
            for (t in listOf("SRC", "T1", "T2", "T3", "T4", "T5", "T6")) runCatching { exec(c, "drop table $t") }
            runCatching { exec(c, "drop procedure P5") }
            exec(c, "create table SRC ($ddl)")
            c.prepareStatement("insert into SRC values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)").use { ps ->
                ps.setInt(1, 1); ps.setString(2, "О'Брайен \"цитата\"\nвторая строка; с точкой с запятой"); ps.setString(3, "значение")
                ps.setBigDecimal(4, java.math.BigDecimal("1234.50")); ps.setDouble(5, 0.1); ps.setDate(6, java.sql.Date.valueOf("2026-10-14"))
                ps.setTime(7, java.sql.Time.valueOf("13:35:07")); ps.setTimestamp(8, java.sql.Timestamp.valueOf("2026-10-14 13:35:07.123"))
                ps.setBoolean(9, true); ps.setString(10, "длинный текст\nс переводом и 'кавычкой'"); ps.setString(11, "ab"); ps.executeUpdate()
                ps.setInt(1, 2); ps.setString(2, "no nulls elsewhere"); for (i in 3..11) ps.setNull(i, java.sql.Types.NULL); ps.executeUpdate()
                ps.setInt(1, 3); ps.setString(2, "x"); ps.setString(3, "y"); ps.setBigDecimal(4, java.math.BigDecimal("-0.05")); ps.setDouble(5, 1.5e-7)
                ps.setDate(6, java.sql.Date.valueOf("1999-01-01")); ps.setTime(7, java.sql.Time.valueOf("00:00:00")); ps.setTimestamp(8, java.sql.Timestamp.valueOf("1999-12-31 23:59:59"))
                ps.setBoolean(9, false); ps.setNull(10, java.sql.Types.NULL); ps.setString(11, "123456"); ps.executeUpdate()
            }
            val src = source(c)
            val expected = rows(c, "SRC")

            // 1. INSERT с настройками по умолчанию
            exec(c, "create table T1 ($ddl)")
            runScript(c, script(ScriptOptions(name = "T1"), src, fields(src)))
            assertEquals(expected, rows(c, "T1"), "INSERT")

            // 2. INSERT с префиксами ANSI, блоками EXECUTE BLOCK, COMMIT каждые 2 записи и SET NAMES
            exec(c, "create table T2 ($ddl)")
            val o2 = ScriptOptions(name = "T2", ansiPrefix = true, executeBlock = true, commitEvery = 2, setNames = "WIN1251")
            val s2 = script(o2, src, fields(src))
            assertTrue(s2.startsWith("SET NAMES WIN1251;\nSET TERM ^ ;\nEXECUTE BLOCK AS\nBEGIN\n"), s2.take(80))
            runScript(c, s2)
            assertEquals(expected, rows(c, "T2"), "INSERT in blocks with ANSI prefixes")

            // 3. UPDATE: поля U меняются, строка ищется по W (ID); остальное не трогается
            exec(c, "create table T3 ($ddl)")
            c.createStatement().use { st ->
                st.execute("insert into T3 (ID, NAME, \"VALUE\", AMT) values (1, 'old', 'old', 0)")
                st.execute("insert into T3 (ID, NAME, \"VALUE\", AMT) values (2, 'old2', 'old2', 5)")
            }
            val f3 = fields(src, key = setOf("ID")) { it != "ID" }
            runScript(c, script(ScriptOptions(kind = ScriptKind.UPDATE, name = "T3", commitEvery = 0), src, f3))
            val t3 = rows(c, "T3")
            assertEquals(2, t3.size) // UPDATE строк не добавляет: строки 3 в таблице не было
            assertEquals(expected.take(2), t3)

            // 4. UPDATE OR INSERT MATCHING (ID): существующая обновляется, новые вставляются, чужая остаётся
            exec(c, "create table T4 ($ddl)")
            c.createStatement().use { st ->
                st.execute("insert into T4 (ID, NAME) values (1, 'old')")
                st.execute("insert into T4 (ID, NAME) values (99, 'stays')")
            }
            runScript(c, script(ScriptOptions(kind = ScriptKind.UPDATE_OR_INSERT, name = "T4", commitEvery = 0), src, fields(src, key = setOf("ID"))))
            val t4 = rows(c, "T4")
            assertEquals(expected + listOf(t4.last()), t4)
            assertEquals("99", t4.last()[0])
            assertEquals("stays", t4.last()[1])

            // 5. EXECUTE PROCEDURE: параметры по порядку из отмеченных полей
            exec(c, "create table T5 (ID integer, NAME varchar(120))")
            exec(c, "create procedure P5 (A integer, B varchar(120)) as begin insert into T5 values (:A, :B); end")
            runScript(c, script(ScriptOptions(kind = ScriptKind.EXECUTE_PROCEDURE, name = "P5", commitEvery = 0), src, fields(src) { it == "ID" || it == "NAME" }))
            assertEquals(expected.map { listOf(it[0], it[1]) }, rows(c, "T5"), "EXECUTE PROCEDURE")

            // 6. обрезка хвостовых пробелов и замена управляющих символов
            exec(c, "create table T6 ($ddl)")
            runScript(c, script(ScriptOptions(name = "T6", trimStrings = true, plainControl = true, commitEvery = 0), src, fields(src)))
            val t6 = rows(c, "T6")
            assertEquals("О'Брайен \"цитата\" вторая строка; с точкой с запятой", t6[0][1]) // перевод строки стал пробелом
            assertEquals("длинный текст с переводом и 'кавычкой'", t6[0][9])
            assertEquals("ab    ", t6[0][10]) // CHAR(6) снова дополнен пробелами сервером
        } finally {
            for (t in listOf("SRC", "T1", "T2", "T3", "T4", "T5", "T6")) runCatching { exec(c, "drop table $t") }
            runCatching { exec(c, "drop procedure P5") }
            c.close()
        }
    }
}
