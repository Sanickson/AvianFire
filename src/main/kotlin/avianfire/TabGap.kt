package avianfire

import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTree
import javax.swing.border.Border
import javax.swing.text.JTextComponent

/**
 * Зазор между заголовками вкладок и их содержимым. Нужен, только когда сразу под заголовком лежит область другого цвета
 * (редактор, таблица, список): без зазора её рамка (у поля в фокусе синяя) сливается с линией под заголовками. Если сразу под
 * заголовком панель кнопок того же цвета, что и вкладка, зазор только лишний.
 */
object TabGap {
    const val SIZE = 4
    private val gap: Border = BorderFactory.createEmptyBorder(SIZE, 0, 0, 0)

    fun gapBorder(): Border = gap

    /** Лежит ли у верхнего края [c] область, цвет которой отличается от цвета вкладки. */
    fun needed(c: Component?): Boolean {
        if (c == null || !c.isVisible) return false
        return when {
            c is javax.swing.JToolBar || c is javax.swing.JTextField -> false // панель кнопок и однострочное поле: цвета вкладки
            c is JScrollPane || c is JTable || c is JTextComponent || c is JTree || c is JList<*> || c is JTabbedPane -> true
            c is JSplitPane -> needed(c.leftComponent) || needed(c.rightComponent)
            c is Container && c.layout is BorderLayout -> {
                val l = c.layout as BorderLayout
                val north = l.getLayoutComponent(c, BorderLayout.NORTH)?.takeIf { it.isVisible }
                if (north != null) needed(north)
                else listOf(BorderLayout.WEST, BorderLayout.CENTER, BorderLayout.EAST).any { needed(l.getLayoutComponent(c, it)) }
            }
            c is Container -> c.components.any { needed(it) }
            else -> false
        }
    }

    /**
     * Ставит или снимает зазор у содержимого вкладки [c] по тому, что лежит у его верха. Чужую границу (рамку, свои отступы) не
     * трогает: возвращает false, если поставить зазор не удалось.
     */
    /** Содержимое вкладки с зазором, если он нужен; своя граница у [c] (полоса прокрутки) не трогается, потому что зазор у обёртки. */
    fun wrap(c: JComponent): JComponent =
        if (!needed(c)) c else javax.swing.JPanel(BorderLayout()).apply { border = gap; add(c) }

    fun mark(c: JComponent): Boolean {
        if (c.border != null && c.border !== gap) return false
        c.border = if (needed(c)) gap else null
        return true
    }
}
