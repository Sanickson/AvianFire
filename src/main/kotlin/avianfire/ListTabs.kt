package avianfire

import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.DefaultCellEditor
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.ButtonGroup
import javax.swing.JRadioButton
import javax.swing.JScrollPane
import javax.swing.JTextField
import javax.swing.RowFilter
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableRowSorter

/** Столбец списковой вкладки; [width] 0: по умолчанию. */
class ListColumn(val title: String, val type: Class<*> = String::class.java, val editable: Boolean = false, val width: Int = 0)

/**
 * Модель списка объектов. Правка ячейки модель не меняет: значение уходит в [onEdit], а список перечитывается из базы,
 * когда скрипт выполнен (если пользователь отказался, в ячейке остаётся прежнее значение).
 */
class ListModel(private val columns: List<ListColumn>) : AbstractTableModel() {
    var rows: List<List<Any?>> = emptyList()
        set(value) { field = value; fireTableDataChanged() }
    var onEdit: (row: Int, column: Int, value: Any?) -> Unit = { _, _, _ -> }

    override fun getRowCount() = rows.size
    override fun getColumnCount() = columns.size
    override fun getColumnName(column: Int) = columns[column].title
    override fun getColumnClass(columnIndex: Int): Class<*> = columns[columnIndex].type
    override fun getValueAt(rowIndex: Int, columnIndex: Int): Any? = rows[rowIndex].getOrNull(columnIndex)
    override fun isCellEditable(rowIndex: Int, columnIndex: Int) = columns[columnIndex].editable
    override fun setValueAt(aValue: Any?, rowIndex: Int, columnIndex: Int) = onEdit(rowIndex, columnIndex, aValue)
}

/**
 * Первая вкладка списковой вкладки: таблица объектов одного вида. Выбранная строка определяет, для какого объекта показаны
 * остальные вкладки ([ObjectListTab.select]).
 */
