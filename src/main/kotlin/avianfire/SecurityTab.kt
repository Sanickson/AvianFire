package avianfire

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import org.fife.ui.rtextarea.RTextScrollPane
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.FlowLayout
import java.awt.Font
import java.sql.Connection
import javax.swing.DefaultListCellRenderer
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTabbedPane
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.ListSelectionModel
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

/** Что секциям вкладки нужно от неё: работа с базой, применение скрипта, объекты базы. */
class SecurityContext(
    val principal: Principal,
    val entry: DbEntry,
    val host: EditorHost,
    val dialogParent: Component?,
    private val tab: SecurityTab,
    /** Фильтр таблицы прав: общий для всех принципалов, чтобы не настраивать его заново. */
    val privFilter: PrivFilter = PrivFilter(),
) {
    fun <T> run(work: (Metadata, Connection) -> T, done: (Result<T>) -> Unit) = tab.runAsync(work, done)
    fun apply(title: String, script: String, then: () -> Unit) = tab.applyChanges(title, script, then)
    fun fail(e: Throwable) = tab.showFailure(e)
    fun canWrite() = tab.writable()
    fun reloadAll() = tab.reload()
    fun user(name: String): UserInfo? = tab.userInfo(name)
    fun role(name: String): RoleInfo? = tab.roleInfo(name)
    fun principals(): List<Principal> = tab.allPrincipals()
    val currentUser: String get() = entry.user
}

/** Запоминаемые настройки таблицы прав: вид объектов, текст фильтра и «только с правами». */
class PrivFilter(var category: Int = 0, var text: String = "", var onlyGranted: Boolean = false)

/**
 * Пользователи, роли и их права. Слева пользователи, роли и PUBLIC базы; справа для выбранного: сведения, роли, права на объекты
 * (включая права на поля), скрипт. Правки копятся и применяются скриптом GRANT/REVOKE, который показывается на проверку.
 */
class SecurityTab(host: EditorHost, initial: Principal?) : ObjectTab(host, Kind.USERS, "*") {
    private var users: List<UserInfo> = emptyList()
    private var roles: List<RoleInfo> = emptyList()
    private var granteeOnly: List<String> = emptyList()
    private var principals: List<Principal> = emptyList()
    private val listModel = javax.swing.DefaultListModel<Principal>()
    private val list = JList(listModel).apply { selectionMode = ListSelectionModel.SINGLE_SELECTION; cellRenderer = PrincipalRenderer() }
    private val filterKind = JComboBox(arrayOf(t("security.all"), t("security.users"), t("security.roles")))
    private val search = JTextField(12).apply { putClientProperty(com.formdev.flatlaf.FlatClientProperties.PLACEHOLDER_TEXT, t("explorer.filter")) }
    private val detail = JPanel(BorderLayout())
    private val tabs = JTabbedPane().also { Ui.cardTabs(it); Ui.indentFirstTab(it); Ui.matchTabHeight(it) }
    private val sections = ArrayList<Section>()
    private val title = JLabel(" ").apply { font = font.deriveFont(Font.BOLD, 14f); border = javax.swing.BorderFactory.createEmptyBorder(2, 8, 6, 8) }
    private var current: Principal? = null
    private var wanted: Principal? = initial
    private var changing = false
    private val privFilter = PrivFilter()
    /** Раздел, который был открыт: при выборе другого принципала открывается такой же раздел, а не первый. */
    private var lastSection: Class<*>? = null
    private var rebuilding = false

    override val innerTabs: JTabbedPane get() = tabs

