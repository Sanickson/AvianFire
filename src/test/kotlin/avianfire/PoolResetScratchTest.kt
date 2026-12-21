package avianfire

import java.sql.Connection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Сброс общего соединения базы (`Db.resetPool`) на живой базе Firebird 3+; только чтение. Нужны `AVF_POOL_PATH` (путь к базе на сервере) и, если порт не 3050, `AVF_POOL_PORT`. */
class PoolResetScratchTest {
    @Test
    fun resetPoolOpensNewConnection() {
        val path = System.getenv("AVF_POOL_PATH") ?: return println("PoolResetScratchTest skipped")
        val db = Db(ConnectionProfile(port = (System.getenv("AVF_POOL_PORT") ?: "3050").toInt(), path = path, password = "masterkey", charset = "WIN1251"))
        try {
            fun attachment() = db.pooled(true) { _, c ->
                c.createStatement().use { st -> st.executeQuery("select current_connection from rdb\$database").use { rs -> rs.next(); rs.getLong(1) } }
            }
            val first = attachment()
            assertEquals(first, attachment(), "без сброса соединение то же")
            db.resetPool()
            val second = attachment()
            assertNotEquals(first, second, "после сброса соединение новое")
            // занятое соединение закрывается, когда возвращается в пул
            var busy: Connection? = null
            db.pooled(true) { _, c -> busy = c; db.resetPool() }
            assertTrue(busy!!.isClosed, "соединение прежнего поколения закрыто при возврате")
            assertNotEquals(second, attachment())
        } finally {
            db.close()
        }
    }
}
