package avianfire

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import org.fife.ui.rtextarea.SearchContext
import org.fife.ui.rtextarea.SearchEngine
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.KeyboardFocusManager
import java.awt.Window
import java.awt.event.KeyEvent
import java.lang.ref.WeakReference
import javax.swing.AbstractAction
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.WindowConstants

/**
 * Поиск и замена в текстовых редакторах кода. Диалог один на окно и работает с тем редактором, где последний раз был фокус.
 * Вызывается из меню «Правка», горячими клавишами и из контекстного меню редактора.
 */
object FindReplace {
    private var last: WeakReference<RSyntaxTextArea>? = null
    private var tracking = false
    private var dialog: FindDialog? = null
    private val context = SearchContext().apply { searchWrap = true; markAll = false }

    /** Подключает редактор: запоминается как цель поиска, в контекстное меню добавляются пункты поиска. */
    fun attach(editor: RSyntaxTextArea) {
        track()
        editor.addFocusListener(object : java.awt.event.FocusAdapter() {
            override fun focusGained(e: java.awt.event.FocusEvent) { last = WeakReference(editor) }
        })
        // F3 и Shift+F3 работают в редакторе всегда, независимо от переназначенных клавиш меню.
        for ((stroke, forward) in listOf(KeyStroke.getKeyStroke(KeyEvent.VK_F3, 0) to true, KeyStroke.getKeyStroke(KeyEvent.VK_F3, java.awt.event.InputEvent.SHIFT_DOWN_MASK) to false)) {
            val name = "avianfire.findNext.$forward"
            editor.inputMap.put(stroke, name)
            editor.actionMap.put(name, object : AbstractAction() {
                override fun actionPerformed(e: java.awt.event.ActionEvent) { last = WeakReference(editor); findNext(forward) }
            })
        }
        val popup: JPopupMenu = editor.popupMenu ?: return
        popup.addSeparator()
        popup.add(Ui.item(t("find.find"), HotkeyAction.FIND) { last = WeakReference(editor); show(replace = false) })
        popup.add(Ui.item(t("find.next"), HotkeyAction.FIND_NEXT) { last = WeakReference(editor); findNext(true) })
        popup.add(Ui.item(t("find.replace"), HotkeyAction.REPLACE) { last = WeakReference(editor); show(replace = true) })
        popup.add(Ui.item(t("goto.menu"), HotkeyAction.GOTO_LINE) { last = WeakReference(editor); goToLine() })
    }

    private fun track() {
        if (tracking) return
        tracking = true
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addPropertyChangeListener("permanentFocusOwner") { e ->
            (e.newValue as? RSyntaxTextArea)?.let { last = WeakReference(it) }
        }
    }

    private fun target(): RSyntaxTextArea? = last?.get()?.takeIf { it.isShowing }

    fun show(replace: Boolean) {
        val editor = target() ?: return
        val owner = SwingUtilities.getWindowAncestor(editor)
        var d = dialog
        if (d == null || d.owner !== owner) {
            d?.dispose()
            d = FindDialog(owner)
            dialog = d
        }
        d.open(editor, replace)
    }

    /** «Перейти к строке…»: спрашивает номер (с единицы) и ставит курсор в начало строки, раскрывая свёрнутый блок, если строка скрыта. */
    fun goToLine() {
        val editor = target() ?: return
        val total = editor.lineCount
        val owner = SwingUtilities.getWindowAncestor(editor)
        val answer = javax.swing.JOptionPane.showInputDialog(owner, t("goto.prompt", total), t("goto.title"), javax.swing.JOptionPane.QUESTION_MESSAGE, null, null, (editor.caretLineNumber + 1).toString()) as? String
        val number = answer?.trim()?.toIntOrNull() ?: return
        val offset = editor.getLineStartOffset(number.coerceIn(1, total) - 1)
        if (editor.isCodeFoldingEnabled) editor.foldManager.ensureOffsetNotInClosedFold(offset)
        editor.caretPosition = offset
        editor.requestFocusInWindow()
    }

    fun findNext(forward: Boolean) {
        val editor = target() ?: return
        if (context.searchFor.isNullOrEmpty()) { show(replace = false); return }
        context.searchForward = forward
        run(editor)
    }

    private fun run(editor: RSyntaxTextArea): Boolean = try {
        SearchEngine.find(editor, context).wasFound()
    } catch (e: Exception) {
        false
    }

    private class FindDialog(owner: Window?) : JDialog(owner, t("find.title"), ModalityType.MODELESS) {
        private val findBox = JComboBox<String>().apply { isEditable = true }
        private val replaceBox = JComboBox<String>().apply { isEditable = true }
        private val matchCase = JCheckBox(t("find.matchCase"))
        private val wholeWord = JCheckBox(t("find.wholeWord"))
        private val regex = JCheckBox(t("find.regex"))
        private val status = JLabel(" ")
        private val replaceLabel = JLabel(t("find.replaceWith"))
        private val replaceButton = JButton(t("find.replaceOne"))
        private val replaceAllButton = JButton(t("find.replaceAll"))
        private var editor: RSyntaxTextArea? = null