abstract class ObjectListSection(protected val tab: ObjectListTab, title: String, private val columns: List<ListColumn>) : Section(title, "list", HotkeyAction.TAB_TEXT) {
    protected val model = ListModel(columns)
    protected val table = Ui.table(model)
    private val filter = JTextField(18).apply { putClientProperty(com.formdev.flatlaf.FlatClientProperties.PLACEHOLDER_TEXT, t("explorer.filter")) }
    private var loading = false
    private val toolbar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4))
    private val extraActions = ArrayList<Pair<String, () -> Unit>>()

    /** Номер столбца с именем объекта. */
    protected open val nameColumn = 0

    /** Читает строки (в фоновом потоке): [names] null значит все объекты вида, иначе только перечисленные. */
    protected abstract fun read(m: Metadata, names: List<String>?): List<List<Any?>>

    /** Скрипт для правки ячейки [column] строки [row] или null, если такая правка невозможна. */
    protected abstract fun script(row: List<Any?>, column: Int, value: Any?): String?

    protected fun nameOf(row: List<Any?>) = row[nameColumn] as String

    init {
        val moreButtons = ArrayList<javax.swing.JComponent>()
        moreButtons += Ui.button(t("list.create")) { tab.createNew() }
        moreButtons += Ui.button(t("list.addAll")) { tab.addAll() }.apply { toolTipText = t("list.addAll.tip") }
        moreButtons += Ui.button(t("list.remove")) { selectedName()?.let { tab.removeFromList(it) } }.apply { toolTipText = t("list.remove.tip") }
        moreButtons += filter
        moreButtons.forEach { toolbar.add(it) }
        add(toolbar, BorderLayout.NORTH)
        add(JScrollPane(table), BorderLayout.CENTER)
        // подсказка в пустом списке: что нужно сделать, чтобы в нём появились объекты
        val hint = javax.swing.JLabel(" ").apply { foreground = java.awt.Color.GRAY; border = javax.swing.BorderFactory.createEmptyBorder(4, 8, 4, 8) }
        add(hint, BorderLayout.SOUTH)
        model.addTableModelListener { hint.text = if (model.rowCount == 0 && !tab.showsAll) t("list.empty") else " " }

        columns.forEachIndexed { i, c -> if (c.width > 0) table.columnModel.getColumn(i).preferredWidth = c.width }
        table.selectionModel.addListSelectionListener { e ->
            if (!e.valueIsAdjusting && !loading) tab.select(selectedName())
        }
        model.onEdit = { row, column, value -> SwingUtilities.invokeLater { edit(row, column, value) } }
        table.menu = { row ->
            listOfNotNull(
                Ui.item(t("list.create")) { tab.createNew() },
                *(if (row >= 0) extraActions.map { (text, action) -> Ui.item(text) { action() } } else emptyList()).toTypedArray(),
                if (row >= 0) Ui.item(t("list.remove")) { selectedName()?.let { tab.removeFromList(it) } } else null,
                if (row >= 0) Ui.item(t("menu.copyName")) { selectedName()?.let { Ui.copyToClipboard(it) } } else null,
                Ui.item(t("action.refresh")) { tab.reload() },
            )
        }
        filter.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = applyFilter()
            override fun removeUpdate(e: DocumentEvent) = applyFilter()
            override fun changedUpdate(e: DocumentEvent) = Unit
        })
    }

    /** Дополнительное действие над выбранным объектом: кнопка на панели и пункт контекстного меню. */
    protected fun addAction(text: String, tip: String? = null, action: () -> Unit) {
        extraActions += text to action
        toolbar.add(Ui.button(text, action).apply { toolTipText = tip }, toolbar.componentCount - 1)
    }

    /** Своя кнопка на панели инструментов (перед полем фильтра). */
    protected fun addToolbarButton(button: javax.swing.JComponent) {
        toolbar.add(button, toolbar.componentCount - 1)
    }

    /** Выполняет скрипт: в ленивом режиме сразу, иначе после проверки в окне; потом перечитывает вкладку. */
    protected fun applyScript(title: String, script: String) {
        if (!tab.canWrite()) return
        if (tab.lazyMode) tab.execute(script) { tab.reloadAll() } else tab.apply(title, script) { tab.reloadAll() }
    }

    private fun applyFilter() {
        val needle = filter.text.trim().lowercase()
        @Suppress("UNCHECKED_CAST")
        (table.rowSorter as? TableRowSorter<ListModel>)?.rowFilter =
            if (needle.isEmpty()) null else object : RowFilter<ListModel, Int>() {
                override fun include(entry: Entry<out ListModel, out Int>) = (0 until entry.valueCount).any { entry.getStringValue(it).lowercase().contains(needle) }
            }
    }

    /** Строки таблицы и правка ячейки как пользователем (для проверок). */
    fun rows(): List<List<Any?>> = model.rows

    fun editCell(row: Int, column: Int, value: Any?) = model.setValueAt(value, row, column)

    fun selectedName(): String? = Ui.selectedModelRow(table).takeIf { it >= 0 }?.let { model.rows.getOrNull(it) }?.let { nameOf(it) }

    private fun edit(row: Int, column: Int, value: Any?) {
        val data = model.rows.getOrNull(row) ?: return
        if (!tab.canWrite()) return
        val script = try {
            script(data, column, value)
        } catch (e: IllegalArgumentException) {
            JOptionPane.showMessageDialog(tab.dialogParent, e.message, t("common.error"), JOptionPane.WARNING_MESSAGE)
            null
        } ?: return
        applyScript(t("list.edit", nameOf(data)), script)
    }

    /** Запрос у пользователя числа; null при отмене или неверном вводе (о неверном вводе сообщается). */
    protected fun askLong(message: String, initial: Long?): Long? {
        val input = JOptionPane.showInputDialog(tab.dialogParent, message, initial?.toString() ?: "") ?: return null
        return input.trim().toLongOrNull() ?: run {
            JOptionPane.showMessageDialog(tab.dialogParent, t("data.badValue", input), t("common.error"), JOptionPane.ERROR_MESSAGE)
            null
        }
    }

    override fun load() {
        val all = tab.showsAll || tab.takeAll
        val requested = if (all) null else tab.listed.toList()
        tab.run({ m, _ -> read(m, requested) }) { r ->
            r.onSuccess { rows -> show(rows) }.onFailure { tab.fail(it) }
        }
    }

    private fun show(rows: List<List<Any?>>) {
        loading = true
        try {
            model.rows = rows
        } finally {
            loading = false
        }
        tab.listLoaded(rows.map { nameOf(it) })
        val wanted = tab.takePending() ?: tab.current ?: selectedName()
        val index = rows.indexOfFirst { nameOf(it) == wanted }.takeIf { it >= 0 } ?: if (rows.isNotEmpty()) 0 else -1
        loading = true
        try {
            if (index >= 0) {
                val view = table.convertRowIndexToView(index)
                if (view >= 0) {
                    table.setRowSelectionInterval(view, view)
                    table.scrollRectToVisible(table.getCellRect(view, 0, true))
                }
            } else {
                table.clearSelection()
            }
        } finally {
            loading = false
        }
        tab.select(if (index >= 0) nameOf(rows[index]) else null)
    }
}

