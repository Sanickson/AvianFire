package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Что приложение предлагает и генерирует для Firebird 2.5 и для более новых версий. */
class Legacy25ScriptsTest {
    @Test
    fun typesFollowServerVersion() {
        val v25 = availableTypes(FbVersion.V2_5)
        assertTrue("INTEGER" in v25 && "VARCHAR" in v25 && "BLOB" in v25 && "DOUBLE PRECISION" in v25)
        for (t in listOf("BOOLEAN", "INT128", "DECFLOAT(16)", "DECFLOAT(34)", "TIME WITH TIME ZONE", "TIMESTAMP WITH TIME ZONE")) assertFalse(t in v25, t)
        val v30 = availableTypes(FbVersion.V3_0)
        assertTrue("BOOLEAN" in v30)
        assertFalse("INT128" in v30)
        assertFalse("TIME WITH TIME ZONE" in v30)
        assertEquals(19, availableTypes(FbVersion.V4_0).size)
        assertEquals(19, availableTypes(FbVersion.V5_0).size)
    }

    @Test
    fun generatorRestart() {
        assertEquals("ALTER SEQUENCE G RESTART;\n", restartScript("G", FbVersion.V5_0, null))
        assertEquals("ALTER SEQUENCE G RESTART WITH 100;\n", restartScript("G", FbVersion.V3_0, 100))
        assertEquals("SET GENERATOR G TO 0;\n", restartScript("G", FbVersion.V2_5, null))
        // следующий вызов GEN_ID(G, 1) должен вернуть 100
        assertEquals("SET GENERATOR G TO 99;\n", restartScript("G", FbVersion.V2_5, 100))
    }

    @Test
    fun notNullChange() {
        assertEquals("ALTER TABLE T ALTER COLUMN C SET NOT NULL;\n", FieldScript.nullability("T", "C", true, FbVersion.V5_0))
        assertEquals("ALTER TABLE T ALTER COLUMN C DROP NOT NULL;\n", FieldScript.nullability("T", "C", false, FbVersion.V3_0))
        assertEquals(
            "UPDATE RDB\$RELATION_FIELDS SET RDB\$NULL_FLAG = 1 WHERE RDB\$RELATION_NAME = 'T' AND RDB\$FIELD_NAME = 'C';\n",
            FieldScript.nullability("T", "C", true, FbVersion.V2_5),
        )
        assertEquals(
            "UPDATE RDB\$RELATION_FIELDS SET RDB\$NULL_FLAG = NULL WHERE RDB\$RELATION_NAME = 'T' AND RDB\$FIELD_NAME = 'C';\n",
            FieldScript.nullability("T", "C", false, FbVersion.V2_5),
        )
        // имя с апострофом и в нижнем регистре: в литерале как есть (экранированный апостроф), в идентификаторе с кавычками
        assertEquals(
            "UPDATE RDB\$RELATION_FIELDS SET RDB\$NULL_FLAG = 1 WHERE RDB\$RELATION_NAME = 'My''T' AND RDB\$FIELD_NAME = 'c';\n",
            FieldScript.nullability("My'T", "c", true, FbVersion.V2_5),
        )
    }

    @Test
    fun serviceToolsAreUnavailableOnLegacyServer() {
        for (tool in listOf(DbTool.STATS, DbTool.BACKUP, DbTool.RESTORE, DbTool.USERS)) assertTrue(tool.unsupportedOnLegacy(), tool.name)
        for (tool in listOf(DbTool.EXTRACT, DbTool.COMPARE, DbTool.MONITOR)) assertFalse(tool.unsupportedOnLegacy(), tool.name)
        val builtin = DbEntry("a")
        val old = DbEntry("b").also { it.engine = "fb25" }
        assertTrue(isLegacyServer(builtin, FbVersion.V2_5))
        assertFalse(isLegacyServer(builtin, FbVersion.V3_0))
        // отключённая база: судим по драйверу записи
        assertFalse(isLegacyServer(builtin, null))
        assertTrue(isLegacyServer(old, null))
        // подключённая база с известной версией важнее драйвера
        assertFalse(isLegacyServer(old, FbVersion.V5_0))
    }
}
