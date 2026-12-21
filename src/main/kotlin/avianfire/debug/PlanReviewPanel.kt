package avianfire.debug

import avianfire.ReadOnlyModel
import avianfire.ZebraTable
import avianfire.t
import java.awt.BorderLayout
import java.awt.Color
import javax.swing.BorderFactory
import javax.swing.JEditorPane
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.UIManager
import javax.swing.text.html.HTMLEditorKit

/**
 * Результат проверки плана одного запроса: замечания списком и под ними доступ к таблицам со статистикой (число строк, индекс, его поля,
 * среднее число строк на ключ). Данные приблизительные: статистика индексов средняя по ключам.
 */
class PlanReviewPanel : JPanel(BorderLayout()) {
    private val model = ReadOnlyModel(
        listOf(t("plan.review.col.table"), t("plan.review.col.rows"), t("plan.review.col.access"), t("plan.review.col.index"), t("plan.review.col.fields"), t("plan.review.col.match"), t("plan.review.col.perKey"), t("plan.review.col.loop")),
        columnClasses = mapOf(1 to String::class.java, 6 to String::class.java),
    )
    private val table = ZebraTable(model).apply {
        autoResizeMode = javax.swing.JTable.AUTO_RESIZE_OFF
        intArrayOf(190, 90, 110, 210, 190, 190, 90, 70).forEachIndexed { i, w -> columnModel.getColumn(i).preferredWidth = w }
    }
    private val findings = JEditorPane().apply {
        contentType = "text/html"
        isEditable = false
        editorKit = HTMLEditorKit().apply { styleSheet.addRule("body { font-family: ${UIManager.getFont("Label.font").family}; font-size: ${UIManager.getFont("Label.font").size}pt; margin: 4px 8px; } li { margin-bottom: 4px; }") }
    }
    private val title = JLabel(" ").apply { border = BorderFactory.createEmptyBorder(4, 8, 2, 8); font = font.deriveFont(java.awt.Font.BOLD) }

    init {
        border = BorderFactory.createMatteBorder(1, 0, 0, 0, UIManager.getColor("Component.borderColor") ?: Color.LIGHT_GRAY)
        add(title, BorderLayout.NORTH)
        add(JSplitPane(JSplitPane.VERTICAL_SPLIT, JScrollPane(findings), JScrollPane(table)).apply { resizeWeight = 0.5; dividerLocation = 120 }, BorderLayout.CENTER)
    }

    /** Показывает проверку выбранного запроса; `null`: проверка для него не строилась (запрос не подготовлен). */
    fun show(review: PlanReview?, hasPlan: Boolean, error: String? = null) {
        model.rows = review?.access?.flatMap(::rowsOf).orEmpty()
        title.text = when {
            review == null -> if (hasPlan) t("plan.review.pending") else t("plan.review.noplan")
            review.findings.isEmpty() -> t("plan.review.none")
            else -> t("plan.review.title", review.warnings, review.infos) + if (review.estimateErrors > 0) t("plan.review.title.errors", review.estimateErrors) else ""
        }
        findings.text = html(review, error)
        findings.caretPosition = 0
    }

    private fun rowsOf(a: AccessRow): List<List<Any?>> {
        val label = a.alias?.let { "${a.table} ($it)" } ?: a.table
        val rows = a.rows?.let { "≈" + "%,d".format(it).replace(',', ' ') } ?: "?"
        val loop = if (a.inLoop) "✓" else ""
        if (a.indexes.isEmpty()) return listOf(listOf(label, rows, a.access, "", "", "", "", loop))
        return a.indexes.map { u ->
            val perKey = u.perKey?.let { if (it < 10) "%.1f".format(it) else Math.round(it).toString() }.orEmpty()
            listOf(label, rows, a.access, u.name + if (u.foreignKey) " (FK)" else "", u.columns.joinToString(", "), u.match, perKey, loop)
        }
    }

    private fun html(review: PlanReview?, error: String?): String {
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        // плана нет: причина (ответ сервера) красным
        if (review == null && !error.isNullOrBlank()) return "<html><body><p style=\"margin: 4px 8px\"><font color=\"#D64545\">${esc(error.trim()).replace("\n", "<br>")}</font></p></body></html>"
        if (review == null || review.findings.isEmpty()) return "<html><body></body></html>"
        val items = review.findings.sortedBy { it.level }.joinToString("") {
            val mark = when (it.level) {
                FindingLevel.WARN -> "<font color=\"#C25E00\"><b>(!)</b></font>"
                FindingLevel.ESTIMATE -> "<font color=\"#D64545\"><b>(?)</b></font>"
                FindingLevel.INFO -> "<font color=\"#7A7A7A\">(i)</font>"
            }
            "<li>$mark ${esc(t(it.key, *it.args.toTypedArray()))}</li>"
        }
        return "<html><body><ul style=\"margin-left: 14px; margin-top: 2px\">$items</ul></body></html>"
    }
}

/** Поле с текстом запроса для проверки плана: только чтение, подсветка синтаксиса и имён объектов базы ([context]), перенос строк. Вставлять в [org.fife.ui.rtextarea.RTextScrollPane]. */
fun planSqlEditor(context: avianfire.EditorContext?, text: String = ""): avianfire.CodeEditor = avianfire.CodeEditor(10, 60, context, editable = false).apply {
    highlightCurrentLine = false
    isCodeFoldingEnabled = false
    lineWrap = true
    wrapStyleWord = true
    border = javax.swing.BorderFactory.createEmptyBorder(4, 4, 4, 4)
    setText(text)
    caretPosition = 0
    discardAllEdits()
}

/** Модальное окошко с текстом запроса и замечаниями проверки его плана ([review] `null`: плана нет; Esc закрывает); правило окон проекта: владелец через `Ui.modalOwner`, центрирование явное. */
fun showPlanReviewDialog(owner: java.awt.Window?, title: String, review: PlanReview?, sql: String, error: String? = null, context: avianfire.EditorContext? = null) {
    val dialog = javax.swing.JDialog(avianfire.Ui.modalOwner(owner), title, java.awt.Dialog.ModalityType.APPLICATION_MODAL)
    dialog.defaultCloseOperation = javax.swing.WindowConstants.DISPOSE_ON_CLOSE
    dialog.rootPane.registerKeyboardAction({ dialog.dispose() }, javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), javax.swing.JComponent.WHEN_IN_FOCUSED_WINDOW)
    val sqlArea = planSqlEditor(context, sql)
    val panel = PlanReviewPanel().also { it.show(review, false, error) }
    dialog.contentPane.add(javax.swing.JSplitPane(javax.swing.JSplitPane.VERTICAL_SPLIT, org.fife.ui.rtextarea.RTextScrollPane(sqlArea), panel).apply { resizeWeight = 0.2; dividerLocation = 110 })
    dialog.setSize(980, 560)
    dialog.setLocationRelativeTo(owner)
    dialog.isVisible = true
}
