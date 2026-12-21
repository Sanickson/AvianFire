package avianfire

import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import javax.swing.DefaultCellEditor
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.JTextField

/** Скрипт `CREATE TABLE` по описанию полей. */
object TableScript {
    /** [relationType]: 0 обычная, 4 и 5 глобальные временные (как в [Ddl.createTable]). Неполное описание даёт [IllegalArgumentException]. */
    fun create(name: String, relationType: Int, fields: List<FieldSpec>, description: String, names: NameTemplates = NameTemplates()): String {
        val table = name.trim()
        require(table.isNotEmpty()) { t("table.new.nameRequired") }
        require(fields.isNotEmpty()) { t("table.new.fieldsRequired") }
        require(fields.none { it.name.isBlank() }) { t("table.new.fieldNameRequired") }
        fields.groupBy { it.name.uppercase() }.entries.firstOrNull { it.value.size > 1 }?.let { throw IllegalArgumentException(t("table.new.duplicate", it.value.first().name)) }
        val q = quoteIdentifier(table)
        val lines = fields.map { FieldScript.columnDef(it) }.toMutableList()
        val pk = fields.filter { it.primaryKey }
        if (pk.isNotEmpty()) lines += "CONSTRAINT ${quoteIdentifier(NameTemplates.name(names.primaryKeyTemplate, table, pk.map { it.name }).take(31))} PRIMARY KEY (${pk.joinToString(", ") { quoteIdentifier(it.name) }})"
        val head = if (relationType >= 4) "CREATE GLOBAL TEMPORARY TABLE" else "CREATE TABLE"
        val tail = when (relationType) { 4 -> "\nON COMMIT PRESERVE ROWS"; 5 -> "\nON COMMIT DELETE ROWS"; else -> "" }
        return buildString {
            append("$head $q (\n").append(lines.joinToString(",\n") { "    $it" }).append("\n)$tail;\n")
            if (description.isNotBlank()) append(Ddl.commentOn("TABLE $q", description.trim()))
            fields.filter { it.description.isNotBlank() }.forEach { append(Ddl.commentOn("COLUMN $q.${quoteIdentifier(it.name)}", it.description.trim())) }
        }
    }
}

/** Редактор имени поля: заготовка вида NEW_FIELD выделяется целиком, чтобы её можно было сразу заменить вводом. */
private class NameEditor : DefaultCellEditor(JTextField()) {
    private val placeholder = Regex("NEW_FIELD\\d*")

    override fun getTableCellEditorComponent(table: JTable, value: Any?, isSelected: Boolean, row: Int, column: Int): Component {
        val c = super.getTableCellEditorComponent(table, value, isSelected, row, column)
        if (value is String && placeholder.matches(value)) (c as JTextField).selectAll()
        return c
    }
}

