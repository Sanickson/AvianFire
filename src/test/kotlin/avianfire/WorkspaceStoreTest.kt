package avianfire

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WorkspaceStoreTest {
    private fun tempFile() = Files.createTempDirectory("avf-ws").resolve("workspace.json")

    @Test
    fun savesAndReadsTabsPerDatabase() {
        val file = tempFile()
        val db1 = WorkspaceDb(
            listOf(
                WorkspaceTab("object", kind = "PROCEDURES", name = "P1"),
                WorkspaceTab("sql", text = "select 'привет' from rdb\$database", caret = 7),
                WorkspaceTab("sql", script = true, file = "/tmp/a.sql", encoding = "windows-1251"),
                WorkspaceTab("debug", name = "P1", breakpoints = listOf("P1:3", "P2:10")),
            ),
            selected = 1,
        )
        WorkspaceStore(file).put("host:3050/db1", db1)
        WorkspaceStore(file).put("host:3050/db2", WorkspaceDb())

        val read = WorkspaceStore(file)
        assertEquals(db1, read.get("host:3050/db1"))
        assertEquals(WorkspaceDb(), read.get("host:3050/db2"))
        assertNull(read.get("other"))
        assertEquals("windows-1251", read.get("host:3050/db1")!!.tabs[2].encoding)
        // старый workspace.json без поля кодировки читается
        Files.writeString(file, """{"dbs":{"k":{"tabs":[{"type":"sql","script":true,"file":"/tmp/b.sql"}],"selected":0}}}""")
        assertNull(WorkspaceStore(file).get("k")!!.tabs[0].encoding)
    }

    @Test
    fun brokenFileIsIgnored() {
        val file = tempFile()
        Files.writeString(file, "{ not json")
        val store = WorkspaceStore(file)
        assertNull(store.get("x"))
        store.put("x", WorkspaceDb(listOf(WorkspaceTab("sql", text = "a"))))
        assertEquals("a", WorkspaceStore(file).get("x")!!.tabs[0].text)
    }

    @Test
    fun keyIsHostPortPath() {
        assertEquals("srv:3051//data/x.fdb", WorkspaceStore.key(DbEntry("n", host = "srv", port = 3051, path = "/data/x.fdb")))
    }
}