    private inner class PrincipalRenderer : DefaultListCellRenderer() {
        override fun getListCellRendererComponent(l: JList<*>?, value: Any?, index: Int, selected: Boolean, focus: Boolean): Component {
            val p = value as Principal
            val c = super.getListCellRendererComponent(l, p.name, index, selected, focus) as JLabel
            c.icon = Icons.of(if (p.type == PrincipalType.ROLE) Kind.ROLES else Kind.USERS)
            val inactive = p.type == PrincipalType.USER && users.firstOrNull { it.name == p.name }?.active == false
            val system = p.type == PrincipalType.ROLE && roles.firstOrNull { it.name == p.name }?.system == true
            if (!selected && (inactive || system)) c.foreground = Color.GRAY
            if (p.type == PrincipalType.PUBLIC) c.font = c.font.deriveFont(Font.BOLD)
            return c
        }
    }

    init {
        val left = JPanel(BorderLayout()).apply {
            val top = JPanel(java.awt.GridLayout(0, 1, 0, 4)).apply { border = javax.swing.BorderFactory.createEmptyBorder(0, 4, 4, 4); add(filterKind); add(search) }
            add(top, BorderLayout.NORTH)
            add(JScrollPane(list), BorderLayout.CENTER)
            add(
                Ui.buttons(
                    Ui.button(t("security.newUser")) { createUser() }, Ui.button(t("security.newRole")) { createRole() },
                    Ui.hotButton(t("action.delete"), HotkeyAction.ITEM_DELETE) { dropCurrent() },
                ),
                BorderLayout.SOUTH,
            )
        }
        detail.add(title, BorderLayout.NORTH)
        detail.add(JLabel(t("security.pick"), SwingConstants.CENTER).apply { foreground = Color.GRAY }, BorderLayout.CENTER)
        val split = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, detail).apply { dividerLocation = 260; isContinuousLayout = true }
        add(stripe, BorderLayout.NORTH)
        add(split, BorderLayout.CENTER)
        list.addListSelectionListener { e -> if (!e.valueIsAdjusting && !changing) selectPrincipal(list.selectedValue) }
        filterKind.addActionListener { applyFilter() }
        search.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = applyFilter()
            override fun removeUpdate(e: DocumentEvent) = applyFilter()
            override fun changedUpdate(e: DocumentEvent) = Unit
        })
        list.componentPopupMenu = javax.swing.JPopupMenu().apply {
            add(Ui.item(t("security.newUser")) { createUser() }); add(Ui.item(t("security.newRole")) { createRole() })
            add(Ui.item(t("menu.copyName")) { list.selectedValue?.let { Ui.copyToClipboard(it.name) } })
            add(Ui.item(t("action.delete")) { dropCurrent() })
        }
        tabs.addChangeListener {
            val section = sections.getOrNull(tabs.selectedIndex)
            if (!rebuilding && section != null) lastSection = section.javaClass
            section?.ensureLoaded()
        }
        reload()
    }

    // ---------- доступ для секций ----------

    internal fun <T> runAsync(work: (Metadata, Connection) -> T, done: (Result<T>) -> Unit) = async(work, done)
    internal fun showFailure(e: Throwable) = showError(e)
    internal fun writable() = checkWritable()
    internal fun userInfo(name: String) = users.firstOrNull { it.name == name }
    internal fun roleInfo(name: String) = roles.firstOrNull { it.name == name }
    internal fun allPrincipals(): List<Principal> = principals

    /** Выполняет скрипт: в ленивом режиме базы сразу, иначе после проверки в окне. */
    internal fun applyChanges(title: String, script: String, then: () -> Unit) {
        if (script.isBlank()) return
        if (entry.editMode == EditMode.LAZY) executeStatements(ScriptParser.parse(script).map { it.text }, then) else applyScript(title, script, then)
    }

    override fun hasPendingChanges() = sections.any { (it as? PendingChanges)?.hasPending == true }

    // ---------- список ----------

    override fun reload() {
        async({ m, _ ->
            val u = runCatching { m.users() }.getOrDefault(emptyList())
            Triple(u, m.roles(), m.grantees())
        }) { r ->
            r.onSuccess { (u, ro, g) ->
                users = u
                roles = ro
                val known = (u.map { it.name } + ro.map { it.name }).toSet()
                granteeOnly = g.filter { it.second == 8 && it.first !in known && it.first != "PUBLIC" }.map { it.first }
                principals = listOf(Principal.PUBLIC) + ro.map { Principal(it.name, PrincipalType.ROLE) } +
                    (u.map { it.name } + granteeOnly).sorted().map { Principal(it, PrincipalType.USER) }
                applyFilter()
                // обновление после правки: открытый принципал остаётся выбранным, его вкладки перечитываются
                sections.forEach { it.reload() }
            }.onFailure { showError(it) }
        }
    }

    private fun applyFilter() {
        val needle = search.text.trim().lowercase()
        val selected = wanted ?: current
        changing = true
        try {
            listModel.clear()
            principals.filter { p ->
                (needle.isEmpty() || p.name.lowercase().contains(needle)) && when (filterKind.selectedIndex) {
                    1 -> p.type != PrincipalType.ROLE
                    2 -> p.type == PrincipalType.ROLE
                    else -> true
                }
            }.forEach { listModel.addElement(it) }
            val index = (0 until listModel.size).firstOrNull { listModel[it].key == selected?.key } ?: -1
            if (index >= 0) { list.selectedIndex = index; list.ensureIndexIsVisible(index) } else list.clearSelection()
        } finally {
            changing = false
        }
        val shown = if (selected != null && (0 until listModel.size).any { listModel[it].key == selected.key }) listModel.elements().toList().first { it.key == selected.key } else null
        if (wanted != null && shown != null) wanted = null
        if (shown?.key != current?.key) selectPrincipal(shown)
    }

    /** Показать принципала (двойной щелчок в дереве, ссылка из других мест). */
    fun show(p: Principal) {
        wanted = p
        filterKind.selectedIndex = 0
        search.text = ""
        applyFilter()
    }

    fun currentKey(): String? = current?.key

    private fun selectPrincipal(p: Principal?) {
        if (p?.key == current?.key && (p == null || sections.isNotEmpty())) return
        if (hasPendingChanges() && JOptionPane.showConfirmDialog(this, t("security.discard"), t("security.title"), JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.YES_OPTION) {
            changing = true
            try { current?.let { c -> (0 until listModel.size).firstOrNull { listModel[it].key == c.key }?.let { list.selectedIndex = it } } } finally { changing = false }
            return
        }
        current = p
        rebuilding = true
        sections.clear()
        tabs.removeAll()
        detail.removeAll()
        detail.add(title, BorderLayout.NORTH)
        if (p == null) {
            title.text = " "
            detail.add(JLabel(t("security.pick"), SwingConstants.CENTER).apply { foreground = Color.GRAY }, BorderLayout.CENTER)
        } else {
            title.text = when (p.type) { PrincipalType.ROLE -> t("security.role", p.name); PrincipalType.PUBLIC -> "PUBLIC"; PrincipalType.USER -> t("security.user", p.name) }
            val ctx = SecurityContext(p, entry, host, window, this, privFilter)
            add(InfoSection(ctx))
            add(RolesSection(ctx))
            if (p.type == PrincipalType.ROLE) add(MembersSection(ctx))
            add(PrivilegesSection(ctx))
            add(SecurityScriptSection(ctx))
            detail.add(tabs, BorderLayout.CENTER)
        }
        rebuilding = false
        if (p != null) {
            val index = sections.indexOfFirst { it.javaClass == lastSection }.coerceAtLeast(0)
            tabs.selectedIndex = index
            sections.getOrNull(index)?.ensureLoaded()
        }
        detail.revalidate(); detail.repaint()
    }

    private fun add(s: Section) { sections += s; tabs.addTab(s.title, null, s, s.tooltip) }

    // ---------- создание и удаление ----------

    fun createUser() {
        if (!writable()) return
        val name = JTextField(20)
        val password = Ui.passwordField(20)
        val confirm = Ui.passwordField(20)
        val first = JTextField(20)
        val middle = JTextField(20)
        val last = JTextField(20)
        val admin = JCheckBox(t("users.admin"))
        val form = Forms.grid(
            t("col.user") to name, t("db.password") to password, t("security.confirm") to confirm,
            t("users.first") to first, t("users.middle") to middle, t("users.last") to last, "" to admin,
        )
        if (!Forms.confirm(window, t("users.new"), form)) return
        val n = name.text.trim()
        val pwd = String(password.password)
        val problem = when {
            n.isEmpty() -> t("security.needName")
            pwd.isEmpty() -> t("users.passwordRequired")
            pwd != String(confirm.password) -> t("security.passwordMismatch")
            else -> null
        }
        if (problem != null) return run { JOptionPane.showMessageDialog(window, problem, t("common.error"), JOptionPane.ERROR_MESSAGE) }
        val script = SecurityScripts.createUser(n.uppercase(), pwd, first.text.trim(), middle.text.trim(), last.text.trim(), admin.isSelected)
        applyChanges(t("users.new"), script) { wanted = Principal(n.uppercase(), PrincipalType.USER); host.objectsChanged(); reload() }
    }

    fun createRole() {
        if (!writable()) return
        val name = JOptionPane.showInputDialog(window, t("security.roleName"), t("security.newRole"), JOptionPane.PLAIN_MESSAGE)?.trim().orEmpty()
        if (name.isEmpty()) return
        val n = if (name.startsWith("\"")) name.trim('"') else name.uppercase()
        applyChanges(t("security.newRole"), "CREATE ROLE ${quoteIdentifier(n)};\n") { wanted = Principal(n, PrincipalType.ROLE); host.objectsChanged(); reload() }
    }

    private fun dropCurrent() {
        val p = current ?: return
        if (p.type == PrincipalType.PUBLIC) return
        if (!writable()) return
        if (p.type == PrincipalType.USER && userInfo(p.name) == null) return revokeEverything(p)
        val script = if (p.type == PrincipalType.ROLE) "DROP ROLE ${quoteIdentifier(p.name)};\n" else "DROP USER ${quoteIdentifier(p.name)};\n"
        applyChanges(t("action.delete"), script) { current = null; host.objectsChanged(); reload() }
    }

    /** У пользователя нет учётной записи: `DROP USER` не сработает, поэтому отзываются все его роли и права. */
    private fun revokeEverything(p: Principal) {
        async({ m, _ -> SecurityScripts.revokeAll(p, m.rolesOf(p.name, p.type.code), m.privilegesOf(p.name, p.type.code), entry.user) }) { r ->
            r.onSuccess { script ->
                if (script.isBlank()) { JOptionPane.showMessageDialog(window, t("security.nothingToRevoke"), t("security.title"), JOptionPane.INFORMATION_MESSAGE); return@onSuccess }
                applyChanges(t("security.revokeEverything"), script) { reload() }
            }.onFailure { showError(it) }
        }
    }

    /** Принципал удалён снаружи (из дерева): список перечитывается. */
    fun forget() { current = null; wanted = null; reload() }
}

