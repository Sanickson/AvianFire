package avianfire

import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import javax.swing.ListSelectionModel
import java.awt.GridLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.sql.Connection
import javax.swing.DefaultComboBoxModel
import javax.swing.ListCellRenderer
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTable
import javax.swing.JTextField

/** Что разделам редактора таблицы нужно от самой вкладки. */
interface TableContext {
    val tableName: String
    val isView: Boolean
    val objectKind: Kind
    val editorHost: EditorHost
    val dialogParent: Component?
    fun <T> run(work: (Metadata, Connection) -> T, done: (Result<T>) -> Unit)

    /** Как [run], но на собственном соединении вкладки (долгое чтение данных не занимает общее); без него то же, что [run]. */
    fun <T> runOwn(work: (Metadata, Connection) -> T, done: (Result<T>) -> Unit) = run(work, done)

    /** Пока открыт курсор на собственном соединении, оно не закрывается по простою. */
    fun holdOwnConnection(hold: Boolean) {}
    fun apply(title: String, script: String, then: () -> Unit)

    /** Выполняет уже проверенный скрипт без повторного показа (его проверили в самом диалоге). */
    fun execute(script: String, then: () -> Unit)

    /** Ленивый режим базы: формы выполняют скрипт сразу, без вкладки проверки. */
    val lazyMode: Boolean get() = editorHost.entry.editMode == EditMode.LAZY

    val links: EditorLinks get() = EditorLinks(editorHost.objectsProvider, editorHost.openObject, editorHost.version, editorHost.dbProvider)

    /** Шаблоны имён новых индексов и ограничений базы. */
    val names: NameTemplates get() = editorHost.entry.nameTemplates

    fun fail(e: Throwable)

    /** Уведомления вкладки (docs/SPEC.md). */
    val notices: TabNotices

    /** Панель ошибки вкладки: действия вроде загрузки и записи данных стирают её в начале и закрывают при успехе. */
    val errors: ErrorPanel
    fun reloadAll()
    fun canWrite(): Boolean

    /** Выполняет один оператор целиком (без разбора по `;`), например CREATE OR ALTER PACKAGE. */
    fun runStatement(sql: String, then: () -> Unit)
}

/** Раздел вкладки редактора: загружается при первом показе. */
abstract class Section(val title: String, tipKey: String? = null, hotkey: HotkeyAction? = null) : JPanel(BorderLayout()) {
    /** Подсказка вкладки раздела: описание и, если у вкладки есть горячая клавиша, сочетание. */
    val tooltip: String? = TabTips.text(tipKey, hotkey)

    var loaded = false
        private set

    fun ensureLoaded() { if (!loaded) { loaded = true; load(); TabGap.mark(this) } }

    fun reload() { if (loaded) { load(); TabGap.mark(this) } }

    protected abstract fun load()

    /** Раздел выбран пользователем: фокус в его главный компонент (у данных таблицы это сама таблица), чтобы сразу работать с клавиатуры. */
    open fun focusMain() {}
}

private val standardTypes = listOf(
    "INTEGER", "BIGINT", "SMALLINT", "VARCHAR(100)", "CHAR(1)", "NUMERIC(18, 2)", "DECIMAL(18, 2)", "DOUBLE PRECISION", "FLOAT",
    "DATE", "TIME", "TIMESTAMP", "BOOLEAN", "BLOB SUB_TYPE TEXT", "BLOB SUB_TYPE BINARY",
)

fun domainNames(host: EditorHost): List<String> =
    host.objectsProvider()?.firstOrNull { it.kind == Kind.DOMAINS }?.names?.map { quoteIdentifier(it) } ?: emptyList()

/** Значение по умолчанию без ключевого слова DEFAULT (регистр литералов сохраняется) для сравнения. */
fun defaultKey(text: String): String? =
    normalizeDefault(text)?.removePrefix("DEFAULT ")?.removePrefix("default ")?.removePrefix("Default ")?.trim()

fun normalizeDefault(text: String): String? {
    val t = text.trim()
    if (t.isEmpty()) return null
    return if (t.startsWith("default ", true) || t.startsWith("= ")) t else "DEFAULT $t"
}

// ---------------------------------------------------------------- поля

/** Подтип BLOB словами: 0 бинарный, 1 текстовый. */
fun subTypeName(subType: Int) = when (subType) { 0 -> "Binary"; 1 -> "Text"; else -> subType.toString() }

class FieldsSection(private val ctx: TableContext, private val readOnly: Boolean = false) : Section(t("table.tab.fields"), "fields", HotkeyAction.TAB_TEXT) {
    private val model = ReadOnlyModel(
        listOf(
            "#", t("col.pk"), t("col.fk"), "UNQ", t("col.name"), t("col.type"), t("col.domain"), t("col.length"), t("col.precision"), t("col.scale"),
            t("col.subtype"), t("col.array"), "<html><s>NULL</s></html>", t("col.charset"), t("col.collation"), t("col.description"), "AI", t("col.computedBy"), t("col.default"), t("col.foreignTable"),
        ),
        columnClasses = mapOf(0 to Int::class.javaObjectType, 1 to javax.swing.Icon::class.java, 2 to javax.swing.Icon::class.java, 7 to Int::class.javaObjectType, 8 to Int::class.javaObjectType, 9 to Int::class.javaObjectType, 12 to Boolean::class.javaObjectType, 16 to Boolean::class.javaObjectType),
    )
    private val table = Ui.table(model, resizeOff = true)
    private var columns: List<ColumnInfo> = emptyList()
    private val deps = FieldDependenciesPanel(ctx)
    private val fieldsScroll = JScrollPane(table)
    private val body = JPanel(BorderLayout())
    private val split = JSplitPane(JSplitPane.VERTICAL_SPLIT).apply { resizeWeight = 0.65 }

    /** Панель зависимостей снизу: раскрытая делит место с таблицей полей, свёрнутая остаётся полоской заголовка. */
    private fun layoutBody() {
        body.removeAll()
        if (deps.open) {
            split.topComponent = fieldsScroll
            split.bottomComponent = deps
            body.add(split, BorderLayout.CENTER)
            javax.swing.SwingUtilities.invokeLater { split.setDividerLocation(0.65) }
        } else {
            body.add(fieldsScroll, BorderLayout.CENTER)
            body.add(deps, BorderLayout.SOUTH)
        }
        body.revalidate()
        body.repaint()
    }

