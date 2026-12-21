package avianfire

import java.awt.BorderLayout
import java.awt.Color
import javax.swing.Icon
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingConstants

/**
 * Заглушка вкладки объекта или отладки при восстановлении рабочего стола: на экране только заголовок, содержимое (оно читает базу)
 * создаётся, когда вкладку выбирают. До этого в рабочем столе она сохраняется в прежнем виде ([state]).
 */
class LazyTab(val entry: DbEntry, val state: WorkspaceTab, val title: String, val icon: Icon?) : JPanel(BorderLayout()) {
    /** Идёт или закончено превращение в настоящую вкладку. */
    var started = false

    /** Настоящая вкладка, которая заняла место заглушки. */
    var replacement: java.awt.Component? = null

    init {
        add(JLabel(t("tab.loading"), SwingConstants.CENTER).apply { foreground = Color.GRAY }, BorderLayout.CENTER)
    }
}
