package avianfire

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.FlowLayout
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.SwingConstants
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

/** Объект базы в таблице прав. */
class ObjRow(val objClass: ObjClass, val name: String)

/** Исходные и текущие (ещё не применённые) уровни прав: 0 нет, 1 есть, 2 есть с правом передачи. */
class PrivState {
    private val orig = HashMap<PrivKey, Int>()
    private val cur = HashMap<PrivKey, Int>()
    private val grantors = HashMap<PrivKey, MutableList<String>>()

    fun clear() { orig.clear(); cur.clear(); grantors.clear() }

    fun load(key: PrivKey, level: Int, grantor: String?) {
        orig[key] = maxOf(orig[key] ?: 0, level)
        cur[key] = orig[key]!!
        if (grantor != null) grantors.getOrPut(key) { ArrayList() }.let { if (grantor !in it) it += grantor }
    }

    fun level(key: PrivKey) = cur[key] ?: 0
    fun original(key: PrivKey) = orig[key] ?: 0
    fun set(key: PrivKey, level: Int) { cur[key] = level }
    fun isChanged(key: PrivKey) = level(key) != original(key)
    fun grantorsOf(key: PrivKey): List<String> = grantors[key].orEmpty()

    val changes: List<PrivChange> get() = (cur.keys + orig.keys).toSet().filter { isChanged(it) }
        .map { PrivChange(it, original(it), level(it), grantorsOf(it)) }

    /** Есть ли у объекта хоть одно право (для фильтра «только с правами»). */
    fun anyFor(c: ObjClass, name: String) = Privileges.ALL_TABLE.plus("XG").any { level(PrivKey(c, name, it)) > 0 }
}

private val privColumns = "SIUDRXG".toList()

private fun levelText(level: Int) = when (level) { 1 -> "●"; 2 -> "● +"; else -> "" }

private val grantedColor = Color(0x2E9E44)
private val changedColor = Color(0xFFF3B0)
private val notApplicable = Color(0xEDEDED)

/** Модель таблицы прав на объекты: имя, вид объекта и по столбцу на каждое право. */
class PrivModel(private val state: PrivState) : AbstractTableModel() {
    var rows: List<ObjRow> = emptyList()
        set(value) { field = value; fireTableDataChanged() }

    override fun getRowCount() = rows.size
    override fun getColumnCount() = 2 + privColumns.size
    override fun getColumnName(c: Int) = when (c) { 0 -> t("col.name"); 1 -> t("security.type"); else -> Privileges.word(privColumns[c - 2]) }
    override fun getColumnClass(c: Int): Class<*> = if (c >= 2) Int::class.javaObjectType else String::class.java

    fun key(row: Int, column: Int): PrivKey? {
        if (column < 2) return null
        val r = rows[row]
        val p = privColumns[column - 2]
        return if (p in r.objClass.privileges) PrivKey(r.objClass, r.name, p) else null
    }

    override fun getValueAt(r: Int, c: Int): Any? = when (c) {
        0 -> rows[r].name
        1 -> typeTitle(rows[r].objClass)
        else -> key(r, c)?.let { state.level(it) }
    }

    /** Право, которое можно менять: права на системные таблицы показываются, но не правятся. */
    fun editableKey(row: Int, column: Int): PrivKey? = key(row, column)?.takeIf { it.objClass != ObjClass.SYSTEM_TABLE }

    fun isChanged(r: Int, c: Int) = key(r, c)?.let { state.isChanged(it) } == true

    fun refresh(r: Int) = fireTableRowsUpdated(r, r)

    companion object {
        fun typeTitle(c: ObjClass) = c.kind.single
    }
}

/** Права на поля таблицы: UPDATE и REFERENCES по столбцам; право на всю таблицу показывается серым и не правится. */
private class FieldPrivModel(private val state: PrivState) : AbstractTableModel() {
    var table: ObjRow? = null
    var fields: List<ColumnInfo> = emptyList()
        set(value) { field = value; fireTableDataChanged() }

    override fun getRowCount() = fields.size
    override fun getColumnCount() = 4
    override fun getColumnName(c: Int) = when (c) { 0 -> t("col.field"); 1 -> t("col.type"); 2 -> "UPDATE"; else -> "REFERENCES" }
    override fun getColumnClass(c: Int): Class<*> = if (c >= 2) Int::class.javaObjectType else String::class.java

    fun key(row: Int, column: Int): PrivKey? {
        val t = table ?: return null
        return if (column >= 2) PrivKey(t.objClass, t.name, if (column == 2) 'U' else 'R', fields[row].name) else null
    }

    /** Право выдано на всю таблицу: поле его наследует. */
    fun inherited(row: Int, column: Int): Boolean {
        val t = table ?: return false
        return column >= 2 && state.level(PrivKey(t.objClass, t.name, if (column == 2) 'U' else 'R')) > 0
    }

