package avianfire

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import org.fife.ui.rsyntaxtextarea.SyntaxConstants
import org.fife.ui.rtextarea.RTextScrollPane
import java.awt.BorderLayout
import java.awt.Dialog
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.GridLayout
import java.awt.Insets
import java.awt.Toolkit
import java.awt.event.InputEvent
import javax.swing.BorderFactory
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.JScrollPane
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.SwingUtilities
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.AbstractTableModel

private val templateName = Regex("[\\p{L}\\p{N}_]+")

/** Настройки приложения: общие (язык, автор, клавиша шаблонов) и редактор клавиатурных шаблонов. */
class SettingsDialog(private val frame: java.awt.Window) : JDialog(Ui.modalOwner(frame), t("settings.title"), Dialog.ModalityType.APPLICATION_MODAL) {
    private val work = SettingsStore.current.copy()

    private val language = JComboBox(I18n.languages.map { it.second }.toTypedArray()).apply {
        selectedIndex = I18n.languages.indexOfFirst { it.first == work.language }.coerceAtLeast(0)
    }
    private val author = JTextField(work.author, 24)
    private val tplDate = JTextField(work.templateDateFormat, 24)
    private val editorFontFamily = JComboBox((EditorFont.monospacedFamilies() + EditorFont.create(work.editorFontFamily, 12).family).distinct().toTypedArray()).apply {
        // сохранённого семейства, которого нет в системе (например, прежний JetBrains Mono), в списке не показываем: вместо него встроенный
        selectedItem = EditorFont.create(work.editorFontFamily, 12).family
    }
    /** Пункт списка шрифтов интерфейса: [family] это значение настройки ([UiFont.SYSTEM] для системного шрифта ОС). */
    private class UiFontItem(val family: String, val label: String) { override fun toString() = label }
    private val uiFontItems = listOf(UiFontItem(UiFont.BUNDLED, t("settings.uiFont.bundled")), UiFontItem(UiFont.SYSTEM, t("settings.uiFont.system"))) +
        (UiFont.systemFamilies() + UiFont.effectiveFamily(work.uiFontFamily).takeIf { it.isNotEmpty() && !it.equals(UiFont.BUNDLED, true) && it !in UiFont.systemFamilies() }).filterNotNull().map { UiFontItem(it, it) }
    private val uiFontFamily = JComboBox(uiFontItems.toTypedArray()).apply { selectedItem = uiFontItems.firstOrNull { it.family == UiFont.effectiveFamily(work.uiFontFamily) } ?: uiFontItems.first() }
    private val uiFontSize = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(work.uiFontSize.coerceIn(UiFont.MIN_SIZE, UiFont.MAX_SIZE), UiFont.MIN_SIZE, UiFont.MAX_SIZE, 1))
    private val editorFontSize = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(work.editorFontSize.coerceIn(EditorFont.MIN_SIZE, EditorFont.MAX_SIZE), EditorFont.MIN_SIZE, EditorFont.MAX_SIZE, 1))
    private val tplTime = JTextField(work.templateTimeFormat, 24)
    private val runHistory = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(work.runHistorySize, 0, 50, 1))
    private val sqlHistory = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(work.sqlHistorySize, 0, 1000, 5))
    private val formatIndent = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(work.formatIndent, 1, 16, 1))
    private fun caseBox(current: String) = JComboBox(arrayOf(t("settings.case.keep"), t("settings.case.lower"), t("settings.case.upper"), t("settings.case.capitalize"))).apply {
        selectedIndex = TextCase.entries.indexOfFirst { it.name == current }.coerceAtLeast(0)
    }
    private val formatKeywords = caseBox(work.formatKeywords)
    private val formatTypes = caseBox(work.formatTypes)
    private val formatFunctions = caseBox(work.formatFunctions)
    private val formatConstants = caseBox(work.formatConstants)
    private val formatObjects = caseBox(work.formatObjects)
    /** Вкладка-список объектов: показывать все объекты базы или только те, на которые щёлкнули в дереве. */
    private val listModes = listOf(Kind.GENERATORS, Kind.FUNCTIONS, Kind.EXCEPTIONS).associateWith { kind ->
        JComboBox(arrayOf(t("settings.lists.clicked"), t("settings.lists.all"))).apply { selectedIndex = if (work.listsAll(kind)) 1 else 0 }
    }
    private val fetchChunk = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(work.fetchChunk, 100, 1_000_000, 100))
    private val maxResultRows = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(work.maxResultRows, 1000, 100_000_000, 100_000))
    private val connectTimeout = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(work.connectTimeoutSeconds.coerceIn(3, 600), 3, 600, 1))
    private val gInt = JTextField(work.grid.intFormat, 18)
    private val gDec = JTextField(work.grid.decFormat, 18)
    private val gMaxFraction = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(work.grid.maxFraction.coerceIn(0, 30), 0, 30, 1)).apply {
        toolTipText = t("settings.grid.maxFraction.tip")
        (editor as? javax.swing.JSpinner.DefaultEditor)?.textField?.columns = 3
    }
    private val gUseScale = javax.swing.JCheckBox(t("settings.grid.useScale")).apply { isSelected = work.grid.useScale }
    private val gDateTime = JTextField(work.grid.dateTimeFormat, 18)
    private val gDate = JTextField(work.grid.dateFormat, 18)
    private val gTime = JTextField(work.grid.timeFormat, 18)
    private val gStringWidth = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(work.grid.stringWidth, 0, 500, 5))
    private val gNullText = JTextField(work.grid.nullText, 18)
    private var gNullColor = DefaultEditorColors.parse(work.grid.nullColor, GridSettings().nullColor)
    private val gNullColorButton = JButton("   ").apply {
        background = gNullColor
        addActionListener {
            val chosen = ColorPicker.choose(this@SettingsDialog, t("settings.grid.nullColor"), gNullColor) ?: return@addActionListener
            gNullColor = chosen
            background = chosen
        }
    }
    private val gNotNullBold = javax.swing.JCheckBox(t("settings.grid.notNullBold")).apply { isSelected = work.grid.notNullBold }
    private val afterNoResult = JComboBox(AfterNoResult.entries.map { t(it.key) }.toTypedArray()).apply { selectedIndex = work.afterNoResultMode.ordinal }
    private val restoreWorkspace = javax.swing.JCheckBox(t("settings.restoreWorkspace")).apply { isSelected = work.restoreWorkspace }
    private val tabsPlacement = JComboBox(TabsPlacement.entries.map { t(it.key) }.toTypedArray()).apply { selectedIndex = work.placement.ordinal }
    private val closeSide = JComboBox(CloseSide.entries.map { t(it.key) }.toTypedArray()).apply {
        selectedIndex = CloseSide.entries.indexOfFirst { it.name == work.closeSide }.coerceAtLeast(0)
    }
    private val keyNames = listOf(
        TemplateKey.TAB to "Tab",
        TemplateKey.SPACE to t("settings.key.space"),
    )
    private val templateKey = JComboBox(keyNames.map { it.second }.toTypedArray()).apply {
        selectedIndex = keyNames.indexOfFirst { it.first == work.templateKey }.coerceAtLeast(0)
    }

    private val tableModel = TemplatesModel()
    private val table = JTable(tableModel)
    private val expansion = RSyntaxTextArea(12, 40).apply {
        FirebirdSyntax.install(this)
        isCodeFoldingEnabled = false
    }
    private val caseButtons = linkedMapOf(
        CaseMode.AS_IS to JRadioButton(t("case.asIs")),
        CaseMode.FIRST_UPPER to JRadioButton(t("case.firstUpper")),
        CaseMode.UPPER to JRadioButton(t("case.upper")),
        CaseMode.NAME_CASE to JRadioButton(t("case.nameCase")),
        CaseMode.LOWER to JRadioButton(t("case.lower")),
    )
    private var loading = false
    private val syntaxPreview = object : RSyntaxTextArea(14, 60) {
        override fun paintComponent(g: java.awt.Graphics) {
            super.paintComponent(g)
            val g2 = g.create() as java.awt.Graphics2D
            try {
                if (work.indentGrid) paintIndentGrid(g2, work)
                // линия внутреннего begin/end и скобок coalesce, как в редакторе при курсоре на них
                if (!work.editorBlocks) return
                val t = text
                fun link(at: Int) {
                    val m = BlockMatcher.find(t, at) ?: return
                    val p = m.partner ?: return
                    val (first, second) = if (m.word.first < p.first) m.word to p else p to m.word
                    paintBlockLink(g2, CodeEditor.BlockLink(first.first, second.first, first.count(), second.count()))
                }
                link(t.indexOf("begin", t.indexOf("begin") + 1)) // внутренний begin
                link(t.indexOf("coalesce(") + "coalesce".length) // скобки вызова
                link(t.indexOf("for select") + 1) // for … do
            } catch (_: Exception) {
            } finally { g2.dispose() }
        }
    }.apply {
        FirebirdSyntax.plain(this)
        font = EditorFont.create()
        isEditable = false
        // как в реальных процедурах: ключевые слова строчными, часть слов (из текста в базе) заглавными
        text = """
            /* Пример: подсветка PSQL */
            create or alter procedure DEMO (
                A TYPE OF COLUMN ORDERS.ID,
                NAME varchar(20)
            )
            returns (
                RESULT numeric(18, 2)
            )
            as
            declare variable I integer = 0;
            begin
                -- перебор записей
                for select coalesce(o.amount, 0), 'text'
                    from ORDERS o
                    join CUSTOMERS c on c.id = o.customerid
                    where o.id = :a and o.price > 10.5
                    into :result, :name
                do
                begin
                    I = I + 1;
                    suspend;
                end
            end
        """.trimIndent()
        margin = java.awt.Insets(margin.top, 1, margin.bottom, margin.right) // как в редакторах: разделитель номеров это нулевая линия сетки
        highlightCurrentLine = true
        // курсор на строке «I = I + 1;»: видна подсветка текущей строки
        caretPosition = text.indexOf("I = I + 1") + 3
        // В примере ORDERS и CUSTOMERS считаются объектами базы, чтобы был виден их цвет.
        (document as org.fife.ui.rsyntaxtextarea.RSyntaxDocument).setSyntaxStyle(FirebirdTokenMaker().apply { isObject = { SyntaxColors.spec(SyntaxCategory.OBJECT, work.syntaxColors).enabled && (it == "ORDERS" || it == "CUSTOMERS") } })
    }

    private val previewTags = ArrayList<Any>()

    /** Цвета редактора в примере: текущая строка, остальные вхождения слова и строки. */
    private fun paintPreview() {
        val area = syntaxPreview
        val highlighter = area.highlighter ?: return
        previewTags.forEach { highlighter.removeHighlight(it) }
        previewTags.clear()
        area.currentLineHighlightColor = DefaultEditorColors.parse(work.currentLineColor, DefaultEditorColors.CURRENT_LINE)
        val text = area.text
        fun mark(range: IntRange, color: String, default: String) {
            previewTags += highlighter.addHighlight(range.first, range.last + 1, javax.swing.text.DefaultHighlighter.DefaultHighlightPainter(DefaultEditorColors.parse(color, default)))
        }
        // остальные вхождения слова и строки: переменная `result` и строка 'text'
        Regex("(?i)\\bresult\\b").findAll(text).forEach { mark(it.range, work.occurrenceColor, DefaultEditorColors.WORD) }
        Regex("'text'").findAll(text).forEach { mark(it.range, work.literalColor, DefaultEditorColors.LITERAL) }
    }

    private val hotkeyModel = ReadOnlyModel(listOf(t("hotkey.action"), t("hotkey.keys"), t("hotkey.default")))
    private val hotkeyTable = Ui.table(hotkeyModel)

    private val selected: Template? get() = table.selectedRow.takeIf { it >= 0 }?.let { tableModel.items[it] }

    init {
        val tabs = JTabbedPane().apply {
            addTab(t("settings.tab.general"), scrolled(generalPanel()))
            addTab(t("settings.tab.templates"), scrolled(templatesPanel()))
            addTab(t("settings.tab.hotkeys"), scrolled(hotkeysPanel()))
            addTab(t("settings.tab.syntax"), syntaxPanel())
            addTab(t("settings.tab.grid"), scrolled(gridPanel()))
            addTab(t("settings.tab.notices"), scrolled(noticesPanel()))
            addTab(t("settings.tab.sftp"), scrolled(sftpPanel()))
        }
        val ok = JButton(t("common.ok")).apply { addActionListener { save() } }
        val cancel = JButton(t("common.cancel")).apply { addActionListener { dispose() } }
        val buttons = JPanel(FlowLayout(FlowLayout.RIGHT)).apply { add(ok); add(cancel) }
        contentPane.layout = BorderLayout()
        contentPane.add(tabs, BorderLayout.CENTER)
        contentPane.add(buttons, BorderLayout.SOUTH)
        rootPane.defaultButton = ok
        size = Dimension(980, 720)
        setLocationRelativeTo(frame)
        if (tableModel.rowCount > 0) table.setRowSelectionInterval(0, 0)
        updateEditor()
    }

    /**
     * Вкладка с прокруткой: если содержимое не помещается в окно (Windows с другим масштабом или шрифтом), появляется полоса прокрутки,
     * а если места хватает, содержимое занимает всю высоту окна, как раньше (таблицы и предпросмотр растягиваются).
     */
    private fun scrolled(content: JPanel): JScrollPane {
        val holder = object : JPanel(BorderLayout()), javax.swing.Scrollable {
            override fun getPreferredScrollableViewportSize() = preferredSize
            override fun getScrollableUnitIncrement(r: java.awt.Rectangle, o: Int, d: Int) = 16
            override fun getScrollableBlockIncrement(r: java.awt.Rectangle, o: Int, d: Int) = if (o == javax.swing.SwingConstants.VERTICAL) r.height else r.width
            override fun getScrollableTracksViewportWidth() = true
            override fun getScrollableTracksViewportHeight() = (parent?.height ?: 0) >= preferredSize.height
        }
        holder.add(content, BorderLayout.CENTER)
        return JScrollPane(holder, javax.swing.ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER).apply { border = null; verticalScrollBar.unitIncrement = 16 }
    }

    private fun refreshHotkeys() {
        val selected = hotkeyTable.selectedRow.takeIf { it >= 0 }?.let { hotkeyTable.convertRowIndexToModel(it) }
        hotkeyModel.rows = HotkeyAction.values().map { a ->
            listOf(
                a.title + if (work.hotkeys.containsKey(a.name)) "  *" else "",
                Hotkeys.display(Hotkeys.stroke(a, work.hotkeys)), Hotkeys.display(Hotkeys.default(a)),
            )
        }
        if (selected != null) hotkeyTable.setRowSelectionInterval(hotkeyTable.convertRowIndexToView(selected), hotkeyTable.convertRowIndexToView(selected))
    }

    private fun selectedAction(): HotkeyAction? = hotkeyTable.selectedRow.takeIf { it >= 0 }?.let { HotkeyAction.values()[hotkeyTable.convertRowIndexToModel(it)] }

    private fun editHotkey() {
        val action = selectedAction() ?: return
        val stroke = Hotkeys.capture(this, action.title, Hotkeys.stroke(action, work.hotkeys)) ?: return
        val clash = Hotkeys.conflict(action, stroke, work.hotkeys)
        if (clash != null) {
            JOptionPane.showMessageDialog(this, t("hotkey.conflict", Hotkeys.display(stroke), clash.title), t("common.error"), JOptionPane.ERROR_MESSAGE)
            return
        }
        if (stroke == Hotkeys.default(action)) work.hotkeys.remove(action.name) else work.hotkeys[action.name] = Hotkeys.encode(stroke)
        refreshHotkeys()
    }

    private fun resetHotkey() {
        val action = selectedAction() ?: return
        work.hotkeys.remove(action.name)
        refreshHotkeys()
    }

    /** Вкладка со всей схемой горячих клавиш: действие, текущие клавиши, клавиши по умолчанию; сочетание можно переназначить. */
    private fun hotkeysPanel(): JPanel {
        hotkeyTable.menu = { row -> if (row >= 0) listOf(Ui.item(t("hotkey.edit")) { editHotkey() }, Ui.item(t("hotkey.reset")) { resetHotkey() }) else emptyList() }
        hotkeyTable.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) { if (e.clickCount == 2 && hotkeyTable.rowAtPoint(e.point) >= 0) editHotkey() }
        })
        refreshHotkeys()
        Ui.fitColumns(hotkeyTable, maxWidth = 420)
        val buttons = Ui.buttons(
            Ui.button(t("hotkey.edit")) { editHotkey() },
            Ui.button(t("hotkey.reset")) { resetHotkey() },
            Ui.button(t("hotkey.resetAll")) { work.hotkeys.clear(); refreshHotkeys() },
        )
        // справа в строке кнопок значок мыши с выделенной средней кнопкой: по нажатию описание того, что она умеет
        val mouse = javax.swing.JButton(Icons.large("mouse", 24)).apply {
            isFocusable = false; isBorderPainted = false; isContentAreaFilled = false
            cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
            toolTipText = t("hotkey.mouse.tip")
            addActionListener {
                val popup = javax.swing.JPopupMenu()
                popup.add(JLabel("<html><body style='width:380px'><b>" + t("hotkey.mouse.title") + "</b><br><br>" + t("hotkey.mouse.text") + "</body></html>").apply {
                    border = BorderFactory.createEmptyBorder(10, 12, 10, 12)
                })
                // правым краем по значку, под ним
                popup.show(this, width - popup.preferredSize.width, height + 2)
            }
        }
        val top = JPanel(BorderLayout()).apply { add(buttons, BorderLayout.CENTER); add(mouse, BorderLayout.EAST) }
        return JPanel(BorderLayout(0, 6)).apply {
            border = BorderFactory.createEmptyBorder(12, 12, 12, 12)
            add(top, BorderLayout.NORTH)
            add(JScrollPane(hotkeyTable), BorderLayout.CENTER)
            add(JLabel(t("hotkey.note")).apply { foreground = java.awt.Color.GRAY }, BorderLayout.SOUTH)
        }
    }

    // длинные пояснения переносятся по словам: иначе их ширина сжимает подписи и флажки до «…»
    /** Подсказка, перенос строк которой следует за шириной колонки: при смене размера окна текст перестраивается. */
    private class WrapHint(private val plain: String) : JLabel() {
        private var lastWidth = 0
        init { foreground = java.awt.Color.GRAY; super.setText(html(400)) }
        private fun html(w: Int) = "<html><body style='width:${w}px'>" + plain.replace("&", "&amp;").replace("<", "&lt;") + "</body></html>"
        override fun setBounds(x: Int, y: Int, w: Int, h: Int) {
            super.setBounds(x, y, w, h)
            if (w > 20 && w != lastWidth) { lastWidth = w; SwingUtilities.invokeLater { super.setText(html(w)); revalidate() } }
        }
        override fun getPreferredSize(): Dimension = super.getPreferredSize().let { Dimension(200, it.height) }
        override fun getMinimumSize(): Dimension = Dimension(20, preferredSize.height)
    }

    private fun hint(text: String, width: Int = 600) =
        JLabel("<html><body style='width:${width}px'>" + text.replace("&", "&amp;").replace("<", "&lt;") + "</body></html>").apply { foreground = java.awt.Color.GRAY }

    /** Образец цвета и значок сброса; [title] заголовок окна выбора цвета. */
    private fun colorControls(title: String, get: () -> String, set: (String) -> Unit, default: String): List<java.awt.Component> {
        val swatch = JButton().apply { preferredSize = Dimension(56, 26); isOpaque = true }
        fun paint() { swatch.background = DefaultEditorColors.parse(get(), default) }
        swatch.addActionListener {
            val chosen = ColorPicker.choose(this, title, DefaultEditorColors.parse(get(), default)) ?: return@addActionListener
            set(DefaultEditorColors.encode(chosen)); paint()
        }
        val reset = JButton(Icons.action("rollback")).apply {
            putClientProperty("JButton.buttonType", "toolBarButton")
            toolTipText = t("hotkey.reset")
            preferredSize = Dimension(28, 26)
            isFocusable = false
            addActionListener { set(default); paint() }
        }
        paint()
        return listOf(swatch, reset)
    }

    /** Настройки форматтера кода: окно по кнопке на вкладке «Подсветка и шрифт»; «Отмена» возвращает прежнее. */
    private fun editFormatterSettings() {
        val before = formatIndent.value to listOf(formatKeywords, formatTypes, formatFunctions, formatConstants, formatObjects).map { it.selectedIndex }
        val form = JPanel(GridBagLayout())
        var y = 0
        fun line(label: String, field: java.awt.Component, note: String) {
            form.add(JLabel(label), GridBagConstraints().apply { gridx = 0; gridy = y; anchor = GridBagConstraints.WEST; insets = Insets(4, 0, 4, 12) })
            form.add(field, GridBagConstraints().apply { gridx = 1; gridy = y; anchor = GridBagConstraints.WEST; insets = Insets(4, 0, 4, 12) })
            form.add(hint(note, 380), GridBagConstraints().apply { gridx = 2; gridy = y; anchor = GridBagConstraints.WEST; weightx = 1.0 })
            y++
        }
        line(t("settings.format.indent"), formatIndent, t("settings.format.indent.note"))
        line(t("settings.format.keywords"), formatKeywords, t("settings.format.keywords.note"))
        line(t("settings.format.types"), formatTypes, t("settings.format.types.note"))
        line(t("settings.format.functions"), formatFunctions, t("settings.format.functions.note"))
        line(t("settings.format.constants"), formatConstants, t("settings.format.constants.note"))
        line(t("settings.format.objects"), formatObjects, t("settings.format.objects.note"))

        val dialog = JDialog(this, t("settings.format.title"), Dialog.ModalityType.APPLICATION_MODAL)
        var accepted = false
        val ok = JButton(t("common.ok")).apply { addActionListener { accepted = true; dialog.dispose() } }
        val cancel = JButton(t("common.cancel")).apply { addActionListener { dialog.dispose() } }
        dialog.contentPane = JPanel(BorderLayout(0, 12)).apply {
            border = BorderFactory.createEmptyBorder(16, 16, 12, 16)
            add(form, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply { add(cancel); add(ok) }, BorderLayout.SOUTH)
        }
        dialog.rootPane.defaultButton = ok
        dialog.pack()
        dialog.setLocationRelativeTo(this)
        dialog.isVisible = true
        if (!accepted) {
            formatIndent.value = before.first
            listOf(formatKeywords, formatTypes, formatFunctions, formatConstants, formatObjects).forEachIndexed { i, box -> box.selectedIndex = before.second[i] }
        }
    }

    /** Вкладка «Подсветка»: цвет и начертание каждой группы лексем с живым предпросмотром. */
    private fun syntaxPanel(): JPanel {
        val samples = HashMap<SyntaxCategory, JLabel>()
        val swatches = HashMap<SyntaxCategory, JButton>()
        val bolds = HashMap<SyntaxCategory, javax.swing.AbstractButton>()
        val italics = HashMap<SyntaxCategory, javax.swing.AbstractButton>()
        val checks = HashMap<SyntaxCategory, javax.swing.JCheckBox>()
        val underlines = HashMap<SyntaxCategory, javax.swing.AbstractButton>()

        fun refresh() {
            for (category in SyntaxCategory.values()) {
                val spec = SyntaxColors.spec(category, work.syntaxColors)
                checks[category]?.isSelected = spec.enabled
                swatches[category]?.apply { background = spec.color; toolTipText = "#" + spec.encode().substringBefore(',') }
                bolds[category]?.isSelected = spec.bold
                italics[category]?.isSelected = spec.italic
                underlines[category]?.isSelected = spec.underline
                // выключенная группа: стиль недоступен, образец обычным текстом
                listOf(swatches[category], bolds[category], italics[category], underlines[category]).forEach { it?.isEnabled = spec.enabled }
                samples[category]?.apply {
                    val plain = !spec.enabled
                    foreground = if (plain) javax.swing.UIManager.getColor("Label.foreground") else spec.color
                    val attributes = HashMap<java.awt.font.TextAttribute, Any>()
                    attributes[java.awt.font.TextAttribute.UNDERLINE] = if (!plain && spec.underline) java.awt.font.TextAttribute.UNDERLINE_ON else -1
                    font = font.deriveFont((if (!plain && spec.bold) Font.BOLD else 0) or (if (!plain && spec.italic) Font.ITALIC else 0)).deriveFont(attributes)
                }
            }
            SyntaxColors.apply(syntaxPreview, work.syntaxColors)
            paintPreview()
        }

        fun store(category: SyntaxCategory, spec: SyntaxStyleSpec) {
            if (spec == SyntaxColors.default(category)) work.syntaxColors.remove(category.name) else work.syntaxColors[category.name] = spec.encode()
            refresh()
        }

        // компактная таблица: галочка и название, значок сброса, цвет, кнопки «жирный», «курсив» и «подчёркнутый»
        val grid = JPanel(GridBagLayout())
        fun styleButton(text: String, style: Int, tip: String, underline: Boolean = false) = javax.swing.JToggleButton(text).apply {
            font = font.deriveFont(style, 13f)
            if (underline) font = font.deriveFont(mapOf(java.awt.font.TextAttribute.UNDERLINE to java.awt.font.TextAttribute.UNDERLINE_ON))
            putClientProperty("JButton.buttonType", "toolBarButton")
            toolTipText = tip
            preferredSize = Dimension(28, 26)
            isFocusable = false
        }
        SyntaxCategory.values().forEachIndexed { row, category ->
            fun place(c: java.awt.Component, x: Int, weight: Double = 0.0) =
                grid.add(c, GridBagConstraints().apply { gridx = x; gridy = row; weightx = weight; anchor = GridBagConstraints.WEST; insets = Insets(2, 4, 2, 4) })
            fun spec() = SyntaxColors.spec(category, work.syntaxColors)
            val check = javax.swing.JCheckBox().apply {
                toolTipText = t(if (category == SyntaxCategory.OBJECT) "syntax.enabled.object" else "syntax.enabled")
                addActionListener { store(category, spec().copy(enabled = isSelected)) }
            }
            checks[category] = check
            val sample = JLabel(category.title).apply { preferredSize = Dimension(190, 24); toolTipText = t("syntax.tip.${category.name.lowercase()}") }
            samples[category] = sample
            val swatch = JButton().apply {
                preferredSize = Dimension(56, 26)
                isOpaque = true
                addActionListener {
                    val chosen = ColorPicker.choose(this@SettingsDialog, category.title, spec().color) ?: return@addActionListener
                    store(category, spec().copy(color = chosen))
                }
            }
            swatches[category] = swatch
            val bold = styleButton(t("syntax.boldLetter"), Font.BOLD, t("syntax.bold")).apply { addActionListener { store(category, spec().copy(bold = isSelected)) } }
            val italic = styleButton(t("syntax.italicLetter"), Font.ITALIC, t("syntax.italic")).apply { addActionListener { store(category, spec().copy(italic = isSelected)) } }
            val underline = styleButton(t("syntax.underlineLetter"), Font.PLAIN, t("syntax.underline"), underline = true).apply { addActionListener { store(category, spec().copy(underline = isSelected)) } }
            bolds[category] = bold; italics[category] = italic; underlines[category] = underline
            val reset = JButton(Icons.action("rollback")).apply {
                putClientProperty("JButton.buttonType", "toolBarButton")
                toolTipText = t("hotkey.reset")
                preferredSize = Dimension(28, 26)
                isFocusable = false
                addActionListener { work.syntaxColors.remove(category.name); refresh() }
            }
            place(check, 0); place(sample, 1); place(reset, 2); place(swatch, 3); place(bold, 4); place(italic, 5); place(underline, 6, 1.0)
        }
        refresh()

        // шрифт: предпросмотр показывает выбранное сразу, до «OK»
        fun applyPreviewFont() {
            val font = EditorFont.create(editorFontFamily.selectedItem as? String ?: EditorFont.BUNDLED, (editorFontSize.value as Number).toInt())
            syntaxPreview.font = font
            (SwingUtilities.getAncestorOfClass(RTextScrollPane::class.java, syntaxPreview) as? RTextScrollPane)?.gutter?.lineNumberFont = EditorFont.gutter(font)
            refresh()
        }
        editorFontFamily.addActionListener { applyPreviewFont() }
        editorFontSize.addChangeListener { applyPreviewFont() }

        val words = javax.swing.JCheckBox(t("editor.occurrences")).apply { toolTipText = t("editor.occurrences.hint"); isSelected = work.editorOccurrences; addActionListener { work.editorOccurrences = isSelected } }
        val blocks = javax.swing.JCheckBox(t("editor.blocks")).apply { toolTipText = t("editor.blocks.hint"); isSelected = work.editorBlocks; addActionListener { work.editorBlocks = isSelected; syntaxPreview.repaint() } }
        val gridOn = javax.swing.JCheckBox(t("editor.grid")).apply { toolTipText = t("editor.grid.hint"); isSelected = work.indentGrid; addActionListener { work.indentGrid = isSelected; syntaxPreview.repaint() } }
        val gridStep = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(work.gridStep.coerceIn(0, 32), 0, 32, 1)).apply { addChangeListener { work.gridStep = (value as Number).toInt(); syntaxPreview.repaint() } }
        val gridAlpha = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(work.gridAlpha.coerceIn(0, 100), 0, 100, 1)).apply { addChangeListener { work.gridAlpha = (value as Number).toInt(); syntaxPreview.repaint() } }
        val gridStyle = javax.swing.JComboBox(GridStyle.entries.map { t(it.key) }.toTypedArray()).apply {
            selectedIndex = runCatching { GridStyle.valueOf(work.gridStyle) }.getOrDefault(GridStyle.SOLID).ordinal
            addActionListener { work.gridStyle = GridStyle.entries[selectedIndex].name; syntaxPreview.repaint() }
        }
        val formatterButton = JButton(Icons.large("format")).apply {
            putClientProperty("JButton.buttonType", "toolBarButton")
            toolTipText = t("settings.format.title")
            isFocusable = false
            addActionListener { editFormatterSettings() }
        }
        val fontRow = JPanel(BorderLayout()).apply {
            add(JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply { add(JLabel(t("editor.font"))); add(editorFontFamily); add(JLabel(t("editor.fontSize"))); add(editorFontSize) }, BorderLayout.WEST)
            add(formatterButton, BorderLayout.EAST)
        }

        // блок «Подсветка в тексте»: в строке галочка (если есть) и до двух цветов
        val inText = JPanel(GridBagLayout()).apply {
            border = BorderFactory.createCompoundBorder(BorderFactory.createTitledBorder(t("editor.inText")), BorderFactory.createEmptyBorder(2, 6, 2, 6))
        }
        var textRow = 0
        fun inTextRow(first: java.awt.Component, vararg colors: Pair<String, List<java.awt.Component>>) {
            var x = 0
            fun place(c: java.awt.Component, weight: Double = 0.0) =
                inText.add(c, GridBagConstraints().apply { gridx = x++; gridy = textRow; this.weightx = weight; anchor = GridBagConstraints.WEST; insets = Insets(2, 4, 2, 4) })
            place(first.also { it.preferredSize = Dimension(330, 26) })
            for ((label, controls) in colors) {
                // пустая подпись: компонент стоит в колонке подписей (под подписью соседней строки)
                if (label.isEmpty()) { controls.forEach { place(it) }; continue }
                place(JLabel(label))
                // органы управления одной группы (цвет и сброс) в одной ячейке, чтобы не расходились по колонкам других строк
                // минимальный размер равен предпочтительному: иначе при нехватке высоты ячейка сжимается и нижняя рамка полей обрезается
                place(JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply { isOpaque = false; controls.forEach { add(it) }; minimumSize = preferredSize })
            }
            x = 8 // распорка в последней колонке, общей для всех строк
            place(javax.swing.Box.createHorizontalGlue(), 1.0)
            textRow++
        }
        fun controls(label: String, get: () -> String, set: (String) -> Unit, default: String) =
            label to colorControls(label, get, { set(it); paintPreview() }, default)
        inTextRow(words, controls(t("editor.color.word"), { work.occurrenceColor }, { work.occurrenceColor = it }, DefaultEditorColors.WORD),
            controls(t("editor.color.literal"), { work.literalColor }, { work.literalColor = it }, DefaultEditorColors.LITERAL))
        inTextRow(JLabel(t("editor.currentLine")).apply { border = BorderFactory.createEmptyBorder(0, 4, 0, 0) },
            controls(t("editor.color.currentLine"), { work.currentLineColor }, { work.currentLineColor = it }, DefaultEditorColors.CURRENT_LINE),
            "" to listOf(blocks))

        val autoDelays = listOf(0) + (100..500 step 50)
        val autoChars = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(work.autoCompleteChars.coerceIn(1, 10), 1, 10, 1)).apply { addChangeListener { work.autoCompleteChars = (value as Number).toInt() } }
        val autoDelay = javax.swing.JComboBox(autoDelays.map { if (it == 0) t("editor.autoComplete.off") else "$it ${t("editor.autoComplete.ms")}" }.toTypedArray()).apply {
            toolTipText = t("editor.autoComplete.hint")
            selectedIndex = autoDelays.indexOfFirst { it >= work.autoCompleteDelay }.let { if (it < 0) autoDelays.size - 1 else it }
            addActionListener { work.autoCompleteDelay = autoDelays[selectedIndex]; autoChars.isEnabled = selectedIndex > 0 }
            autoChars.isEnabled = selectedIndex > 0
        }
        val fieldOrder = JComboBox(FieldOrder.entries.map { t(it.key) }.toTypedArray()).apply {
            toolTipText = t("editor.fieldOrder.hint")
            selectedIndex = FieldOrder.entries.indexOfFirst { it.name == work.fieldOrder }.coerceAtLeast(0)
            addActionListener { work.fieldOrder = FieldOrder.entries[selectedIndex].name }
        }
        // отдельный блок под «Подсветкой в тексте»
        val suggestions = JPanel(FlowLayout(FlowLayout.LEFT, 8, 2)).apply {
            border = BorderFactory.createCompoundBorder(BorderFactory.createTitledBorder(t("editor.suggestions")), BorderFactory.createEmptyBorder(2, 6, 6, 6))
            add(JLabel(t("editor.autoComplete")).apply { toolTipText = t("editor.autoComplete.hint") })
            add(autoDelay)
            add(JLabel(t("editor.autoComplete.chars")))
            add(autoChars)
            add(JLabel(t("editor.fieldOrder")).apply { toolTipText = t("editor.fieldOrder.hint"); border = BorderFactory.createEmptyBorder(0, 16, 0, 0) })
            add(fieldOrder)
        }

        val tabSpaces = javax.swing.JCheckBox(t("editor.tabSpaces")).apply { toolTipText = t("editor.tabSpaces.hint"); isSelected = work.tabAsSpaces; addActionListener { work.tabAsSpaces = isSelected } }
        val tabWidth = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(work.tabWidth.coerceIn(1, 16), 1, 16, 1)).apply { addChangeListener { work.tabWidth = (value as Number).toInt() } }
        val showTabs = javax.swing.JCheckBox(t("editor.showTabs")).apply { toolTipText = t("editor.showTabs.hint"); isSelected = work.showTabs; addActionListener { work.showTabs = isSelected } }
        inTextRow(tabSpaces, t("editor.tabWidth") to listOf(tabWidth), "" to listOf(showTabs))
        inTextRow(gridOn, t("editor.grid.step") to listOf(gridStep), t("editor.grid.alpha") to listOf(gridAlpha), t("editor.grid.style") to listOf(gridStyle))

        val resetAll = JButton(t("hotkey.resetAll")).apply { addActionListener { work.syntaxColors.clear(); refresh() } }
        // слева цвета групп, справа предпросмотр на всю высоту
        val colors = JPanel(BorderLayout(0, 4)).apply {
            // рамка того же цвета, что у предпросмотра справа, чтобы верхние и нижние границы совпадали
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(javax.swing.UIManager.getColor("Component.borderColor") ?: java.awt.Color.GRAY), BorderFactory.createEmptyBorder(6, 4, 6, 4),
            )
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 4, 0)).apply { add(resetAll) }, BorderLayout.NORTH)
            // список цветов прокручивается внутри блока, если окно низкое (на Windows с другим масштабом не помещался); при достаточной высоте виден целиком
            val list = JPanel(BorderLayout()).apply { add(grid, BorderLayout.NORTH) }
            add(JScrollPane(list, javax.swing.ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER).apply {
                border = null
                verticalScrollBar.unitIncrement = 16
                viewport.isOpaque = false
                isOpaque = false
                preferredSize = Dimension(list.preferredSize.width + verticalScrollBar.preferredSize.width, list.preferredSize.height)
            }, BorderLayout.CENTER)
        }
        val columns = JPanel(BorderLayout(12, 0)).apply {
            add(colors, BorderLayout.WEST)
            add(RTextScrollPane(syntaxPreview), BorderLayout.CENTER)
        }
        // рамки с заголовком (`TitledBorder`) рисуют линию с небольшим отступом от края компонента; блоки цветов и предпросмотра выравниваем по ней
        val line = titledLineInsets()
        columns.border = BorderFactory.createEmptyBorder(0, line.left, 2, line.right)
        val content = JPanel(BorderLayout(0, 0)).apply {
            add(JPanel(BorderLayout(0, 2)).apply {
                border = BorderFactory.createEmptyBorder(0, 0, 8, 0)
                add(fontRow, BorderLayout.NORTH)
                add(hint(t("editor.font.hint"), 800), BorderLayout.SOUTH)
            }, BorderLayout.NORTH)
            add(columns, BorderLayout.CENTER)
            // зазор между «Подсветкой в тексте» и «Подсказками» такой же, как между ними и блоком выше
            add(JPanel(BorderLayout(0, 0)).apply { add(inText, BorderLayout.NORTH); add(suggestions, BorderLayout.SOUTH) }, BorderLayout.SOUTH)
        }
        return JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(12, 12, 12, 12)
            add(content, BorderLayout.CENTER)
        }
    }

    /** Отступы линии рамки `TitledBorder` от краёв компонента (измеряются отрисовкой: зависят от внешнего вида и масштаба). */
    private fun titledLineInsets(): Insets {
        val size = 80
        val panel = JPanel().apply { border = BorderFactory.createTitledBorder("x"); setSize(size, size) }
        val img = java.awt.image.BufferedImage(size, size, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        panel.doLayout(); panel.paint(g); g.dispose()
        val bg = img.getRGB(size / 2, size / 2)
        val y = size / 2
        val left = (0 until size).firstOrNull { img.getRGB(it, y) != bg } ?: 0
        val right = (0 until size).firstOrNull { img.getRGB(size - 1 - it, y) != bg } ?: 0
        return Insets(0, left, 0, right)
    }

    private fun modifierName() = if (Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx == InputEvent.META_DOWN_MASK) "⌘" else "Ctrl"

    /** Группа настроек: подписи слева одной ширины [labelWidth], поля справа, пояснения под полями; [title] null: без рамки. */
    private fun settingsGroup(title: String?, labelWidth: Int, adaptive: Boolean = false, build: (row: (String, java.awt.Component, String?) -> Unit) -> Unit) = JPanel(GridBagLayout()).apply {
        // без заголовка: те же боковые отступы, что у рамки группы, чтобы поля стояли в одной колонке с соседними группами
        val frame = BorderFactory.createTitledBorder("x").getBorderInsets(this)
        border = if (title == null) BorderFactory.createEmptyBorder(4, frame.left + 8, 8, frame.right + 8)
        else BorderFactory.createCompoundBorder(BorderFactory.createTitledBorder(title), BorderFactory.createEmptyBorder(4, 8, 8, 8))
        var y = 0
        build { label, field, note ->
            add(JLabel(label).apply { preferredSize = Dimension(labelWidth, preferredSize.height) }, GridBagConstraints().apply { gridx = 0; gridy = y; anchor = GridBagConstraints.WEST; insets = Insets(6, 0, 6, 12) })
            add(field, GridBagConstraints().apply { gridx = 1; gridy = y; anchor = GridBagConstraints.WEST; fill = GridBagConstraints.HORIZONTAL; weightx = 1.0 })
            y++
            if (note != null) {
                if (adaptive) add(WrapHint(note), GridBagConstraints().apply { gridx = 1; gridy = y; anchor = GridBagConstraints.WEST; fill = GridBagConstraints.HORIZONTAL; weightx = 1.0 })
                else add(hint(note, 520), GridBagConstraints().apply { gridx = 1; gridy = y; anchor = GridBagConstraints.WEST })
                y++
            }
        }
    }

    /** Вкладка «Общие»: группы «Интерфейс», «Списки объектов», «История» и ожидание подключения; колонка подписей одной ширины. */
    private fun generalPanel() = JPanel(java.awt.BorderLayout()).apply {
        val listLabels = listModes.keys.map { t("settings.lists", it.title) }
        val labelWidth = (listOf(
            t("settings.language"), t("settings.uiFont"), t("settings.tabsPlacement"), t("settings.closeSide"), t("settings.runHistory"), t("settings.sqlHistory"), t("settings.connectTimeout"),
        ) + listLabels).maxOf { JLabel(it).preferredSize.width }
        val ui = settingsGroup(t("settings.group.ui"), labelWidth) { row ->
            row(t("settings.language"), language, t("settings.language.note"))
            row(t("settings.uiFont"), JPanel(java.awt.BorderLayout(8, 0)).apply { isOpaque = false; add(uiFontFamily, java.awt.BorderLayout.CENTER); add(JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply { isOpaque = false; add(JLabel(t("editor.fontSize"))); add(uiFontSize) }, java.awt.BorderLayout.EAST) }, t("settings.uiFont.note"))
            row(t("settings.tabsPlacement"), tabsPlacement, t("settings.tabsPlacement.note"))
            row(t("settings.closeSide"), closeSide, t("settings.closeSide.note"))
        }
        val lists = settingsGroup(t("settings.lists.title"), labelWidth) { row ->
            listModes.forEach { (kind, box) -> row(t("settings.lists", kind.title), box, null) }
            row("", JLabel(t("settings.lists.note")).apply { foreground = java.awt.Color.GRAY }, null)
        }
        val history = settingsGroup(t("settings.group.history"), labelWidth) { row ->
            row(t("settings.runHistory"), runHistory, t("settings.runHistory.note"))
            row(t("settings.sqlHistory"), sqlHistory, t("settings.sqlHistory.note"))
            row("", restoreWorkspace, t("settings.restoreWorkspace.note"))
        }
        val connection = settingsGroup(null, labelWidth) { row ->
            row(t("settings.connectTimeout"), connectTimeout, t("settings.connectTimeout.note"))
        }
        border = BorderFactory.createEmptyBorder(12, 12, 12, 12)
        add(JPanel().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
            add(ui); add(lists); add(history); add(connection)
        }, java.awt.BorderLayout.NORTH)
    }

    /** Вкладка «SFTP»: с какой стороны сервер, скрытые файлы и правила открытия файлов (с сервера и с этого компьютера). */
    private fun sftpPanel() = JPanel(java.awt.BorderLayout()).apply {
        val sftp = work.sftp
        val side = JComboBox(arrayOf(t("settings.sftp.serverLeft"), t("settings.sftp.serverRight"))).apply {
            selectedIndex = if (sftp.serverLeft) 0 else 1
            addActionListener { sftp.serverLeft = selectedIndex == 0 }
        }
        val parallel = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(sftp.parallel(), 1, SftpSettings.MAX_PARALLEL, 1)).apply {
            addChangeListener { sftp.parallelTransfers = value as Int }
        }
        val dirModes = listOf("none", "server", "local", "both")
        val remember = JComboBox(dirModes.map { t("settings.sftp.remember.$it") }.toTypedArray()).apply {
            selectedIndex = dirModes.indexOf(sftp.rememberDirs).coerceAtLeast(0)
            addActionListener { sftp.rememberDirs = dirModes[selectedIndex] }
        }
        val labelWidth = listOf(t("settings.sftp.side"), t("settings.sftp.parallel"), t("settings.sftp.remember"), t("settings.sftp.default")).maxOf { JLabel(it).preferredSize.width }
        val picker = ProgramPicker(sftp.defaultProgram, sftp.customProgram, {
            val chooser = FileChoosers.create("app").apply { fileSelectionMode = javax.swing.JFileChooser.FILES_AND_DIRECTORIES }
            FileChoosers.open(this@SettingsDialog, "app", chooser)?.absolutePath
        }) { value, remembered -> sftp.defaultProgram = value; sftp.customProgram = remembered }
        // по одной настройке в группе рамки не нужны: общий блок настроек, как на вкладке «Общие»
        val general = settingsGroup(null, labelWidth, true) { row ->
            row(t("settings.sftp.side"), side, t("settings.sftp.side.note"))
            row(t("settings.sftp.parallel"), JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { isOpaque = false; add(parallel) }, t("settings.sftp.parallel.note"))
            row(t("settings.sftp.remember"), remember, t("settings.sftp.remember.note"))
            row(t("settings.sftp.default"), picker, t("settings.sftp.default.note"))
        }
        fun programText(p: String) = when (p) { "" -> t("settings.sftp.builtin"); "system" -> t("settings.sftp.system"); else -> p }
        val model = object : javax.swing.table.DefaultTableModel(arrayOf(t("settings.sftp.types"), t("settings.sftp.program")), 0) {
            override fun isCellEditable(r: Int, c: Int) = false
        }
        fun fill() { model.rowCount = 0; sftp.openers.forEach { model.addRow(arrayOf(it.patterns, programText(it.program))) } }
        fill()
        val table = JTable(model).apply { selectionModel.selectionMode = javax.swing.ListSelectionModel.SINGLE_SELECTION; rowHeight = 24 }
        fun edit(index: Int?) {
            val result = editOpener(index?.let { sftp.openers[it] }) ?: return
            if (index == null) sftp.openers += result else sftp.openers[index] = result
            fill()
            table.selectionModel.setSelectionInterval((index ?: sftp.openers.lastIndex), (index ?: sftp.openers.lastIndex))
        }
        fun selectedIndex() = table.selectedRow.takeIf { it >= 0 }
        table.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) { if (e.clickCount == 2) selectedIndex()?.let { edit(it) } }
        })
        val bar = JPanel(FlowLayout(FlowLayout.LEFT, 4, 4)).apply {
            add(Ui.toolButton("add", t("action.add")) { edit(null) })
            add(Ui.toolButton("edit", t("action.edit")) { selectedIndex()?.let { edit(it) } })
            add(Ui.toolButton("delete", t("action.delete")) { selectedIndex()?.let { sftp.openers.removeAt(it); fill() } })
        }
        val rules = JPanel(java.awt.BorderLayout()).apply {
            border = BorderFactory.createCompoundBorder(BorderFactory.createTitledBorder(t("settings.sftp.group.rules")), BorderFactory.createEmptyBorder(4, 8, 8, 8))
            add(WrapHint(t("settings.sftp.open.note")), java.awt.BorderLayout.NORTH)
            // кнопки управления над таблицей, как в остальных блоках
            add(JPanel(java.awt.BorderLayout()).apply {
                add(bar, java.awt.BorderLayout.NORTH)
                add(JScrollPane(table).apply { preferredSize = Dimension(700, 260) }, java.awt.BorderLayout.CENTER)
            }, java.awt.BorderLayout.CENTER)
        }
        border = BorderFactory.createEmptyBorder(12, 12, 12, 12)
        add(general, java.awt.BorderLayout.NORTH)
        add(rules, java.awt.BorderLayout.CENTER)
    }

    /** Окно правила открытия: маски имён и чем открывать (встроенный редактор, программа системы или другая программа). */
    private fun editOpener(existing: FileOpener?): FileOpener? {
        val dialog = javax.swing.JDialog(this, t(if (existing == null) "settings.sftp.rule.add" else "settings.sftp.rule.edit"), true)
        val patterns = javax.swing.JTextField(existing?.patterns.orEmpty(), 34)
        val builtin = javax.swing.JRadioButton(t("settings.sftp.builtin"))
        val system = javax.swing.JRadioButton(t("settings.sftp.system"))
        val other = javax.swing.JRadioButton(t("settings.sftp.other"))
        javax.swing.ButtonGroup().apply { add(builtin); add(system); add(other) }
        val program = javax.swing.JTextField(if (existing != null && existing.program != "" && existing.program != "system") existing.program else "", 30)
        when (existing?.program) { null, "" -> builtin.isSelected = true; "system" -> system.isSelected = true; else -> other.isSelected = true }
        val choose = JButton(t("settings.sftp.choose")).apply {
            addActionListener {
                val chooser = FileChoosers.create("app").apply { fileSelectionMode = javax.swing.JFileChooser.FILES_AND_DIRECTORIES }
                FileChoosers.open(dialog, "app", chooser)?.let { program.text = it.absolutePath; other.isSelected = true }
            }
        }
        var result: FileOpener? = null
        val ok = JButton(t("common.ok")).apply {
            addActionListener {
                val ps = patterns.text.trim()
                if (ps.isEmpty()) { patterns.requestFocusInWindow(); return@addActionListener }
                val prog = when { builtin.isSelected -> ""; system.isSelected -> "system"; else -> program.text.trim() }
                if (other.isSelected && prog.isEmpty()) { program.requestFocusInWindow(); return@addActionListener }
                result = FileOpener(ps, prog); dialog.dispose()
            }
        }
        val cancel = JButton(t("common.cancel")).apply { addActionListener { dialog.dispose() } }
        val form = JPanel(GridBagLayout()).apply {
            border = BorderFactory.createEmptyBorder(12, 12, 4, 12)
            fun at(x: Int, y: Int, w: Int = 1) = GridBagConstraints().apply { gridx = x; gridy = y; gridwidth = w; anchor = GridBagConstraints.WEST; fill = GridBagConstraints.HORIZONTAL; insets = Insets(3, 3, 3, 3); weightx = if (x == 1 || w > 1) 1.0 else 0.0 }
            add(JLabel(t("settings.sftp.types")), at(0, 0)); add(patterns, at(1, 0, 2))
            add(hint(t("settings.sftp.types.note"), 460), at(1, 1, 2))
            add(builtin, at(0, 2, 3)); add(system, at(0, 3, 3))
            add(other, at(0, 4)); add(program, at(1, 4)); add(choose, at(2, 4))
        }
        dialog.contentPane.layout = BorderLayout()
        dialog.contentPane.add(form, BorderLayout.CENTER)
        dialog.contentPane.add(JPanel(FlowLayout(FlowLayout.RIGHT)).apply { add(ok); add(cancel) }, BorderLayout.SOUTH)
        dialog.rootPane.defaultButton = ok
        dialog.pack()
        dialog.setLocationRelativeTo(this)
        dialog.isVisible = true
        return result
    }

    /** Вкладка «Уведомления»: по роду цвет плашки и текста, жирность, время показа (во вкладке и в окне); общее место показа; образец обновляется сразу. */
    private fun noticesPanel() = JPanel(java.awt.BorderLayout()).apply {
        val labelWidth = listOf("settings.notice.look", "settings.notice.seconds", "settings.notice.sample", "settings.notice.posTab", "settings.notice.posWindow")
            .maxOf { JLabel(t(it)).preferredSize.width }
        val box = JPanel().apply { layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS) }
        fun positionBox(current: NoticePosition, set: (NoticePosition) -> Unit) =
            JComboBox(NoticePosition.entries.map { t("settings.notice.pos.${it.name}") }.toTypedArray()).apply {
                selectedIndex = current.ordinal
                addActionListener { set(NoticePosition.entries[selectedIndex]) }
            }
        // тестовые уведомления с несохранёнными настройками; плашки ложатся на содержимое этого окна
        val testTab by lazy { TabNotices(contentPane as javax.swing.JComponent, false, settings = { work.notices }) }
        val testWindow by lazy { TabNotices(contentPane as javax.swing.JComponent, true, settings = { work.notices }) }
        fun testButton(level: NoticeLevel, key: String, inWindow: Boolean) = JButton(t("settings.notice.test")).apply {
            addActionListener { (if (inWindow) testWindow else testTab).post(level, t("settings.notice.sample.$key"), true) }
        }
        fun placeBlock() = settingsGroup(t("settings.notice.place"), labelWidth) { row ->
            row(t("settings.notice.posTab"), positionBox(work.notices.position(false)) { work.notices.tabPosition = it.name }, null)
            row(t("settings.notice.posWindow"), positionBox(work.notices.position(true)) { work.notices.windowPosition = it.name }, t("settings.notice.window.note"))
        }
        box.add(placeBlock())
        for ((level, key) in listOf(NoticeLevel.SUCCESS to "success", NoticeLevel.WARNING to "warning", NoticeLevel.ERROR to "error")) {
            val style = work.notices.of(level)
            val preview = JLabel(t("settings.notice.sample.$key"), javax.swing.SwingConstants.CENTER).apply {
                isOpaque = true
                border = BorderFactory.createEmptyBorder(8, 16, 8, 16)
                preferredSize = Dimension(300, 36)
            }
            fun paint() {
                preview.background = DefaultEditorColors.parse(style.background, "#2E7D32")
                preview.foreground = DefaultEditorColors.parse(style.textColor, "#FFFFFF")
                preview.font = preview.font.deriveFont(if (style.bold) java.awt.Font.BOLD else java.awt.Font.PLAIN)
            }
            val defaults = NoticeSettings().of(level)
            val bold = javax.swing.JCheckBox(t("settings.notice.bold"), style.bold).apply { addActionListener { style.bold = isSelected; paint() } }
            fun spinner(get: () -> Int, set: (Int) -> Unit) = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(get().coerceIn(1, 120), 1, 120, 1)).apply {
                addChangeListener { set((value as Number).toInt()) }
            }
            val look = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
                isOpaque = false
                add(JLabel(t("settings.notice.background")))
                colorControls(t("settings.notice.background"), { style.background }, { style.background = it; paint() }, defaults.background).forEach { add(it) }
                add(javax.swing.Box.createHorizontalStrut(12))
                add(JLabel(t("settings.notice.text")))
                colorControls(t("settings.notice.text"), { style.textColor }, { style.textColor = it; paint() }, defaults.textColor).forEach { add(it) }
                add(javax.swing.Box.createHorizontalStrut(12))
                add(bold)
            }
            val times = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
                isOpaque = false
                add(JLabel(t("settings.notice.inTab"))); add(spinner({ style.seconds }) { style.seconds = it }); add(testButton(level, key, false))
                add(javax.swing.Box.createHorizontalStrut(12))
                add(JLabel(t("settings.notice.inWindow"))); add(spinner({ style.windowSeconds }) { style.windowSeconds = it }); add(testButton(level, key, true))
            }
            paint()
            box.add(settingsGroup(t("settings.notice.$key"), labelWidth) { row ->
                row(t("settings.notice.look"), look, null)
                row(t("settings.notice.seconds"), times, null)
                row(t("settings.notice.sample"), JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { isOpaque = false; add(preview) }, null)
            })
        }
        border = BorderFactory.createEmptyBorder(12, 12, 12, 12)
        add(javax.swing.JScrollPane(box).apply { border = null }, java.awt.BorderLayout.CENTER)
    }

    private fun gridPanel() = JPanel(java.awt.BorderLayout()).apply {
        // у обеих групп колонка подписей одной ширины, чтобы поля ввода стояли на одном уровне
        val labelWidth = listOf(
            "settings.fetchChunk", "settings.maxResultRows", "settings.grid.int", "settings.grid.dec", "settings.grid.dateTime",
            "settings.grid.date", "settings.grid.time", "settings.grid.stringWidth", "settings.grid.nullText", "settings.grid.nullColor", "settings.afterNoResult",
        ).maxOf { JLabel(t(it)).preferredSize.width }
        val reading = settingsGroup(t("settings.grid.reading"), labelWidth) { row ->
            row(t("settings.fetchChunk"), fetchChunk, t("settings.fetchChunk.note"))
            row(t("settings.maxResultRows"), maxResultRows, t("settings.maxResultRows.note"))
        }
        val look = settingsGroup(t("settings.grid.look"), labelWidth) { row ->
            row(t("settings.grid.int"), gInt, t("settings.grid.numberNote"))
            // шаблон и предел знаков в одной строке: шаблон задаёт минимум, предел режет «хвосты» чисел с плавающей точкой
            row(t("settings.grid.dec"), JPanel(java.awt.BorderLayout(8, 0)).apply {
                isOpaque = false
                add(gDec, java.awt.BorderLayout.CENTER)
                add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0)).apply {
                    isOpaque = false
                    add(JLabel(t("settings.grid.maxFraction")).apply { toolTipText = t("settings.grid.maxFraction.tip") })
                    add(gMaxFraction)
                }, java.awt.BorderLayout.EAST)
            }, null)
            row("", gUseScale, null)
            row(t("settings.grid.dateTime"), gDateTime, t("settings.grid.dateNote"))
            row(t("settings.grid.date"), gDate, null)
            row(t("settings.grid.time"), gTime, null)
            row(t("settings.grid.stringWidth"), gStringWidth, t("settings.grid.stringWidth.note"))
            row(t("settings.grid.nullText"), gNullText, null)
            row(t("settings.grid.nullColor"), gNullColorButton, null)
            row("", gNotNullBold, null)
        }
        val after = settingsGroup(null, labelWidth) { row ->
            row(t("settings.afterNoResult"), afterNoResult, t("settings.afterNoResult.note"))
        }
        border = BorderFactory.createEmptyBorder(12, 12, 12, 12)
        add(JPanel().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
            add(reading)
            add(look)
            add(after)
        }, java.awt.BorderLayout.NORTH)
    }

    private fun templatesPanel(): JPanel {
        table.apply {
            selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
            tableHeader.reorderingAllowed = false
            columnModel.getColumn(0).apply { minWidth = 28; maxWidth = 28 }
            setDefaultRenderer(String::class.java, object : DefaultTableCellRenderer() {
                override fun getTableCellRendererComponent(
                    table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int,
                ): java.awt.Component {
                    super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
                    val enabled = tableModel.items.getOrNull(row)?.enabled == true
                    font = table.font.deriveFont(if (enabled) Font.BOLD else Font.PLAIN)
                    return this
                }
            })
            selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) updateEditor() }
        }

        val add = JButton(t("settings.add")).apply { addActionListener { addTemplate() } }
        val change = JButton(t("settings.change")).apply { addActionListener { renameTemplate() } }
        val delete = JButton(t("settings.delete")).apply { addActionListener { deleteTemplate() } }
        val actions = JPanel(GridLayout(0, 1, 6, 6)).apply { add(add); add(change); add(delete) }

        val caseGroup = ButtonGroup()
        val casePanel = JPanel(GridLayout(0, 2, 6, 4)).apply {
            border = BorderFactory.createTitledBorder(t("settings.case"))
            caseButtons.forEach { (mode, button) ->
                caseGroup.add(button)
                add(button)
                button.addActionListener { if (!loading) selected?.caseMode = mode }
            }
        }
        val top = JPanel(BorderLayout(12, 0)).apply {
            add(actions, BorderLayout.WEST)
            add(casePanel, BorderLayout.CENTER)
        }

        val macros = JPanel(BorderLayout()).apply {
            add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 4)).apply {
                add(JLabel(t("settings.expansion")).apply { font = font.deriveFont(Font.BOLD) })
                add(macroButton(t("settings.macro.author"), "#author"))
                add(macroButton(t("settings.macro.time"), "#time"))
                add(macroButton(t("settings.macro.date"), "#date"))
            }, BorderLayout.WEST)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 4)).apply {
                add(Ui.iconButton("import-ibe", t("settings.importIbe"), null) { importTemplates() })
                add(Ui.iconButton("settings", t("settings.variables"), null) { editTemplateSettings() })
            }, BorderLayout.EAST)
        }
        expansion.document.addDocumentListener(object : DocumentListener {
            private fun changed() { if (!loading) selected?.expansion = expansion.text }
            override fun insertUpdate(e: DocumentEvent) = changed()
            override fun removeUpdate(e: DocumentEvent) = changed()
            override fun changedUpdate(e: DocumentEvent) = Unit
        })
        val hint = JLabel(t("settings.hint")).apply { foreground = java.awt.Color.GRAY; border = BorderFactory.createEmptyBorder(4, 4, 0, 4) }
        val editorPanel = JPanel(BorderLayout()).apply {
            add(macros, BorderLayout.NORTH)
            add(RTextScrollPane(expansion), BorderLayout.CENTER)
            add(hint, BorderLayout.SOUTH)
        }
        val right = JPanel(BorderLayout(0, 8)).apply {
            add(top, BorderLayout.NORTH)
            add(editorPanel, BorderLayout.CENTER)
        }

        val defaults = JButton(t("settings.defaults")).apply { addActionListener { resetDefaults() } }
        val left = JPanel(BorderLayout(0, 8)).apply {
            add(JScrollPane(table).apply { preferredSize = Dimension(240, 400) }, BorderLayout.CENTER)
            add(defaults, BorderLayout.SOUTH)
        }
        return JPanel(BorderLayout(12, 0)).apply {
            border = BorderFactory.createEmptyBorder(12, 12, 12, 12)
            add(left, BorderLayout.WEST)
            add(right, BorderLayout.CENTER)
        }
    }

    /** Настройки шаблонов: клавиша раскрытия и значения переменных (`#author`, `#date`, `#time`); «Отмена» возвращает прежнее. */
    private fun editTemplateSettings() {
        val before = Triple(author.text, tplDate.text, tplTime.text)
        val beforeKey = templateKey.selectedIndex
        val dialog = JDialog(this, t("settings.variables.title"), Dialog.ModalityType.APPLICATION_MODAL)
        val gray = java.awt.Color.GRAY
        val ok = JButton(t("common.ok"))

        val keyRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
            add(JLabel(t("settings.templateKey")))
            add(templateKey)
        }

        val vars = JPanel(GridBagLayout()).apply {
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createTitledBorder(t("settings.expansion")), BorderFactory.createEmptyBorder(4, 8, 8, 8),
            )
        }
        var y = 0
        val previews = mutableListOf<() -> Boolean>()
        fun row(label: String, variable: String, field: JTextField, date: Boolean?) {
            vars.add(JLabel(label), GridBagConstraints().apply { gridx = 0; gridy = y; anchor = GridBagConstraints.WEST; insets = Insets(6, 0, 2, 16) })
            vars.add(
                JLabel(variable).apply { font = Font(Font.MONOSPACED, Font.PLAIN, font.size); foreground = gray },
                GridBagConstraints().apply { gridx = 1; gridy = y; anchor = GridBagConstraints.WEST; insets = Insets(6, 0, 2, 16) },
            )
            vars.add(field, GridBagConstraints().apply { gridx = 2; gridy = y; fill = GridBagConstraints.HORIZONTAL; weightx = 1.0; insets = Insets(6, 0, 2, 0) })
            y++
            val note = JLabel(" ").apply { foreground = gray }
            vars.add(note, GridBagConstraints().apply { gridx = 2; gridy = y; anchor = GridBagConstraints.WEST })
            y++
            if (date != null) {
                val update = {
                    val example = TemplateFormats.preview(field.text.trim(), date)
                    note.text = if (example != null) t("settings.var.example", example) else t("settings.var.invalid")
                    note.foreground = if (example != null) gray else java.awt.Color(0xE53935)
                    field.putClientProperty("JComponent.outline", if (example != null) null else "error")
                    example != null
                }
                field.document.addDocumentListener(object : DocumentListener {
                    private fun changed() { ok.isEnabled = previews.all { it() } }
                    override fun insertUpdate(e: DocumentEvent) = changed()
                    override fun removeUpdate(e: DocumentEvent) = changed()
                    override fun changedUpdate(e: DocumentEvent) = Unit
                })
                previews += update
                update()
            } else {
                note.text = t("settings.author.note")
            }
        }
        row(t("settings.author"), "#author", author, null)
        row(t("settings.var.date"), "#date", tplDate, true)
        row(t("settings.var.time"), "#time", tplTime, false)

        val help = JButton(t("settings.var.help.button")).apply { addActionListener { showFormatHelp(dialog) } }
        val cancel = JButton(t("common.cancel"))
        ok.addActionListener { dialog.dispose() }
        var accepted = false
        ok.addActionListener { accepted = true }
        cancel.addActionListener { dialog.dispose() }
        val buttons = JPanel(BorderLayout()).apply {
            add(help, BorderLayout.WEST)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply { add(cancel); add(ok) }, BorderLayout.EAST)
        }
        dialog.contentPane = JPanel(BorderLayout(0, 12)).apply {
            border = BorderFactory.createEmptyBorder(16, 16, 12, 16)
            add(keyRow, BorderLayout.NORTH)
            add(vars, BorderLayout.CENTER)
            add(buttons, BorderLayout.SOUTH)
        }
        dialog.rootPane.defaultButton = ok
        dialog.pack()
        dialog.setLocationRelativeTo(this)
        // выполнится уже внутри цикла модального окна: окно сразу наверх и фокус в первое поле (в оконном режиме macOS окно мигало)
        javax.swing.SwingUtilities.invokeLater { dialog.toFront(); author.requestFocusInWindow() }
        dialog.isVisible = true
        if (!accepted) {
            author.text = before.first; tplDate.text = before.second; tplTime.text = before.third
            templateKey.selectedIndex = beforeKey
        }
    }

    private fun showFormatHelp(owner: java.awt.Window) {
        val pane = javax.swing.JEditorPane("text/html", t("settings.var.help")).apply {
            isEditable = false
            border = BorderFactory.createEmptyBorder(8, 8, 8, 8)
        }
        val d = JDialog(owner, t("settings.var.help.title"), Dialog.ModalityType.APPLICATION_MODAL)
        val close = JButton(t("common.close")).apply { addActionListener { d.dispose() } }
        d.contentPane = JPanel(BorderLayout(0, 8)).apply {
            border = BorderFactory.createEmptyBorder(8, 8, 8, 8)
            add(JScrollPane(pane).apply { preferredSize = Dimension(560, 460) }, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0)).apply { add(close) }, BorderLayout.SOUTH)
        }
        d.rootPane.defaultButton = close
        d.pack()
        d.setLocationRelativeTo(owner)
        d.isVisible = true
    }

    private fun macroButton(text: String, macro: String) = JButton(text).apply {
        addActionListener {
            if (selected != null) {
                expansion.replaceSelection(macro)
                expansion.requestFocusInWindow()
            }
        }
    }

    private fun updateEditor() {
        loading = true
        val tpl = selected
        expansion.isEnabled = tpl != null
        expansion.text = tpl?.expansion ?: ""
        expansion.caretPosition = 0
        caseButtons.forEach { (mode, button) -> button.isSelected = tpl?.caseMode == mode; button.isEnabled = tpl != null }
        loading = false
    }

    private fun askName(initial: String): String? {
        while (true) {
            val name = JOptionPane.showInputDialog(this, t("settings.name.prompt"), initial)?.trim() ?: return null
            when {
                !templateName.matches(name) -> JOptionPane.showMessageDialog(this, t("settings.name.invalid"), t("common.error"), JOptionPane.ERROR_MESSAGE)
                tableModel.items.any { it.name.equals(name, true) && !it.name.equals(initial, true) } ->
                    JOptionPane.showMessageDialog(this, t("settings.name.exists", name), t("common.error"), JOptionPane.ERROR_MESSAGE)
                else -> return name
            }
        }
    }

    private fun select(tpl: Template) {
        val row = tableModel.items.indexOf(tpl)
        if (row >= 0) table.setRowSelectionInterval(row, row)
    }

    private fun addTemplate() {
        val name = askName("") ?: return
        val tpl = Template(name, "")
        work.templates += tpl
        tableModel.refresh()
        select(tpl)
        expansion.requestFocusInWindow()
    }

    private fun renameTemplate() {
        val tpl = selected ?: return
        val name = askName(tpl.name) ?: return
        tpl.name = name
        tableModel.refresh()
        select(tpl)
    }

    /** Перенос клавиатурных шаблонов из IBExpert: выбранные добавляются в редактируемый список (одноимённые заменяются), «ОК» сохраняет. */
    private fun importTemplates() {
        val dialog = IbeImportDialog(this, IbeImportDialog.Mode.TEMPLATES, emptyList(), work.templates)
        dialog.isVisible = true
        val picked = dialog.result?.templates?.takeIf { it.isNotEmpty() } ?: return
        for (tpl in picked) {
            val i = work.templates.indexOfFirst { it.name.equals(tpl.name, true) }
            if (i >= 0) work.templates[i] = tpl else work.templates += tpl
        }
        tableModel.refresh()
        select(work.templates.first { it.name.equals(picked.first().name, true) })
    }

    private fun deleteTemplate() {
        val tpl = selected ?: return
        val ok = JOptionPane.showConfirmDialog(this, t("settings.delete.confirm", tpl.name), t("settings.delete"), JOptionPane.OK_CANCEL_OPTION)
        if (ok != JOptionPane.OK_OPTION) return
        val row = table.selectedRow
        work.templates.remove(tpl)
        tableModel.refresh()
        if (tableModel.rowCount > 0) table.setRowSelectionInterval(0, minOf(row, tableModel.rowCount - 1)) else updateEditor()
    }

    private fun resetDefaults() {
        val ok = JOptionPane.showConfirmDialog(this, t("settings.defaults.confirm"), t("settings.defaults"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE)
        if (ok != JOptionPane.OK_OPTION) return
        work.templates.clear()
        work.templates.addAll(DefaultTemplates.create())
        tableModel.refresh()
        if (tableModel.rowCount > 0) table.setRowSelectionInterval(0, 0) else updateEditor()
    }

    private fun save() {
        work.language = I18n.languages[language.selectedIndex].first
        work.uiFontFamily = (uiFontFamily.selectedItem as? UiFontItem)?.family ?: UiFont.BUNDLED
        work.uiFontSize = (uiFontSize.value as Number).toInt()
        work.author = author.text.trim()
        work.editorFontFamily = editorFontFamily.selectedItem as? String ?: EditorFont.BUNDLED
        work.editorFontSize = (editorFontSize.value as Number).toInt()
        work.templateDateFormat = tplDate.text.trim().ifEmpty { "dd.MM.yyyy" }
        work.templateTimeFormat = tplTime.text.trim().ifEmpty { "HH:mm:ss" }
        work.templateKey = keyNames[templateKey.selectedIndex].first
        work.runHistorySize = (runHistory.value as Number).toInt()
        work.sqlHistorySize = (sqlHistory.value as Number).toInt()
        work.fetchChunk = (fetchChunk.value as Number).toInt()
        work.maxResultRows = (maxResultRows.value as Number).toInt()
        work.connectTimeoutSeconds = (connectTimeout.value as Number).toInt()
        work.formatIndent = (formatIndent.value as Number).toInt()
        work.formatKeywords = TextCase.entries[formatKeywords.selectedIndex].name
        work.formatTypes = TextCase.entries[formatTypes.selectedIndex].name
        work.formatFunctions = TextCase.entries[formatFunctions.selectedIndex].name
        work.formatConstants = TextCase.entries[formatConstants.selectedIndex].name
        work.formatObjects = TextCase.entries[formatObjects.selectedIndex].name
        work.restoreWorkspace = restoreWorkspace.isSelected
        work.afterNoResult = AfterNoResult.entries[afterNoResult.selectedIndex].name
        listModes.forEach { (kind, box) -> work.objectLists[kind.name] = box.selectedIndex == 1 }
        work.grid = GridSettings(
            gInt.text.trim(), gDec.text.trim(), gUseScale.isSelected, gDateTime.text.trim(), gDate.text.trim(), gTime.text.trim(),
            (gStringWidth.value as Number).toInt(), gNullText.text, DefaultEditorColors.encode(gNullColor), gNotNullBold.isSelected,
            (gMaxFraction.value as Number).toInt(),
        )
        work.tabsPlacement = TabsPlacement.entries[tabsPlacement.selectedIndex].name
        work.closeSide = CloseSide.entries[closeSide.selectedIndex].name
        val languageChanged = work.language != SettingsStore.current.language ||
            work.uiFontFamily != SettingsStore.current.uiFontFamily || work.uiFontSize != SettingsStore.current.uiFontSize
        try {
            SettingsStore.apply(work)
        } catch (e: Exception) {
            JOptionPane.showMessageDialog(this, t("settings.saveFailed", e.message), t("common.error"), JOptionPane.ERROR_MESSAGE)
            return
        }
        dispose()
        if (languageChanged) JOptionPane.showMessageDialog(frame, t("settings.restart"), t("settings.title"), JOptionPane.INFORMATION_MESSAGE)
    }

    /** Таблица шаблонов: флажок включения и имя; строки отсортированы по имени. */
    private inner class TemplatesModel : AbstractTableModel() {
        var items: List<Template> = sorted()

        private fun sorted() = work.templates.sortedBy { it.name.lowercase() }

        fun refresh() {
            items = sorted()
            fireTableDataChanged()
        }

        override fun getRowCount() = items.size
        override fun getColumnCount() = 2
        override fun getColumnName(column: Int) = if (column == 0) "" else t("settings.templates")
        override fun getColumnClass(columnIndex: Int): Class<*> = if (columnIndex == 0) Boolean::class.javaObjectType else String::class.java
        override fun isCellEditable(rowIndex: Int, columnIndex: Int) = columnIndex == 0
        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any = items[rowIndex].let { if (columnIndex == 0) it.enabled else it.name.uppercase() }

        override fun setValueAt(aValue: Any?, rowIndex: Int, columnIndex: Int) {
            if (columnIndex == 0) {
                items[rowIndex].enabled = aValue as Boolean
                fireTableRowsUpdated(rowIndex, rowIndex)
            }
        }
    }
}
