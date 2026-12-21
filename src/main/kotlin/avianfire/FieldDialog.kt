package avianfire

import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import javax.swing.BorderFactory
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.JScrollPane
import javax.swing.JSpinner
import javax.swing.JTabbedPane
import javax.swing.JTextArea
import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import javax.swing.JTextField
import javax.swing.SpinnerNumberModel
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.WindowConstants

/** Данные базы для диалога поля: домены, кодировки и сортировки. */
class FieldDialogData(val domains: List<DomainInfo>, val charsets: List<String>, val collations: Map<String, List<String>>, val version: FbVersion = FbVersion.LATEST)

class FieldSpec(
    val name: String,
    /** Имя домена без кавычек или null, если задан тип. */
    val domain: String?,
    /** Тип SQL без домена, например `VARCHAR(100) CHARACTER SET WIN1251`. */
    val typeSql: String,
    val notNull: Boolean,
    val primaryKey: Boolean,
    val default: String,
    val check: String,
    val computed: String,
    /** `BY DEFAULT`, `ALWAYS` или пусто. */
    val identity: String,
    val description: String,
    val collate: String,
    /** Границы массива, например `[1:12]`; пусто, если поле не массив. */
    val arrayBounds: String = "",
) {
    /** Тип в определении: домен или тип SQL. */
    val declared: String get() = domain?.let { quoteIdentifier(it) } ?: typeSql
}

/** Скрипты добавления и изменения поля. */
object FieldScript {
    /** Определение колонки: имя, тип и ограничения (для `ADD` и для `CREATE TABLE`). */
    fun columnDef(f: FieldSpec): String = buildString {
        append(quoteIdentifier(f.name)).append(' ')
        if (f.computed.isNotBlank()) {
            append("COMPUTED BY (").append(f.computed.trim().removePrefix("(").removeSuffix(")")).append(")")
        } else {
            append(f.declared)
            if (f.domain == null && f.arrayBounds.isNotBlank()) append(' ').append(f.arrayBounds)
            if (f.identity.isNotBlank()) append(" GENERATED ${f.identity} AS IDENTITY")
            normalizeDefault(f.default)?.let { append(' ').append(it) }
            if (f.notNull || f.primaryKey) append(" NOT NULL")
            if (f.check.isNotBlank()) append(" CHECK (").append(f.check.trim().removePrefix("(").removeSuffix(")")).append(")")
            if (f.collate.isNotBlank()) append(" COLLATE ").append(f.collate)
        }
    }

    fun add(table: String, f: FieldSpec, names: NameTemplates = NameTemplates()): String = buildString {
        val t = quoteIdentifier(table)
        val col = quoteIdentifier(f.name)
        append("ALTER TABLE $t ADD ").append(columnDef(f))
        append(";\n")
        if (f.primaryKey) append("ALTER TABLE $t ADD CONSTRAINT ${quoteIdentifier(NameTemplates.name(names.primaryKeyTemplate, table, listOf(f.name)).take(31))} PRIMARY KEY ($col);\n")
        if (f.description.isNotBlank()) append(Ddl.commentOn("COLUMN $t.$col", f.description.trim()))
    }

    private fun literal(name: String) = "'" + name.replace("'", "''") + "'"

    /**
     * Включение и выключение NOT NULL у существующего поля. С Firebird 3.0 это `ALTER COLUMN ... SET/DROP NOT NULL`; в 2.5 такой команды
     * нет, и правится собственный признак поля в `RDB$RELATION_FIELDS` (так делают и другие инструменты): сервер при этом ничего не
     * проверяет, поэтому перед включением нужно убедиться, что в поле нет NULL ([countNulls]), а поле не должно входить в первичный ключ.
     */
    fun nullability(table: String, column: String, notNull: Boolean, version: FbVersion): String {
        val t = quoteIdentifier(table)
        val col = quoteIdentifier(column)
        if (version >= FbVersion.V3_0) return "ALTER TABLE $t ALTER COLUMN $col ${if (notNull) "SET" else "DROP"} NOT NULL;\n"
        return "UPDATE RDB\$RELATION_FIELDS SET RDB\$NULL_FLAG = ${if (notNull) "1" else "NULL"} " +
            "WHERE RDB\$RELATION_NAME = ${literal(table)} AND RDB\$FIELD_NAME = ${literal(column)};\n"
    }

