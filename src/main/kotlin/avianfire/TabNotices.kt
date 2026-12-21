package avianfire

import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.HierarchyBoundsAdapter
import java.awt.event.HierarchyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.BorderFactory
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JLayeredPane
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.Timer

/** Вид уведомления вкладки: цвет и время, сколько оно остаётся на экране. */
enum class NoticeLevel { SUCCESS, WARNING, ERROR }

/** Где в области вкладки или окна показывается стопка уведомлений. */
enum class NoticePosition(val bottom: Boolean, val horizontal: Int) {
    TOP_LEFT(false, -1), TOP_CENTER(false, 0), TOP_RIGHT(false, 1),
    BOTTOM_LEFT(true, -1), BOTTOM_CENTER(true, 0), BOTTOM_RIGHT(true, 1),
}

/** Сколько уведомление остаётся на экране и как выглядит: берётся из настроек ([NoticeSettings]) в момент показа. */
object NoticeTimes {
    /** Одновременно видно не больше стольких; более старые убираются сразу. */
    const val MAX_VISIBLE = 3

    fun of(n: NoticeSettings, level: NoticeLevel, window: Boolean): Int = n.of(level).let { if (window) it.windowSeconds else it.seconds }.coerceIn(1, 120) * 1000
}

/**
 * Временные уведомления вкладки (вместо строки состояния окна): стопка цветных плашек сверху по центру вкладки, поверх содержимого.
 * Плашки лежат в слое окна над вкладкой, не в отдельном окне (окна на macOS мигают и забирают фокус).
 *
 * Правила (docs/SPEC.md, «Уведомления вместо строки состояния»):
 * - вкладка на виду: уведомление появляется и само гаснет; у действия, чей результат и так виден (запрос, запуск, ошибка в панели),
 *   [always] = false, и на виду оно не показывается;
 * - вкладка не на виду: уведомление откладывается и показывается стопкой, когда вкладку откроют (подсветку заголовка делает [RunActivity]);
 * - время показа считается с момента, когда плашку увидели; пока над стопкой мышь, она не гаснет; щелчок убирает плашку.
 */
class TabNotices(private val owner: JComponent, private val window: Boolean = false, private val topInset: () -> Int = { 0 }, private val settings: (() -> NoticeSettings)? = null) {
    private class Item(val level: NoticeLevel, val text: String)

