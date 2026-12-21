package avianfire

import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.math.BigDecimal
import java.sql.Connection
import java.time.format.DateTimeFormatter
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextField
import javax.swing.RowFilter
import javax.swing.SwingUtilities
import javax.swing.WindowConstants
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.TableRowSorter

/** Значение, которое можно подставить в параметр: переменная или параметр вызывающей процедуры ([value] в виде текста для поля ввода). */
class ParamSource(val name: String, val type: String?, val value: String?)

/** Значения параметров текстом, как их принимают поля ввода, и вычисление значений по умолчанию, заданных выражением. */
object ParamValues {
    private val timestamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val time = DateTimeFormatter.ofPattern("HH:mm:ss")

    /** Значение для поля ввода; null и для NULL, и для значений, которые в поле не вводятся (BLOB). */
    fun text(v: Any?): String? = when (v) {
        null, is ByteArray -> null
        is BigDecimal -> v.toPlainString()
        is java.sql.Timestamp -> v.toLocalDateTime().format(timestamp)
        is java.sql.Time -> v.toLocalTime().format(time)
        is Boolean -> v.toString()
        else -> v.toString()
    }

    private val declared = Regex("^(=|(?i:default))\\s*")

    /** Текст значения по умолчанию из объявления параметра без `=`/`DEFAULT`; null, если его нет. */
    fun defaultText(source: String?): String? = source?.trim()?.replace(declared, "")?.trim()?.takeIf { it.isNotEmpty() }

    /** Значение по умолчанию задано выражением (`current_date`, `current_timestamp`, вызов функции…), его надо вычислить на сервере. */
    fun isExpression(source: String?): Boolean {
        val text = defaultText(source) ?: return false
        if (text.equals("NULL", true) || text.equals("TRUE", true) || text.equals("FALSE", true)) return false
        if (text.length >= 2 && text.startsWith("'") && text.endsWith("'")) return false
        return !Regex("[+-]?\\d+([.,]\\d+)?").matches(text)
    }

    /** Значения по умолчанию, заданные выражением, вычисленные соединением [c]; параметры, чьё выражение не вычислилось, пропускаются. */
    fun resolve(c: Connection, params: List<ParamInfo>): Map<String, String?> {
        val out = HashMap<String, String?>()
        for (p in params) {
            if (!isExpression(p.defaultSource)) continue
            val expr = defaultText(p.defaultSource) ?: continue
            runCatching {
                c.createStatement().use { st -> st.executeQuery("select $expr from rdb\$database").use { rs -> if (rs.next()) out[p.name] = text(rs.getObject(1)) } }
            }
        }
        return out
    }
}

/** Окно выбора значения из переменных вызывающей процедуры: таблица «имя, тип, значение» с поиском по имени. */
object VariablePicker {
    fun pick(owner: Component?, sources: List<ParamSource>, forParam: String): ParamSource? {
        val model = ReadOnlyModel(listOf(t("col.name"), t("col.type"), t("debug.col.value")), sources.map { listOf<Any?>(it.name, it.type.orEmpty(), it.value ?: "NULL") })
        val table = Ui.table(model)
        val filter = JTextField(18).apply { putClientProperty(com.formdev.flatlaf.FlatClientProperties.PLACEHOLDER_TEXT, t("explorer.filter")) }
        filter.document.addDocumentListener(object : DocumentListener {
            private fun apply() {
                val needle = filter.text.trim().lowercase()
                @Suppress("UNCHECKED_CAST")
                (table.rowSorter as TableRowSorter<ReadOnlyModel>).rowFilter = if (needle.isEmpty()) null else RowFilter.regexFilter("(?i)" + Regex.escape(needle), 0)
            }
            override fun insertUpdate(e: DocumentEvent) = apply()
            override fun removeUpdate(e: DocumentEvent) = apply()
            override fun changedUpdate(e: DocumentEvent) = Unit
        })
        var result: ParamSource? = null
        val window = owner?.let { SwingUtilities.getWindowAncestor(it) ?: it as? java.awt.Window }
        val dialog = JDialog(Ui.modalOwner(window), t("params.pickVariable", forParam), java.awt.Dialog.ModalityType.APPLICATION_MODAL)
        val choose = JButton(t("explorer.choose")).apply {
            addActionListener { Ui.selectedModelRow(table).takeIf { it >= 0 }?.let { result = sources[it]; dialog.dispose() } }
        }
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) { if (e.clickCount == 2 && table.rowAtPoint(e.point) >= 0) choose.doClick() }
        })
        dialog.contentPane.layout = BorderLayout()
        dialog.contentPane.add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 4)).apply { add(JLabel(t("params.variablesOf"))); add(filter) }, BorderLayout.NORTH)
        dialog.contentPane.add(JScrollPane(table).apply { border = BorderFactory.createEmptyBorder() }, BorderLayout.CENTER)
        dialog.contentPane.add(JPanel(FlowLayout(FlowLayout.RIGHT)).apply { add(choose); add(JButton(t("common.cancel")).apply { addActionListener { dialog.dispose() } }) }, BorderLayout.SOUTH)
        dialog.rootPane.defaultButton = choose
        dialog.defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
        dialog.size = Dimension(560, 420)
        dialog.setLocationRelativeTo(owner)
        if (sources.isNotEmpty()) table.setRowSelectionInterval(0, 0)
        dialog.isVisible = true
        return result
    }
}
