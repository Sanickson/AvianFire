package avianfire

import java.awt.Container
import java.awt.image.BufferedImage
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Живая проверка VPN (нужен Docker и тестовый сервер L2TP/IPsec): `AVF_VPN=сервер,пользователь,пароль,ключ`.
 * За VPN на 192.168.42.1:8000 должна отвечать строка HTTP. `AVF_VPN_PNG` сохраняет картинку раздела с подключённым VPN.
 */
class VpnScratchTest {
    @Test
    fun connectUseDisconnect() {
        val p = System.getenv("AVF_VPN")?.split(',') ?: return
        val fixed = java.net.ServerSocket(0).use { it.localPort }
        val v = VpnEntry(name = "Проба", host = p[0], user = p[1], port = fixed)
        try {
            val port = Vpns.connect(v, p[2], p[3])
            assertEquals(fixed, port)
            Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))).use { s ->
                s.soTimeout = 10_000
                s.connect(InetSocketAddress("192.168.42.1", 8000), 10_000)
                assertTrue(s.getInputStream().bufferedReader().readText().contains("server"))
            }
            assertEquals(VpnState.ON, Vpns.statuses()[v.id]?.state)
            System.getenv("AVF_VPN_PNG")?.let { render(v, it) }
        } finally {
            Vpns.disconnect(v.id)
        }
        assertEquals(null, Vpns.statuses()[v.id])
    }

    /** Подключение сервера СУБД с выбранным VPN: VPN поднимается самим туннелем, порт за ним открывается на 127.0.0.1. */
    @Test
    fun dbServerThroughVpn() {
        val p = System.getenv("AVF_VPN")?.split(',') ?: return
        val file = kotlin.io.path.createTempFile("servers", ".json").also { java.nio.file.Files.delete(it) }
        Servers.useFile(file)
        val v = VpnEntry(name = "Проба", host = p[0], user = p[1])
        try {
            Servers.book().vpns += v
            val d = DbServer(name = "За VPN", host = "192.168.42.1", fbPort = 8000, vpnId = v.id)
            val secrets = mapOf(v.secretId to p[2], v.pskSecretId to p[3])
            val base = Servers.requestOf(d)!!
            Tunnels.acquire(TunnelRequest(base.key, base.route, base.directHost, base.title, secrets = { secrets[it] })).use { lease ->
                Socket("127.0.0.1", lease.port).use { s ->
                    s.soTimeout = 10_000
                    assertTrue(s.getInputStream().bufferedReader().readText().contains("server"))
                }
                assertEquals(1, Vpns.users(v.id))
                assertTrue(lease.tunnel.check(), lease.tunnel.checkFailure.orEmpty())

                // пользователь отключил VPN под подключением и включил снова: порт SOCKS5 уже другой
                Vpns.disconnect(v.id)
                assertEquals(0, Vpns.users(v.id))
                Vpns.connect(v, p[2], p[3])
                assertEquals("M", Vpns.badge(v.id))
                // «Переподключиться»: тот же туннель берёт новую ссылку на VPN
                Tunnels.acquire(TunnelRequest(base.key, base.route, base.directHost, base.title, secrets = { secrets[it] })).use { again ->
                    assertEquals("MA", Vpns.badge(v.id))
                    assertTrue(again.tunnel.check(), again.tunnel.checkFailure.orEmpty())
                }
            }
            assertEquals(0, Vpns.users(v.id))
            // последнее подключение закрылось: VPN ждёт отключения, ручной режим отсчёт снимает
            Vpns.disconnect(v.id)
            Tunnels.acquire(TunnelRequest(base.key, base.route, base.directHost, base.title, secrets = { secrets[it] })).close()
            assertTrue((Vpns.idleLeft(v.id) ?: 0) in 50..60)
            Vpns.keep(v.id)
            assertEquals(null, Vpns.idleLeft(v.id))
            assertEquals("M", Vpns.badge(v.id))
        } finally {
            Vpns.disconnect(v.id)
            Servers.useFile(null)
        }
    }

    /** Проброс порта через VPN из раздела «Туннели»: постоянный локальный порт ведёт на адрес за VPN. */
    @Test
    fun forwardThroughVpn() {
        val p = System.getenv("AVF_VPN")?.split(',') ?: return
        val file = kotlin.io.path.createTempFile("servers", ".json").also { java.nio.file.Files.delete(it) }
        Servers.useFile(file)
        val v = VpnEntry(name = "Проба", host = p[0], user = p[1])
        try {
            Servers.book().vpns += v
            val local = java.net.ServerSocket(0).use { it.localPort }
            val f = PortForward(name = "Веб", vpnId = v.id, localPort = local.toString(), remoteHost = "192.168.42.1", remotePort = 8000)
            val secrets = mapOf(v.secretId to p[2], v.pskSecretId to p[3])
            val base = Servers.requestOf(f)
            val req = TunnelRequest(base.key, base.route, base.directHost, base.title, secrets = { secrets[it] })
            Tunnels.acquire(req).use { lease ->
                assertEquals(local, lease.port)
                Socket("127.0.0.1", local).use { s ->
                    s.soTimeout = 10_000
                    assertTrue(s.getInputStream().bufferedReader().readText().contains("server"))
                }
            }
            // занятый постоянный порт: ошибка, а не другой порт
            java.net.ServerSocket(local, 1, java.net.InetAddress.getByName("127.0.0.1")).use {
                kotlin.test.assertFailsWith<TunnelException> { Tunnels.acquire(req).close() }
            }
            assertEquals(0, Vpns.users(v.id))
        } finally {
            Vpns.disconnect(v.id)
            Servers.useFile(null)
        }
    }

    private fun render(v: VpnEntry, path: String) {
        val file = kotlin.io.path.createTempFile("servers", ".json").also { java.nio.file.Files.delete(it) }
        Servers.useFile(file)
        Servers.book().vpns += v
        Servers.book().vpns += VpnEntry(name = "Склад (отключён)", host = "vpn.example.org", user = "user2")
        lateinit var panel: VpnPanel
        SwingUtilities.invokeAndWait { panel = VpnPanel { null } }
        fun layout(c: Container) { c.doLayout(); c.components.filterIsInstance<Container>().forEach { layout(it) } }
        val poll = VpnPanel::class.java.getDeclaredMethod("poll").apply { isAccessible = true }
        SwingUtilities.invokeAndWait { panel.setSize(820, 220); layout(panel); poll.invoke(panel) }
        Thread.sleep(3000)
        SwingUtilities.invokeAndWait {
            panel.refresh(); layout(panel); layout(panel)
            val img = BufferedImage(820, 220, BufferedImage.TYPE_INT_RGB)
            val g = img.createGraphics(); panel.printAll(g); g.dispose()
            ImageIO.write(img, "png", java.io.File(path))
        }
        Servers.useFile(null)
    }
}
