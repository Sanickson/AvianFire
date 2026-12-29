package avianfire

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ConnectGuardTest {
    private class Probe(val closed: AtomicBoolean = AtomicBoolean(false)) : AutoCloseable {
        override fun close() { closed.set(true) }
    }

    @Test
    fun slowConnectionIsAbandonedAndClosedLater() {
        val probe = Probe()
        val started = System.nanoTime()
        val e = assertFailsWith<ConnectTimeoutException> { ConnectGuard.run(1) { Thread.sleep(2500); probe } }
        assertTrue((System.nanoTime() - started) / 1_000_000 < 2000, "ожидание не должно доходить до конца попытки")
        assertEquals(1, e.seconds)
        assertTrue(e.message!!.contains("1") && e.message!!.contains("проверьте доступность порта"), e.message)
        assertTrue(!probe.closed.get())
        Thread.sleep(2500)
        assertTrue(probe.closed.get(), "соединение брошенной попытки закрывается, когда она всё же завершилась")
    }

    @Test
    fun resultAndOriginalErrorsPassThrough() {
        val probe = Probe()
        assertTrue(ConnectGuard.run(5) { probe } === probe)
        assertFailsWith<IllegalStateException> { ConnectGuard.run(5) { throw IllegalStateException("bad password") } }
    }

    @Test
    fun unreachableAddressEndsWithinTheTimeout() {
        val started = System.nanoTime()
        // адрес из зарезервированного диапазона: пакеты уходят в никуда (или сеть сразу отвечает «нет маршрута»)
        assertFailsWith<Exception> { ConnectGuard.run(3) { Db(ConnectionProfile(host = "10.255.255.1", port = 3050, path = "/x.fdb", password = "masterkey")) } }
        assertTrue((System.nanoTime() - started) / 1_000_000_000L < 8, "подключение к недоступному адресу должно закончиться за секунды")
    }

    @Test
    fun silentServerThatAcceptsTheSocketEndsWithTheTimeout() {
        // проброс порта включён, но за ним никого нет: соединение принято, ответа нет (раньше подключение висело бесконечно)
        java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { silent ->
            val started = System.nanoTime()
            val e = assertFailsWith<ConnectTimeoutException> {
                ConnectGuard.run(2) { Db(ConnectionProfile(host = "127.0.0.1", port = silent.localPort, path = "/x.fdb", password = "masterkey")) }
            }
            assertEquals(2, e.seconds)
            val elapsed = (System.nanoTime() - started) / 1_000_000
            assertTrue(elapsed in 1900..4000, "ждали $elapsed мс")
        }
    }

    @Test
    fun timeoutIsASettingWithADefaultOfTwentySeconds() {
        assertEquals(20, Settings().connectTimeoutSeconds)
        assertEquals(35, Settings().also { it.connectTimeoutSeconds = 35 }.copy().connectTimeoutSeconds)
    }

    @Test fun preparingIsShownAndNotCounted() {
        val progress = ConnectGuard.Progress()
        var seen: String? = null
        // подготовка дольше предела: попытка всё равно укладывается, а окно видит, что поднимается
        val result = ConnectGuard.run(1, progress) {
            ConnectGuard.preparing("склад") { seen = progress.preparing?.what; Thread.sleep(1500) }
            AutoCloseable { }
        }
        result.close()
        kotlin.test.assertEquals("склад", seen)
        kotlin.test.assertNull(progress.preparing)
        kotlin.test.assertEquals(0, progress.watch.seconds())
    }
}
