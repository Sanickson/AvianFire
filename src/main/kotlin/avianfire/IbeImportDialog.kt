package avianfire

import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Component
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JScrollPane
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.JTree
import javax.swing.SwingWorker
import javax.swing.table.DefaultTableModel
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreeCellRenderer

/** Выбранное для переноса из IBExpert: записи реестра (папки без выбранного содержимого отброшены) и шаблоны (одноимённые заменяют существующие). */
class IbeSelection(val items: List<Entry>, val templates: List<Template>)

/**
 * Окно переноса настроек из User Database IBExpert: сначала откуда читать (сервер или файл), затем список с галочками: баз (с папками) или
 * клавиатурных шаблонов, по [Mode]; то, что уже есть, по умолчанию не отмечено. Базы переносятся из окна «Базы данных», шаблоны из настроек.
 */
class IbeImportDialog(owner: java.awt.Window?, private val mode: Mode, private val existing: List<DbEntry>, private val existingTemplates: List<Template>) :
    JDialog(Ui.modalOwner(owner), t(if (mode == Mode.DATABASES) "ibe.title.db" else "ibe.title.templates"), ModalityType.APPLICATION_MODAL) {

    enum class Mode { DATABASES, TEMPLATES }

    var result: IbeSelection? = null
        private set

    private class Item(val entry: Entry, var checked: Boolean, val exists: Boolean) {
        override fun toString() = entry.toString()
    }

    private val cards = CardLayout()
    private val body = JPanel(cards)

    private val form = ConnectionForm({ this }, showCharset = false)
    private val textCharset = JComboBox(ConnectionForm.CONNECTION_CHARSETS.filter { it != "NONE" }.toTypedArray()).apply { isEditable = true; selectedItem = "WIN1251" }
    /** Текст с переносом, ширину не диктует (в отличие от метки с HTML): длинная ошибка не должна сжимать поля формы. */
    private fun note(rows: Int) = object : javax.swing.JTextArea(rows, 1) {
        // высота по числу строк, а не по тексту: иначе при упаковке окна (ширина ещё мала) блок получал бы высоту многих строк
        override fun getPreferredSize() = java.awt.Dimension(1, rows * getFontMetrics(font).height + 2)
    }.apply {
        lineWrap = true; wrapStyleWord = true; isEditable = false; isOpaque = false; isFocusable = false
        border = null; font = JLabel().font
    }
    private val message = note(4).apply { text = "" }
    private val dbMode = javax.swing.JRadioButton(t("ibe.mode.db"), true)
    private val fileMode = javax.swing.JRadioButton(t("ibe.mode.file"), false)
    /** Путь к файлу: пусто, пока не выбран; кнопка «Найти» кладёт сюда найденные файлы. */
    private val fileBox = JComboBox<String>().apply { isEditable = true; selectedItem = "" }
    /** Кодировка текста стоит в строке выбранного режима: под одной подписью с остальными полями формы режима, а не отдельной колонкой. */
    private val charsetInDb = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0))
    private val charsetInFile = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0))
    private val sourceCards = CardLayout()
    private val source = JPanel(sourceCards)
    private val read = JButton(t("ibe.read"))

    private val rootNode = DefaultMutableTreeNode()
    private val tree = JTree(DefaultTreeModel(rootNode))
    private val templatesModel = object : DefaultTableModel(arrayOf(" ", t("ibe.col.name"), t("ibe.col.text"), t("ibe.col.note")), 0) {
        override fun getColumnClass(c: Int): Class<*> = if (c == 0) Boolean::class.javaObjectType else String::class.java
        override fun isCellEditable(r: Int, c: Int) = c == 0
    }
    private val found = JLabel()
    private val back = JButton(t("ibe.back"))
    private val importButton = JButton(t("ibe.import"))
    private val cancel = JButton(t("common.cancel"))
    private var loaded: IbeData? = null

    init {
        body.add(connectionCard(), "connect")
        body.add(selectionCard(), "select")
        val buttons = JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(6, 16, 12, 16)
            add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { add(form.testButton); add(back) }, BorderLayout.WEST)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply { add(cancel); add(read); add(importButton) }, BorderLayout.EAST)
        }
        contentPane.layout = BorderLayout()
        contentPane.add(body, BorderLayout.CENTER)
        contentPane.add(buttons, BorderLayout.SOUTH)
        cancel.addActionListener { dispose() }
        read.addActionListener { readSource() }
        back.addActionListener { showCard("connect") }
        importButton.addActionListener { accept() }
        form.testButton.addActionListener { form.test { text, color -> message.foreground = color; message.text = text } }
        javax.swing.ButtonGroup().apply { add(dbMode); add(fileMode) }
        for (r in listOf(dbMode, fileMode)) r.addActionListener { showMode() }
        showMode()
        rootPane.registerKeyboardAction({ dispose() }, javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), JComponent.WHEN_IN_FOCUSED_WINDOW)
        defaultCloseOperation = DISPOSE_ON_CLOSE
        showCard("connect")
        updateButtons()
        pack()
        setSize(maxOf(width, 720), 520)
        setLocationRelativeTo(owner)
    }

    private fun showCard(name: String) {
        cards.show(body, name)
        val select = name == "select"
        onSelectCard = select
        read.isVisible = !select
        back.isVisible = select
        importButton.isVisible = select
        rootPane.defaultButton = if (select) importButton else read
        updateButtons()
    }

    private fun showMode() {
        val file = fileMode.isSelected
        sourceCards.show(source, if (file) "file" else "db")
        (if (file) charsetInFile else charsetInDb).add(textCharset)
        message.text = ""
        updateButtons()
        source.revalidate(); source.repaint()
    }

    private var onSelectCard = false
    private fun updateButtons() {
        form.testButton.isVisible = !onSelectCard && dbMode.isSelected
    }

    private fun connectionCard(): JComponent {
        val p = JPanel(GridBagLayout()).apply { border = BorderFactory.createEmptyBorder(16, 16, 8, 16) }
        var row = 0
        fun add(c: Component, weighty: Double = 0.0, top: Int = 0) = p.add(c, GridBagConstraints().apply {
            gridy = row++; weightx = 1.0; this.weighty = weighty; fill = GridBagConstraints.HORIZONTAL; anchor = GridBagConstraints.NORTH; insets = Insets(top, 0, 0, 0)
        })
        add(note(3).apply { text = t("ibe.intro", t(if (mode == Mode.DATABASES) "ibe.what.db" else "ibe.what.templates")) })
        // панель собирается отдельно: внутри apply вызов add попал бы в локальную функцию add формы, а не в панель
        val modes = JPanel().also { it.layout = javax.swing.BoxLayout(it, javax.swing.BoxLayout.X_AXIS) }
        modes.add(dbMode); modes.add(javax.swing.Box.createHorizontalStrut(16)); modes.add(fileMode); modes.add(javax.swing.Box.createHorizontalGlue())
        add(modes, top = 12)
        form.addRow(t("ibe.textCharset"), charsetInDb)
        source.add(fileCard(), "file")
        source.add(form.panel, "db")
        add(source, top = 8)
        add(message, weighty = 1.0, top = 8)
        return p
    }

    /** Режим «Файл»: путь к IBEXPERT.UDB (найденные в обычных местах уже в списке), выбор файла и подсказка, где его искать. */
    private fun fileCard(): JComponent {
        val browse = JButton(t("action.browse")).apply {
            addActionListener {
                val chooser = FileChoosers.create("udb").apply {
                    dialogTitle = t("ibe.file")
                    fileFilter = javax.swing.filechooser.FileNameExtensionFilter(t("ibe.file.filter"), "udb", "fdb", "gdb")
                    fileBox.selectedItem?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { selectedFile = java.io.File(it) }
                }
                FileChoosers.open(this@IbeImportDialog, "udb", chooser)?.let { fileBox.selectedItem = it.absolutePath }
            }
        }
        val find = JButton(t("ibe.find")).apply { toolTipText = t("ibe.find.tip"); addActionListener { findFiles() } }
        val card = JPanel(GridBagLayout())
        card.add(JLabel(t("ibe.file")), GridBagConstraints().apply { gridx = 0; gridy = 0; anchor = GridBagConstraints.WEST; insets = Insets(0, 0, 0, 12) })
        card.add(fileBox, GridBagConstraints().apply { gridx = 1; gridy = 0; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL })
        card.add(browse, GridBagConstraints().apply { gridx = 2; gridy = 0; insets = Insets(0, 6, 0, 0) })
        card.add(find, GridBagConstraints().apply { gridx = 3; gridy = 0; insets = Insets(0, 6, 0, 0) })
        card.add(JLabel(t("ibe.textCharset")), GridBagConstraints().apply { gridx = 0; gridy = 1; anchor = GridBagConstraints.WEST; insets = Insets(8, 0, 0, 12) })
        card.add(charsetInFile, GridBagConstraints().apply { gridx = 1; gridy = 1; gridwidth = 3; anchor = GridBagConstraints.WEST; insets = Insets(8, 0, 0, 0) })
        card.add(note(5).apply { text = t("ibe.file.where"); foreground = Color.GRAY }, GridBagConstraints().apply {
            gridx = 0; gridy = 2; gridwidth = 4; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; insets = Insets(12, 0, 0, 0)
        })
        return card
    }

    /** Кнопка «Найти»: ищет IBEXPERT.UDB в обычных местах ([IbeImport.defaultFiles]); найденное попадает в список пути. */
    private fun findFiles() {
        val found = IbeImport.defaultFiles().map { it.toString() }
        fileBox.removeAllItems()
        found.forEach { fileBox.addItem(it) }
        if (found.isEmpty()) {
            fileBox.selectedItem = ""
            message.foreground = Color.GRAY
            message.text = t("ibe.find.none")
            return
        }
        fileBox.selectedItem = found.first()
        message.foreground = Color(0x2E7D32)
        message.text = t("ibe.find.found", found.size)
        if (found.size > 1) fileBox.showPopup()
    }

    private fun selectionCard(): JComponent {
        tree.apply {
            isRootVisible = false
            showsRootHandles = true
            rowHeight = 26
            cellRenderer = CheckRenderer()
            addMouseListener(object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    val p = getPathForLocation(e.x, e.y) ?: return
                    val bounds = getPathBounds(p) ?: return
                    if (e.x > bounds.x + 24) return // только по самой галочке
                    toggle(p.lastPathComponent as DefaultMutableTreeNode)
                    repaint()
                }
            })
        }
        val table = JTable(templatesModel).apply {
            rowHeight = 24
            // сортировка по щелчку на заголовок; галочки и выбор читаются по строкам модели, порядок на экране им не мешает
            autoCreateRowSorter = true
            columnModel.getColumn(0).apply { preferredWidth = 28; maxWidth = 28 }
            columnModel.getColumn(1).preferredWidth = 120
            columnModel.getColumn(2).preferredWidth = 300
            columnModel.getColumn(3).preferredWidth = 260
        }
        // над списком: сколько найдено и «отметить все», «снять все»
        val header = JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(0, 0, 8, 0)
            add(found, BorderLayout.WEST)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply {
                add(JButton(t("ibe.checkAll")).apply { addActionListener { checkAll(true) } })
                add(JButton(t("ibe.uncheckAll")).apply { addActionListener { checkAll(false) } })
            }, BorderLayout.EAST)
        }
        val list = JScrollPane(if (mode == Mode.DATABASES) tree else table)
        return JPanel(BorderLayout()).apply { border = BorderFactory.createEmptyBorder(12, 16, 0, 16); add(header, BorderLayout.NORTH); add(list, BorderLayout.CENTER) }
    }

    /** Отмечает или снимает все пункты списка: базы или шаблоны. */
    private fun checkAll(value: Boolean) {
        if (mode == Mode.DATABASES) {
            leaves(rootNode).forEach { it.checked = value }
            tree.repaint()
        } else {
            for (i in 0 until templatesModel.rowCount) templatesModel.setValueAt(value, i, 0)
        }
    }

    private fun leaves(node: DefaultMutableTreeNode): List<Item> =
        node.depthFirstEnumeration().toList().map { (it as DefaultMutableTreeNode).userObject }.filterIsInstance<Item>().filter { it.entry is DbEntry }

    private fun toggle(node: DefaultMutableTreeNode) {
        val all = leaves(node)
        val target = all.none { it.checked }
        all.forEach { it.checked = target }
    }

    private inner class CheckRenderer : TreeCellRenderer {
        private val check = JCheckBox().apply { isOpaque = false }
        private val label = JLabel()
        // GridBagLayout центрирует содержимое по высоте строки, FlowLayout прижал бы его к верху (галочка выше стрелки раскрытия)
        private val panel = JPanel(GridBagLayout()).apply {
            isOpaque = false
            add(check, GridBagConstraints().apply { gridx = 0; insets = Insets(0, 0, 0, 4) })
            add(label, GridBagConstraints().apply { gridx = 1; weightx = 1.0; anchor = GridBagConstraints.WEST })
        }

        override fun getTreeCellRendererComponent(tr: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, focus: Boolean): Component {
            val node = value as DefaultMutableTreeNode
            val item = node.userObject as? Item
            val all = leaves(node)
            check.isSelected = all.any { it.checked }
            label.text = (item?.entry?.toString() ?: "") + if (item?.exists == true) "  (${t("ibe.exists")})" else ""
            label.icon = if (item?.entry is FolderEntry) javax.swing.UIManager.getIcon(if (expanded) "Tree.openIcon" else "Tree.closedIcon") else null
            label.foreground = when {
                selected -> javax.swing.UIManager.getColor("Tree.selectionForeground")
                item?.exists == true -> Color.GRAY
                else -> tr.foreground
            }
            return panel
        }
    }

    private fun readSource() {
        val charset = IbeImport.charsetOf(textCharset.selectedItem.toString()) ?: run { fail(t("ibe.badCharset")); return }
        val job: () -> IbeData
        if (fileMode.isSelected) {
            val file = java.nio.file.Paths.get(fileBox.selectedItem?.toString()?.trim()?.trim('"').orEmpty().ifEmpty { "." })
            if (!java.nio.file.Files.isRegularFile(file)) { fail(t("ibe.file.missing")); return }
            job = { IbeImport.readFile(file, charset) }
        } else {
            if (!form.hasPath()) { fail(t("db.pathRequired")); return }
            // соединение без перекодировки: текст читается байтами и разбирается в выбранной кодировке
            val profile = form.profile().copy(charset = "NONE")
            job = { IbeImport.read(profile, charset) }
        }
        read.isEnabled = false
        message.foreground = Color.GRAY
        message.text = t("ibe.reading")
        object : SwingWorker<IbeData, Unit>() {
            override fun doInBackground() = job()
            override fun done() {
                read.isEnabled = true
                try { show(get()) } catch (e: Exception) {
                    val text = (e.cause ?: e).message?.lineSequence()?.firstOrNull { it.isNotBlank() } ?: e.toString()
                    fail(if (fileMode.isSelected) text else text + "  " + t("ibe.hint"))
                }
            }
        }.execute()
    }

    internal fun fail(text: String) {
        message.foreground = Color(0xD93025)
        message.text = text
    }

    internal fun show(data: IbeData) {
        loaded = data
        fun node(e: Entry): DefaultMutableTreeNode {
            val exists = e is DbEntry && existing.any { IbeImport.sameDatabase(it, e) }
            return DefaultMutableTreeNode(Item(e, e is DbEntry && !exists, exists)).also { n -> (e as? FolderEntry)?.children?.forEach { n.add(node(it)) } }
        }
        rootNode.removeAllChildren()
        data.registry.forEach { rootNode.add(node(it)) }
        (tree.model as DefaultTreeModel).reload()
        for (i in 0 until tree.rowCount) tree.expandRow(i)
        templatesModel.rowCount = 0
        for (tpl in data.templates) {
            // сокращения шаблонов не зависят от регистра (в IBExpert «DCL», у нас «dcl»)
            val same = existingTemplates.firstOrNull { it.name.equals(tpl.name, true) }
            val note = listOfNotNull(
                same?.let { if (it.expansion == tpl.expansion) t("ibe.templateSame") else t("ibe.templateReplaced") },
                if (!tpl.enabled) t("ibe.templateDisabled") else null,
            ).joinToString("; ")
            // по умолчанию отмечены только новые и включённые в IBExpert
            templatesModel.addRow(arrayOf<Any>(same == null && tpl.enabled, tpl.name, tpl.expansion.replace("\n", " ¶ "), note))
        }
        found.text = if (mode == Mode.DATABASES) t("ibe.found.db", leaves(rootNode).size) else t("ibe.found.templates", data.templates.size)
        message.text = ""
        showCard("select")
    }

    private fun accept() {
        val data = loaded ?: return
        fun pick(node: DefaultMutableTreeNode): List<Entry> = node.children().toList().mapNotNull { child ->
            val c = child as DefaultMutableTreeNode
            val item = c.userObject as Item
            when (val e = item.entry) {
                is DbEntry -> if (item.checked) e else null
                is FolderEntry -> pick(c).takeIf { it.isNotEmpty() }?.let { FolderEntry(e.name, it.toMutableList(), e.expanded) }
            }
        }
        val templates = if (mode == Mode.TEMPLATES) data.templates.filterIndexed { i, _ -> templatesModel.getValueAt(i, 0) == true } else emptyList()
        val items = if (mode == Mode.DATABASES) pick(rootNode) else emptyList()
        if (items.isEmpty() && templates.isEmpty()) { dispose(); return }
        result = IbeSelection(items, templates)
        dispose()
    }
}