    private inner class Chip(val item: Item) : JPanel(java.awt.BorderLayout()) {
        val timer = Timer(NoticeTimes.of(cfg(), item.level, window)) { dismiss(this) }.apply { isRepeats = false }

        init {
            isOpaque = false
            val style = cfg().of(item.level)
            val label = JLabel(item.text).apply {
                foreground = DefaultEditorColors.parse(style.textColor, "#FFFFFF")
                font = font.deriveFont(if (style.bold) java.awt.Font.BOLD else java.awt.Font.PLAIN, font.size2D + 1f)
                // слева место под значок статуса, снизу под тень
                border = BorderFactory.createEmptyBorder(8, 38, 8 + SHADOW, 16)
            }
            add(label, java.awt.BorderLayout.CENTER)
            toolTipText = item.text
            cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
            val mouse = object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) = SwingUtilities.invokeLater { updateHover() }
                override fun mouseExited(e: MouseEvent) = SwingUtilities.invokeLater { updateHover() }
                override fun mouseClicked(e: MouseEvent) = dismiss(this@Chip)
            }
            addMouseListener(mouse)
            label.addMouseListener(mouse)
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val h = height - SHADOW
                // тень: две полупрозрачные подложки со сдвигом вниз
                g2.color = Color(0, 0, 0, 28)
                g2.fillRoundRect(1, 2, width - 2, h, 14, 14)
                g2.color = Color(0, 0, 0, 40)
                g2.fillRoundRect(1, 1, width - 2, h - 1, 14, 14)
                g2.color = DefaultEditorColors.parse(cfg().of(item.level).background, "#2E7D32")
                val fg = DefaultEditorColors.parse(cfg().of(item.level).textColor, "#FFFFFF")
                g2.fillRoundRect(0, 0, width - 1, h - 1, 14, 14)
                g2.color = fg
                g2.stroke = java.awt.BasicStroke(2.4f, java.awt.BasicStroke.CAP_ROUND, java.awt.BasicStroke.JOIN_ROUND)
                val cy = (h - 1) / 2
                val cx = 20
                when (item.level) {
                    NoticeLevel.SUCCESS -> { g2.drawLine(cx - 6, cy, cx - 2, cy + 4); g2.drawLine(cx - 2, cy + 4, cx + 6, cy - 5) }
                    NoticeLevel.ERROR -> { g2.drawLine(cx - 5, cy - 5, cx + 5, cy + 5); g2.drawLine(cx + 5, cy - 5, cx - 5, cy + 5) }
                    NoticeLevel.WARNING -> { g2.drawLine(cx, cy - 7, cx, cy + 1); g2.drawLine(cx, cy + 6, cx, cy + 6) }
                }
            } finally {
                g2.dispose()
            }
            super.paintComponent(g)
        }
    }

    /** Вид, время и место берутся из настроек; окно настроек подставляет несохранённые для кнопок «Тест». */
    private fun cfg(): NoticeSettings = settings?.invoke() ?: SettingsStore.current.notices

    private val pending = ArrayList<Item>()
    private val chips = ArrayList<Chip>()
    private var hovered = false
    private val stack = object : JPanel() {
        init {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
        }
    }

    init {
        owner.addHierarchyListener { e ->
            if (e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) SwingUtilities.invokeLater { if (owner.isShowing) shown() else hidden() }
        }
        owner.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) = place()
            override fun componentMoved(e: ComponentEvent) = place()
        })
        owner.addHierarchyBoundsListener(object : HierarchyBoundsAdapter() {
            override fun ancestorResized(e: HierarchyEvent) = place()
            override fun ancestorMoved(e: HierarchyEvent) = place()
        })
    }

    /** Есть откладывающиеся уведомления (вкладка не на виду). */
    val hasPending: Boolean get() = pending.isNotEmpty()

    /**
     * Уведомление о действии вкладки. [always]: показывать и на виду (результата не видно: компиляция, коммит, сохранение);
     * иначе только если вкладка была не на виду (результат виден сам: запрос, запуск, панель ошибки).
     */
    fun post(level: NoticeLevel, text: String, always: Boolean) {
        if (SwingUtilities.isEventDispatchThread()) add(level, text, always)
        else SwingUtilities.invokeLater { add(level, text, always) }
    }

    fun success(text: String, always: Boolean) = post(NoticeLevel.SUCCESS, text, always)
    fun warning(text: String, always: Boolean) = post(NoticeLevel.WARNING, text, always)
    fun error(text: String, always: Boolean) = post(NoticeLevel.ERROR, text, always)

    private fun add(level: NoticeLevel, text: String, always: Boolean) {
        val item = Item(level, text)
        if (owner.isShowing) {
            if (always) show(item)
        } else {
            pending += item
            if (pending.size > NoticeTimes.MAX_VISIBLE * 2) pending.removeAt(0)
        }
    }

    private fun shown() {
        val items = pending.toList()
        pending.clear()
        items.forEach(::show)
    }

    private fun hidden() {
        chips.toList().forEach { dismiss(it) }
    }

    private fun show(item: Item) {
        val root = SwingUtilities.getRootPane(owner) ?: return
        while (chips.size >= NoticeTimes.MAX_VISIBLE) dismiss(chips.first())
        val chip = Chip(item)
        chips += chip
        stack.add(chip)
        stack.add(javax.swing.Box.createVerticalStrut(4))
        // Слой задаётся до добавления: тогда слой окна знает, что в нём есть перекрытие, и перерисовка кнопки под плашкой её не затирает
        // (прежнее add и затем setLayer оставляло признак «перекрытий нет»: значок кнопки под мышью рисовался поверх плашки).
        // `add(stack, POPUP_LAYER)` из Kotlin не годится: выбирается перегрузка с номером позиции, а не со слоем.
        if (stack.parent == null) { root.layeredPane.setLayer(stack, JLayeredPane.POPUP_LAYER); root.layeredPane.add(stack) }
        if (!hovered) chip.timer.start()
        place()
    }

    private fun dismiss(chip: Chip) {
        chip.timer.stop()
        val i = stack.components.indexOf(chip)
        if (i >= 0) {
            stack.remove(i)
            if (i < stack.componentCount) stack.remove(i) // распорка под плашкой
        }
        chips.remove(chip)
        if (chips.isEmpty()) {
            hovered = false
            stack.parent?.let { p -> val b = stack.bounds; p.remove(stack); p.repaint(b.x, b.y, b.width, b.height) }
        } else { place(); SwingUtilities.invokeLater { updateHover() } }
    }

    /** Пока над стопкой мышь, плашки не гаснут; когда мышь ушла, у каждой время отсчитывается заново. */
    private fun updateHover() {
        val now = chips.any { it.getMousePosition(true) != null }
        if (now == hovered) return
        hovered = now
        if (now) chips.forEach { it.timer.stop() } else chips.forEach { it.timer.restart() }
    }

    /** Ставит стопку по центру верхней части вкладки (координаты слоя окна). */
    private fun place() {
        val layer = stack.parent ?: return
        val old = stack.bounds
        stack.revalidate()
        val width = stack.preferredSize.width.coerceAtMost((owner.width - 40).coerceAtLeast(120))
        stack.size = Dimension(width, stack.preferredSize.height)
        stack.doLayout()
        val origin = SwingUtilities.convertPoint(owner, 0, 0, layer)
        val pos = cfg().position(window)
        val height = stack.preferredSize.height
        val x = origin.x + when (pos.horizontal) { -1 -> SIDE; 1 -> owner.width - width - SIDE; else -> (owner.width - width) / 2 }
        val y = if (pos.bottom) origin.y + owner.height - height - TOP else origin.y + topInset() + TOP
        stack.setBounds(x, y, width, height)
        stack.validate()
        layer.repaint(old.x, old.y, old.width, old.height)
        val now = stack.bounds
        layer.repaint(now.x, now.y, now.width, now.height)
    }

    companion object {
        private const val TOP = 6
        private const val SIDE = 10

        /** Высота тени под плашкой, px. */
        private const val SHADOW = 3

    }
}
