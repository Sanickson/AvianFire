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

/** Правка двоичного BLOB в таблице данных: чтение из базы целиком, замена, NULL, значение больше порции; пишет во временную базу. */
class BlobBinaryScratchTest {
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
    fun binaryBlobRoundTrips() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("BlobBinaryScratchTest skipped: no AVF_SCRATCH_URL")
        val setup = ScratchDb.connect()!!
        setup.autoCommit = true
        runCatching { setup.createStatement().use { it.execute("drop table BB_T") } }
        val original = ByteArray(300_000) { (it * 31 + it / 251).toByte() }
        setup.createStatement().use { it.execute("create table BB_T (ID integer not null primary key, B blob sub_type 0)") }
        setup.prepareStatement("insert into BB_T (ID, B) values (1, ?)").use { it.setBytes(1, original); it.executeUpdate() }
        setup.createStatement().use { it.execute("insert into BB_T (ID, B) values (2, null)") }
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        val entry = DbEntry("scratch", path = path, charset = "WIN1251")
        val db = Db(ConnectionProfile(path = path, user = System.getenv("AVF_SCRATCH_USER") ?: "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
        try {
            val host = EditorHost(
                entry = entry, dbProvider = { db }, objectsProvider = { null }, hint = {}, openObject = { _, _ -> }, openSql = {}, openDebugger = { _, _ -> },
                openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
            )
            var tab: TableEditorTab? = null
            SwingUtilities.invokeAndWait { tab = TableEditorTab(host, "BB_T", false) }
            @Suppress("UNCHECKED_CAST")
            val sections = field(tab!!, "sections") as List<Any>
            val data = sections.first { it.javaClass.simpleName == "DataSection" }
            SwingUtilities.invokeAndWait { (data as avianfire.Section).ensureLoaded() }
            val grid = field(data, "grid") as DataGrid
            waitFor("rows loaded") { grid.model.rowCount == 2 }
            waitFor("editor ready") { grid.rowEditor?.ready == true }
            val bCol = grid.model.columns.indexOfFirst { it.label == "B" }
            assertTrue(grid.model.isCellEditable(0, bCol))
            fun dbBytes(id: Int) = setup.createStatement().use { st -> st.executeQuery("select B from BB_T where ID = $id").use { rs -> rs.next(); rs.getBytes(1) } }
            val editor = grid.rowEditor!!
            // открытие: в окно приходят все байты из базы, а у NULL ничего
            val seen = ArrayList<ByteArray?>()
            var replace: ByteArray? = null
            var cancel = false
            editor.binaryEditorUi = { _, _, bytes -> seen += bytes; if (cancel) null else avianfire.BinaryEdit(replace) }
            fun open(row: Int) {
                var finished = false
                SwingUtilities.invokeAndWait { editor.openBlobEditor(row, bCol) { finished = true } }
                waitFor("editor closed") { finished }
            }
            replace = original.copyOf().also { it[0] = 0x7F; it[299_999] = 0x01 }
            open(0)
            assertTrue(seen[0]!!.contentEquals(original), "all bytes of the stored BLOB reach the editor")
            assertTrue(grid.model.isChanged(0, bCol))
            // отмена окна ничего не откладывает
            cancel = true
            open(1)
            assertEquals(null, seen[1])
            assertTrue(!grid.model.isChanged(1, bCol))
            // повторное открытие показывает отложенное значение, а не базу
            cancel = false
            replace = byteArrayOf(0, 1, 2, 0xFF.toByte())
            open(1)
            SwingUtilities.invokeAndWait { editor.save() }
            waitFor("saved") { !editor.hasPending }
            assertTrue(dbBytes(1).contentEquals(original.copyOf().also { it[0] = 0x7F; it[299_999] = 0x01 }))
            assertTrue(dbBytes(2).contentEquals(byteArrayOf(0, 1, 2, 0xFF.toByte())))
            // NULL
            replace = null
            open(0)
            SwingUtilities.invokeAndWait { editor.save() }
            waitFor("saved 2") { !editor.hasPending }
            assertEquals(null, dbBytes(1))
        } finally {
            runCatching { setup.createStatement().use { it.execute("drop table BB_T") } }
            setup.close()
        }
    }
}