    init {
        add(body, BorderLayout.CENTER)
        layoutBody()
        deps.onToggle = { layoutBody() }
        table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) deps.showField(selected()?.name) }
        if (!ctx.isView && !readOnly) {
            table.hot = mapOf(HotkeyAction.ITEM_ADD to { addField() }, HotkeyAction.ITEM_EDIT to { editField() }, HotkeyAction.ITEM_DELETE to { dropField() }, HotkeyAction.ITEM_UP to { move(-1) }, HotkeyAction.ITEM_DOWN to { move(1) })
            table.menu = { row ->
                listOfNotNull(
                    Ui.item(t("action.add"), HotkeyAction.ITEM_ADD) { addField() },
                    if (row >= 0) Ui.item(t("action.edit"), HotkeyAction.ITEM_EDIT) { editField() } else null,
                    if (row >= 0) Ui.item(t("action.delete"), HotkeyAction.ITEM_DELETE) { dropField() } else null,
                    if (row >= 0) Ui.item(t("menu.moveUp"), HotkeyAction.ITEM_UP) { move(-1) } else null,
                    if (row >= 0) Ui.item(t("menu.moveDown"), HotkeyAction.ITEM_DOWN) { move(1) } else null,
                    if (row >= 0) Ui.item(t("menu.copyName")) { selected()?.let { Ui.copyToClipboard(it.name) } } else null,
                )
            }
            add(
                Ui.buttons(
                    Ui.hotButton(t("action.add"), HotkeyAction.ITEM_ADD) { addField() },
                    Ui.hotButton(t("action.edit"), HotkeyAction.ITEM_EDIT) { editField() },
                    Ui.hotButton(t("action.delete"), HotkeyAction.ITEM_DELETE) { dropField() },
                    Ui.iconButton("up", t("menu.moveUp"), HotkeyAction.ITEM_UP) { move(-1) },
                    Ui.iconButton("down", t("menu.moveDown"), HotkeyAction.ITEM_DOWN) { move(1) },
                ),
                BorderLayout.NORTH,
            )
            table.addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) { if (e.clickCount == 2) editField() }
            })
        }
    }

    override fun load() {
        val previous = selected()?.name
        deps.resetDynamic()
        ctx.run({ m, _ -> m.columns(ctx.tableName) to (if (ctx.isView) emptyList() else m.constraints(ctx.tableName)) }) { r ->
            r.onSuccess { (list, constraints) ->
                columns = list
                val pk = constraints.filter { it.type == ConstraintType.PRIMARY }.flatMap { it.columns }.toSet()
                val unique = constraints.filter { it.type == ConstraintType.UNIQUE }.flatMap { it.columns }.toSet()
                val foreign = HashMap<String, String>()
                constraints.filter { it.type == ConstraintType.FOREIGN }.forEach { c ->
                    c.columns.forEachIndexed { i, col -> foreign[col] = "${c.refTable}.${c.refColumns.getOrNull(i) ?: ""}" }
                }
                model.rows = list.map { c ->
                    listOf(
                        c.position + 1, if (c.name in pk) Icons.key() else null, if (c.name in foreign) Icons.link() else null, if (c.name in unique) "✓" else "",
                        c.name, c.baseType.ifEmpty { c.typeText }, c.domain ?: "", c.length, c.precision, c.scale, c.subType?.let { subTypeName(it) } ?: "", c.arrayBounds, c.notNull,
                        if (c.baseType in setOf("CHAR", "VARCHAR") || (c.baseType == "BLOB" && c.subType == 1)) c.charset ?: "" else "",
                        c.effectiveCollation ?: "", c.description ?: "", c.identity != null, c.computedSource ?: "", c.defaultSource?.removePrefix("DEFAULT ")?.removePrefix("default ") ?: "", foreign[c.name] ?: "",
                    )
                }
                Ui.fitColumns(table, maxWidth = 320, capToHeader = setOf(15), includeHeader = false)
                val index = columns.indexOfFirst { it.name == previous }.takeIf { it >= 0 } ?: 0
                if (columns.isNotEmpty()) {
                    val view = table.convertRowIndexToView(index)
                    table.setRowSelectionInterval(view, view)
                } else {
                    deps.showField(null)
                }
            }.onFailure { ctx.fail(it) }
        }
    }

    private fun selected(): ColumnInfo? = Ui.selectedModelRow(table).let { if (it >= 0) columns.getOrNull(it) else null }

    /** Домены, кодировки и сортировки берутся из кэша базы ([Db.typeData]), который сбрасывается при обновлении списка объектов. */
    private fun withDialogData(then: (FieldDialogData) -> Unit) {
        val db = ctx.editorHost.dbProvider()
        db?.typeData?.let { return then(it) }
        ctx.run({ m, _ -> FieldDialogData(m.allDomains(), m.charsetNames(), m.collationsByCharset(), m.serverVersion) }) { r ->
            r.onSuccess { db?.typeData = it; then(it) }.onFailure { ctx.fail(it) }
        }
    }

    private fun addField() {
        if (!ctx.canWrite()) return
        withDialogData { data ->
            val dialog = FieldDialog(ctx.dialogParent, ctx.tableName, data, null, ctx.lazyMode, ctx.links, ctx.names)
            dialog.showDialog() ?: return@withDialogData
            ctx.execute(dialog.script) { ctx.reloadAll() }
        }
    }

    private fun editField() {
        val old = selected() ?: return
        if (old.computedSource != null || !ctx.canWrite()) return
        withDialogData { data ->
            val legacy = data.version < FbVersion.V3_0
            // для 2.5 заранее нужны поля первичного ключа (снять с них NOT NULL нельзя)
            ctx.run({ m, _ -> if (legacy) m.constraints(ctx.tableName).firstOrNull { it.type == ConstraintType.PRIMARY }?.columns.orEmpty().toSet() else emptySet() }) { r ->
                val pk = r.getOrNull() ?: emptySet()
                val dialog = FieldDialog(ctx.dialogParent, ctx.tableName, data, old, ctx.lazyMode, ctx.links, ctx.names, pk)
                val spec = dialog.showDialog() ?: return@run
                if (dialog.script.isBlank()) return@run
                if (legacy && spec.notNull && !old.ddlNotNull) {
                    // сервер 2.5 при правке системной таблицы не проверяет данные: NULL в поле сделали бы таблицу неизменяемой
                    ctx.run({ _, c -> FieldScript.countNulls(c, ctx.tableName, old.name) }) { n ->
                        n.onSuccess { nulls ->
                            if (nulls > 0) JOptionPane.showMessageDialog(ctx.dialogParent, t("field.notNull.hasNulls", old.name, nulls), t("common.error"), JOptionPane.ERROR_MESSAGE)
                            else ctx.execute(dialog.script) { ctx.reloadAll() }
                        }.onFailure { ctx.fail(it) }
                    }
                } else ctx.execute(dialog.script) { ctx.reloadAll() }
            }
        }
    }

    private fun dropField() {
        val c = selected() ?: return
        ctx.apply(t("field.drop"), "ALTER TABLE ${quoteIdentifier(ctx.tableName)} DROP ${quoteIdentifier(c.name)};\n") { ctx.reloadAll() }
    }

    private fun move(delta: Int) {
        val c = selected() ?: return
        val index = columns.indexOfFirst { it.name == c.name }
        val target = index + delta
        if (index < 0 || target < 0 || target >= columns.size) return
        ctx.apply(
            t("field.move"),
            "ALTER TABLE ${quoteIdentifier(ctx.tableName)} ALTER COLUMN ${quoteIdentifier(c.name)} POSITION ${columns[target].position + 1};\n",
        ) { ctx.reloadAll() }
    }
}

// ---------------------------------------------------------------- ограничения

class ConstraintsSection(private val ctx: TableContext) : Section(t("table.tab.constraints"), "constraints") {
    private val model = ReadOnlyModel(listOf(t("col.name"), t("col.type"), t("col.columns"), t("col.references"), t("col.options")))
    private val table = Ui.table(model)
    private var items: List<ConstraintInfo> = emptyList()

    init {
        add(JScrollPane(table), BorderLayout.CENTER)
        // «Добавить:» и кнопки видов: подсказка у каждой объясняет, что это за ограничение.
        fun kindButton(text: String, type: ConstraintType) = JButton(text).apply { toolTipText = kindTip(type); addActionListener { add(type) } }
        val toolbar = Ui.buttons(
            JLabel(t("constraint.addLabel")),
            kindButton("PK", ConstraintType.PRIMARY), kindButton("FK", ConstraintType.FOREIGN),
            kindButton("UNQ", ConstraintType.UNIQUE), kindButton("CHK", ConstraintType.CHECK),
            Ui.hotButton(t("action.delete"), HotkeyAction.ITEM_DELETE) { drop() },
        )
        add(toolbar, BorderLayout.NORTH)
        table.hot = mapOf(HotkeyAction.ITEM_ADD to { showAddMenu() }, HotkeyAction.ITEM_DELETE to { drop() })
        // «Добавить» в контекстном меню раскрывается подменю видов ограничений
        table.menu = { row -> listOfNotNull(addSubmenu(), if (row >= 0) Ui.item(t("action.delete"), HotkeyAction.ITEM_DELETE) { drop() } else null) }
    }

