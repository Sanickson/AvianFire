package avianfire

import java.awt.*
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.UIManager

/**
 * Плашка внизу левого меню окна «Подключения»: «Версия 1.1.11»; если на GitHub вышла новее, плашка выделяется цветом и показывает
 * «v1.1.11 → v1.1.12», щелчок открывает страницу выпуска в браузере ([UpdateCheck]).
 */
class UpdateBadge : JComponent() {
    private val refresh = { update() }
    private var hover = false

    init {
        isOpaque = true
        background = UIManager.getColor("List.background") ?: Color.WHITE
        javax.swing.ToolTipManager.sharedInstance().registerComponent(this)
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) { UpdateCheck.available?.let { UpdateCheck.open(it) } }
            override fun mouseEntered(e: MouseEvent) { hover = true; repaint() }
            override fun mouseExited(e: MouseEvent) { hover = false; repaint() }
        })
        update()
    }

    override fun addNotify() { super.addNotify(); UpdateCheck.onChange(refresh); update(); UpdateCheck.checkIfStale() }
    override fun removeNotify() { UpdateCheck.removeListener(refresh); super.removeNotify() }

    private fun update() {
        // без автоматической проверки плашка с версией не показывается (версия есть в окне «Приложение → Обновление…»)
        val show = SettingsStore.current.checkUpdates
        if (isVisible != show) { isVisible = show; parent?.revalidate() }
        val release = UpdateCheck.available
        cursor = if (release != null) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
        toolTipText = if (release != null) t("update.tip") else null
        revalidate(); repaint()
    }

    private fun lines(): List<String> {
        val release = UpdateCheck.available
        return if (release != null) listOf(t("update.arrow", UpdateCheck.label(AppVersion.VERSION), UpdateCheck.label(release.version))) else listOf(UpdateCheck.label(AppVersion.VERSION))
    }

    override fun getPreferredSize(): Dimension {
        val fm = getFontMetrics(font.deriveFont(font.size2D - 1f))
        return Dimension(fm.stringWidth(lines().maxByOrNull { it.length } ?: "") + 28, lines().size * (fm.height + 2) + 16 + (if (UpdateCheck.available != null) 6 else 0))
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.color = background; g2.fillRect(0, 0, width, height)
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            val f = font.deriveFont(font.size2D - 1f)
            g2.font = f
            val highlighted = UpdateCheck.available != null
            val fm = g2.fontMetrics
            if (highlighted) {
                // плашка с равными отступами сверху и снизу, текст по её центру
                val top = 10; val h = height - top - 4
                g2.color = if (hover) Color(0xFFE0B3) else Color(0xFFEBCC)
                g2.fillRoundRect(6, top, width - 12, h, 10, 10)
                g2.color = Color(0xE08A1E)
                g2.drawRoundRect(6, top, width - 13, h - 1, 10, 10)
                g2.color = Color(0x5A3300)
                val text = lines().first()
                g2.drawString(text, (width - fm.stringWidth(text)) / 2, top + (h - fm.height) / 2 + fm.ascent)
            } else {
                g2.color = UIManager.getColor("Label.disabledForeground") ?: Color.GRAY
                var y = (height - lines().size * (fm.height + 2)) / 2 + fm.ascent + 3
                for (line in lines()) { g2.drawString(line, 16, y); y += fm.height + 2 }
            }
        } finally { g2.dispose() }
    }
}
