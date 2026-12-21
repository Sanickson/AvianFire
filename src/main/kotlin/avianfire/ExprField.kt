package avianfire

import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Toolkit
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.KeyStroke

/**
 * Поле выражения замены («Станет»): [CodeEditor] с подсветкой синтаксиса Firebird и подсветкой парных скобок, а не однострочное поле, чтобы
 * выражение можно было писать в несколько строк (`case`, вложенные вызовы). Высота фиксированная ([VISIBLE_LINES] строки), длиннее текст прокручивается.
 * Enter переводит строку, а действие по умолчанию окна (подтвердить, построить скрипт) вызывает Cmd+Enter (Ctrl+Enter).
 */
class ExprField(initial: String, editable: Boolean, private val fill: java.awt.Color? = null, context: EditorContext? = null, onSubmit: () -> Unit) : JPanel(BorderLayout()) {
    val editor = CodeEditor(VISIBLE_LINES, 40, context, editable = editable, templates = false, completion = editable && context?.db != null).apply {
        text = initial
        discardAllEdits()
        // фон поля в цвет области «Станет» (зелёный); отступ текста штатным margin, а не рамкой: с рамкой каретка расходится с подсветкой текущей строки
        fill?.let { background = it }
        margin = java.awt.Insets(5, 8, 5, 8)
    }

    var text: String
        get() = editor.text
        set(value) { editor.text = value; editor.discardAllEdits() }

    init {
        isOpaque = false
        add(JScrollPane(editor).apply {
            // рамка прокрутки по умолчанию, как у других редакторов кода (серая, синяя при фокусе); при тексте длиннее поля прокрутка, а не рост окна
            if (fill != null) viewport.background = fill
            verticalScrollBarPolicy = JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED
            horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED
        }, BorderLayout.CENTER)
        val submit = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ENTER, Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx)
        editor.getInputMap(JComponent.WHEN_FOCUSED).put(submit, "exprSubmit")
        editor.actionMap.put("exprSubmit", object : javax.swing.AbstractAction() { override fun actionPerformed(e: java.awt.event.ActionEvent?) = onSubmit() })
        // каретка и подсветка текущей строки только у поля с фокусом: иначе в окне мигают два курсора (в соседнем поле ввода и в этом)
        fun showFocus(on: Boolean) { editor.caret.isVisible = on; editor.highlightCurrentLine = on; editor.repaint() }
        showFocus(false)
        editor.addFocusListener(object : java.awt.event.FocusAdapter() {
            override fun focusGained(e: java.awt.event.FocusEvent?) = showFocus(true)
            override fun focusLost(e: java.awt.event.FocusEvent?) = showFocus(false)
        })
    }

    override fun getPreferredSize(): Dimension {
        val base = super.getPreferredSize()
        return Dimension(base.width, VISIBLE_LINES * editor.lineHeight + editor.insets.top + editor.insets.bottom + 4)
    }

    override fun requestFocusInWindow(): Boolean = editor.requestFocusInWindow()

    companion object {
        /**
         * Кнопка-значок «i» справа от заголовка поля: по нажатию показывает, как пользоваться полем (многострочно, Cmd+Enter, автодополнение).
         * Отдельная кнопка вместо всплывающей подсказки у поля: та мешала подсказке автодополнения.
         */
        fun infoButton(): javax.swing.JButton = javax.swing.JButton(Icons.info(false)).apply {
            isFocusable = false; isBorderPainted = false; isContentAreaFilled = false
            margin = java.awt.Insets(0, 2, 0, 2); toolTipText = t("udf.params.expression.info")
            cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
            addActionListener {
                val popup = javax.swing.JPopupMenu()
                // JLabel с HTML: перенос по заданной ширине и размер по шрифту
                popup.add(javax.swing.JLabel("<html><body style='width: 380px'>" + t("udf.params.expression.tip", Hotkeys.display(HotkeyAction.COMPLETE)).replace("&", "&amp;").replace("<", "&lt;") + "</body></html>").apply {
                    border = javax.swing.BorderFactory.createEmptyBorder(8, 12, 10, 12)
                })
                popup.show(this, width - popup.preferredSize.width, height + 2)
            }
        }

        /** Высота поля фиксирована (в строках): текст длиннее прокручивается, окно не растёт. */
        const val VISIBLE_LINES = 4
    }
}