/** Вкладка «Форма» диалога создания таблицы: имя, вид, описание и таблица полей, в которой всё правится прямо в ячейках. */
class TableCreateForm(
    private val data: FieldDialogData,
    template: List<FieldRow> = emptyList(),
    private val names: NameTemplates = NameTemplates(),
    private val onSaveTemplate: (List<FieldRow>) -> Unit = {},
) {
    /** Имя таблицы пустое: о том, как её назвать, пользователь уже знает. */
    val nameField = JTextField(30)
    private val kindBox = JComboBox(arrayOf(t("table.new.regular"), t("table.type.gttPreserve"), t("table.type.gttDelete")))
    private val descriptionField = JTextField(30)
    private val model = FieldRowModel(data.domains.associateBy { it.name })
    private val table = ZebraTable(model).apply {
        fillsViewportHeight = true
        autoResizeMode = JTable.AUTO_RESIZE_OFF
        rowHeight = 24
    }

    init {
        fun combo(items: List<String>, editable: Boolean = false) = DefaultCellEditor(JComboBox(items.toTypedArray()).apply { isEditable = editable })
        val columns = table.columnModel
        columns.getColumn(2).cellEditor = NameEditor()
        columns.getColumn(FieldRowModel.COL_TYPE).cellEditor = combo(ParamTypes.baseTypes)
        columns.getColumn(FieldRowModel.COL_DOMAIN).cellEditor = RefPickerEditor(
            {},
            object : RefSource {
                override fun domains() = data.domains
                override fun tables() = emptyList<String>()
                override fun tableDescription(table: String) = ""
                override fun columns(table: String, done: (List<ColumnInfo>) -> Unit) = done(emptyList())
            },
            domainsOnly = true,
        )
        columns.getColumn(FieldRowModel.COL_SUBTYPE).cellEditor = combo(listOf("", "TEXT", "BINARY"), editable = true)
        columns.getColumn(FieldRowModel.COL_CHARSET).cellEditor = combo(listOf("") + data.charsets, editable = true)
        columns.getColumn(FieldRowModel.COL_COLLATE).cellEditor = combo(listOf("") + data.collations.values.flatten().sorted(), editable = true)
        loadTemplate(template)
        fit()
        installArrowKeys()
        table.hot = mapOf(HotkeyAction.ITEM_ADD to { add() }, HotkeyAction.ITEM_DELETE to { remove() }, HotkeyAction.ITEM_UP to { move(-1) }, HotkeyAction.ITEM_DOWN to { move(1) })
        table.menu = { row ->
            listOfNotNull(
                Ui.item(t("action.add"), HotkeyAction.ITEM_ADD) { add() },
                if (row >= 0) Ui.item(t("action.delete"), HotkeyAction.ITEM_DELETE) { remove() } else null,
                if (row >= 0) Ui.item(t("menu.moveUp"), HotkeyAction.ITEM_UP) { move(-1) } else null,
                if (row >= 0) Ui.item(t("menu.moveDown"), HotkeyAction.ITEM_DOWN) { move(1) } else null,
            )
        }
    }

    val component: JComponent = JPanel(BorderLayout(0, 8)).apply {
        add(Forms.grid(t("col.name") to nameField, t("table.new.kind") to kindBox, t("col.description") to descriptionField), BorderLayout.NORTH)
        add(
            JPanel(BorderLayout()).apply {
                add(
                    Ui.buttons(
                        Ui.hotButton(t("action.add"), HotkeyAction.ITEM_ADD) { add() },
                        Ui.hotButton(t("action.delete"), HotkeyAction.ITEM_DELETE) { remove() },
                        Ui.iconButton("up", t("menu.moveUp"), HotkeyAction.ITEM_UP) { move(-1) },
                        Ui.iconButton("down", t("menu.moveDown"), HotkeyAction.ITEM_DOWN) { move(1) },
                        Ui.button(t("table.template.save")) { saveTemplate() },
                        Ui.button(t("table.template.reset")) { resetTemplate() },
                    ),
                    BorderLayout.NORTH,
                )
                add(JScrollPane(table).apply { preferredSize = Dimension(900, 260) }, BorderLayout.CENTER)
            },
            BorderLayout.CENTER,
        )
    }

    /** Начальные поля: шаблон базы или одно поле ID. Домен, которого нет в этой базе, убирается (остаётся его тип). */
    private fun loadTemplate(template: List<FieldRow>) {
        val known = data.domains.map { it.name }.toSet()
        val rows = template.map { it.copy().apply { if (domain.isNotBlank() && domain !in known) domain = "" } }
        (rows.ifEmpty { listOf(FieldRow("ID", pk = true, notNull = true)) }).forEach { model.add(it) }
    }

    private fun saveTemplate() {
        stopEditing()
        onSaveTemplate(model.rows.map { it.copy() })
        javax.swing.JOptionPane.showMessageDialog(component, t("table.template.saved"), t("table.template.save"), javax.swing.JOptionPane.INFORMATION_MESSAGE)
    }

    private fun resetTemplate() {
        if (javax.swing.JOptionPane.showConfirmDialog(component, t("table.template.resetConfirm"), t("table.template.reset"), javax.swing.JOptionPane.OK_CANCEL_OPTION) != javax.swing.JOptionPane.OK_OPTION) return
        stopEditing()
        onSaveTemplate(emptyList())
        while (model.rowCount > 0) model.removeAt(0)
        loadTemplate(emptyList())
        fit()
    }

    /** Скрипт по форме; незавершённая правка ячейки сначала применяется. */
    fun script(): String {
        stopEditing()
        return TableScript.create(nameField.text, intArrayOf(0, 4, 5)[kindBox.selectedIndex.coerceAtLeast(0)], model.specs(), descriptionField.text, names)
    }

    private fun stopEditing() { if (table.isEditing) table.cellEditor.stopCellEditing() }

    private fun fit() = Ui.fitColumns(table, maxWidth = 240, capToHeader = setOf(0, 1, 10, 14))

    /** Имя нового поля, не занятое другими полями: NEW_FIELD, NEW_FIELD1, ... */
    private fun newFieldName(): String {
        val used = model.rows.map { it.name.uppercase() }.toSet()
        return generateSequence(0) { it + 1 }.map { if (it == 0) "NEW_FIELD" else "NEW_FIELD$it" }.first { it !in used }
    }

    private fun add() {
        stopEditing()
        model.add(FieldRow(newFieldName()))
        fit()
        table.startEditing(model.rowCount - 1, 2)
    }

    /** Строка, добавленная стрелкой вниз с последней строки, и её значения на момент добавления. */
    private var autoRow: FieldRow? = null
    private var autoState: List<Any> = emptyList()

    /**
     * Стрелка вниз на последней строке добавляет новую (как кнопка «Добавить»); стрелка вверх на такой строке, если её не правили,
     * удаляет её. Во время правки ячейки стрелки работают как обычно.
     */
    private fun installArrowKeys() {
        val down = table.actionMap.get("selectNextRow")
        val up = table.actionMap.get("selectPreviousRow")
        fun column() = table.columnModel.selectionModel.leadSelectionIndex.coerceIn(0, table.columnCount - 1)
        table.actionMap.put("selectNextRow", object : javax.swing.AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent) {
                if (!table.isEditing && table.selectedRow >= 0 && table.selectedRow == model.rowCount - 1) {
                    val row = FieldRow(newFieldName())
                    model.add(row)
                    autoRow = row
                    autoState = row.state()
                    fit()
                    table.changeSelection(model.rowCount - 1, column(), false, false)
                } else {
                    down.actionPerformed(e)
                }
            }
        })
        table.actionMap.put("selectPreviousRow", object : javax.swing.AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent) {
                val row = table.selectedRow
                val auto = autoRow
                if (!table.isEditing && auto != null && row in model.rows.indices && model.rows[row] === auto && auto.state() == autoState && row > 0) {
                    val col = column()
                    model.removeAt(row)
                    autoRow = null
                    table.changeSelection(row - 1, col, false, false)
                } else {
                    up.actionPerformed(e)
                }
            }
        })
    }

    private fun remove() {
        stopEditing()
        val row = table.selectedRow.takeIf { it >= 0 } ?: return
        model.removeAt(row)
        if (model.rowCount > 0) table.setRowSelectionInterval(minOf(row, model.rowCount - 1), minOf(row, model.rowCount - 1))
    }

    private fun move(delta: Int) {
        stopEditing()
        val row = table.selectedRow.takeIf { it >= 0 } ?: return
        val target = model.move(row, delta)
        table.setRowSelectionInterval(target, target)
    }
}
