package avianfire

import java.awt.AlphaComposite
import java.awt.Color
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.geom.Ellipse2D
import javax.swing.JComponent
import javax.swing.JLayer
import javax.swing.Timer
import javax.swing.UIManager
import javax.swing.plaf.LayerUI

/**
 * Накладка на всю рабочую область базы (дерево объектов и вкладки), пока читается её системная информация: полупрозрачный фон,
 * крутилка того же вида, что у подключения в дереве (кольцо из точек), и подпись. Пока накладка показана, мышь и клавиши рабочей области
 * не действуют. [subtitle] даёт вторую строку (имя базы).
 */
class LoadingOverlay(private val subtitle: () -> String?, private val color: () -> Color? = { null }) : LayerUI<JComponent>() {
    private var loading = false
    private var phase = 0
    private var layer: JLayer<*>? = null

    // Крутилка идёт только пока накладка показана
    private val timer = Timer(110) { phase = (phase + 1) % 8; layer?.repaint() }

    fun wrap(content: JComponent): JLayer<JComponent> = JLayer(content, this).also { layer = it }

    fun setLoading(on: Boolean) {
        if (loading == on) return
        loading = on
        if (on) timer.start() else timer.stop()
        layer?.repaint()
    }

    override fun installUI(c: JComponent) {
        super.installUI(c)
        (c as JLayer<*>).layerEventMask = java.awt.AWTEvent.MOUSE_EVENT_MASK or java.awt.AWTEvent.MOUSE_MOTION_EVENT_MASK or
            java.awt.AWTEvent.MOUSE_WHEEL_EVENT_MASK or java.awt.AWTEvent.KEY_EVENT_MASK
    }

    override fun uninstallUI(c: JComponent) {
        (c as JLayer<*>).layerEventMask = 0
        timer.stop()
        super.uninstallUI(c)
    }

    override fun eventDispatched(e: java.awt.AWTEvent, l: JLayer<out JComponent>) {
        if (loading && (e is MouseEvent || e is MouseWheelEvent || e is KeyEvent)) e.consume()
        else super.eventDispatched(e, l)
    }

    override fun paint(g: Graphics, c: JComponent) {
        super.paint(g, c)
        if (!loading) return
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            val bg = UIManager.getColor("Panel.background") ?: Color.WHITE
            g2.color = Color(bg.red, bg.green, bg.blue, 225)
            g2.fillRect(0, 0, c.width, c.height)

            val cx = c.width / 2.0
            val cy = c.height / 2.0 - 24
            val radius = 24.0
            val dot = color() ?: Color(38, 117, 191) // цвет метки базы, без неё прежний синий
            for (i in 0 until 8) {
                val a = Math.toRadians(i * 45.0 - 90)
                val age = ((phase - i) % 8 + 8) % 8
                g2.color = Color(dot.red, dot.green, dot.blue, (255 - age * 30).coerceAtLeast(35))
                g2.fill(Ellipse2D.Double(cx + Math.cos(a) * radius - 5.0, cy + Math.sin(a) * radius - 5.0, 10.0, 10.0))
            }

            val base = c.font ?: UIManager.getFont("Label.font") ?: g2.font
            val fg = UIManager.getColor("Label.foreground") ?: Color.DARK_GRAY
            g2.color = fg
            g2.font = base.deriveFont(Font.BOLD, 16f)
            val title = t("loading.system")
            g2.drawString(title, (cx - g2.fontMetrics.stringWidth(title) / 2).toInt(), (cy + radius + 38).toInt())
            subtitle()?.let { name ->
                g2.font = base.deriveFont(Font.PLAIN, 13f)
                g2.color = Color(fg.red, fg.green, fg.blue, 150)
                g2.drawString(name, (cx - g2.fontMetrics.stringWidth(name) / 2).toInt(), (cy + radius + 60).toInt())
            }
        } finally { g2.dispose() }
    }
}
