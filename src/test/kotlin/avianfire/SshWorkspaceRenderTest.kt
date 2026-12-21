package avianfire

import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.shell.ProcessShellFactory
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import java.awt.BorderLayout
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import java.security.KeyPairGenerator
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlin.test.Test

/** Снимок области сервера SSH в PNG (`build/ssh-workspace.png`): терминал и дерево файлов на встроенном sshd. Запускается только с AVF_RENDER=1. */
class SshWorkspaceRenderTest {
    @Test fun render() {
        if (System.getenv("AVF_RENDER") != "1") return
        I18n.init("ru")
        UiFont.install()
        com.formdev.flatlaf.FlatLightLaf.setup()
        EditorFont.install()
        val dir = Files.createTempDirectory("sshr")
        Servers.useFile(dir.resolve("servers.json"))
        val pw = "secret"
        val sshd = SshServer.setUpDefaultServer().also { s ->
            s.host = "127.0.0.1"; s.port = 0
            s.keyPairProvider = KeyPairProvider.wrap(KeyPairGenerator.getInstance("RSA").also { it.initialize(2048) }.generateKeyPair())
            s.passwordAuthenticator = PasswordAuthenticator { u, p, _ -> u == "tester" && p == pw }
            s.publickeyAuthenticator = PublickeyAuthenticator { _, _, _ -> false }
            s.shellFactory = ProcessShellFactory("/bin/sh", "/bin/sh", "-i")
            s.subsystemFactories = listOf(SftpSubsystemFactory.Builder().build())
            s.start()
        }
        val secrets = SecretStore(dir.resolve("secrets.json"), object : KeychainAccess {
            var v: String? = null
            override fun read() = v
            override fun write(value: String) { v = value }
        }) { null }
        val login = Credential(user = "tester").also { secrets.put(it.secretKey, pw) }
        val srv = Server(name = "wms-prod", host = "127.0.0.1", sshPort = sshd.port, login = login)
        Tunnels.ui = object : TunnelUi {
            override fun confirmHost(host: String, port: Int, type: String, fingerprint: String, previous: String?) = true
            override fun askSecret(what: String): String? = null
        }
        val home = Files.createTempDirectory("home").toFile().also { it.resolve("etc").mkdir(); it.resolve("backup").mkdir(); it.resolve("firebird.conf").writeText("# conf\nRemoteServicePort = 3050\n") }
        lateinit var frame: JFrame
        lateinit var panel: ServerPanel
        SwingUtilities.invokeAndWait {
            val tabs = DbTabs { _, _ -> }
            tabs.addServer(srv.id, srv.name, null)
            tabs.selectServer(srv.id)
            panel = ServerPanel(srv) { TunnelRequest("ssh:${srv.id}", Servers.routeOf(srv), "", srv.name, probeOnly = true, secrets = { secrets.get(it) }) }
            frame = JFrame().apply {
                contentPane.add(JPanel(BorderLayout()).apply { add(tabs.strip, BorderLayout.NORTH); add(panel, BorderLayout.CENTER) })
                setSize(1200, 700); setLocation(-4000, 0); isVisible = true
            }
        }
        SwingUtilities.invokeAndWait { panel.connect() }
        Thread.sleep(4000)
        SwingUtilities.invokeAndWait { panel.newFiles() }
        Thread.sleep(3000)
        val img = BufferedImage(1200, 700, BufferedImage.TYPE_INT_RGB)
        SwingUtilities.invokeAndWait { frame.contentPane.paint(img.createGraphics()) }
        javax.imageio.ImageIO.write(img, "png", File("build/ssh-workspace.png"))
        SwingUtilities.invokeAndWait { panel.close(); frame.dispose() }
        sshd.stop(true)
    }

    /** То же в настоящем главном окне (`MainWindow.openServer`): снимок `build/ssh-mainwindow.png`. */
    @Test fun renderInMainWindow() {
        if (System.getenv("AVF_RENDER") != "1") return
        I18n.init("ru")
        UiFont.install()
        com.formdev.flatlaf.FlatLightLaf.setup()
        EditorFont.install()
        val dir = Files.createTempDirectory("sshm")
        Servers.useFile(dir.resolve("servers.json"))
        val pw = "secret"
        val sshd = SshServer.setUpDefaultServer().also { s ->
            s.host = "127.0.0.1"; s.port = 0
            s.keyPairProvider = KeyPairProvider.wrap(KeyPairGenerator.getInstance("RSA").also { it.initialize(2048) }.generateKeyPair())
            s.passwordAuthenticator = PasswordAuthenticator { u, p, _ -> u == "tester" && p == pw }
            s.publickeyAuthenticator = PublickeyAuthenticator { _, _, _ -> false }
            s.shellFactory = ProcessShellFactory("/bin/sh", "/bin/sh", "-i")
            s.subsystemFactories = listOf(SftpSubsystemFactory.Builder().build())
            s.start()
        }
        Tunnels.ui = object : TunnelUi {
            override fun confirmHost(host: String, port: Int, type: String, fingerprint: String, previous: String?) = true
            override fun askSecret(what: String): String? = pw
        }
        val srv = Server(name = "wms-prod", host = "127.0.0.1", sshPort = sshd.port, login = Credential(user = "tester"))
        Servers.book().servers += srv
        lateinit var w: MainWindow
        SwingUtilities.invokeAndWait {
            w = MainWindow()
            Tunnels.ui = object : TunnelUi {
                override fun confirmHost(host: String, port: Int, type: String, fingerprint: String, previous: String?) = true
                override fun askSecret(what: String): String? = pw
            }
            w.setSize(1200, 700); w.setLocation(-4000, 0); w.isVisible = true
            w.openServer(srv, SshKind.TERMINAL)
        }
        Thread.sleep(4000)
        SwingUtilities.invokeAndWait { w.openServer(srv, SshKind.FILES) }
        Thread.sleep(3000)
        val img = BufferedImage(1200, 700, BufferedImage.TYPE_INT_RGB)
        SwingUtilities.invokeAndWait { w.contentPane.paint(img.createGraphics()) }
        javax.imageio.ImageIO.write(img, "png", File("build/ssh-mainwindow.png"))
        SwingUtilities.invokeAndWait { w.dispose() }
        sshd.stop(true)
    }
}
