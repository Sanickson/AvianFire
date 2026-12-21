package avianfire

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import org.fife.ui.rsyntaxtextarea.SyntaxConstants
import org.fife.ui.rtextarea.RTextScrollPane
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Font
import java.sql.Connection
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTabbedPane
import javax.swing.JTextArea
import javax.swing.JTextField

private fun sqlArea(host: EditorHost, editable: Boolean = true) = CodeEditor(14, 80, EditorContext.of(host), editable = editable)

/** Вкладка из нескольких разделов; контекст для общих разделов (зависимости, описание, права). */
abstract class SectionTab(host: EditorHost, kind: Kind, name: String) : ObjectTab(host, kind, name), TableContext {
    override val tableName: String get() = objectName!!

    /** Что удаляет кнопка «Удалить» в шапке; у списковой вкладки это выбранный объект. */
    protected open fun dropTarget(): String? = objectName
    override val isView = false
    override val objectKind: Kind get() = kind
    override val editorHost: EditorHost get() = host
    override val dialogParent get() = window

    protected val tabs = JTabbedPane().also { Ui.cardTabs(it); Ui.indentFirstTab(it); Ui.matchTabHeight(it) }
    override val innerTabs: JTabbedPane get() = tabs
    protected val sections = ArrayList<Section>()

    protected val title = ObjectTitle()

    init {
        title.onRefresh = { refreshChecked() }
        title.bindModified { hasPendingChanges() }
        if (name == "*") title.show(kind.title, null) else title.show(kind.single, name)
        add(
            headerWithStripe(JPanel(BorderLayout()).apply {
                add(JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
                    border = javax.swing.BorderFactory.createEmptyBorder(4, 0, 0, 0)
                    add(Ui.button(t("action.delete")) { dropTarget()?.let { host.dropObject(kind, it) } })
                }, BorderLayout.WEST)
                add(title, BorderLayout.EAST)
            }),
            BorderLayout.NORTH,
        )
        add(tabs, BorderLayout.CENTER)
        tabs.addChangeListener {
            val section = sections.getOrNull(tabs.selectedIndex)
            section?.ensureLoaded()
            javax.swing.SwingUtilities.invokeLater { section?.focusMain() }
        }
    }

    protected fun addSection(section: Section) {
        sections += section
        tabs.addTab(section.title, null, section, section.tooltip)
    }

    protected fun start() = sections.firstOrNull()?.ensureLoaded()

    override fun <T> run(work: (Metadata, Connection) -> T, done: (Result<T>) -> Unit) = async(work, done)
    override fun apply(title: String, script: String, then: () -> Unit) = applyScript(title, script, then)

    override fun execute(script: String, then: () -> Unit) = executeStatements(ScriptParser.parse(script).map { it.text }, then)
    override fun fail(e: Throwable) = showError(e)
    override fun canWrite() = checkWritable()
    override val errors: ErrorPanel get() = errorPanel
    override fun reloadAll() = reload()
    override fun runStatement(sql: String, then: () -> Unit) = executeStatements(listOf(sql), then)
    override fun reload() = sections.forEach { it.reload() }
}

// ---------------------------------------------------------------- домен