    override fun getValueAt(r: Int, c: Int): Any? = when (c) {
        0 -> fields[r].name
        1 -> fields[r].typeText
        else -> key(r, c)?.let { state.level(it) }
    }

    fun isChanged(r: Int, c: Int) = key(r, c)?.let { state.isChanged(it) } == true
}

/** Права принципала на объекты базы: таблица «объект × право», ниже права на поля выбранной таблицы. */
class PrivilegesSection(private val ctx: SecurityContext) : Section(t("security.tab.privileges"), "sec.privileges"), PendingChanges {
    private val state = PrivState()
    private val model = PrivModel(state)
    private val table = Ui.table(model, resizeOff = false).apply {
        selectionModel.selectionMode = ListSelectionModel.MULTIPLE_INTERVAL_SELECTION
        cellSelectionEnabled = true
    }
    private val fieldModel = FieldPrivModel(state)
    private val fieldTable = Ui.table(fieldModel).apply {
        selectionModel.selectionMode = ListSelectionModel.MULTIPLE_INTERVAL_SELECTION
        cellSelectionEnabled = true
    }
    private val fieldPanel = javax.swing.JPanel(BorderLayout())
    private val category = JComboBox(
        arrayOf(
            t("security.cat.all"), Kind.TABLES.title, Kind.VIEWS.title, t("security.cat.system"), Kind.PROCEDURES.title, Kind.INTERNAL_FUNCTIONS.title,
            Kind.PACKAGES.title, Kind.GENERATORS.title, Kind.EXCEPTIONS.title,
        ),
    )
    private val categoryClasses = listOf(
        ObjClass.entries.filter { it != ObjClass.SYSTEM_TABLE }, listOf(ObjClass.TABLE), listOf(ObjClass.VIEW), listOf(ObjClass.SYSTEM_TABLE),
        listOf(ObjClass.PROCEDURE), listOf(ObjClass.FUNCTION), listOf(ObjClass.PACKAGE), listOf(ObjClass.GENERATOR), listOf(ObjClass.EXCEPTION),
    )
    private val filter = JTextField(16).apply { putClientProperty(com.formdev.flatlaf.FlatClientProperties.PLACEHOLDER_TEXT, t("explorer.filter")) }
    private val onlyGranted = JCheckBox(t("security.onlyGranted"))
    private val status = JLabel(" ")
    private var allRows: List<ObjRow> = emptyList()
    private var loadedFields = HashMap<String, List<ColumnInfo>>()

    override val hasPending: Boolean get() = state.changes.isNotEmpty()

