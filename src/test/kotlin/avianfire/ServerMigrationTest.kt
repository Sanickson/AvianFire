package avianfire

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ServerMigrationTest {
    @BeforeEach fun setUp() { Servers.useFile(Files.createTempDirectory("avf-mig").resolve("servers.json")) }
    @AfterEach fun tearDown() { Servers.useFile(null) }

    @Test fun databasesGetSharedServersByAddressAndDriver() {
        val a = DbEntry("a", host = "localhost", port = 3050, path = "/a.fdb")
        val b = DbEntry("b", host = "LOCALHOST", port = 3050, path = "/b.fdb")
        val c = DbEntry("c", host = "db.example.com", port = 3051, path = "/c.fdb")
        val d = DbEntry("d", host = "db.example.com", port = 3051, path = "/d.fdb", engine = "fb25")
        val all = listOf(a, b, c, d)
        val plan = ServerMigration.plan(all)
        assertEquals(4, plan.databases); assertEquals(3, plan.newServers.size)
        assertTrue(Servers.dbServers.isEmpty(), "план ничего не меняет")
        ServerMigration.assign(all)
        assertEquals(3, Servers.dbServers.size)
        assertEquals(a.dbServerId, b.dbServerId, "один адрес и драйвер: один сервер")
        assertTrue(c.dbServerId != d.dbServerId, "другой драйвер: другой сервер")
        assertEquals("db.example.com", Servers.hostOf(c)); assertEquals(3051, Servers.portOf(c))
        assertEquals(t("srv.local.name"), Servers.dbServer(a.dbServerId)!!.name)
        assertEquals("db.example.com:3051", c.address, "ключи истории не меняются")
        assertTrue(ServerMigration.pending(all).isEmpty())
        assertEquals(0, ServerMigration.plan(all).databases, "повторный запуск ничего не делает")
    }

    @Test fun localServerIsCreatedOnlyWhenListIsEmpty() {
        val d = ServerMigration.ensureLocal()!!
        assertEquals("localhost", d.host); assertEquals(3050, d.fbPort); assertEquals("SYSDBA", d.login.user)
        assertEquals(null, ServerMigration.ensureLocal())
        assertEquals(1, Servers.dbServers.size)
    }

    @Test fun defaultKeychainIsSeededOnceAndLocalServerUsesIt() {
        val local = ServerMigration.ensureLocal()
        ServerMigration.seedDefaultKeychain(local)
        val e = Servers.keychain.single()
        assertEquals("SYSDBA", e.credential.user); assertEquals(Auth.PASSWORD, e.credential.auth)
        assertEquals(e.id, local!!.login.keychainId)
        // удалённая пользователем запись не возвращается
        Servers.book().keychain.clear(); Servers.save()
        ServerMigration.seedDefaultKeychain(null)
        assertTrue(Servers.keychain.isEmpty())
    }

    @Test fun tunnelPortIsNextAfterLargestUsedAndAutoIsConverted() {
        val base = Servers.nextTunnelPort(emptyList())
        assertTrue(base >= Servers.TUNNEL_PORT_BASE)
        val first = PortForward(name = "a", localPort = base.toString())
        val next = Servers.nextTunnelPort(listOf(first))
        assertTrue(next > base, "после наибольшего используемого")
        val b = ServerBook()
        b.forwards += listOf(PortForward(name = "fixed", localPort = base.toString()), PortForward(name = "old", localPort = "auto", lastAutoPort = 55555))
        assertTrue(Servers.migrate(b))
        val converted = b.forwards.last()
        assertTrue(!converted.auto && converted.fixedPort!! > base, "auto заменён конкретным портом: ${converted.localPort}")
    }

    @Test fun databaseWithTunnelGetsServerOnThatTunnel() {
        val f = PortForward(name = "fw", serverId = "x", remoteHost = "fb.internal", remotePort = 3050)
        Servers.book().forwards += f
        val e = DbEntry("e", path = "/e.fdb", forwardId = f.id)
        ServerMigration.assign(listOf(e))
        val d = Servers.dbServer(e.dbServerId)!!
        assertEquals(f.id, d.forwardId); assertEquals("fw", d.name); assertEquals("", e.forwardId)
    }
}
