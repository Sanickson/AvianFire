package avianfire

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Component
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.geom.Ellipse2D
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import javax.swing.Icon

/** Иконки рисуются кодом (векторные, чёткие на Retina), чтобы не таскать файлы ресурсов. */
private class DrawnIcon(private val draw: (Graphics2D) -> Unit) : Icon {
    override fun getIconWidth() = 16
    override fun getIconHeight() = 16

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            // у недоступной кнопки значок бледный
            if (c != null && !c.isEnabled) g2.composite = java.awt.AlphaComposite.getInstance(java.awt.AlphaComposite.SRC_OVER, 0.35f)
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g2.translate(x, y)
            draw(g2)
        } finally {
            g2.dispose()
        }
    }
}

/** Значок [base] (нарисованный на 16×16), увеличенный до [size]×[size]. */
private class ScaledIcon(private val base: Icon, private val size: Int) : Icon {
    override fun getIconWidth() = size
    override fun getIconHeight() = size

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            g2.translate(x, y)
            g2.scale(size / 16.0, size / 16.0)
            base.paintIcon(c, g2, 0, 0)
        } finally {
            g2.dispose()
        }
    }
}

object Icons {
    private val blue = Color(0x3B7DD8)
    private val green = Color(0x3FA34D)
    private val orange = Color(0xE08A1E)
    private val red = Color(0xD64545)
    private val purple = Color(0x8E5BC0)
    private val brown = Color(0xB5833A)
    private val yellow = Color(0xF2C230)
    private val teal = Color(0x2E9C9C)
    private val gray = Color(0x8A8F98)

    private fun darker(c: Color) = c.darker()

    private fun Graphics2D.lineWidth(w: Float) { stroke = BasicStroke(w, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND) }

    private fun cylinder(g: Graphics2D, color: Color) {
        g.color = color
        g.fillRect(2, 4, 12, 9)
        g.fill(Ellipse2D.Double(2.0, 10.5, 12.0, 4.5))
        g.color = color.brighter()
        g.fill(Ellipse2D.Double(2.0, 1.5, 12.0, 5.0))
        g.color = darker(color)
        g.lineWidth(1f)
        g.draw(Ellipse2D.Double(2.0, 1.5, 12.0, 5.0))
        g.drawLine(2, 4, 2, 12)
        g.drawLine(14, 4, 14, 12)
    }

    private fun table(g: Graphics2D, color: Color) {
        g.color = Color.WHITE
        g.fillRect(1, 2, 14, 12)
        g.color = color
        g.fillRect(1, 2, 14, 4)
        g.lineWidth(1f)
        g.drawRect(1, 2, 14, 12)
        g.drawLine(1, 9, 15, 9)
        g.drawLine(1, 12, 15, 12)
        g.drawLine(6, 6, 6, 14)
    }

    private fun person(g: Graphics2D, color: Color) {
        g.color = color
        g.fill(Ellipse2D.Double(4.5, 1.5, 7.0, 7.0))
        val body = Path2D.Double()
        body.moveTo(1.5, 15.0)
        body.curveTo(1.5, 8.5, 14.5, 8.5, 14.5, 15.0)
        body.closePath()
        g.fill(body)
    }

    /** Надпись по центру значка 16×16 (по видимым границам букв, а не по базовой линии: иначе «fx» стоит ниже и левее соседних значков). */
    private fun centeredText(g: Graphics2D, s: String, color: Color, style: Int, size: Float, family: String = Font.SANS_SERIF) {
        g.color = color
        g.font = Font(family, style, 1).deriveFont(size)
        val bounds = g.font.createGlyphVector(g.fontRenderContext, s).visualBounds
        g.drawString(s, (8.0 - bounds.centerX).toFloat(), (8.0 - bounds.centerY).toFloat())
    }

    private fun text(g: Graphics2D, s: String, color: Color, style: Int, size: Float, x: Int, y: Int, family: String = Font.SANS_SERIF) {
        g.color = color
        g.font = Font(family, style, 1).deriveFont(size)
        g.drawString(s, x, y)
    }

    private val cache = HashMap<String, Icon>()

    private fun cached(key: String, draw: (Graphics2D) -> Unit): Icon = cache.getOrPut(key) { DrawnIcon(draw) }

    /** Вращающийся значок «идёт выполнение» для заголовка вкладки; [step] это номер кадра (8 кадров на оборот), значок каждый раз новый. */
    fun spinner(step: Int, tint: Color? = null): Icon = DrawnIcon { g ->
        val c = tint ?: blue
        g.lineWidth(2f)
        val head = step.mod(8)
        for (i in 0 until 8) {
            // сегмент за «головой» бледнеет: так видно направление вращения
            val age = (head - i).mod(8)
            g.color = Color(c.red, c.green, c.blue, (255 - age * 30).coerceAtLeast(40))
            val a = Math.toRadians(i * 45.0 - 90)
            g.drawLine((8 + 3.5 * Math.cos(a)).toInt().coerceAtLeast(0), (8 + 3.5 * Math.sin(a)).toInt(), (8 + 6.5 * Math.cos(a)).toInt(), (8 + 6.5 * Math.sin(a)).toInt())
        }
    }

    /** Красная пометка «закончилось ошибкой» для заголовка вкладки. */
    /** Зелёный цвет «всё в порядке» для подписей. */
    fun okColor(): Color = green

    /** Красный цвет ошибок и «нет плана» в таблицах проверки планов. */
    fun errorColor(): Color = red

    /** Цвет значка «пояснение» ([info]): оранжевый для предупреждения, синий для справки (тем же цветом подписи рядом со значком). */
    fun noteColor(warning: Boolean): Color = if (warning) orange else blue

