package avianfire

import java.awt.Color
import java.awt.GradientPaint
import java.awt.Image
import java.awt.RenderingHints
import java.awt.Taskbar
import java.awt.geom.Ellipse2D
import java.awt.geom.Rectangle2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import javax.swing.JFrame

/** Значок приложения рисуется кодом: цилиндр базы данных в цветах Firebird (не копия официального логотипа) с буквами AF (AvianFire, Administrator Firebird). */
object AppIcon {
    private val sizes = listOf(16, 32, 48, 64, 128, 256, 512)

    fun render(size: Int): BufferedImage {
        val img = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        val s = size.toDouble()
        val pad = s * 0.06
        val shape = RoundRectangle2D.Double(pad, pad, s - 2 * pad, s - 2 * pad, s * 0.24, s * 0.24)
        g.paint = GradientPaint(0f, 0f, Color(0x3A3F4F), 0f, size.toFloat(), Color(0x181B24))
        g.fill(shape)
        g.paint = GradientPaint(0f, 0f, Color(255, 255, 255, 38), 0f, size * 0.5f, Color(255, 255, 255, 0))
        g.fill(RoundRectangle2D.Double(pad, pad, s - 2 * pad, (s - 2 * pad) * 0.5, s * 0.24, s * 0.24))

        // база данных: крупный цилиндр в цветах Firebird, на нём FB; 
        val withText = size >= 32
        val w = s * 0.58
        val x = (s - w) / 2
        val ellipse = s * 0.19
        val bodyHeight = if (withText) s * 0.47 else s * 0.45
        val top = (s - (ellipse + bodyHeight)) / 2 // цилиндр по центру плитки: сверху и снизу одинаковые отступы
        val body = java.awt.geom.Area(Rectangle2D.Double(x, top + ellipse / 2, w, bodyHeight))
        body.add(java.awt.geom.Area(Ellipse2D.Double(x, top + bodyHeight, w, ellipse)))
        g.paint = java.awt.GradientPaint(x.toFloat(), 0f, Color(0xFF9A2E), (x + w).toFloat(), 0f, Color(0xC9300C))
        g.fill(body)
        g.paint = GradientPaint(0f, top.toFloat(), Color(0xFFD27A), 0f, (top + ellipse).toFloat(), Color(0xFF9A2E))
        g.fill(Ellipse2D.Double(x, top, w, ellipse))
        g.color = Color(0xA82608)
        g.stroke = java.awt.BasicStroke((s * 0.008).toFloat())
        g.draw(Ellipse2D.Double(x, top, w, ellipse))

        if (withText) {
            g.font = java.awt.Font(java.awt.Font.SANS_SERIF, java.awt.Font.BOLD, (s * 0.25).toInt())
            val fm = g.fontMetrics
            val fx = ((s - fm.stringWidth("AF")) / 2).toFloat()
            // центр по лицевой стороне цилиндра: между нижней точкой верхнего эллипса и нижней точкой нижнего
            // (границы лицевой стороны изогнуты, поэтому оптический центр чуть выше геометрического)
            val faceCenter = top + ellipse + bodyHeight / 2 - ellipse * 0.22
            val glyphs = g.font.createGlyphVector(g.fontRenderContext, "AF").visualBounds
            val fy = (faceCenter - glyphs.centerY).toFloat()
            g.color = Color(0, 0, 0, 90)
            g.drawString("AF", fx + (s * 0.006).toFloat(), fy + (s * 0.008).toFloat())
            g.color = Color.WHITE
            g.drawString("AF", fx, fy)
        }
        g.dispose()
        return img
    }

    fun images(): List<Image> = sizes.map { render(it) }

    /** Значок окна и значок в Dock (macOS) или на панели задач. Если система не поддерживает, молча пропускается. */
    fun install(frame: JFrame) {
        frame.iconImages = images()
        try {
            if (Taskbar.isTaskbarSupported() && Taskbar.getTaskbar().isSupported(Taskbar.Feature.ICON_IMAGE)) {
                Taskbar.getTaskbar().iconImage = render(512)
            }
        } catch (_: Exception) {
        }
    }
}
