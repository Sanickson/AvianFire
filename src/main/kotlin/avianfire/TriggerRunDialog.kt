package avianfire

import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import javax.swing.AbstractAction
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSeparator
import javax.swing.KeyStroke
import javax.swing.SwingUtilities

/**
 * Поле значения OLD или NEW с флажком NULL, как в форме параметров: флажок даёт NULL, без флажка пустое текстовое поле это пустая строка,
 * пустое поле другого типа (число, дата) тоже NULL. Флажок пропускается клавишей Tab (его ставят щелчком или сочетанием «Установить NULL»).
 */
class NullableField(val input: ValueInput) {
    val box = javax.swing.JCheckBox().apply { toolTipText = t("params.null.tip", Hotkeys.display(HotkeyAction.SET_NULL)) }
    private var active = true
    private var loading = false
    /** Введённое до того, как отметили NULL (поле при этом очищается): снятие флажка возвращает его. */
    private var saved = ""
    private val textual = input is TextInput || input is MemoInput

    val component = JPanel(BorderLayout(6, 0)).apply {
        isOpaque = false
        add(box, BorderLayout.WEST)
        add(input.component, BorderLayout.CENTER)
    }

    init {
        box.addActionListener { onBox() }
        // поле с NULL остаётся доступным: ввод значения сам снимает флажок (иначе форма с отмеченными NULL выглядела бы целиком серой)
        fun hook(c: Component) {
            if (c is javax.swing.text.JTextComponent) c.document.addDocumentListener(object : javax.swing.event.DocumentListener {
                override fun insertUpdate(e: javax.swing.event.DocumentEvent) = edited()
                override fun removeUpdate(e: javax.swing.event.DocumentEvent) = edited()
                override fun changedUpdate(e: javax.swing.event.DocumentEvent) = Unit
            })
            if (c is javax.swing.JComboBox<*>) c.addActionListener { edited() }
            if (c is Container) c.components.forEach { hook(it) }
        }
        hook(input.component)
    }

    private fun edited() { if (!loading && box.isSelected) box.isSelected = false }

    private fun onBox() {
        loading = true
        try {
            if (box.isSelected) { saved = input.text; input.text = "" }
            else if (input.text.isEmpty()) input.text = saved
        } finally { loading = false }
        if (!box.isSelected) input.focusTarget.requestFocusInWindow()
    }

    /** Значение для сервера: null это NULL. */
    var value: String?
        get() = if (box.isSelected) null else input.text.takeIf { it.isNotEmpty() || textual }
        set(v) {
            loading = true
            try { box.isSelected = v == null; input.text = v.orEmpty(); saved = "" } finally { loading = false }
        }

    /** Ничего не введено и NULL не отмечен. */
    val untouched: Boolean get() = !box.isSelected && input.text.isEmpty()

    /** Часть формы недоступна у этого события (у INSERT нет OLD, у DELETE нет NEW). */
    fun setActive(on: Boolean) {
        active = on
        box.isEnabled = on
        fun enable(c: Component, e: Boolean) { c.isEnabled = e; if (c is Container) c.components.forEach { enable(it, e) } }
        enable(input.component, on)
    }

    /** Сочетание «Установить NULL»: включает или выключает NULL, фокус остаётся в поле. */
    fun toggleNull() {
        if (!active) return
        box.isSelected = !box.isSelected
        onBox()
        input.focusTarget.requestFocusInWindow()
    }
}

/** Что подаётся триггеру при отладке: событие и значения полей строки (текст для сервера; null: NULL), ключ поля в верхнем регистре. */
class TriggerRun(val event: String, val old: Map<String, String?>, val new: Map<String, String?>)

/**
 * Форма запуска триггера для отладки: событие (если триггер на несколько), поля `OLD` и `NEW` в виде таблицы с вводом по типу поля.
 * `OLD` выбирается из строк таблицы (кнопка «Выбрать OLD»), `NEW` для изменения начинается копией `OLD`, а для вставки заполняется
 * умолчаниями полей, которые вычислил сервер. Доступны только те части, которые у события есть: у `INSERT` нет `OLD`, у `DELETE` нет `NEW`.
 */
