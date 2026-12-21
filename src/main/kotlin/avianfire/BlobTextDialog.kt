package avianfire

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import org.fife.ui.rsyntaxtextarea.SyntaxConstants
import org.fife.ui.rtextarea.RTextScrollPane
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dialog
import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/** Что выбрано в редакторе BLOB: новый текст или значение NULL. */
sealed interface BlobEdit {
    class Text(val value: String) : BlobEdit
    object Null : BlobEdit
}

/**
 * Редактор текстового BLOB (SUB_TYPE TEXT): весь текст в окне с номерами строк, размером и подсветкой на выбор
 * (нет, XML, JSON, SQL, HTML; по умолчанию определяется по началу текста). Пустой текст при сохранении это NULL.
 */
object BlobTextDialog {
    private class Highlight(val title: String, val style: String?)

    private val highlights = listOf(
        Highlight(t("blob.hl.none"), SyntaxConstants.SYNTAX_STYLE_NONE),
        Highlight("XML", SyntaxConstants.SYNTAX_STYLE_XML),
        Highlight("JSON", SyntaxConstants.SYNTAX_STYLE_JSON),
        Highlight("HTML", SyntaxConstants.SYNTAX_STYLE_HTML),
        Highlight("SQL", null),
    )

    /** Подсветка по началу текста: `<` XML или HTML, `{` и `[` JSON. */
    internal fun guessHighlight(text: String?): Int {
        val head = text?.trimStart()?.take(16)?.lowercase().orEmpty()
        return when {
            head.startsWith("<!doctype html") || head.startsWith("<html") -> 3
            head.startsWith("<") -> 1
            head.startsWith("{") || head.startsWith("[") -> 2
            else -> 0
        }
    }

    /** Показывает окно; null: «Отмена». */
    fun show(owner: Component?, title: String, initial: String?): BlobEdit? {
        var result: BlobEdit? = null
        val parent = owner?.let { SwingUtilities.getWindowAncestor(it) }
        val dialog = JDialog(Ui.modalOwner(parent), title, Dialog.ModalityType.APPLICATION_MODAL)

        val area = RSyntaxTextArea(24, 90).apply {
            font = EditorFont.create()
            text = initial.orEmpty()
            discardAllEdits()
            caretPosition = 0
            isCodeFoldingEnabled = false
            tabSize = 4
            // Cmd/Ctrl+Enter в редакторе по умолчанию «дополнить слово» и съедает нажатие: до «OK» оно не дошло бы
            inputMap.put(KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ENTER, java.awt.Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx), "avianfire.passToDialog")
        }
        fun applyHighlight(h: Highlight) {
            if (h.style != null) area.syntaxEditingStyle = h.style
            else { FirebirdSyntax.plain(area); SyntaxColors.apply(area) }
        }
        val sizeLabel = JLabel()
        fun updateSize() { sizeLabel.text = t("blob.size", area.text.length, area.lineCount) }
        area.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = updateSize()
            override fun removeUpdate(e: DocumentEvent) = updateSize()
            override fun changedUpdate(e: DocumentEvent) = Unit
        })
        updateSize()

        val combo = JComboBox(highlights.map { it.title }.toTypedArray()).apply {
            selectedIndex = guessHighlight(initial)
            addActionListener { applyHighlight(highlights[selectedIndex]) }
        }
        applyHighlight(highlights[combo.selectedIndex])

        val top = JPanel(FlowLayout(FlowLayout.LEFT, 12, 6)).apply {
            add(sizeLabel)
            add(JLabel(t("blob.highlight")))
            add(combo)
        }
        val ok = JButton(t("common.ok")).apply {
            toolTipText = Hotkeys.display(HotkeyAction.RUN_COMPILE)
            addActionListener { result = BlobEdit.Text(area.text); dialog.dispose() }
        }
        val cancel = JButton(t("common.cancel")).apply { toolTipText = "Esc"; addActionListener { dialog.dispose() } }
        val setNull = JButton(t("blob.setNull")).apply {
            toolTipText = t("blob.setNull.tip")
            addActionListener { result = BlobEdit.Null; dialog.dispose() }
        }
        val buttons = JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(8, 12, 10, 12)
            add(setNull, BorderLayout.WEST)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply { add(cancel); add(ok) }, BorderLayout.EAST)
        }
        dialog.contentPane = JPanel(BorderLayout()).apply {
            add(top, BorderLayout.NORTH)
            add(RTextScrollPane(area), BorderLayout.CENTER)
            add(buttons, BorderLayout.SOUTH)
        }
        // Esc закрывает без изменений, Cmd/Ctrl+Enter принимает текст
        dialog.rootPane.registerKeyboardAction({ dialog.dispose() }, KeyStroke.getKeyStroke("ESCAPE"), JPanel.WHEN_IN_FOCUSED_WINDOW)
        dialog.rootPane.registerKeyboardAction({ ok.doClick() }, Hotkeys.stroke(HotkeyAction.RUN_COMPILE), JPanel.WHEN_IN_FOCUSED_WINDOW)
        dialog.minimumSize = Dimension(480, 320)
        dialog.pack()
        dialog.setLocationRelativeTo(owner)
        SwingUtilities.invokeLater { area.requestFocusInWindow() }
        dialog.isVisible = true
        return result
    }
}
