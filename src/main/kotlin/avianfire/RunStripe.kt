package avianfire

import java.awt.Color
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import javax.swing.JComponent
import javax.swing.Timer
import javax.swing.UIManager

/**
 * Полоска выполнения между панелью кнопок и вкладками: в покое прозрачная (остаётся только зазор), пока [busy] включено,
 * по ней бегает тонкий отрезок акцентного цвета. Высота зарезервирована, поэтому раскладка не прыгает.
 */
class RunStripe(private val height: Int = 4, private val showDelayMs: Int = 0, private val color: () -> Color? = { null }) : JComponent() {
    private var phase = 0.0
    private val timer = Timer(16) {
        phase = (phase + 0.0053) % 1.0 // цикл туда и обратно около 3 с
        repaint()
    }

    /** Полоска видна, только когда выполнение идёт дольше [showDelayMs]: быстрые фоновые чтения её не мигают. */
    private var visibleNow = false
    private val delay = Timer(showDelayMs.coerceAtLeast(1)) { if (busy) { visibleNow = true; timer.start(); repaint() } }.apply { isRepeats = false }

    var busy: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) {
                if (showDelayMs <= 0) { visibleNow = true; timer.start() } else delay.restart()
            } else {
                delay.stop()
                visibleNow = false
                timer.stop()
            }
            repaint()
        }

    init {
        isOpaque = false
    }

    override fun getPreferredSize(): Dimension = Dimension(0, height)
    override fun getMinimumSize(): Dimension = Dimension(0, height)

    override fun removeNotify() {
        timer.stop()
        delay.stop()
        super.removeNotify()
    }

    override fun addNotify() {
        super.addNotify()
        if (busy && visibleNow) timer.start()
    }

    override fun paintComponent(g: Graphics) {
        if (!busy || !visibleNow || width <= 0) return
        val g2 = g.create() as Graphics2D
        try {
            val accent = color() ?: defaultAccent()
            val thickness = 2
            val y = (height - thickness) / 2
            val seg = (width * 0.3).toInt().coerceAtLeast(40)
            // туда и обратно: положение отрезка по треугольной волне
            val lin = if (phase < 0.5) phase * 2 else (1 - phase) * 2
            val t = lin * lin * (3 - 2 * lin) // сглаживание у краёв
            val x = ((width - seg) * t).toInt()
            g2.color = accent
            g2.fillRoundRect(x, y, seg, thickness, thickness, thickness)
        } finally {
            g2.dispose()
        }
    }

    companion object {
        /** Цвет линии выбранной вкладки базы: метка базы, а без неё линия темы по умолчанию (как в `DbTabs.applyUnderline`). */
        fun accentFor(entry: DbEntry): Color? = entry.color?.let { runCatching { Color.decode(it) }.getOrNull() }

        /** Цвет выполнения для базы: метка или цвет линии вкладки из темы; один для полоски, крутилки и подкраски заголовка. */
        fun colorFor(entry: DbEntry): Color = accentFor(entry) ?: defaultAccent()

        private fun defaultAccent(): Color = UIManager.getColor("TabbedPane.underlineColor") ?: UIManager.getColor("Component.focusColor") ?: Color(0x2F6FDE)
    }
}
