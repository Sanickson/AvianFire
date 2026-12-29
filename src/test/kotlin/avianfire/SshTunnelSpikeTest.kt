package avianfire

import org.apache.sshd.agent.SshAgent
import org.apache.sshd.agent.SshAgentFactory
import org.apache.sshd.agent.SshAgentServer
import org.apache.sshd.agent.common.AbstractAgentProxy
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.keyverifier.ServerKeyVerifier
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.common.NamedResource
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.FilePasswordProvider
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.session.Session
import org.apache.sshd.common.session.SessionListener
import org.apache.sshd.common.util.buffer.Buffer
import org.apache.sshd.common.util.buffer.ByteArrayBuffer
import org.apache.sshd.common.util.net.SshdSocketAddress
import org.apache.sshd.common.util.threads.ThreadUtils
import org.apache.sshd.common.util.security.SecurityUtils
import org.apache.sshd.core.CoreModuleProperties
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.forward.AcceptAllForwardingFilter
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.sql.DriverManager
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Пробный SSH-туннель (этап A, docs/ssh/servers-tunnels.md): Apache MINA SSHD как клиент и как встроенный сервер в самом тесте.
 * Не часть приложения: проверяет, подходит ли библиотека (вход по паролю и ключам, цепочка, отпечаток хоста,
 * обрыв и keepalive, перезапуск туннеля, долгий запрос, время). Результаты печатаются строками `SPIKE ...`.
 * Тесты с Firebird нужны `AVF_POOL_PATH` (путь к базе на сервере, только чтение) и порт `AVF_POOL_PORT` (по умолчанию 3050).
 */
class SshTunnelSpikeTest {
    private val user = "tester"
    private val password = "secret"
    private fun say(s: String) = println("SPIKE $s")

    // ---- вспомогательное: сервера, цели, клиент --------------------------------------------------------------------

    private fun rsaKey(): KeyPair = KeyPairGenerator.getInstance("RSA").also { it.initialize(2048) }.generateKeyPair()

    private fun startServer(
        port: Int = 0, host: KeyPair = rsaKey(), authorized: List<KeyPair> = emptyList(),
    ): SshServer {
        val s = SshServer.setUpDefaultServer()
        s.host = "127.0.0.1"
        s.port = port
        s.keyPairProvider = KeyPairProvider.wrap(host)
        s.passwordAuthenticator = org.apache.sshd.server.auth.password.PasswordAuthenticator { u, p, _ -> u == user && p == password }
        s.publickeyAuthenticator = org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator { u, key, _ ->
            u == user && authorized.any { KeyUtils.compareKeys(it.public, key) }
        }
        s.forwardingFilter = AcceptAllForwardingFilter.INSTANCE
        s.start()
        return s
    }

