package avianfire.debug

import avianfire.ConnectionProfile
import avianfire.DataGrid
import avianfire.Db
import avianfire.DbEntry
import avianfire.EditorHost
import avianfire.TableEditorTab
import javax.swing.JLabel
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Правка текстового BLOB в таблице данных: полный текст, кириллица, длинное значение, NULL; пишет во временную базу. */
class BlobTextScratchTest {
    private fun field(target: Any, name: String): Any {
        val f = generateSequence<Class<*>>(target.javaClass) { it.superclass }.firstNotNullOf { c -> c.declaredFields.firstOrNull { it.name == name } }
        f.isAccessible = true
        return f.get(target)
    }

    private fun waitFor(what: String, check: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < end) { if (check()) return; Thread.sleep(100) }
        throw AssertionError("timeout: $what")
    }

    @Test
    fun textBlobIsEditableAndRoundTrips() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("BlobTextScratchTest skipped: no AVF_SCRATCH_URL")
        val setup = ScratchDb.connect()!!
        setup.autoCommit = true
        runCatching { setup.createStatement().use { it.execute("drop table BT_T") } }
        val longText = "<params>\n" + (1..400).joinToString("\n") { "  <item n=\"$it\" v=\"значение $it\"/>" } + "\n</params>"
        setup.createStatement().use {
            it.execute("create table BT_T (ID integer not null primary key, P blob sub_type text, B blob sub_type 0)")
        }
        setup.prepareStatement("insert into BT_T (ID, P) values (1, ?)").use { it.setString(1, longText); it.executeUpdate() }
        setup.createStatement().use { it.execute("insert into BT_T (ID, P) values (2, null)") }
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        val entry = DbEntry("scratch", path = path, charset = "WIN1251")
        val db = Db(ConnectionProfile(path = path, user = System.getenv("AVF_SCRATCH_USER") ?: "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
        try {
            val host = EditorHost(
                entry = entry, dbProvider = { db }, objectsProvider = { null }, hint = {}, openObject = { _, _ -> }, openSql = {}, openDebugger = { _, _ -> },
                openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
            )
            var tab: TableEditorTab? = null
            SwingUtilities.invokeAndWait { tab = TableEditorTab(host, "BT_T", false) }
            @Suppress("UNCHECKED_CAST")
            val sections = field(tab!!, "sections") as List<Any>
            val data = sections.first { it.javaClass.simpleName == "DataSection" }
            SwingUtilities.invokeAndWait { (data as avianfire.Section).ensureLoaded() }
            val grid = field(data, "grid") as DataGrid
            waitFor("rows loaded") { grid.model.rowCount == 2 }
            waitFor("editor ready") { grid.rowEditor?.ready == true }
            val pCol = grid.model.columns.indexOfFirst { it.label == "P" }
            val bCol = grid.model.columns.indexOfFirst { it.label == "B" }
            // и текстовый, и двоичный BLOB правятся
            assertTrue(grid.model.isCellEditable(0, pCol) && grid.model.isCellEditable(0, bCol))
            // текст читается целиком (Jaybird отдаёт текстовый BLOB строкой)
            assertEquals(longText, grid.model.rows[0][pCol])
            // правка: новый текст с кириллицей, длинный; сохранение пишет его целиком
            val edited = longText.replace("значение 1\"", "изменено «Ёж» №1\"") + "\nконец"
            SwingUtilities.invokeAndWait { grid.rowEditor!!.stageBlob(0, pCol, edited) }
            assertTrue(grid.model.isChanged(0, pCol))
            SwingUtilities.invokeAndWait { grid.rowEditor!!.save() }
            waitFor("saved") { !grid.rowEditor!!.hasPending }
            fun dbText(id: Int) = setup.createStatement().use { st -> st.executeQuery("select P from BT_T where ID = $id").use { rs -> rs.next(); rs.getString(1) } }
            assertEquals(edited, dbText(1))
            // NULL и снова текст
            SwingUtilities.invokeAndWait { grid.rowEditor!!.stageBlob(0, pCol, "") }
            SwingUtilities.invokeAndWait { grid.rowEditor!!.stageBlob(1, pCol, "Привет, мир") }
            SwingUtilities.invokeAndWait { grid.rowEditor!!.save() }
            waitFor("saved 2") { !grid.rowEditor!!.hasPending }
            assertEquals(null, dbText(1))
            assertEquals("Привет, мир", dbText(2))
        } finally {
            runCatching { setup.createStatement().use { it.execute("drop table BT_T") } }
            setup.close()
        }
    }
}