    /** Значок «пояснение»: кружок с буквой i; оранжевый, если в пояснении предупреждение. */
    fun info(warning: Boolean): Icon = cached(if (warning) "info-warning" else "info") { g ->
        g.color = if (warning) orange else blue; g.fill(Ellipse2D.Double(1.0, 1.0, 14.0, 14.0))
        centeredText(g, "i", Color.WHITE, Font.BOLD, 11f)
    }

    /** Зелёная пометка «отладка остановилась на точке останова» для заголовка вкладки: кружок с паузой. */
    fun pausedMark(): Icon = cached("paused-mark") { g ->
        g.color = green; g.fill(Ellipse2D.Double(2.0, 2.0, 12.0, 12.0))
        g.color = Color.WHITE; g.fillRect(5, 5, 2, 6); g.fillRect(9, 5, 2, 6)
    }

    /** Оранжевая галочка в заголовке не выбранной вкладки: в ней остались незафиксированные изменения (коммит или откат ещё не нажаты). */
    fun uncommittedMark(): Icon = cached("uncommitted-mark") { g ->
        g.color = orange; g.fill(Ellipse2D.Double(2.0, 2.0, 12.0, 12.0))
        g.color = Color.WHITE; g.lineWidth(1.8f); g.drawLine(5, 8, 7, 10); g.drawLine(7, 10, 11, 5)
    }

    fun failedMark(): Icon = cached("failed-mark") { g ->
        g.color = red; g.fill(Ellipse2D.Double(2.0, 2.0, 12.0, 12.0))
        g.color = Color.WHITE; g.lineWidth(1.8f); g.drawLine(5, 5, 11, 11); g.drawLine(11, 5, 5, 11)
    }

    fun folder(open: Boolean): Icon = cached(if (open) "folder-open" else "folder") { g ->
        g.color = Color(0xE0A92B)
        g.fill(RoundRectangle2D.Double(1.0, 2.5, 6.0, 4.0, 1.5, 1.5))
        g.fill(RoundRectangle2D.Double(1.0, 4.0, 14.0, 9.5, 2.0, 2.0))
        g.color = yellow
        if (open) {
            val p = Path2D.Double()
            p.moveTo(3.5, 7.0); p.lineTo(16.0, 7.0); p.lineTo(13.5, 13.5); p.lineTo(1.0, 13.5); p.closePath()
            g.fill(p)
        } else {
            g.fill(RoundRectangle2D.Double(1.0, 6.0, 14.0, 7.5, 2.0, 2.0))
        }
    }

    fun column(): Icon = cached("column") { g ->
        g.color = Color.WHITE
        g.fillRoundRect(2, 2, 12, 12, 3, 3)
        g.color = blue
        g.lineWidth(1f)
        g.drawRoundRect(2, 2, 12, 12, 3, 3)
        g.fillRect(5, 5, 6, 2)
        g.fillRect(5, 9, 6, 2)
    }

    /** Круглая белая подложка в правом нижнем углу значка, а на ней знак [mark] цветом [color] (плюс «добавить»). */
    /** Кружок цвета состояния (в шрифте интерфейса нет символа «●»). */
    fun dot(color: Color): Icon = cached("dot-" + color.rgb) { g ->
        g.color = color; g.fill(Ellipse2D.Double(3.5, 3.5, 9.0, 9.0))
    }

    private fun badge(g: Graphics2D, color: Color, mark: () -> Unit) {
        g.color = Color.WHITE; g.fill(Ellipse2D.Double(8.0, 8.0, 8.0, 8.0))
        g.color = color; g.lineWidth(1.6f); mark()
    }

