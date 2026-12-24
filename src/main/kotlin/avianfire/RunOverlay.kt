package avianfire

import java.awt.AlphaComposite
import java.awt.Color
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.geom.RoundRectangle2D
import javax.swing.JComponent
import javax.swing.JLayer
import javax.swing.Timer
import javax.swing.UIManager
import javax.swing.plaf.LayerUI

/**
 * Накладка на содержимое вкладки скрипта, пока скрипт выполняется (пакетное действие: править текст, переключать вкладки и переносить
 * вкладку в другую базу в это время нельзя). Полупрозрачный фон, карточка с ходом выполнения: «Оператор N из M», полоса, которая растёт по
 * объёму выполненного текста, время с начала, примерная оценка остатка и начало текущего оператора. Остановка идёт кнопкой панели
 * инструментов, она вне накладки. Накладка гасит мышь и клавиши только на себе.
 *
 * Оценка остатка: время на один символ текста, потраченное на уже выполненные операторы, умножается на оставшийся текст. Она грубая (операторы
 * разной тяжести) и появляется после трёх секунд и двух выполненных операторов, подпись говорит «примерно».
 */
class RunOverlay(private val color: () -> Color? = { null }) : LayerUI<JComponent>() {
    @Volatile private var active = false
    private var layer: JLayer<*>? = null
    private var lengths = IntArray(0)

    /** Сумма длин первых k операторов: объём выполненного считается без прохода по списку на каждой отрисовке. */
    private var prefix = LongArray(1)
    private var totalChars = 0L
    @Volatile private var index = 0
    @Volatile private var preview = ""
    private var startedAt = 0L
    @Volatile private var stepStartedAt = 0L
    private var shown = 0.0
    private var phase = 0.0

    private val timer = Timer(40) {
        phase = (phase + 0.02) % 1.0
        layer?.repaint()
    }

    fun wrap(content: JComponent): JLayer<JComponent> = JLayer(content, this).also { layer = it }

    /** Скрипт начал выполняться: [lengths] это длины текстов операторов в порядке выполнения. */
    fun start(lengths: List<Int>) {
        this.lengths = lengths.toIntArray()
        prefix = LongArray(this.lengths.size + 1).also { p -> for (k in this.lengths.indices) p[k + 1] = p[k] + this.lengths[k] }
        totalChars = prefix.last().coerceAtLeast(1)
        index = 0
        preview = ""
        shown = 0.0
        startedAt = System.currentTimeMillis()
        stepStartedAt = startedAt
        active = true
        timer.start()
        layer?.repaint()
    }

    /**
     * Начался оператор с номером [i] (с нуля); [sql] его текст для строки под полосой. Вызывается из рабочего потока на каждом операторе:
     * только запоминает состояние, перерисовывает таймер накладки (событие потока интерфейса на оператор забило бы очередь на длинном скрипте).
     */
    fun step(i: Int, sql: String) {
        if (!active) return
        stepStartedAt = System.currentTimeMillis()
        preview = sql.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        index = i
    }

    fun stop() {
        if (!active) return
        active = false
        timer.stop()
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
        if (active && (e is MouseEvent || e is MouseWheelEvent || e is KeyEvent)) e.consume()
        else super.eventDispatched(e, l)
    }

    private fun doneChars(): Long = prefix[index.coerceIn(0, prefix.size - 1)]