    /** Сколько строк таблицы имеют NULL в поле: больше нуля значит, что NOT NULL включать нельзя. */
    fun countNulls(c: java.sql.Connection, table: String, column: String): Long =
        c.createStatement().use { st -> st.executeQuery("select count(*) from ${quoteIdentifier(table)} where ${quoteIdentifier(column)} is null").use { it.next(); it.getLong(1) } }

    fun alter(table: String, old: ColumnInfo, f: FieldSpec, version: FbVersion = FbVersion.LATEST): String = buildString {
        val t = quoteIdentifier(table)
        val col = quoteIdentifier(old.name)
        if (!f.declared.equals(old.declaredType, true)) append("ALTER TABLE $t ALTER COLUMN $col TYPE ${f.declared};\n")
        val newDefault = defaultKey(f.default)
        val oldDefault = old.defaultSource?.let { defaultKey(it) }
        if (newDefault != oldDefault) {
            if (newDefault == null) append("ALTER TABLE $t ALTER COLUMN $col DROP DEFAULT;\n")
            else append("ALTER TABLE $t ALTER COLUMN $col SET ${normalizeDefault(f.default)};\n")
        }
        if (f.notNull != old.ddlNotNull) append(nullability(table, old.name, f.notNull, version))
        if (f.name != old.name) append("ALTER TABLE $t ALTER COLUMN $col TO ${quoteIdentifier(f.name)};\n")
        if (f.description != (old.description ?: "")) append(Ddl.commentOn("COLUMN $t.${quoteIdentifier(f.name)}", f.description))
    }
}

