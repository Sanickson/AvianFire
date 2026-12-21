package avianfire

import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Font
import java.sql.Connection
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTabbedPane

/** Редактор таблицы или представления: вкладки по разделам. */
class TableEditorTab(host: EditorHost, name: String, override val isView: Boolean) :
    ObjectTab(host, if (isView) Kind.VIEWS else Kind.TABLES, name), TableContext {
    override val tableName: String get() = objectName!!
    override val objectKind: Kind get() = kind
    override val editorHost: EditorHost get() = host
    override val dialogParent get() = window

    private val tabs = JTabbedPane().also { Ui.cardTabs(it); Ui.indentFirstTab(it); Ui.matchTabHeight(it) }
    override val innerTabs: JTabbedPane get() = tabs
    private val title = ObjectTitle()
    private val sections = ArrayList<Section>()

    /** Системная таблица (`RDB$`, `MON$`, `SEC$`): структура и данные только для чтения, ни удаления, ни DDL. */
    private val system = !isView && SystemObjects.isSystem(name, host.objectsProvider())

    /** Несохранённые правки на вкладке «Данные» считаются несохранёнными изменениями вкладки. */
    override fun hasPendingChanges() = sections.any { it is DataSection && it.hasPending }

    override fun hasUncommitted() = hasPendingChanges()

    init {
        title.onRefresh = { refreshChecked() }
        title.bindModified { hasPendingChanges() }
        title.show(if (isView) t("kind1.views") else if (system) t("kind1.systemTables") else t("kind1.tables"), name)
        if (!isView && !system) async({ m, _ -> m.relationType(name) }) { r ->
            r.onSuccess { type ->
                val label = when (type) {
                    4 -> t("table.type.gttPreserve"); 5 -> t("table.type.gttDelete"); 2 -> t("table.type.external"); 3 -> t("table.type.virtual")
                    else -> t("kind1.tables")
                }
                title.show(label, name)
            }
        }
        val header = JPanel(BorderLayout()).apply {
            add(JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
                border = javax.swing.BorderFactory.createEmptyBorder(4, 0, 0, 0)
                if (!system) add(Ui.button(t("action.delete")) { host.dropObject(kind, name) })
                add(Ui.button(t("action.selectInSql")) { host.openSql("select * from ${quoteIdentifier(name)}") })
            }, BorderLayout.WEST)
            add(title, BorderLayout.EAST)
        }
        add(headerWithStripe(header), BorderLayout.NORTH)
        add(tabs, BorderLayout.CENTER)

        if (system) {
            addSection(FieldsSection(this, readOnly = true))
            addSection(DataSection(this))
        } else if (isView) {
            addSection(FieldsSection(this))
            addSection(ViewSourceSection(this))
            addSection(DependenciesSection(this))
            addSection(TriggersSection(this))
            addSection(DataSection(this))
            addSection(DescriptionSection(this))
            addSection(DdlSection(this))
            addSection(GrantsSection(this))
        } else {
            addSection(FieldsSection(this))
            addSection(ConstraintsSection(this))
            addSection(IndicesSection(this))
            addSection(DependenciesSection(this))
            addSection(TriggersSection(this))
            addSection(DataSection(this))
            addSection(DescriptionSection(this))
            addSection(DdlSection(this))
            addSection(GrantsSection(this))
        }
        tabs.addChangeListener {
            val section = sections.getOrNull(tabs.selectedIndex)
            section?.ensureLoaded()
            // после щелчка по заголовку вкладки Swing сам ставит фокус на панель вкладок: наш запрос идёт следом и перебивает его
            javax.swing.SwingUtilities.invokeLater { section?.focusMain() }
        }
        sections.first().ensureLoaded()
    }

    /** Переключает на вкладку «Ограничения» и выбирает ограничение [name]. */
    fun showConstraint(name: String) {
        val i = sections.indexOfFirst { it is ConstraintsSection }
        if (i < 0) return
        (sections[i] as ConstraintsSection).select(name)
        tabs.selectedIndex = i
    }

    private fun addSection(section: Section) {
        sections += section
        tabs.addTab(section.title, null, section, section.tooltip)
    }

    override fun <T> run(work: (Metadata, Connection) -> T, done: (Result<T>) -> Unit) = async(work, done)

    override fun <T> runOwn(work: (Metadata, Connection) -> T, done: (Result<T>) -> Unit) = asyncOwn(work, done)

    override fun holdOwnConnection(hold: Boolean) { ownHeld = hold }

    override fun apply(title: String, script: String, then: () -> Unit) = applyScript(title, script, then)

    override fun execute(script: String, then: () -> Unit) = executeStatements(ScriptParser.parse(script).map { it.text }, then)

    override fun fail(e: Throwable) = showError(e)

    override fun canWrite() = checkWritable()

    override val errors: ErrorPanel get() = errorPanel

    override fun reloadAll() = reload()

    override fun runStatement(sql: String, then: () -> Unit) = executeStatements(listOf(sql), then)

    override fun reload() = sections.forEach { it.reload() }
}
