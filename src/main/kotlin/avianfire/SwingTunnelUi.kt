package avianfire

import java.awt.Color
import java.awt.GridLayout
import java.awt.Window
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.SwingUtilities

/**
 * Диалоги туннеля в окне приложения: «доверять ли отпечатку хоста» и «пароль или passphrase, которых нет в хранилище».
 * Туннель поднимается не в потоке интерфейса, поэтому окно показывается через [SwingUtilities.invokeAndWait]; пока окно открыто,
 * время ожидания подключения не идёт ([ConnectGuard.awaitingUser]).
 */
class SwingTunnelUi(private val parent: () -> Window?) : TunnelUi {
    private fun <T> onEdt(block: () -> T): T {
        if (SwingUtilities.isEventDispatchThread()) return block()
        var result: T? = null
        SwingUtilities.invokeAndWait { result = block() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    override fun confirmHost(host: String, port: Int, type: String, fingerprint: String, previous: String?): Boolean = ConnectGuard.awaitingUser {
        onEdt {
            val changed = previous != null
            val text = buildString {
                append("<html><body style='width:380px'>")
                if (changed) append("<b style='color:#C62828'>${t("tunnel.host.changed.head")}</b><br><br>")
                append(t(if (changed) "tunnel.host.changed.body" else "tunnel.host.first.body", "$host:$port", type.ifEmpty { "?" }))
                append("<br><br><tt>${t("tunnel.host.fingerprint")}: $fingerprint</tt>")
                if (changed) append("<br><tt>${t("tunnel.host.previous")}: $previous</tt>")
                append("<br><br>${t("tunnel.host.question")}")
                append("</body></html>")
            }
            val trust = t(if (changed) "tunnel.host.trustNew" else "tunnel.host.trust")
            val options = arrayOf(trust, t("common.cancel"))
            JOptionPane.showOptionDialog(
                parent(), text, t("tunnel.host.title"), JOptionPane.DEFAULT_OPTION,
                if (changed) JOptionPane.WARNING_MESSAGE else JOptionPane.QUESTION_MESSAGE, null, options,
                // при смене отпечатка отказ выбран по умолчанию: случайное нажатие Enter не должно доверять подмене
                if (changed) options[1] else options[0],
            ) == 0
        }
    }

    override fun askSecret(what: String): String? = ConnectGuard.awaitingUser {
        onEdt {
            val field = Ui.passwordField(24)
            val panel = JPanel(GridLayout(0, 1, 0, 4)).apply {
                add(JLabel(what))
                add(field)
            }
            val ok = JOptionPane.showConfirmDialog(parent(), panel, t("tunnel.secret.title"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE)
            if (ok == JOptionPane.OK_OPTION && field.password.isNotEmpty()) String(field.password) else null
        }
    }
}
