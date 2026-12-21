package avianfire

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import org.fife.ui.rtextarea.RTextScrollPane
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTabbedPane
import javax.swing.SwingUtilities
import javax.swing.WindowConstants
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * Диалог создания объекта из двух вкладок: «Форма» (ленивый режим) и «DDL» (обычный режим, текст можно писать руками).
 * Текст DDL строится из формы, пока его не правили вручную; кнопка «Обновить из формы» строит его заново.
 * OK на форме: при [lazy] сразу выполнить, иначе перейти на вкладку DDL на проверку. OK на вкладке DDL выполняет текст.
 */
object CreateDialog {
    /**
     * [generate] строит скрипт из формы; при неполной форме бросает [IllegalArgumentException] с текстом для пользователя.
     * Возвращает итоговый скрипт или null при отмене.
     */
    fun show(owner: Component?, title: String, form: JComponent, lazy: Boolean, size: Dimension = Dimension(820, 620), focus: JComponent? = null, links: EditorLinks? = null, generate: () -> String): String? {
        val area = CodeEditor(18, 80, EditorContext.of(links))
        var manual = false
        var loading = false
        area.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) { if (!loading) manual = true }
            override fun removeUpdate(e: DocumentEvent) { if (!loading) manual = true }
            override fun changedUpdate(e: DocumentEvent) {}
        })

        val window = owner?.let { SwingUtilities.getWindowAncestor(it) ?: it as? java.awt.Window }
        val dialog = JDialog(Ui.modalOwner(window), title, java.awt.Dialog.ModalityType.APPLICATION_MODAL)
        val tabs = JTabbedPane()
        var result: String? = null

        /** Скрипт из формы или null (с сообщением), если форма заполнена не полностью. */
        fun fromForm(): String? = try {
            generate()
        } catch (e: IllegalArgumentException) {
            JOptionPane.showMessageDialog(dialog, e.message, t("common.error"), JOptionPane.WARNING_MESSAGE)
            null
        }

        fun fill(script: String) {
            loading = true
            area.text = script
            area.caretPosition = 0
            area.discardAllEdits()
            loading = false
            manual = false
        }

        val ok = JButton(t("common.ok"))
        val cancel = JButton(t("common.cancel")).apply { addActionListener { dialog.dispose() } }
        val refresh = JButton(t("create.refresh")).apply {
            addActionListener {
                if (manual && JOptionPane.showConfirmDialog(dialog, t("create.refreshConfirm"), title, JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return@addActionListener
                fromForm()?.let { fill(it) }
            }
        }

        val formPanel = JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(10, 10, 10, 10)
            // форма со свойством fillHeight растягивается на всё окно (списки столбцов), остальные прижаты кверху и прокручиваются
            if (form.getClientProperty("fillHeight") == true) add(form, BorderLayout.CENTER)
            else add(JScrollPane(JPanel(BorderLayout()).apply { add(form, BorderLayout.NORTH) }).apply { border = null }, BorderLayout.CENTER)
        }
        val ddlPanel = JPanel(BorderLayout()).apply {
            add(JPanel(FlowLayout(FlowLayout.LEFT)).apply { add(JLabel(t("create.ddlHint"))); add(refresh) }, BorderLayout.NORTH)
            add(RTextScrollPane(area), BorderLayout.CENTER)
        }
        tabs.addTab(t("create.tab.form"), formPanel)
        tabs.addTab(t("create.tab.ddl"), ddlPanel)

        fun showDdl(): Boolean {
            if (!manual) fromForm()?.let { fill(it) } ?: return false
            tabs.selectedIndex = 1
            return true
        }
        // Переход на вкладку DDL кликом: текст строится из формы, пока его не правили руками.
        tabs.addChangeListener {
            if (tabs.selectedIndex == 1 && !manual && !loading) {
                val script = fromForm()
                if (script == null) tabs.selectedIndex = 0 else fill(script)
            }
            ok.text = if (tabs.selectedIndex == 1) t("editor.execute") else t("common.ok")
        }
        ok.addActionListener {
            if (tabs.selectedIndex == 1) {
                if (area.text.isNotBlank()) { result = area.text; dialog.dispose() }
            } else if (manual) {
                // Текст правили на вкладке DDL: он главнее формы.
                if (lazy) { result = area.text; dialog.dispose() } else tabs.selectedIndex = 1
            } else if (lazy) {
                fromForm()?.let { result = it; dialog.dispose() }
            } else {
                showDdl()
            }
        }

        dialog.defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
        dialog.contentPane.layout = BorderLayout()
        dialog.contentPane.add(tabs, BorderLayout.CENTER)
        dialog.contentPane.add(JPanel(FlowLayout(FlowLayout.RIGHT)).apply { add(ok); add(cancel) }, BorderLayout.SOUTH)
        dialog.rootPane.defaultButton = ok
        dialog.size = size
        dialog.setLocationRelativeTo(owner)
        // Фокус на нужное поле формы сразу при открытии (иначе он на первой кнопке или вкладке).
        if (focus != null) dialog.addWindowListener(object : java.awt.event.WindowAdapter() {
            override fun windowOpened(e: java.awt.event.WindowEvent) { focus.requestFocusInWindow() }
        })
        dialog.isVisible = true
        return result
    }
}
