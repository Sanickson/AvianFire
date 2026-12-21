package avianfire

import java.awt.BorderLayout
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.JTextField

/**
 * Поле выбора базы из реестра для окон инструментов: название, сервер и путь, кнопка «Выбрать…» открывает окно реестра (с регистрацией
 * и свойствами). Базу подключать не нужно. [onChange] вызывается после выбора другой базы.
 */
class DbPickerField(
    entry: DbEntry?,
    private val connected: () -> Set<DbEntry>,
    private val pick: (java.awt.Window?, DbEntry?) -> DbEntry?,
    private val onChange: (DbEntry?) -> Unit = {},
) : JPanel(BorderLayout(6, 0)) {
    var selected: DbEntry? = entry
        private set
    private val field = JTextField().apply { isEditable = false }

    init {
        add(field, BorderLayout.CENTER)
        add(JButton(t("compare.pick")).apply { addActionListener { choose() } }, BorderLayout.EAST)
        refresh()
    }

    private fun choose() {
        val picked = pick(javax.swing.SwingUtilities.getWindowAncestor(this), selected) ?: return
        selected = picked
        refresh()
        onChange(picked)
    }

    private fun refresh() {
        field.text = selected?.let { "${it.name}  —  ${it.host}:${it.path}" + if (it in connected()) "   ● ${t("compare.connected")}" else "" } ?: t("compare.notChosen")
    }
}
