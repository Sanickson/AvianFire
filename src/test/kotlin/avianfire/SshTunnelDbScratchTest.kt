package avianfire

import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.forward.AcceptAllForwardingFilter
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * База через SSH-туннель на живом Firebird (только чтение): встроенный SSH-сервер пересылает на локальный Firebird; проверяются
 * подключение, обрыв и восстановление (`Db.lost`, `Db.reconnect`), общий туннель двух баз, закрытие туннеля. Нужна `AVF_POOL_PATH`,
 * порт сервера `AVF_POOL_PORT` (по умолчанию 3050).
 */
class SshTunnelDbScratchTest {
    private val servers = ArrayList<SshServer>()
    private val dbs = ArrayList<Db>()

    @AfterTest fun tearDown() {
        dbs.forEach { runCatching { it.close() } }
        Tunnels.closeAll()
        servers.forEach { runCatching { it.stop(true) } }
        Servers.useFile(null)
    }

    private fun rsa(): KeyPair = KeyPairGenerator.getInstance("RSA").also { it.initialize(2048) }.generateKeyPair()

    private fun sshd(port: Int = 0, host: KeyPair = rsa()): SshServer = SshServer.setUpDefaultServer().also { s ->
        s.host = "127.0.0.1"; s.port = port
        s.keyPairProvider = KeyPairProvider.wrap(host)
        s.passwordAuthenticator = PasswordAuthenticator { u, p, _ -> u == "tester" && p == "secret" }
        s.forwardingFilter = AcceptAllForwardingFilter.INSTANCE
        s.start(); servers += s
    }

    private fun wait(seconds: Int, cond: () -> Boolean): Boolean {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (System.nanoTime() < end) { if (cond()) return true; Thread.sleep(100) }
        return cond()
    }

    private fun one(db: Db): Long = db.connection.createStatement().use { st -> st.executeQuery("select count(*) from rdb\$relations").use { it.next(); it.getLong(1) } }

    @Test fun databaseOverTunnelLossAndReconnect() {
        val path = System.getenv("AVF_POOL_PATH") ?: return println("SshTunnelDbScratchTest skipped")
        val fbPort = (System.getenv("AVF_POOL_PORT") ?: "3050").toInt()
        I18n.init("ru")
        val dir = Files.createTempDirectory("dbtunnel")
        Servers.useFile(dir.resolve("servers.json"))
        val secrets = SecretStore(dir.resolve("secrets.json"), object : KeychainAccess {
            var v: String? = null
            override fun read() = v
            override fun write(value: String) { v = value }
        }) { null }
        Tunnels.heartbeat = Duration.ofSeconds(1)
        Tunnels.ui = object : TunnelUi {
            override fun confirmHost(host: String, port: Int, type: String, fingerprint: String, previous: String?) = true
            override fun askSecret(what: String): String? = null
        }
        val hostKey = rsa()
        var ssh = sshd(host = hostKey); val sshPort = ssh.port
        val login = Credential(user = "tester").also { secrets.put(it.secretKey, "secret") }
        val route = RouteSpec(mutableListOf(HopSpec("127.0.0.1", sshPort, login)), "auto", "", fbPort)
        fun profile() = ConnectionProfile(
            "fb.example", fbPort, path, "SYSDBA", "masterkey", "WIN1251",
            tunnel = TunnelRequest("db-test", route, "127.0.0.1", "t", {}, secrets::get),
        )

        val db = Db(profile(), "через туннель").also { dbs += it }
        val tables = one(db)
        println("SPIKE база через туннель: таблиц=$tables, адрес=${db.effectiveProfile().host}:${db.effectiveProfile().port}, версия=${db.version}")
        assertTrue(tables > 0)
        assertEquals("127.0.0.1", db.effectiveProfile().host)

        // вторая база делит тот же туннель
        val db2 = Db(profile(), "вторая").also { dbs += it }
        assertEquals(db.effectiveProfile().port, db2.effectiveProfile().port, "общий туннель")
        assertEquals(tables, one(db2))

        // обрыв SSH-сервера: обе базы помечаются потерянными без обращения к ним
        val t0 = System.nanoTime()
        ssh.stop(true)
        assertTrue(wait(30) { db.lost != null && db2.lost != null }, "обе базы потеряны")
        println("SPIKE обрыв туннеля замечен за ${(System.nanoTime() - t0) / 1_000_000} мс: ${db.lost}")

        // сервер вернулся: переподключение чинит туннель и открывает соединение заново
        ssh = sshd(port = sshPort, host = hostKey)
        db.reconnect()
        assertNull(db.lost)
        assertEquals(tables, one(db))
        println("SPIKE переподключение базы через восстановленный туннель работает")

        // туннель закрыт вручную: базы теряют связь, а «Переподключиться» открывает его заново
        assertTrue(Tunnels.closeManual("db-test"))
        assertTrue(wait(10) { db.lost != null && db2.lost != null }, "обе базы потеряны после ручного закрытия")
        db.reconnect()
        assertNull(db.lost)
        assertEquals(tables, one(db))
        println("SPIKE после ручного закрытия база переоткрывает туннель и работает")
        db2.reconnect()
        assertEquals(db.effectiveProfile().port, db2.effectiveProfile().port, "общий туннель после повторного открытия")

        // закрытие обеих баз закрывает туннель
        db.close(); db2.close()
        assertTrue(wait(10) { Tunnels.find("db-test") == null }, "туннель закрыт после закрытия баз")
        assertNotNull(ssh)
    }
}
