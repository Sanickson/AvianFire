package avianfire

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Потеря связи с базой на живом Firebird 3+: между приложением и сервером стоит TCP-прокси, который «обрубают» (как отключение VPN)
 * и поднимают снова. Только чтение. Нужен `AVF_POOL_PATH` (путь к базе на сервере), порт сервера `AVF_POOL_PORT` (по умолчанию 3050).
 */
class ConnectionLossScratchTest {
    /** Прокси на свободном порту; [cut] рвёт все соединения и перестаёт принимать новые, [restore] начинает снова. */
    private class Proxy(private val targetPort: Int) {
        @Volatile private var server: ServerSocket? = null
        private val sockets = CopyOnWriteArrayList<Socket>()
        var port = 0
            private set

        fun start(listenPort: Int = 0) {
            val s = ServerSocket(listenPort, 50, InetAddress.getByName("127.0.0.1"))
            server = s
            port = s.localPort
            thread(isDaemon = true) {
                while (!s.isClosed) {
                    val client = try { s.accept() } catch (e: Exception) { break }
                    val upstream = try { Socket("127.0.0.1", targetPort) } catch (e: Exception) { client.close(); continue }
                    sockets += client; sockets += upstream
                    pipe(client, upstream); pipe(upstream, client)
                }
            }
        }

        /** Молчаливый обрыв, как у отключённого VPN: данные больше не идут, сокеты не закрываются, новые подключения невозможны. */
        @Volatile var frozen = false

        fun freeze() {
            frozen = true
            runCatching { server?.close() }
        }

        private fun pipe(from: Socket, to: Socket) = thread(isDaemon = true) {
            try {
                val buf = ByteArray(8192)
                while (true) {
                    val n = from.getInputStream().read(buf)
                    if (n < 0) break
                    if (frozen) continue
                    to.getOutputStream().write(buf, 0, n); to.getOutputStream().flush()
                }
            } catch (e: Exception) {
            } finally {
                runCatching { from.close() }; runCatching { to.close() }
            }
        }

        fun cut() {
            runCatching { server?.close() }
            sockets.forEach { runCatching { it.close() } }
            sockets.clear()
        }
    }

    private fun waitFor(seconds: Int, cond: () -> Boolean): Boolean {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (System.nanoTime() < end) { if (cond()) return true; Thread.sleep(200) }
        return cond()
    }

