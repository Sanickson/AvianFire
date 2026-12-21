package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SystemObjectsTest {
    @Test
    fun systemTablesAreRecognizedByPrefix() {
        assertTrue(SystemObjects.isSystem("RDB\$RELATIONS") && SystemObjects.isSystem("mon\$attachments") && SystemObjects.isSystem("SEC\$USERS"))
        assertFalse(SystemObjects.isSystem("COUNTRY") || SystemObjects.isSystem("RDBX"))
    }

    @Test
    fun dataOfMetadataTablesIsReadOnlyButMonitorTablesAreNot() {
        assertTrue(SystemObjects.readOnlyData("RDB\$RELATIONS") && SystemObjects.readOnlyData("sec\$users"))
        assertTrue(SystemObjects.readOnlyData("MON\$ATTACHMENTS"))
        assertFalse(SystemObjects.readOnlyData("COUNTRY"))
        // одна таблица в запросе: правка таблицей результата включается только для не системных
        val cols = listOf(GridColumn("RDB\$RELATION_NAME", java.sql.Types.VARCHAR, 0, false, table = "RDB\$RELATIONS"))
        assertEquals("RDB\$RELATIONS", GridColumn.singleTable(cols))
    }

    @Test
    fun dollarInUserNameIsNotEnoughButServerFlagIs() {
        assertFalse(SystemObjects.isSystem("T\$LOG"))
        val cats = listOf(CategoryData(Kind.SYSTEM_TABLES, listOf("SOMETHING_SYS")))
        assertTrue(SystemObjects.isSystem("something_sys", cats))
        assertFalse(SystemObjects.isSystem("T\$LOG", cats))
    }
}

class MonitorFormatTest {
    @Test
    fun ageIsHumanReadable() {
        assertEquals("12 с", monitorAge(12))
        assertEquals("3 мин 10 с", monitorAge(190))
        assertEquals("2 ч 05 мин", monitorAge(2 * 3600 + 5 * 60))
        assertEquals("1 д 02 ч", monitorAge(86400 + 2 * 3600))
        assertEquals("Снимок (snapshot)", monitorIsolation("1"))
    }
}
