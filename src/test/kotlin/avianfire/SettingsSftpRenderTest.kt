package avianfire

import java.awt.image.BufferedImage
import java.io.File
import javax.swing.JFrame
import javax.swing.JTabbedPane
import javax.swing.SwingUtilities
import kotlin.test.Test

/** Снимок вкладки «SFTP» окна настроек в PNG (`build/settings-sftp.png`). Запускается только с AVF_RENDER=1. */
class SettingsSftpRenderTest {
    @Test fun render() {
        if (System.getenv("AVF_RENDER") != "1") return
        I18n.init("ru")
        UiFont.install()
        com.formdev.flatlaf.FlatLightLaf.setup()
        val frame = JFrame().apply { setSize(900, 600); setLocation(-4000, 0); isVisible = true }
        lateinit var dialog: SettingsDialog
        SwingUtilities.invokeAndWait { dialog = SettingsDialog(frame) }
        fun tabs(c: java.awt.Container): JTabbedPane? = c.components.firstNotNullOfOrNull { (it as? JTabbedPane) ?: (it as? java.awt.Container)?.let { x -> tabs(x) } }
        SwingUtilities.invokeAndWait {
            val t = tabs(dialog.contentPane)!!
            t.selectedIndex = t.tabCount - 1
            dialog.setLocation(-4000, 0); dialog.pack(); dialog.contentPane.doLayout(); dialog.validate()
        }
        val img = BufferedImage(dialog.width, dialog.height, BufferedImage.TYPE_INT_RGB)
        SwingUtilities.invokeAndWait { dialog.contentPane.paint(img.createGraphics()) }
        javax.imageio.ImageIO.write(img, "png", File("build/settings-sftp.png"))
        dialog.dispose(); frame.dispose()
    }

    /** Вкладка «Результаты» окна настроек (`build/settings-grid.png`). */
    @Test fun renderGrid() {
        if (System.getenv("AVF_RENDER") != "1") return
        I18n.init("ru")
        UiFont.install()
        com.formdev.flatlaf.FlatLightLaf.setup()
        val frame = JFrame().apply { setSize(900, 600); setLocation(-4000, 0); isVisible = true }
        lateinit var dialog: SettingsDialog
        SwingUtilities.invokeAndWait { dialog = SettingsDialog(frame) }
        fun tabs(c: java.awt.Container): JTabbedPane? = c.components.firstNotNullOfOrNull { (it as? JTabbedPane) ?: (it as? java.awt.Container)?.let { x -> tabs(x) } }
        SwingUtilities.invokeAndWait {
            val t = tabs(dialog.contentPane)!!
            t.selectedIndex = (0 until t.tabCount).first { t.getTitleAt(it) == t("settings.tab.grid") }
            dialog.setLocation(-4000, 0); dialog.pack(); dialog.contentPane.doLayout(); dialog.validate()
        }
        val img = BufferedImage(dialog.width, dialog.height, BufferedImage.TYPE_INT_RGB)
        SwingUtilities.invokeAndWait { dialog.contentPane.paint(img.createGraphics()) }
        javax.imageio.ImageIO.write(img, "png", File("build/settings-grid.png"))
        dialog.dispose(); frame.dispose()
    }

    /** Пункты списка «Программа по умолчанию» с выбранной вручную программой (`build/program-picker.png`). */
    @Test fun renderPicker() {
        if (System.getenv("AVF_RENDER") != "1") return
        I18n.init("ru")
        UiFont.install()
        com.formdev.flatlaf.FlatLightLaf.setup()
        val picker = ProgramPicker("/Applications/Visual Studio Code.app", "", { null }) { _, _ -> }
        val list = javax.swing.JList(picker.model).apply { cellRenderer = picker.renderer; selectedIndex = 0 }
        val frame = JFrame().apply { contentPane.add(list); setSize(320, 130); setLocation(-4000, 0); isVisible = true }
        Thread.sleep(200)
        val img = BufferedImage(320, 130, BufferedImage.TYPE_INT_RGB)
        SwingUtilities.invokeAndWait { frame.contentPane.paint(img.createGraphics()) }
        javax.imageio.ImageIO.write(img, "png", File("build/program-picker.png"))
        frame.dispose()
    }
}