    private var wanted: String? = null

    /** Выбирает ограничение по имени; если список ещё читается, выбор делается после чтения. */
    fun select(name: String) { wanted = name; selectWanted() }

    private fun selectWanted() {
        val n = wanted ?: return
        val i = items.indexOfFirst { it.name == n }
        if (i < 0) return
        val v = table.convertRowIndexToView(i)
        if (v >= 0) { table.setRowSelectionInterval(v, v); table.scrollRectToVisible(table.getCellRect(v, 0, true)); wanted = null }
    }

    override fun load() {
        ctx.run({ m, _ -> m.constraints(ctx.tableName) }) { r ->
            r.onSuccess { list ->
                items = list
                model.rows = list.map { c ->
                    listOf(
                        c.name, c.type.sql, c.columns.joinToString(", "),
                        if (c.refTable != null) "${c.refTable} (${c.refColumns.joinToString(", ")})" else "",
                        when (c.type) {
                            ConstraintType.FOREIGN -> listOfNotNull(c.updateRule?.let { "ON UPDATE $it" }, c.deleteRule?.let { "ON DELETE $it" }).joinToString(" ")
                            ConstraintType.CHECK -> c.checkSource ?: ""
                            else -> ""
                        },
                    )
                }
                selectWanted()
            }.onFailure { ctx.fail(it) }
        }
    }

    private fun drop() {
        val c = Ui.selectedModelRow(table).let { if (it >= 0) items.getOrNull(it) else null } ?: return
        ctx.apply(t("constraint.drop"), Ddl.dropConstraint(ctx.tableName, c.name)) { ctx.reloadAll() }
    }

    private val kinds = listOf(ConstraintType.PRIMARY, ConstraintType.UNIQUE, ConstraintType.FOREIGN, ConstraintType.CHECK)

    private fun kindTitle(type: ConstraintType) = when (type) {
        ConstraintType.PRIMARY -> t("constraint.add.primary")
        ConstraintType.UNIQUE -> t("constraint.add.unique")
        ConstraintType.FOREIGN -> t("constraint.add.foreign")
        ConstraintType.CHECK -> t("constraint.add.check")
    }

    private fun kindTip(type: ConstraintType) = when (type) {
        ConstraintType.PRIMARY -> t("constraint.tip.primary")
        ConstraintType.UNIQUE -> t("constraint.tip.unique")
        ConstraintType.FOREIGN -> t("constraint.tip.foreign")
        ConstraintType.CHECK -> t("constraint.tip.check")
    }

    /** Меню видов ограничений: у каждого вида своя форма. */
    private fun addMenu(): javax.swing.JPopupMenu = javax.swing.JPopupMenu().apply {
        kinds.forEach { k -> add(Ui.item(kindTitle(k)) { add(k) }) }
    }

    /** Горячая клавиша добавления: меню видов у верхнего левого угла таблицы. */
    private fun showAddMenu() = addMenu().show(table, 24, 24)

    private fun addSubmenu() = javax.swing.JMenu(t("action.add")).apply {
        Ui.iconFor(t("action.add"))?.let { icon = it }
        kinds.forEach { k -> add(Ui.item(kindTitle(k)) { add(k) }) }
    }

    private fun add(type: ConstraintType) {
        if (!ctx.canWrite()) return
        val oldPk = if (type == ConstraintType.PRIMARY) items.firstOrNull { it.type == ConstraintType.PRIMARY } else null
        if (oldPk != null && JOptionPane.showConfirmDialog(
                ctx.dialogParent, t("constraint.pkReplace", oldPk.name, oldPk.columns.joinToString(", ")), t("constraint.new"),
                JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE,
            ) != JOptionPane.YES_OPTION
        ) return
        ctx.run({ m, _ ->
            // внешние ключи на старый первичный ключ: перед заменой их надо снять, потом вернуть
            val fks = if (oldPk != null) m.referencingPrimaryKey(ctx.tableName).map { (c, tbl) -> tbl to m.constraints(tbl).first { it.name == c } } else emptyList()
            m.columns(ctx.tableName) to fks
        }) { r ->
            r.onSuccess { (cols, fks) -> showDialog(cols, type, oldPk?.let { PkReplacement(it, fks) }) }.onFailure { ctx.fail(it) }
        }
    }

    /** Замена первичного ключа: прежний ключ и внешние ключи (таблица, ограничение), которые на него ссылаются. */
    private class PkReplacement(val old: ConstraintInfo, val references: List<Pair<String, ConstraintInfo>>)

    /** Скрипт замены: внешние ключи на прежний ключ снимаются, ключ пересоздаётся, подходящие внешние ключи возвращаются. */
    private fun replacePk(r: PkReplacement, newColumns: List<String>, add: String): String = buildString {
        if (r.references.isNotEmpty()) append("-- ").append(t("constraint.replace.dropRefs")).append('\n')
        r.references.forEach { (tbl, c) -> append(Ddl.dropConstraint(tbl, c.name)) }
        append("-- ").append(t("constraint.replace.pk")).append('\n')
        append(Ddl.dropConstraint(ctx.tableName, r.old.name))
        append(add)
        if (r.references.isNotEmpty()) append("-- ").append(t("constraint.replace.restore")).append('\n')
        r.references.forEach { (tbl, c) ->
            // внешний ключ возвращается, только если ссылается на те же столбцы, что в новом ключе
            if (c.refColumns == newColumns) append(Ddl.addConstraint(tbl, c))
            else append("-- ").append(t("constraint.replace.skipped", c.name, tbl, c.refColumns.joinToString(", "))).append('\n')
        }
    }

