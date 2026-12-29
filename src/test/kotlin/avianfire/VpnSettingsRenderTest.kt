package avianfire

import java.awt.image.BufferedImage
import java.io.File
import javax.swing.JFrame
import javax.swing.SwingUtilities
import kotlin.test.Test

/** Снимок окна настроек VPN L2TP (`build/vpn-settings.png`). Запускается только с AVF_RENDER=1. */
class VpnSettingsRenderTest {
    @Test fun render() {
        if (System.getenv("AVF_RENDER") != "1") return
        I18n.init("ru")
        UiFont.install()
        com.formdev.flatlaf.FlatLightLaf.setup()
        val frame = JFrame().apply { setSize(900, 600); setLocation(-4000, 0); isVisible = true }
        lateinit var dialog: VpnSettingsDialog
        SwingUtilities.invokeAndWait { dialog = VpnSettingsDialog(frame) }
        // то, что реально нашлось на этой машине
        val own = VpnTools.vpn2port()
        val docker = VpnTools.docker()
        Thread.sleep(1500)
        SwingUtilities.invokeAndWait { dialog.show(own, docker); dialog.setLocation(-4000, 0); dialog.validate() }
        val img = BufferedImage(dialog.contentPane.width, dialog.contentPane.height, BufferedImage.TYPE_INT_RGB)
        SwingUtilities.invokeAndWait { dialog.contentPane.paint(img.createGraphics()) }
        javax.imageio.ImageIO.write(img, "png", File("build/vpn-settings.png"))
        // свой путь и программа не найдена: появляется кнопка возврата к поиску
        SettingsStore.current.vpn2portPath = "/opt/nowhere/vpn2port"
        SwingUtilities.invokeAndWait { dialog.dispose(); dialog = VpnSettingsDialog(frame) }
        Thread.sleep(1500)
        SwingUtilities.invokeAndWait { dialog.show(null, VpnTools.Docker(null, VpnTools.DockerState.NOT_FOUND)); dialog.setLocation(-4000, 0); dialog.validate() }
        val other = BufferedImage(dialog.contentPane.width, dialog.contentPane.height, BufferedImage.TYPE_INT_RGB)
        SwingUtilities.invokeAndWait { dialog.contentPane.paint(other.createGraphics()) }
        javax.imageio.ImageIO.write(other, "png", File("build/vpn-settings-missing.png"))
        dialog.dispose(); frame.dispose()
    }
}
