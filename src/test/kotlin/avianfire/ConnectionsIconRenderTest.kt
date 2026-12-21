package avianfire

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test

/** Снимок значка кнопки «Подключения» рядом со старым штекером (`build/connections-icon.png`). Только с AVF_RENDER=1. */
class ConnectionsIconRenderTest {
    @Test fun render() {
        if (System.getenv("AVF_RENDER") != "1") return
        val img = BufferedImage(520, 140, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = Color(0xF2F2F2); g.fillRect(0, 0, 520, 140)
        var x = 10
        for ((name, size) in listOf("plug" to 22, "connections" to 22, "connections" to 44, "connections" to 88)) {
            Icons.large(name, size).paintIcon(null, g, x, 20); x += size + 40
        }
        g.dispose()
        File("build").mkdirs(); ImageIO.write(img, "png", File("build/connections-icon.png"))
    }
}