    /** Цель пересылки без Firebird: возвращает всё принятое. */
    private class Echo {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port get() = server.localPort
        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val c = try { server.accept() } catch (e: Exception) { break }
                    thread(isDaemon = true) {
                        runCatching { val i = c.getInputStream(); val o = c.getOutputStream(); val b = ByteArray(4096)
                            while (true) { val n = i.read(b); if (n < 0) break; o.write(b, 0, n); o.flush() } }
                        runCatching { c.close() }
                    }
                }
            }
        }
        fun close() = runCatching { server.close() }
    }

    private fun echoRoundTrip(port: Int): Boolean = Socket("127.0.0.1", port).use { s ->
        s.soTimeout = 5000
        s.getOutputStream().write("ping".toByteArray()); s.getOutputStream().flush()
        val buf = ByteArray(4); var got = 0
        while (got < 4) { val n = s.getInputStream().read(buf, got, 4 - got); if (n < 0) break; got += n }
        String(buf, 0, got) == "ping"
    }

    /** Клиент с проверкой отпечатка хоста: запоминает первый и отвергает смену. */
    private class Fingerprints : ServerKeyVerifier {
        val known = HashMap<String, String>()
        val events = CopyOnWriteArrayList<String>()
        override fun verifyServerKey(session: ClientSession, remote: java.net.SocketAddress, key: java.security.PublicKey): Boolean {
            val fp = KeyUtils.getFingerPrint(key)
            val addr = (remote as java.net.InetSocketAddress).port.toString()
            val old = known[addr]
            return when {
                old == null -> { known[addr] = fp; events += "first:$addr"; true }
                old == fp -> true
                else -> { events += "CHANGED:$addr"; false }
            }
        }
    }

    private fun newClient(verifier: ServerKeyVerifier, heartbeatSeconds: Long = 0, maxMissed: Int = 2): SshClient {
        val c = SshClient.setUpDefaultClient()
        c.serverKeyVerifier = verifier
        if (heartbeatSeconds > 0) {
            CoreModuleProperties.HEARTBEAT_INTERVAL.set(c, Duration.ofSeconds(heartbeatSeconds))
            CoreModuleProperties.HEARTBEAT_NO_REPLY_MAX.set(c, maxMissed)
        }
        c.start()
        return c
    }

    private fun open(client: SshClient, port: Int, login: String = user, auth: (ClientSession) -> Unit = { it.addPasswordIdentity(password) }): ClientSession {
        val s = client.connect(login, "127.0.0.1", port).verify(10, TimeUnit.SECONDS).session
        auth(s)
        s.auth().verify(10, TimeUnit.SECONDS)
        return s
    }

    private fun forward(s: ClientSession, targetPort: Int, localPort: Int = 0): Int =
        s.createLocalPortForwardingTracker(SshdSocketAddress("127.0.0.1", localPort), SshdSocketAddress("127.0.0.1", targetPort))
            .boundAddress.port

    /** Прокси, который можно заморозить (молчащий обрыв, как отключённый VPN) или оборвать. */
    private class Proxy(private val targetPort: Int) {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val sockets = CopyOnWriteArrayList<Socket>()
        @Volatile var frozen = false
        val port get() = server.localPort
        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val c = try { server.accept() } catch (e: Exception) { break }
                    val u = try { Socket("127.0.0.1", targetPort) } catch (e: Exception) { c.close(); continue }
                    sockets += c; sockets += u
                    pipe(c, u); pipe(u, c)
                }
            }
        }
        private fun pipe(from: Socket, to: Socket) = thread(isDaemon = true) {
            try {
                val b = ByteArray(8192)
                while (true) {
                    val n = from.getInputStream().read(b)
                    if (n < 0) break
                    if (frozen) continue
                    to.getOutputStream().write(b, 0, n); to.getOutputStream().flush()
                }
            } catch (e: Exception) {
            } finally { runCatching { from.close() }; runCatching { to.close() } }
        }
        fun freeze() { frozen = true }
        fun cut() { runCatching { server.close() }; sockets.forEach { runCatching { it.close() } } }
    }

    private fun closedLatch(s: Session): CountDownLatch {
        val l = CountDownLatch(1)
        s.addSessionListener(object : SessionListener { override fun sessionClosed(session: Session) { l.countDown() } })
        return l
    }

    private fun fbPort() = (System.getenv("AVF_POOL_PORT") ?: "3050").toInt()
    private fun fbPath() = System.getenv("AVF_POOL_PATH")

    private fun <T> fbQuery(port: Int, sql: String, read: (java.sql.ResultSet) -> T): T =
        DriverManager.getConnection(
            "jdbc:firebirdsql://127.0.0.1:$port/${fbPath()}?encoding=WIN1251&connectTimeout=20", "SYSDBA", "masterkey",
        ).use { c -> c.createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); read(rs) } } }

    // ---- проверки -------------------------------------------------------------------------------------------------

    @Test
    fun passwordAndRsaKeyAuthWithEcho() {
        val echo = Echo(); val clientKey = rsaKey()
        val server = startServer(authorized = listOf(clientKey))
        val client = newClient(Fingerprints())
        try {
            val t0 = System.nanoTime()
            val s1 = open(client, server.port)
            val p1 = forward(s1, echo.port)
            say("password: туннель поднят за ${(System.nanoTime() - t0) / 1_000_000} мс, эхо=${echoRoundTrip(p1)}")
            assertTrue(echoRoundTrip(p1))
            s1.close(false)

            val s2 = open(client, server.port) { it.addPublicKeyIdentity(clientKey) }
            assertTrue(echoRoundTrip(forward(s2, echo.port)))
            say("rsa-ключ из памяти: вход и туннель работают")
            s2.close(false)

            assertFailsWith<Exception> { open(client, server.port) { it.addPasswordIdentity("wrong") } }
            say("неверный пароль отвергнут")
        } finally { client.stop(); server.stop(true); echo.close() }
    }

    @Test
    fun keyFilesWithPassphrase() {
        val dir = Files.createTempDirectory("avf-keys").toFile()
        val types = listOf(
            "ed25519 (OpenSSH)" to listOf("-t", "ed25519"),
            "rsa 3072 (OpenSSH)" to listOf("-t", "rsa", "-b", "3072"),
            "ecdsa 256 (OpenSSH)" to listOf("-t", "ecdsa", "-b", "256"),
            "rsa (PEM)" to listOf("-t", "rsa", "-b", "2048", "-m", "PEM"),
        )
        val echo = Echo()
        val results = ArrayList<String>()
        var rsaOk = false
        try {
            for ((label, args) in types) {
                val f = File(dir, "k" + results.size)
                val pr = ProcessBuilder(listOf("ssh-keygen", "-q") + args + listOf("-N", "passphrase", "-f", f.path))
                    .redirectErrorStream(true).start()
                val out = pr.inputStream.bufferedReader().readText(); pr.waitFor()
                if (pr.exitValue() != 0) { results += "$label: ssh-keygen не создал ключ: $out"; continue }
                val verdict = try {
                    val pairs = Files.newInputStream(f.toPath()).use {
                        SecurityUtils.loadKeyPairIdentities(null, NamedResource.ofName(f.name), it, FilePasswordProvider.of("passphrase"))
                    }.toList()
                    if (pairs.isEmpty()) "ключ не прочитан" else {
                        val server = startServer(authorized = pairs)
                        val client = newClient(Fingerprints())
                        try {
                            val s = open(client, server.port) { sess -> pairs.forEach { sess.addPublicKeyIdentity(it) } }
                            val ok = echoRoundTrip(forward(s, echo.port)); s.close(false)
                            if (ok) "работает" else "вход есть, туннель не пошёл"
                        } finally { client.stop(); server.stop(true) }
                    }
                } catch (e: Throwable) { "НЕ РАБОТАЕТ: ${e.javaClass.simpleName}: ${e.message?.take(120)}" }
                results += "$label: $verdict"
                if (label.startsWith("rsa 3072") && verdict == "работает") rsaOk = true
            }
            results.forEach { say("ключ с passphrase, $it") }
            assertTrue(rsaOk, "rsa-ключ с passphrase должен читаться")
        } finally { echo.close(); dir.deleteRecursively() }
    }

    @Test
    fun chainOfTwoServers() {
        val echo = Echo()
        val ssh2 = startServer()
        val ssh1 = startServer()
        val client = newClient(Fingerprints())
        try {
            val t0 = System.nanoTime()
            val s1 = open(client, ssh1.port)
            // звено 1: локальный порт, который ведёт на SSH-2 (SSH-2 «виден» только из SSH-1)
            val hop = forward(s1, ssh2.port)
            val s2 = open(client, hop)
            val p = forward(s2, echo.port)
            say("цепочка из двух: поднята за ${(System.nanoTime() - t0) / 1_000_000} мс, эхо=${echoRoundTrip(p)}")
            assertTrue(echoRoundTrip(p))
            s2.close(false); s1.close(false)
        } finally { client.stop(); ssh1.stop(true); ssh2.stop(true); echo.close() }
    }

    @Test
    fun hostKeyFirstUseAndChange() {
        val hostA = rsaKey(); val hostB = rsaKey()
        val v = Fingerprints()
        val client = newClient(v)
        var server = startServer(host = hostA)
        val port = server.port
        try {
            open(client, port).close(false)
            open(client, port).close(false)
            server.stop(true)
            server = startServer(port = port, host = hostB)
            assertFailsWith<Exception> { open(client, port) }
            say("отпечаток хоста: события=${v.events}; смена ключа на том же порту отвергнута")
            assertTrue(v.events.contains("CHANGED:$port"))
        } finally { client.stop(); server.stop(true) }
    }

    @Test
    fun dropDetectionAndRebuild() {
        val echo = Echo()
        val host = rsaKey()
        val server = startServer(host = host)
        val proxy = Proxy(server.port)
        val client = newClient(Fingerprints(), heartbeatSeconds = 2, maxMissed = 2)
        try {
            // молчащий обрыв
            var s = open(client, proxy.port)
            var local = forward(s, echo.port)
            assertTrue(echoRoundTrip(local))
            val closed = closedLatch(s)
            proxy.freeze()
            val t0 = System.nanoTime()
            val detected = closed.await(40, TimeUnit.SECONDS)
            say("молчащий обрыв (keepalive 2 с, 2 пропуска): обнаружен=$detected за ${(System.nanoTime() - t0) / 1_000_000} мс")
            assertTrue(detected)

            // чистый обрыв (RST)
            val proxy2 = Proxy(server.port)
            s = open(client, proxy2.port)
            local = forward(s, echo.port)
            val closed2 = closedLatch(s)
            val t1 = System.nanoTime()
            proxy2.cut()
            val detected2 = closed2.await(40, TimeUnit.SECONDS)
            say("чистый обрыв: обнаружен=$detected2 за ${(System.nanoTime() - t1) / 1_000_000} мс")
            assertTrue(detected2)

            // перестроение: тот же локальный порт, затем новый
            val proxy3 = Proxy(server.port)
            s = open(client, proxy3.port)
            local = forward(s, echo.port)
            s.close(false)
            Thread.sleep(300)
            val s3 = open(client, server.port)
            val again = forward(s3, echo.port, localPort = local)
            say("перестроение: прежний локальный порт $local ${if (again == local) "занят заново" else "не совпал ($again)"}, эхо=${echoRoundTrip(again)}")
            assertEquals(local, again)
            assertTrue(echoRoundTrip(again))
            s3.close(false)
        } finally { client.stop(); server.stop(true); echo.close() }
    }

    @Test
    fun firebirdThroughTunnelAndLongQuery() {
        val path = fbPath() ?: return say("firebird: пропущено (нет AVF_POOL_PATH)")
        val server = startServer()
        val client = newClient(Fingerprints(), heartbeatSeconds = 2, maxMissed = 2)
        try {
            val t0 = System.nanoTime()
            val s = open(client, server.port)
            val local = forward(s, fbPort())
            val n = fbQuery(local, "select count(*) from rdb\$relations") { it.getLong(1) }
            say("firebird через туннель: таблиц=$n, подключение и запрос за ${(System.nanoTime() - t0) / 1_000_000} мс (база $path)")
            assertTrue(n > 0)

            // Долгий запрос при включённом keepalive 2 с: не должен рваться. Цикл в EXECUTE BLOCK подбирается по времени.
            val block = "execute block returns (c bigint) as declare i bigint = 0; begin while (i < 60000000) do i = i + 1; c = i; suspend; end"
            val t1 = System.nanoTime()
            val c = fbQuery(local, block) { it.getLong(1) }
            val sec = (System.nanoTime() - t1) / 1_000_000_000.0
            say("долгий запрос через туннель с keepalive 2 с: результат=$c за %.1f с, сессия жива=${s.isOpen}".format(sec))
            assertTrue(s.isOpen)
            s.close(false)
        } finally { client.stop(); server.stop(true) }
    }

    // ====== Этап B: настоящий OpenSSH (свой sshd на 127.0.0.1, высокий порт, без root) и настоящий ssh-agent ===========

    private val osUser: String = System.getProperty("user.name")

    private fun run(vararg cmd: String, env: Map<String, String> = emptyMap()): String {
        val pb = ProcessBuilder(*cmd).redirectErrorStream(true)
        pb.environment().putAll(env)
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        val code = p.waitFor()
        check(code == 0) { "${cmd.joinToString(" ")} → код $code: $out" }
        return out
    }

    private fun keygen(file: File, vararg args: String) { run("ssh-keygen", "-q", *args, "-N", "", "-f", file.path) }

    private fun freePort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    /** Настоящий sshd из системы: слушает только 127.0.0.1, только вход по ключу, запускается от текущего пользователя. */
    private class RealSshd(val dir: File, val authorized: List<File>, val port: Int = freePortStatic()) {
        companion object {
            fun freePortStatic(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        }
        val hostKey = File(dir, "host")
        private var proc: Process? = null
        private val log = StringBuffer()

        init {
            if (!hostKey.exists()) ProcessBuilder("ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", hostKey.path)
                .redirectErrorStream(true).start().also { it.inputStream.readBytes(); it.waitFor() }
            File(dir, "authorized_keys").writeText(authorized.joinToString("") { File(it.path + ".pub").readText() })
            File(dir, "sshd_config").writeText(
                """
                Port $port
                ListenAddress 127.0.0.1
                HostKey ${hostKey.path}
                PidFile ${dir.path}/sshd.pid
                AuthorizedKeysFile ${dir.path}/authorized_keys
                PasswordAuthentication no
                KbdInteractiveAuthentication no
                PubkeyAuthentication yes
                UsePAM no
                StrictModes no
                AllowTcpForwarding yes
                """.trimIndent() + "\n",
            )
            start()
        }

        fun start() {
            val p = ProcessBuilder("/usr/sbin/sshd", "-D", "-e", "-f", File(dir, "sshd_config").path).redirectErrorStream(true).start()
            proc = p
            thread(isDaemon = true) { runCatching { p.inputStream.bufferedReader().forEachLine { log.append(it).append('\n') } } }
            val end = System.nanoTime() + 10_000_000_000L
            while (System.nanoTime() < end) {
                if (runCatching { Socket("127.0.0.1", port).close() }.isSuccess) return
                check(p.isAlive) { "sshd завершился: $log" }
                Thread.sleep(100)
            }
            error("sshd не начал слушать порт $port: $log")
        }

        /** Убивает и главный процесс, и дочерние процессы соединений (иначе открытые сессии продолжают жить, как при reload службы). */
        fun stop() {
            val p = proc ?: return
            p.toHandle().descendants().forEach { it.destroyForcibly() }
            p.destroyForcibly().waitFor(); proc = null
        }
        fun output() = log.toString()
        /** Отпечаток ключа хоста как печатает ssh-keygen: `SHA256:...` */
        fun fingerprint(): String = ProcessBuilder("ssh-keygen", "-l", "-f", hostKey.path + ".pub").start()
            .inputStream.bufferedReader().readText().split(" ")[1]
    }

    /** Агент поверх unix-сокета (JDK 17), в MINA встроенный клиент требует нативную Tomcat APR. Нужен только обмен сообщениями. */
    private class UnixSocketAgent(private val path: String) : AbstractAgentProxy(ThreadUtils.newFixedThreadPool("spike-agent", 1)) {
        override fun request(buffer: Buffer): Buffer {
            SocketChannel.open(UnixDomainSocketAddress.of(path)).use { ch ->
                val out = ByteBuffer.wrap(buffer.array(), buffer.rpos(), buffer.available())
                while (out.hasRemaining()) ch.write(out)
                val head = ByteBuffer.allocate(4); readFully(ch, head)
                val len = head.getInt(0)
                val body = ByteBuffer.allocate(len); readFully(ch, body)
                return ByteArrayBuffer(body.array())
            }
        }
        private fun readFully(ch: SocketChannel, b: ByteBuffer) { while (b.hasRemaining()) if (ch.read(b) < 0) error("агент закрыл сокет") }
        override fun isOpen() = true
    }

    private class UnixAgentFactory(val path: String) : SshAgentFactory {
        override fun getChannelForwardingFactories(manager: org.apache.sshd.common.FactoryManager) =
            emptyList<org.apache.sshd.common.channel.ChannelFactory>()
        override fun createClient(session: org.apache.sshd.common.session.Session, manager: org.apache.sshd.common.FactoryManager): SshAgent =
            UnixSocketAgent(path)
        override fun createServer(service: org.apache.sshd.common.session.ConnectionService): SshAgentServer =
            throw UnsupportedOperationException()
    }

    private fun tmpDir(): File = Files.createTempDirectory("avf").toFile()

    @Test
    fun realSshdKeysFingerprintAndKeepalive() {
        val dir = tmpDir(); val echo = Echo()
        val k1 = File(dir, "k_ed"); keygen(k1, "-t", "ed25519")
        val k2 = File(dir, "k_rsa"); keygen(k2, "-t", "rsa", "-b", "3072")
        val k3 = File(dir, "k_pass")
        run("ssh-keygen", "-q", "-t", "ed25519", "-N", "passphrase", "-f", k3.path)
        val sshd = RealSshd(dir, listOf(k1, k2, k3))
        val fp = Fingerprints()
        val client = newClient(fp, heartbeatSeconds = 2, maxMissed = 2)
        try {
            for ((f, pass) in listOf(k1 to "", k2 to "", k3 to "passphrase")) {
                val pairs = Files.newInputStream(f.toPath()).use {
                    SecurityUtils.loadKeyPairIdentities(null, NamedResource.ofName(f.name), it, FilePasswordProvider.of(pass)).toList()
                }
                val s = open(client, sshd.port, osUser) { sess -> pairs.forEach { sess.addPublicKeyIdentity(it) } }
                val ok = echoRoundTrip(forward(s, echo.port))
                say("настоящий sshd: вход ключом ${f.name}${if (pass.isNotEmpty()) " (с passphrase)" else ""}: ${if (ok) "работает" else "ТУННЕЛЬ НЕ ПОШЁЛ"}")
                assertTrue(ok)
                s.close(false)
            }
            // отпечаток хоста: то, что запомнил MINA, равно тому, что считает ssh-keygen
            val known = fp.known[sshd.port.toString()]
            say("отпечаток хоста: MINA=$known, ssh-keygen=${sshd.fingerprint()}")
            assertEquals(sshd.fingerprint(), known)

            // keepalive терпит настоящий OpenSSH (ответ на «keepalive@sshd.apache.org» это REQUEST_FAILURE) в простое
            val s = open(client, sshd.port, osUser) { sess ->
                Files.newInputStream(k1.toPath()).use { SecurityUtils.loadKeyPairIdentities(null, NamedResource.ofName("k"), it, null).forEach { kp -> sess.addPublicKeyIdentity(kp) } }
            }
            val local = forward(s, echo.port)
            Thread.sleep(9000)
            say("настоящий sshd: простой 9 с при keepalive 2 с: сессия жива=${s.isOpen}, эхо=${if (s.isOpen) echoRoundTrip(local) else false}")
            assertTrue(s.isOpen && echoRoundTrip(local))
            s.close(false)
        } finally { client.stop(); sshd.stop(); echo.close(); dir.deleteRecursively() }
    }

    @Test
    fun realSshdWithRealSshAgent() {
        val dir = tmpDir(); val echo = Echo()
        val ed = File(dir, "k_ed"); keygen(ed, "-t", "ed25519")
        val rsa = File(dir, "k_rsa"); keygen(rsa, "-t", "rsa", "-b", "3072")
        val sock = File(dir, "agent.sock")
        val sshd = RealSshd(dir, listOf(ed, rsa))
        val agent = ProcessBuilder("ssh-agent", "-D", "-a", sock.path).redirectErrorStream(true).start()
        try {
            val end = System.nanoTime() + 5_000_000_000L
            while (!sock.exists() && System.nanoTime() < end) Thread.sleep(50)
            check(sock.exists()) { "ssh-agent не создал сокет" }
            val env = mapOf("SSH_AUTH_SOCK" to sock.path)
            val client = newClient(Fingerprints())
            client.agentFactory = UnixAgentFactory(sock.path)
            try {
                // пустой агент: вход невозможен
                assertFailsWith<Exception> { open(client, sshd.port, osUser) { } }
                say("ssh-agent пустой: вход отвергнут")

                for ((label, key) in listOf("ed25519" to ed, "rsa 3072" to rsa)) {
                    run("ssh-add", "-D", env = env)
                    run("ssh-add", key.path, env = env)
                    val s = open(client, sshd.port, osUser) { }
                    val ok = echoRoundTrip(forward(s, echo.port)); s.close(false)
                    say("ssh-agent (настоящий, unix-сокет), ключ $label: ${if (ok) "вход и туннель работают" else "ТУННЕЛЬ НЕ ПОШЁЛ"}")
                    assertTrue(ok)
                }
            } finally { client.stop() }
        } finally { agent.destroyForcibly(); sshd.stop(); echo.close(); dir.deleteRecursively() }
    }

    @Test
    fun realSshdChainAndRebuildAfterRestart() {
        val dir1 = tmpDir(); val dir2 = tmpDir(); val echo = Echo()
        val k = File(dir1, "k"); keygen(k, "-t", "ed25519")
        val sshd1 = RealSshd(dir1, listOf(k)); val sshd2 = RealSshd(dir2, listOf(k))
        val fp = Fingerprints()
        val client = newClient(fp, heartbeatSeconds = 2, maxMissed = 2)
        fun auth(sess: ClientSession) = Files.newInputStream(k.toPath()).use {
            SecurityUtils.loadKeyPairIdentities(null, NamedResource.ofName("k"), it, null).forEach { kp -> sess.addPublicKeyIdentity(kp) }
        }
        try {
            val s1 = open(client, sshd1.port, osUser, ::auth)
            val hop = forward(s1, sshd2.port)
            val s2 = open(client, hop, osUser, ::auth)
            val local = forward(s2, echo.port)
            say("настоящие sshd, цепочка из двух: эхо=${echoRoundTrip(local)}")
            assertTrue(echoRoundTrip(local))

            // убиваем первый sshd: сессии рвутся (RST), как при падении шлюза
            val closed = closedLatch(s1)
            val t0 = System.nanoTime()
            sshd1.stop()
            val detected = closed.await(30, TimeUnit.SECONDS)
            say("настоящий sshd убит: обрыв обнаружен=$detected за ${(System.nanoTime() - t0) / 1_000_000} мс")
            assertTrue(detected)

            // тот же sshd поднят заново (тот же ключ хоста и порт): перестроение цепочки с тем же отпечатком
            sshd1.start()
            val s1b = open(client, sshd1.port, osUser, ::auth)
            val hopB = forward(s1b, sshd2.port)
            val s2b = open(client, hopB, osUser, ::auth)
            val localB = forward(s2b, echo.port)
            say("перестроение после перезапуска sshd: эхо=${echoRoundTrip(localB)}, события отпечатков=${fp.events}")
            assertTrue(echoRoundTrip(localB))
            s2b.close(false); s1b.close(false)
        } finally { client.stop(); sshd1.stop(); sshd2.stop(); echo.close(); dir1.deleteRecursively(); dir2.deleteRecursively() }
    }
}