    private fun showDialog(columnInfos: List<ColumnInfo>, chosen: ConstraintType, replace: PkReplacement? = null) {
        val columns = columnInfos.map { it.name }
        val localInfo = columnInfos.associateBy { it.name }
        val prefix = replace?.old?.name?.takeIf { !it.startsWith("INTEG_") && !it.startsWith("RDB$") } ?: NameTemplates.prefix(ctx.names.forType(chosen), ctx.tableName)
        val name = JTextField(prefix, 24).apply {
            putClientProperty(com.formdev.flatlaf.FlatClientProperties.SELECT_ALL_ON_FOCUS_POLICY, com.formdev.flatlaf.FlatClientProperties.SELECT_ALL_ON_FOCUS_POLICY_NEVER)
            caretPosition = text.length
        }
        val picker = CheckList(columns)
        // высота списка столбцов по их числу: без пустого места, но не больше разумного
        val listHeight = (columns.size * 26 + 8).coerceIn(110, 380)
        val tables = ctx.editorHost.objectsProvider()?.firstOrNull { it.kind == Kind.TABLES }?.names ?: emptyList()
        val refPicker = CheckList(emptyList())
        val onUpdate = JComboBox(arrayOf("NO ACTION", "CASCADE", "SET NULL", "SET DEFAULT"))
        val onDelete = JComboBox(arrayOf("NO ACTION", "CASCADE", "SET NULL", "SET DEFAULT"))
        val check = javax.swing.JTextArea(5, 24).apply { lineWrap = true; wrapStyleWord = true; border = BorderFactory.createEmptyBorder(3, 5, 3, 5) }
        val pairs = JLabel(" ")
        val checks = JLabel(" ")
        // имя индекса ограничения (USING INDEX): по умолчанию как у ограничения, а не системное RDB$PRIMARYn
        val sameIndex = JCheckBox(t("constraint.sameIndex"), true).apply { toolTipText = t("constraint.sameIndex.tip") }
        val indexDesc = JCheckBox(t("index.descending"))
        sameIndex.addActionListener { indexDesc.isEnabled = sameIndex.isSelected }
        val indexOptions = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0)).apply { add(sameIndex); add(javax.swing.Box.createHorizontalStrut(16)); add(indexDesc) }
        // выбранные столбцы по порядку отметки: порядок в ключе важен
        val order = JLabel(" ")
        fun updateOrder() { order.text = picker.checked.let { if (it.isEmpty()) " " else t("constraint.order", it.joinToString(", ")) } }

        // Проверка внешнего ключа до выполнения: ссылка на ключ родителя и совместимость типов.
        var parentKeys: List<Pair<ConstraintType, List<String>>>? = null
        var parentInfo: Map<String, ColumnInfo> = emptyMap()
        var fkError: String? = null
        fun esc(x: String) = x.replace("&", "&amp;").replace("<", "&lt;")
        // Совместимость по проверке сервера: числа по хранению (NUMERIC(p) хранится как SMALLINT, INTEGER или BIGINT), тексты по набору и сортировке; длина и масштаб не мешают.
        fun keyClass(c: ColumnInfo): String {
            val b = c.baseType.ifBlank { c.typeText }.uppercase()
            return when (b) {
                "CHAR", "VARCHAR" -> "TEXT ${c.charset ?: ""} ${c.effectiveCollation ?: ""}"
                "NUMERIC", "DECIMAL" -> (c.precision ?: 18).let { p -> if (b == "NUMERIC" && p <= 4) "SMALLINT" else if (p <= 9) "INTEGER" else "BIGINT" }
                else -> b
            }
        }

        // Столбцы связываются по порядку в списках: показываем пары, чтобы было видно, что с чем сопоставлено.
        fun updatePairs() {
            val l = picker.checked
            val r = refPicker.checked
            val red = "#C62828"
            val orange = "#E65100"
            val problems = mutableListOf<String>()
            val warnings = mutableListOf<String>()
            pairs.foreground = javax.swing.UIManager.getColor("Label.foreground")
            // пары видны, когда выбраны столбцы с обеих сторон; несовпадение числа сообщается один раз, в проверках ниже
            pairs.text = if (l.isEmpty() || r.isEmpty() || l.size != r.size) " " else l.zip(r).joinToString(",  ") { (a, b) -> "$a → $b" }
            if (l.isNotEmpty() && r.isNotEmpty() && l.size != r.size) problems += t("constraint.pairs.mismatch", l.size, r.size)
            if (l.isNotEmpty() && l.size == r.size) {
                val keys = parentKeys
                if (keys != null && keys.none { it.second == r }) {
                    problems += t("constraint.fk.notKey", keys.joinToString("; ") { (k, c) -> "${if (k == ConstraintType.PRIMARY) "PK" else "UNQ"} (${c.joinToString(", ")})" }.ifEmpty { t("constraint.fk.noKeys") })
                }
                l.zip(r).forEach { (a, b) ->
                    val la = localInfo[a]
                    val rb = parentInfo[b]
                    if (la != null && rb != null) {
                        if (keyClass(la) != keyClass(rb)) problems += t("constraint.fk.type", a, la.typeText, b, rb.typeText)
                        else if (la.baseType.uppercase() in setOf("NUMERIC", "DECIMAL") && rb.baseType.uppercase() in setOf("NUMERIC", "DECIMAL") && (la.scale ?: 0) != (rb.scale ?: 0)) {
                            warnings += t("constraint.fk.typeDiffers", a, la.typeText, b, rb.typeText)
                        }
                    }
                }
            }
            fkError = problems.firstOrNull()
            val html = problems.map { "<font color='$red'>${esc(it)}</font>" } + warnings.map { "<font color='$orange'>${esc(it)}</font>" }
            checks.text = if (html.isEmpty()) " " else "<html>${html.joinToString("<br>")}</html>"
        }
        picker.onChange = { updatePairs(); updateOrder() }
        refPicker.onChange = { updatePairs() }

        fun loadRef(rt: String?) {
            parentKeys = null
            parentInfo = emptyMap()
            if (rt == null) { refPicker.setItems(emptyList(), emptyList()); return }
            ctx.run({ m, _ ->
                val infos = m.columns(rt)
                val keys = m.constraints(rt).filter { it.type == ConstraintType.PRIMARY || it.type == ConstraintType.UNIQUE }.map { it.type to it.columns }
                Triple(infos, keys, keys.firstOrNull { it.first == ConstraintType.PRIMARY }?.second ?: emptyList())
            }) { r ->
                // поля первичного ключа выбираются сразу (в порядке ключа): на них внешний ключ ссылается чаще всего
                r.onSuccess { (infos, keys, pk) ->
                    parentInfo = infos.associateBy { it.name }
                    parentKeys = keys
                    refPicker.setItems(infos.map { it.name }, pk)
                }
            }
        }
        val refTable = TableCombo(tables) { loadRef(it) }

        fun titled(title: String, body: JComponent) = JPanel(BorderLayout(0, 4)).apply { add(JLabel(title), BorderLayout.NORTH); add(body, BorderLayout.CENTER) }
        val form = when (chosen) {
            // список столбцов занимает всё свободное место, под ним порядок отмеченных
            ConstraintType.PRIMARY, ConstraintType.UNIQUE -> JPanel(BorderLayout(0, 8)).apply {
                putClientProperty("fillHeight", true)
                add(Forms.grid(t("col.name") to name, "" to indexOptions), BorderLayout.NORTH)
                add(titled(t("col.columns"), JScrollPane(picker)), BorderLayout.CENTER)
                add(order, BorderLayout.SOUTH)
            }
            ConstraintType.FOREIGN -> JPanel(BorderLayout(0, 8)).apply {
                putClientProperty("fillHeight", true)
                add(Forms.grid(t("col.name") to name, "" to indexOptions), BorderLayout.NORTH)
                add(
                    JPanel(GridLayout(1, 2, 12, 0)).apply {
                        add(titled(t("constraint.colsLocal"), JScrollPane(picker)))
                        add(JPanel(BorderLayout(0, 6)).apply {
                            add(titled(t("constraint.refTable"), refTable), BorderLayout.NORTH)
                            add(titled(t("constraint.refColumns"), JScrollPane(refPicker)), BorderLayout.CENTER)
                        })
                        preferredSize = Dimension(10, 300)
                    },
                    BorderLayout.CENTER,
                )
                add(JPanel(BorderLayout(0, 4)).apply {
                    add(JPanel(BorderLayout(0, 2)).apply { add(pairs, BorderLayout.NORTH); add(checks, BorderLayout.CENTER) }, BorderLayout.NORTH)
                    add(Forms.grid("ON UPDATE" to onUpdate, "ON DELETE" to onDelete), BorderLayout.CENTER)
                }, BorderLayout.SOUTH)
            }
            ConstraintType.CHECK -> Forms.grid(t("col.name") to name, t("constraint.check") to JScrollPane(check))
        }
        val size = when (chosen) {
            ConstraintType.FOREIGN -> Dimension(820, 680)
            ConstraintType.CHECK -> Dimension(620, 330)
            else -> Dimension(560, listHeight + 250)
        }
        // Форма и вкладка со скриптом в одном окне: «Отмена» на скрипте не теряет введённое.
        while (true) {
            val script = CreateDialog.show(ctx.dialogParent, kindTitle(chosen).removeSuffix("…"), form, ctx.lazyMode, size = size, links = ctx.links, focus = name) {
                val cols = picker.checked
                val tbl = quoteIdentifier(ctx.tableName)
                val cname = name.text.trim().ifEmpty { null }
                val clause = (if (cname != null) "CONSTRAINT ${quoteIdentifier(cname)} " else "")
                // USING INDEX: индекс ключа получает имя ограничения (и направление), а не системное
                val using = if (sameIndex.isSelected && cname != null) " USING ${if (indexDesc.isSelected) "DESC " else ""}INDEX ${quoteIdentifier(cname)}" else ""
                val body = when (chosen) {
                    ConstraintType.PRIMARY, ConstraintType.UNIQUE -> {
                        require(cols.isNotEmpty()) { t("constraint.noColumns") }
                        "${chosen.sql} (${cols.joinToString(", ") { quoteIdentifier(it) }})$using"
                    }
                    ConstraintType.FOREIGN -> {
                        val rt = refTable.selected
                        val rc = refPicker.checked
                        require(cols.isNotEmpty()) { t("constraint.noColumns") }
                        require(rt != null) { t("constraint.noRefTable") }
                        require(rc.isNotEmpty()) { t("constraint.noRefColumns") }
                        fkError?.let { throw IllegalArgumentException(it) }
                        "FOREIGN KEY (${cols.joinToString(", ") { quoteIdentifier(it) }}) REFERENCES ${quoteIdentifier(rt)} (${rc.joinToString(", ") { quoteIdentifier(it) }})" +
                            (onUpdate.selectedItem as String).let { if (it == "NO ACTION") "" else " ON UPDATE $it" } +
                            (onDelete.selectedItem as String).let { if (it == "NO ACTION") "" else " ON DELETE $it" } + using
                    }
                    ConstraintType.CHECK -> {
                        val expr = check.text.trim()
                        require(expr.isNotEmpty()) { t("constraint.noCheck") }
                        if (Regex("^check\\s*\\(", RegexOption.IGNORE_CASE).containsMatchIn(expr)) expr else "CHECK ($expr)"
                    }
                }
                val add = "ALTER TABLE $tbl ADD $clause$body;\n"
                if (replace == null) add else replacePk(replace, cols, add)
            } ?: return
            // Начало имени (оканчивается на «_») осталось как есть: перед выполнением уточняем.
            if (replace == null && name.text.trim() == prefix && prefix.endsWith("_") &&
                JOptionPane.showConfirmDialog(ctx.dialogParent, t("constraint.nameUnchanged", prefix), t("constraint.new"), JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE) != JOptionPane.YES_OPTION
            ) continue
            ctx.execute(script) { ctx.reloadAll() }
            break
        }
    }
}

