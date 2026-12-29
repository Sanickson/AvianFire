package avianfire

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Протокол движка vpn2port на подставной программе (сценарий shell, поэтому не на Windows). */
class Vpn2portTest {
    private val windows = System.getProperty("os.name").startsWith("Windows")

    private fun fake(dir: File, body: String) = File(dir, "vpn2port").apply {
        writeText("#!/bin/sh\nif [ \"$1\" = -version ]; then echo 'vpn2port 0.1.4'; exit 0; fi\nread -r request\n$body\n")
        setExecutable(true)
    }

    private fun temp() = kotlin.io.path.createTempDirectory("avf-v2p").toFile()

    @Test fun versions() {
        assertTrue(VpnTools.compareVersions("0.1.3", "0.1.3") == 0)
        assertTrue(VpnTools.compareVersions("0.1.10", "0.1.3") > 0)
        assertTrue(VpnTools.compareVersions("0.1", "0.1.3") < 0)
        assertTrue(VpnTools.compareVersions("0.1.4-dev", "0.1.3") > 0)
    }

    @Test fun connectsAndStops() {
        if (windows) return
        I18n.init("ru")
        val dir = temp()
        val exe = fake(dir, """
            echo "$1" > "${dir.path}/args"; printf '%s' "${'$'}request" > "${dir.path}/request"
            echo '{"event":"listening","socks":"127.0.0.1:40123"}'
            echo 'time=1 msg=hello' >&2
            echo '{"event":"connecting"}'
            echo '{"event":"connected","address":"10.0.0.2"}'
            cat >/dev/null; echo stopped > "${dir.path}/stopped"
        """.trimIndent())
        val vpn = Vpn2portProcess.start(exe.path, "vpn.example.com", "user", "pa\"ss", "key", 0)
        assertEquals(40123, vpn.awaitConnected(10))
        assertEquals(VpnState.ON, vpn.state)
        vpn.stop()
        assertTrue(File(dir, "stopped").exists(), "stdin не закрыт")
        assertTrue("\"password\":\"pa\\\"ss\"" in File(dir, "request").readText())
        assertTrue("msg=hello" in vpn.log())
    }

    @Test fun failureGivesReason() {
        if (windows) return
        I18n.init("ru")
        val exe = fake(temp(), """echo '{"event":"failed","error":"Access denied","auth":true}'; exit 1""")
        val vpn = Vpn2portProcess.start(exe.path, "s", "u", "p", "k", 0)
        val e = assertFailsWith<IllegalStateException> { vpn.awaitConnected(10) }
        assertTrue("Access denied" in e.message.orEmpty(), e.message)
        vpn.stop()
    }

    @Test fun silentProgramTimesOut() {
        if (windows) return
        I18n.init("ru")
        val exe = fake(temp(), "cat >/dev/null")
        val vpn = Vpn2portProcess.start(exe.path, "s", "u", "p", "k", 0)
        assertFailsWith<IllegalStateException> { vpn.awaitConnected(1) }
        vpn.stop()
    }
}