/** Секция с неприменёнными правками (нужно спросить перед закрытием или сменой принципала). */
interface PendingChanges {
    val hasPending: Boolean
}

// ---------------------------------------------------------------- сведения

private class InfoSection(private val ctx: SecurityContext) : Section(t("security.tab.info"), "sec.info", HotkeyAction.TAB_TEXT) {
    private val form = JPanel(BorderLayout())

    init { add(JScrollPane(form), BorderLayout.CENTER) }

    private fun lit(s: String) = "'" + s.replace("'", "''") + "'"

    override fun load() {
        form.removeAll()
        val p = ctx.principal
        when (p.type) {
            PrincipalType.PUBLIC -> form.add(note(t("security.publicNote")), BorderLayout.NORTH)
            PrincipalType.ROLE -> roleForm(p)
            PrincipalType.USER -> userForm(p)
        }
        form.revalidate(); form.repaint()
    }

    private fun note(text: String) = JLabel("<html><body style='width:520px'>$text</body></html>").apply {
        foreground = Color.GRAY; border = javax.swing.BorderFactory.createEmptyBorder(12, 12, 12, 12)
    }

    private fun userForm(p: Principal) {
        val u = ctx.user(p.name)
        if (u == null) {
            form.add(note(t("security.noAccount")), BorderLayout.NORTH)
            return
        }
        val password = Ui.passwordField(22)
        val confirm = Ui.passwordField(22)
        val first = JTextField(u.first, 22)
        val middle = JTextField(u.middle, 22)
        val last = JTextField(u.last, 22)
        val active = JCheckBox(t("users.active"), u.active)
        val admin = JCheckBox(t("users.admin"), u.admin)
        val fields = Forms.grid(
            t("col.user") to JTextField(u.name, 22).apply { isEditable = false },
            t("db.password") + " (" + t("users.keep") + ")" to password, t("security.confirm") to confirm,
            t("users.first") to first, t("users.middle") to middle, t("users.last") to last,
            "" to active, "" to admin,
        )
        val save = Ui.button(t("action.save")) {
            val pwd = String(password.password)
            if (pwd != String(confirm.password)) return@button run { JOptionPane.showMessageDialog(ctx.dialogParent, t("security.passwordMismatch"), t("common.error"), JOptionPane.ERROR_MESSAGE) }
            val script = SecurityScripts.alterUser(u, pwd, first.text.trim(), middle.text.trim(), last.text.trim(), active.isSelected, admin.isSelected)
            if (script.isEmpty()) return@button
            if (ctx.canWrite()) ctx.apply(t("action.edit"), script) { ctx.reloadAll() }
        }
        val info = if (u.plugin != null) JLabel(t("security.plugin", u.plugin)).apply { foreground = Color.GRAY } else null
        form.add(
            JPanel(BorderLayout(0, 8)).apply {
                border = javax.swing.BorderFactory.createEmptyBorder(12, 12, 12, 12)
                add(fields, BorderLayout.NORTH)
                add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { add(save); info?.let { add(javax.swing.Box.createHorizontalStrut(12)); add(it) } }, BorderLayout.CENTER)
            },
            BorderLayout.NORTH,
        )
    }

    private fun roleForm(p: Principal) {
        val r = ctx.role(p.name) ?: return
        val area = JTextArea(r.description.orEmpty(), 5, 50).apply { lineWrap = true; wrapStyleWord = true }
        val save = Ui.button(t("action.save")) {
            if (ctx.canWrite()) ctx.apply(t("table.tab.description"), Ddl.commentOn("ROLE ${quoteIdentifier(p.name)}", area.text.trim())) { ctx.reloadAll() }
        }
        val fields = Forms.grid(t("col.name") to JTextField(r.name, 22).apply { isEditable = false }, t("security.owner") to JTextField(r.owner.orEmpty(), 22).apply { isEditable = false })
        form.add(
            JPanel(BorderLayout(0, 8)).apply {
                border = javax.swing.BorderFactory.createEmptyBorder(12, 12, 12, 12)
                add(fields, BorderLayout.NORTH)
                add(JPanel(BorderLayout(0, 4)).apply { add(JLabel(t("col.description")), BorderLayout.NORTH); add(JScrollPane(area), BorderLayout.CENTER) }, BorderLayout.CENTER)
                add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { add(save) }, BorderLayout.SOUTH)
                if (r.system) add(note(t("security.systemRole")), BorderLayout.EAST)
            },
            BorderLayout.CENTER,
        )
    }
}

