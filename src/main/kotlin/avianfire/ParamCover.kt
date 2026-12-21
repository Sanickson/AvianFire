package avianfire

import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.Font
import java.awt.KeyboardFocusManager
import java.beans.PropertyChangeListener
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.LayoutFocusTraversalPolicy
import javax.swing.SwingUtilities
import javax.swing.border.EmptyBorder

/**
 * Форма входных параметров на всю вкладку [tab] вместо модального окна (как «Запуск» в редакторе процедуры): шапка и вкладки
 * на время ввода убираются, другие вкладки окна остаются доступными. Пока форма открыта, горячие клавиши вкладки не должны
 * действовать: владелец проверяет [open].
 */
class ParamCover(private val tab: JPanel) {
    private var parts: List<Pair<Component, Any?>>? = null
    private var form: ParamForm? = null
    private var panel: JPanel? = null
    private var lastFocus: Component? = null
    private var focusListener: PropertyChangeListener? = null
    private var onSubmit: ((List<String?>) -> Unit)? = null
    private var onClosed: () -> Unit = {}
    private var historyKey: String? = null

    val open: Boolean get() = form != null

    /**
     * Показывает форму. [accept] получает значения после «Запустить» или Enter (форма к этому времени уже закрыта),
     * [closed] вызывается при любом закрытии, чтобы владелец вернул фокус.
     */
    fun show(
        window: Component?, title: String, params: List<ParamInfo>, preset: List<String?>?, historyKey: String?,
        sources: List<ParamSource> = emptyList(), resolved: Map<String, String?> = emptyMap(), known: Map<Int, String?> = emptyMap(),
        closed: () -> Unit = {}, accept: (List<String?>) -> Unit,
    ) {
        if (open) close()
        onSubmit = accept
        onClosed = closed
        this.historyKey = historyKey
        val f = ParamForm(window, title, params, preset, historyKey, sources, resolved, known) { submit() }
        form = f
        lastFocus = null
        val ok = JButton(t("sql.run")).apply { addActionListener { submit() } }
        val cancel = JButton(t("common.cancel")).apply { addActionListener { close() } }
        val p = JPanel(BorderLayout()).apply {
            add(JLabel(title).apply {
                font = font.deriveFont(Font.BOLD, font.size2D + 1f)
                border = EmptyBorder(10, 12, 6, 12)
            }, BorderLayout.NORTH)
            add(f.component, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT)).apply { add(ok); add(cancel) }, BorderLayout.SOUTH)
            isFocusCycleRoot = true
            // Tab не заходит на флажки NULL: они ставятся щелчком или сочетанием «Установить NULL»
            focusTraversalPolicy = object : LayoutFocusTraversalPolicy() {
                override fun accept(c: Component): Boolean = super.accept(c) && !f.isSkippedInTab(c)
            }
            registerKeyboardAction({ close() }, KeyStroke.getKeyStroke("ESCAPE"), JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
            registerKeyboardAction({ submit() }, KeyStroke.getKeyStroke("ENTER"), JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
        }
        panel = p
        val l = PropertyChangeListener { e ->
            val c = e.newValue as? Component ?: return@PropertyChangeListener
            if (SwingUtilities.isDescendingFrom(c, p)) lastFocus = c
        }
        focusListener = l
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addPropertyChangeListener("permanentFocusOwner", l)
        if (parts == null) {
            val bl = tab.layout as BorderLayout
            parts = tab.components.map { it to bl.getConstraints(it) }
            tab.removeAll()
        }
        tab.add(p, BorderLayout.CENTER)
        tab.revalidate(); tab.repaint()
        SwingUtilities.invokeLater { f.focusFirst() }
    }

    private fun submit() {
        val f = form ?: return
        val values = f.values() ?: return
        historyKey?.let { RunHistory.add(it, values) }
        val accept = onSubmit
        close()
        accept?.invoke(values)
    }

    /** Закрывает форму без запуска (или после него) и возвращает вкладку в прежний вид. */
    fun close() {
        if (form == null) return
        form = null
        onSubmit = null
        focusListener?.let { KeyboardFocusManager.getCurrentKeyboardFocusManager().removePropertyChangeListener("permanentFocusOwner", it) }
        focusListener = null
        panel?.let { tab.remove(it) }
        panel = null
        parts?.forEach { (c, constraint) -> tab.add(c, constraint) }
        parts = null
        tab.revalidate(); tab.repaint()
        onClosed()
    }

    /** Вернуть фокус в элемент формы, где он был (при возврате на вкладку); false, если форма не открыта. */
    fun restoreFocus(): Boolean {
        val f = form ?: return false
        SwingUtilities.invokeLater {
            val c = lastFocus?.takeIf { it.isShowing && it.isEnabled }
            if (c != null) c.requestFocusInWindow() else f.focusFirst()
        }
        return true
    }
}