/** Содержимое выбранной строки в виде скрипта (только чтение), общее для списковых вкладок. */
private fun scriptSection(ctx: TableContext, build: (Metadata, String) -> String) = DdlSection(ctx, build)

/**
 * Вкладка со списком объектов одного вида ([Kind.GENERATORS], [Kind.EXCEPTIONS], [Kind.FUNCTIONS]) и вкладками выбранного объекта:
 * зависимости, описание, скрипт. Двойной щелчок в дереве добавляет объект в список (или показывает его, если
 * включено «показывать все»), правка идёт прямо в таблице.
 */
abstract class ObjectListTab(host: EditorHost, kind: Kind, initial: String?) : SectionTab(host, kind, "*") {
    /** Объекты, показанные в списке, когда показываются не все. */
    val listed = LinkedHashSet<String>()
    var current: String? = null
        private set

    /** Версия сервера базы: от неё зависит, какой SQL можно генерировать. */
    val serverVersion: FbVersion get() = host.version()

    /** Один раз прочитать все объекты вида (кнопка «Все» и менеджер генераторов), даже если показываются не все. */
    var takeAll = false
        private set
    private var pending: String? = null
    private lateinit var list: ObjectListSection

    val showsAll: Boolean get() = SettingsStore.current.listsAll(kind)

    override val tableName: String get() = current ?: error("не выбран объект")
    override fun dropTarget(): String? = current

    init {
        if (initial != null) { pending = initial; if (!showsAll) listed += initial }
    }

    protected abstract fun newList(): ObjectListSection

    /** Скрипт создания выбранного объекта для вкладки «Скрипт». */
    protected abstract fun scriptOf(m: Metadata, name: String): String

    /** Вызывается подклассом, когда он готов (после своих полей). */
    protected fun begin() {
        list = newList()
        addSection(list)
        start()
    }

    fun rows(): List<List<Any?>> = list.rows()

    fun editCell(row: Int, column: Int, value: Any?) = list.editCell(row, column, value)

    fun createNew() = host.newObject(kind, null)

    /** Показать объект: добавить в список и выбрать (двойной щелчок в дереве, ссылка из зависимостей). */
    fun show(name: String) {
        if (!showsAll) listed += name
        pending = name
        tabs.selectedIndex = 0
        list.reload()
    }

    /** Добавляет в список все объекты базы (одноразово, если включён режим «только выбранные»). */
    fun addAll() {
        takeAll = true
        tabs.selectedIndex = 0
        list.reload()
    }

    fun removeFromList(name: String) {
        if (showsAll) return
        listed -= name
        if (current == name) current = null
        list.reload()
    }

    /** Объект удалён из базы. */
    fun forget(name: String) {
        listed -= name
        if (current == name) select(null)
        list.reload()
    }

    /** Имена для сохранения рабочего стола (при режиме «показывать все» не сохраняются). */
    fun itemNames(): List<String> = if (showsAll) emptyList() else listed.toList()

    fun restore(names: List<String>) {
        if (showsAll || names.isEmpty()) return
        listed += names
        list.reload()
    }

    fun takePending(): String? = pending.also { pending = null }

    /** Список прочитан: в режиме «только выбранные» он теперь состоит из этих имён (удалённые из базы пропадают). */
    fun listLoaded(names: List<String>) {
        if (showsAll) return
        listed.clear()
        listed += names
        takeAll = false
    }

    /** Выбран другой объект списка: вкладки зависимостей, описания и скрипта перестраиваются под него. */
    fun select(name: String?) {
        if (name == current && (name == null || tabs.tabCount > 1)) return
        current = name
        if (name == null) title.show(kind.title, null) else title.show(kind.single, name)
        while (tabs.tabCount > 1) tabs.removeTabAt(tabs.tabCount - 1)
        while (sections.size > 1) sections.removeAt(sections.size - 1)
        if (name != null) {
            addSection(DependenciesSection(this))
            addSection(DescriptionSection(this))
            addSection(scriptSection(this, ::scriptOf))
        }
    }
}

// ---------------------------------------------------------------- генераторы

class GeneratorListTab(host: EditorHost, initial: String?) : ObjectListTab(host, Kind.GENERATORS, initial) {
    init { begin() }

