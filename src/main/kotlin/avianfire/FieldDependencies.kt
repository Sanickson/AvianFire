package avianfire

import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.BorderFactory
import javax.swing.JCheckBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JRadioButtonMenuItem
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.RowFilter
import javax.swing.SwingConstants
import javax.swing.Timer
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.TableRowSorter

/** Строка списка «Объекты, использующие поле»; [kind] null, если объект нельзя открыть в редакторе. [category] нужна фильтру по типу. */
class FieldDepRow(
    val kind: Kind?, val name: String, val type: String, val ops: String, val es: Boolean = false,
    val icon: javax.swing.Icon? = kind?.let { Icons.of(it) },
    val category: String = type,
    /** Для ключей: таблица, которой принадлежит ограничение. */
    val owner: String? = null,
) {
    var checked = false

    /** Процедуру и триггер можно временно отключить ([DisabledObjects]). */
    val canDisable get() = kind == Kind.PROCEDURES || kind == Kind.TRIGGERS

    override fun toString() = name
}

private const val COL_CHECK = 0
private const val COL_NAME = 1
private const val COL_TYPE = 2
private const val COL_ES = 6

private class DepNameRenderer : DefaultTableCellRenderer() {
    override fun getTableCellRendererComponent(table: JTable, value: Any?, selected: Boolean, focus: Boolean, row: Int, column: Int): java.awt.Component {
        super.getTableCellRendererComponent(table, value, selected, focus, row, column)
        icon = (value as? FieldDepRow)?.icon
        iconTextGap = 6
        return this
    }
}

private class FieldDepModel : AbstractTableModel() {
    private val names = listOf("", t("col.object"), t("col.type"), "S", "U", "I", "ES")
    var rows: List<FieldDepRow> = emptyList()
        set(value) { field = value; fireTableDataChanged() }

    override fun getRowCount() = rows.size
    override fun getColumnCount() = names.size
    override fun getColumnName(column: Int) = names[column]
    override fun getColumnClass(c: Int): Class<*> = when (c) {
        COL_CHECK, 3, 4, 5, COL_ES -> Boolean::class.javaObjectType
        COL_NAME -> FieldDepRow::class.java
        else -> String::class.java
    }

    override fun isCellEditable(row: Int, column: Int) = column == COL_CHECK

    override fun setValueAt(value: Any?, row: Int, column: Int) {
        if (column != COL_CHECK) return
        rows[row].checked = value == true
        fireTableRowsUpdated(row, row)
    }

    override fun getValueAt(row: Int, column: Int): Any? {
        val r = rows[row]
        return when (column) {
            COL_CHECK -> r.checked
            COL_NAME -> r
            COL_TYPE -> r.type
            3 -> "S" in r.ops
            4 -> "U" in r.ops
            5 -> "I" in r.ops
            else -> r.es
        }
    }
}

/** Одна строка под списком: итоги по видимым строкам (сколько объектов выбирают, обновляют, вставляют поле, найдено в ES). */
private class FooterModel(private val summary: () -> List<String>) : AbstractTableModel() {
    override fun getRowCount() = 1
    override fun getColumnCount() = 7
    override fun getValueAt(row: Int, column: Int): Any? = summary().getOrNull(column) ?: ""
}

private val operationLetters = "SUI"

/**
 * Панель под таблицей полей: объекты, использующие выбранное поле (триггеры, процедуры, представления, ключи, индексы).
 * Список перестраивается при смене поля; панель сворачивается, пока зависимости не нужны (тогда запросы не выполняются).
 * Отмеченные галочкой процедуры и триггеры можно закомментировать ([DisabledObjects]), по заголовку «Объект» фильтр по типу.
 */