/** Диалог добавления и правки поля: домен или тип, значение по умолчанию, проверка, вычисляемое поле, автоинкремент. */
class FieldDialog(
    owner: Component?, private val table: String, private val data: FieldDialogData, private val existing: ColumnInfo?,
    /** Ленивый режим: OK сразу отдаёт скрипт на выполнение; обычный: OK ведёт на вкладку «Скрипт» на проверку. */
    private val lazy: Boolean = false,
    private val links: EditorLinks? = null,
    private val names: NameTemplates = NameTemplates(),
    /** Поля первичного ключа таблицы: в 2.5 с них нельзя снять NOT NULL (проверка при OK). */
    private val primaryKeyColumns: Set<String> = emptySet(),
) : JDialog(Ui.modalOwner(owner?.let { SwingUtilities.getWindowAncestor(it) }), if (existing == null) t("field.new") else t("field.edit"), java.awt.Dialog.ModalityType.APPLICATION_MODAL) {
    private val nameField = JTextField(existing?.name ?: "", 24)
    private val notNullBox = JCheckBox(t("col.notNull"), existing?.ddlNotNull == true)
    private val pkBox = JCheckBox(t("field.primaryKey"))

    init {
        // в Firebird 2.5 NOT NULL у существующего поля меняется правкой RDB$RELATION_FIELDS (скрипт виден на вкладке «Скрипт»)
        if (existing != null && data.version < FbVersion.V3_0) notNullBox.toolTipText = t("field.notNull.legacy")
    }

    private val domainFilter = JTextField(24)
    private val domainModel = ReadOnlyModel(
        listOf(t("field.tab.domain"), t("col.type"), t("col.length"), t("col.precision"), t("col.scale"), t("col.charset"), "NULL", t("col.default")),
        columnClasses = mapOf(2 to Int::class.javaObjectType, 3 to Int::class.javaObjectType, 4 to Int::class.javaObjectType),
    )
    private val domainTable = Ui.table(domainModel, resizeOff = true)
    private var domain: String? = existing?.domain
    private var typePanelComponent: JPanel? = null

    private val typePicker = TypePicker(data.charsets, data.collations, data.version)

    private val defaultField = JTextArea(existing?.defaultSource?.removePrefix("DEFAULT ")?.removePrefix("default ") ?: "", 3, 30).apply { lineWrap = true; wrapStyleWord = true }
    private val checkField = JTextArea(3, 40).apply { lineWrap = true; wrapStyleWord = true }
    private val computedArea = JTextArea(5, 50).apply { lineWrap = true }
    private val identityNone = JRadioButton(t("field.identity.none"), true)
    private val identityDefault = JRadioButton("GENERATED BY DEFAULT AS IDENTITY")
    private val identityAlways = JRadioButton("GENERATED ALWAYS AS IDENTITY")
    private val descriptionArea = JTextArea(existing?.description ?: "", 5, 50).apply { lineWrap = true; wrapStyleWord = true }
    private val scriptArea = CodeEditor(10, 60, EditorContext.of(links))
    private var scriptManual = false
    private var scriptLoading = false

    /** Итоговый скрипт после OK: из формы или правленный вручную на вкладке «Скрипт». */
    var script: String = ""
        private set
    private val arrayModel = RowsModel(listOf(t("array.lower"), t("array.upper")))
    private val tabs = JTabbedPane().also { Ui.cardTabs(it) }
    private var result: FieldSpec? = null
    private var scriptPanel: JPanel? = null
    private val tabKeys = LinkedHashMap<Component, String>()
    private var updatingDomains = false

    init {
        ButtonGroup().apply { add(identityNone); add(identityDefault); add(identityAlways) }
        fillDomains("")
        domainFilter.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = fillDomains(domainFilter.text)
            override fun removeUpdate(e: DocumentEvent) = fillDomains(domainFilter.text)
            override fun changedUpdate(e: DocumentEvent) = Unit
        })
        domainTable.selectionModel.addListSelectionListener {
            if (it.valueIsAdjusting || updatingDomains) return@addListSelectionListener
            val row = Ui.selectedModelRow(domainTable)
            if (row >= 0) { domain = domainModel.rows[row][0] as String; updateTypeTab() }
        }
        if (existing != null) fillFromExisting(existing)

        val header = JPanel(java.awt.GridBagLayout()).apply {
            border = BorderFactory.createEmptyBorder(10, 12, 4, 12)
            fun place(component: Component, x: Int, y: Int, insets: java.awt.Insets, fill: Int = java.awt.GridBagConstraints.NONE, weightx: Double = 0.0) =
                add(component, java.awt.GridBagConstraints().apply { gridx = x; gridy = y; this.insets = insets; anchor = java.awt.GridBagConstraints.WEST; this.fill = fill; this.weightx = weightx })
            val label = java.awt.Insets(3, 0, 3, 10)
            val field = java.awt.Insets(3, 0, 3, 0)
            val box = java.awt.Insets(3, 18, 3, 0)
            place(JLabel(t("field.table")), 0, 0, label)
            place(JTextField(table, 24).apply { isEditable = false }, 1, 0, field, java.awt.GridBagConstraints.HORIZONTAL, 1.0)
            if (existing == null) place(pkBox, 2, 0, box)
            place(JLabel(t("field.name")), 0, 1, label)
            place(nameField, 1, 1, field, java.awt.GridBagConstraints.HORIZONTAL, 1.0)
            place(notNullBox, 2, 1, box)
        }
        fun addTab(key: String, component: Component) { tabs.addTab(t("field.tab.$key"), component); tabKeys[component] = key }
        addTab("domain", domainPanel())
        typePanelComponent = typePanel()
        addTab("type", typePanelComponent!!)
        addTab("array", arrayPanel())
        addTab("default", defaultPanel())
        addTab("check", checkPanel())
        addTab("computed", padded(JScrollPane(computedArea)))
        if (data.version >= FbVersion.V3_0) addTab("identity", padded(JPanel(java.awt.GridLayout(0, 1, 0, 4)).apply { add(identityNone); add(identityDefault); add(identityAlways) }))
        addTab("description", padded(JScrollPane(descriptionArea)))
        scriptArea.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) { if (!scriptLoading) scriptManual = true }
            override fun removeUpdate(e: DocumentEvent) { if (!scriptLoading) scriptManual = true }
            override fun changedUpdate(e: DocumentEvent) = Unit
        })
        val refreshButton = JButton(t("create.refresh")).apply {
            addActionListener {
                if (scriptManual && javax.swing.JOptionPane.showConfirmDialog(this@FieldDialog, t("create.refreshConfirm"), title, javax.swing.JOptionPane.OK_CANCEL_OPTION, javax.swing.JOptionPane.WARNING_MESSAGE) != javax.swing.JOptionPane.OK_OPTION) return@addActionListener
                scriptManual = false
                refreshScript()
            }
        }
        scriptPanel = padded(JPanel(BorderLayout(0, 4)).apply {
            add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { add(JLabel(t("create.ddlHint"))); add(refreshButton) }, BorderLayout.NORTH)
            add(org.fife.ui.rtextarea.RTextScrollPane(scriptArea), BorderLayout.CENTER)
        })
        addTab("script", scriptPanel!!)
        if (existing != null) listOf(tabs.indexOfTab(t("field.tab.check")), tabs.indexOfTab(t("field.tab.computed")), tabs.indexOfTab(t("field.tab.identity")), tabs.indexOfTab(t("field.tab.array"))).forEach { if (it >= 0) tabs.setEnabledAt(it, false) }
        tabs.addChangeListener { if (tabs.selectedComponent === scriptPanel) refreshScript() }
        updateTypeTab()
        selectRememberedTab()

        val ok = JButton(t("common.ok")).apply { addActionListener { accept() } }
        tabs.addChangeListener { ok.text = if (tabs.selectedComponent === scriptPanel) t("editor.execute") else t("common.ok") }
        val cancel = JButton(t("common.cancel")).apply { addActionListener { dispose() } }
        contentPane.layout = BorderLayout()
        contentPane.add(header, BorderLayout.NORTH)
        contentPane.add(tabs, BorderLayout.CENTER)
        contentPane.add(JPanel(FlowLayout(FlowLayout.RIGHT)).apply { add(ok); add(cancel) }, BorderLayout.SOUTH)
        rootPane.defaultButton = ok
        // Фокус на имя поля сразу при открытии (иначе он на поле «Таблица»).
        addWindowListener(object : java.awt.event.WindowAdapter() {
            override fun windowOpened(e: java.awt.event.WindowEvent) { nameField.requestFocusInWindow() }
        })
        defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
        domainTable.preferredScrollableViewportSize = Dimension(700, 180)
        pack()
        setSize(920, maxOf(height, 440))
        setLocationRelativeTo(owner)
    }

    /** Открывает вкладку, на которой диалог закрывали в прошлый раз; если она недоступна, первую доступную. */
    private fun selectRememberedTab() {
        val remembered = tabKeys.entries.firstOrNull { it.value == lastTab }?.key?.let { tabs.indexOfComponent(it) } ?: -1
        val target = if (remembered >= 0 && tabs.isEnabledAt(remembered)) remembered else (0 until tabs.tabCount).firstOrNull { tabs.isEnabledAt(it) } ?: 0
        tabs.selectedIndex = target
    }

    override fun dispose() {
        tabKeys[tabs.selectedComponent]?.takeIf { it != "script" }?.let { lastTab = it }
        super.dispose()
    }

    private fun snippetButtons(target: javax.swing.text.JTextComponent, snippets: List<String>) = JPanel(java.awt.GridLayout(0, 4, 6, 6)).apply {
        snippets.forEach { snippet -> add(JButton(snippet).apply { addActionListener { target.text = snippet; target.requestFocusInWindow() } }) }
    }

    private fun defaultPanel(): JPanel {
        val snippets = listOf("NULL", "0", "1", "''", "CURRENT_DATE", "CURRENT_TIME", "CURRENT_TIMESTAMP", "CURRENT_USER", "CURRENT_ROLE", "CURRENT_CONNECTION", "CURRENT_TRANSACTION", "UUID_TO_CHAR(GEN_UUID())")
        val body = JPanel(BorderLayout(0, 10)).apply {
            add(JScrollPane(defaultField), BorderLayout.NORTH)
            add(JPanel(BorderLayout(0, 4)).apply {
                add(JLabel(t("field.default.quick")).apply { foreground = java.awt.Color.GRAY }, BorderLayout.NORTH)
                add(snippetButtons(defaultField, snippets), BorderLayout.CENTER)
            }, BorderLayout.CENTER)
            add(JLabel(t("field.default.hint")).apply { foreground = java.awt.Color.GRAY }, BorderLayout.SOUTH)
        }
        return padded(JPanel(BorderLayout()).apply { add(body, BorderLayout.NORTH) })
    }

    private fun checkPanel(): JPanel {
        val body = JPanel(BorderLayout(0, 10)).apply {
            add(JScrollPane(checkField), BorderLayout.NORTH)
            add(JLabel(t("field.check.hint")).apply { foreground = java.awt.Color.GRAY }, BorderLayout.CENTER)
        }
        return padded(JPanel(BorderLayout()).apply { add(body, BorderLayout.NORTH) })
    }

    private fun padded(c: Component) = JPanel(BorderLayout()).apply { border = BorderFactory.createEmptyBorder(12, 12, 12, 12); add(c, BorderLayout.CENTER) }

    private fun fillDomains(filter: String) {
        val needle = filter.trim().lowercase()
        updatingDomains = true
        try {
            domainModel.rows = data.domains.filter { needle.isEmpty() || it.name.lowercase().contains(needle) }.map { d ->
                listOf(d.name, d.baseType.ifEmpty { d.typeText }, d.length, d.precision, d.scale, d.charset?.takeIf { d.baseType in setOf("CHAR", "VARCHAR") || (d.baseType == "BLOB" && d.subType == 1) } ?: "", if (d.notNull) "NOT NULL" else "", d.defaultSource?.removePrefix("DEFAULT ")?.removePrefix("default ") ?: "")
            }
            Ui.fitColumns(domainTable, maxWidth = 260, includeHeader = false)
            val row = domainModel.rows.indexOfFirst { it[0] == domain }
            if (row >= 0) {
                val view = domainTable.convertRowIndexToView(row)
                domainTable.setRowSelectionInterval(view, view)
                domainTable.scrollRectToVisible(domainTable.getCellRect(view, 0, true))
            } else {
                domainTable.clearSelection()
            }
        } finally {
            updatingDomains = false
        }
    }

    private fun domainPanel(): JPanel {
        val clear = JButton(t("field.domain.clear")).apply { addActionListener { domain = null; domainTable.clearSelection(); updateTypeTab() } }
        val top = JPanel(BorderLayout(6, 0)).apply { add(JLabel(t("field.domain.search")), BorderLayout.WEST); add(domainFilter, BorderLayout.CENTER); add(clear, BorderLayout.EAST) }
        return padded(JPanel(BorderLayout(0, 6)).apply {
            add(top, BorderLayout.NORTH)
            add(JScrollPane(domainTable), BorderLayout.CENTER)
        })
    }

    /** Если выбран домен, вкладка «Тип поля» недоступна, а её название зачёркнуто. */
    private fun updateTypeTab() {
        val panel = typePanelComponent ?: return
        val index = tabs.indexOfComponent(panel)
        if (index < 0) return
        val off = domain != null
        tabs.setEnabledAt(index, !off)
        tabs.indexOfTab(t("field.tab.array")).takeIf { it >= 0 }?.let { tabs.setEnabledAt(it, !off && existing == null) }
        tabs.setTitleAt(index, if (off) "<html><s><font color='#9A9A9A'>${t("field.tab.type")}</font></s></html>" else t("field.tab.type"))
    }

    private fun typePanel(): JPanel {
        val grid = Forms.grid(
            *typePicker.rows,
        )
        return padded(JPanel(BorderLayout(0, 8)).apply {
            add(grid, BorderLayout.NORTH)
            add(JLabel(t("field.type.hint")).apply { foreground = java.awt.Color.GRAY }, BorderLayout.SOUTH)
        })
    }

    private fun fillFromExisting(c: ColumnInfo) {
        typePicker.select(c.baseType, c.length, c.precision, c.scale, c.subType, c.charset, c.collation)
        if (c.computedSource != null) computedArea.text = c.computedSource.trim().removePrefix("(").removeSuffix(")")
        when {
            c.identity?.contains("ALWAYS") == true -> identityAlways.isSelected = true
            c.identity != null -> identityDefault.isSelected = true
        }
    }

    private fun arrayPanel(): JPanel {
        val table = ZebraTable(arrayModel).apply { rowHeight = 24 }
        val buttons = Ui.buttons(
            Ui.hotButton(t("action.add"), HotkeyAction.ITEM_ADD) { if (table.isEditing) table.cellEditor.stopCellEditing(); arrayModel.add(arrayModel.newRow("1", "")) },
            Ui.hotButton(t("action.delete"), HotkeyAction.ITEM_DELETE) { if (table.isEditing) table.cellEditor.stopCellEditing(); table.selectedRow.takeIf { it >= 0 }?.let { arrayModel.removeAt(it) } },
        )
        return padded(JPanel(BorderLayout(0, 6)).apply {
            add(buttons, BorderLayout.NORTH)
            add(JScrollPane(table).apply { preferredSize = Dimension(300, 120) }, BorderLayout.CENTER)
            add(JLabel(t("array.hint")).apply { foreground = java.awt.Color.GRAY }, BorderLayout.SOUTH)
        })
    }

    /** `[1:12, 0:9]` по строкам таблицы границ; неполные строки пропускаются. */
    private fun arrayBounds(): String {
        if (domain != null || existing != null) return ""
        val parts = arrayModel.rows.mapNotNull {
            val lower = (it[0] as? String).orEmpty().trim().ifEmpty { "1" }.toIntOrNull()
            val upper = (it[1] as? String).orEmpty().trim().toIntOrNull()
            if (lower == null || upper == null) null else "$lower:$upper"
        }
        return if (parts.isEmpty()) "" else parts.joinToString(", ", "[", "]")
    }

    private fun build(): FieldSpec {
        val identity = when { identityAlways.isSelected -> "ALWAYS"; identityDefault.isSelected -> "BY DEFAULT"; else -> "" }
        val collation = if (domain == null) typePicker.collation else ""
        return FieldSpec(
            nameField.text.trim(), domain, typePicker.sql(), notNullBox.isSelected, pkBox.isSelected, defaultField.text.trim(), checkField.text.trim(),
            computedArea.text.trim(), identity, descriptionArea.text.trim(), collation, arrayBounds(),
        )
    }

    private fun generatedScript(): String {
        val spec = build()
        return if (spec.name.isEmpty()) "" else if (existing == null) FieldScript.add(table, spec, names) else FieldScript.alter(table, existing, spec, data.version)
    }

    /** Строит скрипт из формы; текст, правленный вручную, не трогается (его заменяет кнопка «Обновить из формы»). */
    private fun refreshScript() {
        if (scriptManual) return
        scriptLoading = true
        scriptArea.text = generatedScript()
        scriptArea.caretPosition = 0
        scriptArea.discardAllEdits()
        scriptLoading = false
    }

    private fun accept() {
        if (nameField.text.isBlank()) {
            tabs.selectedIndex = 0
            nameField.requestFocusInWindow()
            return
        }
        if (existing != null && data.version < FbVersion.V3_0 && !notNullBox.isSelected && existing.ddlNotNull && existing.name in primaryKeyColumns) {
            javax.swing.JOptionPane.showMessageDialog(this, t("field.notNull.primaryKey", existing.name), title, javax.swing.JOptionPane.WARNING_MESSAGE)
            tabs.selectedIndex = 0
            return
        }
        val onScript = tabs.selectedComponent === scriptPanel
        if (!onScript && !lazy) {
            // Обычный режим: сначала проверка скрипта на вкладке «Скрипт»; «Отмена» там закрывает диалог, форму можно выбрать вкладкой.
            tabs.selectedComponent = scriptPanel
            return
        }
        result = build()
        script = if (onScript || scriptManual) scriptArea.text else generatedScript()
        dispose()
    }

    /** Показывает диалог и возвращает введённое или null при отмене. */
    fun showDialog(): FieldSpec? {
        isVisible = true
        return result
    }
}

/** Вкладка, открытая в диалоге поля в последний раз (до конца работы программы). */
private var lastTab: String? = null
