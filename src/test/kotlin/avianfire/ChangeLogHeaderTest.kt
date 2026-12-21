package avianfire

import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChangeLogHeaderTest {
    private val now = LocalDateTime.of(2026, 10, 22, 8, 50, 6)
    private fun entry() = DbEntry("TestDb", host = "srv", port = 3050, path = "/db/test.gdb", user = "DBADMIN")

    @Test
    fun defaultHeaderIsDateUserAndDatabase() {
        assertEquals(listOf("-- 2026-10-22 08:50:06 DBADMIN@TestDb"), ChangeLog.headerLines(entry(), now = now))
    }

    @Test
    fun serverAndOsLinesAreOptional() {
        val e = entry().apply { logServer = true; logOs = true }
        assertEquals(
            listOf("-- 2026-10-22 08:50:06 DBADMIN@TestDb", "-- Server: srv:3050//db/test.gdb, WI-V5.0.1.1469 Firebird 5.0", "-- OS: user@host"),
            ChangeLog.headerLines(e, "WI-V5.0.1.1469 Firebird 5.0", now, "user@host"),
        )
        assertEquals("-- Server: srv:3050//db/test.gdb", ChangeLog.headerLines(e.apply { logStamp = false; logUserDb = false; logOs = false }, now = now).single())
    }

    @Test
    fun everythingOffLeavesOnlyStatements() {
        val e = entry().apply { logStamp = false; logUserDb = false }
        assertEquals("\r\ncreate domain d as integer;\r\n", ChangeLog.format(listOf("create domain d as integer"), ChangeLog.headerLines(e, now = now)))
    }

    @Test
    fun previewFollowsTheCheckboxes() {
        val e = entry().apply { lineEnding = "LF"; logCommit = true; logFileHeader = true; logServer = true }
        val full = ChangeLog.preview(e, "WI-V5.0.1.1469 Firebird 5.0", now)
        assertTrue(full.startsWith("-- AvianFire change log. Charset: UTF-8."), full)
        assertTrue("-- 2026-10-22 08:50:06 DBADMIN@TestDb\n-- Server: srv:3050//db/test.gdb, WI-V5.0.1.1469 Firebird 5.0\ncreate domain d as integer;\nCOMMIT;" in full, full)
        assertTrue("-- 2026-10-22 08:55:06 " in full && "alter table t add c integer;\nCOMMIT;" in full, full)
        val minimal = ChangeLog.preview(e.apply { logCommit = false; logFileHeader = false; logStamp = false; logUserDb = false; logServer = false }, "", now)
        assertEquals("\ncreate domain d as integer;\n\nalter table t add c integer;\n", minimal)
    }
}
