package avianfire

import avianfire.debug.normalizeName
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTable

/**
 * Форма ввода параметров процедуры или функции: таблица «имя, тип, NULL, значение» и ниже история запусков (по объекту базы, общая
 * для диалога и вкладки «Запуск»). Выбор строки истории подставляет значения, двойной щелчок и Enter в поле вызывают [onSubmit].
 */
class ParamForm(
    private val window: Component?,
    private val title: String,
    private val params: List<ParamInfo>,
    preset: List<String?>?,
    private val historyKey: String?,
    /** Переменные вызывающей процедуры: одноимённые параметры получают их значения, у каждого параметра есть кнопка выбора из них. */
    private val sources: List<ParamSource> = emptyList(),
    /** Вычисленные значения по умолчанию, заданные выражением (`current_date`…), по имени параметра. */
    private val resolved: Map<String, String?> = emptyMap(),
    /** Значения параметров (по номеру), которые уже известны вызывающему: константы и переменные из вызова в запросе. */
    private val known: Map<Int, String?> = emptyMap(),
    private val onSubmit: () -> Unit,
) {
    private class Row(val info: ParamInfo, val editor: ParamEditor, val nullBox: JCheckBox)

    private val rows = ArrayList<Row>()
    private val form = JPanel(GridBagLayout())
    private var history: List<RunEntry> = emptyList()
    private val historyModel = ReadOnlyModel(listOf(t("params.time")) + params.map { it.name })
    private val historyTable = Ui.table(historyModel).apply { autoResizeMode = JTable.AUTO_RESIZE_OFF }
    private var applyingHistory = false

    /** Значение по умолчанию из объявления параметра (`= 5`, `DEFAULT 'a'`); null, если его нет или оно NULL. */
    private fun defaultValue(source: String?): String? {
        val text = source?.trim()?.replace(Regex("^(=|(?i:default))\\s*"), "")?.trim() ?: return null
        if (text.isEmpty() || text.equals("NULL", true)) return null
        return if (text.length >= 2 && text.startsWith("'") && text.endsWith("'")) text.substring(1, text.length - 1).replace("''", "'") else text
    }

    private fun place(c: Component, x: Int, y: Int, weightx: Double = 0.0, fill: Int = GridBagConstraints.NONE) =
        form.add(c, GridBagConstraints().apply { gridx = x; gridy = y; this.weightx = weightx; anchor = GridBagConstraints.WEST; this.fill = fill; insets = Insets(3, 8, 3, 8) })

    /** Вся форма: параметры сверху, история снизу. */
    val component: JComponent

    /** Флажок NULL пропускается клавишей Tab (его ставят щелчком или сочетанием «Установить NULL»); окно подключает это к своей политике фокуса. */
    fun isSkippedInTab(c: Component): Boolean = rows.any { it.nullBox === c }

    /** Строка, в которой сейчас фокус (в поле значения или на флажке). */
    private fun focusedRow(): Row? {
        val owner = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner ?: return null
        return rows.firstOrNull { r -> r.nullBox === owner || r.editor.inputs().any { it === owner || javax.swing.SwingUtilities.isDescendingFrom(owner, it) } }
    }

    /** «Установить NULL»: у параметра с фокусом включает или выключает NULL; после включения фокус остаётся на строке (на флажке), чтобы то же сочетание вернуло значение. */
    private fun toggleNull() {
        val row = focusedRow() ?: return
        if (row.nullBox.isSelected) {
            row.nullBox.isSelected = false
            row.editor.component.isEnabled = true
            row.editor.focus()
        } else {
            row.nullBox.isSelected = true
            row.editor.component.isEnabled = false
            row.nullBox.requestFocusInWindow()
        }
    }

    init {
        listOf(t("col.name"), t("col.type"), "NULL", t("debug.col.value")).forEachIndexed { x, heading ->
            place(JLabel(heading).apply { font = font.deriveFont(Font.BOLD); foreground = Color.GRAY }, x, 0, if (x == 3 && sources.isEmpty()) 1.0 else 0.0)
        }
        params.forEachIndexed { i, p ->
            val editor = ParamEditor(p.input ?: InputSpec(ValueKind.TEXT))
            val nullBox = JCheckBox().apply { toolTipText = t("params.null.tip", Hotkeys.display(HotkeyAction.SET_NULL)) }
            val presetValue = preset?.getOrNull(i)
            // порядок: значение одноимённой переменной вызывающей процедуры, затем введённое раньше, затем значение по умолчанию
            val match = sources.firstOrNull { normalizeName(it.name) == normalizeName(p.name) }
            val expression = ParamValues.isExpression(p.defaultSource)
            val declaredNull = ParamValues.defaultText(p.defaultSource).equals("NULL", true)
            val value: String?
            val useNull: Boolean
            when {
                known.containsKey(i) -> { value = known[i]; useNull = known[i] == null }
                match != null -> { value = match.value; useNull = match.value == null }
                preset != null -> { value = presetValue; useNull = presetValue == null }
                expression -> { value = resolved[p.name]; useNull = resolved.containsKey(p.name) && resolved[p.name] == null }
                else -> { value = defaultValue(p.defaultSource); useNull = declaredNull }
            }
            value?.let { editor.setValue(it) }
            nullBox.isSelected = useNull
            editor.component.isEnabled = !useNull
            nullBox.addActionListener { editor.component.isEnabled = !nullBox.isSelected; if (!nullBox.isSelected) editor.focus() }
            editor.onEdited { if (nullBox.isSelected) { nullBox.isSelected = false; editor.component.isEnabled = true } }
            editor.onEnter { onSubmit() }
            rows += Row(p, editor, nullBox)
            val y = i + 1
            place(JLabel(p.name).apply { font = font.deriveFont(Font.BOLD) }, 0, y)
            place(JLabel(p.realType ?: p.typeText).apply { foreground = Color.GRAY }, 1, y)
            place(nullBox, 2, y)
            place(editor.component, 3, y, if (sources.isEmpty()) 1.0 else 0.0)
            if (sources.isNotEmpty()) {
                val pick = JButton("▾").apply {
                    toolTipText = t("params.pickVariable.tip")
                    margin = Insets(0, 6, 0, 6)
                    addActionListener {
                        VariablePicker.pick(window, sources, p.name)?.let { src ->
                            if (src.value == null) { nullBox.isSelected = true; editor.component.isEnabled = false }
                            else { editor.setValue(src.value); nullBox.isSelected = false; editor.component.isEnabled = true }
                        }
                    }
                }
                place(pick, 4, y, 1.0)
            }
        }
        historyTable.selectionModel.addListSelectionListener {
            if (!it.valueIsAdjusting && !applyingHistory) Ui.selectedModelRow(historyTable).takeIf { r -> r >= 0 }?.let { r -> history.getOrNull(r)?.let { e -> apply(e.values) } }
        }
        historyTable.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) { if (e.clickCount == 2 && historyTable.rowAtPoint(e.point) >= 0) onSubmit() }
        })
        refreshHistory()
        val historyPanel = JPanel(BorderLayout()).apply {
            add(JLabel(t("params.history")).apply { font = font.deriveFont(Font.BOLD); border = BorderFactory.createEmptyBorder(4, 8, 4, 8) }, BorderLayout.NORTH)
            add(JScrollPane(historyTable), BorderLayout.CENTER)
            preferredSize = Dimension(600, 160)
        }
        component = JPanel(BorderLayout()).apply {
            add(JScrollPane(JPanel(BorderLayout()).apply { add(form, BorderLayout.NORTH) }), BorderLayout.CENTER)
            add(historyPanel, BorderLayout.SOUTH)
            registerKeyboardAction({ toggleNull() }, Hotkeys.stroke(HotkeyAction.SET_NULL), JComponent.WHEN_IN_FOCUSED_WINDOW)
        }
    }

    /** Подставляет значения (null это NULL). */
    fun apply(values: List<String?>) = rows.forEachIndexed { i, row ->
        val v = values.getOrNull(i)
        if (v == null) { row.nullBox.isSelected = true; row.editor.component.isEnabled = false } else {
            row.editor.setValue(v); row.nullBox.isSelected = false; row.editor.component.isEnabled = true
        }
    }

    /** Перечитывает историю запусков из хранилища. */
    fun refreshHistory() {
        history = historyKey?.let { RunHistory.list(it) }.orEmpty()
        applyingHistory = true
        historyModel.rows = history.map { e -> listOf<Any?>(e.label().substringBefore("   ")) + params.indices.map { i -> e.values.getOrNull(i) ?: "NULL" } }
        applyingHistory = false
        if (history.isNotEmpty()) Ui.fitColumns(historyTable, maxWidth = 220)
    }

    /** Значения по порядку параметров (NULL как null) или null, если значение не прошло проверку (об этом сообщено пользователю). */
    fun values(): List<String?>? {
        val values = ArrayList<String?>()
        for (row in rows) {
            if (row.nullBox.isSelected || row.editor.isEmpty()) { values += null; continue }
            val error = row.editor.validate()
            if (error != null) {
                JOptionPane.showMessageDialog(window, row.info.name + ": " + error, title, JOptionPane.WARNING_MESSAGE)
                row.editor.focus()
                return null
            }
            values += row.editor.sqlValue()
        }
        return values
    }

    fun focusFirst() { rows.firstOrNull()?.editor?.focus() }
}
