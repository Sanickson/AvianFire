package avianfire

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.WindowConstants

/**
 * Форма ввода входных параметров процедуры перед запуском: таблица «имя, тип, NULL, значение» и ниже история
 * запусков этой процедуры. История общая с запуском в редакторе процедуры ([RunHistory]); выбор строки истории подставляет значения.
 */
object ParamDialog {
    /** Возвращает значения по порядку параметров (null это NULL) или null, если пользователь отказался. */
    fun ask(
        owner: Component?, procName: String, params: List<ParamInfo>, preset: List<String?>?, historyKey: String?,
        sources: List<ParamSource> = emptyList(), resolved: Map<String, String?> = emptyMap(), known: Map<Int, String?> = emptyMap(),
    ): List<String?>? {
        var result: List<String?>? = null
        val window = owner?.let { SwingUtilities.getWindowAncestor(it) ?: it as? java.awt.Window }
        val dialog = JDialog(Ui.modalOwner(window), t("params.title", procName), java.awt.Dialog.ModalityType.APPLICATION_MODAL)
        val ok = JButton(t("common.ok"))
        val cancel = JButton(t("common.cancel"))
        val form = ParamForm(dialog, t("params.title", procName), params, preset, historyKey, sources, resolved, known) { ok.doClick() }
        ok.addActionListener {
            val values = form.values() ?: return@addActionListener
            historyKey?.let { RunHistory.add(it, values) }
            result = values
            dialog.dispose()
        }
        cancel.addActionListener { dialog.dispose() }
        dialog.defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
        // Tab не заходит на флажки NULL: они ставятся щелчком или сочетанием «Установить NULL»
        dialog.focusTraversalPolicy = object : javax.swing.LayoutFocusTraversalPolicy() {
            override fun accept(c: Component): Boolean = super.accept(c) && !form.isSkippedInTab(c)
        }
        dialog.contentPane.layout = BorderLayout()
        dialog.contentPane.add(form.component, BorderLayout.CENTER)
        dialog.contentPane.add(JPanel(FlowLayout(FlowLayout.RIGHT)).apply { add(ok); add(cancel) }, BorderLayout.SOUTH)
        dialog.rootPane.defaultButton = ok
        dialog.rootPane.registerKeyboardAction({ dialog.dispose() }, KeyStroke.getKeyStroke("ESCAPE"), javax.swing.JComponent.WHEN_IN_FOCUSED_WINDOW)
        dialog.size = Dimension(720, (230 + params.size * 34 + 120).coerceIn(430, 760))
        dialog.setLocationRelativeTo(owner)
        // фокус можно задать только когда окно уже открыто
        dialog.addWindowListener(object : java.awt.event.WindowAdapter() {
            override fun windowOpened(e: java.awt.event.WindowEvent) { SwingUtilities.invokeLater { form.focusFirst() } }
        })
        dialog.isVisible = true
        return result
    }
}
