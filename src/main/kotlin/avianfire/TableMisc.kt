package avianfire

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import org.fife.ui.rsyntaxtextarea.SyntaxConstants
import org.fife.ui.rtextarea.RTextScrollPane
import java.awt.BorderLayout
import java.awt.Font
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.JTextField

private fun sqlArea(host: EditorHost, editable: Boolean) = CodeEditor(20, 80, EditorContext.of(host), editable = editable, folding = true)

class DescriptionSection(private val ctx: TableContext) : Section(t("table.tab.description"), "description", HotkeyAction.TAB_DESCRIPTION) {
    private val area = JTextArea().apply { lineWrap = true; wrapStyleWord = true }

    init {
        add(JScrollPane(area), BorderLayout.CENTER)
        add(javax.swing.JPanel(java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 6, 4)).apply { add(Ui.button(t("action.save")) { save() }) }, BorderLayout.NORTH)
    }

    override fun load() {
        ctx.run({ m, _ -> m.description(ctx.objectKind, ctx.tableName) }) { r ->
            r.onSuccess { area.text = it ?: ""; area.caretPosition = 0 }.onFailure { ctx.fail(it) }
        }
    }

    private fun save() {
        val target = Ddl.objectKeyword(ctx.objectKind) + " " + quoteIdentifier(ctx.tableName)
        ctx.apply(t("table.tab.description"), Ddl.commentOn(target, area.text.trim())) { ctx.reloadAll() }
    }
}

class DdlSection(
    private val ctx: TableContext,
    private val build: (Metadata, String) -> String = { m, name -> Ddl.tableScript(m, name, ctx.isView) },
) : Section("DDL", "ddl") {
    private val area = sqlArea(ctx.editorHost, false)

    init {
        add(RTextScrollPane(area), BorderLayout.CENTER)
        add(
            Ui.buttons(
                Ui.hotButton(t("action.refresh"), HotkeyAction.REFRESH) { load() },
                Ui.button(t("action.copy")) { Ui.copyToClipboard(ctx.editorHost.entry.ending.apply(area.text)) },
                Ui.button(t("action.openInSql")) { ctx.editorHost.openSql(area.text) },
            ),
            BorderLayout.NORTH,
        )
    }

    override fun load() {
        ctx.run({ m, _ -> build(m, ctx.tableName) }) { r ->
            r.onSuccess { area.text = it; area.caretPosition = 0; area.discardAllEdits() }.onFailure { ctx.fail(it) }
        }
    }
}

/** Текст представления целиком (`CREATE OR ALTER VIEW`) с компиляцией. */
class ViewSourceSection(private val ctx: TableContext) : Section(t("view.tab.source"), "view.source") {
    private val area = sqlArea(ctx.editorHost, true)

    init {
        add(RTextScrollPane(area), BorderLayout.CENTER)
        add(
            Ui.buttons(
                Ui.button(t("action.compile")) { compile() },
                Ui.hotButton(t("action.refresh"), HotkeyAction.REFRESH) { load() },
            ),
            BorderLayout.NORTH,
        )
    }

    override fun load() {
        ctx.run({ m, _ -> Ddl.view(ctx.tableName, m.columns(ctx.tableName), m.viewSource(ctx.tableName)) }) { r ->
            r.onSuccess { area.text = it; area.caretPosition = 0; area.discardAllEdits() }.onFailure { ctx.fail(it) }
        }
    }

    private fun compile() {
        ctx.apply(t("action.compile"), area.text) { ctx.reloadAll() }
    }
}

class GrantsSection(private val ctx: TableContext) : Section(t("table.tab.grants"), "grants", HotkeyAction.TAB_GRANTS) {
    private val model = ReadOnlyModel(listOf(t("col.user"), t("col.grantee"), t("col.privilege"), t("col.field"), t("col.grantOption"), t("col.grantor")))
    private val table = Ui.table(model)
    private var items: List<PrivilegeInfo> = emptyList()

