package avianfire

import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.forward.AcceptAllForwardingFilter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Туннели, серверы и связка ключей на встроенном SSH-сервере (без внешних серверов): [Tunnels], [Servers], [ProxyRelay]. */
class SshTunnelsTest {
    private val user = "tester"
    private val pw = "secret"

    private class KeychainStub(var value: String? = null) : KeychainAccess {
        override fun read() = value
        override fun write(value: String) { this.value = value }
    }

    private lateinit var secrets: SecretStore
    private val servers = ArrayList<SshServer>()
    private val closers = ArrayList<AutoCloseable>()
    private lateinit var asked: CopyOnWriteArrayList<String>
    private var trustAnswer = true

    @BeforeTest fun setUp() {
        I18n.init("ru")
        val dir = Files.createTempDirectory("tunnels")
        Servers.useFile(dir.resolve("servers.json"))
        secrets = SecretStore(dir.resolve("secrets.json"), KeychainStub()) { null }
        asked = CopyOnWriteArrayList()
        trustAnswer = true
        Tunnels.heartbeat = Duration.ofSeconds(1)
        Tunnels.heartbeatMisses = 2
        Tunnels.ui = object : TunnelUi {
            override fun confirmHost(host: String, port: Int, type: String, fingerprint: String, previous: String?): Boolean {
                asked += "host:$port:${if (previous == null) "first" else "changed"}"
                return trustAnswer
            }
            override fun askSecret(what: String): String? { asked += "secret"; return null }
        }
    }

    @AfterTest fun tearDown() {
        Tunnels.closeAll()
        closers.forEach { runCatching { it.close() } }
        servers.forEach { runCatching { it.stop(true) } }
        Servers.useFile(null)
    }

    private fun rsa(): KeyPair = KeyPairGenerator.getInstance("RSA").also { it.initialize(2048) }.generateKeyPair()

    private fun sshd(port: Int = 0, host: KeyPair = rsa(), forwarding: Boolean = true): SshServer {
        val s = SshServer.setUpDefaultServer()
        s.host = "127.0.0.1"; s.port = port
        s.keyPairProvider = KeyPairProvider.wrap(host)
        s.passwordAuthenticator = PasswordAuthenticator { u, p, _ -> u == user && p == pw }
        s.publickeyAuthenticator = PublickeyAuthenticator { _, _, _ -> false }
        s.forwardingFilter = if (forwarding) AcceptAllForwardingFilter.INSTANCE else org.apache.sshd.server.forward.RejectAllForwardingFilter.INSTANCE
        s.start()
        servers += s
        return s
    }

    private class Echo : AutoCloseable {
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
        override fun close() { runCatching { server.close() } }
    }

    private fun echo(): Echo = Echo().also { closers += it }