object TriggerRunDialog {
    fun ask(
        owner: Component?, trigger: TriggerInfo, columns: List<ColumnInfo>, defaults: Map<String, String?>, store: RowStore, previous: TriggerRun?,
    ): TriggerRun? {
        val (dialog, result) = create(owner, trigger, columns, defaults, store, previous) ?: return null
        dialog.isVisible = true
        return result()
    }

    /** Окно формы без показа и функция, которая после его закрытия даёт введённое (null при отказе); отдельно для проверок. */
    internal fun create(
        owner: Component?, trigger: TriggerInfo, columns: List<ColumnInfo>, defaults: Map<String, String?>, store: RowStore, previous: TriggerRun?,
    ): Pair<JDialog, () -> TriggerRun?>? {
        val relation = trigger.relation ?: return null
        val fields = columns.filter { it.computedSource == null }
        val window = owner?.let { SwingUtilities.getWindowAncestor(it) ?: it as? java.awt.Window }
        val dialog = JDialog(Ui.modalOwner(window), t("trigger.run.title", trigger.name), java.awt.Dialog.ModalityType.APPLICATION_MODAL)
        val events = trigger.events
        val eventBox = JComboBox(events.toTypedArray()).apply { selectedItem = previous?.event?.takeIf { it in events } ?: events.first() }
        val oldInputs = fields.map { NullableField(valueInputFor(it)) }
        val newInputs = fields.map { NullableField(valueInputFor(it)) }
        var accepted = false

        fun fillNew(values: List<String?>) = newInputs.forEachIndexed { i, input -> input.value = values[i] }
        fun fillOld(values: List<String?>) = oldInputs.forEachIndexed { i, input -> input.value = values[i] }

        // кнопки в строке заголовков OLD и NEW; доступность по событию задаёт partsChanged
        val pickOldButton = JButton(t("trigger.run.pick"))
        val pickNewButton = JButton(t("trigger.run.pick"))
        val toNewButton = JButton("→").apply { toolTipText = t("trigger.run.toNew.tip"); margin = Insets(1, 8, 1, 8) }
        val toOldButton = JButton("←").apply { toolTipText = t("trigger.run.toOld.tip"); margin = Insets(1, 8, 1, 8) }
        var scrollToActive: () -> Unit = {}
        fun partsChanged(hasOld: Boolean, hasNew: Boolean) {
            pickOldButton.isEnabled = hasOld
            pickNewButton.isEnabled = hasNew
            // копировать между частями можно, когда есть обе (изменение)
            toNewButton.isEnabled = hasOld && hasNew
            toOldButton.isEnabled = hasOld && hasNew
            scrollToActive()
        }

        fun syncEvent() {
            val event = eventBox.selectedItem as String
            val hasOld = event != "INSERT"
            val hasNew = event != "DELETE"
            oldInputs.forEach { it.setActive(hasOld) }
            newInputs.forEach { it.setActive(hasNew) }
            partsChanged(hasOld, hasNew)
            // вставка: пустую строку NEW заполняют умолчания полей, посчитанные сервером; у поля без умолчания отмечен NULL
            if (event == "INSERT" && newInputs.all { it.untouched }) fillNew(fields.map { defaults[it.name.uppercase()] })
        }

        // прежние значения того же запуска
        if (previous != null) {
            fields.forEachIndexed { i, c ->
                oldInputs[i].value = previous.old[c.name.uppercase()]
                newInputs[i].value = previous.new[c.name.uppercase()]
            }
        }

        /** Строка из таблицы базы: значения (null это NULL) в порядке полей формы; null, если пользователь отказался. */
        fun pickRow(): List<String?>? {
            val row = RowPicker.pickRow(dialog, store, relation) ?: return null
            return fields.map { c -> row[c.name.uppercase()]?.let { valueText(it) } }
        }
        // после окна выбора фокус вернулся бы неизвестно куда: ставим его в первое доступное поле той части, куда подставили значения
        fun focusFirst(inputs: List<NullableField>) {
            SwingUtilities.invokeLater { SwingUtilities.invokeLater {
                inputs.firstOrNull { it.input.component.isEnabled }?.input?.focusTarget?.requestFocusInWindow()
            } }
        }
        pickOldButton.addActionListener {
            val texts = pickRow() ?: return@addActionListener focusFirst(oldInputs)
            fillOld(texts)
            // у изменения NEW начинается копией выбранной строки
            if ((eventBox.selectedItem as String) == "UPDATE") fillNew(texts)
            focusFirst(oldInputs)
        }
        pickNewButton.addActionListener { pickRow()?.let { fillNew(it); focusFirst(newInputs) } ?: focusFirst(newInputs) }
        toNewButton.addActionListener { fillNew(oldInputs.map { it.value }); focusFirst(newInputs) }
        toOldButton.addActionListener { fillOld(newInputs.map { it.value }); focusFirst(oldInputs) }

        eventBox.addActionListener { syncEvent() }

        // событие стоит в левом верхнем углу, над именами полей (там иначе пустое место); заголовки OLD и NEW с кнопкой выбора слева и стрелкой копирования справа,
        // стрелка у правого края своего столбца, по правому краю полей под ней
        val eventPanel = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { isOpaque = false; add(JLabel(t("trigger.run.event"))); add(eventBox) }
        fun heading(text: String, tip: String, button: JButton, arrow: JButton) = JPanel(BorderLayout(8, 0)).apply {
            isOpaque = false
            add(JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
                isOpaque = false
                add(JLabel(text).apply { font = font.deriveFont(java.awt.Font.BOLD); toolTipText = tip })
                add(button)
            }, BorderLayout.WEST)
            add(arrow, BorderLayout.EAST)
        }
        val oldHeading = heading("OLD", t("trigger.run.old.tip"), pickOldButton, toNewButton)
        val newHeading = heading("NEW", t("trigger.run.new.tip"), pickNewButton, toOldButton)
        val headingHeight = maxOf(oldHeading.preferredSize.height, newHeading.preferredSize.height, eventPanel.preferredSize.height)
        listOf(oldHeading, newHeading).forEach { it.preferredSize = Dimension(it.preferredSize.width, headingHeight) }
        val grid = JPanel(GridBagLayout()).apply { border = BorderFactory.createEmptyBorder(6, 8, 6, 12) }
        val names = JPanel(GridBagLayout()).apply { border = BorderFactory.createEmptyBorder(6, 12, 6, 0) }
        fun cell(x: Int, y: Int, c: Component, stretch: Boolean) =
            grid.add(c, GridBagConstraints().apply { gridx = x; gridy = y; anchor = GridBagConstraints.WEST; if (stretch) { fill = GridBagConstraints.HORIZONTAL; weightx = 1.0 }; insets = Insets(3, 0, 3, 8) })
        fun nameCell(y: Int, c: JComponent, rowHeight: Int) =
            names.add(c, GridBagConstraints().apply { gridx = 0; gridy = y; anchor = GridBagConstraints.WEST; ipady = (rowHeight - c.preferredSize.height).coerceAtLeast(0); insets = Insets(3, 0, 3, 12) })
        cell(0, 0, oldHeading, true)
        cell(1, 0, newHeading, true)
        nameCell(0, eventPanel, headingHeight)
        fields.forEachIndexed { i, c ->
            cell(0, i + 1, oldInputs[i].component, true)
            cell(1, i + 1, newInputs[i].component, true)
            nameCell(i + 1, JLabel("${c.name}  (${c.declaredType.replace(Regex("\\s+SEGMENT SIZE \\d+", RegexOption.IGNORE_CASE), "")})"), maxOf(oldInputs[i].component.preferredSize.height, newInputs[i].component.preferredSize.height))
        }
        val scroll = JScrollPane(grid, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED).apply {
            border = BorderFactory.createEmptyBorder()
            verticalScrollBar.unitIncrement = 24
            horizontalScrollBar.unitIncrement = 24
            setRowHeaderView(names.apply { border = BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 0, 0, 1, java.awt.Color(0xD5DAE1)), border) })
        }
        // нужная часть на виду: у вставки есть только NEW (прокрутка вправо), у удаления только OLD (влево), у изменения с начала
        scrollToActive = {
            SwingUtilities.invokeLater { SwingUtilities.invokeLater {
                val bar = scroll.horizontalScrollBar
                val event = eventBox.selectedItem as String
                bar.value = if (event == "INSERT") bar.maximum else 0
            } }
        }
        val ok = JButton(t("trigger.run.start")).apply { addActionListener { accepted = true; dialog.dispose() } }
        val cancel = JButton(t("common.cancel")).apply { addActionListener { dialog.dispose() } }
        dialog.contentPane.layout = BorderLayout()
        dialog.contentPane.add(scroll, BorderLayout.CENTER)
        dialog.contentPane.add(JPanel(BorderLayout()).apply {
            add(JSeparator(), BorderLayout.NORTH)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 8, 8)).apply { add(ok); add(cancel) }, BorderLayout.CENTER)
        }, BorderLayout.SOUTH)
        dialog.rootPane.defaultButton = ok
        dialog.rootPane.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(Hotkeys.stroke(HotkeyAction.SET_NULL), "setNull")
        dialog.rootPane.actionMap.put("setNull", object : AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent) {
                val owner = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner ?: return
                (oldInputs + newInputs).firstOrNull { SwingUtilities.isDescendingFrom(owner, it.component) }?.toggleNull()
            }
        })
        // Tab не заходит на флажки NULL: они ставятся щелчком или сочетанием «Установить NULL»
        dialog.focusTraversalPolicy = object : javax.swing.LayoutFocusTraversalPolicy() {
            override fun accept(c: Component): Boolean = super.accept(c) && (oldInputs + newInputs).none { it.box === c }
        }
        dialog.rootPane.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), "close")
        dialog.rootPane.actionMap.put("close", object : AbstractAction() { override fun actionPerformed(e: java.awt.event.ActionEvent) = dialog.dispose() })
        val screen = java.awt.Toolkit.getDefaultToolkit().screenSize
        // ширина по содержимому (поля OLD и NEW с флажками целиком, без горизонтальной прокрутки), но не шире 90% экрана
        val width = minOf((names.preferredSize.width + grid.preferredSize.width + 60).coerceAtLeast(820), (screen.width * 0.9).toInt())
        syncEvent()
        dialog.setSize(width, minOf(720, (window?.height ?: 720) - 40, 120 + fields.size * 42).coerceAtLeast(300))
        dialog.setLocationRelativeTo(window)
        // фокус в первое доступное поле значения, как в окне параметров процедуры
        dialog.addWindowListener(object : java.awt.event.WindowAdapter() {
            override fun windowOpened(e: java.awt.event.WindowEvent) {
                SwingUtilities.invokeLater {
                    (newInputs + oldInputs).firstOrNull { it.input.component.isEnabled }?.input?.focusTarget?.requestFocusInWindow()
                    scrollToActive()
                }
            }
        })
        return dialog to {
            if (!accepted) null else {
                val event = eventBox.selectedItem as String
                fun texts(inputs: List<NullableField>, use: Boolean) = fields.mapIndexed { i, c -> c.name.uppercase() to (if (use) inputs[i].value else null) }.toMap()
                TriggerRun(event, texts(oldInputs, event != "INSERT"), texts(newInputs, event != "DELETE"))
            }
        }
    }

    /** Значения по умолчанию для вставки: умолчания полей (в том числе доменные) вычисляет сервер, чего он не смог, остаётся пустым. */
    fun serverDefaults(c: java.sql.Connection, relation: String): Map<String, String?> {
        val sources = c.prepareStatement(
            "select rf.rdb\$field_name, coalesce(rf.rdb\$default_source, f.rdb\$default_source) from rdb\$relation_fields rf " +
                "join rdb\$fields f on f.rdb\$field_name = rf.rdb\$field_source where rf.rdb\$relation_name = ?",
        ).use { ps ->
            ps.setString(1, relation)
            ps.executeQuery().use { rs ->
                val out = LinkedHashMap<String, String>()
                while (rs.next()) rs.getString(2)?.let { out[rs.getString(1).trim().uppercase()] = it }
                out
            }
        }
        val prefix = Regex("^\\s*(DEFAULT\\b|=)\\s*", RegexOption.IGNORE_CASE)
        return sources.mapValues { (_, source) ->
            val expression = source.replace(prefix, "").trim()
            if (expression.isEmpty()) null else runCatching {
                c.createStatement().use { st -> st.executeQuery("select $expression from rdb\$database").use { rs -> if (rs.next()) valueText(ResultCursor.cell(rs.getObject(1))).takeIf { it.isNotEmpty() } else null } }
            }.getOrNull()
        }
    }
}