    init {
        add(JScrollPane(table), BorderLayout.CENTER)
        add(Ui.buttons(Ui.button(t("grant.add")) { grant() }, Ui.button(t("grant.revoke")) { revoke() }, Ui.hotButton(t("action.refresh"), HotkeyAction.REFRESH) { load() }), BorderLayout.NORTH)
        table.hot = mapOf(HotkeyAction.ITEM_ADD to { grant() }, HotkeyAction.ITEM_DELETE to { revoke() })
        table.menu = { row -> listOfNotNull(Ui.item(t("grant.add")) { grant() }, if (row >= 0) Ui.item(t("grant.revoke")) { revoke() } else null, Ui.item(t("action.refresh")) { load() }) }
    }

    /** Для таблиц и представлений тип объекта в GRANT не пишется. */
    private fun grantObject(): String = when (ctx.objectKind) {
        Kind.PROCEDURES -> "PROCEDURE "
        Kind.INTERNAL_FUNCTIONS -> "FUNCTION "
        Kind.PACKAGES -> "PACKAGE "
        else -> ""
    } + quoteIdentifier(ctx.tableName)

    private fun granteeType(code: Int) = when (code) {
        8 -> "USER"; 13 -> "ROLE"; 2 -> "TRIGGER"; 5 -> "PROCEDURE"; 0 -> "VIEW"; 15 -> "FUNCTION"; 18 -> "PACKAGE"; else -> "USER"
    }

    private fun privilegeName(code: String) = when (code) {
        "S" -> "SELECT"; "I" -> "INSERT"; "U" -> "UPDATE"; "D" -> "DELETE"; "R" -> "REFERENCES"; "X" -> "EXECUTE"; "M" -> "MEMBER OF"; else -> code
    }

    override fun load() {
        ctx.run({ m, _ -> m.privileges(ctx.tableName, ctx.objectKind) }) { r ->
            r.onSuccess { list ->
                items = list
                model.rows = list.map { listOf(it.user, granteeType(it.userType), privilegeName(it.privilege), it.field ?: "", if (it.grantOption) "✓" else "", it.grantor ?: "") }
            }.onFailure { ctx.fail(it) }
        }
    }

    /** Диалог выдачи привилегии (кнопка «Раздать привилегии» в редакторе процедуры и кнопка вкладки). */
    fun grant() {
        if (!ctx.canWrite()) return
        val who = JTextField(20)
        val type = JComboBox(arrayOf("USER", "ROLE", "PUBLIC"))
        val routine = ctx.objectKind in setOf(Kind.PROCEDURES, Kind.INTERNAL_FUNCTIONS, Kind.PACKAGES)
        val boxes = (if (routine) listOf("EXECUTE") else listOf("SELECT", "INSERT", "UPDATE", "DELETE", "REFERENCES"))
            .map { JCheckBox(it, it == "SELECT" || it == "EXECUTE") }
        val option = JCheckBox("WITH GRANT OPTION")
        val form = Forms.grid(
            t("col.grantee") to type, t("col.user") to who,
            *boxes.map { "" to it as javax.swing.JComponent }.toTypedArray(), "" to option,
        )
        val script = CreateDialog.show(ctx.dialogParent, t("grant.add"), form, ctx.lazyMode, links = ctx.links, focus = who) {
            val privileges = boxes.filter { it.isSelected }.joinToString(", ") { it.text }
            require(privileges.isNotEmpty()) { t("grant.noPrivileges") }
            val target = when (type.selectedItem) {
                "PUBLIC" -> "PUBLIC"
                else -> {
                    require(who.text.isNotBlank()) { t("grant.noGrantee") }
                    "${type.selectedItem} ${who.text.trim()}"
                }
            }
            "GRANT $privileges ON ${grantObject()} TO $target${if (option.isSelected) " WITH GRANT OPTION" else ""};\n"
        } ?: return
        ctx.execute(script) { ctx.reloadAll() }
    }

    private fun revoke() {
        val p = Ui.selectedModelRow(table).let { if (it >= 0) items.getOrNull(it) else null } ?: return
        val who = if (p.user == "PUBLIC") "PUBLIC" else "${granteeType(p.userType)} ${quoteIdentifier(p.user)}"
        val priv = privilegeName(p.privilege)
        val column = p.field?.let { " (${quoteIdentifier(it)})" } ?: ""
        ctx.apply(t("grant.revoke"), "REVOKE $priv$column ON ${grantObject()} FROM $who;\n") { ctx.reloadAll() }
    }
}
