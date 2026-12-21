package avianfire

import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.GridLayout
import java.nio.file.Files
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JColorChooser
import javax.swing.colorchooser.AbstractColorChooserPanel

/**
 * Выбор цвета с общим списком недавних: у стандартного `JColorChooser.showDialog` диалог каждый раз новый, поэтому «Recent» пуст,
 * а цвета со вкладок HSV и RGB он в недавние не заносит. Список хранится в `recent-colors.txt` папки настроек.
 */
object ColorPicker {
    private const val LIMIT = 9
    private val file = AppDirs.file("recent-colors.txt")

    private val recent: MutableList<Color> by lazy {
        runCatching { Files.readAllLines(file).mapNotNull { runCatching { Color.decode(it.trim()) }.getOrNull() } }.getOrDefault(emptyList()).take(LIMIT).toMutableList()
    }

    fun choose(owner: Component?, title: String, initial: Color?): Color? {
        val chooser = newChooser(initial)
        var chosen: Color? = null
        JColorChooser.createDialog(owner, title, true, chooser, { chosen = chooser.color }, null).isVisible = true
        chosen?.let(::remember)
        return chosen
    }

    internal fun newChooser(initial: Color?): JColorChooser {
        val chooser = JColorChooser(initial ?: Color.WHITE)
        chooser.chooserPanels = arrayOf<AbstractColorChooserPanel>(PalettePanel(recent.toList())) + chooser.chooserPanels.filter { it.javaClass.simpleName != "DefaultSwatchChooserPanel" }
        return chooser
    }

    private fun remember(c: Color) {
        recent.removeAll { it.rgb == c.rgb }
        recent.add(0, c)
        while (recent.size > LIMIT) recent.removeAt(recent.size - 1)
        runCatching { Files.write(file, recent.map { String.format("#%06X", it.rgb and 0xFFFFFF) }) }
    }

    /** Палитра с колонкой «Недавние» справа: заменяет стандартную панель «Swatches», у которой список недавних не заполнить снаружи. */
    private class PalettePanel(private val colors: List<Color>) : AbstractColorChooserPanel() {
        override fun getDisplayName() = t("color.palette")
        override fun getSmallDisplayIcon(): Icon? = null
        override fun getLargeDisplayIcon(): Icon? = null
        override fun updateChooser() {}

        private inner class Cell(private val color: Color?, size: Int = 24) : JComponent() {
            init {
                preferredSize = Dimension(size, size)
                if (color != null) {
                    toolTipText = String.format("#%06X", color.rgb and 0xFFFFFF)
                    cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
                    addMouseListener(object : java.awt.event.MouseAdapter() {
                        override fun mousePressed(e: java.awt.event.MouseEvent) { colorSelectionModel.selectedColor = color }
                    })
                }
            }

            override fun paintComponent(g: java.awt.Graphics) {
                if (color != null) { g.color = color; g.fillRect(0, 0, width, height) }
                g.color = Color(0, 0, 0, if (color != null) 70 else 40)
                g.drawRect(0, 0, width - 1, height - 1)
            }
        }

        override fun buildChooser() {
            val palette = JPanel(GridLayout(0, 12, 2, 2))
            // оттенки по строкам: от светлых к тёмным, первая строка серые
            palette.add(Cell(Color.WHITE))
            for (i in 1 until 12) { val v = 1f - i / 11f; palette.add(Cell(Color(v, v, v))) }
            val shades = listOf(0.25f to 1f, 0.5f to 1f, 0.75f to 1f, 1f to 1f, 1f to 0.8f, 1f to 0.6f, 1f to 0.4f)
            for ((sat, bri) in shades) for (h in 0 until 12) palette.add(Cell(Color.getHSBColor(h / 12f, sat, bri)))
            val recentGrid = JPanel(GridLayout(3, 3, 4, 4))
            for (i in 0 until LIMIT) recentGrid.add(Cell(colors.getOrNull(i), 40))
            val recent = JPanel(BorderLayout(0, 6)).apply {
                add(JLabel(t("color.recent")), BorderLayout.NORTH)
                add(recentGrid, BorderLayout.CENTER)
            }
            layout = FlowLayout(FlowLayout.CENTER, 24, 12)
            add(palette)
            add(JPanel(BorderLayout()).apply { add(recent, BorderLayout.NORTH) })
        }
    }
}
