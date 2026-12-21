package avianfire

import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.shell.ProcessShellFactory
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import com.jediterm.core.util.TermSize
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Терминал и файлы сервера SSH ([SshConnection]) на встроенном SSH-сервере с оболочкой `/bin/sh` и SFTP. */
class SshWorkspaceTest {
    private val user = "tester"
    private val pw = "secret"
    private lateinit var sshd: SshServer
    private lateinit var secrets: SecretStore

    private class KeychainStub(var value: String? = null) : KeychainAccess {
        override fun read() = value
        override fun write(value: String) { this.value = value }
    }

    @BeforeTest fun setUp() {
        I18n.init("ru")
        val dir = Files.createTempDirectory("sshws")
        Servers.useFile(dir.resolve("servers.json"))
        secrets = SecretStore(dir.resolve("secrets.json"), KeychainStub()) { null }
        Tunnels.heartbeat = Duration.ofSeconds(5)
        Tunnels.ui = object : TunnelUi {
            override fun confirmHost(host: String, port: Int, type: String, fingerprint: String, previous: String?) = true
            override fun askSecret(what: String): String? = null
        }
        sshd = SshServer.setUpDefaultServer().also { s ->
            s.host = "127.0.0.1"; s.port = 0
            s.keyPairProvider = KeyPairProvider.wrap(KeyPairGenerator.getInstance("RSA").also { it.initialize(2048) }.generateKeyPair())
            s.passwordAuthenticator = PasswordAuthenticator { u, p, _ -> u == user && p == pw }
            s.publickeyAuthenticator = PublickeyAuthenticator { _, _, _ -> false }
            s.shellFactory = ProcessShellFactory("/bin/sh", "/bin/sh", "-i")
            s.subsystemFactories = listOf(SftpSubsystemFactory.Builder().build())
            s.start()
        }
    }

    @AfterTest fun tearDown() {
        Tunnels.closeAll()
        runCatching { sshd.stop(true) }
        Servers.useFile(null)
    }

    private fun server(): Server {
        val login = Credential(user = user).also { secrets.put(it.secretKey, pw) }
        return Server(name = "local", host = "127.0.0.1", sshPort = sshd.port, login = login)
    }

    @Test fun terminalRunsCommandsAndSftpListsFiles() {
        val srv = server()
        val req = TunnelRequest("ssh:${srv.id}", Servers.routeOf(srv), "", srv.name, probeOnly = true, secrets = { secrets.get(it) })
        val conn = SshConnection.open(srv, req)
        try {
            val tty = conn.openShell(TermSize(80, 24))
            tty.write("echo avian-\$((20+22))\n")
            val out = StringBuilder()
            val buf = CharArray(1024)
            val deadline = System.currentTimeMillis() + 8000
            while (System.currentTimeMillis() < deadline && !out.contains("avian-42\n") && !out.lines().any { it.trim() == "avian-42" }) {
                if (tty.ready()) { val n = tty.read(buf, 0, buf.size); if (n > 0) out.append(buf, 0, n) } else Thread.sleep(50)
            }
            assertTrue(out.lines().any { it.trim() == "avian-42" }, "вывод терминала: $out")
            tty.close()

            val tmp = Files.createTempDirectory("remote").toFile().also { it.resolve("a.txt").writeText("привет") ; it.resolve("sub").mkdir() }
            val sftp = conn.files()
            val names = sftp.readDir(tmp.absolutePath).map { it.filename }.filter { it != "." && it != ".." }.toSet()
            assertEquals(setOf("a.txt", "sub"), names)
            assertEquals("привет", sftp.read(tmp.resolve("a.txt").absolutePath).use { String(it.readBytes(), Charsets.UTF_8) })
            sftp.write(tmp.resolve("b.txt").absolutePath).use { it.write("новый".toByteArray()) }
            assertEquals("новый", tmp.resolve("b.txt").readText())
        } finally {
            conn.close()
        }
    }
}