// ---------------------------------------------------------------- роли и члены роли

/** Строка таблицы с флажками «выдано» и «с правом передачи»: [orig] и [level] 0, 1 или 2. */
class FlagRow(
    val principal: Principal?, val name: String, val orig: Int, var level: Int, val grantors: List<String>, val note: String,
    /** Почему строку менять нельзя (выдача дала бы круг из ролей); null: можно. */
    val locked: String? = null,
)

/** Модель двух флажков на строку с подсветкой изменений. */
class FlagModel(private val first: String, private val second: String) : AbstractTableModel() {
    var rows: List<FlagRow> = emptyList()
        set(value) { field = value; fireTableDataChanged() }

    override fun getRowCount() = rows.size
    override fun getColumnCount() = 5
    override fun getColumnName(c: Int) = when (c) { 0 -> t("col.name"); 1 -> first; 2 -> second; 3 -> t("security.grantor"); else -> t("col.description") }
    override fun getColumnClass(c: Int): Class<*> = if (c in 1..2) Boolean::class.javaObjectType else String::class.java
    override fun isCellEditable(r: Int, c: Int) = c in 1..2 && rows[r].locked == null
    override fun getValueAt(r: Int, c: Int): Any? = rows[r].let { row ->
        when (c) { 0 -> row.name; 1 -> row.level >= 1; 2 -> row.level == 2; 3 -> row.grantors.joinToString(", "); else -> row.note }
    }

