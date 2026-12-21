package avianfire

import java.awt.Dimension
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.DefaultListModel
import javax.swing.JList
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JTextField
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * Подсказка имён под однострочным полем при наборе: сначала имена, начинающиеся с введённого, затем содержащие его.
 * Стрелки выбирают, Enter или щелчок подставляют (Enter без выбранной строки работает как обычно), Esc закрывает.
 * Появляется только когда текст набирает пользователь (у поля фокус), а не когда его меняет программа.
 */
class NameSuggest(
    private val field: JTextField,
    private val names: () -> List<String>,
    /** Значок имени в списке (например, вид объекта базы); null: без значков. */
    private val iconOf: ((String) -> javax.swing.Icon?)? = null,
    private val onPick: (String) -> Unit = {},
) {
    private val model = DefaultListModel<String>()
    private val list = JList(model).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION; visibleRowCount = 8; isFocusable = false
        // у списка без фокуса FlatLaf рисует выбранную строку серой; здесь выбор всегда основного цвета, как в остальных списках
        cellRenderer = object : javax.swing.DefaultListCellRenderer() {
            override fun getListCellRendererComponent(l: JList<*>, value: Any?, index: Int, selected: Boolean, focus: Boolean): java.awt.Component {
                val c = super.getListCellRendererComponent(l, value, index, selected, false) as javax.swing.JLabel
                if (selected) {
                    c.background = javax.swing.UIManager.getColor("List.selectionBackground")
                    c.foreground = javax.swing.UIManager.getColor("List.selectionForeground")
                }
                c.icon = iconOf?.invoke(value as String)
                c.iconTextGap = 6
                return c
            }
        }
    }
    private val popup = JPopupMenu().apply {
        isFocusable = false
        add(JScrollPane(list).apply { border = null; horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER })
    }

    init {
        field.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = changed()
            override fun removeUpdate(e: DocumentEvent) = changed()
            override fun changedUpdate(e: DocumentEvent) = Unit
        })
        field.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (!popup.isVisible) return
                when (e.keyCode) {
                    KeyEvent.VK_DOWN -> { move(1); e.consume() }
                    KeyEvent.VK_UP -> { move(-1); e.consume() }
                    KeyEvent.VK_ESCAPE -> { popup.isVisible = false; e.consume() }
                    KeyEvent.VK_ENTER -> if (list.selectedIndex >= 0) { pick(list.selectedValue); e.consume() }
                }
            }
        })
        field.addFocusListener(object : java.awt.event.FocusAdapter() {
            override fun focusLost(e: java.awt.event.FocusEvent) { popup.isVisible = false }
        })
        list.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                val i = list.locationToIndex(e.point)
                if (i >= 0) pick(model.getElementAt(i))
            }
        })
    }

    private fun move(step: Int) {
        if (model.isEmpty) return
        val next = (list.selectedIndex + step).coerceIn(0, model.size() - 1)
        list.selectedIndex = next
        list.ensureIndexIsVisible(next)
    }

    private fun pick(name: String) {
        popup.isVisible = false
        field.text = name
        field.caretPosition = name.length
        onPick(name)
    }

    private fun changed() {
        if (!field.hasFocus()) return
        val text = field.text.trim().uppercase()
        // показ откладывается: во время изменения документа окно не строится
        SwingUtilities.invokeLater { refresh(text) }
    }

    private fun refresh(text: String) {
        if (!field.hasFocus() || field.text.trim().uppercase() != text) return
        if (text.isEmpty()) { popup.isVisible = false; return }
        val all = names()
        val found = (all.filter { it.uppercase().startsWith(text) }.sorted() + all.filter { val u = it.uppercase(); !u.startsWith(text) && u.contains(text) }.sorted())
            .filter { it.uppercase() != text }
            .take(MAX)
        model.clear()
        found.forEach { model.addElement(it) }
        if (found.isEmpty()) { popup.isVisible = false; return }
        list.visibleRowCount = found.size.coerceAtMost(8)
        popup.preferredSize = Dimension(field.width, list.preferredScrollableViewportSize.height + 4)
        list.selectedIndex = -1
        if (!popup.isVisible) popup.show(field, 0, field.height)
        else popup.pack()
        field.requestFocusInWindow()
    }

    private companion object { const val MAX = 40 }
}