    override fun newList(): ObjectListSection = GeneratorList(this)

    override fun scriptOf(m: Metadata, name: String): String = buildString {
        append(Ddl.generator(name))
        m.generatorDescription(name)?.takeIf { it.isNotBlank() }?.let { append(Ddl.commentOn("SEQUENCE ${quoteIdentifier(name)}", it)) }
    }
}

/**
 * Скрипт перезапуска генератора [target] (имя уже в кавычках, если нужно). [next] null: к начальному значению, иначе следующий вызов
 * вернёт [next]. С Firebird 3.0 это `ALTER SEQUENCE ... RESTART`; в 2.5 его нет, там `SET GENERATOR`, который задаёт текущее значение
 * (начального значения не хранится, это 0), поэтому для следующего значения [next] ставится `next - 1`.
 */
fun restartScript(target: String, version: FbVersion, next: Long?): String = when {
    version >= FbVersion.V3_0 -> if (next == null) "ALTER SEQUENCE $target RESTART;\n" else "ALTER SEQUENCE $target RESTART WITH $next;\n"
    else -> "SET GENERATOR $target TO ${(next ?: 1L) - 1};\n"
}

private class GeneratorList(tab: ObjectListTab) : ObjectListSection(
    tab, t("kind.generators"),
    listOf(
        ListColumn(t("col.generator"), width = 260), ListColumn(t("generator.value"), Long::class.javaObjectType, editable = true, width = 120),
        ListColumn(t("generator.initial"), Long::class.javaObjectType, width = 110), ListColumn(t("generator.increment"), Int::class.javaObjectType, editable = true, width = 80),
        ListColumn(t("col.description"), editable = true, width = 320),
    ),
) {
    init {
        addAction(t("generator.restart"), t("generator.restart.tip")) { restart() }
    }

    /** Перезапуск: `RESTART` возвращает генератор к начальному значению, `RESTART WITH n` задаёт значение, которое вернёт следующий вызов. */
    private fun restart() {
        val name = selectedName() ?: return
        val row = rows().firstOrNull { nameOf(it) == name } ?: return
        val initial = row[2] as? Long
        val toInitial = JRadioButton(t("generator.restart.initial", initial ?: 1), true)
        val toValue = JRadioButton(t("generator.restart.with"))
        ButtonGroup().apply { add(toInitial); add(toValue) }
        val value = JTextField(((row[1] as? Long) ?: 0L).plus((row[3] as? Int) ?: 1).toString(), 14)
        value.addFocusListener(object : java.awt.event.FocusAdapter() { override fun focusGained(e: java.awt.event.FocusEvent) { toValue.isSelected = true } })
        val form = JPanel(java.awt.GridLayout(0, 1, 0, 4)).apply {
            add(toInitial)
            add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { add(toValue); add(value) })
            add(javax.swing.JLabel(t("generator.restart.note")).apply { foreground = java.awt.Color.GRAY })
        }
        if (!Forms.confirm(tab.dialogParent, t("generator.restart.title", name), form)) return
        val target = quoteIdentifier(name)
        if (toInitial.isSelected) return applyScript(t("generator.restart"), restartScript(target, tab.serverVersion, null))
        val v = value.text.trim().toLongOrNull() ?: return run { JOptionPane.showMessageDialog(tab.dialogParent, t("data.badValue", value.text), t("common.error"), JOptionPane.ERROR_MESSAGE) }
        applyScript(t("generator.restart"), restartScript(target, tab.serverVersion, v))
    }

    override fun read(m: Metadata, names: List<String>?) =
        m.generators(names).map { listOf<Any?>(it.name, it.value, it.initial, it.increment, it.description.orEmpty()) }

    override fun script(row: List<Any?>, column: Int, value: Any?): String? = when (column) {
        1 -> (value as? Number)?.let { "SET GENERATOR ${quoteIdentifier(nameOf(row))} TO ${it.toLong()};\n" }
        3 -> (value as? Number)?.toInt()?.also { require(it != 0) { t("generator.stepZero") }; require(tab.serverVersion >= FbVersion.V3_0) { t("generator.stepLegacy") } }
            ?.let { "ALTER SEQUENCE ${quoteIdentifier(nameOf(row))} INCREMENT BY $it;\n" }
        4 -> Ddl.commentOn("SEQUENCE ${quoteIdentifier(nameOf(row))}", value?.toString()?.trim())
        else -> null
    }
}

// ---------------------------------------------------------------- исключения

