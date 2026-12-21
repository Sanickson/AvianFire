package avianfire

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import javax.swing.BorderFactory
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.SwingUtilities

/**
 * Форма «Заменить вызов» (кнопка в зависимостях процедуры и функции): тот же вид «Было — Аргументы — Станет», что у замены UDF. Вызовы
 * [Target.name] заменяются выражением, в котором аргументы вызова `:i1`… подготавливаются в `:p1`… по правилам таблицы «Аргументы».
 * Подходит для замены процедуры другой процедурой, функции другой функцией или встроенным выражением: сигнатуру знает метаданные, текст в объектах
 * переписывается тем же разбором, что и в мастере отказа от UDF. Результат это скрипт `CREATE OR ALTER` объектов с вызовами, он открывается в редакторе скриптов.
 */
object ReplaceCallDialog {
    /** Панель, которая по высоте занимает ровно нужное (иначе BoxLayout растягивает блоки окна). */
    private fun fixed(layout: java.awt.LayoutManager): JPanel = object : JPanel(layout) {
        override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    /** Отступ заголовков «Аргументы» и «Заменить на» от левого края блоков: на одной вертикали. */
    private const val HEADING_INDENT = 6

    class Target(val kind: Kind, val name: String, val inputs: List<String>, val objects: Int, val others: Int)

    /** Показывает окно: [build] строит план в фоне ([UdfRetirement.planCallReplacement]); [openScript] открывает готовый скрипт. */
    fun show(
        owner: Component?, target: Target, initial: String,
        build: (template: String, done: (Result<UdfRetirement.CallReplacementPlan>) -> Unit) -> Unit,
        openScript: (String) -> Unit,
        remember: (String) -> Unit = {},
        context: EditorContext? = null,
    ) {
        create(owner, target, initial, build, openScript, remember, context).isVisible = true
    }

    /** Окно без показа (для проверки конструкции). */
    fun create(
        owner: Component?, target: Target, initial: String,
        build: (template: String, done: (Result<UdfRetirement.CallReplacementPlan>) -> Unit) -> Unit,
        openScript: (String) -> Unit,
        remember: (String) -> Unit = {},
        context: EditorContext? = null,
    ): JDialog {
        val mono = EditorFont.create()
        val window = owner?.let { SwingUtilities.getWindowAncestor(it) ?: it as? java.awt.Window }
        val dialog = JDialog(Ui.modalOwner(window), t("replaceCall.title", target.name), java.awt.Dialog.ModalityType.APPLICATION_MODAL)
        val arity = target.inputs.size
        val editor = UdfTemplateEditor(arity, mono, initial, Color(0xE8F6E8), target.inputs, context = context)

        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val kindName = t(if (target.kind == Kind.PROCEDURES) "replaceCall.kind.procedure" else "replaceCall.kind.function")
        val intro = JLabel("<html><body style='width: 760px'>" + esc(t("replaceCall.intro", kindName, target.name)) + "</body></html>")
        val usage = JLabel(t("replaceCall.usage", target.objects, target.others)).apply { foreground = Color(0x555555) }

        // красный блок это сам вызов (подписи «Было» нет), над зелёным полем ввода заголовок «Заменить на», поле на всю ширину
        val was = fixed(BorderLayout()).apply {
            background = Color(0xFFECEC); border = BorderFactory.createEmptyBorder(9, 10, 9, 10)
            add(JLabel(target.name + "(" + (1..arity).joinToString(", ") { ":i$it" } + ")").apply { font = mono }, BorderLayout.CENTER)
        }
        val becomes = fixed(BorderLayout(0, 4)).apply {
            isOpaque = false
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                add(JLabel(t("replaceCall.becomes")).apply { font = font.deriveFont(Font.BOLD); border = BorderFactory.createEmptyBorder(0, HEADING_INDENT, 0, 0) }, BorderLayout.WEST)
                add(ExprField.infoButton(), BorderLayout.EAST)
            }, BorderLayout.NORTH)
            // зелёная область это само поле ввода на всю ширину (без внутренних отступов)
            add(JPanel(BorderLayout()).apply {
                background = Color(0xE8F6E8); border = BorderFactory.createEmptyBorder()
                add(editor, BorderLayout.CENTER)
            }, BorderLayout.CENTER)
        }
        val params = fixed(BorderLayout(0, 4)).apply {
            border = BorderFactory.createEmptyBorder(6, 0, 6, 0)
            if (arity > 0) {
                // заголовок с небольшим отступом от края карточек (HEADING_INDENT), такой же у «Заменить на»
                add(JPanel(FlowLayout(FlowLayout.LEFT, HEADING_INDENT, 0)).apply {
                    add(JLabel(t("udf.params.heading")).apply { font = font.deriveFont(Font.BOLD) })
                    add(JLabel(t("udf.params.title")).apply { font = font.deriveFont(font.size2D - 1f); foreground = Color(0x555555) })
                }, BorderLayout.NORTH)
                add(editor.paramsPanel, BorderLayout.CENTER)
            }
        }
        val body = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = BorderFactory.createEmptyBorder(10, 14, 6, 14)
            for (c in listOf<JPanel>(fixed(BorderLayout(0, 4)).apply { add(intro, BorderLayout.NORTH); add(usage, BorderLayout.SOUTH); border = BorderFactory.createEmptyBorder(0, 0, 8, 0) }, was, params, becomes)) {
                c.alignmentX = Component.LEFT_ALIGNMENT; add(c)
            }
            add(javax.swing.Box.createVerticalGlue())
        }

        val status = JLabel(" ")
        val build = JButton(t("replaceCall.build"))
        val cancel = JButton(t("common.cancel"))
        fun run() {
            val template = editor.text.trim()
            try { UdfTemplate.validate(template, arity) } catch (e: IllegalArgumentException) {
                JOptionPane.showMessageDialog(dialog, e.message, t("common.error"), JOptionPane.WARNING_MESSAGE); return
            }
            build.isEnabled = false
            status.text = t("replaceCall.running")
            build(template) { r ->
                build.isEnabled = true
                status.text = " "
                r.onSuccess { plan ->
                    remember(template)
                    dialog.dispose()
                    openScript(plan.script)
                }.onFailure { JOptionPane.showMessageDialog(dialog, it.message ?: it.toString(), t("common.error"), JOptionPane.ERROR_MESSAGE) }
            }
        }
        build.addActionListener { run() }
        cancel.addActionListener { dialog.dispose() }
        editor.addActionListener { run() }
        val bottom = JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(6, 14, 10, 14)
            add(status, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply { add(build); add(cancel) }, BorderLayout.EAST)
        }
        dialog.contentPane.layout = BorderLayout()
        dialog.contentPane.add(javax.swing.JScrollPane(body).apply { border = null }, BorderLayout.CENTER)
        dialog.contentPane.add(bottom, BorderLayout.SOUTH)
        dialog.rootPane.defaultButton = build
        dialog.rootPane.registerKeyboardAction({ dialog.dispose() }, javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), javax.swing.JComponent.WHEN_IN_FOCUSED_WINDOW)
        dialog.pack()
        dialog.size = Dimension(maxOf(dialog.width, 860), dialog.height.coerceAtMost(760))
        dialog.setLocationRelativeTo(window)
        // фокус в главное поле (выражение), а не в первое поле правил аргумента
        dialog.addWindowListener(object : java.awt.event.WindowAdapter() { override fun windowOpened(e: java.awt.event.WindowEvent?) { editor.focusExpression() } })
        return dialog
    }
}