    override fun setValueAt(v: Any?, r: Int, c: Int) {
        val row = rows[r]
        val on = v == true
        row.level = if (c == 1) (if (on) maxOf(1, if (row.level == 2) 2 else 1) else 0) else (if (on) 2 else if (row.level >= 1) 1 else 0)
        if (c == 1 && !on) row.level = 0
        fireTableRowsUpdated(r, r)
    }

    val changed: Int get() = rows.count { it.level != it.orig }
}

/** Общая секция «роли принципала» и «члены роли»: таблица с флажками, применение скриптом. */
private abstract class FlagSection(
    protected val ctx: SecurityContext, title: String, first: String, second: String, tipKey: String,
) : Section(title, tipKey), PendingChanges {
    protected val model = FlagModel(first, second)
    protected val table = Ui.table(model)
    private val status = JLabel(" ")

    override val hasPending: Boolean get() = model.changed > 0

    protected abstract fun read(m: Metadata): List<FlagRow>
    protected abstract fun script(changes: List<FlagRow>): String

    init {
        add(JScrollPane(table), BorderLayout.CENTER)
        add(
            JPanel(FlowLayout(FlowLayout.LEFT, 6, 4)).apply {
                add(Ui.button(t("security.apply")) { apply() })
                add(Ui.button(t("security.cancel")) { load() })
                add(status)
            },
            BorderLayout.NORTH,
        )
        model.addTableModelListener { status.text = if (model.changed > 0) t("security.changes", model.changed) else " " }
        table.columnModel.getColumn(0).preferredWidth = 260
        table.columnModel.getColumn(0).cellRenderer = object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(t: javax.swing.JTable, v: Any?, sel: Boolean, foc: Boolean, r: Int, c: Int): Component {
                val comp = super.getTableCellRendererComponent(t, v, sel, foc, r, c) as JLabel
                val row = model.rows.getOrNull(t.convertRowIndexToModel(r))
                comp.font = comp.font.deriveFont(if (row != null && row.level != row.orig) Font.BOLD else Font.PLAIN)
                comp.toolTipText = row?.locked
                if (!sel && row?.locked != null) comp.foreground = Color.GRAY
                comp.icon = row?.principal?.let { Icons.of(if (it.type == PrincipalType.ROLE) Kind.ROLES else Kind.USERS) } ?: Icons.of(Kind.ROLES)
                return comp
            }
        }
    }

    override fun load() {
        ctx.run({ m, _ -> read(m) }) { r -> r.onSuccess { model.rows = it }.onFailure { ctx.fail(it) } }
    }

    private fun apply() {
        if (!ctx.canWrite()) return
        val changes = model.rows.filter { it.level != it.orig }
        if (changes.isEmpty()) return
        ctx.apply(title, script(changes)) { ctx.reloadAll() }
    }
}

