package avianfire

import java.awt.AWTEvent
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import javax.swing.JToggleButton
import javax.swing.UIManager

/** Переключатель в виде «таблетки», как кнопки баз в верхней строке: выбранный белый со скруглением и рамкой, остальные серые, разделитель только между невыбранными. */
class PillToggle(text: String, selected: Boolean = false) : JToggleButton(text, selected) {
    init {
        isFocusable = false
        isContentAreaFilled = false
        isBorderPainted = false
        isRolloverEnabled = true
        enableEvents(AWTEvent.MOUSE_EVENT_MASK)
        val fm = getFontMetrics(font.deriveFont(Font.BOLD))
        preferredSize = Dimension(fm.stringWidth(text) + 36, 30)
    }

    private fun separatorVisible(): Boolean {
        if (isSelected || model.isRollover) return false
        val siblings = parent?.components ?: return false
        val next = siblings.getOrNull(siblings.indexOf(this) + 1) as? PillToggle ?: return false
        return !next.isSelected && !next.model.isRollover
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            val w = width
            val h = height
            val arc = 14
            if (isSelected) {
                g2.color = UIManager.getColor("Tree.background") ?: Color.WHITE
                g2.fillRoundRect(2, 2, w - 4, h - 4, arc, arc)
                g2.color = Color(0xC4C8CE)
                g2.drawRoundRect(2, 2, w - 5, h - 5, arc, arc)
                g2.color = Color(0xE3E5E9)
                g2.drawLine(arc / 2 + 2, 3, w - arc / 2 - 3, 3)
            } else if (model.isRollover) {
                g2.color = Color(0xE6E8EB)
                g2.fillRoundRect(2, 2, w - 4, h - 4, arc, arc)
            } else if (separatorVisible()) {
                g2.color = Color(0xCFD2D6)
                g2.drawLine(w - 1, 8, w - 1, h - 8)
            }
            g2.font = font.deriveFont(if (isSelected) Font.BOLD else Font.PLAIN)
            val fm = g2.fontMetrics
            g2.color = if (isSelected) UIManager.getColor("Label.foreground") ?: Color.BLACK else Color(0x6B7078)
            g2.drawString(text, (w - fm.stringWidth(text)) / 2, (h + fm.ascent - fm.descent) / 2)
        } finally {
            g2.dispose()
        }
    }
}
