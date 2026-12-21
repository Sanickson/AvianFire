package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IbeImportTest {
    @Test
    fun parsesServerForms() {
        assertEquals("127.0.0.1" to 3055, IbeImport.parseServer("127.0.0.1/3055"))
        assertEquals("srv" to 3051, IbeImport.parseServer("srv:3051"))
        assertEquals("srv" to 3050, IbeImport.parseServer("srv"))
        assertEquals("localhost" to 3050, IbeImport.parseServer(""))
    }

    @Test
    fun buildsFoldersAndDatabasesInOrder() {
        val rows = listOf(
            IbeImport.Row(2, 0, false, 2, "Alias=Top\r\nSrvName=127.0.0.1/3050\r\nDBName=/x/top.fdb\r\nUserName=SYSDBA\r\npassword=zzz\r\nCharset=WIN1251"),
            IbeImport.Row(1, 0, true, 1, "FolderCaption=Work\r\nSrvType=-1"),
            IbeImport.Row(3, 1, false, 1, "Alias=Wms\r\nSrvName=host/3055\r\nDBName=Y:\\FB\\X\\TEST.GDB\r\nUserName=ADMIN\r\nCharset=NONE"),
            IbeImport.Row(4, 99, false, 1, "Alias=Orphan\r\nDBName=o.fdb"),
        )
        val tree = IbeImport.buildTree(rows)
        // порядок по DB_ORDER: папка (1), затем база (2); база с неизвестным родителем (порядок 1) в корне рядом с папкой
        assertEquals(setOf("Work", "Orphan", "Top"), tree.map { it.toString() }.toSet())
        assertEquals("Top", tree.last().toString())
        val folder = tree.filterIsInstance<FolderEntry>().single()
        val wms = folder.children.single() as DbEntry
        assertEquals("host", wms.host); assertEquals(3055, wms.port); assertEquals("Y:\\FB\\X\\TEST.GDB", wms.path); assertEquals("ADMIN", wms.user); assertEquals("NONE", wms.charset)
        val top = tree.filterIsInstance<DbEntry>().first { it.name == "Top" }
        assertEquals("WIN1251", top.charset)
        assertEquals(null, top.savedPassword)
    }

    @Test
    fun detectsSameDatabase() {
        val a = DbEntry("a", "Host", 3055, "Y:\\FB\\X.GDB", "sysdba")
        val b = DbEntry("b", "host", 3055, "y:/fb/x.gdb", "SYSDBA")
        assertTrue(IbeImport.sameDatabase(a, b))
        assertFalse(IbeImport.sameDatabase(a, DbEntry("c", "host", 3050, "y:/fb/x.gdb", "SYSDBA")))
    }

    @Test
    fun mapsFirebirdCharsets() {
        assertEquals("windows-1251", IbeImport.charsetOf("WIN1251")?.name())
        assertEquals("UTF-8", IbeImport.charsetOf("utf8")?.name())
        assertEquals("IBM866", IbeImport.charsetOf("DOS866")?.name())
        assertEquals(null, IbeImport.charsetOf("NO_SUCH"))
    }
}