/** Список с галочками: отмеченные считаются выбранными (клик по строке или пробел переключают), `checked` идёт в порядке отметки (у отмеченных виден номер): порядок столбцов в ключе и индексе важен. */
class CheckList(items: List<String>, preset: Collection<String> = emptyList()) : JList<String>() {
    private val marks = LinkedHashSet<String>()
    var onChange: () -> Unit = {}

    val checked: List<String> get() = marks.toList()

    init {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        val box = JCheckBox().apply { isOpaque = true }
        cellRenderer = ListCellRenderer { _, value, _, selected, _ ->
            box.text = if (value in marks) "${marks.toList().indexOf(value) + 1}.  $value" else value
            box.isSelected = value in marks
            val checkedRow = value in marks
            // отмеченные строки подсвечены, чтобы выбор был виден и без галочки
            val sel = javax.swing.UIManager.getColor("List.selectionBackground")
            box.background = when {
                checkedRow -> (javax.swing.UIManager.getColor("Component.accentColor") ?: sel).let { java.awt.Color(it.red, it.green, it.blue, 255) }.let { blend(it, background, 0.82f) }
                else -> background
            }
            box.foreground = foreground
            box
        }
        addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                val i = locationToIndex(e.point)
                if (i >= 0 && getCellBounds(i, i).contains(e.point)) toggle(model.getElementAt(i))
            }
        })
        addKeyListener(object : java.awt.event.KeyAdapter() {
            override fun keyPressed(e: java.awt.event.KeyEvent) {
                if (e.keyCode == java.awt.event.KeyEvent.VK_SPACE && selectedValue != null) { toggle(selectedValue); e.consume() }
            }
        })
        setItems(items, preset)
    }

    private fun blend(a: java.awt.Color, b: java.awt.Color, keep: Float) =
        java.awt.Color((a.red * (1 - keep) + b.red * keep).toInt(), (a.green * (1 - keep) + b.green * keep).toInt(), (a.blue * (1 - keep) + b.blue * keep).toInt())

    private fun toggle(name: String) {
        if (!marks.remove(name)) marks += name
        repaint()
        onChange()
    }

    fun setItems(items: List<String>, preset: Collection<String> = emptyList()) {
        marks.clear()
        marks += preset.filter { it in items }  // порядок предустановки (например, порядок полей первичного ключа) сохраняется
        setListData(items.toTypedArray())
        onChange()
    }
}

/** Поле ввода имени таблицы: при наборе под ним выпадает список подходящих имён (по любой части слова). */
class TableCombo(private val all: List<String>, private val onSelect: (String?) -> Unit) : JPanel(BorderLayout()) {
    // Обычный JComboBox внутри панели: у наследника JComboBox с включённой правкой в init FlatLaf не создаёт редактор.
    private val items = DefaultComboBoxModel<String>()
    private val combo = JComboBox(items)
    private val field get() = combo.editor.editorComponent as JTextField
    private var adjusting = false
    private var picked = false
    private var current: String? = null

    val selected: String? get() = current

    init {
        combo.isEditable = true
        combo.maximumRowCount = 10
        add(combo, BorderLayout.CENTER)
        refill("")
        items.selectedItem = null
        field.text = ""
        field.putClientProperty(com.formdev.flatlaf.FlatClientProperties.PLACEHOLDER_TEXT, t("common.search"))
        // выбор из выпавшего списка (мышью или Enter)
        combo.addActionListener { if (!adjusting) picked = true }
        field.document.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent) = typed()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent) = typed()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent) {}
        })
    }

    private fun refill(query: String) {
        adjusting = true
        val text = field.text
        items.removeAllElements()
        val q = query.lowercase()
        all.filter { q.isEmpty() || q in it.lowercase() }.forEach { items.addElement(it) }
        items.selectedItem = null
        field.text = text
        adjusting = false
    }

    private fun typed() {
        if (adjusting) return
        javax.swing.SwingUtilities.invokeLater {
            val text = field.text.trim()
            val exact = all.firstOrNull { it.equals(text, ignoreCase = true) }
            if (exact != current) { current = exact; onSelect(exact) }
            if (picked) { picked = false; return@invokeLater }
            refill(text)
            if (items.size > 0 && field.isShowing && text.isNotEmpty() && exact?.let { items.size == 1 && items.getElementAt(0) == it } != true) combo.showPopup() else combo.hidePopup()
        }
    }
}

// ---------------------------------------------------------------- индексы

class IndicesSection(private val ctx: TableContext) : Section(t("table.tab.indices"), "indices") {
    private val model = ReadOnlyModel(
        listOf(t("col.name"), t("col.unique"), t("col.direction"), t("col.status"), t("col.columns"), t("col.selectivity"), t("col.constraint")),
    )
    private val table = Ui.table(model)
    private var items: List<IndexInfo> = emptyList()