class ExceptionListTab(host: EditorHost, initial: String?) : ObjectListTab(host, Kind.EXCEPTIONS, initial) {
    init { begin() }

    override fun newList(): ObjectListSection = ExceptionList(this)

    override fun scriptOf(m: Metadata, name: String): String = buildString {
        m.exception(name)?.let { append(Ddl.exception(it)); it.description?.takeIf { d -> d.isNotBlank() }?.let { d -> append(Ddl.commentOn("EXCEPTION ${quoteIdentifier(name)}", d)) } }
    }
}

private class ExceptionList(tab: ObjectListTab) : ObjectListSection(
    tab, t("kind.exceptions"),
    listOf(
        ListColumn("№", Int::class.javaObjectType, width = 60), ListColumn(t("col.exception"), width = 240),
        ListColumn(t("exception.text"), editable = true, width = 480), ListColumn(t("col.description"), editable = true, width = 240),
    ),
) {
    override val nameColumn = 1

    override fun read(m: Metadata, names: List<String>?) =
        m.exceptions(names).map { listOf<Any?>(it.number, it.name, it.message, it.description.orEmpty()) }

    override fun script(row: List<Any?>, column: Int, value: Any?): String? = when (column) {
        2 -> "ALTER EXCEPTION ${quoteIdentifier(nameOf(row))} '${Ddl.comment(value?.toString().orEmpty())}';\n"
        3 -> Ddl.commentOn("EXCEPTION ${quoteIdentifier(nameOf(row))}", value?.toString()?.trim())
        else -> null
    }
}

// ---------------------------------------------------------------- внешние функции (UDF)

class UdfListTab(host: EditorHost, initial: String?) : ObjectListTab(host, Kind.FUNCTIONS, initial) {
    init { begin() }

    override fun newList(): ObjectListSection = UdfList(this)

    /** Кнопка «Отказаться от UDF…»: строит скрипт перехода выбранной функции на встроенные (см. [UdfRetirement]); окно позволяет задать свою замену и проверить её на значениях. */
    fun retire(name: String) {
        val legacy = UdfRetirement.isLegacy(serverVersion)
        val version = UdfRetirement.planningVersion(serverVersion)
        val actions = RetireActions(
            ending = host.entry.ending,
            context = EditorContext.of(host),
            openScript = { host.openScript(if (legacy) UdfRetirement.legacyScript(it) else it) },
            openAt = { kind, name, line -> host.openObjectAt(kind, name, line, 1) },
            rebuild = { template, variant, done -> userAsync({ m, _ -> UdfRetirement.plan(m, name, version, template = template, variant = variant).also { it.legacyBase = legacy } }) { r -> done(r) } },
            evaluate = { expr, done ->
                async({ _, c -> c.createStatement().use { st -> st.executeQuery("select $expr from rdb\$database").use { rs -> EvalResult.read(rs) } } }) { r -> done(r) }
            },
        )
        userAsync({ m, _ -> UdfRetirement.plan(m, name, version).also { it.legacyBase = legacy } }) { r ->
            r.onSuccess { plan -> UdfRetireDialog.show(this, plan, actions) }.onFailure { showError(it) }
        }
    }

    /** Кнопка «Мастер отказа от UDF…»: вкладка с анализом всех внешних функций базы. */
    fun openWizard() = host.openUdfWizard()

    override fun scriptOf(m: Metadata, name: String): String = buildString {
        m.udfs(listOf(name)).firstOrNull()?.let { u ->
            append(Ddl.udf(u))
            u.description?.takeIf { it.isNotBlank() }?.let { append(Ddl.commentOn("EXTERNAL FUNCTION ${quoteIdentifier(name)}", it)) }
        }
    }
}

/** Механизм возврата результата UDF: подписи и коды `RDB$MECHANISM`. */
object UdfMechanism {
    val labels = listOf("By Value", "By Reference", "By Descriptor")
    private val codes = listOf(0, 1, 2)
    fun code(label: String) = codes[labels.indexOf(label).coerceAtLeast(1)]
    fun label(code: Int) = labels[codes.indexOf(if (code == 3) 2 else code).coerceAtLeast(1)]
}