        private fun field(box: JComboBox<String>) = box.editor.item?.toString().orEmpty()

        init {
            defaultCloseOperation = WindowConstants.HIDE_ON_CLOSE
            val form = JPanel(GridBagLayout()).apply { border = BorderFactory.createEmptyBorder(10, 10, 4, 10) }
            fun put(c: java.awt.Component, x: Int, y: Int, w: Int = 1, weight: Double = 0.0) =
                form.add(c, GridBagConstraints().apply {
                    gridx = x; gridy = y; gridwidth = w; weightx = weight; fill = GridBagConstraints.HORIZONTAL
                    anchor = GridBagConstraints.WEST; insets = Insets(3, 3, 3, 3)
                })
            put(JLabel(t("find.what")), 0, 0); put(findBox, 1, 0, 2, 1.0)
            put(replaceLabel, 0, 1); put(replaceBox, 1, 1, 2, 1.0)
            put(matchCase, 1, 2); put(wholeWord, 2, 2)
            put(regex, 1, 3)
            put(status, 0, 4, 3)

            val next = JButton(t("find.next")).apply { addActionListener { find(true) } }
            val prev = JButton(t("find.prev")).apply { addActionListener { find(false) } }
            replaceButton.addActionListener { replaceOne() }
            replaceAllButton.addActionListener { replaceAll() }
            val close = JButton(t("common.close")).apply { addActionListener { isVisible = false } }
            val buttons = JPanel(FlowLayout(FlowLayout.RIGHT)).apply { add(next); add(prev); add(replaceButton); add(replaceAllButton); add(close) }
            contentPane.layout = BorderLayout()
            contentPane.add(form, BorderLayout.CENTER)
            contentPane.add(buttons, BorderLayout.SOUTH)
            rootPane.defaultButton = next

            rootPane.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "close")
            rootPane.actionMap.put("close", object : AbstractAction() { override fun actionPerformed(e: java.awt.event.ActionEvent) { isVisible = false } })
            rootPane.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(Hotkeys.stroke(HotkeyAction.FIND_PREV), "prev")
            rootPane.actionMap.put("prev", object : AbstractAction() { override fun actionPerformed(e: java.awt.event.ActionEvent) = find(false) })
            pack()
            minimumSize = size
        }

        fun open(target: RSyntaxTextArea, replace: Boolean) {
            editor = target
            val selected = target.selectedText
            if (!selected.isNullOrEmpty() && !selected.contains('\n')) findBox.editor.item = selected
            else if (field(findBox).isEmpty()) findBox.editor.item = context.searchFor ?: ""
            val canReplace = replace && target.isEditable
            replaceLabel.isVisible = replace; replaceBox.isVisible = replace
            replaceButton.isVisible = replace; replaceAllButton.isVisible = replace
            replaceButton.isEnabled = canReplace; replaceAllButton.isEnabled = canReplace
            title = t(if (replace) "find.replaceTitle" else "find.title")
            status.text = if (replace && !target.isEditable) t("find.readOnly") else " "
            pack()
            if (!isVisible) setLocationRelativeTo(owner)
            isVisible = true
            findBox.editor.editorComponent.requestFocusInWindow()
            (findBox.editor.editorComponent as? javax.swing.text.JTextComponent)?.selectAll()
        }

        private fun remember(box: JComboBox<String>, value: String) {
            if (value.isEmpty()) return
            for (i in box.itemCount - 1 downTo 0) if (box.getItemAt(i) == value) box.removeItemAt(i)
            box.insertItemAt(value, 0)
            while (box.itemCount > 20) box.removeItemAt(box.itemCount - 1)
            box.editor.item = value
        }

        private fun prepare(forward: Boolean): RSyntaxTextArea? {
            val target = editor ?: return null
            val text = field(findBox)
            if (text.isEmpty()) return null
            remember(findBox, text)
            context.searchFor = text
            context.replaceWith = field(replaceBox)
            context.matchCase = matchCase.isSelected
            context.wholeWord = wholeWord.isSelected
            context.isRegularExpression = regex.isSelected
            context.searchForward = forward
            return target
        }

        private fun find(forward: Boolean) {
            val target = prepare(forward) ?: return
            try {
                status.text = if (SearchEngine.find(target, context).wasFound()) " " else t("find.notFound")
            } catch (e: Exception) {
                status.text = t("find.badPattern")
            }
        }

        private fun replaceOne() {
            val target = prepare(true) ?: return
            try {
                status.text = if (SearchEngine.replace(target, context).wasFound()) " " else t("find.notFound")
            } catch (e: Exception) {
                status.text = t("find.badPattern")
            }
        }

        private fun replaceAll() {
            val target = prepare(true) ?: return
            try {
                val count = SearchEngine.replaceAll(target, context).count
                status.text = if (count > 0) t("find.replaced", count) else t("find.notFound")
            } catch (e: Exception) {
                status.text = t("find.badPattern")
            }
        }
    }
}