    init {
        add(JScrollPane(table), BorderLayout.CENTER)
        add(
            Ui.buttons(
                Ui.hotButton(t("action.add"), HotkeyAction.ITEM_ADD) { add() },
                Ui.hotButton(t("action.delete"), HotkeyAction.ITEM_DELETE) { drop() },
                Ui.button(t("index.toggle")) { toggle() },
                Ui.button(t("index.statistics")) { statistics() },
            ),
            BorderLayout.NORTH,
        )
        table.hot = mapOf(HotkeyAction.ITEM_ADD to { add() }, HotkeyAction.ITEM_DELETE to { drop() })
        table.menu = { row ->
            listOfNotNull(
                Ui.item(t("action.add"), HotkeyAction.ITEM_ADD) { add() },
                if (row >= 0) Ui.item(t("action.delete"), HotkeyAction.ITEM_DELETE) { drop() } else null,
                if (row >= 0) Ui.item(t("index.toggle")) { toggle() } else null,
                if (row >= 0) Ui.item(t("index.statistics")) { statistics() } else null,
            )
        }
    }

    override fun load() {
        ctx.run({ m, _ -> m.indices(ctx.tableName) }) { r ->
            r.onSuccess { list ->
                items = list
                model.rows = list.map { i ->
                    listOf(
                        i.name, if (i.unique) "✓" else "", if (i.descending) "DESC" else "ASC", if (i.inactive) t("index.inactive") else t("index.active"),
                        i.expression ?: i.columns.joinToString(", "), i.selectivity?.let { "%.6f".format(it) } ?: "", i.constraintName ?: "",
                    )
                }
            }.onFailure { ctx.fail(it) }
        }
    }

    private fun selected(): IndexInfo? = Ui.selectedModelRow(table).let { if (it >= 0) items.getOrNull(it) else null }

    private fun drop() {
        val i = selected() ?: return
        if (i.constraintName != null) {
            JOptionPane.showMessageDialog(ctx.dialogParent, t("index.byConstraint"), t("common.error"), JOptionPane.INFORMATION_MESSAGE)
            return
        }
        ctx.apply(t("index.drop"), Ddl.dropIndex(i.name)) { ctx.reloadAll() }
    }

    private fun toggle() {
        val i = selected() ?: return
        ctx.apply(t("index.toggle"), "ALTER INDEX ${quoteIdentifier(i.name)} ${if (i.inactive) "ACTIVE" else "INACTIVE"};\n") { ctx.reloadAll() }
    }

    private fun statistics() {
        val i = selected() ?: return
        ctx.apply(t("index.statistics"), "SET STATISTICS INDEX ${quoteIdentifier(i.name)};\n") { ctx.reloadAll() }
    }

    private fun add() {
        if (!ctx.canWrite()) return
        ctx.run({ m, _ -> m.columns(ctx.tableName).filter { it.computedSource == null }.map { it.name } }) { r ->
            r.onSuccess { cols ->
                // Имя начинается с ТАБЛИЦА_IDX_: остаётся дописать суть. Если префикс не тронули, перед созданием спрашиваем.
                val prefix = NameTemplates.prefix(ctx.names.indexTemplate, ctx.tableName)
                val name = JTextField(prefix, 24).apply {
                    putClientProperty(com.formdev.flatlaf.FlatClientProperties.SELECT_ALL_ON_FOCUS_POLICY, com.formdev.flatlaf.FlatClientProperties.SELECT_ALL_ON_FOCUS_POLICY_NEVER)
                    caretPosition = text.length
                }
                val unique = JCheckBox(t("col.unique"))
                val desc = JCheckBox(t("index.descending"))
                val picker = CheckList(cols)
                val order = JLabel(" ")
                picker.onChange = { order.text = picker.checked.let { if (it.isEmpty()) " " else t("constraint.order", it.joinToString(", ")) } }
                // индекс по выражению: COMPUTED BY (выражение), столбцы тогда не нужны
                val byExpr = JCheckBox(t("index.byExpression")).apply { toolTipText = t("index.byExpression.tip") }
                val expr = javax.swing.JTextArea(4, 24).apply { lineWrap = true; wrapStyleWord = true; border = BorderFactory.createEmptyBorder(3, 5, 3, 5) }
                val cards = java.awt.CardLayout()
                val center = JPanel(cards).apply {
                    add(JPanel(BorderLayout(0, 4)).apply { add(JLabel(t("col.columns")), BorderLayout.NORTH); add(JScrollPane(picker), BorderLayout.CENTER) }, "columns")
                    add(JPanel(BorderLayout(0, 4)).apply { add(JLabel(t("index.expression")), BorderLayout.NORTH); add(JScrollPane(expr), BorderLayout.CENTER) }, "expr")
                }
                byExpr.addActionListener {
                    cards.show(center, if (byExpr.isSelected) "expr" else "columns")
                    order.isVisible = !byExpr.isSelected
                }
                val form = JPanel(BorderLayout(0, 8)).apply {
                    putClientProperty("fillHeight", true)
                    add(Forms.grid(t("col.name") to name, "" to unique, "" to desc, "" to byExpr), BorderLayout.NORTH)
                    add(center, BorderLayout.CENTER)
                    add(order, BorderLayout.SOUTH)
                }
                while (true) {
                    val script = CreateDialog.show(ctx.dialogParent, t("index.new"), form, ctx.lazyMode, size = Dimension(600, (cols.size * 26 + 250).coerceIn(400, 700)), links = ctx.links, focus = name) {
                        val chosen = picker.checked
                        val source = expr.text.trim().removeSuffix(";").trim()
                        if (byExpr.isSelected) require(source.isNotEmpty()) { t("index.noExpression") } else require(chosen.isNotEmpty()) { t("index.noColumns") }
                        val idxName = name.text.trim().ifEmpty { NameTemplates.name(ctx.names.indexTemplate, ctx.tableName, if (byExpr.isSelected) listOf("EXPR") else chosen) }
                        // выражение всегда в скобках: COMPUTED BY (выражение)
                        Ddl.createIndex(IndexInfo(idxName, ctx.tableName, unique.isSelected, desc.isSelected, false, if (byExpr.isSelected) emptyList() else chosen, if (byExpr.isSelected) "($source)" else null, null, null))
                    } ?: return@onSuccess
                    if (name.text.trim() == prefix && prefix.endsWith("_") &&
                        JOptionPane.showConfirmDialog(ctx.dialogParent, t("index.nameUnchanged", prefix), t("index.new"), JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE) != JOptionPane.YES_OPTION
                    ) continue
                    ctx.execute(script) { ctx.reloadAll() }
                    break
                }
            }.onFailure { ctx.fail(it) }
        }
    }
}

// ---------------------------------------------------------------- зависимости

/** Состояние галочек запоминается до закрытия приложения. */
private var depsOpsRemembered = false
private var depsEsRemembered = false

class DependenciesSection(private val ctx: TableContext) : Section(t("table.tab.dependencies"), "dependencies", HotkeyAction.TAB_DEPENDENCIES) {
    private class Computed(
        val extraUsed: List<DependencyInfo>,
        val extraDepends: List<DependencyInfo>,
        val usedOps: Map<String, String>,
        val dependsOps: Map<String, String>,
        /** Объекты, у которых нашёлся EXECUTE STATEMENT с обращением к нужному объекту (ключ `код:имя`). */
        val esUsed: Set<String>,
        val esDepends: Set<String>,
    )

    private val opsBox = JCheckBox(t("deps.ops"))
    private val esBox = JCheckBox(t("deps.es"))
    private val progress = javax.swing.JProgressBar().apply { isIndeterminate = true; preferredSize = java.awt.Dimension(110, 12); isVisible = false }
    private val statusLabel = JLabel(" ")
    private var depends: List<DependencyInfo> = emptyList()
    private var used: List<DependencyInfo> = emptyList()
    private var esObjects: List<Triple<Int, String, String>>? = null
    private var generation = 0
    private val open = { kind: Kind, name: String -> ctx.editorHost.openObject(kind, name) }
    private val usedTree = DependencyTree(open)
    private val dependsTree = DependencyTree(open)