    @Test
    fun lossIsDetectedBlocksWorkAndReconnectRestores() {
        val path = System.getenv("AVF_POOL_PATH") ?: return println("ConnectionLossScratchTest skipped")
        System.setProperty("avianfire.pingMs", "1000")
        val proxy = Proxy((System.getenv("AVF_POOL_PORT") ?: "3050").toInt())
        proxy.start()
        val listenPort = proxy.port
        val db = Db(ConnectionProfile(host = "127.0.0.1", port = listenPort, path = path, password = "masterkey", charset = "WIN1251"))
        val events = CopyOnWriteArrayList<String?>()
        db.onLossChanged = { events += it }
        try {
            fun attachment() = db.pooled(true) { _, c ->
                c.createStatement().use { st -> st.executeQuery("select current_connection from rdb\$database").use { rs -> rs.next(); rs.getLong(1) } }
            }
            val before = attachment()
            assertNull(db.lost)

            proxy.cut()
            assertTrue(waitFor(30) { db.lost != null }, "обрыв должен быть замечен фоновой проверкой")
            assertNotNull(events.firstOrNull())
            // пока связь потеряна, операции отказывают сразу, а не висят
            val t0 = System.nanoTime()
            assertFailsWith<ConnectionLostException> { attachment() }
            assertFailsWith<ConnectionLostException> { db.openConnection() }
            // чтение полей для подсказок тоже отказывает сразу и ничего не запоминает
            assertFailsWith<ConnectionLostException> { db.fieldInfo("RDB\$RELATIONS") }
            val epochBefore = db.epoch // уже после потери: epoch менялся при смене состояния
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 2000)

            // связи ещё нет: переподключение не удаётся, база остаётся потерянной
            assertFailsWith<Exception> { db.reconnect() }
            assertNotNull(db.lost)

            proxy.start(listenPort)
            db.reconnect()
            assertNull(db.lost)
            assertEquals(null, events.last())
            assertTrue(db.epoch > epochBefore, "переподключение меняет эпоху: прежние ошибки подсказок не действуют")
            assertTrue(db.fieldInfo("RDB\$RELATIONS").isNotEmpty(), "после переподключения поля читаются")
            val after = attachment()
            assertNotEquals(before, after, "после переподключения соединение новое")
            assertTrue(db.connection.isValid(3))
            assertEquals("Firebird", db.connection.metaData.databaseProductName.take(8))
        } finally {
            runCatching { db.close() }
            proxy.cut()
            System.clearProperty("avianfire.pingMs")
        }
    }

    @Test
    fun failedOperationMarksLoss() {
        val path = System.getenv("AVF_POOL_PATH") ?: return println("ConnectionLossScratchTest skipped")
        System.setProperty("avianfire.pingMs", "600000") // фоновая проверка не мешает: обрыв замечает сама операция
        val proxy = Proxy((System.getenv("AVF_POOL_PORT") ?: "3050").toInt())
        proxy.start()
        val db = Db(ConnectionProfile(host = "127.0.0.1", port = proxy.port, path = path, password = "masterkey", charset = "WIN1251"))
        try {
            db.pooled(true) { _, c -> c.createStatement().use { it.executeQuery("select 1 from rdb\$database").use { rs -> rs.next() } } }
            proxy.cut()
            val e = assertFailsWith<Exception> { db.objects() }
            db.noteFailure(e)
            assertNotNull(db.lost, "сетевая ошибка при работе переводит базу в «потеряна»: $e")
        } finally {
            runCatching { db.close() }
            proxy.cut()
            System.clearProperty("avianfire.pingMs")
        }
    }

    @Test
    fun silentBlackholeIsDetected() {
        val path = System.getenv("AVF_POOL_PATH") ?: return println("ConnectionLossScratchTest skipped")
        System.setProperty("avianfire.pingMs", "1000")
        val proxy = Proxy((System.getenv("AVF_POOL_PORT") ?: "3050").toInt())
        proxy.start()
        val db = Db(ConnectionProfile(host = "127.0.0.1", port = proxy.port, path = path, password = "masterkey", charset = "WIN1251"))
        try {
            assertNull(db.lost)
            proxy.freeze()
            assertTrue(waitFor(40) { db.lost != null }, "молчащий обрыв должен быть замечен проверкой с пробой порта")
            val t0 = System.nanoTime()
            assertFailsWith<ConnectionLostException> { db.pooled(true) { _, _ -> 1 } }
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 2000, "после обнаружения операции отказывают сразу")
            // закрытие базы на мёртвом сокете не должно висеть (приложение не закрывалось)
            val c0 = System.nanoTime()
            db.close()
            assertTrue((System.nanoTime() - c0) / 1_000_000 < 3500, "закрытие потерянной базы ограничено по времени")
        } finally {
            runCatching { db.close() }
            proxy.cut()
            System.clearProperty("avianfire.pingMs")
        }
    }

    @Test
    fun hungQueryDoesNotBlockClose() {
        val path = System.getenv("AVF_POOL_PATH") ?: return println("ConnectionLossScratchTest skipped")
        System.setProperty("avianfire.pingMs", "600000") // база не помечена потерянной: закрытие идёт вежливо, потом принудительно
        val proxy = Proxy((System.getenv("AVF_POOL_PORT") ?: "3050").toInt())
        proxy.start()
        val db = Db(ConnectionProfile(host = "127.0.0.1", port = proxy.port, path = path, password = "masterkey", charset = "WIN1251"))
        try {
            db.pooled(true) { _, c -> c.createStatement().use { it.executeQuery("select 1 from rdb\$database").use { rs -> rs.next() } } }
            proxy.freeze()
            // чтение на молчащем сокете: висит, держит блокировку соединения
            val reader = thread(isDaemon = true) {
                runCatching { db.pooled(true) { _, c -> c.createStatement().use { it.executeQuery("select count(*) from rdb\$relations").use { rs -> rs.next() } } } }
            }
            Thread.sleep(800)
            assertTrue(reader.isAlive, "чтение должно висеть на молчащем сокете")
            val t0 = System.nanoTime()
            val workers = db.startClose()
            workers.forEach { it.join(8000) }
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertTrue(workers.none { it.isAlive }, "закрытие зависшего соединения должно завершиться принудительным обрывом (${ms} мс)\n" +
                workers.filter { it.isAlive }.joinToString("\n") { w -> w.name + "\n  " + w.stackTrace.drop(12).take(22).joinToString("\n  ") })
            assertTrue(ms < 6000, "закрытие заняло $ms мс")
            reader.join(3000)
            assertTrue(!reader.isAlive, "зависшее чтение прервано обрывом сокета")
        } finally {
            runCatching { db.close() }
            proxy.cut()
            System.clearProperty("avianfire.pingMs")
        }
    }

    @Test
    fun completionDoesNotLoopAndRecoversAfterReconnect() {
        val path = System.getenv("AVF_POOL_PATH") ?: return println("ConnectionLossScratchTest skipped")
        System.setProperty("avianfire.pingMs", "1000")
        val proxy = Proxy((System.getenv("AVF_POOL_PORT") ?: "3050").toInt())
        proxy.start()
        val listenPort = proxy.port
        val db = Db(ConnectionProfile(host = "127.0.0.1", port = listenPort, path = path, password = "masterkey", charset = "WIN1251"))
        val loaded = java.util.concurrent.atomic.AtomicInteger()
        val provider = SqlCompletionProvider({ listOf(CategoryData(Kind.TABLES, listOf("RDB\$RELATIONS"))) }, { db })
        provider.onLoaded = { loaded.incrementAndGet() }
        val statement = "select * from rdb\$relations r where r."
        try {
            proxy.cut()
            assertTrue(waitFor(30) { db.lost != null })
            // связь потеряна: одна попытка чтения, ошибка запоминается, цикла «Загрузка…» нет
            repeat(4) { provider.prefetch(statement); Thread.sleep(500) }
            assertEquals(1, loaded.get(), "чтение полей не должно повторяться по кругу")
            assertNull(db.cachedFieldInfo("RDB\$RELATIONS"))

            proxy.start(listenPort)
            db.reconnect()
            provider.prefetch(statement)
            assertTrue(waitFor(10) { db.cachedFieldInfo("RDB\$RELATIONS") != null }, "после переподключения поля читаются, запомненная ошибка не мешает")
        } finally {
            runCatching { db.close() }
            proxy.cut()
            System.clearProperty("avianfire.pingMs")
        }
    }
}