    init {
        val levelRenderer = object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(t: JTable, v: Any?, sel: Boolean, foc: Boolean, r: Int, c: Int): Component {
                val comp = super.getTableCellRendererComponent(t, if (v is Int) levelText(v) else "", sel, foc, r, c) as JLabel
                comp.horizontalAlignment = SwingConstants.CENTER
                comp.foreground = if (sel) t.selectionForeground else grantedColor
                val mr = t.convertRowIndexToModel(r)
                if (!sel) comp.background = when {
                    v == null -> notApplicable
                    model.isChanged(mr, c) -> changedColor
                    else -> t.background
                }
                comp.toolTipText = model.key(mr, c)?.let { k -> state.grantorsOf(k).takeIf { it.isNotEmpty() }?.let { g -> t("security.grantedBy", g.joinToString(", ")) } }
                return comp
            }
        }
        for (c in 2 until model.columnCount) table.columnModel.getColumn(c).apply { cellRenderer = levelRenderer; preferredWidth = 90 }
        table.columnModel.getColumn(0).preferredWidth = 300
        table.columnModel.getColumn(1).preferredWidth = 130
        val fieldRenderer = object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(t: JTable, v: Any?, sel: Boolean, foc: Boolean, r: Int, c: Int): Component {
                val inherited = fieldModel.inherited(r, c)
                val text = if (inherited) "●" else if (v is Int) levelText(v) else ""
                val comp = super.getTableCellRendererComponent(t, text, sel, foc, r, c) as JLabel
                comp.horizontalAlignment = SwingConstants.CENTER
                comp.foreground = if (sel) t.selectionForeground else if (inherited) Color.GRAY else grantedColor
                if (!sel) comp.background = if (fieldModel.isChanged(r, c)) changedColor else t.background
                comp.toolTipText = if (inherited) t("security.inherited") else null
                return comp
            }
        }
        for (c in 2..3) fieldTable.columnModel.getColumn(c).cellRenderer = fieldRenderer

        // клик по ячейке: выдать или снять; Alt+клик: выдать с правом передачи
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.button != MouseEvent.BUTTON1 || e.clickCount != 1) return
                val r = table.rowAtPoint(e.point); val c = table.columnAtPoint(e.point)
                if (r < 0 || c < 2) return
                val key = model.editableKey(table.convertRowIndexToModel(r), c) ?: return
                setLevels(listOf(key), if (e.isAltDown) 2 else if (state.level(key) == 0) 1 else 0)
            }
        })
        fieldTable.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.button != MouseEvent.BUTTON1 || e.clickCount != 1) return
                val r = fieldTable.rowAtPoint(e.point); val c = fieldTable.columnAtPoint(e.point)
                if (r < 0 || c < 2 || fieldModel.inherited(fieldTable.convertRowIndexToModel(r), c)) return
                val key = fieldModel.key(fieldTable.convertRowIndexToModel(r), c) ?: return
                setLevels(listOf(key), if (e.isAltDown) 2 else if (state.level(key) == 0) 1 else 0)
            }
        })
        // пробел: переключить все выбранные ячейки так же, как первую
        val space = "toggleGrant"
        table.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), space)
        table.actionMap.put(space, object : javax.swing.AbstractAction() { override fun actionPerformed(e: java.awt.event.ActionEvent) = toggleSelected() })
        fieldTable.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), space)
        fieldTable.actionMap.put(space, object : javax.swing.AbstractAction() { override fun actionPerformed(e: java.awt.event.ActionEvent) = toggleSelectedFields() })

        table.cellMenu = { _, _ ->
            listOf(
                Ui.item(t("security.grant")) { setSelected(1) },
                Ui.item(t("security.grantOption")) { setSelected(2) },
                Ui.item(t("security.revoke")) { setSelected(0) },
                null,
                Ui.item(t("security.grantAll")) { setSelectedRows(1) },
                Ui.item(t("security.revokeAll")) { setSelectedRows(0) },
                null,
                Ui.item(t("menu.copyName")) { selectedRows().firstOrNull()?.let { Ui.copyToClipboard(it.name) } },
            )
        }
        fieldTable.cellMenu = { _, _ ->
            listOf(Ui.item(t("security.grant")) { setSelectedFields(1) }, Ui.item(t("security.grantOption")) { setSelectedFields(2) }, Ui.item(t("security.revoke")) { setSelectedFields(0) })
        }

        val top = javax.swing.JPanel(FlowLayout(FlowLayout.LEFT, 6, 4)).apply {
            add(Ui.button(t("security.apply")) { apply() })
            add(Ui.button(t("security.cancel")) { load() })
            add(status)
            add(javax.swing.Box.createHorizontalStrut(16))
            add(category); add(filter); add(onlyGranted)
        }
        val legend = JLabel("<html><body style='width:640px'>" + t("security.legend") + "</body></html>").apply { foreground = Color.GRAY; border = javax.swing.BorderFactory.createEmptyBorder(2, 8, 2, 8) }
        add(JPanel2(top, legend), BorderLayout.NORTH)
        fieldPanel.add(JLabel(" ").apply { name = "fieldTitle"; font = font.deriveFont(java.awt.Font.BOLD); border = javax.swing.BorderFactory.createEmptyBorder(4, 8, 4, 8) }, BorderLayout.NORTH)
        fieldPanel.add(JScrollPane(fieldTable), BorderLayout.CENTER)
        fieldPanel.preferredSize = java.awt.Dimension(400, 200)
        fieldPanel.isVisible = false
        val split = javax.swing.JSplitPane(javax.swing.JSplitPane.VERTICAL_SPLIT, JScrollPane(table), fieldPanel).apply { resizeWeight = 0.7; isContinuousLayout = true }
        add(split, BorderLayout.CENTER)

        // фильтр общий для всех принципалов (хранится во вкладке), поэтому сначала берётся из него
        category.selectedIndex = ctx.privFilter.category.coerceIn(0, category.itemCount - 1)
        filter.text = ctx.privFilter.text
        onlyGranted.isSelected = ctx.privFilter.onlyGranted
        category.addActionListener { ctx.privFilter.category = category.selectedIndex; rebuildRows() }
        onlyGranted.addActionListener { ctx.privFilter.onlyGranted = onlyGranted.isSelected; rebuildRows() }
        filter.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = changed()
            override fun removeUpdate(e: DocumentEvent) = changed()
            override fun changedUpdate(e: DocumentEvent) = Unit
            private fun changed() { ctx.privFilter.text = filter.text; rebuildRows() }
        })
        table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showFields() }
        table.columnModel.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showFields() }
    }

    private fun JPanel2(a: Component, b: Component) = javax.swing.JPanel(BorderLayout()).apply { add(a, BorderLayout.NORTH); add(b, BorderLayout.SOUTH) }

    // ---------- загрузка ----------

    override fun load() {
        val who = ctx.principal
        ctx.run({ m, _ -> m.privilegesOf(who.name, who.type.code) }) { r ->
            r.onSuccess { rows ->
                buildObjects()
                state.clear()
                val classOf = HashMap<Pair<Int, String>, ObjClass>()
                for (o in allRows) classOf.putIfAbsent(o.objClass.code to o.name, o.objClass)
                for (p in rows) {
                    val c = classOf[p.objectType to p.objectName] ?: continue
                    val letter = if (p.privilege == "G" || p.privilege == "S" || p.privilege.length == 1) p.privilege[0] else continue
                    state.load(PrivKey(c, p.objectName, letter, p.field), if (p.grantOption >= 1) 2 else 1, p.grantor)
                }
                rebuildRows()
                showFields()
            }.onFailure { ctx.fail(it) }
        }
    }

    private fun buildObjects() {
        val cats = ctx.host.objectsProvider().orEmpty()
        fun names(k: Kind) = cats.firstOrNull { it.kind == k }?.names.orEmpty()
        allRows = ObjClass.entries.flatMap { c -> names(c.kind).sorted().map { ObjRow(c, it) } }
    }

    private fun rebuildRows() {
        val classes = categoryClasses[category.selectedIndex.coerceAtLeast(0)]
        val needle = filter.text.trim().lowercase()
        model.rows = allRows.filter { r ->
            r.objClass in classes && (needle.isEmpty() || r.name.lowercase().contains(needle)) && (!onlyGranted.isSelected || state.anyFor(r.objClass, r.name))
        }
        updateStatus()
    }

    private fun updateStatus() {
        val n = state.changes.size
        status.text = if (n > 0) t("security.changes", n) else " "
    }

    // ---------- правка ----------

    private fun setLevels(keys: List<PrivKey>, level: Int) {
        keys.forEach { state.set(it, level) }
        table.repaint(); fieldTable.repaint()
        updateStatus()
    }

    private fun selectedCells(): List<Pair<Int, Int>> {
        val rows = table.selectedRows; val cols = table.selectedColumns
        return rows.flatMap { r -> cols.map { c -> table.convertRowIndexToModel(r) to c } }
    }

    private fun selectedRows(): List<ObjRow> = table.selectedRows.map { model.rows[table.convertRowIndexToModel(it)] }

    private fun toggleSelected() {
        val keys = selectedCells().mapNotNull { (r, c) -> model.editableKey(r, c) }
        if (keys.isEmpty()) return
        setLevels(keys, if (state.level(keys.first()) == 0) 1 else 0)
    }

    private fun setSelected(level: Int) = setLevels(selectedCells().mapNotNull { (r, c) -> model.editableKey(r, c) }, level)

    private fun setSelectedRows(level: Int) =
        setLevels(selectedRows().filter { it.objClass != ObjClass.SYSTEM_TABLE }.flatMap { r -> r.objClass.privileges.map { PrivKey(r.objClass, r.name, it) } }, level)

    private fun selectedFieldKeys(): List<PrivKey> {
        val rows = fieldTable.selectedRows; val cols = fieldTable.selectedColumns
        return rows.flatMap { r -> cols.toList().mapNotNull { c -> val mr = fieldTable.convertRowIndexToModel(r); if (fieldModel.inherited(mr, c)) null else fieldModel.key(mr, c) } }
    }

    private fun toggleSelectedFields() {
        val keys = selectedFieldKeys()
        if (keys.isEmpty()) return
        setLevels(keys, if (state.level(keys.first()) == 0) 1 else 0)
    }

    private fun setSelectedFields(level: Int) = setLevels(selectedFieldKeys(), level)

    // ---------- права на поля ----------

    private fun showFields() {
        val rows = selectedRows().distinct()
        val one = rows.singleOrNull()?.takeIf { it.objClass in setOf(ObjClass.TABLE, ObjClass.VIEW) }
        if (one == null) { fieldPanel.isVisible = false; return }
        fieldPanel.isVisible = true
        (fieldPanel.getComponent(0) as JLabel).text = t("security.fieldsOf", one.name)
        fieldModel.table = one
        val cached = loadedFields[one.name]
        if (cached != null) { fieldModel.fields = cached; return }
        ctx.run({ m, _ -> m.columns(one.name) }) { r ->
            r.onSuccess { loadedFields[one.name] = it; if (fieldModel.table === one) fieldModel.fields = it }.onFailure { ctx.fail(it) }
        }
    }

    private fun apply() {
        val changes = state.changes
        if (changes.isEmpty() || !ctx.canWrite()) return
        ctx.apply(t("security.tab.privileges"), SecurityScripts.privileges(ctx.principal, changes, ctx.currentUser)) { ctx.reloadAll() }
    }
}
