package avianfire

import java.io.File
import java.sql.Connection
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Параметры транзакции, которые приложение ставит соединениям, по `MON$TRANSACTIONS` на живом сервере (только чтение).
 * Firebird 3+: `AVF_POOL_PATH` (и `AVF_POOL_PORT`). Firebird 2.5: `AVF_FB25_JAR`, `AVF_FB25_PATH`, `AVF_FB25_PORT` (как у `Fb25ScratchTest`).
 * Gradle не перезапускает тест при смене переменных: `./gradlew cleanTest test`.
 */
class TxSettingsScratchTest {
    private val monitor = "select mon\$isolation_mode, mon\$lock_timeout, mon\$read_only from mon\$transactions where mon\$transaction_id = current_transaction"

    private fun seen(c: Connection): Triple<Int, Int, Int> = c.createStatement().use { st ->
        st.executeQuery(monitor).use { rs -> rs.next(); Triple(rs.getInt(1), rs.getInt(2), rs.getInt(3)) }
    }

    /** Режим по MON$ID: 0 consistency, 1 concurrency (snapshot), 2 и выше read committed (у 4.0+ и 5.0 все варианты read committed это 4). */
    private fun check(db: Db, label: String) {
        val data = TxMode(TxIsolation.SNAPSHOT, TxWait.TIMEOUT, 30)
        val script = TxMode(TxIsolation.READ_COMMITTED, TxWait.NOWAIT)
        db.txData = data
        db.txScript = script

        // вкладка запросов: свой режим, режим «только чтение» ставится поверх и параметры не теряет
        db.openConnection(TxKind.DATA).let { c ->
            c.autoCommit = false
            c.isReadOnly = true
            val (iso, lock, ro) = seen(c)
            assertEquals(1, iso, "$label: snapshot")
            assertEquals(30, lock, "$label: ждать 30 с")
            assertEquals(1, ro, "$label: только чтение сохранилось")
            c.rollback(); db.release(c)
        }
        // редактор скриптов: свой режим
        db.openConnection(TxKind.SCRIPT).let { c ->
            c.autoCommit = false
            val (iso, lock, _) = seen(c)
            assertEquals(true, iso >= 2, "$label: read committed, а не snapshot (режим $iso)")
            assertEquals(0, lock, "$label: не ждать")
            c.rollback(); db.release(c)
        }
        // служебное соединение параметров не получает
        db.openConnection(TxKind.NONE).let { c ->
            c.autoCommit = false
            val (_, lock, _) = seen(c)
            assertEquals(-1, lock, "$label: служебное соединение с умолчаниями драйвера")
            c.rollback(); db.release(c)
        }
        // общее соединение: параметры берутся при каждом обращении, а смена настроек действует сразу
        assertEquals(30, db.pooled(true, TxKind.DATA) { _, c -> seen(c).second }, "$label: пул, данные")
        assertEquals(0, db.pooled(true, TxKind.SCRIPT) { _, c -> seen(c).second }, "$label: пул, скрипты")
        db.txData = TxMode(wait = TxWait.WAIT)
        assertEquals(-1, db.pooled(true, TxKind.DATA) { _, c -> seen(c).second }, "$label: пул после смены настроек")
    }

    @Test
    fun appliesToFirebird3Plus() {
        val path = System.getenv("AVF_POOL_PATH") ?: return println("TxSettingsScratchTest (3+) skipped")
        val db = Db(ConnectionProfile(port = (System.getenv("AVF_POOL_PORT") ?: "3050").toInt(), path = path, password = "masterkey", charset = "WIN1251"))
        try { check(db, "Firebird 3+") } finally { db.close() }
    }

    @Test
    fun appliesToFirebird25() {
        val jar = System.getenv("AVF_FB25_JAR") ?: return println("TxSettingsScratchTest (2.5) skipped")
        val path = System.getenv("AVF_FB25_PATH") ?: return
        val dir = File(AppDirs.file("drivers").toString(), "fb25").apply { mkdirs() }
        File(jar).copyTo(File(dir, File(jar).name), overwrite = true)
        val db = Db(ConnectionProfile(port = (System.getenv("AVF_FB25_PORT") ?: "3050").toInt(), path = path, password = "masterkey", charset = "WIN1251", engine = "fb25"))
        try { check(db, "Firebird 2.5") } finally { db.close() }
    }
}