    override fun paint(g: Graphics, c: JComponent) {
        super.paint(g, c)
        if (!active) return
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            val bg = UIManager.getColor("Panel.background") ?: Color.WHITE
            val fg = UIManager.getColor("Label.foreground") ?: Color.DARK_GRAY
            val dark = (bg.red + bg.green + bg.blue) / 3 < 128
            // затемнение содержимого: карточка на нём должна читаться отдельно
            g2.color = Color(0, 0, 0, if (dark) 120 else 85)
            g2.fillRect(0, 0, c.width, c.height)

            val now = System.currentTimeMillis()
            val elapsed = now - startedAt
            val done = doneChars()
            val target = done.toDouble() / totalChars
            shown += (target - shown) * 0.15
            val accent = color() ?: Color(38, 117, 191)
            val base = c.font ?: UIManager.getFont("Label.font") ?: g2.font

            val w = minOf(480, c.width - 40).coerceAtLeast(200)
            val h = 132
            val x = (c.width - w) / 2
            val y = (c.height - h) / 2 - 20
            // тень и сама карточка: светлее фона окна (в тёмной теме выше по тону), с заметной рамкой
            for (k in 6 downTo 1) {
                g2.color = Color(0, 0, 0, 10)
                g2.fill(RoundRectangle2D.Double(x - k.toDouble(), y - k + 3.0, w + 2.0 * k, h + 2.0 * k, 14.0 + k, 14.0 + k))
            }
            val card = if (dark) Color(bg.red + 18, bg.green + 18, bg.blue + 18) else Color.WHITE
            g2.color = card
            g2.fill(RoundRectangle2D.Double(x.toDouble(), y.toDouble(), w.toDouble(), h.toDouble(), 14.0, 14.0))
            g2.color = Color(fg.red, fg.green, fg.blue, 90)
            g2.draw(RoundRectangle2D.Double(x + 0.5, y + 0.5, w - 1.0, h - 1.0, 14.0, 14.0))

            val pad = 22
            var ty = y + 34
            g2.color = fg
            g2.font = base.deriveFont(Font.BOLD, 15f)
            g2.drawString(t("run.overlay.title"), x + pad, ty)
            g2.font = base.deriveFont(Font.PLAIN, 13f)
            val step = t("run.overlay.step", (index + 1).toString(), lengths.size.toString())
            g2.drawString(step, x + w - pad - g2.fontMetrics.stringWidth(step), ty)

            // полоса: заливка по объёму выполненного, по ней бежит блик
            val bx = x + pad
            val bw = w - 2 * pad
            val by = y + 52
            val bh = 8
            g2.color = Color(fg.red, fg.green, fg.blue, 30)
            g2.fill(RoundRectangle2D.Double(bx.toDouble(), by.toDouble(), bw.toDouble(), bh.toDouble(), bh.toDouble(), bh.toDouble()))
            val fill = (bw * shown.coerceIn(0.0, 1.0)).coerceAtLeast(bh.toDouble())
            val clip = g2.clip
            g2.clip(RoundRectangle2D.Double(bx.toDouble(), by.toDouble(), fill, bh.toDouble(), bh.toDouble(), bh.toDouble()))
            g2.color = accent
            g2.fillRect(bx, by, fill.toInt(), bh)
            val sx = bx + ((fill + 60) * phase - 60).toInt()
            g2.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.45f)
            g2.paint = java.awt.GradientPaint(sx.toFloat(), 0f, Color(255, 255, 255, 0), sx + 30f, 0f, Color.WHITE)
            g2.fillRect(sx, by, 30, bh)
            g2.paint = java.awt.GradientPaint(sx + 30f, 0f, Color.WHITE, sx + 60f, 0f, Color(255, 255, 255, 0))
            g2.fillRect(sx + 30, by, 30, bh)
            g2.composite = AlphaComposite.SrcOver
            g2.clip = clip

            // время: прошло и примерная оценка остатка
            ty = by + bh + 24
            g2.font = base.deriveFont(Font.PLAIN, 12f)
            g2.color = Color(fg.red, fg.green, fg.blue, 190)
            val elapsedText = t("run.overlay.elapsed", format(elapsed / 1000))
            g2.drawString(elapsedText, x + pad, ty)
            val sinceStep = now - stepStartedAt
            if (elapsed >= ETA_AFTER_MS && index >= 2 && done > 0) {
                val rate = (stepStartedAt - startedAt).toDouble() / done
                val left = (rate * (totalChars - done) - sinceStep).toLong().coerceAtLeast(0)
                val etaText = t("run.overlay.eta", format((left + 999) / 1000))
                g2.drawString(etaText, x + w - pad - g2.fontMetrics.stringWidth(etaText), ty)
            }

            // начало текущего оператора
            ty += 22
            g2.font = Font(Font.MONOSPACED, Font.PLAIN, 12)
            g2.color = Color(fg.red, fg.green, fg.blue, 140)
            g2.drawString(ellipsize(preview, g2, w - 2 * pad), x + pad, ty)
        } finally { g2.dispose() }
    }

    private fun ellipsize(text: String, g2: Graphics2D, width: Int): String {
        if (g2.fontMetrics.stringWidth(text) <= width) return text
        var s = text
        while (s.isNotEmpty() && g2.fontMetrics.stringWidth("$s…") > width) s = s.dropLast(1)
        return "$s…"
    }

    private fun format(sec: Long) = if (sec >= 3600) "%d:%02d:%02d".format(sec / 3600, sec / 60 % 60, sec % 60) else "%d:%02d".format(sec / 60, sec % 60)

    companion object {
        const val ETA_AFTER_MS = 3000L
    }
}