private class UdfList(tab: ObjectListTab) : ObjectListSection(
    tab, t("kind.functions"),
    listOf(
        ListColumn(t("col.name"), width = 180), ListColumn(t("udf.module"), editable = true, width = 130), ListColumn(t("udf.entry"), editable = true, width = 170),
        ListColumn(t("udf.inputs"), editable = true, width = 240), ListColumn(t("udf.returns"), editable = true, width = 130),
        ListColumn(t("udf.mechanism"), editable = true, width = 120), ListColumn(t("udf.freeIt"), Boolean::class.javaObjectType, editable = true, width = 60),
        ListColumn(t("col.description"), editable = true, width = 240),
    ),
) {
    init {
        table.columnModel.getColumn(5).cellEditor = DefaultCellEditor(JComboBox(UdfMechanism.labels.toTypedArray()))
    }

    init {
        addToolbarButton(
            javax.swing.JButton(t("udf.retire")).apply {
                toolTipText = t("udf.retire.tip")
                putClientProperty(com.formdev.flatlaf.FlatClientProperties.STYLE, "background:#E53935;foreground:#ffffff;font:bold;hoverBackground:#FF5252;pressedBackground:#B71C1C;focusedBackground:#E53935")
                addActionListener { selectedName()?.let { (tab as UdfListTab).retire(it) } }
            },
        )
        addToolbarButton(Ui.button(t("udf.wiz.open")) { (tab as UdfListTab).openWizard() }.apply { toolTipText = t("udf.wiz.open.tip") })
    }

    override fun read(m: Metadata, names: List<String>?) = m.udfs(names).map {
        listOf<Any?>(it.name, it.module, it.entry, it.inputs.joinToString(", "), it.returns, UdfMechanism.label(it.returnMechanism), it.freeIt, it.description.orEmpty())
    }

    /** Firebird не умеет менять UDF, поэтому правка это `DROP` и повторное `DECLARE`; описание меняется отдельно. */
    override fun script(row: List<Any?>, column: Int, value: Any?): String? {
        val name = nameOf(row)
        if (column == 7) return Ddl.commentOn("EXTERNAL FUNCTION ${quoteIdentifier(name)}", value?.toString()?.trim())
        val cells = row.toMutableList().also { it[column] = value }
        val module = cells[1].toString().trim()
        val entry = cells[2].toString().trim()
        val returns = cells[4].toString().trim()
        require(module.isNotEmpty() && entry.isNotEmpty() && returns.isNotEmpty()) { t("udf.incomplete") }
        val description = cells[7].toString().trim()
        return "DROP EXTERNAL FUNCTION ${quoteIdentifier(name)};\n" +
            Ddl.udf(name, module, entry, Ddl.splitTypes(cells[3].toString()), returns, UdfMechanism.code(cells[5].toString()), cells[6] == true) +
            (if (description.isNotEmpty()) Ddl.commentOn("EXTERNAL FUNCTION ${quoteIdentifier(name)}", description) else "")
    }
}

/** Форма создания UDF: имя, библиотека, точка входа, типы аргументов, результат. Возвращает скрипт или null. */
object UdfDialog {
    fun show(owner: java.awt.Component?, lazy: Boolean, links: EditorLinks?): String? {
        val name = JTextField(24)
        val module = JTextField(24)
        val entry = JTextField(24)
        val inputs = JTextField(36).apply { toolTipText = t("udf.inputs.tip") }
        val returns = JTextField(24).apply { toolTipText = t("udf.returns.tip") }
        val mechanism = JComboBox(UdfMechanism.labels.toTypedArray()).apply { selectedIndex = 1 }
        val freeIt = JCheckBox(t("udf.freeIt"))
        val description = JTextField(36)
        val form = Forms.grid(
            t("col.name") to name, t("udf.module") to module, t("udf.entry") to entry, t("udf.inputs") to inputs,
            t("udf.returns") to returns, t("udf.mechanism") to mechanism, "" to freeIt, t("col.description") to description,
        )
        return CreateDialog.show(owner, t("menu.create", Kind.FUNCTIONS.title), form, lazy, focus = name, links = links) {
            require(name.text.isNotBlank()) { t("udf.needName") }
            require(module.text.isNotBlank() && entry.text.isNotBlank()) { t("udf.needModule") }
            require(returns.text.isNotBlank()) { t("udf.needReturns") }
            Ddl.udf(
                name.text.trim().uppercase(), module.text.trim(), entry.text.trim(), Ddl.splitTypes(inputs.text), returns.text.trim(),
                UdfMechanism.code(mechanism.selectedItem as String), freeIt.isSelected,
            ) + (if (description.text.isNotBlank()) Ddl.commentOn("EXTERNAL FUNCTION ${quoteIdentifier(name.text.trim().uppercase())}", description.text.trim()) else "")
        }
    }
}