/** Роли, выданные принципалу. */
private class RolesSection(ctx: SecurityContext) : FlagSection(ctx, t("security.tab.roles"), t("security.granted"), t("security.adminOption"), "sec.roles") {
    override fun read(m: Metadata): List<FlagRow> {
        val granted = m.rolesOf(ctx.principal.name, ctx.principal.type.code).associateBy { it.name }
        val edges = RoleGraph.edgesOf(m.grantsFull())
        val me = ctx.principal
        return m.roles().filter { !(me.type == PrincipalType.ROLE && it.name == me.name) }.map { r ->
            val g = granted[r.name]
            val level = if (g == null) 0 else if (g.adminOption) 2 else 1
            // роль, которая уже включает эту, выдать ей нельзя
            val locked = if (level == 0 && me.type == PrincipalType.ROLE && RoleGraph.wouldCycle(edges, r.name, me.name)) t("security.cycle", r.name, me.name) else null
            FlagRow(null, r.name, level, level, listOfNotNull(g?.grantor), r.description.orEmpty(), locked)
        }
    }

    override fun script(changes: List<FlagRow>) =
        SecurityScripts.roles(changes.map { RoleChange(it.name, ctx.principal, it.orig, it.level, it.grantors) }, ctx.currentUser)
}

/** Кому выдана роль (пользователи, роли, PUBLIC). */
private class MembersSection(ctx: SecurityContext) : FlagSection(ctx, t("security.tab.members"), t("security.member"), t("security.adminOption"), "sec.members") {
    override fun read(m: Metadata): List<FlagRow> {
        val members = m.membersOf(ctx.principal.name).associateBy { it.name to it.type }
        val edges = RoleGraph.edgesOf(m.grantsFull())
        return ctx.principals().filter { it.key != ctx.principal.key }.map { p ->
            val g = members[p.name to p.type.code]
            val level = if (g == null) 0 else if (g.adminOption) 2 else 1
            // эта роль уже включает роль-получателя (прямо или через другие): выдача дала бы круг
            val locked = if (level == 0 && p.type == PrincipalType.ROLE && RoleGraph.wouldCycle(edges, ctx.principal.name, p.name)) t("security.cycle", ctx.principal.name, p.name) else null
            FlagRow(p, p.name, level, level, listOfNotNull(g?.grantor), "", locked)
        }
    }

