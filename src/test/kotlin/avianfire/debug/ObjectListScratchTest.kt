package avianfire.debug

import avianfire.ConnectionProfile
import avianfire.Db
import avianfire.DbEntry
import avianfire.Ddl
import avianfire.EditMode
import avianfire.EditorHost
import avianfire.ExceptionListTab
import avianfire.GeneratorListTab
import avianfire.ObjectListTab
import avianfire.UdfListTab
import javax.swing.JLabel
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Списковые вкладки генераторов, исключений и UDF на временной базе (см. [ScratchDb]). */
class ObjectListScratchTest {
    private fun waitFor(what: String, check: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < end) {
            var ok = false
            SwingUtilities.invokeAndWait { ok = check() }
            if (ok) return
            Thread.sleep(100)
        }
        throw AssertionError("timeout: $what")
    }

    @Test
    fun listsLoadEditAndShow() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("ObjectListScratchTest skipped: no AVF_SCRATCH_URL")
        if (java.awt.GraphicsEnvironment.isHeadless()) return println("ObjectListScratchTest skipped: headless")
        val setup = ScratchDb.connect()!!
        setup.autoCommit = true
        fun exec(sql: String) = setup.createStatement().use { it.execute(sql) }
        fun quiet(sql: String) { runCatching { exec(sql) } }
        quiet("drop generator LT_G1"); quiet("drop generator LT_G2"); quiet("drop exception LT_E1"); quiet("drop exception LT_E2")
        quiet("drop external function LT_LINE"); quiet("drop external function LT_ADD")
        exec("create generator LT_G1"); exec("create generator LT_G2"); exec("set generator LT_G2 to 41")
        exec("comment on sequence LT_G2 is 'second'")
        exec("create exception LT_E1 'text one'"); exec("create exception LT_E2 'text two'")
        exec("declare external function LT_LINE blob, integer returns cstring(255) free_it entry_point 'fn_line' module_name 'rfunc'")
        exec("declare external function LT_ADD integer, numeric(18,2) returns double precision by value entry_point 'add' module_name 'ib_udf'")
        exec("comment on external function LT_LINE is 'a line'")

        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        val entry = DbEntry("scratch", path = path, charset = "WIN1251", editMode = EditMode.LAZY)
        val db = Db(ConnectionProfile(path = path, user = System.getenv("AVF_SCRATCH_USER") ?: "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
        try {
            val host = EditorHost(
                entry = entry, dbProvider = { db }, objectsProvider = { null }, hint = {}, openObject = { _, _ -> }, openSql = {}, openDebugger = { _, _ -> },
                openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
            )

            // метаданные UDF читаются как в IBExpert: типы, механизм возврата, Free It
            val udfs = db.pooled(false) { m, _ -> m.udfs(listOf("LT_LINE", "LT_ADD")) }
            assertEquals(listOf("LT_LINE", "LT_ADD"), udfs.map { it.name })
            val line = udfs[0]
            assertEquals(listOf("BLOB", "INTEGER"), line.inputs)
            assertEquals("CSTRING(255)", line.returns)
            assertEquals(1, line.returnMechanism)
            assertTrue(line.freeIt)
            assertEquals("a line", line.description)
            val add = udfs[1]
            assertEquals(listOf("INTEGER", "NUMERIC(18, 2)"), add.inputs)
            assertEquals("DOUBLE PRECISION", add.returns)
            assertEquals(0, add.returnMechanism)
            // скрипт переобъявления воспроизводит объект
            exec("drop external function LT_LINE")
            for (st in avianfire.ScriptParser.parse(Ddl.udf(line))) exec(st.text)
            exec("comment on external function LT_LINE is 'a line'")
            val again = db.pooled(false) { m, _ -> m.udfs(listOf("LT_LINE")) }.single()
            assertEquals(line.inputs, again.inputs); assertEquals(line.returns, again.returns)
            assertEquals(line.returnMechanism, again.returnMechanism); assertEquals(line.freeIt, again.freeIt)

            // вкладка генераторов: в списке только то, на что щёлкнули; правка значения и описания в ячейке
            var gens: ObjectListTab? = null
            SwingUtilities.invokeAndWait { gens = GeneratorListTab(host, "LT_G2") }
            val g = gens!!
            waitFor("generator row") { g.rows().size == 1 }
            assertEquals("LT_G2", g.rows()[0][0]); assertEquals(41L, g.rows()[0][1]); assertEquals("second", g.rows()[0][4])
            assertEquals("LT_G2", g.current)
            SwingUtilities.invokeAndWait { g.show("LT_G1") }
            waitFor("two generators") { g.rows().size == 2 && g.current == "LT_G1" }
            SwingUtilities.invokeAndWait { g.editCell(g.rows().indexOfFirst { it[0] == "LT_G1" }, 1, 500L) }
            waitFor("generator set") { g.rows().firstOrNull { it[0] == "LT_G1" }?.get(1) == 500L }
            SwingUtilities.invokeAndWait { g.editCell(g.rows().indexOfFirst { it[0] == "LT_G2" }, 4, "new text") }
            waitFor("description set") { g.rows().firstOrNull { it[0] == "LT_G2" }?.get(4) == "new text" }
            // шаг меняется в ячейке; «начальное значение» только для чтения
            SwingUtilities.invokeAndWait { g.editCell(g.rows().indexOfFirst { it[0] == "LT_G1" }, 3, 5) }
            waitFor("increment set") { g.rows().firstOrNull { it[0] == "LT_G1" }?.get(3) == 5 }
            SwingUtilities.invokeAndWait { g.removeFromList("LT_G1") }
            waitFor("one generator left") { g.rows().size == 1 && g.itemNames() == listOf("LT_G2") }
            SwingUtilities.invokeAndWait { g.addAll() }
            waitFor("all generators") { g.rows().map { it[0] }.containsAll(listOf("LT_G1", "LT_G2")) }

            // исключения: правка текста
            var exc: ObjectListTab? = null
            SwingUtilities.invokeAndWait { exc = ExceptionListTab(host, "LT_E1") }
            val e = exc!!
            waitFor("exceptions") { e.rows().isNotEmpty() }
            val row = e.rows().indexOfFirst { it[1] == "LT_E1" }
            SwingUtilities.invokeAndWait { e.editCell(row, 2, "changed 'quoted'") }
            waitFor("exception text") { e.rows().firstOrNull { it[1] == "LT_E1" }?.get(2) == "changed 'quoted'" }

            // UDF: правка точки входа = DROP + DECLARE, объект остаётся с теми же типами
            var udf: ObjectListTab? = null
            SwingUtilities.invokeAndWait { udf = UdfListTab(host, "LT_LINE") }
            val u = udf!!
            waitFor("udf row") { u.rows().size == 1 }
            assertEquals(listOf("LT_LINE", "rfunc", "fn_line", "BLOB, INTEGER", "CSTRING(255)", "By Reference", true, "a line"), u.rows()[0])
            SwingUtilities.invokeAndWait { u.editCell(0, 2, "fn_line2") }
            waitFor("udf entry changed") { u.rows().firstOrNull()?.get(2) == "fn_line2" }
            assertEquals(listOf("BLOB, INTEGER", "CSTRING(255)", "By Reference", true, "a line"), u.rows()[0].drop(3))
            SwingUtilities.invokeAndWait { u.editCell(0, 5, "By Descriptor") }
            waitFor("udf mechanism") { u.rows().firstOrNull()?.get(5) == "By Descriptor" }
            SwingUtilities.invokeAndWait { g.dispose(); e.dispose(); u.dispose() }
        } finally {
            quiet("drop generator LT_G1"); quiet("drop generator LT_G2"); quiet("drop exception LT_E1"); quiet("drop exception LT_E2")
            quiet("drop external function LT_LINE"); quiet("drop external function LT_ADD")
            setup.close()
        }
    }
}
