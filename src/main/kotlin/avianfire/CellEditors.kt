package avianfire

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Container
import javax.swing.AbstractCellEditor
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.table.TableCellEditor

/**
 * Редактор ячейки по типу столбца: тот же ввод, что в форме добавления ([ValueInput]): число с фильтром знаков, дата с календарём,
 * время, логическое, текст с ограничением длины. Значение проверяется при подтверждении: недопустимое (например, «-» вместо числа)
 * не принимается, ячейка остаётся в правке с красной рамкой. Правка начинается двойным щелчком, Enter или F2.
 */
open class InputCellEditor(private val input: ValueInput, private val sqlType: Int) : AbstractCellEditor(), TableCellEditor {
    private var loading = false

    /** Когда правка началась от мыши: этот щелчок повторно доходит до компонентов редактора под курсором и не должен их нажимать. */
    protected var startedByMouseAt = 0L

    protected val panel = object : JPanel(BorderLayout()) {
        // таблица ставит фокус на редактор: он должен попасть в поле ввода
        override fun requestFocusInWindow(): Boolean = input.focusTarget.requestFocusInWindow()
    }.apply { add(input.component, BorderLayout.CENTER) }

    /** Таблица, в которой идёт правка: сочетание «Установить NULL» во время правки отменяет её и ставит NULL в ячейку. */
    private var editedTable: JTable? = null

    init {
        panel.registerKeyboardAction({
            val table = editedTable as? ZebraTable ?: return@registerKeyboardAction
            cancelCellEditing()
            table.requestFocusInWindow()
            table.hot[HotkeyAction.SET_NULL]?.invoke()
        }, Hotkeys.stroke(HotkeyAction.SET_NULL), javax.swing.JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
        fun hook(c: Component) {
            if (c is JTextField) c.addActionListener { stopCellEditing() }
            if (c is JComboBox<*>) c.addActionListener { if (!loading) stopCellEditing() }
            if (c is Container) c.components.forEach { hook(it) }
        }
        hook(input.component)
    }

    override fun isCellEditable(anEvent: java.util.EventObject?): Boolean {
        val mouse = anEvent as? java.awt.event.MouseEvent ?: return true
        if (mouse.clickCount < 2) return false
        startedByMouseAt = System.nanoTime()
        return true
    }

    override fun getTableCellEditorComponent(table: JTable, value: Any?, isSelected: Boolean, row: Int, column: Int): Component {
        editedTable = table
        loading = true
        try { input.text = valueText(value) } finally { loading = false }
        panel.border = null
        // весь текст выделен, а окно поля показывает его начало (иначе длинная дата уезжает к концу и начало не видно)
        (input.focusTarget as? JTextField)?.let { it.caretPosition = it.text.length; it.moveCaretPosition(0) }
        return panel
    }

    override fun getCellEditorValue(): Any = input.text

    override fun stopCellEditing(): Boolean {
        val valid = try { DataSupport.parse(input.text, sqlType); true } catch (_: Exception) { false }
        if (!valid) {
            panel.border = BorderFactory.createLineBorder(Color(0xC62828), 2)
            return false
        }
        return super.stopCellEditing()
    }
}

/**
 * Редактор ячейки для поля внешнего ключа: ввод по типу поля и кнопка «…», которая открывает выбор из связанной таблицы
 * (текущее значение уже выбрано в списке). После выбора правка подтверждается сразу.
 */
class ForeignKeyCellEditor(private val input: ValueInput, sqlType: Int, private val pick: (current: String) -> String?) : InputCellEditor(input, sqlType) {
    private val button = JButton("…").apply {
        isFocusable = false
        margin = java.awt.Insets(0, 6, 0, 6)
        addActionListener {
            if (System.nanoTime() - startedByMouseAt < 600_000_000L) return@addActionListener
            pick(input.text.trim())?.let { picked -> input.text = picked; stopCellEditing() }
        }
    }

    init { panel.add(button, BorderLayout.EAST) }
}

/**
 * Редактор ячейки текстового BLOB: правка (двойной щелчок, Enter или F2) открывает окно редактора с полным текстом, а сама ячейка
 * в правке не остаётся: пока текст читается из базы, в ней многоточие. [open] получает номер строки таблицы и вызывает [done], когда закончил.
 */
class BlobCellEditor(private val open: (viewRow: Int, done: () -> Unit) -> Unit) : AbstractCellEditor(), TableCellEditor {
    private val placeholder = javax.swing.JLabel("…").apply { isOpaque = true; border = BorderFactory.createEmptyBorder(0, 4, 0, 4) }

    override fun isCellEditable(anEvent: java.util.EventObject?): Boolean = when (anEvent) {
        null -> true
        is java.awt.event.MouseEvent -> anEvent.clickCount >= 2
        is java.awt.event.KeyEvent -> anEvent.keyCode == java.awt.event.KeyEvent.VK_F2 || anEvent.keyCode == java.awt.event.KeyEvent.VK_ENTER
        else -> false
    }

    override fun getTableCellEditorComponent(table: JTable, value: Any?, isSelected: Boolean, row: Int, column: Int): Component {
        placeholder.background = table.selectionBackground
        placeholder.foreground = table.selectionForeground
        javax.swing.SwingUtilities.invokeLater {
            open(row) {
                cancelCellEditing()
                // фокус возвращается в таблицу (иначе после окна приходится щёлкать по ней ещё раз)
                javax.swing.SwingUtilities.invokeLater { table.requestFocusInWindow() }
            }
        }
        return placeholder
    }

    override fun getCellEditorValue(): Any = ""
}
