package avianfire

import java.sql.Connection
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TxModeTest {
    @Test
    fun tpbTextMatchesIbexpertNotation() {
        assertEquals("isc_tpb_read_committed, isc_tpb_rec_version, isc_tpb_write, isc_tpb_wait", TxMode().tpbText)
        assertEquals(
            "isc_tpb_read_committed, isc_tpb_rec_version, isc_tpb_write, isc_tpb_wait, isc_tpb_lock_timeout 30",
            TxMode.NEW.tpbText,
        )
        assertEquals("isc_tpb_concurrency, isc_tpb_write, isc_tpb_nowait", TxMode(TxIsolation.SNAPSHOT, TxWait.NOWAIT).tpbText)
        assertEquals("isc_tpb_consistency, isc_tpb_write, isc_tpb_wait", TxMode(TxIsolation.TABLE_STABILITY, TxWait.WAIT).tpbText)
    }

    @Test
    fun timeoutIsKeptInsideLimits() {
        assertTrue(TxMode(wait = TxWait.TIMEOUT, timeoutSeconds = 0).tpbText.endsWith("isc_tpb_lock_timeout 1"))
        assertTrue(TxMode(wait = TxWait.TIMEOUT, timeoutSeconds = 99999).tpbText.endsWith("isc_tpb_lock_timeout ${TxMode.MAX_TIMEOUT}"))
        // секунды при других режимах ожидания в параметры не попадают
        assertEquals(TxMode().tpbText, TxMode(timeoutSeconds = 5).tpbText)
    }

    @Test
    fun jdbcIsolationLevels() {
        assertEquals(Connection.TRANSACTION_READ_COMMITTED, TxMode().jdbcIsolation)
        assertEquals(Connection.TRANSACTION_REPEATABLE_READ, TxMode(TxIsolation.SNAPSHOT).jdbcIsolation)
        assertEquals(Connection.TRANSACTION_SERIALIZABLE, TxMode(TxIsolation.TABLE_STABILITY).jdbcIsolation)
    }

    @Test
    fun oldRegistryWithoutTheSettingKeepsUnlimitedWait() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val registry = json.decodeFromString<Registry>("""{"items":[{"type":"db","name":"old","path":"/x.fdb"}]}""")
        val entry = registry.items.single() as DbEntry
        assertEquals(TxWait.WAIT, entry.txData.wait)
        assertEquals(TxWait.WAIT, entry.txScript.wait)
        // сохранённое значение читается обратно
        entry.txData = TxMode.NEW
        val back = json.decodeFromString<Registry>(json.encodeToString(Registry.serializer(), registry)).items.single() as DbEntry
        assertEquals(TxMode.NEW, back.txData)
        assertEquals(TxMode(), back.txScript)
    }

    @Test
    fun importedDatabasesGetTheNewDefault() {
        val entry = IbeImport.toEntry(mapOf("DBName" to "/x.fdb", "SrvName" to "localhost"))
        assertEquals(TxMode.NEW, entry.txData)
        assertEquals(TxMode.NEW, entry.txScript)
    }
}