    /** У процедуры и функции: заменить её вызовы другой процедурой, функцией или выражением во всех использующих её объектах ([ReplaceCallDialog]). */
    private val replaceButton = javax.swing.JButton(t("replaceCall.button"), Icons.action("replace")).apply {
        toolTipText = t("replaceCall.button.tip")
        isFocusable = false
        iconTextGap = 8
        margin = java.awt.Insets(3, 10, 3, 12)
        isVisible = ctx.objectKind == Kind.PROCEDURES || ctx.objectKind == Kind.INTERNAL_FUNCTIONS
        addActionListener { replaceCall() }
    }

    private fun replaceCall() {
        val kind = ctx.objectKind
        val name = ctx.tableName
        ctx.run({ m, _ ->
            val routine = (if (kind == Kind.PROCEDURES) m.procedure(name) else m.function(name)) ?: throw IllegalArgumentException(t("replaceCall.noRoutine", name))
            val (objects, others) = UdfRetirement.callUsage(m, name)
            ReplaceCallDialog.Target(kind, name, routine.inputs.map { it.realType ?: it.typeText }, objects, others)
        }) { r ->
            // окно модальное: показывается после возврата из этого обработчика, иначе операция вкладки (крутилка и время в заголовке) считалась бы идущей, пока окно открыто
            r.onSuccess { target ->
                javax.swing.SwingUtilities.invokeLater {
                    ReplaceCallDialog.show(
                        ctx.dialogParent ?: this, target, "",
                        build = { template, done -> ctx.run({ m, _ -> UdfRetirement.planCallReplacement(m, kind, name, template, ctx.editorHost.version()) }, done) },
                        openScript = { script -> ctx.editorHost.openScript(script); ctx.notices.success(t("replaceCall.done"), always = true) },
                        context = EditorContext.of(ctx.editorHost),
                    )
                }
            }.onFailure { ctx.fail(it) }
        }
    }

    init {
        fun panel(title: String, tree: DependencyTree) = JPanel(BorderLayout()).apply {
            add(JLabel(title).apply { border = javax.swing.BorderFactory.createEmptyBorder(4, 6, 4, 6) }, BorderLayout.NORTH)
            add(JScrollPane(tree), BorderLayout.CENTER)
        }
        // Чаще нужно знать, что использует объект сам, поэтому «кто использует» слева.
        val usedTitle = t("deps.usedBy").replace("%s", ctx.tableName)
        val dependsTitle = t("deps.dependsOn").replace("%s", ctx.tableName)
        opsBox.toolTipText = t("deps.ops.tip")
        esBox.toolTipText = t("deps.es.tip")
        opsBox.isSelected = depsOpsRemembered
        esBox.isSelected = depsEsRemembered
        usedTree.showOps(opsBox.isSelected)
        dependsTree.showOps(opsBox.isSelected)
        usedTree.showEs(esBox.isSelected)
        dependsTree.showEs(esBox.isSelected)
        opsBox.addActionListener {
            depsOpsRemembered = opsBox.isSelected
            usedTree.showOps(opsBox.isSelected)
            dependsTree.showOps(opsBox.isSelected)
            refresh()
        }
        esBox.addActionListener {
            depsEsRemembered = esBox.isSelected
            usedTree.showEs(esBox.isSelected)
            dependsTree.showEs(esBox.isSelected)
            refresh()
        }
        add(JPanel(BorderLayout()).apply {
            add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 8, 2)).apply { add(opsBox); add(esBox); add(progress); add(statusLabel) }, BorderLayout.CENTER)
            // кнопка замены вызова у правого края (только у процедуры и функции)
            add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 8, 2)).apply { add(replaceButton) }, BorderLayout.EAST)
        }, BorderLayout.NORTH)
        add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, panel(usedTitle, usedTree), panel(dependsTitle, dependsTree)).apply { resizeWeight = 0.5 }, BorderLayout.CENTER)
    }

    private val order = listOf(
        Kind.DOMAINS, Kind.TABLES, Kind.VIEWS, Kind.PROCEDURES, Kind.INTERNAL_FUNCTIONS, Kind.PACKAGES,
        Kind.TRIGGERS, Kind.EXCEPTIONS, Kind.GENERATORS, Kind.INDEXES,
    )

    /** Категории без объектов не показываются: на экране остаётся только то, что есть. */
    private fun categories(items: List<DependencyInfo>): List<DepCategory> {
        val known = ctx.editorHost.objectsProvider()
        val grouped = items.mapNotNull { d ->
            val kind = when (d.typeCode) {
                3 -> Kind.TABLES
                else -> ObjectKinds.fromDependency(d.typeCode, d.name, known)
            }?.let { if (it == Kind.SYSTEM_TABLES) Kind.TABLES else it }
            kind?.let { it to d }
        }.groupBy({ it.first }, { it.second })
        return order.mapNotNull { kind ->
            val rows = grouped[kind] ?: return@mapNotNull null
            DepCategory(
                kind,
                rows.groupBy { it.name }.toSortedMap().map { (name, list) ->
                    DepObject(name, list.first().typeCode, list.mapNotNull { it.field }.distinct().sorted())
                },
            )
        }
    }

    private fun union(a: String?, b: String) = "SUID".filter { it in (a ?: "") || it in b }

    /** Операции над полями [table] в [source]; ключ `f:код:объект:поле`. */
    private fun fieldOps(into: MutableMap<String, String>, key: Pair<Int, String>, source: String, table: String, group: List<DependencyInfo>) {
        val fields = group.mapNotNull { it.field }.distinct()
        if (fields.isEmpty()) return
        DependencyOps.detectFields(source, table, fields).forEach { (f, ops) -> into["f:${key.first}:${key.second}:$f"] = ops }
    }

    private fun ownTypeCode() = when (ctx.objectKind) {
        Kind.VIEWS -> 1
        Kind.TRIGGERS -> 2
        Kind.PROCEDURES -> 5
        Kind.INTERNAL_FUNCTIONS -> 15
        Kind.PACKAGES -> 19
        else -> null
    }

    private fun relationTypeCode(kind: Kind) = if (kind == Kind.VIEWS) 1 else 0

    /** Разбор текстов (операции) и поиск EXECUTE STATEMENT: дольше обычного чтения зависимостей, поэтому только по галочкам. */
    private fun compute(m: Metadata, withOps: Boolean, withEs: Boolean, relations: List<Pair<Kind, String>>): Computed {
        val own = ownTypeCode()
        val ownSource = if (withOps || withEs) own?.let { m.objectSource(it, ctx.tableName) } else null
        val usedOps = LinkedHashMap<String, String>()
        val dependsOps = LinkedHashMap<String, String>()
        if (withOps) {
            for ((key, group) in used.groupBy { it.typeCode to it.name }) {
                val src = m.objectSource(key.first, key.second)?.let { DependencyOps.clean(it) }
                usedOps["${key.first}:${key.second}"] = src?.let { DependencyOps.detect(it, ctx.tableName) } ?: ""
                if (src != null) fieldOps(usedOps, key, src, ctx.tableName, group)
            }
            val cleanOwn = ownSource?.let { DependencyOps.clean(it) }
            for ((key, group) in depends.groupBy { it.typeCode to it.name }) {
                val isRelation = key.first in 0..1
                dependsOps["${key.first}:${key.second}"] = if (cleanOwn != null && isRelation) DependencyOps.detect(cleanOwn, key.second) else ""
                if (cleanOwn != null && isRelation) fieldOps(dependsOps, key, cleanOwn, key.second, group)
            }
        }
        val extraUsed = ArrayList<DependencyInfo>()
        val extraDepends = ArrayList<DependencyInfo>()
        val esUsed = HashSet<String>()
        val esDepends = HashSet<String>()
        if (withEs) {
            val objects = esObjects ?: m.executeStatementObjects().also { esObjects = it }
            val literals = objects.map { (code, name, src) -> Triple(code, name, ExecuteStatements.literals(src)) }.filter { it.third.isNotBlank() }
            val isRelation = ctx.objectKind == Kind.TABLES || ctx.objectKind == Kind.VIEWS || ctx.objectKind == Kind.SYSTEM_TABLES
            if (isRelation) {
                val existing = used.map { it.typeCode to it.name }.toSet()
                for ((code, name, text) in literals) {
                    if (code == own && name == ctx.tableName) continue
                    val ops = DependencyOps.detect(text, ctx.tableName)
                    if (ops.isEmpty()) continue
                    esUsed += "$code:$name"
                    if ((code to name) !in existing) extraUsed += DependencyInfo(name, code, null, dynamic = true)
                    if (withOps) usedOps["$code:$name"] = union(usedOps["$code:$name"], ops)
                }
            }
            // процедура или функция в тексте EXECUTE STATEMENT: вызов по имени (у функций после имени скобка), в зависимостях сервера его нет
            if (ctx.objectKind in listOf(Kind.PROCEDURES, Kind.FUNCTIONS, Kind.INTERNAL_FUNCTIONS)) {
                val tail = if (ctx.objectKind == Kind.PROCEDURES) "" else "\\s*\\("
                val call = Regex("(?<![\\p{L}\\p{N}_$])${Regex.escape(ctx.tableName)}(?![\\p{L}\\p{N}_$])$tail", RegexOption.IGNORE_CASE)
                val existing = used.map { it.typeCode to it.name }.toSet()
                // запрос чаще собирается в переменной заранее, поэтому смотрим все строковые литералы объекта, где есть EXECUTE STATEMENT
                val wide = objects.map { (code, name, src) -> Triple(code, name, ExecuteStatements.allLiterals(src)) }
                for ((code, name, text) in wide) {
                    if (code == own && name == ctx.tableName) continue
                    if (!call.containsMatchIn(text)) continue
                    esUsed += "$code:$name"
                    if ((code to name) !in existing) extraUsed += DependencyInfo(name, code, null, dynamic = true)
                }
            }
            val own = literals.firstOrNull { it.first == own && it.second == ctx.tableName }
            if (own != null) {
                val existing = depends.map { it.typeCode to it.name }.toSet()
                for ((kind, name) in relations) {
                    val ops = DependencyOps.detect(own.third, name)
                    if (ops.isEmpty()) continue
                    val code = relationTypeCode(kind)
                    esDepends += "$code:$name"
                    if ((code to name) !in existing) extraDepends += DependencyInfo(name, code, null, dynamic = true)
                    if (withOps) dependsOps["$code:$name"] = union(dependsOps["$code:$name"], ops)
                }
            }
        }
        return Computed(extraUsed, extraDepends, usedOps, dependsOps, esUsed, esDepends)
    }

    private fun setBusy() {
        progress.isVisible = true
        statusLabel.text = t("deps.busy")
    }

    private fun setDone() {
        progress.isVisible = false
        statusLabel.text = " "
    }

    /** Сначала сразу показываются зависимости из системных таблиц, затем в фоне добавляются операции и динамический SQL. */
    private fun refresh() {
        val withOps = opsBox.isSelected
        val withEs = esBox.isSelected
        val my = ++generation
        val baseUsed = categories(used)
        val baseDepends = categories(depends)
        dependsTree.setData(baseDepends, null)
        usedTree.setData(baseUsed, null)
        if (!withOps && !withEs) { setDone(); return }
        setBusy()
        val relations = (ctx.editorHost.objectsProvider() ?: emptyList())
            .filter { it.kind == Kind.TABLES || it.kind == Kind.VIEWS }
            .flatMap { c -> c.names.map { c.kind to it } }
        ctx.run({ m, _ -> compute(m, withOps, withEs, relations) }) { r ->
            if (my != generation) return@run
            r.onSuccess { c ->
                val fullDepends = categories(depends + c.extraDepends)
                val fullUsed = categories(used + c.extraUsed)
                dependsTree.setData(fullDepends, if (withOps) c.dependsOps else null, if (withEs) c.esDepends else null)
                usedTree.setData(fullUsed, if (withOps) c.usedOps else null, if (withEs) c.esUsed else null)
                setDone()
            }.onFailure { setDone(); ctx.fail(it) }
        }
    }

    override fun load() {
        setBusy()
        ctx.run({ m, _ -> m.dependsOn(ctx.tableName) to m.usedBy(ctx.tableName) }) { r ->
            r.onSuccess { (a, b) ->
                depends = a; used = b
                esObjects = null
                refresh()
            }.onFailure { setDone(); ctx.fail(it) }
        }
    }
}