    private fun echoes(port: Int): Boolean = try {
        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 5000
            s.getOutputStream().write("ping".toByteArray()); s.getOutputStream().flush()
            val buf = ByteArray(4); var got = 0
            while (got < 4) { val n = s.getInputStream().read(buf, got, 4 - got); if (n < 0) break; got += n }
            String(buf, 0, got) == "ping"
        }
    } catch (e: Exception) { false }

    /** Собственный пароль: секрет кладётся в хранилище теста. */
    private fun passwordLogin(): Credential = Credential(user = user).also { secrets.put(it.secretKey, pw) }

    private fun hop(port: Int, login: Credential = passwordLogin()) = HopSpec("127.0.0.1", port, login)

    private fun request(key: String, route: RouteSpec, target: Echo) =
        TunnelRequest(key, route.also { it.fbPort = target.port }, "127.0.0.1", key, {}, secrets::get)

    private fun route(vararg hops: HopSpec, tunnelPort: String = "auto") = RouteSpec(hops.toMutableList(), tunnelPort)

    private fun fixedFreePort() = ServerSocket(0).use { it.localPort }

    // ----------------------------------------------------------------------------------------------------------------

    @Test fun oneHopSharedBetweenLeasesAndClosedWithTheLast() {
        val e = echo(); val ssh = sshd()
        val req = request("k1", route(hop(ssh.port)), e)
        val a = Tunnels.acquire(req)
        val b = Tunnels.acquire(req)
        assertEquals(a.port, b.port, "второй получает тот же туннель")
        assertTrue(echoes(a.port))
        a.close()
        assertTrue(echoes(b.port), "пока есть вторая ссылка, туннель жив")
        b.close()
        assertNull(Tunnels.find("k1"))
        assertFalse(echoes(b.port), "последняя ссылка закрыла туннель")
    }

    @Test fun chainOfTwoBuiltFromServersAndForward() {
        val e = echo(); val ssh2 = sshd(); val ssh1 = sshd()
        val outer = Server(name = "outer", host = "127.0.0.1", sshPort = ssh1.port, login = passwordLogin())
        // второе звено видно только из первого, но в тесте оба на 127.0.0.1, поэтому достаточно портов
        val inner = Server(name = "inner", host = "127.0.0.1", sshPort = ssh2.port, login = passwordLogin(), viaId = outer.id)
        Servers.book().servers += listOf(outer, inner)
        val fw = PortForward(name = "fb", serverId = inner.id, remotePort = e.port)
        Servers.book().forwards += fw
        val r = Servers.routeOf(fw)
        assertEquals(listOf(ssh1.port, ssh2.port), r.hops.map { it.port }, "порядок: сначала внешний сервер")
        val req = Servers.requestOf(fw)
        assertEquals("fwd:${fw.id}", req.key)
        Tunnels.acquire(TunnelRequest(req.key, req.route, "", "t", {}, secrets::get)).use { assertTrue(echoes(it.port)) }
    }
    @Test fun chainCycleAndTooLongAreRejected() {
        val a = Server(name = "a", host = "h"); val b = Server(name = "b", host = "h", viaId = a.id)
        a.viaId = b.id
        Servers.book().servers += listOf(a, b)
        assertFailsWith<IllegalStateException> { Servers.chain(a) }
        assertFalse(Servers.canVia(a, b), "нельзя выбрать b для a: цепочка b ведёт к a")
        val c = Server(name = "c", host = "h")
        Servers.book().servers += c
        assertTrue(Servers.canVia(c, Server(name = "d", host = "h")))
    }

    @Test fun hostFingerprintFirstUseRejectedAcceptedAndChanged() {
        val e = echo(); val hostA = rsa(); val hostB = rsa()
        var ssh = sshd(host = hostA); val port = ssh.port
        val req = request("hk", route(hop(port)), e)
        trustAnswer = false
        val err = assertFailsWith<TunnelException> { Tunnels.acquire(req) }
        assertTrue(err.message!!.contains("не подтверждён"), err.message)
        assertEquals(listOf("host:$port:first"), asked.toList())
        assertNull(Servers.knownHost("127.0.0.1", port), "отказ ничего не запоминает")

        trustAnswer = true; asked.clear()
        Tunnels.acquire(req).close()
        assertEquals(listOf("host:$port:first"), asked.toList())
        assertNotNull(Servers.knownHost("127.0.0.1", port))

        asked.clear()
        Tunnels.acquire(req).close()
        assertTrue(asked.isEmpty(), "известный отпечаток не спрашивается снова")

        // на том же порту другой ключ: предупреждение, отказ
        ssh.stop(true)
        ssh = sshd(port = port, host = hostB)
        trustAnswer = false
        val err2 = assertFailsWith<TunnelException> { Tunnels.acquire(req) }
        assertTrue(err2.message!!.contains("изменился"), err2.message)
        assertEquals(listOf("host:$port:changed"), asked.toList())
        assertEquals(KeyUtils.getFingerPrint(hostA.public), Servers.knownHost("127.0.0.1", port)!!.fingerprint, "прежний отпечаток остался")
    }

    @Test fun wrongPasswordGivesReadableError() {
        val e = echo(); val ssh = sshd()
        val bad = Credential(user = user).also { secrets.put(it.secretKey, "wrong") }
        val err = assertFailsWith<TunnelException> { Tunnels.acquire(request("bad", route(hop(ssh.port, bad)), e)) }
        assertTrue(err.message!!.contains("не принял вход"), err.message)
        assertNull(Tunnels.find("bad"), "неудачный подъём не оставляет туннель")
    }

    @Test fun missingSecretAsksAndRefusalIsAnError() {
        val e = echo(); val ssh = sshd()
        val noSecret = Credential(user = user)
        val err = assertFailsWith<TunnelException> { Tunnels.acquire(request("ns", route(hop(ssh.port, noSecret)), e)) }
        assertTrue(err.message!!.contains("не задан"), err.message)
        assertEquals(listOf("host:${ssh.port}:first", "secret"), asked.toList())
    }

    @Test fun fixedPortIsUsedAndBusyPortIsReported() {
        val e = echo(); val ssh = sshd()
        val port = fixedFreePort()
        Tunnels.acquire(request("fx", route(hop(ssh.port), tunnelPort = port.toString()), e)).use {
            assertEquals(port, it.port)
            assertTrue(echoes(port))
        }
        ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).use {
            val err = assertFailsWith<TunnelException> { Tunnels.acquire(request("fx2", route(hop(ssh.port), tunnelPort = port.toString()), e)) }
            assertTrue(err.message!!.contains("занят"), err.message)
        }
        val bad = assertFailsWith<TunnelException> { Tunnels.acquire(request("fx3", route(hop(ssh.port), tunnelPort = "abc"), e)) }
        assertTrue(bad.message!!.contains("abc"))
    }

    @Test fun autoPortIsRememberedAndPreferred() {
        val e = echo(); val ssh = sshd()
        var remembered = 0
        val r = route(hop(ssh.port)).also { it.fbPort = e.port }
        val first = Tunnels.acquire(TunnelRequest("ap", r, "127.0.0.1", "t", { remembered = it }, secrets::get))
        val port = first.port
        assertEquals(port, remembered)
        first.close()
        r.lastAutoPort = port
        Tunnels.acquire(TunnelRequest("ap", r, "127.0.0.1", "t", { remembered = it }, secrets::get)).use { assertEquals(port, it.port, "прежний порт занимается снова, если свободен") }
    }

    @Test fun lossIsReportedAndEnsureRebuildsOnTheSamePort() {
        val e = echo(); val hostKey = rsa()
        var ssh = sshd(host = hostKey); val sshPort = ssh.port
        val lease = Tunnels.acquire(request("loss", route(hop(sshPort)), e))
        val port = lease.port
        assertTrue(echoes(port))
        val broken = CountDownLatch(1)
        lease.tunnel.onBroken += { broken.countDown() }
        assertTrue(lease.tunnel.check(), "проверка до Firebird проходит, пока цепочка жива")

        ssh.stop(true)
        assertTrue(broken.await(20, TimeUnit.SECONDS), "обрыв замечен")
        assertNotNull(lease.tunnel.broken)
        assertFalse(lease.tunnel.alive())
        assertFalse(lease.tunnel.check())

        // сервер вернулся (тот же ключ хоста и порт): ensure поднимает цепочку заново, порт прежний
        ssh = sshd(port = sshPort, host = hostKey)
        lease.tunnel.ensure()
        assertNull(lease.tunnel.broken)
        assertEquals(port, lease.tunnel.port)
        assertTrue(echoes(port))
        assertTrue(lease.tunnel.check())
        lease.close()
    }

    @Test fun ensureKeepsLiveHopsAndRebuildsOnlyFromTheDeadOne() {
        val e = echo(); val ssh2 = sshd(); val ssh1 = sshd()
        val lease = Tunnels.acquire(request("chain", route(hop(ssh1.port), hop(ssh2.port)), e))
        val port = lease.port
        assertTrue(echoes(port))
        val first = lease.tunnel.toString()
        // роняем только второе звено (соединения второго сервера), первое остаётся
        val gone = CountDownLatch(1)
        lease.tunnel.onBroken += { gone.countDown() }
        val p2 = ssh2.port
        ssh2.stop(true)
        assertTrue(gone.await(20, TimeUnit.SECONDS))
        sshd(port = p2, host = rsa()) // другой ключ хоста: отпечаток спросится заново (trustAnswer = true), первое звено не трогается
        asked.clear()
        lease.tunnel.ensure()
        assertEquals(listOf("host:$p2:changed"), asked.toList(), "спрашивается только про пересобранное звено")
        assertTrue(echoes(lease.tunnel.port))
        assertEquals(first, lease.tunnel.toString())
        lease.close()
    }

    // ---------- прокси ----------

    /** Простой прокси для проверки: SOCKS5 без входа или HTTP CONNECT; считает рукопожатия и запоминает запрошенную цель. */
    private class FakeProxy(val socks: Boolean, val needUser: String? = null) : AutoCloseable {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port get() = server.localPort
        val requested = CopyOnWriteArrayList<String>()
        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val c = try { server.accept() } catch (e: Exception) { break }
                    thread(isDaemon = true) { runCatching { serve(c) }.onFailure { runCatching { c.close() } } }
                }
            }
        }
        private fun serve(c: Socket) {
            val i = c.getInputStream(); val o = c.getOutputStream()
            val host: String; val port: Int
            if (socks) {
                val g = ByteArray(2); i.readNBytes(g, 0, 2); i.readNBytes(g[1].toInt() and 0xFF)
                if (needUser != null) {
                    o.write(byteArrayOf(5, 2)); o.flush()
                    i.read() // версия
                    val u = String(i.readNBytes(i.read())); val p = String(i.readNBytes(i.read()))
                    if (u != needUser || p != "pp") { o.write(byteArrayOf(1, 1)); o.flush(); c.close(); return }
                    o.write(byteArrayOf(1, 0))
                } else o.write(byteArrayOf(5, 0))
                o.flush()
                val h = i.readNBytes(4)
                host = String(i.readNBytes(i.read())); val pb = i.readNBytes(2)
                port = ((pb[0].toInt() and 0xFF) shl 8) or (pb[1].toInt() and 0xFF)
                o.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0)); o.flush()
            } else {
                val sb = StringBuilder()
                while (!sb.endsWith("\r\n\r\n")) sb.append(i.read().toChar())
                val line = sb.lineSequence().first().split(" ")
                host = line[1].substringBeforeLast(":"); port = line[1].substringAfterLast(":").toInt()
                if (needUser != null && !sb.contains("Proxy-Authorization: Basic " + java.util.Base64.getEncoder().encodeToString("$needUser:pp".toByteArray()))) {
                    o.write("HTTP/1.1 407 Proxy Authentication Required\r\n\r\n".toByteArray()); o.flush(); c.close(); return
                }
                o.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray()); o.flush()
            }
            requested += "$host:$port"
            val up = Socket(host, port)
            thread(isDaemon = true) { runCatching { i.transferTo(up.getOutputStream()) }; runCatching { up.close() } }
            runCatching { up.getInputStream().transferTo(o) }; runCatching { c.close() }
        }
        override fun close() { runCatching { server.close() } }
    }

    private fun proxySpec(p: FakeProxy, kind: ProxyKind, user: String = ""): ProxySpec =
        ProxySpec(kind, "127.0.0.1", p.port, user).also { if (user.isNotEmpty()) secrets.put(it.secretKey, "pp") }

    @Test fun relayThroughSocks5HttpAndAuthenticatedProxies() {
        val e = echo()
        for ((socks, user) in listOf(true to null, false to null, true to "u", false to "u")) {
            val proxy = FakeProxy(socks, user).also { closers += it }
            val r = RouteSpec(mutableListOf(), "auto", "", e.port, proxySpec(proxy, if (socks) ProxyKind.SOCKS5 else ProxyKind.HTTP, user.orEmpty()))
            Tunnels.acquire(TunnelRequest("px$socks$user", r, "127.0.0.1", "t", {}, secrets::get)).use {
                assertTrue(echoes(it.port), "прокси socks=$socks user=$user")
            }
            assertEquals(listOf("127.0.0.1:${e.port}"), proxy.requested.toList())
        }
    }

    @Test fun firstHopThroughProxy() {
        val e = echo(); val ssh = sshd()
        val proxy = FakeProxy(socks = true).also { closers += it }
        val h = HopSpec("127.0.0.1", ssh.port, passwordLogin(), proxySpec(proxy, ProxyKind.SOCKS5))
        Tunnels.acquire(request("px-ssh", route(h), e)).use { assertTrue(echoes(it.port)) }
        assertEquals(listOf("127.0.0.1:${ssh.port}"), proxy.requested.toList(), "SSH-сервер достигнут через прокси")
    }

    @Test fun wrongProxyPasswordFails() {
        val e = echo()
        val proxy = FakeProxy(socks = true, needUser = "u").also { closers += it }
        val spec = ProxySpec(ProxyKind.SOCKS5, "127.0.0.1", proxy.port, "u").also { secrets.put(it.secretKey, "wrong") }
        val r = RouteSpec(mutableListOf(), "auto", "", e.port, spec)
        Tunnels.acquire(TunnelRequest("pxbad", r, "127.0.0.1", "t", {}, secrets::get)).use { assertFalse(echoes(it.port)) }
    }

    // ---------- связка ключей: ссылки, удаление ----------

    @Test fun keychainEntryIsUsedByServerAndRemovalCopiesItEverywhere() {
        val ssh = sshd(); val e = echo()
        val entry = KeychainEntry(name = "sshkey", credential = Credential(user = user).also { secrets.put(it.secretKey, pw) })
        Servers.book().keychain += entry
        val server = Server(name = "s", host = "127.0.0.1", sshPort = ssh.port, login = Credential(keychainId = entry.id))
        Servers.book().servers += server
        val fw = PortForward(name = "f", serverId = server.id, remotePort = e.port)
        Servers.book().forwards += fw
        val dbs = DbServer(name = "d", host = "127.0.0.1", fbPort = e.port, login = Credential(keychainId = entry.id))
        Servers.book().dbServers += dbs
        val dbEntry = DbEntry(name = "base", keychainId = entry.id, user = "ignored").also { secrets.put(entry.credential.secretId + "-x", "x") }

        // вход по связке работает
        Tunnels.acquire(TunnelRequest("kc", Servers.routeOf(fw), "", "t", {}, secrets::get)).use { assertTrue(echoes(it.port)) }
        val usage = Servers.usageOfKeychain(entry.id, listOf(dbEntry))
        assertEquals(1, usage.dbs); assertEquals(1, usage.dbServers); assertEquals(1, usage.servers)

        // удаление: данные копируются в ссылки как собственные, связка пуста, вход продолжает работать
        Servers.removeKeychain(entry.id, listOf(dbEntry), secrets)
        assertNull(Servers.keychainEntry(entry.id))
        assertFalse(server.login.fromKeychain)
        assertEquals(user, server.login.user)
        assertNotEquals(entry.credential.secretId, server.login.secretId, "секрет перешифрован под другой id")
        assertEquals(pw, secrets.get(server.login.secretId))
        assertEquals("", dbEntry.keychainId)
        assertEquals(user, dbEntry.user)
        assertEquals(pw, secrets.get(dbEntry.secretId))
        assertNull(secrets.get(entry.credential.secretId), "старый секрет удалён")
        Tunnels.acquire(TunnelRequest("kc2", Servers.routeOf(fw), "", "t", {}, secrets::get)).use { assertTrue(echoes(it.port)) }
    }
    @Test fun removingDbServerGivesDatabasesHostPortEngineForwardAndLogin() {
        val e = echo(); val ssh = sshd()
        val server = Server(name = "s", host = "127.0.0.1", sshPort = ssh.port, login = passwordLogin())
        Servers.book().servers += server
        val fw = PortForward(name = "f", serverId = server.id, remotePort = e.port)
        Servers.book().forwards += fw
        val login = Credential(user = "SYSDBA").also { secrets.put(it.secretKey, "masterkey") }
        val dbs = DbServer(name = "d", forwardId = fw.id, engine = "fb25", login = login)
        Servers.book().dbServers += dbs
        val entry = DbEntry(name = "base", path = "/x.fdb", dbServerId = dbs.id, useServerLogin = true)
        assertEquals("SYSDBA", Servers.loginUser(entry))
        assertEquals("masterkey", Servers.savedPassword(entry, secrets))
        assertEquals(1, Servers.usageOfForward(fw.id, listOf(entry)).dbs, "база считается через сервер БД")
        assertEquals(1, Servers.usageOfForward(fw.id, listOf(entry)).dbServers)

        Servers.removeDbServer(dbs.id, listOf(entry), secrets)
        assertNull(Servers.dbServer(dbs.id))
        assertEquals("", entry.dbServerId); assertFalse(entry.useServerLogin)
        assertEquals("127.0.0.1", entry.host); assertEquals(e.port, entry.port); assertEquals("fb25", entry.engine)
        assertEquals(fw.id, entry.forwardId, "база продолжает ходить через тот же туннель")
        assertEquals("SYSDBA", entry.user)
        assertEquals("masterkey", secrets.get(entry.secretId))
        // туннель базы поднимается по записи проброса
        val req = assertNotNull(Servers.requestOf(entry))
        Tunnels.acquire(TunnelRequest(req.key, req.route, req.directHost, "t", {}, secrets::get)).use { assertTrue(echoes(it.port)) }
    }

    @Test fun removingForwardTurnsDbServersAndDatabasesIntoDirectConnections() {
        val server = Server(name = "s", host = "10.0.0.5"); Servers.book().servers += server
        val fw = PortForward(name = "f", serverId = server.id, remoteHost = "192.168.1.9", remotePort = 3051)
        val fw2 = PortForward(name = "f2", serverId = server.id, remotePort = 3052)
        Servers.book().forwards += listOf(fw, fw2)
        val d = DbServer(name = "d", forwardId = fw.id); Servers.book().dbServers += d
        val a = DbEntry(name = "a", forwardId = fw.id); val b = DbEntry(name = "b", forwardId = fw2.id)
        Servers.removeForward(fw.id, listOf(a, b))
        assertNull(Servers.forward(fw.id))
        assertEquals("", d.forwardId); assertEquals("192.168.1.9", d.host); assertEquals(3051, d.fbPort)
        assertEquals("", a.forwardId); assertEquals("192.168.1.9", a.host); assertEquals(3051, a.port)
        assertEquals(fw2.id, b.forwardId, "чужой проброс не тронут")
        // без удалённого хоста целью становится хост самого сервера
        Servers.removeForward(fw2.id, listOf(b))
        assertEquals("10.0.0.5", b.host); assertEquals(3052, b.port)
    }

    @Test fun databaseAndDbServerShareOneTunnelByKey() {
        val server = Server(name = "s", host = "h"); Servers.book().servers += server
        val fw = PortForward(name = "f", serverId = server.id, remotePort = 3050); Servers.book().forwards += fw
        val d = DbServer(name = "d", forwardId = fw.id); Servers.book().dbServers += d
        val viaServer = DbEntry(name = "a", dbServerId = d.id)
        val direct = DbEntry(name = "b", forwardId = fw.id)
        assertEquals("fwd:${fw.id}", viaServer.profile("p").tunnel!!.key)
        assertEquals("fwd:${fw.id}", direct.profile("p").tunnel!!.key, "туннель один у баз, у сервера БД и у ручного открытия")
        assertEquals("fwd:${fw.id}", Servers.requestOf(fw).key)
    }

    @Test fun legacyDbServerWithTunnelInsideIsMigratedToForwardAndDirectOnes() {
        val dir = Files.createTempDirectory("legacy")
        val f = dir.resolve("servers.json")
        val srv = Server(name = "s", host = "10.0.0.5")
        val json = kotlinx.serialization.json.Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }
        // файл прежней модели: туннель внутри сервера БД
        val old = ServerBook(servers = mutableListOf(srv), dbServers = mutableListOf(
            DbServer(name = "tun", serverId = srv.id, fbPort = 3051, tunnelPort = "3055", gatewayHost = "192.168.1.9", lastAutoPort = 0),
            DbServer(name = "plain", serverId = srv.id, fbPort = 3050),
        ))
        Files.writeString(f, json.encodeToString(old))
        Servers.useFile(f)
        val tun = Servers.dbServers.first { it.name == "tun" }; val plain = Servers.dbServers.first { it.name == "plain" }
        val fw = assertNotNull(Servers.forward(tun.forwardId))
        assertEquals(srv.id, fw.serverId); assertEquals("3055", fw.localPort); assertEquals("192.168.1.9", fw.remoteHost); assertEquals(3051, fw.remotePort); assertEquals("tun", fw.name)
        assertEquals("", tun.serverId); assertEquals("", tun.tunnelPort)
        assertEquals("", plain.forwardId); assertEquals("10.0.0.5", plain.host); assertEquals(3050, plain.fbPort)
        // перенос записан в файл: второй раз не повторяется
        Servers.useFile(f)
        assertEquals(1, Servers.forwards.size)
    }
    @Test fun removingServerRemovesItsForwardsAndBreaksChains() {
        val a = Server(name = "a", host = "10.1.1.1"); val b = Server(name = "b", host = "h", viaId = a.id)
        val fw = PortForward(name = "f", serverId = a.id, remotePort = 3050)
        val d = DbServer(name = "d", forwardId = fw.id)
        val entry = DbEntry(name = "e", forwardId = fw.id)
        Servers.book().servers += listOf(a, b); Servers.book().forwards += fw; Servers.book().dbServers += d
        assertEquals(1, Servers.usageOfServer(a.id, listOf(entry)).forwards)
        Servers.removeServer(a.id, listOf(entry))
        assertNull(Servers.server(a.id)); assertNull(Servers.forward(fw.id)); assertEquals("", b.viaId)
        assertEquals("", d.forwardId); assertEquals("10.1.1.1", d.host)
        assertEquals("", entry.forwardId); assertEquals("10.1.1.1", entry.host)
    }
    @Test fun storeSurvivesRestartAndBrokenFileIsKeptAside() {
        val dir = Files.createTempDirectory("book")
        val f = dir.resolve("servers.json")
        Servers.useFile(f)
        Servers.book().servers += Server(name = "one", host = "h1")
        Servers.book().dbServers += DbServer(name = "db", host = "h1")
        Servers.book().forwards += PortForward(name = "f", serverId = "x", localPort = "3055", remotePort = 3051)
        Servers.trustHost("h1", 22, "SHA256:abc", "ssh-ed25519")
        Servers.save()
        Servers.useFile(f)
        assertEquals("one", Servers.servers.single().name)
        assertEquals("3055", Servers.forwards.single().localPort)
        assertEquals("SHA256:abc", Servers.knownHost("H1", 22)!!.fingerprint)
        Files.writeString(f, "{ not json")
        Servers.useFile(f)
        assertTrue(Servers.servers.isEmpty())
        assertTrue(Files.exists(dir.resolve("servers.json.bad")), "нечитаемый файл отложен, не затёрт")
    }

    // ---------- профиль базы ----------

    @Test fun entryProfileUsesDbServerHostPortEngineForwardAndLogin() {
        val ssh = Server(name = "s", host = "10.0.0.5", sshPort = 2222, login = Credential(user = "ops"))
        Servers.book().servers += ssh
        val login = Credential(user = "SYSDBA").also { secrets.put(it.secretKey, "masterkey") }
        val fw = PortForward(name = "f", serverId = ssh.id, remoteHost = "192.168.1.9", remotePort = 3051)
        Servers.book().forwards += fw
        val d = DbServer(name = "fb", forwardId = fw.id, engine = "fb25", login = login)
        Servers.book().dbServers += d
        val entry = DbEntry(name = "base", host = "ignored", port = 1, path = "/db.fdb", user = "someone", dbServerId = d.id, useServerLogin = true)
        val p = entry.profile("pw")
        assertEquals("192.168.1.9", p.host); assertEquals(3051, p.port); assertEquals("fb25", p.engine)
        assertEquals("SYSDBA", p.user, "вход по умолчанию от сервера БД")
        val req = assertNotNull(p.tunnel)
        assertEquals("fwd:${fw.id}", req.key)
        assertEquals("192.168.1.9", req.targetHost, "удалённый хост проброса")
        assertEquals(3051, req.targetPort)
        assertEquals(listOf(2222), req.route.hops.map { it.port })
        // без удалённого хоста цель сам SSH-сервер
        fw.remoteHost = ""
        assertEquals("127.0.0.1", entry.profile("pw").tunnel!!.targetHost)
        assertEquals("10.0.0.5", entry.profile("pw").host, "в профиле хост самого сервера")
        // прямое подключение сервера БД: без туннеля и без прокси
        d.forwardId = ""; d.host = "fbhost"; d.fbPort = 3052
        val direct = entry.profile("pw")
        assertNull(direct.tunnel); assertEquals("fbhost", direct.host); assertEquals(3052, direct.port)
        // свой вход базы: пользователь самой базы
        entry.useServerLogin = false
        assertEquals("someone", entry.profile("pw").user)
        // база без сервера БД выбирает проброс сама
        entry.dbServerId = ""; entry.forwardId = fw.id
        val viaForward = entry.profile("pw")
        assertEquals("fwd:${fw.id}", viaForward.tunnel!!.key); assertEquals(3051, viaForward.port)
        // сервер БД и проброс удалены руками из файла: профиль строится по данным самой базы
        entry.dbServerId = "gone"; entry.forwardId = "gone"
        assertNull(entry.profile("pw").tunnel)
        assertEquals("ignored", entry.profile("pw").host)
    }
    @Test fun dbServerWithoutTunnelButWithProxyGetsRelayOnlyRoute() {
        val px = ProxyEntry(name = "p", kind = ProxyKind.HTTP, host = "proxy", port = 3128)
        Servers.book().proxies += px
        val d = DbServer(name = "d", host = "fbhost", fbPort = 3050, proxyId = px.id)
        Servers.book().dbServers += d
        val req = assertNotNull(Servers.requestOf(d))
        assertTrue(req.route.hops.isEmpty()); assertEquals(3128, req.route.fbProxy!!.port)
        assertEquals("srv:${d.id}", req.key)
        val p = DbEntry(name = "b", dbServerId = d.id).profile("pw")
        assertEquals("fbhost", p.tunnel!!.targetHost, "без звеньев цель настоящий хост Firebird")
        // без прокси и без проброса подключение прямое
        d.proxyId = ""
        assertNull(Servers.requestOf(d))
    }
    @Test fun oldInlineProxiesMoveToTheListAndMergeDuplicates() {
        val b = ServerBook()
        val a = Server(name = "a", host = "h1", proxy = ProxySpec(ProxyKind.SOCKS5, "px", 1080, "u", "sec-1"))
        val c = Server(name = "c", host = "h2", proxy = ProxySpec(ProxyKind.SOCKS5, "PX", 1080, "u", "sec-1"))
        val d = DbServer(name = "d", host = "fb", proxy = ProxySpec(ProxyKind.HTTP, "px2", 3128))
        val e = Server(name = "e", host = "h3", proxy = ProxySpec(ProxyKind.SOCKS5, "", 1080))
        b.servers += listOf(a, c, e); b.dbServers += d
        assertTrue(Servers.migrate(b))
        assertEquals(2, b.proxies.size, "одинаковые сливаются")
        assertEquals(a.proxyId, c.proxyId); assertTrue(a.proxyId.isNotEmpty())
        assertEquals("sec-1", b.proxies.first { it.id == a.proxyId }.secretId, "пароль остаётся под тем же id")
        assertEquals(b.proxies.first { it.host == "px2" }.id, d.proxyId)
        assertEquals("", e.proxyId, "пустой адрес это «без прокси»")
        assertNull(a.proxy); assertNull(d.proxy); assertNull(e.proxy)
        assertFalse(Servers.migrate(b), "второй раз ничего не меняется")
    }
    @Test fun proxyLoginFromKeychainAndCopyOnKeychainRemoval() {
        val kc = KeychainEntry(name = "pxlogin", credential = Credential(user = "bob").also { secrets.put(it.secretKey, "pw1") })
        Servers.book().keychain += kc
        val px = ProxyEntry(name = "p", host = "proxy", port = 1080, keychainId = kc.id)
        Servers.book().proxies += px
        val spec = px.toSpec()
        assertEquals("bob", spec.user); assertEquals(kc.credential.secretId, spec.secretId)
        assertEquals(1, Servers.usageOfKeychain(kc.id, emptyList()).proxies)
        Servers.removeKeychain(kc.id, emptyList(), secrets)
        assertEquals("", px.keychainId); assertEquals("bob", px.user)
        assertEquals("pw1", secrets.get(px.secretId), "пароль скопирован в прокси")
    }
    @Test fun removingProxyDetachesServersAndDbServers() {
        val px = ProxyEntry(name = "p", host = "proxy", port = 1080)
        Servers.book().proxies += px
        val s = Server(name = "s", host = "h", proxyId = px.id); val d = DbServer(name = "d", host = "fb", proxyId = px.id)
        Servers.book().servers += s; Servers.book().dbServers += d
        val u = Servers.usageOfProxy(px.id)
        assertEquals(1, u.servers); assertEquals(1, u.dbServers)
        Servers.removeProxy(px.id, secrets)
        assertEquals("", s.proxyId); assertEquals("", d.proxyId)
        assertNull(Servers.proxy(px.id)); assertNull(Servers.requestOf(d))
    }
    @Test fun oldKeychainFileWithKindStillLoads() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val e = json.decodeFromString<KeychainEntry>("""{"id":"k1","name":"old","kind":"FIREBIRD","credential":{"user":"SYSDBA"}}""")
        assertEquals("old", e.name); assertEquals(Auth.PASSWORD, e.credential.auth)
    }
    @Test fun registryKeepsForwardServerAndKeychainReferences() {
        val json = kotlinx.serialization.json.Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }
        val e = DbEntry(name = "x", path = "/a.fdb", dbServerId = "srv-1", keychainId = "kc-1", useServerLogin = false, forwardId = "fw-1")
        val text = json.encodeToString(Registry(mutableListOf(e)))
        assertFalse(text.contains("masterkey"), "в реестр попадают только id секретов")
        val back = json.decodeFromString<Registry>(text).items.single() as DbEntry
        assertEquals("srv-1", back.dbServerId); assertEquals("kc-1", back.keychainId); assertEquals("fw-1", back.forwardId)
        // старый реестр без новых полей читается как раньше, лишние поля (прежний собственный маршрут) молча игнорируются
        val old = json.decodeFromString<Registry>("""{"items":[{"type":"db","name":"o","host":"h","port":3050,"path":"/p","route":{"hops":[]}}]}""").items.single() as DbEntry
        assertEquals("", old.dbServerId); assertEquals("", old.forwardId); assertFalse(old.useServerLogin)
        assertEquals("o", old.name)
    }
    @Test fun serverCheckDoesNotNeedForwardingOnTheServerItself() {
        val e = echo(); val ssh1 = sshd(); val ssh2 = sshd(forwarding = false)
        val route = route(hop(ssh1.port), hop(ssh2.port))
        // проверка самого сервера: войти по цепочке достаточно, пересылка на втором сервере не нужна
        Tunnels.acquire(TunnelRequest("probe", route, "127.0.0.1", "t", {}, secrets::get, probeOnly = true)).use {
            assertTrue(it.tunnel.check(), it.tunnel.checkFailure)
            assertNull(it.tunnel.checkFailure)
        }
        // проверка до Firebird: второй сервер отказывает, в сообщении сказано, какой и куда
        val real = request("real", route(hop(ssh1.port), hop(ssh2.port)), e)
        Tunnels.acquire(real).use {
            assertFalse(it.tunnel.check())
            val msg = it.tunnel.checkFailure!!
            assertTrue(msg.contains("не открыл канал") && msg.contains("${e.port}"), msg)
        }
    }

    // ---------- туннели, открытые вручную ----------

    @Test fun manualTunnelSurvivesLastLeaseAndIsListed() {
        val e = echo(); val ssh = sshd()
        val req = request("man", route(hop(ssh.port)), e)
        val tunnel = Tunnels.openManual(req)
        val port = tunnel.port
        assertTrue(echoes(port))
        var info = Tunnels.list().single { it.key == "man" }
        assertTrue(info.manual); assertEquals(0, info.users); assertEquals(TunnelState.OPEN, info.state); assertEquals(port, info.port)

        // базы приходят и уходят: туннель остаётся
        val a = Tunnels.acquire(req); val b = Tunnels.acquire(req)
        assertEquals(port, a.port)
        assertEquals(2, Tunnels.list().single { it.key == "man" }.users)
        a.close(); b.close()
        assertNotNull(Tunnels.find("man"), "ручной туннель не закрывается, когда отключилась последняя база")
        assertTrue(echoes(port))
        info = Tunnels.list().single { it.key == "man" }
        assertEquals(0, info.users)

        // закрыть можно только вручную
        assertTrue(Tunnels.closeManual("man"))
        assertNull(Tunnels.find("man")); assertFalse(echoes(port))
        assertFalse(Tunnels.closeManual("man"))
    }

    @Test fun tunnelOpenedByDatabaseCanBePinnedAndOutlivesIt() {
        val e = echo(); val ssh = sshd()
        val req = request("pin", route(hop(ssh.port)), e)
        val lease = Tunnels.acquire(req)
        assertFalse(Tunnels.list().single().manual)
        Tunnels.openManual(req)
        assertTrue(Tunnels.list().single().manual)
        lease.close()
        assertNotNull(Tunnels.find("pin"), "после закрепления туннель переживает базу")
        // без закрепления закрывался бы
        val e2 = echo()
        Tunnels.acquire(request("plain", route(hop(ssh.port)), e2)).close()
        assertNull(Tunnels.find("plain"))
    }

    @Test fun releasingManualModeKeepsTunnelForDatabasesAndClosesWithTheLastOne() {
        val e = echo(); val ssh = sshd()
        val req = request("rel", route(hop(ssh.port)), e)
        val lease = Tunnels.acquire(req)
        Tunnels.openManual(req)
        assertTrue(Tunnels.releaseManual("rel"))
        assertNotNull(Tunnels.find("rel"), "базы продолжают пользоваться туннелем")
        assertFalse(Tunnels.list().single().manual)
        assertFalse(Tunnels.releaseManual("rel"), "второй раз нечего снимать")
        lease.close()
        assertNull(Tunnels.find("rel"), "последняя база ушла: туннель закрылся сам")
        // без баз ручной режим снимается закрытием
        val req2 = request("rel2", route(hop(ssh.port)), echo())
        Tunnels.openManual(req2)
        assertTrue(Tunnels.releaseManual("rel2"))
        assertNull(Tunnels.find("rel2"))
    }

    @Test fun closingManuallyTellsDatabasesAndTheyRebindOnReconnect() {
        val e = echo(); val ssh = sshd()
        val req = request("tell", route(hop(ssh.port)), e)
        val lease = Tunnels.acquire(req)
        val told = CopyOnWriteArrayList<String>()
        lease.tunnel.onBroken += { told += it }
        Tunnels.closeManual("tell")
        assertEquals(1, told.size, "базы на туннеле узнают, что его закрыли")
        assertTrue(lease.tunnel.closed)
        // новая ссылка поднимает туннель заново
        Tunnels.acquire(req).use { assertTrue(echoes(it.port)) }
    }

    @Test fun listDoesNotWaitForATunnelBeingBuiltWhileADialogIsOpen() {
        val e = echo(); val ssh = sshd()
        val gate = CountDownLatch(1)
        Tunnels.ui = object : TunnelUi {
            override fun confirmHost(host: String, port: Int, type: String, fingerprint: String, previous: String?): Boolean { gate.await(10, TimeUnit.SECONDS); return true }
            override fun askSecret(what: String): String? = null
        }
        var lease: TunnelLease? = null
        val worker = thread { lease = Tunnels.acquire(request("slow", route(hop(ssh.port)), e)) }
        Thread.sleep(500) // подъём стоит на диалоге
        val t0 = System.nanoTime()
        Tunnels.list(); Tunnels.find("slow")
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 500, "список читается без ожидания подъёма")
        gate.countDown(); worker.join(10000)
        lease?.close()
    }
}