    /** Крутилка (кольцо из точек) для строки, пока идёт подключение: [phase] сдвигает светлую «голову»; перерисовывать по таймеру. */
    fun spinner(phase: Int, light: Boolean = false, tint: Color? = null): Icon = object : Icon {
        override fun getIconWidth() = 16
        override fun getIconHeight() = 16
        override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                for (i in 0 until 8) {
                    val a = Math.toRadians(i * 45.0 - 90)
                    val age = ((phase - i) % 8 + 8) % 8
                    // на синем выделении строки точки светлые
                    g2.color = if (light) Color(255, 255, 255, (255 - age * 30).coerceAtLeast(45)) else (tint ?: Color(38, 117, 191)).let { Color(it.red, it.green, it.blue, (255 - age * 30).coerceAtLeast(35)) }
                    g2.fill(Ellipse2D.Double(x + 8 + Math.cos(a) * 5.8 - 1.6, y + 8 + Math.sin(a) * 5.8 - 1.6, 3.2, 3.2))
                }
            } finally { g2.dispose() }
        }
    }

    /** Значок действия увеличенного размера для кнопок панели инструментов. */
    fun large(name: String, size: Int = 20): Icon = largeCache.getOrPut("$name-$size") { ScaledIcon(action(name), size) }

    private val largeCache = HashMap<String, Icon>()

    /** Значок вида объекта увеличенного размера (для кнопок панелей инструментов). */
    fun largeOf(kind: Kind, size: Int = 20): Icon = largeCache.getOrPut("kind-${kind.name}-$size") { ScaledIcon(of(kind), size) }

    /** Значки действий для кнопок и меню: add, edit, delete, up, down, refresh, copy, open, save, compile, run, stop, commit, rollback, lazy. */
    fun action(name: String): Icon = cached("action-$name") { g ->
        val ink = Color(0x4A5568)
        when (name) {
            "add" -> { g.color = green; g.lineWidth(2.4f); g.drawLine(8, 3, 8, 13); g.drawLine(3, 8, 13, 8) }
            "delete" -> { g.color = red; g.lineWidth(2.4f); g.drawLine(4, 4, 12, 12); g.drawLine(12, 4, 4, 12) }
            "edit" -> {
                val pencil = Path2D.Double()
                pencil.moveTo(2.0, 14.0); pencil.lineTo(3.0, 10.0); pencil.lineTo(11.0, 2.0); pencil.lineTo(14.0, 5.0); pencil.lineTo(6.0, 13.0); pencil.closePath()
                g.color = orange; g.fill(pencil)
                g.color = darker(orange); g.lineWidth(1f); g.draw(pencil)
                g.color = Color.WHITE; g.drawLine(10, 3, 13, 6)
            }
            "search" -> { g.color = ink; g.lineWidth(1.8f); g.drawOval(2, 2, 8, 8); g.drawLine(9, 9, 14, 14) }
            "up" -> {
                val arrow = Path2D.Double()
                arrow.moveTo(8.0, 2.0); arrow.lineTo(13.0, 8.0); arrow.lineTo(9.5, 8.0); arrow.lineTo(9.5, 14.0); arrow.lineTo(6.5, 14.0); arrow.lineTo(6.5, 8.0); arrow.lineTo(3.0, 8.0); arrow.closePath()
                g.color = blue; g.fill(arrow)
            }
            "down" -> {
                val arrow = Path2D.Double()
                arrow.moveTo(8.0, 14.0); arrow.lineTo(13.0, 8.0); arrow.lineTo(9.5, 8.0); arrow.lineTo(9.5, 2.0); arrow.lineTo(6.5, 2.0); arrow.lineTo(6.5, 8.0); arrow.lineTo(3.0, 8.0); arrow.closePath()
                g.color = blue; g.fill(arrow)
            }
            "replace" -> {
                // замена одного другим: стрелка вправо (синяя) и стрелка влево (оранжевая)
                g.lineWidth(2f)
                g.color = blue; g.drawLine(2, 5, 10, 5)
                val right = Path2D.Double(); right.moveTo(9.0, 1.5); right.lineTo(14.5, 5.0); right.lineTo(9.0, 8.5); right.closePath(); g.fill(right)
                g.color = orange; g.drawLine(6, 11, 14, 11)
                val left = Path2D.Double(); left.moveTo(7.0, 7.5); left.lineTo(1.5, 11.0); left.lineTo(7.0, 14.5); left.closePath(); g.fill(left)
            }
            "refresh", "rollback", "refresh-changed" -> {
                val flip = name == "rollback"
                // «refresh-changed»: тот же значок оранжевым, когда в редакторе есть несохранённые изменения
                g.color = if (flip || name == "refresh-changed") orange else blue
                g.lineWidth(2f)
                g.draw(java.awt.geom.Arc2D.Double(3.0, 3.0, 10.0, 10.0, if (flip) 140.0 else 40.0, if (flip) 260.0 else 260.0, java.awt.geom.Arc2D.OPEN))
                val head = Path2D.Double()
                if (flip) { head.moveTo(1.0, 4.0); head.lineTo(6.0, 3.0); head.lineTo(4.0, 7.5) } else { head.moveTo(15.0, 4.0); head.lineTo(10.0, 3.0); head.lineTo(12.0, 7.5) }
                head.closePath()
                g.fill(head)
            }
            "close" -> { g.color = ink; g.lineWidth(2.0f); g.drawLine(4, 4, 12, 12); g.drawLine(12, 4, 4, 12) } // нейтральный крестик закрытия панели
            "copy" -> {
                g.color = Color.WHITE; g.fillRoundRect(2, 2, 8, 10, 2, 2); g.fillRoundRect(6, 5, 8, 10, 2, 2)
                g.color = ink; g.lineWidth(1.2f); g.drawRoundRect(2, 2, 8, 10, 2, 2); g.drawRoundRect(6, 5, 8, 10, 2, 2)
            }
            "clone" -> {
                // копия с плюсом: новая запись по образцу выбранной
                g.color = Color.WHITE; g.fillRoundRect(1, 1, 8, 10, 2, 2); g.fillRoundRect(5, 4, 8, 10, 2, 2)
                g.color = ink; g.lineWidth(1.2f); g.drawRoundRect(1, 1, 8, 10, 2, 2); g.drawRoundRect(5, 4, 8, 10, 2, 2)
                g.color = Color.WHITE; g.fillOval(8, 8, 8, 8)
                g.color = green; g.lineWidth(1.8f); g.drawLine(12, 9, 12, 15); g.drawLine(9, 12, 15, 12)
            }
            "open" -> { g.color = Color(0xE0A92B); g.fill(RoundRectangle2D.Double(1.0, 4.0, 14.0, 9.0, 2.0, 2.0)); g.color = yellow; g.fill(RoundRectangle2D.Double(1.0, 6.0, 14.0, 7.0, 2.0, 2.0)) }
            "save" -> {
                g.color = blue; g.fillRoundRect(2, 2, 12, 12, 2, 2)
                g.color = Color.WHITE; g.fillRect(4, 2, 8, 4); g.fillRect(5, 9, 6, 5)
            }
            "commit" -> { g.color = green; g.lineWidth(2.4f); g.drawLine(3, 8, 7, 12); g.drawLine(7, 12, 13, 4) }
            "run" -> {
                val play = Path2D.Double()
                play.moveTo(4.0, 2.5); play.lineTo(13.0, 8.0); play.lineTo(4.0, 13.5); play.closePath()
                g.color = green; g.fill(play)
            }
            "register-db" -> { database(true).paintIcon(null, g, 0, 0); badge(g, green) { g.drawLine(9, 12, 15, 12); g.drawLine(12, 9, 12, 15) } }
            "create-db" -> { database(true).paintIcon(null, g, 0, 0); badge(g, orange) { g.drawLine(9, 9, 15, 15); g.drawLine(15, 9, 9, 15); g.drawLine(12, 8, 12, 16); g.drawLine(8, 12, 16, 12) } }
            "open-db" -> database(true).paintIcon(null, g, 0, 0)
            "connect" -> { database(true).paintIcon(null, g, 0, 0); badge(g, green) { g.drawLine(10, 9, 14, 12); g.drawLine(14, 12, 10, 15); g.drawLine(10, 9, 10, 15) } }
            "disconnect" -> { database(true).paintIcon(null, g, 0, 0); badge(g, red) { g.drawLine(9, 9, 15, 15); g.drawLine(15, 9, 9, 15) } }
            // звено цепи с галочкой: проверить связь с другой программой
            "check-link" -> {
                g.color = blue; g.lineWidth(1.6f)
                val straight = g.transform
                g.rotate(-Math.PI / 4, 7.0, 7.0); g.drawRoundRect(0, 5, 8, 5, 5, 5); g.drawRoundRect(6, 5, 8, 5, 5, 5)
                g.transform = straight
                g.color = green; g.lineWidth(2.2f)
                g.draw(Path2D.Double().apply { moveTo(9.0, 12.0); lineTo(11.0, 14.5); lineTo(15.0, 9.5) })
            }
            "new-folder" -> { folder(false).paintIcon(null, g, 0, 0); badge(g, green) { g.drawLine(9, 12, 15, 12); g.drawLine(12, 9, 12, 15) } }
            "run-apply" -> {
                // треугольник с чертой справа: выполнить и дочитать результат
                val play = Path2D.Double()
                play.moveTo(2.5, 2.5); play.lineTo(11.0, 8.0); play.lineTo(2.5, 13.5); play.closePath()
                g.color = green; g.fill(play); g.fillRect(12, 2, 2, 12)
            }
            "run-all" -> {
                // два треугольника: выполнить и прочитать все строки сразу
                for (x in doubleArrayOf(1.0, 7.5)) {
                    val play = Path2D.Double()
                    play.moveTo(x, 2.5); play.lineTo(x + 7.0, 8.0); play.lineTo(x, 13.5); play.closePath()
                    g.color = green; g.fill(play)
                }
            }
            "resume" -> {
                // черта и треугольник: продолжить с оператора, на котором была ошибка
                val play = Path2D.Double()
                play.moveTo(6.0, 2.5); play.lineTo(14.5, 8.0); play.lineTo(6.0, 13.5); play.closePath()
                g.color = orange; g.fill(play); g.fillRect(2, 2, 2, 12)
            }
            "goto" -> {
                // прицел: перейти к месту (ошибки) в тексте
                g.color = ink; g.lineWidth(1.6f); g.drawOval(3, 3, 10, 10)
                g.drawLine(8, 0, 8, 4); g.drawLine(8, 12, 8, 16); g.drawLine(0, 8, 4, 8); g.drawLine(12, 8, 16, 8)
                g.fillOval(7, 7, 2, 2)
            }
            "plan" -> {
                // дерево плана: корень и два листа
                g.color = blue; g.fillRoundRect(5, 1, 6, 4, 1, 1); g.fillRoundRect(1, 11, 5, 4, 1, 1); g.fillRoundRect(10, 11, 5, 4, 1, 1)
                g.color = ink; g.lineWidth(1.2f); g.drawLine(8, 5, 8, 8); g.drawLine(3, 8, 13, 8); g.drawLine(3, 8, 3, 11); g.drawLine(13, 8, 13, 11)
            }
            "lazy" -> {
                // Маленькая таблица: параметры и переменные правятся по строкам.
                g.color = Color.WHITE; g.fillRoundRect(1, 2, 14, 12, 2, 2)
                g.color = blue; g.fillRect(1, 2, 14, 4)
                g.color = ink; g.lineWidth(1f); g.drawRoundRect(1, 2, 14, 12, 2, 2)
                g.drawLine(1, 10, 15, 10); g.drawLine(6, 6, 6, 14)
            }
            "info" -> {
                g.color = blue; g.fill(java.awt.geom.Ellipse2D.Double(1.0, 1.0, 14.0, 14.0))
                text(g, "i", Color.WHITE, Font.BOLD, 12f, 6, 12)
            }
            "outline" -> {
                // Дерево: корень и две ветви
                g.color = ink; g.lineWidth(1.4f)
                g.drawLine(3, 3, 3, 13); g.drawLine(3, 6, 8, 6); g.drawLine(3, 12, 8, 12)
                g.color = blue; g.fillRect(8, 4, 6, 4); g.fillRect(8, 10, 6, 4)
            }
            "depends" -> {
                // узел и две ветви к вызываемым: зависимости (процедуры и функции, которые использует объект)
                g.color = ink; g.lineWidth(1.4f)
                g.drawLine(8, 5, 4, 11); g.drawLine(8, 5, 12, 11)
                g.color = orange; g.fillRoundRect(5, 1, 6, 5, 2, 2)
                g.color = blue; g.fillRoundRect(1, 10, 6, 5, 2, 2); g.fillRoundRect(9, 10, 6, 5, 2, 2)
            }
            "block" -> {
                // EXECUTE BLOCK: фигурные скобки блока на светлой плашке
                g.color = Color.WHITE; g.fillRoundRect(1, 2, 14, 12, 3, 3)
                g.color = ink; g.lineWidth(1f); g.drawRoundRect(1, 2, 14, 12, 3, 3)
                centeredText(g, "{ }", orange, Font.BOLD, 8.5f, Font.MONOSPACED)
            }
            "view-objects" -> {
                // дерево: корень и два вложенных пункта
                g.color = ink; g.lineWidth(1.4f)
                g.drawLine(3, 3, 13, 3); g.drawLine(5, 3, 5, 12); g.drawLine(5, 7, 8, 7); g.drawLine(5, 12, 8, 12); g.drawLine(8, 7, 13, 7); g.drawLine(8, 12, 13, 12)
            }
            "view-tabs" -> {
                // окно с двумя вкладками
                g.color = Color.WHITE; g.fillRoundRect(2, 3, 12, 10, 2, 2)
                g.color = ink; g.lineWidth(1.2f); g.drawRoundRect(2, 3, 12, 10, 2, 2); g.drawLine(2, 7, 14, 7)
                g.color = blue; g.fillRect(3, 4, 4, 3)
            }
            "activate", "deactivate" -> {
                // молния триггера: оранжевая включена, серая с красной чертой выключена
                val bolt = Path2D.Double()
                bolt.moveTo(9.5, 1.5); bolt.lineTo(3.5, 9.0); bolt.lineTo(7.5, 9.0); bolt.lineTo(6.0, 14.5); bolt.lineTo(12.5, 6.5); bolt.lineTo(8.5, 6.5); bolt.closePath()
                g.color = if (name == "activate") orange else Color(0xB5BAC2); g.fill(bolt)
                if (name == "deactivate") { g.color = red; g.lineWidth(1.8f); g.drawLine(2, 14, 14, 2) }
            }
            "ok" -> { g.color = green; g.lineWidth(2.4f); g.drawLine(3, 8, 6, 12); g.drawLine(6, 12, 13, 4) }
            "fail" -> {
                // красный кружок с восклицательным знаком: операция закончилась ошибкой
                g.color = red; g.fill(Ellipse2D.Double(2.0, 2.0, 12.0, 12.0))
                g.color = Color.WHITE; g.lineWidth(1.8f); g.drawLine(8, 5, 8, 9); g.fill(Ellipse2D.Double(7.0, 10.3, 2.0, 2.0))
            }
            "terminal" -> {
                g.color = ink; g.lineWidth(1.4f); g.drawRoundRect(1, 2, 13, 11, 3, 3)
                g.lineWidth(1.6f); g.drawLine(4, 6, 7, 8); g.drawLine(7, 8, 4, 10); g.drawLine(8, 10, 11, 10)
            }
            "connections" -> {
                // три цветные строки, как значки разделов окна «Подключения»: базы (синий), серверы SSH (тёмно-синий), туннели (зелёный);
                // между базами и серверами тонкий разделитель: это разные блоки
                fun row(y: Double, c: Color) {
                    g.color = c; g.fill(RoundRectangle2D.Double(1.0, y, 14.0, 3.4, 1.8, 1.8))
                    g.color = Color(255, 255, 255, 215); g.fill(Ellipse2D.Double(3.0, y + 1.05, 1.3, 1.3))
                }
                row(0.8, Color(0x3B7DD8))
                g.color = Color(0xB5BAC2); g.fill(java.awt.geom.Rectangle2D.Double(1.0, 5.5, 14.0, 1.0))
                row(7.7, Color(0x1F5FA8))
                row(11.8, Color(0x2E7D6B))
            }
            "plug" -> {
                // штекер контуром, тонкими линиями того же серого, что крестик закрытия базы в верхней строке
                g.color = Color(0x6B7078); g.lineWidth(1.5f)
                g.drawLine(6, 1, 6, 4); g.drawLine(10, 1, 10, 4)
                g.drawRoundRect(4, 4, 8, 6, 3, 3); g.drawLine(8, 10, 8, 15)
            }
            "server" -> {
                g.color = ink; g.lineWidth(1.3f); g.drawRoundRect(2, 2, 12, 5, 2, 2); g.drawRoundRect(2, 9, 12, 5, 2, 2)
                g.fillOval(4, 4, 2, 2); g.fillOval(4, 11, 2, 2)
            }
            "computer" -> {
                g.color = ink; g.lineWidth(1.3f); g.drawRoundRect(1, 2, 14, 9, 2, 2); g.drawLine(8, 11, 8, 13); g.drawLine(4, 14, 12, 14)
            }
            "files" -> {
                g.color = ink; g.lineWidth(1.3f); g.drawRoundRect(1, 3, 6, 10, 2, 2); g.drawRoundRect(9, 3, 6, 10, 2, 2)
                g.lineWidth(1.4f); g.drawLine(3, 6, 5, 6); g.drawLine(3, 9, 5, 9); g.drawLine(11, 6, 13, 6); g.drawLine(11, 9, 13, 9)
            }
            "stop" -> { g.color = red; g.fillRoundRect(3, 3, 10, 10, 2, 2) }
            "abort" -> {
                // красный знак «запрещено» (кольцо с чертой) без заливки: прервать выполняющийся запрос
                g.color = red; g.lineWidth(1.8f); g.draw(Ellipse2D.Double(2.5, 2.5, 11.0, 11.0)); g.drawLine(5, 11, 11, 5)
            }
            "sql", "script" -> {
                // лист с загнутым углом: SQL-запрос с надписью SQL, скрипт со строками текста и стрелкой запуска
                val page = Path2D.Double()
                page.moveTo(3.0, 1.0); page.lineTo(10.0, 1.0); page.lineTo(13.0, 4.0); page.lineTo(13.0, 15.0); page.lineTo(3.0, 15.0); page.closePath()
                g.color = Color.WHITE; g.fill(page)
                g.color = ink; g.lineWidth(1f); g.draw(page); g.drawLine(10, 1, 10, 4); g.drawLine(10, 4, 13, 4)
                if (name == "sql") {
                    text(g, "SQL", blue, Font.BOLD, 5.6f, 4, 11)
                } else {
                    g.color = gray; g.lineWidth(1f); g.drawLine(5, 6, 11, 6); g.drawLine(5, 8, 9, 8)
                    val play = Path2D.Double()
                    play.moveTo(6.0, 9.5); play.lineTo(11.0, 12.0); play.lineTo(6.0, 14.5); play.closePath()
                    g.color = green; g.fill(play)
                }
            }
            "debug" -> {
                // жук
                g.color = Color(0x2E7D32); g.fill(java.awt.geom.Ellipse2D.Double(4.5, 5.0, 7.0, 9.0)); g.fillOval(5, 1, 6, 5)
                g.color = ink; g.lineWidth(1.2f)
                g.drawLine(4, 7, 1, 5); g.drawLine(4, 10, 1, 10); g.drawLine(4, 13, 2, 15)
                g.drawLine(12, 7, 15, 5); g.drawLine(12, 10, 15, 10); g.drawLine(12, 13, 14, 15)
                g.drawLine(6, 2, 4, 0); g.drawLine(10, 2, 12, 0)
                g.color = Color.WHITE; g.drawLine(8, 6, 8, 13)
            }
            "step-into" -> {
                // стрелка вниз на точку: войти внутрь
                g.color = blue; g.lineWidth(2f); g.drawLine(8, 1, 8, 8); g.drawLine(4, 5, 8, 9); g.drawLine(12, 5, 8, 9)
                g.fill(java.awt.geom.Ellipse2D.Double(5.5, 11.0, 5.0, 5.0))
            }
            "step-over" -> {
                // дуга над точкой со стрелкой: пройти мимо
                val arc = Path2D.Double()
                arc.moveTo(2.5, 11.0); arc.curveTo(2.5, 2.0, 13.5, 2.0, 13.5, 9.0)
                g.color = blue; g.lineWidth(2f); g.draw(arc); g.drawLine(10, 7, 14, 11); g.drawLine(17, 7, 14, 11)
                g.fill(java.awt.geom.Ellipse2D.Double(1.0, 11.0, 4.0, 4.0))
            }
            "mouse" -> {
                // мышь с тремя кнопками, средняя (колёсико) выделена
                val body = RoundRectangle2D.Double(3.0, 1.0, 10.0, 14.0, 7.0, 7.0)
                g.color = Color(0xF1F3F6); g.fill(body)
                g.color = blue; g.fill(java.awt.geom.Rectangle2D.Double(6.0, 1.5, 4.0, 5.5))
                g.color = ink; g.lineWidth(1.2f); g.draw(body)
                g.lineWidth(1f); g.drawLine(3, 7, 13, 7); g.drawLine(6, 1, 6, 7); g.drawLine(10, 1, 10, 7)
            }
            "skip" -> {
                // оранжевая стенка (оператор), синяя дуга перепрыгивает её и приземляется справа: пропустить
                g.color = orange; g.lineWidth(2.4f); g.drawLine(7, 9, 7, 15)
                val arc = Path2D.Double()
                arc.moveTo(1.5, 14.0); arc.curveTo(1.5, 1.0, 12.5, 1.0, 12.5, 10.5)
                g.color = blue; g.lineWidth(2f); g.draw(arc); g.drawLine(9, 8, 12, 12); g.drawLine(16, 8, 12, 12)
            }
            "to-cursor" -> {
                // стрелка к текстовому курсору: выполнить до курсора
                g.color = blue; g.lineWidth(2f); g.drawLine(1, 8, 9, 8); g.drawLine(6, 4, 10, 8); g.drawLine(6, 12, 10, 8)
                g.color = ink; g.lineWidth(1.6f); g.drawLine(13, 3, 13, 13); g.drawLine(11, 3, 15, 3); g.drawLine(11, 13, 15, 13)
            }
            "help", "help-note" -> {
                // синий вопрос: справка; оранжевый: на что обратить внимание (особенности поведения режима)
                g.color = if (name == "help-note") orange else blue; g.fill(java.awt.geom.Ellipse2D.Double(1.0, 1.0, 14.0, 14.0))
                text(g, "?", Color.WHITE, Font.BOLD, 12f, 5, 12)
            }
            "comment", "uncomment" -> {
                text(g, "//", orange, Font.BOLD, 13f, 1, 11)
                if (name == "uncomment") { g.color = red; g.lineWidth(1.8f); g.drawLine(2, 14, 14, 3) }
                else { g.color = ink; g.lineWidth(1.2f); g.drawLine(2, 14, 14, 14) }
            }
            "format", "format-menu" -> {
                g.color = blue; g.lineWidth(1.8f)
                g.drawLine(2, 3, 14, 3); g.drawLine(5, 6, 14, 6); g.drawLine(5, 9, 11, 9); g.drawLine(2, 12, 11, 12)
                if (name == "format-menu") {
                    val arrow = Path2D.Double()
                    arrow.moveTo(11.0, 12.5); arrow.lineTo(15.0, 12.5); arrow.lineTo(13.0, 15.5); arrow.closePath()
                    g.color = ink; g.fill(arrow)
                }
            }
            "download" -> {
                // стрелка вниз в лоток
                val arrow = Path2D.Double()
                arrow.moveTo(6.3, 1.5); arrow.lineTo(9.7, 1.5); arrow.lineTo(9.7, 6.0); arrow.lineTo(12.5, 6.0); arrow.lineTo(8.0, 11.0); arrow.lineTo(3.5, 6.0); arrow.lineTo(6.3, 6.0); arrow.closePath()
                g.color = blue; g.fill(arrow)
                g.color = ink; g.lineWidth(1.6f); g.drawLine(2, 11, 2, 14); g.drawLine(2, 14, 14, 14); g.drawLine(14, 14, 14, 11)
            }
            "export" -> {
                g.color = Color.WHITE; g.fillRoundRect(1, 2, 10, 10, 2, 2)
                g.color = ink; g.lineWidth(1f); g.drawRoundRect(1, 2, 10, 10, 2, 2); g.drawLine(1, 6, 11, 6); g.drawLine(5, 2, 5, 12)
                val arrow = Path2D.Double()
                arrow.moveTo(9.0, 11.0); arrow.lineTo(13.0, 11.0); arrow.lineTo(13.0, 9.0); arrow.lineTo(16.0, 12.5); arrow.lineTo(13.0, 16.0); arrow.lineTo(13.0, 14.0); arrow.lineTo(9.0, 14.0); arrow.closePath()
                g.color = green; g.fill(arrow)
            }
            "import-ibe" -> {
                g.color = Color.WHITE; g.fillRoundRect(1, 6, 10, 9, 2, 2)
                g.color = ink; g.lineWidth(1f); g.drawRoundRect(1, 6, 10, 9, 2, 2); g.drawLine(1, 9, 11, 9); g.drawLine(5, 6, 5, 15)
                val arrow = Path2D.Double()
                arrow.moveTo(11.0, 0.5); arrow.lineTo(14.0, 0.5); arrow.lineTo(14.0, 5.0); arrow.lineTo(16.0, 5.0); arrow.lineTo(12.5, 9.0); arrow.lineTo(9.0, 5.0); arrow.lineTo(11.0, 5.0); arrow.closePath()
                g.color = green; g.fill(arrow)
            }
            "settings" -> {
                // шестерёнка: кольцо с восемью зубьями и отверстием
                val gear = java.awt.geom.Area(Ellipse2D.Double(3.5, 3.5, 9.0, 9.0))
                for (k in 0 until 4) {
                    val tooth = java.awt.geom.Area(java.awt.geom.Rectangle2D.Double(6.6, 0.8, 2.8, 14.4))
                    tooth.transform(AffineTransform.getRotateInstance(Math.PI / 4 * k, 8.0, 8.0))
                    gear.add(tooth)
                }
                gear.subtract(java.awt.geom.Area(Ellipse2D.Double(5.9, 5.9, 4.2, 4.2)))
                g.color = ink; g.fill(gear)
            }
            "grant" -> {
                g.color = Color(0xE0A92B); g.lineWidth(2f)
                g.drawOval(1, 3, 7, 7)
                g.lineWidth(2.2f); g.drawLine(7, 8, 14, 14); g.drawLine(11, 12, 13, 10); g.drawLine(13, 14, 15, 12)
            }
            "expand-all", "collapse-all" -> {
                // три строки списка с треугольником: вниз (развёрнуто) или вправо (свёрнуто)
                val open = name == "expand-all"
                for (y in intArrayOf(3, 8, 13)) {
                    g.color = ink
                    val tri = Path2D.Double()
                    if (open) { tri.moveTo(1.0, y - 2.0); tri.lineTo(6.0, y - 2.0); tri.lineTo(3.5, y + 1.0) } else { tri.moveTo(2.0, y - 2.5); tri.lineTo(5.0, y.toDouble()); tri.lineTo(2.0, y + 2.5) }
                    tri.closePath(); g.fill(tri)
                    g.color = blue; g.lineWidth(1.6f); g.drawLine(8, y, 15, y)
                }
            }
            "build", "compile" -> {
                // молоток: компиляция (отличается от зелёной галочки «Коммит»)
                g.color = Color(0x8D6E63); g.lineWidth(2.6f); g.drawLine(3, 14, 10, 7)
                val saved = g.transform
                g.rotate(Math.toRadians(45.0), 10.0, 6.0)
                g.color = Color(0x546E7A); g.fillRoundRect(4, 3, 12, 6, 2, 2)
                g.color = Color(0x90A4AE); g.fillRect(5, 4, 4, 2)
                g.transform = saved
            }
            "calendar" -> {
                g.color = Color.WHITE; g.fillRoundRect(2, 3, 12, 11, 2, 2)
                g.color = blue; g.fillRect(2, 3, 12, 3)
                g.color = ink; g.lineWidth(1f); g.drawRoundRect(2, 3, 12, 11, 2, 2)
                g.drawLine(5, 1, 5, 4); g.drawLine(11, 1, 11, 4)
                g.color = gray; g.fillRect(4, 8, 2, 2); g.fillRect(7, 8, 2, 2); g.fillRect(10, 8, 2, 2); g.fillRect(4, 11, 2, 2); g.fillRect(7, 11, 2, 2)
            }
            "fetch-more" -> {
                g.color = blue; g.lineWidth(2.2f); g.drawLine(4, 4, 8, 8); g.drawLine(8, 8, 12, 4)
                g.color = ink; g.lineWidth(1.8f); g.drawLine(3, 12, 13, 12)
            }
            "fetch-all" -> {
                g.color = blue; g.lineWidth(2.2f)
                g.drawLine(4, 2, 8, 6); g.drawLine(8, 6, 12, 2)
                g.drawLine(4, 7, 8, 11); g.drawLine(8, 11, 12, 7)
                g.color = ink; g.lineWidth(1.8f); g.drawLine(3, 14, 13, 14)
            }
            "sigma" -> text(g, "Σ", ink, Font.BOLD, 14f, 3, 13)
            "group" -> {
                g.color = blue; g.fillRoundRect(2, 2, 12, 3, 1, 1)
                g.color = gray; g.fillRect(5, 7, 9, 2); g.fillRect(5, 11, 9, 2)
                g.color = ink; g.lineWidth(1f); g.drawLine(3, 6, 3, 12); g.drawLine(3, 8, 4, 8); g.drawLine(3, 12, 4, 12)
            }
            else -> {}
        }
    }

    fun key(): Icon = cached("key") { g ->
        g.color = Color(0xD99A00)
        g.fill(Ellipse2D.Double(1.5, 4.0, 7.0, 7.0))
        g.color = Color.WHITE
        g.fill(Ellipse2D.Double(3.5, 6.0, 3.0, 3.0))
        g.color = Color(0xD99A00)
        g.fillRect(8, 6, 7, 2)
        g.fillRect(12, 8, 2, 3)
    }

    fun link(): Icon = cached("link") { g ->
        g.color = blue
        g.lineWidth(2f)
        g.drawRoundRect(1, 5, 7, 6, 4, 4)
        g.drawRoundRect(7, 5, 7, 6, 4, 4)
    }

    /**
     * База данных: цилиндр с двумя поясами (по мотивам значка database из Lucide, но залитый, как остальные наши значки; от одиночного
     * цилиндра домена отличается поясами); у подключённой синий цвет и зелёный значок. Цвет базы [tint] (метка) красит сам значок.
     */
    fun database(connected: Boolean, tint: Color? = null): Icon = cached("db-" + (if (connected) "on" else "off") + (tint?.let { "-" + it.rgb } ?: "")) { g ->
        val body = tint ?: if (connected) blue else gray
        val edge = darker(body)
        // корпус: прямоугольник и нижний полуэллипс
        g.color = body
        g.fill(java.awt.geom.Rectangle2D.Double(2.0, 3.0, 12.0, 10.0))
        g.fill(Ellipse2D.Double(2.0, 10.5, 12.0, 5.0))
        // пояса: тонкие и полупрозрачные, чтобы цилиндр не превращался в стопку дисков
        g.color = Color(edge.red, edge.green, edge.blue, 140)
        g.lineWidth(1f)
        for (y in doubleArrayOf(6.9, 10.4)) g.draw(java.awt.geom.Arc2D.Double(2.0, y - 2.0, 12.0, 4.0, 180.0, 180.0, java.awt.geom.Arc2D.OPEN))
        // бока и крышка
        g.lineWidth(1f)
        g.drawLine(2, 3, 2, 13)
        g.drawLine(14, 3, 14, 13)
        g.color = body.brighter()
        g.fill(Ellipse2D.Double(2.0, 0.5, 12.0, 5.0))
        g.color = edge
        g.draw(Ellipse2D.Double(2.0, 0.5, 12.0, 5.0))
        if (connected) {
            g.color = Color.WHITE
            g.fill(Ellipse2D.Double(8.0, 8.0, 8.0, 8.0))
            g.color = green
            g.fill(Ellipse2D.Double(9.0, 9.0, 6.0, 6.0))
            g.color = Color.WHITE
            g.lineWidth(1.2f)
            g.drawLine(10, 12, 11, 13)
            g.drawLine(11, 13, 14, 10)
        }
    }

    fun of(kind: Kind): Icon = cached(kind.name) { g ->
        when (kind) {
            Kind.DOMAINS -> cylinder(g, green)
            Kind.TABLES -> table(g, blue)
            Kind.SYSTEM_TABLES -> table(g, red)
            Kind.VIEWS -> {
                g.color = teal
                g.fillRoundRect(5, 1, 6, 4, 1, 1)
                g.fillRoundRect(0, 11, 6, 4, 1, 1)
                g.fillRoundRect(10, 11, 6, 4, 1, 1)
                g.lineWidth(1.2f)
                g.drawLine(8, 5, 8, 8)
                g.drawLine(3, 8, 13, 8)
                g.drawLine(3, 8, 3, 11)
                g.drawLine(13, 8, 13, 11)
            }
            Kind.PROCEDURES -> {
                g.color = orange
                val cx = 8.0
                val tooth = RoundRectangle2D.Double(6.5, 0.5, 3.0, 15.0, 1.0, 1.0)
                for (a in 0 until 4) {
                    val t = AffineTransform.getRotateInstance(Math.toRadians(a * 45.0), cx, cx)
                    g.fill(t.createTransformedShape(tooth))
                }
                g.fill(Ellipse2D.Double(3.0, 3.0, 10.0, 10.0))
                g.color = Color.WHITE
                g.fill(Ellipse2D.Double(6.0, 6.0, 4.0, 4.0))
            }
            Kind.INTERNAL_FUNCTIONS -> centeredText(g, "fx", purple, Font.BOLD or Font.ITALIC, 14f, Font.SERIF)
            Kind.FUNCTIONS -> centeredText(g, "fx", gray, Font.BOLD or Font.ITALIC, 14f, Font.SERIF)
            Kind.PACKAGES -> {
                g.color = brown
                g.fillRect(1, 5, 14, 10)
                g.color = darker(brown)
                g.fillRect(0, 2, 16, 4)
                g.color = yellow
                g.fillRect(6, 5, 4, 10)
            }
            Kind.TRIGGERS -> {
                val p = Path2D.Double()
                p.moveTo(9.5, 0.5); p.lineTo(3.0, 9.0); p.lineTo(7.5, 9.0); p.lineTo(6.0, 15.5)
                p.lineTo(13.0, 6.5); p.lineTo(8.5, 6.5); p.closePath()
                g.color = yellow
                g.fill(p)
                g.color = orange
                g.lineWidth(1f)
                g.draw(p)
            }
            Kind.GENERATORS -> {
                g.color = purple
                g.fillRoundRect(0, 2, 16, 12, 4, 4)
                text(g, "123", Color.WHITE, Font.BOLD, 8.5f, 1, 11, Font.MONOSPACED)
            }
            Kind.EXCEPTIONS -> {
                g.color = red
                g.fill(Ellipse2D.Double(1.0, 1.0, 14.0, 14.0))
                g.color = Color.WHITE
                g.fillRoundRect(7, 4, 2, 5, 1, 1)
                g.fillOval(7, 10, 2, 2)
            }
            Kind.ROLES -> person(g, orange)
            Kind.USERS -> person(g, blue)
            Kind.INDEXES -> {
                g.color = green
                g.fillRoundRect(0, 1, 6, 4, 1, 1)
                g.fillRoundRect(9, 6, 7, 3, 1, 1)
                g.fillRoundRect(9, 12, 7, 3, 1, 1)
                g.lineWidth(1.2f)
                g.drawLine(3, 5, 3, 13)
                g.drawLine(3, 7, 9, 7)
                g.drawLine(3, 13, 9, 13)
            }
        }
    }
}
