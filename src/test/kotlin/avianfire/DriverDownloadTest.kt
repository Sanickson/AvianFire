package avianfire

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DriverDownloadTest {
    private val bytes = ByteArray(200_000) { (it * 31).toByte() }
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun <T> serve(body: ByteArray, status: Int = 200, block: (String) -> T): T {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/d.jar") { ex ->
            if (status != 200) ex.sendResponseHeaders(status, -1) else { ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) } }
            ex.close()
        }
        server.start()
        try { return block("http://127.0.0.1:${server.address.port}/d.jar") } finally { server.stop(0) }
    }

    private fun driver(id: String, url: String, sha: String) = DownloadableDriver(id, "Test", "test-$id.jar", url, sha, "")

    @Test
    fun downloadsAndVerifiesChecksum() {
        serve(bytes) { url ->
            val d = driver("dltest-ok", url, sha(bytes))
            Files.deleteIfExists(DriverDownloads.target(d))
            assertFalse(DriverDownloads.installed(d))
            var last = 0L
            val file = DriverDownloads.download(d) { done, _ -> last = done }
            assertEquals(bytes.size.toLong(), last)
            assertTrue(DriverDownloads.installed(d))
            assertTrue(Files.readAllBytes(file).contentEquals(bytes))
            assertFalse(Files.exists(file.resolveSibling(d.fileName + ".part")))
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun wrongChecksumLeavesNothing() {
        I18n.init("ru")
        serve(bytes) { url ->
            val d = driver("dltest-bad", url, sha(bytes.reversedArray()))
            assertFailsWith<IllegalStateException> { DriverDownloads.download(d) }
            assertFalse(DriverDownloads.installed(d))
            assertFalse(Files.exists(DriverDownloads.target(d).resolveSibling(d.fileName + ".part")))
        }
    }

    @Test
    fun httpErrorFails() {
        I18n.init("ru")
        serve(ByteArray(0), status = 404) { url ->
            assertFailsWith<IllegalStateException> { DriverDownloads.download(driver("dltest-404", url, "")) }
        }
    }

    @Test
    fun cancelStopsDownload() {
        I18n.init("ru")
        serve(bytes) { url ->
            val d = driver("dltest-cancel", url, sha(bytes))
            assertFailsWith<IllegalStateException> { DriverDownloads.download(d, cancelled = { true }) }
            assertFalse(DriverDownloads.installed(d))
        }
    }
}
