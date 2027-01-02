package avianfire

import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.KeyboardFocusManager
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingUtilities

/** Окно «решение ждут в vpn2port»: код запроса доступа и отмена. Вызывается из фонового потока. */
object VpnWaiting : VpnUi {
    override fun waiting(code: String?, cancel: () -> Unit): AutoCloseable {
        var dialog: JDialog? = null
        var closed = false
        SwingUtilities.invokeLater {
            if (closed) return@invokeLater
            val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
            val d = JDialog(Ui.modalOwner(owner), t("vpn.title"), java.awt.Dialog.ModalityType.APPLICATION_MODAL)
            dialog = d
            val text = if (code != null) t("vpn.app.pairing", code) else t("vpn.app.deciding")
            d.add(JLabel("<html><body style='width:320px'>$text</body></html>").apply { border = BorderFactory.createEmptyBorder(16, 18, 6, 18) }, BorderLayout.CENTER)
            fun abort() { d.dispose(); Thread { cancel() }.start() }
            d.add(JPanel(FlowLayout(FlowLayout.RIGHT, 16, 10)).apply {
                add(JButton(t("common.cancel")).apply { addActionListener { abort() } })
            }, BorderLayout.SOUTH)
            d.defaultCloseOperation = JDialog.DO_NOTHING_ON_CLOSE
            d.addWindowListener(object : WindowAdapter() { override fun windowClosing(e: WindowEvent) = abort() })
            d.pack()
            d.setLocationRelativeTo(owner)
            d.isVisible = true
        }
        return AutoCloseable { SwingUtilities.invokeLater { closed = true; dialog?.dispose() } }
    }
}
