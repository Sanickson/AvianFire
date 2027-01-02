package avianfire

import java.io.File
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Протокол приложения vpn2port (его readme/API.md) на подставном сервере сокета. */
class Vpn2portAppTest {
    private val dir = kotlin.io.path.createTempDirectory("v2p").toFile()
    private val socket = File(dir, "api.sock").toPath()
    private var server: ServerSocketChannel? = null
    private val clients = CopyOnWriteArrayList<SocketChannel>()
    private val requests = CopyOnWriteArrayList<JsonObject>()
    private var key: String? = null
    private val codes = CopyOnWriteArrayList<String?>()

    private fun JsonObject.text(k: String) = this[k]?.jsonPrimitive?.content.orEmpty()

    /** [answer] строки ответа на просьбу; `"id":0` в них заменяется номером просьбы. */
    private fun serve(answer: (JsonObject) -> List<String>) {
        val s = ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(socket))
        server = s
        thread(isDaemon = true) {
            runCatching {
                while (true) {
                    val c = s.accept()
                    clients += c
                    thread(isDaemon = true) {
                        runCatching {
                            val input = java.nio.channels.Channels.newInputStream(c).bufferedReader()
                            while (true) {
                                val o = Json.parseToJsonElement(input.readLine() ?: break).jsonObject
                                requests += o
                                val lines = if (o.text("op") == "hello") listOf("""{"id":0,"version":1}""") else answer(o)
                                lines.forEach {
                                    val out = java.nio.ByteBuffer.wrap((it.replace("\"id\":0", "\"id\":${o.text("id")}") + "\n").toByteArray())
                                    // читающий поток держит замок Channels: пишем в канал напрямую
                                    while (out.hasRemaining()) c.write(out)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun client(launch: () -> Unit = {}) = Vpn2portApp(socket, launch, { key }, { key = it }, { code, _ -> codes += code; AutoCloseable {} })

    @AfterTest fun stop() {
        clients.forEach { runCatching { it.close() } }
        server?.close()
        dir.deleteRecursively() // временный каталог этого теста, в нём только файл сокета
    }

    private fun usual(o: JsonObject, status: String = "connected"): List<String> = when (o.text("op")) {
        "pair" -> listOf("""{"id":0,"event":"pairing","code":"4821"}""", """{"id":0,"key":"secret"}""")
        "auth" -> listOf(if (o.text("key") == "secret") """{"id":0}""" else """{"id":0,"error":"ключ не принят"}""")
        "acquire" -> listOf(
            """{"id":0,"socks":"127.0.0.1:53817","user":"v2p","password":"pw"}""",
            """{"event":"state","vpn":{"id":"${o.text("vpn")}","status":"$status","error":"${if (status == "failed") "Access denied" else ""}"}}""",
        )
        else -> listOf("""{"id":0}""")
    }

    @Test fun pairsAcquiresReleases() {
        I18n.init("ru")
        serve { usual(it) }
        val app = client()
        val socks = app.acquire("v1", 10)
        assertEquals(53817, socks.port)
        assertEquals("pw", socks.password)
        assertEquals("secret", key)
        assertEquals(listOf<String?>("4821"), codes.toList())
        assertEquals("connected", app.status("v1"))
        app.release("v1")
        assertNull(app.status("v1"))
        assertEquals("v1", requests.first { it.text("op") == "release" }.text("vpn"))
    }

    @Test fun revokedKeyPairsAgain() {
        I18n.init("ru")
        key = "old"
        serve { usual(it) }
        client().acquire("v1", 10)
        assertEquals("secret", key)
    }

    @Test fun failureGivesReasonAndReleases() {
        I18n.init("ru")
        key = "secret"
        serve { usual(it, "failed") }
        val app = client()
        val e = assertFailsWith<IllegalStateException> { app.acquire("v1", 10) }
        assertTrue("Access denied" in e.message.orEmpty(), e.message)
        assertNull(app.status("v1"))
        assertTrue(requests.any { it.text("op") == "release" })
    }

    @Test fun closedConnectionMarksVpnFailed() {
        I18n.init("ru")
        key = "secret"
        serve { usual(it) }
        val app = client()
        app.acquire("v1", 10)
        clients.forEach { it.close() }
        val deadline = System.currentTimeMillis() + 5000
        while (app.status("v1") == "connected" && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals("failed", app.status("v1"))
        assertNull(app.socks("v1"))
        // следующая просьба открывает соединение заново
        assertEquals(53817, app.acquire("v1", 10).port)
    }

    @Test fun launchesWhenSocketIsSilent() {
        I18n.init("ru")
        key = "secret"
        var launched = 0
        val app = client { launched++; serve { usual(it) } }
        app.acquire("v1", 10)
        assertEquals(1, launched)
    }

    @Test fun transferReturnsIdsOfChosen() {
        I18n.init("ru")
        key = "secret"
        serve { if (it.text("op") == "import") listOf("""{"id":0,"imported":[{"ref":"a","id":"9f","existing":true}]}""") else usual(it) }
        val offers = listOf("a", "b").map { VpnOffer(it, "n$it", "vpn.example.com", "u$it", "p\"w", "k", 0) }
        assertEquals(mapOf("a" to "9f"), client().transfer(offers))
        val sent = requests.first { it.text("op") == "import" }["vpns"]!!.jsonArray
        assertEquals("p\"w", sent[0].jsonObject.text("password"))
        assertEquals(2, sent.size)
        assertTrue(requests.any { it.text("op") == "show" })
    }

    @Test fun consolePathBecomesApp() {
        assertEquals(File("/Applications/vpn2port.app"), VpnTools.appOf(File("/Applications/vpn2port.app/Contents/MacOS/vpn2port")))
        assertEquals(File("/usr/bin/vpn2port-app"), VpnTools.appOf(File("/usr/bin/vpn2port")))
        assertEquals(File("/usr/bin/vpn2port-app"), VpnTools.appOf(File("/usr/bin/vpn2port-app")))
    }

    @Test fun listsAllowed() {
        I18n.init("ru")
        key = "secret"
        serve { if (it.text("op") == "list") listOf("""{"id":0,"vpns":[{"id":"9f","name":"Склад","status":"off"}]}""") else usual(it) }
        assertEquals(listOf("9f/Склад/off"), client().list().map { "${it.id}/${it.name}/${it.status}" })
    }

    @Test fun movedSettingsKeepOnlyTheLink() {
        val dir = kotlin.io.path.createTempDirectory("v2p-servers")
        Servers.useFile(dir.resolve("servers.json"))
        try {
            val secrets = SecretStore(dir.resolve("secrets.json"), null) { "master".toCharArray() }
            val v = VpnEntry(name = "Склад", host = "vpn.example.org", user = "u", port = 10800).also { Servers.book().vpns += it }
            secrets.put(v.secretId, "pw"); secrets.put(v.pskSecretId, "psk")
            Servers.linkVpns(mapOf(v to "9f"), secrets)
            assertTrue(!v.legacy)
            assertEquals("9f", v.appId)
            assertTrue(!secrets.has(v.secretId) && !secrets.has(v.pskSecretId))
            // выбор того же VPN из списка берёт ту же запись, наше название остаётся
            assertEquals(v.id, Servers.linkVpn("9f", "Склад 2").id)
            assertEquals("Склад", v.name)
        } finally {
            Servers.useFile(null)
            dir.toFile().deleteRecursively() // временный каталог этого теста
        }
    }
}