/** Условие без обёртки `CHECK (...)`. */
private fun checkBody(source: String): String {
    val m = Regex("^check\\s*\\((.*)\\)$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(source.trim())
    return (m?.groupValues?.get(1) ?: source).trim()
}

class DomainEditorTab(host: EditorHost, name: String) : SectionTab(host, Kind.DOMAINS, name) {
    init {
        addSection(DomainSection(this))
        addSection(DependenciesSection(this))
        addSection(DescriptionSection(this))
        start()
    }
}

private class DomainSection(private val ctx: TableContext) : Section(t("domain.tab.definition"), "domain", HotkeyAction.TAB_TEXT) {
    private var picker: TypePicker? = null
    private val notNull = JCheckBox(t("col.notNull"))
    private val default = JTextField(30)
    private val check = JTextField(40)
    private val ddl = sqlArea(ctx.editorHost, false)
    private val formHolder = JPanel(BorderLayout())
    private var info: DomainInfo? = null
    private var loadedType = ""

    init {
        val top = JPanel(BorderLayout()).apply {
            add(formHolder, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 4)).apply { add(Ui.button(t("action.apply")) { apply() }) }, BorderLayout.SOUTH)
            border = javax.swing.BorderFactory.createEmptyBorder(8, 8, 8, 8)
        }
        add(top, BorderLayout.NORTH)
        add(RTextScrollPane(ddl), BorderLayout.CENTER)
    }

    override fun load() {
        ctx.run({ m, _ -> Pair(Triple(m.domain(ctx.tableName), m.charsetNames(), m.collationsByCharset()), m.serverVersion) }) { r ->
            r.onSuccess { (data, version) ->
                val (d, charsets, collations) = data
                info = d
                if (d == null) return@onSuccess
                val p = picker ?: TypePicker(charsets, collations, version).also { np ->
                    picker = np
                    formHolder.add(Forms.grid(*np.rows, "" to notNull, t("col.default") to default, t("field.tab.check") to check), BorderLayout.CENTER)
                    formHolder.revalidate()
                }
                p.select(d.baseType, d.length, d.precision, d.scale, d.subType, d.charset, d.collation)
                loadedType = p.sql()
                notNull.isSelected = d.notNull
                default.text = d.defaultSource?.removePrefix("DEFAULT ")?.removePrefix("default ") ?: ""
                check.text = d.checkSource?.let { checkBody(it) } ?: ""
                ddl.text = Ddl.domain(d); ddl.discardAllEdits()
            }.onFailure { ctx.fail(it) }
        }
    }

    private fun apply() {
        val old = info ?: return
        val name = quoteIdentifier(old.name)
        val newType = picker?.sql().orEmpty()
        val script = buildString {
            if (newType.isNotEmpty() && !newType.equals(loadedType, true)) append("ALTER DOMAIN $name TYPE $newType;\n")
            val newDefault = defaultKey(default.text)
            val oldDefault = old.defaultSource?.let { defaultKey(it) }
            if (newDefault != oldDefault) {
                if (newDefault == null) append("ALTER DOMAIN $name DROP DEFAULT;\n") else append("ALTER DOMAIN $name SET ${normalizeDefault(default.text)};\n")
            }
            if (notNull.isSelected != old.notNull) append("ALTER DOMAIN $name ${if (notNull.isSelected) "SET" else "DROP"} NOT NULL;\n")
            val newCheck = check.text.trim()
            if (checkBody(newCheck) != (old.checkSource?.let { checkBody(it) } ?: "")) {
                if (old.checkSource != null) append("ALTER DOMAIN $name DROP CONSTRAINT;\n")
                if (newCheck.isNotEmpty()) append("ALTER DOMAIN $name ADD CHECK (${checkBody(newCheck)});\n")
            }
        }
        if (script.isBlank()) return
        ctx.apply(t("domain.alter"), script) { ctx.reloadAll() }
    }
}

// ---------------------------------------------------------------- индекс

class IndexEditorTab(host: EditorHost, name: String) : SectionTab(host, Kind.INDEXES, name) {
    init {
        addSection(IndexSection(this))
        addSection(DependenciesSection(this))
        start()
    }
}

private class IndexSection(private val ctx: TableContext) : Section(t("index.tab.info"), "index.info", HotkeyAction.TAB_TEXT) {
    private val model = ReadOnlyModel(listOf(t("col.field"), t("col.options")))
    private val table = Ui.table(model)
    private var info: IndexInfo? = null

    init {
        add(
            Ui.buttons(
                Ui.button(t("index.toggle")) { toggle() },
                Ui.button(t("index.statistics")) { statistics() },
                Ui.hotButton(t("action.delete"), HotkeyAction.ITEM_DELETE) { drop() },
                Ui.button(t("index.openTable")) { info?.let { ctx.editorHost.openObject(Kind.TABLES, it.relation) } },
            ),
            BorderLayout.NORTH,
        )
        add(JScrollPane(table), BorderLayout.CENTER)
        table.menu = { listOf(Ui.item(t("index.toggle")) { toggle() }, Ui.item(t("index.statistics")) { statistics() }, Ui.item(t("action.delete"), HotkeyAction.ITEM_DELETE) { drop() }) }
    }

