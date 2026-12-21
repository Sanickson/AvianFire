package avianfire

import java.awt.CardLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Point
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.BorderFactory
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextField
import javax.swing.KeyStroke
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.UIManager

/**
 * Строка пути панели файлов: папки цепочкой «крошек», щелчок по любой переходит в неё сразу; щелчок по свободному месту
 * превращает строку в текстовое поле с полным путём (Enter переходит, Esc или уход фокуса возвращают крошки).
 */
class PathBar(private val source: FsSource, private val field: JTextField, private val go: (String) -> Unit) : JPanel(CardLayout()) {
    private val row = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.X_AXIS)
        isOpaque = false
        border = BorderFactory.createEmptyBorder(0, 4, 0, 4)
    }
    private val scroll = JScrollPane(row, ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER, ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER).apply {
        border = BorderFactory.createLineBorder(UIManager.getColor("Component.borderColor") ?: Color(0xC4C8CE))
        viewport.background = field.background
        viewport.isOpaque = true
    }
    private var current = ""

    init {
        add(scroll, "crumbs")
        add(field, "edit")
        val edit = object : MouseAdapter() { override fun mouseClicked(e: MouseEvent) = edit() }
        row.addMouseListener(edit)
        scroll.viewport.addMouseListener(edit)
        field.addActionListener { val text = field.text.trim(); showCrumbs(); if (text.isNotEmpty()) go(text) }
        field.registerKeyboardAction({ showCrumbs() }, KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), JComponent.WHEN_FOCUSED)
        field.addFocusListener(object : FocusAdapter() { override fun focusLost(e: FocusEvent) = showCrumbs() })
    }

    override fun getPreferredSize(): Dimension = Dimension(100, field.preferredSize.height)

    private fun edit() {
        field.text = current
        (layout as CardLayout).show(this, "edit")
        field.requestFocusInWindow()
        field.selectAll()
    }

    private fun showCrumbs() { (layout as CardLayout).show(this, "crumbs") }

    /** Показывает путь крошками от корня до текущей папки; длинный путь прокручивается к концу. */
    fun setPath(path: String) {
        current = path
        row.removeAll()
        if (path.isNotEmpty()) {
            val chain = ArrayList<String>()
            var p = path
            while (chain.size < 64) {
                chain.add(0, p)
                val up = source.parent(p)
                if (up == p || up.isEmpty()) break
                p = up
            }
            chain.forEachIndexed { i, p ->
                if (i > 0) row.add(JLabel("›").apply { foreground = Color.GRAY; border = BorderFactory.createEmptyBorder(0, 3, 0, 3) })
                val name = if (i == 0) p else p.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')
                row.add(JButton(name).apply {
                    putClientProperty("JButton.buttonType", "toolBarButton"); isFocusable = false
                    margin = java.awt.Insets(0, 4, 0, 4)
                    cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                    if (i == chain.lastIndex) font = font.deriveFont(java.awt.Font.BOLD)
                    toolTipText = p
                    addActionListener { go(p) }
                })
            }
            row.add(javax.swing.Box.createHorizontalGlue())
        }
        row.revalidate(); row.repaint()
        SwingUtilities.invokeLater {
            val vp = scroll.viewport
            vp.viewPosition = Point(maxOf(0, row.preferredSize.width - vp.width), 0)
        }
    }
}