// ---------------------------------------------------------------- триггеры таблицы

class TriggersSection(private val ctx: TableContext) : Section(t("table.tab.triggers"), "triggers") {
    private val model = ReadOnlyModel(listOf(t("col.name"), t("col.type"), t("col.position"), t("col.status")))
    private val table = Ui.table(model)
    private var items: List<TriggerInfo> = emptyList()

    init {
        add(JScrollPane(table), BorderLayout.CENTER)
        add(
            Ui.buttons(
                Ui.hotButton(t("action.add"), HotkeyAction.ITEM_ADD) { ctx.editorHost.newObject(Kind.TRIGGERS, ctx.tableName) },
                Ui.button(t("action.open")) { open() },
                Ui.button(t("trigger.toggle")) { toggle() },
                Ui.hotButton(t("action.delete"), HotkeyAction.ITEM_DELETE) { drop() },
            ),
            BorderLayout.NORTH,
        )
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) { if (e.clickCount == 2) open() }
        })
        table.hot = mapOf(HotkeyAction.ITEM_ADD to { ctx.editorHost.newObject(Kind.TRIGGERS, ctx.tableName) }, HotkeyAction.ITEM_EDIT to { open() }, HotkeyAction.ITEM_DELETE to { drop() })
        table.menu = { row ->
            listOfNotNull(
                Ui.item(t("action.add"), HotkeyAction.ITEM_ADD) { ctx.editorHost.newObject(Kind.TRIGGERS, ctx.tableName) },
                if (row >= 0) Ui.item(t("action.open")) { open() } else null,
                if (row >= 0) Ui.item(t("trigger.toggle")) { toggle() } else null,
                if (row >= 0) Ui.item(t("action.delete"), HotkeyAction.ITEM_DELETE) { drop() } else null,
            )
        }
    }

    private fun selected(): TriggerInfo? = Ui.selectedModelRow(table).let { if (it >= 0) items.getOrNull(it) else null }

    private fun open() { selected()?.let { ctx.editorHost.openObject(Kind.TRIGGERS, it.name) } }

    private fun toggle() {
        val tr = selected() ?: return
        ctx.apply(t("trigger.toggle"), "ALTER TRIGGER ${quoteIdentifier(tr.name)} ${if (tr.inactive) "ACTIVE" else "INACTIVE"};\n") { ctx.reloadAll() }
    }

    private fun drop() {
        val tr = selected() ?: return
        ctx.apply(t("trigger.drop"), Ddl.drop(Kind.TRIGGERS, tr.name)) { ctx.reloadAll() }
    }

    override fun load() {
        ctx.run({ m, _ -> m.triggersOf(ctx.tableName) }) { r ->
            r.onSuccess { list ->
                items = list
                model.rows = list.map { listOf(it.name, it.typeText, it.sequence, if (it.inactive) t("index.inactive") else t("index.active")) }
            }.onFailure { ctx.fail(it) }
        }
    }
}