class FieldDependenciesPanel(private val ctx: TableContext) : JPanel(BorderLayout()) {
    private val model = FieldDepModel()
    private val table = Ui.table(model)
    private val sorter get() = table.rowSorter as TableRowSorter<*>
    private val footer = JTable(FooterModel { summary() }, table.columnModel)
    private val title = JLabel()
    private val status = JLabel(" ")
    private val esBox = JCheckBox(t("deps.es")).apply { toolTipText = t("deps.es.tip"); isSelected = rememberedEs }
    @Volatile private var esObjects: List<Triple<Int, String, String>>? = null
    private val content = JPanel(BorderLayout())
    private var rows: List<FieldDepRow> = emptyList()
    private var field: String? = null
    private var generation = 0
    private var typeFilter: String? = null
    private val delay = Timer(400) { load() }.apply { isRepeats = false }

    /** Вызывается после сворачивания и раскрытия: раздел перекладывает панель. */
    var onToggle: () -> Unit = {}

    /** Раскрыта ли панель; запоминается на время работы приложения. */
    var open: Boolean = remembered
        set(value) {
            field = value
            remembered = value
            content.isVisible = value
            esBox.isVisible = value
            updateTitle()
            if (value) schedule()
            onToggle()
        }

    init {
        val scroll = JScrollPane(table, JScrollPane.VERTICAL_SCROLLBAR_ALWAYS, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER)
        content.add(scroll, BorderLayout.CENTER)
        footer.apply {
            tableHeader = null
            isEnabled = false
            rowSelectionAllowed = false
            showHorizontalLines = false
            setDefaultRenderer(Any::class.java, DefaultTableCellRenderer().apply { horizontalAlignment = SwingConstants.CENTER; font = font.deriveFont(java.awt.Font.BOLD) })
        }
        content.add(
            JPanel(BorderLayout()).apply {
                border = BorderFactory.createMatteBorder(1, 0, 0, 0, table.gridColor)
                add(footer, BorderLayout.CENTER)
                add(javax.swing.Box.createHorizontalStrut(scroll.verticalScrollBar.preferredSize.width), BorderLayout.EAST)
            },
            BorderLayout.SOUTH,
        )
        val columns = table.columnModel
        columns.getColumn(COL_CHECK).apply { minWidth = 28; maxWidth = 28; preferredWidth = 28; headerValue = "☑" }
        columns.getColumn(COL_NAME).apply { cellRenderer = DepNameRenderer(); preferredWidth = 300 }
        columns.getColumn(COL_TYPE).preferredWidth = 220
        for (c in 3..COL_ES) columns.getColumn(c).apply { preferredWidth = 60; maxWidth = 80 }
        sorter.setSortable(COL_CHECK, false)
        sorter.setSortable(COL_NAME, false)
        showEsColumn(esBox.isSelected)
        table.tableHeader.toolTipText = t("fielddeps.header.tip")
        table.tableHeader.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                when (columns.getColumn(columns.getColumnIndexAtX(e.x)).modelIndex) {
                    COL_NAME -> filterMenu().show(table.tableHeader, e.x, table.tableHeader.height)
                    COL_CHECK -> checkAll(rows.none { it.checked && visible(it) })
                }
            }
        })
        model.addTableModelListener { footerChanged() }
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) { if (e.clickCount == 2 && table.columnAtPoint(e.point) != 0) openSelected() }
        })
        table.menu = { row ->
            val current = if (row >= 0) rowAt(row) else null
            val targets = disableTargets(current)
            listOfNotNull(
                if (current?.kind != null) Ui.item(t("menu.open")) { openSelected() } else null,
                if (current != null) Ui.item(t("menu.copyName")) { Ui.copyToClipboard(current.name) } else null,
                Ui.item(t("fielddeps.checkAll")) { checkAll(true) },
                Ui.item(t("fielddeps.uncheckAll")) { checkAll(false) },
                ddlItem(row),
                disableItem(targets),
            )
        }
        title.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        title.border = BorderFactory.createEmptyBorder(3, 6, 3, 6)
        title.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) { open = !open }
        })
        esBox.addActionListener { rememberedEs = esBox.isSelected; showEsColumn(esBox.isSelected); schedule() }
        add(
            JPanel(BorderLayout()).apply {
                add(title, BorderLayout.WEST)
                add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 8, 0)).apply { add(esBox); add(status) }, BorderLayout.CENTER)
            },
            BorderLayout.NORTH,
        )
        add(content, BorderLayout.CENTER)
        content.isVisible = open
        esBox.isVisible = open
        updateTitle()
        applyFilter()
    }

    /** Колонка ES видна только при включённом поиске; скрытая имеет нулевую ширину. */
    private fun showEsColumn(visible: Boolean) = table.columnModel.getColumn(COL_ES).apply {
        if (visible) { maxWidth = 80; minWidth = 40; preferredWidth = 50; width = 50 } else { minWidth = 0; maxWidth = 0 }
    }

    private fun rowAt(viewRow: Int) = rows.getOrNull(table.convertRowIndexToModel(viewRow))

    private fun visible(r: FieldDepRow) = typeFilter == null || r.category == typeFilter

    private fun openSelected() {
        val r = Ui.selectedModelRow(table).takeIf { it >= 0 }?.let { rows.getOrNull(it) } ?: return
        r.kind?.let { ctx.editorHost.openObject(it, r.name) }
    }

    private fun updateTitle() {
        val name = field?.let { " $it" } ?: ""
        title.text = if (open) "▾ " + t("fielddeps.title") + name + if (rows.isNotEmpty()) " (${rows.size})" else ""
        else "▸ " + t("fielddeps.open") + name
    }

    // ---------- отметки, фильтр, итоги ----------

    private fun checkAll(on: Boolean) {
        rows.filter { visible(it) }.forEach { it.checked = on }
        model.fireTableDataChanged()
    }

    internal fun summary(): List<String> {
        val shown = rows.filter { visible(it) }
        val checked = shown.count { it.checked }
        return listOf(
            "", "${t("fielddeps.total")}: ${shown.size}" + if (checked > 0) ", ${t("fielddeps.checked")}: $checked" else "", "",
            shown.count { "S" in it.ops }.toString(), shown.count { "U" in it.ops }.toString(), shown.count { "I" in it.ops }.toString(),
            shown.count { it.es }.toString(),
        )
    }

    private fun footerChanged() {
        (footer.model as AbstractTableModel).fireTableDataChanged()
    }

    private fun applyFilter() {
        @Suppress("UNCHECKED_CAST")
        (sorter as TableRowSorter<FieldDepModel>).rowFilter = typeFilter?.let { wanted ->
            object : RowFilter<FieldDepModel, Int>() {
                override fun include(entry: Entry<out FieldDepModel, out Int>) = entry.model.rows[entry.identifier].category == wanted
            }
        }
        table.columnModel.getColumn(COL_NAME).headerValue = t("col.object") + (typeFilter?.let { ": $it" } ?: "") + " ▾"
        table.tableHeader.repaint()
        footerChanged()
    }

    /** Типы, которые есть в списке; выбор оставляет только их, «Все типы» сбрасывает фильтр. */
    private fun filterMenu() = JPopupMenu().apply {
        val group = javax.swing.ButtonGroup()
        fun item(text: String, value: String?) = JRadioButtonMenuItem(text, typeFilter == value).also {
            it.addActionListener { typeFilter = value; applyFilter() }
            group.add(it)
            add(it)
        }
        item(t("fielddeps.allTypes"), null)
        addSeparator()
        rows.map { it.category }.distinct().forEach { item(it, it) }
    }

    // ---------- закомментировать ----------

    /** Отмеченные видимые строки; если ничего не отмечено, то строка под курсором. */
    private fun checkedOrCurrent(current: FieldDepRow?): List<FieldDepRow> =
        rows.filter { it.checked && visible(it) }.ifEmpty { listOfNotNull(current) }

    private fun ddlItem(row: Int): javax.swing.JMenuItem {
        val targets = checkedOrCurrent(if (row >= 0) rowAt(row) else null).filter { it.kind != null || it.owner != null }
        val label = if (targets.isNotEmpty()) t("fielddeps.ddl").replace("%s", targets.size.toString()) else t("fielddeps.ddl.plain")
        return Ui.item(label) { openDdl(targets) }.apply { isEnabled = targets.isNotEmpty() }
    }

    /** Исходный DDL объектов в редактор скриптов: запасная копия перед правкой поля. */
    private fun openDdl(targets: List<FieldDepRow>) {
        val items = targets.toList()
        val fieldName = field ?: return
        val table = ctx.tableName
        ctx.run({ m, _ ->
            buildString {
                append("-- ").append(t("fielddeps.ddl.header").replace("%s", "$table.$fieldName")).append("\n\n")
                for (r in items) ddlOf(m, r)?.let { append(it.trimEnd()).append("\n\n") }
            }
        }) { r ->
            r.onSuccess { ctx.editorHost.openScript(it) }.onFailure { ctx.fail(it) }
        }
    }

    /** Пункт показывается всегда, но доступен только при фильтре по типу «Процедура» или «Триггер», чтобы не задеть лишнее. */
    private fun disableItem(targets: List<FieldDepRow>): javax.swing.JMenuItem {
        val filtered = typeFilter != null && rows.any { it.category == typeFilter && it.canDisable }
        val label = if (filtered && targets.isNotEmpty()) t("fielddeps.disable").replace("%s", targets.size.toString()) else t("fielddeps.disable.plain")
        return Ui.item(label) { disable(targets) }.apply {
            isEnabled = filtered && targets.isNotEmpty()
            if (!filtered) toolTipText = t("fielddeps.disable.tip")
        }
    }

    /** Отмеченные видимые процедуры и триггеры; если ничего не отмечено, то объект под курсором. */
    private fun disableTargets(current: FieldDepRow?): List<FieldDepRow> {
        val checked = rows.filter { it.checked && visible(it) && it.canDisable }
        return checked.ifEmpty { listOfNotNull(current?.takeIf { it.canDisable }) }
    }

    private fun disable(targets: List<FieldDepRow>) {
        val items = targets.map { it.kind!! to it.name }
        ctx.run({ m, _ ->
            val scripts = ArrayList<String>()
            var skipped = 0
            for ((kind, name) in items) {
                val script = if (kind == Kind.TRIGGERS) m.trigger(name)?.let { DisabledObjects.disableTrigger(it) }
                else m.procedure(name)?.let { DisabledObjects.disableProcedure(it) }
                if (script == null) skipped++ else scripts += script
            }
            scripts to skipped
        }) { r ->
            r.onSuccess { (scripts, skipped) ->
                if (skipped > 0) status.text = t("fielddeps.alreadyDisabled").replace("%s", skipped.toString())
                if (scripts.isNotEmpty()) ctx.apply(t("fielddeps.disable.title"), scripts.joinToString("\n")) { ctx.reloadAll() }
            }.onFailure { ctx.fail(it) }
        }
    }

    internal fun setRows(list: List<FieldDepRow>) {
        rows = list
        if (typeFilter != null && list.none { it.category == typeFilter }) { typeFilter = null; applyFilter() }
        model.rows = list
    }

    internal fun filterByType(type: String?) { typeFilter = type; applyFilter() }

    internal fun checkAllForTest(on: Boolean) = checkAll(on)

    /** Таблица перечитана (после DDL): найденное в тексте объектов могло устареть. */
    fun resetDynamic() { esObjects = null }

    /** Поле в таблице полей сменилось (или таблица перечитана); null, если выбора нет. */
    fun showField(name: String?) {
        field = name
        rows = emptyList()
        model.rows = emptyList()
        updateTitle()
        if (open) schedule()
    }

    private fun schedule() { delay.restart() }

    private fun load() {
        val name = field
        if (!open || name == null) { status.text = " "; return }
        val my = ++generation
        status.text = t("deps.busy")
        val known = ctx.editorHost.objectsProvider()
        val withEs = esBox.isSelected
        ctx.run({ m, _ ->
            val es = if (withEs) esObjects ?: loadEs(m).also { esObjects = it } else null
            collect(m, ctx.tableName, name, known, es)
        }) { r ->
            if (my != generation) return@run
            status.text = " "
            r.onSuccess { list ->
                setRows(list)
                if (withEs) status.text = t("fielddeps.esFound").replace("%s", list.count { it.es }.toString())
                updateTitle()
            }.onFailure { ctx.fail(it) }
        }
    }

    /** Объекты с EXECUTE STATEMENT: (код, имя, строковые литералы). Читается один раз до обновления таблицы. */
    private fun loadEs(m: Metadata) = m.executeStatementObjects()
        .map { (code, name, src) -> Triple(code, name, ExecuteStatements.literals(src)) }.filter { it.third.isNotBlank() }

    companion object {
        private var remembered = false
        private var rememberedEs = false

        /** Все объекты, использующие поле: сначала ключи и индексы, затем тексты (триггеры, процедуры, представления). */
        fun collect(m: Metadata, table: String, field: String, known: List<CategoryData>?, es: List<Triple<Int, String, String>>? = null): List<FieldDepRow> {
            val result = ArrayList<FieldDepRow>()
            val constraints = m.constraints(table).filter { field in it.columns }
            for (c in constraints) {
                val (category, icon) = when (c.type) {
                    ConstraintType.PRIMARY -> t("fielddeps.pk") to Icons.key()
                    ConstraintType.UNIQUE -> t("fielddeps.unique") to Icons.key()
                    ConstraintType.FOREIGN -> t("fielddeps.fk") to Icons.link()
                    else -> continue
                }
                val label = if (c.type == ConstraintType.FOREIGN) "$category → ${c.refTable}(${c.refColumns.joinToString(", ")})" else category
                result += FieldDepRow(null, c.name, label, "", icon = icon, category = category, owner = table)
            }
            m.referencingKeys(table, field).forEach { (name, from) -> result += FieldDepRow(null, name, t("fielddeps.fkFrom") + " $from", "", icon = Icons.link(), category = t("fielddeps.fkFrom"), owner = from) }
            m.indices(table).filter { it.constraintName == null && field in it.columns }.forEach { result += FieldDepRow(Kind.INDEXES, it.name, Kind.INDEXES.single, "") }
            for (d in m.fieldUsage(table, field)) {
                val kind = if (d.typeCode == 6) Kind.INDEXES else ObjectKinds.fromDependency(d.typeCode, d.name, known)
                val type = when {
                    d.typeCode == 3 -> t("fielddeps.computed")
                    d.typeCode == 6 -> t("fielddeps.indexExpr")
                    else -> kind?.single ?: d.typeName
                }
                result += FieldDepRow(kind.takeIf { d.typeCode != 3 }, d.name, type, operations(m, d, table, field), icon = if (d.typeCode == 3) Icons.column() else kind?.let { Icons.of(it) })
            }
            if (es != null) addDynamic(result, es, table, field, known)
            return result
        }

        /** Объекты, где поле встречается в строковом литерале EXECUTE STATEMENT; в зависимостях Firebird таких связей нет. */
        private fun addDynamic(result: MutableList<FieldDepRow>, es: List<Triple<Int, String, String>>, table: String, field: String, known: List<CategoryData>?) {
            val tableWord = word(table)
            val fieldWord = word(field)
            for ((code, name, text) in es) {
                var ops = ""
                for (statement in text.split(';')) {
                    if (!tableWord.containsMatchIn(statement) || !fieldWord.containsMatchIn(statement)) continue
                    val found = DependencyOps.detectFields(statement, table, listOf(field))[field] ?: ""
                    ops = "SUI".filter { it in ops || it in found }
                }
                if (ops.isEmpty()) continue
                val kind = ObjectKinds.fromDependency(if (code == 19) 18 else code, name, known) ?: continue
                val old = result.indexOfFirst { it.kind == kind && it.name == name }
                if (old >= 0) {
                    val r = result[old]
                    result[old] = FieldDepRow(r.kind, r.name, r.type, "SUI".filter { it in r.ops || it in ops }, true, r.icon, r.category, r.owner)
                } else {
                    result += FieldDepRow(kind, name, kind.single, ops, true)
                }
            }
        }

        private fun word(w: String) = Regex("(?<![\\p{L}\\p{N}_$\"])\"?${Regex.escape(w)}\"?(?![\\p{L}\\p{N}_$\"])", RegexOption.IGNORE_CASE)

        /** DDL одной строки списка; null, если у такого объекта DDL нет. */
        internal fun ddlOf(m: Metadata, r: FieldDepRow): String? = when {
            r.owner != null -> m.constraints(r.owner).firstOrNull { it.name == r.name }?.let { Ddl.addConstraint(r.owner, it) }
            r.kind == Kind.TRIGGERS -> m.trigger(r.name)?.let { Ddl.trigger(it) }
            r.kind == Kind.PROCEDURES -> m.procedure(r.name)?.let { Ddl.routine(it) }
            r.kind == Kind.INTERNAL_FUNCTIONS -> m.function(r.name)?.let { Ddl.routine(it) }
            r.kind == Kind.VIEWS -> Ddl.view(r.name, m.columns(r.name), m.viewSource(r.name))
            r.kind == Kind.INDEXES -> m.index(r.name)?.let { Ddl.createIndex(it) }
            r.kind == Kind.PACKAGES -> m.pkg(r.name)?.let { p ->
                Ddl.wrapTerm("CREATE OR ALTER PACKAGE ${quoteIdentifier(p.name)}\n${Extractor.asClause(p.header)}") +
                    (p.body?.let { Ddl.wrapTerm("RECREATE PACKAGE BODY ${quoteIdentifier(p.name)}\n${Extractor.asClause(it)}") } ?: "")
            }
            else -> null
        }

        private fun operations(m: Metadata, d: DependencyInfo, table: String, field: String): String {
            val code = if (d.typeCode == 18) 19 else d.typeCode
            val source = m.objectSource(code, d.name)?.let { DependencyOps.clean(it) } ?: return ""
            var ops = DependencyOps.detectFields(source, table, listOf(field))[field] ?: ""
            if (code == 2 && m.trigger(d.name)?.relation.equals(table, true)) ops = withNewOld(source, field, ops)
            return ops
        }

        /** В триггере таблицы поле читается как `new.F` и `old.F` без имени таблицы: присваивание `new.F =` это запись. */
        internal fun withNewOld(source: String, field: String, found: String): String {
            val f = Regex.escape(field)
            // присваивание только в начале оператора: `if (new.f = 1)` это сравнение
            val assign = Regex("(?<=^|;|\\bbegin|\\bthen|\\belse|\\bdo)(\\s*)new\\s*\\.\\s*\"?$f\"?\\s*=(?!=)", RegexOption.IGNORE_CASE)
            val any = Regex("(?<![\\p{L}\\p{N}_$])(?:new|old)\\s*\\.\\s*\"?$f\"?(?![\\p{L}\\p{N}_$])", RegexOption.IGNORE_CASE)
            val written = assign.containsMatchIn(source)
            val read = any.containsMatchIn(assign.replace(source, " "))
            val ops = operationLetters.filter { (it == 'U' && written) || (it == 'S' && read) || it in found }
            return ops.ifEmpty { "S" }
        }
    }
}
