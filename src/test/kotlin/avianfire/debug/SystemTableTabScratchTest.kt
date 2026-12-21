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

/** Редактор системной таблицы: только поля и данные, без правки (см. [ScratchDb]). */
class SystemTableTabScratchTest {
    private fun field(target: Any, name: String): Any {
        val f = generateSequence<Class<*>>(target.javaClass) { it.superclass }.firstNotNullOf { c -> c.declaredFields.firstOrNull { it.name == name } }
        f.isAccessible = true
        return f.get(target)
    }

    @Test
    fun systemTableTabIsReadOnly() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("SystemTableTabScratchTest skipped: no AVF_SCRATCH_URL")
        ScratchDb.connect()?.close()
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        val db = Db(ConnectionProfile(path = path, user = "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
        try {
            val host = EditorHost(
                entry = DbEntry("scratch", path = path, charset = "WIN1251"), dbProvider = { db }, objectsProvider = { null }, hint = {}, openObject = { _, _ -> },
                openSql = {}, openDebugger = { _, _ -> }, openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
            )
            var tab: TableEditorTab? = null
            SwingUtilities.invokeAndWait { tab = TableEditorTab(host, "RDB\$RELATIONS", false) }
            @Suppress("UNCHECKED_CAST")
            val sections = field(tab!!, "sections") as List<avianfire.Section>
            assertEquals(listOf("Fields", "Data").size, sections.size)
            val data = sections.first { it.javaClass.simpleName == "DataSection" }
            SwingUtilities.invokeAndWait { data.ensureLoaded() }
            val grid = field(data, "grid") as DataGrid
            val end = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < end && grid.model.rowCount == 0) Thread.sleep(100)
            assert(grid.model.rowCount > 0)
            Thread.sleep(500)
            assertEquals(null, grid.editSource)
            // у обычной таблицы того же редактора разделов больше
            var plain: TableEditorTab? = null
            SwingUtilities.invokeAndWait { plain = TableEditorTab(host, "T", false) }
            @Suppress("UNCHECKED_CAST")
            assert((field(plain!!, "sections") as List<*>).size > 2)
        } finally {
            db.close()
        }
    }
}
