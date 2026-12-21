package avianfire

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import org.fife.ui.rsyntaxtextarea.SyntaxConstants
import org.fife.ui.rtextarea.RTextScrollPane
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridLayout
import java.sql.Connection
import java.sql.Types
import javax.swing.ButtonGroup
import javax.swing.DefaultCellEditor
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.JScrollPane
import javax.swing.JSpinner
import javax.swing.JSplitPane
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.SpinnerNumberModel
import javax.swing.border.EmptyBorder
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.text.BadLocationException

private val errorPosition = Regex("line (\\d+), column (\\d+)", RegexOption.IGNORE_CASE)
private val triggerFor = Regex("\\bfor\\s+(\"[^\"]+\"|[\\p{L}\\p{N}_$]+)", RegexOption.IGNORE_CASE)
private val suspendWord = Regex("\\bsuspend\\b", RegexOption.IGNORE_CASE)

private fun sqlEditor(host: EditorHost, triggerTable: () -> String? = { null }, variables: () -> List<Pair<String, String>> = { emptyList() }, localRoutines: () -> List<Pair<String, String>> = { emptyList() }) =
    CodeEditor(20, 80, EditorContext.of(host), folding = true).also { it.triggerTable = triggerTable; it.variables = variables; it.localRoutines = localRoutines }

/**
 * Где в тексте описана переменная или параметр [name]: `DECLARE [VARIABLE] имя`, иначе первое упоминание (не `:имя`) после первой
 * скобки заголовка, то есть в списке параметров. null, если не найдено.
 */
internal fun declarationOffset(text: String, name: String): Int? {
    val n = Regex.escape(name)
    Regex("(?i)\\bdeclare\\s+(?:variable\\s+)?($n)(?![\\w$])").find(text)?.let { return it.groups[1]!!.range.first }
    val from = text.indexOf('(').coerceAtLeast(0)
    return Regex("(?i)(?<![:\\w$.])$n(?![\\w$])").find(text, from)?.range?.first
}

private class LoadedRoutine(val text: String, val descriptions: Map<String, String> = emptyMap())

/**
 * Редактор процедуры, функции или триггера. Два режима:
 * обычный (весь текст в одном редакторе) и ленивый (параметры, переменные и курсоры таблицами, в редакторе только тело).
 */