    override fun script(changes: List<FlagRow>) =
        SecurityScripts.roles(changes.map { RoleChange(ctx.principal.name, it.principal!!, it.orig, it.level, it.grantors) }, ctx.currentUser)
}

// ---------------------------------------------------------------- скрипт

private class SecurityScriptSection(private val ctx: SecurityContext) : Section(t("security.tab.script"), "sec.script") {
    private val area = CodeEditor(20, 80, EditorContext.of(ctx.host), editable = false)

    init {
        add(RTextScrollPane(area), BorderLayout.CENTER)
        add(
            Ui.buttons(
                Ui.hotButton(t("action.refresh"), HotkeyAction.REFRESH) { load() },
                Ui.button(t("action.copy")) { Ui.copyToClipboard(ctx.host.entry.ending.apply(area.text)) },
                Ui.button(t("action.openInSql")) { ctx.host.openSql(area.text) },
            ),
            BorderLayout.NORTH,
        )
    }

    override fun load() {
        val p = ctx.principal
        ctx.run({ m, _ -> SecurityScripts.fullScript(p, m.rolesOf(p.name, p.type.code), m.privilegesOf(p.name, p.type.code)) }) { r ->
            r.onSuccess { area.text = it.ifEmpty { "-- " + t("security.noPrivileges") + "\n" }; area.caretPosition = 0; area.discardAllEdits() }.onFailure { ctx.fail(it) }
        }
    }
}
