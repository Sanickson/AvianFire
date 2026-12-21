package avianfire

import java.awt.Component
import javax.swing.JCheckBox
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JTextField

/** Диалог создания домена с теми же полями, что и редактор домена; возвращает скрипт `CREATE DOMAIN` или null при отмене. */
object DomainDialog {
    /** Диалог из вкладок «Форма» и «DDL» ([CreateDialog]); возвращает итоговый скрипт или null при отмене. */
    fun show(owner: Component?, charsets: List<String>, collations: Map<String, List<String>>, lazy: Boolean, links: EditorLinks? = null, version: FbVersion = FbVersion.LATEST): String? {
        val name = JTextField(30)
        val picker = TypePicker(charsets, collations, version).also { it.select("VARCHAR", 100, null, null, null, null, null) }
        val notNull = JCheckBox(t("col.notNull"))
        val default = JTextField(30)
        val check = JTextField(40)
        val form: JPanel = Forms.grid(t("col.name") to name, *picker.rows, "" to notNull, t("col.default") to default, t("field.tab.check") to check)
        return CreateDialog.show(owner, t("menu.create", Kind.DOMAINS.title), form, lazy, focus = name, links = links) {
            val n = name.text.trim()
            require(n.isNotEmpty()) { t("domain.nameRequired") }
            buildString {
                append("CREATE DOMAIN ").append(quoteIdentifier(n)).append(" AS ").append(picker.sql())
                normalizeDefault(default.text)?.let { append(' ').append(it) }
                if (notNull.isSelected) append(" NOT NULL")
                val c = check.text.trim().removePrefix("CHECK").removePrefix("check").trim().removePrefix("(").removeSuffix(")").trim()
                if (c.isNotEmpty()) append(" CHECK (").append(c).append(")")
                picker.collation.takeIf { it.isNotEmpty() }?.let { append(" COLLATE ").append(it) }
                append(";\n")
            }
        }
    }
}