class RoutineEditorTab(host: EditorHost, kind: Kind, name: String?, private val newTable: String? = null) :
    ObjectTab(host, kind, name), TableContext {
    override val tableName: String get() = objectName ?: ""
    override val isView = false
    override val objectKind: Kind get() = kind
    override val editorHost: EditorHost get() = host
    override val dialogParent get() = window

    /** Вызывается, когда новый объект получил имя после первой компиляции. */
    var onNamed: ((String) -> Unit)? = null

    private val isTrigger = kind == Kind.TRIGGERS
    private val isFunction = kind == Kind.INTERNAL_FUNCTIONS
    private var mode = host.entry.editMode
    private var modified = false
    private var loading = false

    // обычный режим
    private val normalEditor = sqlEditor(host, { triggerTableName() }, { routineVariables() }, { routineLocals() })

    // ленивый режим
    private val nameField = JTextField(28)
    private val nameTitle = ObjectTitle(nameField)
    private val inputs = ParamRowModel(withDescription = true)
    private val outputs = ParamRowModel(withDescription = true)
    /** Описания параметров по точным именам: хранятся в базе отдельно от текста и при CREATE OR ALTER теряются. */
    private var knownDescriptions: Map<String, String> = emptyMap()
    /** Описания, которые сейчас записаны в базе: по ним находятся очищенные пользователем, их надо стереть. */
    private var appliedDescriptions: Map<String, String> = emptyMap()
    private val variables = ParamRowModel()
    private var typeData: FieldDialogData? = null
    private val columnCache = HashMap<String, List<ColumnInfo>>()
    private var tableDescriptions: Map<String, String> = emptyMap()

    /** Данные для окна выбора домена или столбца. */
    private val refSource = object : RefSource {
        override fun domains() = host.dbProvider()?.typeData?.domains ?: typeData?.domains ?: emptyList()

        /** Кэш сбросился (список объектов обновлялся после DDL): домены перечитываются, окно выбора обновится само. */
        override fun refreshDomains(done: () -> Unit) {
            val db = host.dbProvider()
            if (db == null || db.typeData != null) return done()
            loadTypeData(done)
        }

        override fun tables(): List<String> =
            host.objectsProvider()?.filter { it.kind == Kind.TABLES || it.kind == Kind.VIEWS }?.flatMap { it.names }?.sorted() ?: emptyList()

        override fun tableDescription(table: String) = tableDescriptions[table].orEmpty()

        override fun columns(table: String, done: (List<ColumnInfo>) -> Unit) {
            columnCache[table]?.takeIf { it.isNotEmpty() }?.let { return done(it) }
            async({ m, _ -> m.columns(table) }) { r -> r.onSuccess { columnCache[table] = it; done(it) } }
        }
    }

    private val typeEditors = ArrayList<Triple<JComboBox<String>, JComboBox<String>, JComboBox<String>>>()
    private val cursors = RowsModel(listOf(t("col.name"), t("lazy.query")), hidden = 2)
    private val returnsField = JTextField(24)
    private val deterministic = JCheckBox("DETERMINISTIC")
    private val bodyEditor = sqlEditor(host, { triggerTableName() }, { routineVariables() }, { routineLocals() })
    private val paramTables = ArrayList<JTable>()
    private val lazyCards = CardLayout()
    private val lazyPages = JPanel(lazyCards)

    private class SubItem(var text: String) {
        override fun toString() = SubRoutineSplit.name(text)
    }
    private val subs = javax.swing.DefaultListModel<SubItem>()
    private val subList = javax.swing.JList(subs)
    private var subLoading = false
    private val subEditor = sqlEditor(host, { null }, { subVariables() }, { subLocals() })
    private var subroutinesButton: PillToggle? = null
    private val lazyButtons = HashMap<String, PillToggle>()
    private val tableOfModel = java.util.IdentityHashMap<ParamRowModel, JTable>()

    /** Описание переменной или параметра [name] для позиции курсора: внутри локальной подпрограммы сначала её собственные, потом процедуры. */
    private fun normalDeclaration(name: String): Int? {
        val text = normalEditor.text
        val saved = RoutineParser.lastError
        val split = try { RoutineParser.splitHeader(text) } finally { RoutineParser.lastError = saved }
        if (split != null) {
            val shift = split.first.length
            LocalScopes.declarationAt(split.second, normalEditor.caretPosition - shift, name)?.let { return it + shift }
            // параметры самой процедуры: в списке заголовка
            val header = split.first
            Regex("(?i)(?<![:\\w$.])${Regex.escape(name)}(?![\\w$])").find(header, header.indexOf('(').coerceAtLeast(0))?.let { return it.range.first }
        }
        return declarationOffset(text, name)
    }

    /** Ленивый режим: переменная или параметр описаны в таблицах разделов; открывается нужный раздел с выбранной строкой. */
    private fun goToLazyDeclaration(name: String) {
        for ((model, key) in listOf(inputs to "lazy.inputs", outputs to "lazy.outputs", variables to "lazy.variables")) {
            val i = model.rows.indexOfFirst { it.name.trim().equals(name, ignoreCase = true) }
            if (i < 0) continue
            val title = t(key)
            lazyButtons[title]?.isSelected = true
            lazyCards.show(lazyPages, title)
            tableOfModel[model]?.let { it.setRowSelectionInterval(i, i); it.scrollRectToVisible(it.getCellRect(i, 0, true)); it.requestFocusInWindow() }
            return
        }
    }

    /** Ленивый режим: подпрограммы лежат в списке, а не в тексте тела; переход к ним по имени из кода открывает раздел «Подпрограммы» на нужной. */
    private fun openLocalSub(name: String): Boolean {
        if (mode != EditMode.LAZY) return false
        val i = (0 until subs.size()).firstOrNull { SubRoutineSplit.name(subs.get(it).text).equals(name, ignoreCase = true) } ?: return false
        subroutinesButton?.isSelected = true
        lazyCards.show(lazyPages, t("lazy.subroutines"))
        subList.selectedIndex = i
        subEditor.requestFocusInWindow()
        return true
    }

    // заголовок триггера
    private val relationField = JComboBox<String>().apply { isEditable = true }
    private val activeBox = JCheckBox(t("trigger.active"), true)
    private val beforeRadio = JRadioButton(t("trigger.before"), true)
    private val afterRadio = JRadioButton(t("trigger.after"))
    private val insertBox = JCheckBox("INSERT")
    private val updateBox = JCheckBox("UPDATE")
    private val deleteBox = JCheckBox("DELETE")
    private val dbEvent = JComboBox(arrayOf("") + TriggerInfo.databaseEvents.toTypedArray())
    private val position = JSpinner(SpinnerNumberModel(0, -32768, 32767, 1))

    private val cards = CardLayout()
    private val editorCards = JPanel(cards)
    // Одна кнопка-переключатель: нажата — ленивый режим, отжата — обычный.
    private val lazyButton = javax.swing.JToggleButton(Icons.large("lazy"), mode == EditMode.LAZY).apply {
        toolTipText = t("routine.mode.lazy.tip")
        putClientProperty(com.formdev.flatlaf.FlatClientProperties.BUTTON_TYPE, com.formdev.flatlaf.FlatClientProperties.BUTTON_TYPE_TOOLBAR_BUTTON)
        isFocusable = false
    }

    // Вкладки в одной строке двумя группами: слева редактор, зависимости, описание, права; справа запуск, результаты, анализ, подробно.
    // Содержимое показывает общая область, выбрана вкладка только в одной группе (у другой индекс -1).
    private val contentHost = ContentHost()
    private val leftTabs = ProxyTabs(contentHost).also { Ui.cardTabs(it.strip); Ui.indentFirstTab(it.strip); Ui.matchTabHeight(it.strip) }
    private val rightTabs = ProxyTabs(contentHost).also { Ui.cardTabs(it.strip); Ui.matchTabHeight(it.strip) }
    private var syncingTabs = false
    private val sections = ArrayList<Section>()

    /** Перечитывает разделы после компиляции или обновления; описание параметров запуска тоже устарело. */
    private fun reloadSections() {
        sections.forEach { it.reload() }
        runSection?.invalidate()
    }
    private var runSection: RunSection? = null
    private var grantsSection: GrantsSection? = null

    // кнопки панели инструментов: только значки, подсказки при наведении
    private fun toolButton(icon: String, tip: String, hotkey: HotkeyAction? = null, detail: String? = null, action: () -> Unit): HotButton = Ui.toolButton(icon, tip, hotkey, detail, action)

    private val compileButton = toolButton("compile", t("action.compile"), HotkeyAction.RUN_COMPILE, t("action.compile.tip")) { compile() }
    private val debugButton = toolButton("debug", t("debug.open"), null, t("debug.open.tip")) { objectName?.let { host.openDebugger(kind, it) } }
    private val grantButton = toolButton("grant", t("routine.grant.tip"), null, t("routine.grant.detail")) { grantsSection?.let { selectTab(it); it.grant() } }
    private val commentButton = toolButton("comment", t("routine.comment.tip"), null, t("routine.comment.detail")) { toggleBodyComment(true) }
    private val uncommentButton = toolButton("uncomment", t("routine.uncomment.tip"), null, t("routine.uncomment.detail")) { toggleBodyComment(false) }
    private val formatButton = toolButton("format", t("routine.format.tip"), HotkeyAction.FORMAT, t("routine.format.detail")) { formatCode() }
    private val deleteButton = toolButton("delete", t("action.delete"), null, t("action.delete.tip")) { objectName?.let { host.dropObject(kind, it) } }

    // фиксация и откат запусков процедуры: в шапке, чтобы быть под рукой на любой вкладке (после запуска окно переходит на «Результаты»)
    private val commitButton = toolButton("commit", t("sql.commit"), HotkeyAction.COMMIT, t("routine.commit.tip")) { runSection?.finishTx(true) }.apply { isEnabled = false }
    private val rollbackButton = toolButton("rollback", t("sql.rollback"), HotkeyAction.ROLLBACK, t("routine.rollback.tip")) { runSection?.finishTx(false) }.apply { isEnabled = false }
    // запуск тремя кнопками, как в SQL-редакторе: первая порция, с дочитыванием порциями, всё одним куском
    private val runButton = toolButton("run", t("sql.run"), HotkeyAction.RUN_ROUTINE, t("routine.run.tip")) { runSection?.runFirst() }.apply { isEnabled = false }
    private val runFetchButton = toolButton("run-apply", t("routine.runFetch"), HotkeyAction.RUN_FETCH, t("routine.runFetch.tip")) { runSection?.runFetch() }.apply { isEnabled = false }
    private val runAllButton = toolButton("run-all", t("routine.runAll"), HotkeyAction.RUN_ALL, t("routine.runAll.tip")) { runSection?.runAll() }.apply { isEnabled = false }
    // зелёная панель «Итого» под редактором: что менял запуск без результата (если так выбрано в настройках)
    private val summaryPanel = ErrorPanel({ host.objectsProvider() }, { k, n -> host.openObject(k, n) }, "sql.summary.title", java.awt.Color(0x2E7D32), "sql.summary.copy")
    private val txLabel = JLabel(" ").apply { foreground = java.awt.Color(0xB35900) }
    // отменяет выполняющийся запуск, пока результата ещё нет (транзакция запусков остаётся, её фиксируют или откатывают кнопками рядом)
    private val abortButton = toolButton("abort", t("sql.stop"), HotkeyAction.STOP, t("routine.abort.tip")) { runSection?.cancelRun() }.apply {
        isEnabled = false
        tipDetail = t("routine.abort.tip")
    }

    init {
        bodyEditor.openLocalRoutine = { openLocalSub(it) }
        normalEditor.goToDeclaration = { name -> normalDeclaration(name)?.let { normalEditor.showNearTop(it) } }
        subEditor.goToDeclaration = { name ->
            (LocalScopes.declarationAt(subEditor.text + STUB_MAIN, subEditor.caretPosition, name) ?: declarationOffset(subEditor.text, name))?.let { subEditor.showNearTop(it) }
        }
        bodyEditor.goToDeclaration = { goToLazyDeclaration(it) }
        subEditor.openLocalRoutine = { openLocalSub(it) }
        nameTitle.onRefresh = { reloadWithConfirm() }
        updateTitle()
        val isRoutine = kind == Kind.PROCEDURES || kind == Kind.INTERNAL_FUNCTIONS
        fun separator() = javax.swing.JSeparator(javax.swing.SwingConstants.VERTICAL).apply { preferredSize = Dimension(2, 26) }
        // имя, затем по порядку: режим, обновить | компилировать, отладить | удалить, права | закомментировать, раскомментировать
        val header = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
            // кнопки по 28 px выше поля имени справа и поля фильтра дерева (по 23 px): центр кнопок на их линии, высота шапки прежняя
            border = EmptyBorder(2, 6, 2, 0)
            add(lazyButton); add(formatButton)
            add(separator())
            add(compileButton)
            if (isRoutine || isTrigger) add(debugButton)
            add(separator())
            add(deleteButton)
            if (isRoutine) add(grantButton)
            add(separator())
            add(commentButton); add(uncommentButton)
            if (!isTrigger) {
                add(separator())
                add(runButton); add(runFetchButton); add(runAllButton)
                add(separator())
                add(abortButton)
                add(separator())
                add(commitButton); add(rollbackButton); add(txLabel)
            }
        }
        ButtonGroup().apply { add(beforeRadio); add(afterRadio) }
        add(JPanel(BorderLayout()).apply { add(summaryPanel, BorderLayout.NORTH); add(errorPanel, BorderLayout.SOUTH) }, BorderLayout.SOUTH)
        add(headerWithStripe(JPanel(BorderLayout()).apply {
            add(header, BorderLayout.CENTER)
            add(nameTitle, BorderLayout.EAST)
        }), BorderLayout.NORTH)

        // небольшой зазор над полем: рамка редактора не липнет к линии под вкладками (как в ленивом режиме)
        editorCards.add(JPanel(BorderLayout()).apply { border = EmptyBorder(4, 0, 0, 0); add(RTextScrollPane(normalEditor)) }, "normal")
        editorCards.add(buildLazyPanel(), "lazy")
        leftTabs.addTab(t("routine.tab.editor"), null, editorCards, TabTips.text("editor", HotkeyAction.TAB_TEXT))
        buildSections()
        leftTabs.addChangeListener { onTabChosen(leftTabs, rightTabs) }
        rightTabs.addChangeListener { onTabChosen(rightTabs, leftTabs) }
        val tabRow = JPanel(java.awt.GridBagLayout()).apply {
            val line = javax.swing.BorderFactory.createMatteBorder(0, 0, 1, 0, javax.swing.UIManager.getColor("Component.borderColor") ?: java.awt.Color.LIGHT_GRAY)
            add(leftTabs.strip, java.awt.GridBagConstraints().apply { gridx = 0; anchor = java.awt.GridBagConstraints.WEST; fill = java.awt.GridBagConstraints.VERTICAL })
            add(JPanel().apply { border = line; isOpaque = false }, java.awt.GridBagConstraints().apply { gridx = 1; weightx = 1.0; fill = java.awt.GridBagConstraints.BOTH })
            add(rightTabs.strip, java.awt.GridBagConstraints().apply { gridx = 2; anchor = java.awt.GridBagConstraints.EAST; fill = java.awt.GridBagConstraints.VERTICAL })
        }
        add(JPanel(BorderLayout()).apply { add(tabRow, BorderLayout.NORTH); add(contentHost, BorderLayout.CENTER) }, BorderLayout.CENTER)

        normalEditor.document.addDocumentListener(modifiedListener())
        bodyEditor.document.addDocumentListener(modifiedListener())
        subEditor.document.addDocumentListener(object : DocumentListener {
            private fun changed() {
                if (subLoading) return
                subList.selectedValue?.text = subEditor.text
                subList.repaint()
                markModified()
            }
            override fun insertUpdate(e: DocumentEvent) = changed()
            override fun removeUpdate(e: DocumentEvent) = changed()
            override fun changedUpdate(e: DocumentEvent) = Unit
        })
        subList.addListSelectionListener { if (!it.valueIsAdjusting) showSub() }
        listOf(inputs, outputs, variables).forEach { it.onChange = { markModified() }; it.onRefChanged = { row -> resolve(row); it.refresh() } }
        cursors.onChange = { markModified() }
        listOf(nameField, returnsField).forEach { it.document.addDocumentListener(modifiedListener()) }
        listOf(activeBox, beforeRadio, afterRadio, insertBox, updateBox, deleteBox, deterministic).forEach { it.addActionListener { markModified() } }
        dbEvent.addActionListener { markModified(); updateTriggerFields() }
        relationField.addActionListener { markModified() }
        position.addChangeListener { markModified() }
        lazyButton.addActionListener { switchMode(if (lazyButton.isSelected) EditMode.LAZY else EditMode.NORMAL) }

        host.objectsProvider()?.firstOrNull { it.kind == Kind.TABLES }?.names?.forEach { relationField.addItem(it) }
        relationField.selectedItem = newTable
        // домены, кодировки и описания таблиц нужны только ленивому режиму: в обычном они не читаются (на удалённой базе это лишние запросы до текста)
        load()
        if (mode == EditMode.LAZY) loadTypeData()
    }

    /** Открыта форма параметров запуска: горячие клавиши таба не работают. */
    private val paramsOpen get() = coveredParts != null

    private var coveredParts: List<Pair<java.awt.Component, Any?>>? = null

    /** Форма параметров запуска занимает весь таб (шапка и вкладки скрыты); другие табы окна остаются доступными. */
    private fun coverWithParams(panel: java.awt.Component) {
        if (coveredParts == null) {
            val bl = layout as BorderLayout
            coveredParts = components.map { it to bl.getConstraints(it) }
            removeAll()
        }
        add(panel, BorderLayout.CENTER)
        revalidate(); repaint()
    }

    private fun uncover() {
        val parts = coveredParts ?: return
        coveredParts = null
        removeAll()
        parts.forEach { (c, constraint) -> add(c, constraint) }
        revalidate(); repaint()
    }

    /**
     * Вкладки хранимого объекта с именем: слева зависимости, описание, права; справа (кроме триггера) запуск и три вкладки
     * данных запуска, которые недоступны, пока процедура не запускалась. Вызывается при открытии и после первой компиляции нового.
     */
    private fun buildSections() {
        if (objectName == null) {
            // у нового объекта одна вкладка; строка заголовков всё равно подгоняется под неё, иначе под вкладкой остаётся пустой зазор
            leftTabs.fitWidthToTabs()
            return
        }
        if (sections.isNotEmpty()) return
        fun left(section: Section) { sections += section; leftTabs.addTab(section.title, null, section, section.tooltip) }
        left(DependenciesSection(this))
        left(DescriptionSection(this))
        if (!isTrigger) {
            grantsSection = GrantsSection(this).also { left(it) }
            val run = RunSection().also { runSection = it }
            // у нового, ещё не созданного объекта запускать нечего: кнопки включаются, когда объект есть в базе
            updateRunButtons()
            run.onRunning = { running ->
                abortButton.isEnabled = running
                runBusy = running
                updateRunButtons()
            }
            run.onTx = { open ->
                commitButton.isEnabled = open
                rollbackButton.isEnabled = open
                txLabel.text = if (open) t("run.txOpen") else " "
            }
            listOf<java.awt.Component>(run.resultsPanel, run.graphPanel, run.detailsPanel).forEach { (it as? javax.swing.JComponent)?.let(TabGap::mark) }
            rightTabs.addTab(t("routine.tab.results"), null, run.resultsPanel, TabTips.text("results", HotkeyAction.TAB_RESULTS))
            rightTabs.addTab(t("routine.tab.perf"), null, run.graphPanel, TabTips.text("perf", HotkeyAction.TAB_ANALYSIS))
            rightTabs.addTab(t("routine.tab.details"), null, run.detailsPanel, TabTips.text("details", HotkeyAction.TAB_DETAILS))
            // план не зависит от запуска, поэтому вкладка доступна сразу
            PlanSection().also { planSection = it; sections += it; rightTabs.addTab(it.title, null, it, it.tooltip) }
            run.onParams = { open -> if (open) coverWithParams(run.paramsPanel) else uncover() }
            (0..2).forEach { rightTabs.setEnabledAt(it, false) }
            run.onRan = { hasResults, summary ->
                (0..2).forEach { rightTabs.setEnabledAt(it, true) }
                summaryPanel.clear()
                if (hasResults) selectTab(run.resultsPanel)
                else when (SettingsStore.current.afterNoResultMode) {
                    // запуск без результата (изменение данных): что менялось, видно в анализе, в подробностях или в панели «Итого»
                    AfterNoResult.ANALYSIS -> selectTab(run.graphPanel)
                    AfterNoResult.DETAILS -> selectTab(run.detailsPanel)
                    AfterNoResult.STAY -> summaryPanel.show(summary)
                }
            }
            // выбрана только вкладка из левой группы; заголовки каждой группы нужной ширины
            syncingTabs = true
            rightTabs.selectedIndex = -1
            leftTabs.selectedIndex = 0
            syncingTabs = false
            leftTabs.showSelected()
            rightTabs.fitWidthToTabs()
        } else {
            // у триггера справа только «План» (запуска нет): планы запросов тела строятся так же, как у процедуры
            PlanSection().also { planSection = it; sections += it; rightTabs.addTab(it.title, null, it, it.tooltip) }
            syncingTabs = true
            rightTabs.selectedIndex = -1
            leftTabs.selectedIndex = 0
            syncingTabs = false
            leftTabs.showSelected()
            rightTabs.fitWidthToTabs()
        }
        leftTabs.fitWidthToTabs()
    }

    /** Выбрана вкладка в группе [from]: в другой группе выбор снимается, у раздела подгружаются данные. */
    private fun onTabChosen(from: ProxyTabs, other: ProxyTabs) {
        if (syncingTabs || from.selectedIndex < 0) return
        syncingTabs = true
        try { other.selectedIndex = -1 } finally { syncingTabs = false }
        (from.selectedComponent as? Section)?.ensureLoaded()
        if (from.selectedComponent === runSection?.resultsPanel) runSection?.focusResults()
    }

    /** Выбрать вкладку в любой из двух групп. */
    private fun selectTab(component: java.awt.Component) {
        val inLeft = leftTabs.indexOfComponent(component) >= 0
        syncingTabs = true
        try {
            if (inLeft) { leftTabs.selectedComponent = component; rightTabs.selectedIndex = -1 } else { rightTabs.selectedComponent = component; leftTabs.selectedIndex = -1 }
        } finally { syncingTabs = false }
        (component as? Section)?.ensureLoaded()
        (if (inLeft) leftTabs else rightTabs).showSelected()
        if (component === runSection?.resultsPanel) runSection?.focusResults()
    }

    private fun selectedTab(): java.awt.Component? = leftTabs.selectedComponent ?: rightTabs.selectedComponent

    private fun modifiedListener() = object : DocumentListener {
        override fun insertUpdate(e: DocumentEvent) = markModified()
        override fun removeUpdate(e: DocumentEvent) = markModified()
        override fun changedUpdate(e: DocumentEvent) = Unit
    }

    private fun markModified() {
        if (loading) return
        if (!modified) { modified = true; updateTitle() }
    }

    private fun updateTitle() {
        // имя в шапке справа: в ленивом режиме поле правится (это часть формы), в обычном берётся из текста и только читается
        val lazy = mode == EditMode.LAZY
        nameTitle.editable = lazy
        nameTitle.setType(kind.single)
        nameTitle.modified = modified
        if (!lazy) {
            val shown = objectName ?: Templates.createdName(kind, listOf(normalEditor.text)) ?: t("routine.new")
            val was = loading
            loading = true
            try { nameField.text = shown } finally { loading = was }
            nameTitle.fit()
        }
        updateToolbar()
    }

    private var runBusy = false

    /** Кнопки запуска доступны, пока процедура не выполняется и в редакторе нет некомпилированных правок. */
    private fun updateRunButtons() {
        listOf(runButton, runFetchButton, runAllButton).forEach { it.isEnabled = !runBusy && !modified }
    }

    /** Доступность кнопок по состоянию: у нового объекта нет ни отладки, ни прав; закомментировать или раскомментировать по тексту. */
    private fun updateToolbar() {
        val named = objectName != null
        deleteButton.isEnabled = named
        // запуск и отладка берут процедуру из базы, а не текст редактора: пока есть несохранённые правки, они заблокированы
        debugButton.isEnabled = named && !modified
        updateRunButtons()
        grantButton.isEnabled = named
        val disabled = DisabledObjects.isDisabled(currentText())
        commentButton.isEnabled = !disabled
        uncommentButton.isEnabled = disabled
    }

    /**
     * Закомментировать ([disable]) или вернуть тело прямо в тексте редактора, без отдельного окна: дальше пользователь сам
     * проверяет текст и нажимает «Компилировать». Правка одним шагом отмены (в ленивом режиме текст заново раскладывается по полям).
     */
    private fun toggleBodyComment(disable: Boolean) {
        val text = currentText()
        val changed = try {
            if (disable) DisabledObjects.disableText(text) else DisabledObjects.enableText(text)
        } catch (e: IllegalArgumentException) {
            errorPanel.show(e.message.orEmpty())
            return
        }
        if (changed == null) {
            notices.warning(t(if (disable) "routine.alreadyCommented" else "routine.notCommented"), always = true)
            return
        }
        errorPanel.clear()
        if (mode == EditMode.LAZY) {
            loading = true
            try {
                if (!fillLazy(changed)) { errorPanel.show(t("routine.cannotLazy", RoutineParser.lastError)); return }
            } finally { loading = false }
        } else {
            normalEditor.beginAtomicEdit()
            try { normalEditor.replaceRange(changed, 0, normalEditor.document.length) } finally { normalEditor.endAtomicEdit() }
            normalEditor.caretPosition = 0
        }
        modified = true
        updateTitle()
        notices.success(t(if (disable) "routine.commented.done" else "routine.uncommented.done"), always = true)
    }

    override fun hasPendingChanges() = modified || runSection?.txOpen == true

    override fun hasUncommitted() = runSection?.txOpen == true

    /** «Коммит» в шапке доступен, пока открыта транзакция запусков (для автоматических проверок). */
    internal fun commitEnabled(): Boolean = commitButton.isEnabled

    // Cmd+K и Cmd+Shift+K действуют так же, как кнопки (когда у запуска открыта транзакция)
    override fun onCommit() { if (!paramsOpen && commitButton.isEnabled) runSection?.finishTx(true) }
    override fun onRollback() { if (!paramsOpen && rollbackButton.isEnabled) runSection?.finishTx(false) }

    /** Фиксирует или откатывает запуски (для автоматических проверок). */
    internal fun finishRuns(commit: Boolean) = runSection?.finishTx(commit)

    /** Результат замера последнего запуска (для автоматических проверок). */
    internal fun lastPerf(): PerfResult? = runSection?.lastPerf()

    /** Заголовок выбранной вкладки и доступность вкладок правой группы (для автоматических проверок). */
    internal fun selectedTabTitle(): String? = selectedTab()?.let { c ->
        leftTabs.indexOfComponent(c).takeIf { it >= 0 }?.let { leftTabs.getTitleAt(it) } ?: rightTabs.indexOfComponent(c).takeIf { it >= 0 }?.let { rightTabs.getTitleAt(it) }
    }
    internal fun rightTabsEnabled(): List<Boolean> = (0 until rightTabs.tabCount).map { rightTabs.isEnabledAt(it) }
    internal fun rightTabTitles(): List<String> = (0 until rightTabs.tabCount).map { rightTabs.getTitleAt(it) }
    internal fun leftTabTitles(): List<String> = (0 until leftTabs.tabCount).map { leftTabs.getTitleAt(it) }

    override fun dispose() {
        runSection?.releaseMonitor()
        super.dispose()
    }

    override fun onCompile() { if (!paramsOpen) compile() }

    override fun onRefresh() { if (!paramsOpen) reloadWithConfirm() }

    override fun onFormat() { if (!paramsOpen) formatCode() }

    /** Форматирует весь текст редактора (в ленивом режиме тело), одним шагом отмены; ошибка показывается панелью. */
    private fun formatCode() {
        val area = if (mode == EditMode.LAZY) bodyEditor else normalEditor
        val failure = EditorFormat.apply(area, EditorFormat.objectNames(host.objectsProvider), useSelection = false)
        if (failure != null) {
            notices.error(t("notice.error"), always = false)
            errorPanel.show(t("sql.format.failed", failure))
        } else {
            errorPanel.clear()
        }
    }

    private var planSection: Section? = null

    override fun onInnerTab(tab: InnerTab) {
        if (paramsOpen) return
        val component: java.awt.Component = when (tab) {
            InnerTab.TEXT -> editorCards
            InnerTab.RESULTS -> runSection?.resultsPanel
            InnerTab.ANALYSIS -> runSection?.graphPanel
            InnerTab.DETAILS -> runSection?.detailsPanel
            InnerTab.PLAN -> planSection
            InnerTab.DEPENDENCIES, InnerTab.DESCRIPTION, InnerTab.GRANTS -> sectionOf(tab)?.let { type -> sections.firstOrNull { type.isInstance(it) } }
            else -> null
        } ?: return
        val inRight = rightTabs.indexOfComponent(component)
        if (inRight >= 0 && !rightTabs.isEnabledAt(inRight)) return
        selectTab(component)
        if (component === editorCards && mode == EditMode.NORMAL) focusLater { normalEditor.requestFocusInWindow() }
        else focusInside(component)
    }

    override fun focusContent() {
        if (runSection?.restoreParamsFocus() == true) return
        val tab = selectedTab() ?: return
        if (tab === editorCards && mode == EditMode.NORMAL) focusLater { normalEditor.requestFocusInWindow() } else focusInside(tab)
    }

    /** По кругу через обе группы вкладок (сначала левая, потом правая), недоступные пропускаются. */
    override fun onCycleInnerTab(delta: Int) {
        if (paramsOpen) return
        val all = (0 until leftTabs.tabCount).map { leftTabs.getComponentAt(it) } +
            (0 until rightTabs.tabCount).filter { rightTabs.isEnabledAt(it) }.map { rightTabs.getComponentAt(it) }
        if (all.isEmpty()) return
        val current = all.indexOf(selectedTab())
        val next = if (current < 0) 0 else ((current + delta) % all.size + all.size) % all.size
        selectTab(all[next])
    }

    override fun onStop() { if (!paramsOpen) runSection?.cancelRun() }

    // три запуска, как в SQL-редакторе: F9 первая порция, Shift+F9 с дочитыванием порциями, Cmd+Shift+F9 всё одним куском
    override fun onRun() { if (!paramsOpen) runSection?.runFirst() }
    override fun onRunFetch() { if (!paramsOpen) runSection?.runFetch() }
    override fun onRunAll() { if (!paramsOpen) runSection?.runAll() }

    // ---------- загрузка ----------

    private fun load() {
        val name = objectName
        if (name == null) {
            val text = host.entry.ending.apply(Templates.routineTemplate(kind, newTable))
            applyText(text, resetModified = true)
            return
        }
        async({ m, _ ->
            val routine = when (kind) { Kind.PROCEDURES -> m.procedure(name); Kind.INTERNAL_FUNCTIONS -> m.function(name); else -> null }
            val text = when (kind) {
                Kind.PROCEDURES -> routine?.let { Ddl.routineHeader(RoutineKind.PROCEDURE, it.name, it.inputs, it.outputs, null) + "\n" + Ddl.sourceBody(it.source) }
                Kind.INTERNAL_FUNCTIONS -> routine?.let { Ddl.routineHeader(RoutineKind.FUNCTION, it.name, it.inputs, it.outputs, it.returns, deterministic = it.deterministic) + "\n" + Ddl.sourceBody(it.source) }
                else -> m.trigger(name)?.let { Ddl.triggerHeader(it) + "\n" + Ddl.sourceBody(it.source) }
            } ?: throw IllegalStateException(t("routine.notFound", name))
            val descriptions = (routine?.inputs.orEmpty() + routine?.outputs.orEmpty()).mapNotNull { p -> p.description?.takeIf { it.isNotBlank() }?.let { p.name to it } }.toMap()
            LoadedRoutine(text, descriptions)
        }) { r ->
            r.onSuccess {
                knownDescriptions = it.descriptions; appliedDescriptions = it.descriptions; applyText(it.text, resetModified = true)
                // ошибка компиляции относилась к правленому тексту, а он заменён версией с сервера: панель закрывается
                // (ошибка запуска или другая остаётся: сравнение по тексту, чтобы не закрыть чужое сообщение)
                if (compileErrorText != null && errorPanel.shown == compileErrorText) errorPanel.clear()
                compileErrorText = null
            }.onFailure { showError(it) }
        }
    }

    /** Текст панели ошибки, показанной после неудачной компиляции (null: показанная ошибка не от компиляции). */
    private var compileErrorText: String? = null

    private fun reloadWithConfirm() = ensureExists { reloadConfirmed() }

    override fun rescueText(): String? = currentText()

    private fun reloadConfirmed() {
        if (modified && JOptionPane.showConfirmDialog(window, t("routine.discard"), t("action.refresh"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
        load()
        reloadSections()
    }

    override fun reload() = load()

    /** Помещает текст в оба режима; ленивый разбор выполняется, только если выбран этот режим. */
    private fun applyText(text: String, resetModified: Boolean) {
        loading = true
        try {
            normalEditor.text = text
            normalEditor.discardAllEdits()
            normalEditor.caretPosition = 0
            if (mode == EditMode.LAZY) {
                if (!fillLazy(text)) {
                    mode = EditMode.NORMAL
                    lazyButton.isSelected = false
                    notices.warning(t("routine.cannotLazy", RoutineParser.lastError), always = true)
                }
            }
            showMode()
            if (resetModified) modified = false
            updateTitle()
        } finally {
            loading = false
        }
        textLoaded = true
        pendingGoTo?.let { (line, col) -> pendingGoTo = null; javax.swing.SwingUtilities.invokeLater { goTo(line, col) } }
    }

    private fun showMode() {
        cards.show(editorCards, if (mode == EditMode.LAZY) "lazy" else "normal")
        updateTitle()
    }

    private fun switchMode(target: EditMode) {
        if (target == mode) return
        if (target == EditMode.LAZY) {
            if (typeData == null) loadTypeData()
            stopEditing()
            val before = modified
            loading = true
            val ok = try { fillLazy(normalEditor.text) } finally { loading = false }
            if (!ok) {
                lazyButton.isSelected = false
                JOptionPane.showMessageDialog(window, t("routine.cannotLazy", RoutineParser.lastError), t("common.error"), JOptionPane.WARNING_MESSAGE)
                return
            }
            modified = before
        } else {
            stopEditing()
            val before = modified
            loading = true
            normalEditor.text = lazyToText()
            normalEditor.discardAllEdits()
            normalEditor.caretPosition = 0
            loading = false
            modified = before
        }
        mode = target
        showMode()
    }

    // ---------- ленивый режим ----------

    private fun buildLazyPanel(): JPanel {
        val triggerPanel = JPanel(GridLayout(0, 1, 0, 2)).apply {
            border = EmptyBorder(4, 8, 4, 8)
            add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { add(JLabel(t("trigger.table"))); add(relationField.apply { preferredSize = Dimension(220, preferredSize.height) }); add(activeBox) })
            add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
                add(beforeRadio); add(afterRadio); add(insertBox); add(updateBox); add(deleteBox)
                add(JLabel(t("trigger.dbEvent"))); add(dbEvent)
                add(JLabel(t("col.position"))); add(position)
            })
        }
        val pages = ArrayList<Pair<String, JPanel>>()
        if (!isTrigger) {
            pages += t("lazy.inputs") to paramPanel(inputs)
            if (!isFunction) pages += t("lazy.outputs") to paramPanel(outputs)
        }
        pages += t("lazy.variables") to paramPanel(variables)
        pages += t("lazy.cursors") to cursorPanel()
        pages += t("lazy.subroutines") to subroutinePanel()
        val subroutinesTitle = t("lazy.subroutines")
        // Переключатели разделов слева, имя справа в одной строке.
        val switches = JPanel(java.awt.GridLayout(1, 0, 0, 0))
        val group = javax.swing.ButtonGroup()
        pages.forEachIndexed { i, (title, panel) ->
            lazyPages.add(aligned(panel), title)
            val button = PillToggle(title, i == 0).apply { addActionListener { lazyCards.show(lazyPages, title) } }
            if (title == subroutinesTitle) subroutinesButton = button
            lazyButtons[title] = button
            group.add(button)
            switches.add(button)
        }
        // сверху только то, что есть у функции (тип результата) и триггера (таблица, события); переключатели разделов внизу, у разделителя с телом
        val top = JPanel(BorderLayout()).apply {
            if (isFunction) add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 4)).apply {
                add(JLabel(t("lazy.returns"))); add(returnsField); add(deterministic)
            }, BorderLayout.NORTH)
            if (isTrigger) add(triggerPanel, BorderLayout.CENTER)
        }
        val upper = JPanel(BorderLayout()).apply {
            if (top.componentCount > 0) add(top, BorderLayout.NORTH)
            add(lazyPages, BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply { border = EmptyBorder(4, 0, 1, 0); add(switches, BorderLayout.CENTER) }, BorderLayout.SOUTH)
        }
        val body = JPanel(BorderLayout()).apply {
            add(RTextScrollPane(bodyEditor).apply { toolTipText = t("lazy.body") }, BorderLayout.CENTER)
        }
        return JPanel(BorderLayout()).apply {
            add(JSplitPane(JSplitPane.VERTICAL_SPLIT, upper, body).apply { resizeWeight = 0.4; dividerLocation = 280; quietDivider() }, BorderLayout.CENTER)
        }
    }

    /** Ряд кнопок раздела (у него свой отступ 6) сдвигается влево: переключатели, кнопки, таблицы и редактор тела начинаются на одной линии. */
    private fun aligned(page: JPanel): JPanel {
        ((page.layout as? BorderLayout)?.getLayoutComponent(BorderLayout.NORTH) as? JPanel)?.border = EmptyBorder(0, -6, 0, 0)
        return page
    }

    /** Разделитель без точек и собственной рамки: граница только по рамкам соседних областей, двигать можно за промежуток между ними. */
    private fun JSplitPane.quietDivider() {
        putClientProperty(com.formdev.flatlaf.FlatClientProperties.STYLE, "style: plain")
        dividerSize = 3
        border = null
    }

    private fun subroutinePanel(): JPanel {
        fun uniqueName(prefix: String): String {
            val used = subs.elements().toList().map { SubRoutineSplit.name(it.text).uppercase() }.toSet()
            return generateSequence(1) { it + 1 }.map { prefix + it }.first { it !in used }
        }
        fun addSub(function: Boolean) {
            val text = if (function) "declare function ${uniqueName("F")}()\nreturns integer\nas\nbegin\n    return 0;\nend"
            else "declare procedure ${uniqueName("P")}()\nas\nbegin\nend"
            subs.addElement(SubItem(text))
            subList.selectedIndex = subs.size() - 1
            markModified()
            subEditor.requestFocusInWindow()
        }
        fun move(delta: Int) {
            val i = subList.selectedIndex
            val j = i + delta
            if (i < 0 || j < 0 || j >= subs.size()) return
            val item = subs.remove(i)
            subs.add(j, item)
            subList.selectedIndex = j
            markModified()
        }
        val buttons = Ui.buttons(
            Ui.hotButton(t("lazy.addFunction"), HotkeyAction.ITEM_ADD) { addSub(true) }.apply { icon = Icons.of(Kind.INTERNAL_FUNCTIONS); iconTextGap = 6 },
            JButton(t("lazy.addProcedure"), Icons.of(Kind.PROCEDURES)).apply { iconTextGap = 6; addActionListener { addSub(false) } },
            Ui.hotButton(t("action.delete"), HotkeyAction.ITEM_DELETE) {
                val i = subList.selectedIndex
                if (i >= 0) { subs.remove(i); if (!subs.isEmpty) subList.selectedIndex = minOf(i, subs.size() - 1) else showSub(); markModified() }
            },
            Ui.iconButton("up", t("menu.moveUp"), HotkeyAction.ITEM_UP) { move(-1) },
            Ui.iconButton("down", t("menu.moveDown"), HotkeyAction.ITEM_DOWN) { move(1) },
        )
        subList.selectionMode = javax.swing.ListSelectionModel.SINGLE_SELECTION
        subList.cellRenderer = object : javax.swing.DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: javax.swing.JList<*>?, value: Any?, index: Int, selected: Boolean, focus: Boolean): java.awt.Component {
                val c = super.getListCellRendererComponent(list, value, index, selected, focus) as JLabel
                val item = value as? SubItem
                if (item != null) {
                    c.icon = Icons.of(if (SubRoutineSplit.isFunction(item.text)) Kind.INTERNAL_FUNCTIONS else Kind.PROCEDURES)
                }
                return c
            }
        }
        val split = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, JScrollPane(subList), RTextScrollPane(subEditor)).apply { dividerLocation = 220; quietDivider() }
        return JPanel(BorderLayout()).apply { add(buttons, BorderLayout.NORTH); add(split, BorderLayout.CENTER) }
    }

    private fun showSub() {
        subLoading = true
        try {
            val item = subList.selectedValue
            subEditor.text = item?.text.orEmpty()
            subEditor.isEnabled = item != null
            subEditor.discardAllEdits()
            subEditor.caretPosition = 0
        } finally {
            subLoading = false
        }
    }

    private fun paramPanel(model: ParamRowModel): JPanel {
        val table = ZebraTable(model).apply { fillsViewportHeight = true }
        tableOfModel[model] = table
        val refEditor = RefPickerEditor({ row -> model.rows.getOrNull(row)?.typeOf = true }, refSource)
        val charsetBox = JComboBox<String>().apply { isEditable = true }
        val collateBox = JComboBox<String>().apply { isEditable = true }
        typeEditors += Triple(JComboBox<String>(), charsetBox, collateBox)
        table.columnModel.getColumn(1).cellEditor = DefaultCellEditor(JComboBox(ParamTypes.baseTypes.toTypedArray()))
        table.columnModel.getColumn(3).cellEditor = refEditor
        table.columnModel.getColumn(9).cellEditor = DefaultCellEditor(charsetBox)
        table.columnModel.getColumn(11).cellEditor = DefaultCellEditor(collateBox)
        fun add() {
            stopEditing()
            model.add(ParamRow())
            table.startEditing(model.rowCount - 1, 0)
        }
        table.hot = mapOf(
            HotkeyAction.ITEM_ADD to { add() },
            HotkeyAction.ITEM_DELETE to { stopEditing(); table.selectedRow.takeIf { it >= 0 }?.let { model.removeAt(it) } },
            HotkeyAction.ITEM_UP to { moveParamRow(table, model, -1) }, HotkeyAction.ITEM_DOWN to { moveParamRow(table, model, 1) },
        )
        table.menu = { row ->
            listOfNotNull(
                Ui.item(t("action.add"), HotkeyAction.ITEM_ADD) { add() },
                if (row >= 0) Ui.item(t("action.delete"), HotkeyAction.ITEM_DELETE) { stopEditing(); table.selectedRow.takeIf { it >= 0 }?.let { model.removeAt(it) } } else null,
                if (row >= 0) Ui.item(t("menu.moveUp"), HotkeyAction.ITEM_UP) { moveParamRow(table, model, -1) } else null,
                if (row >= 0) Ui.item(t("menu.moveDown"), HotkeyAction.ITEM_DOWN) { moveParamRow(table, model, 1) } else null,
            )
        }
        model.addTableModelListener { if (it.lastRow == Int.MAX_VALUE) Ui.fitColumns(table, maxWidth = 260, capToHeader = if (model.withDescription) setOf(12) else emptySet()) }
        paramTables += table
        val buttons = Ui.buttons(
            Ui.hotButton(t("action.add"), HotkeyAction.ITEM_ADD) { add() },
            Ui.hotButton(t("action.delete"), HotkeyAction.ITEM_DELETE) { stopEditing(); table.selectedRow.takeIf { it >= 0 }?.let { model.removeAt(it) } },
            Ui.iconButton("up", t("menu.moveUp"), HotkeyAction.ITEM_UP) { moveParamRow(table, model, -1) },
            Ui.iconButton("down", t("menu.moveDown"), HotkeyAction.ITEM_DOWN) { moveParamRow(table, model, 1) },
        )
        Ui.fitColumns(table, maxWidth = 260, capToHeader = if (model.withDescription) setOf(12) else emptySet())
        return JPanel(BorderLayout()).apply { add(buttons, BorderLayout.NORTH); add(JScrollPane(table), BorderLayout.CENTER) }
    }

    private fun moveParamRow(table: JTable, model: ParamRowModel, delta: Int) {
        stopEditing()
        val i = table.selectedRow.takeIf { it >= 0 } ?: return
        val j = model.move(i, delta)
        table.setRowSelectionInterval(j, j)
    }

    /** Домены, кодировки и сортировки для списков в таблицах; после загрузки подставляются типы доменов и столбцов. */
    /** Данные берутся из кэша базы ([Db.typeData]), если он есть; иначе читаются и кладутся в кэш. [then] вызывается после загрузки. */
    private fun loadTypeData(then: () -> Unit = {}) {
        val db = host.dbProvider()
        async({ m, _ -> (db?.typeData ?: FieldDialogData(m.allDomains(), m.charsetNames(), m.collationsByCharset(), m.serverVersion)) to (db?.tableDescriptions ?: m.relationDescriptions()) }) { r ->
            r.onSuccess { (data, tableDescs) ->
                typeData = data
                db?.typeData = data
                db?.tableDescriptions = tableDescs
                tableDescriptions = tableDescs
                for ((_, charsetBox, collateBox) in typeEditors) {
                    charsetBox.model = javax.swing.DefaultComboBoxModel((listOf("") + data.charsets).toTypedArray())
                    collateBox.model = javax.swing.DefaultComboBoxModel((listOf("") + data.collations.values.flatten().sorted()).toTypedArray())
                }
                resolveAll()
                then()
            }
        }
    }

    private fun resolveAll() {
        listOf(inputs, outputs, variables).forEach { m -> m.rows.forEach { resolve(it) }; m.refresh() }
    }

    private fun unquote(name: String) = if (name.length > 1 && name.startsWith("\"") && name.endsWith("\"")) name.substring(1, name.length - 1) else name.uppercase()

    /** Подставляет в строку (для показа) тип домена или столбца, на который она ссылается. */
    private fun resolve(row: ParamRow) {
        val ref = row.ref.trim()
        if (ref.isEmpty()) return
        if (ref.contains('.') && row.typeOf) {
            val table = unquote(ref.substringBefore('.'))
            val column = unquote(ref.substringAfter('.'))
            val columns = columnCache[table]
            if (columns == null) { loadColumns(table); return }
            columns.firstOrNull { it.name == column }?.let { ParamTypes.applyResolved(row, it.baseType, it.length, it.precision, it.scale, it.subType, it.charset) }
        } else {
            typeData?.domains?.firstOrNull { it.name == unquote(ref) }?.let { ParamTypes.applyResolved(row, it.baseType, it.length, it.precision, it.scale, it.subType, it.charset) }
        }
    }

    private fun loadColumns(table: String) {
        if (columnCache.containsKey(table)) return
        columnCache[table] = emptyList()
        async({ m, _ -> m.columns(table) }) { r ->
            r.onSuccess { columnCache[table] = it; resolveAll() }.onFailure { columnCache.remove(table) }
        }
    }

    private fun moveRow(table: JTable, model: RowsModel, delta: Int) {
        stopEditing()
        val i = table.selectedRow.takeIf { it >= 0 } ?: return
        val j = model.move(i, delta)
        table.setRowSelectionInterval(j, j)
    }

    private fun cursorPanel(): JPanel {
        val table = ZebraTable(cursors).apply { rowHeight = 22; fillsViewportHeight = true; columnModel.getColumn(0).maxWidth = 220 }
        paramTables += table
        fun editQuery(row: Int) {
            val area = sqlEditor(host).apply { rows = 12; columns = 60; text = cursors.rows[row][1] as? String ?: "" }
            if (Forms.confirm(window, t("lazy.query"), RTextScrollPane(area))) cursors.setValueAt(area.text.trim(), row, 1)
        }
        table.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                if (e.clickCount == 2) { val r = table.rowAtPoint(e.point); if (r >= 0 && table.columnAtPoint(e.point) == 1) editQuery(r) }
            }
        })
        val buttons = Ui.buttons(
            Ui.hotButton(t("action.add"), HotkeyAction.ITEM_ADD) { stopEditing(); cursors.add(cursors.newRow("C1", "select ...")); val r = cursors.rowCount - 1; table.setRowSelectionInterval(r, r); editQuery(r) },
            Ui.hotButton(t("action.edit"), HotkeyAction.ITEM_EDIT) { table.selectedRow.takeIf { it >= 0 }?.let { editQuery(it) } },
            Ui.hotButton(t("action.delete"), HotkeyAction.ITEM_DELETE) { stopEditing(); table.selectedRow.takeIf { it >= 0 }?.let { cursors.removeAt(it) } },
            Ui.iconButton("up", t("menu.moveUp"), HotkeyAction.ITEM_UP) { moveRow(table, cursors, -1) },
            Ui.iconButton("down", t("menu.moveDown"), HotkeyAction.ITEM_DOWN) { moveRow(table, cursors, 1) },
        )
        return JPanel(BorderLayout()).apply { add(buttons, BorderLayout.NORTH); add(JScrollPane(table), BorderLayout.CENTER) }
    }

    private fun stopEditing() = paramTables.forEach { if (it.isEditing) it.cellEditor.stopCellEditing() }

    private fun updateTriggerFields() {
        val database = (dbEvent.selectedItem as? String).orEmpty().isNotEmpty()
        relationField.isEnabled = !database
        beforeRadio.isEnabled = !database; afterRadio.isEnabled = !database
        insertBox.isEnabled = !database; updateBox.isEnabled = !database; deleteBox.isEnabled = !database
    }

    private fun fillLazy(text: String): Boolean {
        val p = RoutineParser.parse(text) ?: return false
        if (p.kind != kind) {
            RoutineParser.lastError = t("routine.wrongKind")
            return false
        }
        nameField.text = p.name
        inputs.set(p.inputs.map { paramRow(it.name, it.typeText, it.notNull, it.defaultSource, "") })
        outputs.set(p.outputs.map { paramRow(it.name, it.typeText, it.notNull, it.defaultSource, "") })
        variables.set(p.declarations.filter { !it.cursor }.map { d ->
            val notNull = Regex("\\s+NOT\\s+NULL\\s*$", RegexOption.IGNORE_CASE).containsMatchIn(d.type)
            paramRow(d.name, d.type.replace(Regex("\\s+NOT\\s+NULL\\s*$", RegexOption.IGNORE_CASE), ""), notNull, d.default, d.comment)
        })
        resolveAll()
        (inputs.rows + outputs.rows).forEach { it.description = knownDescriptions[unquote(it.name)].orEmpty() }
        cursors.set(p.declarations.filter { it.cursor }.map { cursors.newRow(it.name, it.type, it.comment, it.cursorMode) })
        returnsField.text = p.returns ?: ""
        deterministic.isSelected = p.headerExtra.isNotEmpty()
        val split = SubRoutineSplit.split(p.body)
        subs.clear()
        split.subs.forEach { subs.addElement(SubItem(it)) }
        if (!subs.isEmpty) subList.selectedIndex = 0 else showSub()
        bodyEditor.text = split.main
        bodyEditor.discardAllEdits()
        bodyEditor.caretPosition = 0
        p.trigger?.let { h ->
            relationField.selectedItem = h.relation ?: ""
            activeBox.isSelected = h.active
            afterRadio.isSelected = h.after
            beforeRadio.isSelected = !h.after
            insertBox.isSelected = "INSERT" in h.events
            updateBox.isSelected = "UPDATE" in h.events
            deleteBox.isSelected = "DELETE" in h.events
            dbEvent.selectedItem = h.databaseEvent ?: ""
            position.value = h.position
        }
        updateTriggerFields()
        return true
    }

    /** Параметры и переменные редактируемого объекта для подсказок после `:` (имя и подпись). */
    private fun routineVariables(): List<Pair<String, String>> {
        fun label(key: String, type: String) = t(key) + " : " + type
        if (mode == EditMode.LAZY) {
            fun rows(model: ParamRowModel, key: String) = model.rows.filter { it.name.isNotBlank() }.map { it.name.trim() to label(key, ParamTypes.build(it)) }
            return rows(inputs, "completion.input") + rows(outputs, "completion.output") + rows(variables, "completion.variable")
        }
        val saved = RoutineParser.lastError
        val p = try { RoutineParser.parse(normalEditor.text) } finally { RoutineParser.lastError = saved } ?: return emptyList()
        val scope = localScope()?.vars
        if (scope != null) return scope.map { it.first to label("completion.variable", it.second) }
        return p.inputs.map { it.name to label("completion.input", it.typeText) } +
            p.outputs.map { it.name to label("completion.output", it.typeText) } +
            p.declarations.filter { !it.cursor }.map { it.name to label("completion.variable", it.type) }
    }

    private companion object { const val STUB_MAIN = "\nbegin end" }

    /**
     * Область видимости в позиции курсора обычного редактора: внутри локальной подпрограммы видны её параметры и переменные
     * (переменные родителя нет), а также подпрограммы, объявленные раньше, и она сама. Вне подпрограмм null для переменных.
     */
    private fun localScope(): LocalScopes.Scope? {
        val text = normalEditor.text
        val saved = RoutineParser.lastError
        val split = try { RoutineParser.splitHeader(text) } finally { RoutineParser.lastError = saved } ?: return null
        return LocalScopes.at(split.second, normalEditor.caretPosition - split.first.length)
    }

    /** Подсказки в редакторе выбранной подпрограммы (вкладка «Подпрограммы»): её параметры и переменные. */
    private fun subVariables(): List<Pair<String, String>> =
        LocalScopes.at(subEditor.text + STUB_MAIN, subEditor.caretPosition)?.vars.orEmpty().map { it.first to t("completion.variable") + " : " + it.second }

    /** Подпрограммы, видимые из выбранной: объявленные выше в списке и она сама и вложенные. */
    private fun subLocals(): List<Pair<String, String>> {
        val own = LocalScopes.at(subEditor.text + STUB_MAIN, subEditor.caretPosition)?.routines.orEmpty()
        val upTo = subList.selectedIndex.coerceAtLeast(-1)
        return subListSignatures((0 until upTo).toList()) + own
    }

    private fun subListSignatures(indexes: List<Int>): List<Pair<String, String>> = indexes.mapNotNull { i ->
        val text = subs.getElementAt(i).text
        val d = try { avianfire.debug.PsqlParser.parse(text + STUB_MAIN).decls.firstOrNull() as? avianfire.debug.SubRoutineDecl } catch (_: Exception) { null }
        d?.let { it.name to LocalScopes.signature(it) }
    }

    private fun routineLocals(): List<Pair<String, String>> =
        if (mode == EditMode.LAZY) subListSignatures((0 until subs.size()).toList()) else localScope()?.routines.orEmpty()

    private fun paramRow(name: String, typeText: String, notNull: Boolean, defaultSource: String?, comment: String) =
        ParamRow(name = name, notNull = notNull, default = ParamTypes.displayDefault(defaultSource), comment = comment).also { ParamTypes.parse(typeText, it) }

    private fun rowParams(model: ParamRowModel): List<ParamInfo> = model.rows.filter { it.name.isNotBlank() }.map {
        ParamInfo(it.name.trim(), ParamTypes.build(it), it.notNull, RoutineParser.normalizeDefault(it.default), null, rawName = true)
    }

    /** Забирает правки описаний из таблиц параметров. */
    private fun syncDescriptions() {
        val m = HashMap(knownDescriptions)
        (inputs.rows + outputs.rows).filter { it.name.isNotBlank() }.forEach { if (it.description.isBlank()) m.remove(unquote(it.name)) else m[unquote(it.name)] = it.description }
        knownDescriptions = m
    }

    private fun lazyToText(): String {
        stopEditing()
        syncDescriptions()
        val declarations = ArrayList<Declaration>()
        variables.rows.forEach {
            if (it.name.isNotBlank()) {
                declarations += Declaration(false, it.name.trim(), ParamTypes.build(it) + if (it.notNull) " NOT NULL" else "", RoutineParser.normalizeDefault(it.default), it.comment)
            }
        }
        cursors.rows.forEach {
            val n = (it[0] as? String).orEmpty().trim()
            if (n.isNotEmpty()) declarations += Declaration(true, n, (it[1] as? String).orEmpty().trim(), null, (it[2] as? String).orEmpty(), (it[3] as? String).orEmpty())
        }
        val trigger = if (isTrigger) {
            val database = (dbEvent.selectedItem as? String).orEmpty()
            TriggerHeader(
                relationText(), activeBox.isSelected, afterRadio.isSelected,
                listOfNotNull("INSERT".takeIf { insertBox.isSelected }, "UPDATE".takeIf { updateBox.isSelected }, "DELETE".takeIf { deleteBox.isSelected }),
                database.ifEmpty { null }, position.value as Int,
            )
        } else null
        return RoutineParser.build(
            kind, nameField.text.trim(), rowParams(inputs), rowParams(outputs), returnsField.text.trim().ifEmpty { null },
            if (deterministic.isSelected) "DETERMINISTIC" else "", trigger, declarations, SubRoutineSplit.join(subs.elements().toList().map { it.text }, bodyEditor.text),
        )
    }

    /** Таблица триггера для `new.`/`old.`: в ленивом режиме из поля, в обычном из заголовка `FOR таблица` в тексте. */
    private fun triggerTableName(): String? {
        if (!isTrigger) return null
        if (mode == EditMode.LAZY) return (relationField.selectedItem as? String)?.trim()?.ifEmpty { null }
        return triggerFor.find(normalEditor.text)?.groupValues?.get(1)
    }

    /** Имя таблицы из списка берётся точно и при необходимости в кавычках; набранное руками остаётся как введено. */
    private fun relationText(): String? {
        val typed = (relationField.selectedItem as? String)?.trim()?.ifEmpty { null } ?: return null
        val known = host.objectsProvider()?.firstOrNull { it.kind == Kind.TABLES }?.names
        return if (known != null && typed in known) quoteIdentifier(typed) else typed
    }

    private fun currentText(): String = if (mode == EditMode.LAZY) lazyToText() else normalEditor.text

    // ---------- компиляция ----------

    private fun compile(verified: Boolean = false) {
        if (!checkWritable()) return
        stopEditing()
        // CREATE OR ALTER молча создал бы заново объект, удалённый другим пользователем: сначала проверка
        if (!verified && objectName != null) return ensureExists { compile(true) }
        val text = host.entry.ending.apply(currentText())
        if (text.isBlank()) return
        val current = objectName
        val newName = Templates.createdName(kind, listOf(text))
        if (current != null && newName != null && !newName.equals(current, true) &&
            JOptionPane.showConfirmDialog(window, t("routine.renamed", newName, current), t("action.compile"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION
        ) return
        // описания параметров: только для параметров, которые остались в тексте
        val parsed = RoutineParser.parse(text)
        val rawNames = parsed?.let { p -> (p.inputs + p.outputs).associate { unquote(it.name) to it.name } }
        val pending = knownDescriptions.filter { rawNames == null || it.key in rawNames }.map { (key, desc) -> (rawNames?.get(key) ?: quoteIdentifier(key)) to desc }
        val clears = appliedDescriptions.keys.filter { (rawNames == null || it in rawNames) && knownDescriptions[it].isNullOrBlank() }.map { rawNames?.get(it) ?: quoteIdentifier(it) }
        val routineName = newName ?: objectName
        userAsync(TxKind.SCRIPT, { _, c ->
            c.createStatement().use { it.execute(text) }
            val comments = ArrayList<String>()
            if (routineName != null && !isTrigger) {
                for ((param, desc) in pending) {
                    val sql = host.entry.ending.apply("COMMENT ON PARAMETER ${quoteIdentifier(routineName)}.$param IS '${Ddl.comment(desc)}'")
                    if (runCatching { c.createStatement().use { it.execute(sql) } }.isSuccess) comments += sql
                }
                for (param in clears) {
                    val sql = "COMMENT ON PARAMETER ${quoteIdentifier(routineName)}.$param IS NULL"
                    if (runCatching { c.createStatement().use { it.execute(sql) } }.isSuccess) comments += sql
                }
            }
            comments
        }) { r ->
            r.onSuccess { comments ->
                notices.success(t("notice.compiled"), always = true)
                knownDescriptions = knownDescriptions.filter { rawNames == null || it.key in rawNames }
                appliedDescriptions = knownDescriptions
                host.ddlExecuted(listOf(text) + comments)
                host.objectsChanged()
                val created = if (objectName == null) Templates.createdName(kind, listOf(text)) else null
                if (created != null) {
                    objectName = created
                    onNamed?.invoke(created)
                }
                loading = true
                modified = false
                loading = false
                updateTitle()
                buildSections()
                reloadSections()
            }.onFailure {
                jumpToError(errorMessage(it))
                showError(it)
                compileErrorText = errorPanel.shown.takeIf { shown -> shown.isNotEmpty() }
            }
        }
    }

    /** Место, куда поставить курсор, когда текст загрузится (ошибка выполнения из панели ошибки другой вкладки). */
    private var pendingGoTo: Pair<Int, Int>? = null
    private var textLoaded = false

    /** Ставит курсор на строку и колонку ошибки (от начала оператора `CREATE`); если текст ещё грузится, после загрузки. */
    fun goTo(line: Int, col: Int) {
        if (!textLoaded) { pendingGoTo = line to col; return }
        selectTab(editorCards)
        jumpTo(line, col)
    }

    /** Переносит курсор к месту ошибки компиляции; координаты Firebird считаются от начала текста оператора. */
    private fun jumpToError(message: String) {
        val m = errorPosition.find(message) ?: return
        val line = m.groupValues[1].toInt(); val col = m.groupValues[2].toInt()
        jumpTo(line, col)
        // после показа ошибки (show не трогает goTo) кнопка в шапке возвращает курсор на это место, даже если текст успели пролистать
        errorPanel.goTo = { selectTab(editorCards); jumpTo(line, col) }
    }

    private fun jumpTo(line: Int, col: Int) {
        try {
            if (mode == EditMode.NORMAL) {
                focusAt(normalEditor, line, col)
            } else {
                val full = lazyToText()
                val bodyStart = full.length - bodyEditor.text.length
                val linesBefore = full.substring(0, bodyStart.coerceAtLeast(0)).count { it == '\n' }
                if (line > linesBefore) focusAt(bodyEditor, line - linesBefore, col)
            }
        } catch (_: BadLocationException) {
        }
    }

    private fun focusAt(editor: RSyntaxTextArea, line: Int, col: Int) {
        val l = (line - 1).coerceIn(0, editor.lineCount - 1)
        val start = editor.getLineStartOffset(l)
        editor.caretPosition = (start + col - 1).coerceIn(start, editor.getLineEndOffset(l))
        editor.requestFocusInWindow()
        // строка ближе к верху окна редактора (три строки контекста выше), а не у нижнего края; после раскладки, когда размер окна известен
        javax.swing.SwingUtilities.invokeLater {
            val viewport = javax.swing.SwingUtilities.getAncestorOfClass(javax.swing.JViewport::class.java, editor) as? javax.swing.JViewport ?: return@invokeLater
            val rect = runCatching { editor.modelToView2D(start) }.getOrNull()?.bounds ?: return@invokeLater
            val top = (rect.y - 3 * rect.height).coerceIn(0, (editor.height - viewport.height).coerceAtLeast(0))
            viewport.viewPosition = java.awt.Point(0, top)
        }
    }

    // ---------- TableContext ----------

    override fun <T> run(work: (Metadata, Connection) -> T, done: (Result<T>) -> Unit) = async(work, done)

    override val errors: ErrorPanel get() = errorPanel

    override fun apply(title: String, script: String, then: () -> Unit) = applyScript(title, script, then)

    override fun execute(script: String, then: () -> Unit) = executeStatements(ScriptParser.parse(script).map { it.text }, then)

    override fun fail(e: Throwable) = showError(e)

    override fun canWrite() = checkWritable()

    override fun reloadAll() = reloadSections()

    override fun runStatement(sql: String, then: () -> Unit) = executeStatements(listOf(sql), then)

    // ---------- запуск ----------

    /** Вкладка «Запуск»: ввод параметров, выполнение процедуры или функции, результат в таблице. */
    /**
     * Вкладка «План»: планы запросов из тела процедуры или функции (сервер отдаёт для вызова только «Procedure Scan», поэтому
     * каждый запрос тела готовится отдельно, без выполнения). Слева список запросов с числом полных сканирований, справа выбранный
     * запрос и его план. Строится по версии, сохранённой в базе; двойной щелчок ведёт к запросу в тексте.
     */
    private val PLAN_COLUMNS = listOf(
        GridColumn(t("plan.col.line.short"), java.sql.Types.INTEGER, 0, false, "INTEGER"),
        GridColumn(t("plan.col.kind"), java.sql.Types.VARCHAR, 0, false, "VARCHAR"),
        GridColumn(t("plan.col.scans.short"), java.sql.Types.INTEGER, 0, false, "INTEGER"),
        GridColumn(t("plans.col.warn.short"), java.sql.Types.INTEGER, 0, false, "INTEGER"),
        GridColumn(t("plans.col.note.short"), java.sql.Types.INTEGER, 0, false, "INTEGER"),
        GridColumn(t("plans.col.error.short"), java.sql.Types.INTEGER, 0, false, "INTEGER"),
    )

    private inner class PlanSection : Section(t("routine.tab.plan"), "routine.plan", HotkeyAction.TAB_PLAN) {
        /** Список запросов на общей таблице данных (фильтр, сортировка, выгрузка); строка итогов открыта сразу. */
        private val grid = DataGrid().apply {
            exportName = "plan-statements"
            toolbarVisible = false
            // у узкого столбца в заголовке короткое «Скан.» или буква, а что это такое, объясняет подсказка
            headerTip = { column -> when (column) { 0 -> t("plan.col.line"); 2 -> t("plan.col.scans.tip"); 3 -> t("plans.col.warn"); 4 -> t("plans.col.note"); 5 -> t("plans.col.error"); else -> null } }
            cellTip = { _, column -> if (reviews != null && column in 3..5) t("plan.review.cell.tip") else null }
        }
        private val table: javax.swing.JTable get() = grid.table

        /** Строки списка в таблицу (выбор и сортировка сохраняются); цвета чисел и итоги ставятся заново после каждой замены модели. */
        private fun setRows(rows: List<List<Any?>>) {
            // до проверки плана только №, Оператор и С и без итогов; П, З, О и итоги появляются после «Проверить»
            val checked = reviews != null
            val columnsShown = if (checked) PLAN_COLUMNS else PLAN_COLUMNS.take(3)
            grid.setModel(GridModel(columnsShown, ArrayList(rows.map { (if (checked) it else it.take(3)).toTypedArray() })), keepView = true)
            val columns = table.columnModel
            for (i in 0 until columns.columnCount) {
                val column = columns.getColumn(i)
                val color = when (column.modelIndex) { 3 -> Icons.noteColor(true); 4 -> Icons.noteColor(false); 5 -> Icons.errorColor(); else -> continue }
                column.cellRenderer = object : javax.swing.table.DefaultTableCellRenderer() {
                    init { horizontalAlignment = RIGHT }
                    override fun getTableCellRendererComponent(t: javax.swing.JTable, value: Any?, sel: Boolean, focus: Boolean, row: Int, col: Int): java.awt.Component {
                        super.getTableCellRendererComponent(t, value, sel, focus, row, col)
                        foreground = if (!sel && (value as? Number)?.toInt()?.let { it > 0 } == true) color else t.foreground
                        return this
                    }
                }
            }
            if (checked) grid.showFooter(mapOf(1 to Aggregate.COUNT, 2 to Aggregate.SUM, 3 to Aggregate.SUM, 4 to Aggregate.SUM, 5 to Aggregate.SUM))
            else grid.footer.isVisible = false
            grid.setInfo("")
        }

        /** Строка данных (номер запроса в [plans]) для строки вида [viewRow]. */
        private fun dataRow(viewRow: Int): Int = grid.dataRowAt(viewRow) ?: -1
        private val sqlArea = avianfire.debug.planSqlEditor(EditorContext.of(host))
        private val planPanel = PlanPanel().apply { db = { host.dbProvider() } }
        private val note = JLabel(" ").apply { border = javax.swing.BorderFactory.createEmptyBorder(4, 8, 4, 8) }
        private var plans: List<avianfire.debug.StatementPlan> = emptyList()
        private var lineOffset = 0
        /** Проверка планов («Проверить план»): по запросу списка `plans`; `null`: не строилась или запрос не подготовлен. */
        private var reviews: List<avianfire.debug.PlanReview?>? = null
        /** Мышь над одним из чисел проверки (П, З, О) при готовой проверке: щелчок открывает окошко запроса. */
        private fun onReviewCell(e: java.awt.event.MouseEvent): Boolean {
            if (reviews == null) return false
            val row = table.rowAtPoint(e.point)
            return row >= 0 && table.columnAtPoint(e.point) >= 0 && table.convertColumnIndexToModel(table.columnAtPoint(e.point)) in 3..5
        }

        /** Строка списка: у проверенного запроса ещё предупреждения, справочные замечания и признак ошибки оценки (1), иначе пусто. */
        private fun rowOf(i: Int, p: avianfire.debug.StatementPlan): List<Any?> {
            val list = reviews ?: return listOf(p.line + lineOffset, p.kind, fullScans(p), null, null, null)
            val r = list.getOrNull(i)
            return listOf(p.line + lineOffset, p.kind, fullScans(p), r?.warnings ?: 0, r?.infos ?: 0, if (r.let { x -> x == null || x.estimateErrors > 0 }) 1 else 0)
        }
        /** Итог проверки плана у кнопки «Проверить»: число запросов обычным цветом, предупреждения и справочные замечания цветом их значков (оранжевый и синий), если их больше нуля. */
        private val reviewNote = JLabel(" ")
        private val reviewButton = Ui.button(t("plan.review")) { review() }.apply { icon = Icons.action("search"); iconTextGap = 6; toolTipText = t("plan.review.tip"); isEnabled = false }

        init {
            // «Обновить» и сообщение слева, «Проверить» у правого края: под вкладкой «План» (проверка относится к плану)
            val bar = JPanel(BorderLayout()).apply {
                add(Ui.buttons(Ui.hotButton(t("action.refresh"), HotkeyAction.REFRESH) { reload() }, note), BorderLayout.CENTER)
                add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 8, 4)).apply { add(reviewNote); add(reviewButton) }, BorderLayout.EAST)
            }
            // текст запроса и дерево плана делят высоту поровну (границу можно двигать)
            val right = javax.swing.JSplitPane(javax.swing.JSplitPane.VERTICAL_SPLIT, org.fife.ui.rtextarea.RTextScrollPane(sqlArea), planPanel).apply { resizeWeight = 0.5; dividerLocation = 260 }
            add(bar, BorderLayout.NORTH)
            add(javax.swing.JSplitPane(javax.swing.JSplitPane.HORIZONTAL_SPLIT, grid, right).apply { dividerLocation = 330; resizeWeight = 0.0 }, BorderLayout.CENTER)
            table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showSelected() }
            table.addMouseListener(object : java.awt.event.MouseAdapter() {
                override fun mouseClicked(e: java.awt.event.MouseEvent) {
                    if (e.clickCount == 1 && onReviewCell(e)) { showReview(dataRow(table.rowAtPoint(e.point))); return }
                    if (e.clickCount == 2) goToStatement()
                }
            })
            table.addMouseMotionListener(object : java.awt.event.MouseMotionAdapter() {
                override fun mouseMoved(e: java.awt.event.MouseEvent) {
                    table.cursor = if (onReviewCell(e)) java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR) else java.awt.Cursor.getDefaultCursor()
                }
            })
        }

        private fun selectedPlan(): avianfire.debug.StatementPlan? =
            table.selectedRow.takeIf { it >= 0 }?.let { plans.getOrNull(dataRow(it)) }

        private fun showSelected() {
            val p = selectedPlan()
            sqlArea.text = p?.sql.orEmpty()
            sqlArea.caretPosition = 0
            sqlArea.discardAllEdits()
            if (p == null) { planPanel.show(null, null); return }
            if (p.error != null) {
                planPanel.show(t("plan.error", p.error), null)
            } else {
                planPanel.show(p.classic, p.explained, p.sql)
            }
        }

        /** На Firebird 2.5 расширенного плана нет, проверка работает только на 3.0 и новее. */
        private fun reviewAvailable(list: List<avianfire.debug.StatementPlan>): Boolean {
            val modern = host.dbProvider()?.version?.let { it != FbVersion.V2_5 } ?: false
            reviewButton.toolTipText = if (modern) t("plan.review.tip") else t("plan.review.legacy")
            return modern && list.any { it.explained != null }
        }

        /**
         * «Проверить план»: по статистике индексов ищет места, которые могут тормозить (широкий индекс в цикле, полное чтение, часть полей индекса).
         * Только Firebird 3+ (нужен расширенный план); запросы к `RDB$INDICES` идут на общем соединении.
         */
        /** Показывает короткое сообщение обычным цветом (ход проверки, ошибка, пусто). */
        private fun setReviewNote(text: String) {
            reviewNote.foreground = javax.swing.UIManager.getColor("Label.foreground")
            reviewNote.text = text
        }

        /**
         * Итог проверки: только «Проверено запросов: N» самым важным цветом: красный, если у части запросов ошибка оценки (нет плана или не оценён размер таблицы); иначе оранжевый,
         * если есть предупреждения; иначе синий, если есть справочные замечания; иначе зелёный. Числа по видам в списке запросов (П, З, О).
         */
        private fun showReviewResult(queries: Int, errors: Int, warnings: Int, notes: Int) {
            reviewNote.foreground = when {
                errors > 0 -> Icons.errorColor()
                warnings > 0 -> Icons.noteColor(true)
                notes > 0 -> Icons.noteColor(false)
                else -> Icons.okColor()
            }
            reviewNote.text = t("plan.review.done", queries)
        }

        private fun review() {
            val list = plans
            reviewButton.isEnabled = false
            setReviewNote(t("plan.review.running"))
            async({ _, c ->
                val stats = avianfire.debug.DbPlanStats(c)
                list.map { p -> p.explained?.takeIf { p.error == null }?.let { avianfire.debug.PlanReviewer.review(it, stats, p.sql) } }
            }) { r ->
                reviewButton.isEnabled = true
                r.onSuccess { result ->
                    if (plans !== list) return@onSuccess
                    reviews = result
                    val selectedModel = table.selectedRow.takeIf { it >= 0 }?.let { dataRow(it) }
                    setRows(list.mapIndexed { i, p -> rowOf(i, p) })
                    selectedModel?.let { m -> (0 until table.rowCount).firstOrNull { dataRow(it) == m }?.let { v -> table.setRowSelectionInterval(v, v) } }
                    showReviewResult(result.size, result.count { it == null || it.estimateErrors > 0 }, result.count { (it?.warnings ?: 0) > 0 }, result.count { (it?.infos ?: 0) > 0 })
                    showSelected()
                }.onFailure { setReviewNote(t("plan.review.failed", errorMessage(it).lineSequence().first())) }
            }
        }

        /** Модальное окошко с замечаниями проверки плана запроса [index] (Esc закрывает); правило окон проекта: владелец через `Ui.modalOwner`, центрирование явное. */
        private fun showReview(index: Int) {
            val list = reviews ?: return
            val p = plans.getOrNull(index) ?: return
            avianfire.debug.showPlanReviewDialog(javax.swing.SwingUtilities.getWindowAncestor(this), t("plan.review.dialog", p.line + lineOffset), list.getOrNull(index), p.sql, p.error, EditorContext.of(host))
        }

        private fun fullScans(p: avianfire.debug.StatementPlan): Int {
            fun count(n: PlanNode): Int = (if (n.fullScan) 1 else 0) + n.children.sumOf { count(it) }
            return PlanParser.parse(p.explained.orEmpty()).sumOf { count(it) }
        }

        /** Переходит к запросу в тексте процедуры (вкладка «Редактор», курсор на строке запроса). */
        private fun goToStatement() {
            val p = selectedPlan() ?: return
            selectTab(editorCards)
            if (mode != EditMode.NORMAL) return
            val line = (p.line + lineOffset - 1).coerceIn(0, (normalEditor.lineCount - 1).coerceAtLeast(0))
            runCatching { normalEditor.caretPosition = normalEditor.getLineStartOffset(line) }
            normalEditor.requestFocusInWindow()
        }

        override fun load() {
            val name = objectName ?: return
            note.text = t("sql.running")
            val engine = host.dbProvider()?.engine ?: return
            val editorText = currentText()
            async({ m, c ->
                val (def, source) = if (isTrigger) {
                    val info = m.trigger(name) ?: throw IllegalStateException(name)
                    val table = info.relation?.trim()
                    if (table == null || info.isDdl || info.isDatabase) throw IllegalStateException(t("plan.trigger.unsupported"))
                    avianfire.debug.ProcDef.fromTrigger(info, m.columns(table)) to info.source
                } else {
                    val info = (if (isFunction) m.function(name) else m.procedure(name)) ?: throw IllegalStateException(name)
                    avianfire.debug.ProcDef.from(info) to info.source
                }
                val resolver = avianfire.debug.TypeResolver(m)
                val result = avianfire.debug.ProcPlans(avianfire.debug.ProcPlans.planner(c, engine)) { resolver.resolve(it) }.collect(def)
                result to bodyLineOffset(editorText, source)
            }) { r ->
                r.onSuccess { (list, offset) ->
                    plans = list
                    lineOffset = offset
                    reviews = null
                    setReviewNote(" ")
                    reviewButton.isEnabled = reviewAvailable(list)
                    setRows(list.mapIndexed { i, p -> rowOf(i, p) })
                    note.text = if (list.isEmpty()) t("plan.proc.none") else t("plan.proc.note", list.size)
                    if (list.isNotEmpty()) table.setRowSelectionInterval(0, 0) else showSelected()
                }.onFailure {
                    plans = emptyList(); reviews = null; setReviewNote(" "); reviewButton.isEnabled = false; setRows(emptyList()); showSelected()
                    note.text = t("plan.proc.failed", errorMessage(it).lineSequence().first())
                }
            }
        }

        /** Сколько строк текста редактора стоит перед первой строкой сохранённого тела (чтобы номера строк совпадали с редактором). */
        private fun bodyLineOffset(text: String, source: String): Int {
            val firstLine = source.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            val idx = if (firstLine.isEmpty()) -1 else text.indexOf(firstLine)
            if (idx < 0) return 0
            val leading = source.takeWhile { it.isWhitespace() }.count { it == '\n' }
            return text.substring(0, idx).count { it == '\n' } - leading
        }
    }

    /**
     * Запуск процедуры или функции кнопками шапки: форма параметров (только если они есть), результат читается порциями на открытом
     * курсоре (как в SQL-редакторе), статистика из `MON$`. Вкладки результатов, анализа и подробностей показывает окно редактора.
     */
    private inner class RunSection {
        // отдельное соединение для чтения статистики из MON$ (автокоммит, только чтение); закрывается вместе с вкладкой
        private var monitorConn: Connection? = null
        private var monitorDb: Db? = null

        fun lastPerf(): PerfResult? = perfPages.shown

        fun releaseMonitor() {
            monitorConn?.let { c -> monitorDb?.release(c) }
            monitorConn = null
        }

        private fun monitor(d: Db): Connection {
            val m = monitorConn
            if (m != null && monitorDb === d && !m.isClosed) return m
            monitorConn?.let { monitorDb?.release(it) }
            val fresh = d.openConnection(TxKind.NONE)
            fresh.isReadOnly = true
            monitorConn = fresh
            monitorDb = d
            return fresh
        }

        private val moreButton = Ui.iconButton("fetch-more", t("sql.fetch.more"), null) { fetchMore(SettingsStore.current.fetchChunk) }.apply { isEnabled = false }
        private val allButton = Ui.iconButton("fetch-all", t("sql.fetch.all"), null) { fetchMore(Int.MAX_VALUE) }.apply { isEnabled = false }
        private val stopFetchButton = Ui.iconButton("stop", t("sql.fetch.stop"), null) { stopFetching() }.apply { isEnabled = false }

        // вкладка «Результаты»: общая таблица данных (типы, сортировка, фильтр, итоги, группировка, выгрузка)
        private val resultGrid = DataGrid().apply {
            exportName = objectName ?: "result"
            openScript = { text -> host.openScript(text) }
            addLeading(moreButton); addLeading(allButton); addLeading(stopFetchButton)
        }

        /** Вкладка «Результаты». */
        val resultsPanel: java.awt.Component = resultGrid

        /** Вкладка результатов выбрана: фокус в таблицу. */
        fun focusResults() { javax.swing.SwingUtilities.invokeLater { resultGrid.focusTable() } }

        // вкладки «Анализ» (график) и «Подробно» (время, память, операции, таблицы)
        private val perfPages = PerfPages()
        val graphPanel get() = perfPages.graphPanel
        val detailsPanel get() = perfPages.detailsPanel

        /** Запуск закончился: есть ли у него результат в виде таблицы и текст сводки «Итого» (окно переключает вкладку или показывает сводку). */
        var onRan: (Boolean, String) -> Unit = { _, _ -> }

        /** Транзакция запусков открыта или закрыта: шапка редактора включает или выключает «Коммит» и «Откат». */
        var onTx: (Boolean) -> Unit = {}

        /** Запуск или чтение идёт (true) или закончилось (false): шапка включает «Прервать» и выключает кнопки запуска. */
        var onRunning: (Boolean) -> Unit = {}

        /** Оператор выполняющегося запуска; отменяется кнопкой «Прервать запрос». */
        @Volatile private var runningStatement: java.sql.Statement? = null
        @Volatile private var cancelled = false

        /** Открытый курсор результата: пока он не закрыт, строки можно дочитывать. */
        @Volatile private var cursor: ResultCursor? = null
        @Volatile private var fetchStop: java.util.concurrent.atomic.AtomicBoolean? = null
        private var running = false
        private var resultEnd = ReadEnd.END
        private var resultGen = 0

        fun cancelRun() {
            cancelled = true
            fetchStop?.set(true)
            runningStatement?.let { runCatching { it.cancel() } }
        }

        /** Открыта ли транзакция с изменениями, сделанными запусками (нужно зафиксировать или откатить). */
        var txOpen = false
            private set
        private val historyKey get() = objectName?.let { RunHistory.key(host.entry, kind, it) }

        /** Описание процедуры (входные параметры) и значения параметров по умолчанию, которые вычисляет сервер; сбрасываются после компиляции. */
        private var info0: RoutineInfo? = null
        private var resolved: Map<String, String?> = emptyMap()
        private var lastValues: List<String?>? = null

        fun invalidate() { info0 = null; closeParams() }

        private fun updateControls() {
            moreButton.isEnabled = !running && cursor != null
            allButton.isEnabled = !running && cursor != null
            stopFetchButton.isEnabled = cursor != null && (!running || fetchStop != null)
            onRunning(running)
        }

        /** Запуск одной из трёх кнопок: форма параметров, если они есть, затем выполнение. */
        fun run(way: Way) {
            if (running || modified) return // правки не скомпилированы: запустилась бы старая версия из базы
            val name = objectName ?: return
            // пока открыта форма параметров, запуск горячими клавишами недоступен: Enter запускает, Esc отменяет
            if (pendingForm != null) return
            fun ask(routine: RoutineInfo) {
                if (routine.inputs.isEmpty()) {
                    lastValues = emptyList()
                    execute(routine, emptyList(), way)
                } else showParams(name, routine, way)
            }
            info0?.let { return ask(it) }
            async({ m, c ->
                val routine = if (isFunction) m.function(name) else m.procedure(name)
                routine to (routine?.let { ParamValues.resolve(c, it.inputs) } ?: emptyMap())
            }) { r ->
                r.onSuccess { (routine, defaults) ->
                    if (routine == null) return@onSuccess
                    info0 = routine; resolved = defaults
                    // форма модальная: открывается уже после завершения загрузки, иначе вкладка всё это время считается «выполняющейся» (счётчик времени, спиннер)
                    javax.swing.SwingUtilities.invokeLater { ask(routine) }
                }.onFailure { showError(it) }
            }
        }

        /** Вкладка «Запуск»: форма входных параметров прямо во вкладке редактора (не модальная: можно переключаться на другие вкладки). */
        val paramsPanel = JPanel(BorderLayout())
        private var pendingForm: ParamForm? = null
        private var pendingRoutine: RoutineInfo? = null
        private var pendingWay = Way.FIRST

        /** Показать форму параметров во вкладке «Запуск»; окно редактора переключает вкладку. */
        var onParams: (Boolean) -> Unit = {}

        private fun showParams(name: String, routine: RoutineInfo, way: Way) {
            pendingRoutine = routine
            pendingWay = way
            val form = ParamForm(window, t("params.title", name), routine.inputs, lastValues, historyKey, emptyList(), resolved) { submitParams() }
            pendingForm = form
            lastFocus = null
            val ok = JButton(t("sql.run"))
            val cancel = JButton(t("common.cancel"))
            ok.addActionListener { submitParams() }
            cancel.addActionListener { closeParams() }
            paramsPanel.removeAll()
            paramsPanel.add(JLabel(t("params.title", name)).apply {
                font = font.deriveFont(java.awt.Font.BOLD, font.size2D + 1f)
                border = javax.swing.border.EmptyBorder(10, 12, 6, 12)
            }, BorderLayout.NORTH)
            paramsPanel.add(form.component, BorderLayout.CENTER)
            paramsPanel.add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.RIGHT)).apply { add(ok); add(cancel) }, BorderLayout.SOUTH)
            paramsPanel.isFocusCycleRoot = true
            // Tab не заходит на флажки NULL: они ставятся щелчком или сочетанием «Установить NULL»
            paramsPanel.focusTraversalPolicy = object : javax.swing.LayoutFocusTraversalPolicy() {
                override fun accept(c: java.awt.Component): Boolean = super.accept(c) && !form.isSkippedInTab(c)
            }
            paramsPanel.registerKeyboardAction({ closeParams() }, javax.swing.KeyStroke.getKeyStroke("ESCAPE"), javax.swing.JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
            paramsPanel.registerKeyboardAction({ submitParams() }, javax.swing.KeyStroke.getKeyStroke("ENTER"), javax.swing.JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
            paramsPanel.revalidate(); paramsPanel.repaint()
            onParams(true)
            javax.swing.SwingUtilities.invokeLater { form.focusFirst() }
        }

        private fun submitParams() {
            val form = pendingForm ?: return
            val routine = pendingRoutine ?: return
            val values = form.values() ?: return
            historyKey?.let { RunHistory.add(it, values) }
            lastValues = values
            closeParams()
            execute(routine, values, pendingWay)
        }

        /** Закрыть форму параметров без запуска (или после него). */
        fun closeParams() {
            if (pendingForm == null) return
            pendingForm = null; pendingRoutine = null
            paramsPanel.removeAll()
            onParams(false)
        }

        // элемент формы, в котором был фокус: при возврате на таб фокус возвращается в него
        private var lastFocus: java.awt.Component? = null
        init {
            java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().addPropertyChangeListener("permanentFocusOwner") { e ->
                val c = e.newValue as? java.awt.Component ?: return@addPropertyChangeListener
                if (pendingForm != null && javax.swing.SwingUtilities.isDescendingFrom(c, paramsPanel)) lastFocus = c
            }
        }

        /** Вернуть фокус в элемент формы параметров, где он был (иначе в первое поле); false, если форма не открыта. */
        fun restoreParamsFocus(): Boolean {
            val form = pendingForm ?: return false
            javax.swing.SwingUtilities.invokeLater {
                val c = lastFocus?.takeIf { it.isShowing && it.isEnabled }
                if (c != null) c.requestFocusInWindow() else form.focusFirst()
            }
            return true
        }

        /** Форма параметров открыта: запуск кнопкой или F9 подтверждает её. */
        val asking: Boolean get() = pendingForm != null

        private fun execute(routine: RoutineInfo, values: List<String?>, way: Way) {
            val quoted = quoteIdentifier(routine.name)
            val args = routine.inputs.joinToString(", ") { "?" }
            val selectable = !isFunction && routine.outputs.isNotEmpty() && suspendWord.containsMatchIn(routine.source)
            val sql = when {
                isFunction -> "select $quoted(${args}) from rdb\$database"
                selectable -> "select * from $quoted${if (routine.inputs.isNotEmpty()) "($args)" else ""}"
                else -> "execute procedure $quoted${if (routine.inputs.isNotEmpty()) "($args)" else ""}"
            }
            cancelled = false
            running = true
            resultGen++
            updateControls()
            val started = System.nanoTime()
            val db = host.dbProvider()
            userAsyncTx({ c ->
                // предыдущий результат больше не нужен: его курсор закрывается до нового запуска
                cursor?.let { runCatching { it.close() }; cursor = null }
                val t0 = System.nanoTime()
                val ps = c.prepareStatement(sql)
                runningStatement = ps
                val prepareMs = (System.nanoTime() - t0) / 1_000_000.0
                var before: StatSnapshot? = null
                var mon: Connection? = null
                var att = 0L
                var note: String? = null
                var executeMs = 0.0
                var fetchMs = 0.0
                val rows = ArrayList<Array<Any?>>()
                var columns = emptyList<GridColumn>()
                var end = ReadEnd.END
                var kept = false
                try {
                    if (db != null) {
                        try {
                            mon = monitor(db)
                            att = Perf.attachmentId(c)
                            before = Perf.snapshot(mon, att)
                        } catch (e: Exception) {
                            note = errorMessage(e).lineSequence().first()
                        }
                    }
                    values.forEachIndexed { i, v -> if (v == null) ps.setNull(i + 1, Types.NULL) else ps.setString(i + 1, v) }
                    val t1 = System.nanoTime()
                    val hasResult = ps.execute()
                    executeMs = (System.nanoTime() - t1) / 1_000_000.0
                    if (hasResult) {
                        val t2 = System.nanoTime()
                        val rs = ps.resultSet
                        columns = (1..rs.metaData.columnCount).map { GridColumn.of(rs.metaData, it) }
                        val cur = ResultCursor(ps, rs, columns.size)
                        if (before != null) cur.perfStart = PerfStart(before, att, prepareMs, executeMs)
                        val settings = SettingsStore.current
                        // «прочитать все»: одним куском до предела из настроек и пока хватает памяти; иначе первая порция
                        end = try { cur.read(if (way == Way.ALL) Int.MAX_VALUE else settings.fetchChunk, settings.maxResultRows, rows) } catch (e: Exception) { cur.close(); throw e }
                        fetchMs = (System.nanoTime() - t2) / 1_000_000.0
                        cur.fetchMs = fetchMs
                        kept = way != Way.ALL && end == ReadEnd.MORE
                        if (kept) cursor = cur else cur.close()
                    }
                } finally {
                    runningStatement = null
                    // счётчики таблиц сервер сливает в статистику соединения при закрытии оператора; при открытом курсоре оператор остаётся
                    if (!kept) runCatching { ps.close() }
                }
                var perf: PerfResult? = null
                if (!kept && before != null && mon != null) {
                    try {
                        perf = Perf.result(before, Perf.snapshot(mon, att), prepareMs, executeMs, fetchMs, rows.size)
                    } catch (e: Exception) {
                        note = errorMessage(e).lineSequence().first()
                    }
                }
                Started(columns, rows, end, perf, note)
            }) { r ->
                running = false
                r.onSuccess { run ->
                    resultGrid.setModel(GridModel(run.columns, run.rows))
                    resultEnd = run.end
                    val elapsed = (System.nanoTime() - started) / 1_000_000
                    // у процедуры без результата («Строк: 0» вводило бы в заблуждение) просто «Выполнено»
                    val text = (if (run.columns.isEmpty()) t("sql.done") else rowsInfo(run.rows.size, run.end)) + " (" + elapsed + " " + t("sql.col.ms") + ")"
                    notices.success(t("notice.done"), always = false)
                    resultGrid.setInfo(if (run.columns.isEmpty()) "" else rowsInfo(run.rows.size, run.end))
                    resultGrid.partial = run.end != ReadEnd.END
                    if (cursor != null) refreshPartialPerf()
                    else perfPages.show(run.perf, run.perfNote?.let { t("perf.unavailable", it) }, if (run.end == ReadEnd.END) PerfState.COMPLETE else PerfState.STOPPED)
                    setTx(true)
                    updateControls()
                    onRan(run.columns.isNotEmpty(), PerfSummary.text(run.perf, elapsed, text, run.perfNote))
                    if (way == Way.FETCH && cursor != null) fetchMore(Int.MAX_VALUE)
                }.onFailure {
                    updateControls()
                    // запуск прервала сама кнопка: это не ошибка
                    if (cancelled) notices.warning(t("routine.cancelled"), always = false) else showError(it)
                }
            }
        }

        /** Пока курсор открыт, «Анализ» и «Подробно» показывают статистику самого оператора на сейчас (частичную). */
        private fun refreshPartialPerf() {
            val cur = cursor ?: return
            val start = cur.perfStart ?: return
            val d = host.dbProvider() ?: return
            val gen = resultGen
            val loaded = resultGrid.model.rowCount
            val fetchMs = cur.fetchMs
            asyncTx({
                Perf.statementSnapshot(monitor(d), start.attachment, start.before)?.let { Perf.result(Perf.EMPTY, it, start.prepareMs, start.executeMs, fetchMs, loaded) }
            }) { r ->
                r.onSuccess { p -> if (p != null && gen == resultGen && cursor === cur && fetchStop == null) perfPages.show(p, null, PerfState.PARTIAL) }
            }
        }

        /** Дочитывает строки из открытого курсора ([count]: сколько, но не больше предела из настроек); читает порциями в фоне и добавляет их в таблицу. */
        fun fetchMore(count: Int) {
            val cur = cursor ?: return
            if (running) return
            val model = resultGrid.model
            val room = SettingsStore.current.maxResultRows - model.rowCount
            if (room <= 0) {
                resultGrid.setInfo(rowsInfo(model.rowCount, ReadEnd.LIMIT))
                finishCursor(cur, ReadEnd.LIMIT)
                return
            }
            val stop = java.util.concurrent.atomic.AtomicBoolean(false)
            fetchStop = stop
            running = true
            runningStatement = cur.statement
            perfPages.reading()
            updateControls()
            val t0 = System.nanoTime()
            val gen = resultGen
            asyncTx({ _ ->
                val want = minOf(count, room)
                var got = 0
                var end = ReadEnd.MORE
                try {
                    while (got < want && !stop.get()) {
                        val batch = ArrayList<Array<Any?>>()
                        end = cur.read(minOf(1000, want - got), room - got, batch)
                        got += batch.size
                        if (batch.isNotEmpty()) javax.swing.SwingUtilities.invokeLater {
                            model.append(batch)
                            resultGrid.setInfo(t("sql.rows.reading", model.rowCount))
                        }
                        if (end == ReadEnd.END || end == ReadEnd.MEMORY) break
                    }
                } catch (e: Exception) {
                    // отмена запроса кнопкой остановки ошибкой не считается
                    if (!stop.get() && !cancelled) throw e
                    end = ReadEnd.STOPPED
                }
                if (stop.get()) ReadEnd.STOPPED else if (end == ReadEnd.MORE && room <= got) ReadEnd.LIMIT else end
            }) { r ->
                running = false
                fetchStop = null
                runningStatement = null
                cur.fetchMs += (System.nanoTime() - t0) / 1_000_000.0
                if (gen != resultGen) return@asyncTx
                r.onSuccess { end ->
                    resultEnd = end
                    val text = rowsInfo(model.rowCount, end)
                    notices.success(t("notice.done"), always = false)
                    resultGrid.setInfo(text)
                    resultGrid.partial = end != ReadEnd.END
                    if (end != ReadEnd.MORE) finishCursor(cur, end) else { updateControls(); refreshPartialPerf() }
                }.onFailure {
                    updateControls()
                    showError(it)
                    finishCursor(cur, ReadEnd.STOPPED)
                }
            }
        }

        /** Остановить чтение: курсор закрывается, в таблице остаются уже прочитанные строки. */
        fun stopFetching() {
            val cur = cursor ?: return
            // чтение идёт: просим фоновый поток закончить после текущей порции и отменяем запрос, чтобы не ждать долгую выборку на сервере
            fetchStop?.let { it.set(true); runCatching { cur.statement.cancel() }; return }
            if (running) return
            resultEnd = ReadEnd.STOPPED
            val n = resultGrid.model.rowCount
            resultGrid.setInfo(rowsInfo(n, ReadEnd.STOPPED))
            resultGrid.partial = true
            finishCursor(cur, ReadEnd.STOPPED)
        }

        /** Закрывает курсор на соединении запусков и досчитывает итоговую статистику («Анализ», «Подробно»). */
        private fun finishCursor(cur: ResultCursor, end: ReadEnd) {
            if (cursor === cur) cursor = null
            updateControls()
            val start = cur.perfStart
            val d = host.dbProvider()
            val loaded = resultGrid.model.rowCount
            val gen = resultGen
            val state = if (end == ReadEnd.END) PerfState.COMPLETE else PerfState.STOPPED
            asyncTx({ _ ->
                cur.close()
                if (start != null && d != null) Perf.result(start.before, Perf.snapshot(monitor(d), start.attachment), start.prepareMs, start.executeMs, cur.fetchMs, loaded) else null
            }) { r ->
                r.onSuccess { p -> if (p != null && gen == resultGen) perfPages.show(p, null, state) }
            }
        }

        private fun setTx(open: Boolean) {
            txOpen = open
            onTx(open)
        }

        fun finishTx(commit: Boolean) {
            userAsyncTx({ c ->
                // курсор принадлежит этой транзакции: закрывается до фиксации или отката
                cursor?.let { runCatching { it.close() }; cursor = null }
                if (commit) c.commit() else c.rollback()
            }) { r ->
                r.onSuccess {
                    setTx(false); updateControls()
                    if (commit) notices.success(t("notice.committed"), always = true) else notices.warning(t("notice.rolledBack"), always = true)
                }.onFailure { showError(it) }
            }
        }

        fun runFirst() = run(Way.FIRST)
        fun runFetch() = run(Way.FETCH)
        fun runAll() = run(Way.ALL)
    }
}

/** Какой из трёх запусков: первая порция, с дочитыванием порциями, всё одним куском. */
private enum class Way { FIRST, FETCH, ALL }

/** Результат запуска процедуры, прочитанный на рабочем потоке: колонки, первая порция строк, чем закончилось чтение и замер. */
private class Started(val columns: List<GridColumn>, val rows: ArrayList<Array<Any?>>, val end: ReadEnd, val perf: PerfResult?, val perfNote: String?)
