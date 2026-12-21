package avianfire

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import org.fife.ui.rtextarea.RTextScrollPane
import java.awt.Point
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JToolTip
import javax.swing.Popup
import javax.swing.PopupFactory
import javax.swing.SwingUtilities

/**
 * Подсказка у стрелки свёрнутого блока. Встроенная показывает и строку с `begin`, а `end` не показывает: получается открывающее слово
 * без закрывающего. Здесь только скрытые строки (между `begin` и `end`), с подсветкой кода, не больше [MAX_LINES].
 */
internal object FoldTooltip {
    private const val MAX_LINES = 25
    private const val MARK = "avianfire.foldTooltip"

    /** Заменяет встроенную подсказку индикатора сворачивания рядом с [area]; вызывается, когда редактор уже в окне. */
    fun install(area: RSyntaxTextArea) {
        val pane = SwingUtilities.getAncestorOfClass(RTextScrollPane::class.java, area) as? RTextScrollPane ?: return
        val indicator = pane.gutter.components.firstOrNull { it.javaClass.simpleName == "FoldIndicator" } as? JComponent ?: return
        if (indicator.getClientProperty(MARK) != null) return
        indicator.putClientProperty(MARK, true)
        javax.swing.ToolTipManager.sharedInstance().unregisterComponent(indicator)
        val handler = object : MouseAdapter() {
            var popup: Popup? = null
            var shownLine = -1

            fun hide() { popup?.hide(); popup = null; shownLine = -1 }

            override fun mouseMoved(e: MouseEvent) {
                val line = runCatching { area.getLineOfOffset(area.viewToModel2D(Point(0, e.y))) }.getOrDefault(-1)
                if (line == shownLine) return
                hide()
                val fold = area.foldManager.getFoldForLine(line)?.takeIf { it.isCollapsed } ?: return
                val html = html(area, fold.startLine + 1, minOf(fold.endLine, fold.startLine + MAX_LINES)) ?: return
                val tip = JToolTip().apply { tipText = html }
                val p = e.locationOnScreen
                popup = PopupFactory.getSharedInstance().getPopup(indicator, tip, p.x + 16, p.y + 8).also { it.show() }
                shownLine = line
            }

            override fun mouseExited(e: MouseEvent) = hide()
            override fun mousePressed(e: MouseEvent) = hide()
        }
        indicator.addMouseMotionListener(handler)
        indicator.addMouseListener(handler)
    }

    private fun html(area: RSyntaxTextArea, from: Int, to: Int): String? {
        if (from > to) return null
        val sb = StringBuilder("<html><nobr>")
        for (i in from..minOf(to, area.lineCount - 1)) {
            var t = area.getTokenListForLine(i)
            while (t != null && t.isPaintable) { t.appendHTMLRepresentation(sb, area, true, true); t = t.nextToken }
            sb.append("<br>")
        }
        return sb.toString()
    }
}