    override fun load() {
        ctx.run({ m, _ -> m.index(ctx.tableName) }) { r ->
            r.onSuccess { i ->
                info = i
                if (i == null) return@onSuccess
                model.rows = listOf(
                    listOf(t("kind.tables"), i.relation),
                    listOf(t("col.columns"), i.expression ?: i.columns.joinToString(", ")),
                    listOf(t("col.unique"), if (i.unique) "✓" else ""),
                    listOf(t("col.direction"), if (i.descending) "DESC" else "ASC"),
                    listOf(t("col.status"), if (i.inactive) t("index.inactive") else t("index.active")),
                    listOf(t("col.selectivity"), i.selectivity?.let { "%.6f".format(it) } ?: ""),
                    listOf(t("col.constraint"), i.constraintName ?: ""),
                )
            }.onFailure { ctx.fail(it) }
        }
    }

    private fun toggle() {
        val i = info ?: return
        ctx.apply(t("index.toggle"), "ALTER INDEX ${quoteIdentifier(i.name)} ${if (i.inactive) "ACTIVE" else "INACTIVE"};\n") { ctx.reloadAll() }
    }

    private fun statistics() {
        val i = info ?: return
        ctx.apply(t("index.statistics"), "SET STATISTICS INDEX ${quoteIdentifier(i.name)};\n") { ctx.reloadAll() }
    }

    private fun drop() {
        val i = info ?: return
        if (i.constraintName != null) return
        ctx.apply(t("index.drop"), Ddl.dropIndex(i.name)) { ctx.reloadAll() }
    }
}

// ---------------------------------------------------------------- пакет

class PackageEditorTab(host: EditorHost, name: String) : SectionTab(host, Kind.PACKAGES, name) {
    init {
        addSection(PackageSection(this))
        addSection(DependenciesSection(this))
        addSection(DescriptionSection(this))
        start()
    }
}

private class PackageSection(private val ctx: TableContext) : Section(t("package.tab.source"), "package", HotkeyAction.TAB_TEXT) {
    private val header = sqlArea(ctx.editorHost)
    private val body = sqlArea(ctx.editorHost)
    private var pkgName = ""

    init {
        fun panel(title: String, area: RSyntaxTextArea, onCompile: () -> Unit) = JPanel(BorderLayout()).apply {
            add(JPanel(FlowLayout(FlowLayout.LEFT, 8, 4)).apply { add(JLabel(title).apply { font = font.deriveFont(Font.BOLD) }); add(Ui.button(t("action.compile")) { onCompile() }) }, BorderLayout.NORTH)
            add(RTextScrollPane(area), BorderLayout.CENTER)
        }
        add(
            JSplitPane(JSplitPane.VERTICAL_SPLIT, panel(t("package.header"), header) { compile(true) }, panel(t("package.body"), body) { compile(false) }).apply { resizeWeight = 0.5 },
            BorderLayout.CENTER,
        )
    }

    private fun withAs(source: String): String {
        val trimmed = source.trim('\r', '\n')
        return if (Regex("^as\\b", RegexOption.IGNORE_CASE).containsMatchIn(trimmed.trimStart())) trimmed else "AS\n$trimmed"
    }

    override fun load() {
        ctx.run({ m, _ -> m.pkg(ctx.tableName) }) { r ->
            r.onSuccess { p ->
                if (p == null) return@onSuccess
                pkgName = p.name
                header.text = "CREATE OR ALTER PACKAGE ${quoteIdentifier(p.name)}\n" + withAs(p.header)
                body.text = if (p.body != null) "RECREATE PACKAGE BODY ${quoteIdentifier(p.name)}\n" + withAs(p.body) else "RECREATE PACKAGE BODY ${quoteIdentifier(p.name)}\nAS\nbegin\nend"
                header.discardAllEdits(); body.discardAllEdits()
                header.caretPosition = 0; body.caretPosition = 0
            }.onFailure { ctx.fail(it) }
        }
    }

    private fun compile(isHeader: Boolean) {
        // пакет компилируется целиком одним оператором: без разбора по `;`
        val text = if (isHeader) header.text else body.text
        ctx.runStatement(text) { ctx.reloadAll() }
    }
}
