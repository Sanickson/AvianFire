package avianfire

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import org.fife.ui.rtextarea.RTextScrollPane
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.BorderFactory
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTextField
import javax.swing.JTree
import javax.swing.SwingUtilities
import javax.swing.SwingWorker
import javax.swing.WindowConstants
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreeCellRenderer
import javax.swing.tree.TreePath

/** Выбор для сравнения: эталон ([source]), база, которую приводят к нему ([target]), и что сравнивать. */
class CompareRequest(val source: DbEntry, val target: DbEntry, val options: CompareOptions)

/** Диалог «Сравнение схем»: две базы из реестра (подключать их заранее не нужно), обмен местами, объекты для сравнения. */
object CompareDialog {
    /** Виды объектов, которые приложение пока не сравнивает: показываются выключенными, чтобы было видно, чего не хватает. */
    private val unsupported = listOf(t("compare.charsets"))

    /** [pick] открывает окно выбора базы из реестра (с регистрацией и свойствами) и возвращает выбранную запись. */
    fun show(owner: Component?, connected: Set<DbEntry>, initialSource: DbEntry?, pick: (java.awt.Window?, DbEntry?) -> DbEntry?): CompareRequest? {
        var sourceEntry: DbEntry? = initialSource
        var targetEntry: DbEntry? = null
        fun describe(e: DbEntry?) = e?.let { "${it.name}  —  ${it.address}/${it.path}" + if (it in connected) "   ● ${t("compare.connected")}" else "" } ?: t("compare.notChosen")
        val sourceField = JTextField().apply { isEditable = false }
        val targetField = JTextField().apply { isEditable = false }
        fun refresh() { sourceField.text = describe(sourceEntry); targetField.text = describe(targetEntry) }
        refresh()
        lateinit var dialog: JDialog
        val pickSource = JButton(t("compare.pick")).apply { addActionListener { pick(dialog, sourceEntry)?.let { sourceEntry = it; refresh() } } }
        val pickTarget = JButton(t("compare.pick")).apply { addActionListener { pick(dialog, targetEntry)?.let { targetEntry = it; refresh() } } }
        val swap = JButton(t("compare.swap")).apply { addActionListener { val a = sourceEntry; sourceEntry = targetEntry; targetEntry = a; refresh() } }
        fun row(field: JTextField, button: JButton) = JPanel(BorderLayout(6, 0)).apply { add(field, BorderLayout.CENTER); add(button, BorderLayout.EAST) }
        val kindBoxes = linkedMapOf(
            Kind.DOMAINS to JCheckBox(Kind.DOMAINS.title, true), Kind.GENERATORS to JCheckBox(Kind.GENERATORS.title, true),
            Kind.TABLES to JCheckBox(Kind.TABLES.title, true), Kind.EXCEPTIONS to JCheckBox(Kind.EXCEPTIONS.title, true),
            Kind.VIEWS to JCheckBox(Kind.VIEWS.title, true), Kind.INDEXES to JCheckBox(t("compare.indices"), true),
            Kind.PROCEDURES to JCheckBox(Kind.PROCEDURES.title, true), Kind.INTERNAL_FUNCTIONS to JCheckBox(Kind.INTERNAL_FUNCTIONS.title, true),
            Kind.TRIGGERS to JCheckBox(Kind.TRIGGERS.title, true), Kind.FUNCTIONS to JCheckBox("UDF", true),
            Kind.PACKAGES to JCheckBox(Kind.PACKAGES.title, true), Kind.ROLES to JCheckBox(Kind.ROLES.title, true),
        )
        val descriptions = JCheckBox(t("col.description"), true)
        val privilegeBoxes = linkedMapOf(
            PrivScope.USERS to JCheckBox(t("compare.userPrivileges"), true), PrivScope.ROLES to JCheckBox(t("compare.rolePrivileges"), true),
            PrivScope.OBJECTS to JCheckBox(t("compare.objectPrivileges"), true),
        )
        val constraintBoxes = linkedMapOf(
            ConstraintType.PRIMARY to JCheckBox(t("compare.pk"), true), ConstraintType.UNIQUE to JCheckBox(t("compare.unique"), true),
            ConstraintType.FOREIGN to JCheckBox(t("compare.fk"), true), ConstraintType.CHECK to JCheckBox(t("compare.check"), true),
        )
        fun grid(boxes: List<JCheckBox>, columns: Int) = JPanel(GridBagLayout()).apply {
            boxes.forEachIndexed { i, b ->
                add(b, GridBagConstraints().apply { gridx = i % columns; gridy = i / columns; anchor = GridBagConstraints.WEST; weightx = 1.0; insets = Insets(2, 4, 2, 12) })
            }
        }
        val others = unsupported.map { JCheckBox(it, false).apply { isEnabled = false; toolTipText = t("compare.notYet") } }
        val form = JPanel(GridBagLayout()).apply {
            border = BorderFactory.createEmptyBorder(12, 12, 8, 12)
            fun put(c: Component, x: Int, y: Int, w: Int = 1, fill: Int = GridBagConstraints.HORIZONTAL, weightx: Double = 1.0, wy: Int = 1) =
                add(c, GridBagConstraints().apply { gridx = x; gridy = y; gridwidth = w; gridheight = wy; this.fill = fill; this.weightx = weightx; anchor = GridBagConstraints.WEST; insets = Insets(3, 0, 3, if (x == 0 && w == 1) 8 else 0) })
            put(JLabel(t("compare.source")), 0, 0)
            put(row(sourceField, pickSource), 0, 1)
            put(JLabel(t("compare.target.label")), 0, 2)
            put(row(targetField, pickTarget), 0, 3)
            put(swap, 1, 1, fill = GridBagConstraints.BOTH, weightx = 0.0, wy = 3)
            put(JLabel(t("compare.hint")).apply { foreground = Color.GRAY }, 0, 4, 2)
            put(JPanel(BorderLayout()).apply { border = BorderFactory.createTitledBorder(t("compare.objects")); add(grid(kindBoxes.values.toList() + descriptions + others, 3), BorderLayout.NORTH) }, 0, 5, 2)
            put(JPanel(BorderLayout()).apply { border = BorderFactory.createTitledBorder(t("compare.privileges")); add(grid(privilegeBoxes.values.toList(), 3), BorderLayout.NORTH) }, 0, 7, 2)
            put(JPanel(BorderLayout()).apply { border = BorderFactory.createTitledBorder(t("compare.constraints")); add(grid(constraintBoxes.values.toList(), 4), BorderLayout.NORTH) }, 0, 6, 2)
        }
        var result: CompareRequest? = null
        val window = owner?.let { SwingUtilities.getWindowAncestor(it) ?: it as? java.awt.Window }
        dialog = JDialog(Ui.modalOwner(window), t("tool.compare"), java.awt.Dialog.ModalityType.APPLICATION_MODAL)
        val ok = JButton(t("compare.run")).apply {
            addActionListener {
                val s = sourceEntry
                val g = targetEntry
                when {
                    s == null || g == null -> JOptionPane.showMessageDialog(dialog, t("compare.chooseBoth"), t("tool.compare"), JOptionPane.WARNING_MESSAGE)
                    s === g -> JOptionPane.showMessageDialog(dialog, t("compare.same"), t("tool.compare"), JOptionPane.WARNING_MESSAGE)
                    else -> {
                        result = CompareRequest(
                            s, g, CompareOptions(
                                kindBoxes.filterValues { it.isSelected }.keys, constraintBoxes.filterValues { it.isSelected }.keys, descriptions.isSelected,
                                privilegeBoxes.filterValues { it.isSelected }.keys, g.user,
                            ),
                        )
                        dialog.dispose()
                    }
                }
            }
        }
        val cancel = JButton(t("common.cancel")).apply { addActionListener { dialog.dispose() } }
        dialog.defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
        dialog.contentPane.layout = BorderLayout()
        dialog.contentPane.add(form, BorderLayout.CENTER)
        dialog.contentPane.add(JPanel(FlowLayout(FlowLayout.RIGHT)).apply { add(ok); add(cancel) }, BorderLayout.SOUTH)
        dialog.rootPane.defaultButton = ok
        dialog.pack()
        dialog.minimumSize = Dimension(760, dialog.height)
        dialog.size = Dimension(maxOf(dialog.width, 760), dialog.height)
        dialog.setLocationRelativeTo(owner)
        dialog.isVisible = true
        return result
    }
}

/** Всё, что окну сравнения нужно от приложения. */
class CompareHost(
    /** Окно-владелец: главное или модальное окно «Базы данных», из которого запущено сравнение (иначе оно было бы заблокировано). */
    val owner: java.awt.Window?,
    /** Подключённая база или null. */
    val dbOf: (DbEntry) -> Db?,
    val objectsOf: (DbEntry) -> List<CategoryData>?,
    /** Пароль (сохранённый, введённый раньше или спросить); null при отказе. */
    val password: (DbEntry) -> String?,
    /** Открыть скрипт в редакторе скриптов базы (подключает её, если нужно). */
    val openScript: (DbEntry, String) -> Unit,
)

/** Запуск сравнения: чтение схем обеих баз с индикацией и отменой, затем окно различий. */
object CompareRunner {
    fun start(host: CompareHost, request: CompareRequest) {
        // базы, которые не были подключены, открываются на время сравнения и закрываются после
        val passwords = HashMap<DbEntry, String>()
        for (e in listOf(request.source, request.target)) {
            if (host.dbOf(e) == null) passwords[e] = host.password(e) ?: return
        }
        val progress = JLabel(t("compare.running"))
        val dialog = JDialog(Ui.modalOwner(host.owner), t("tool.compare"), java.awt.Dialog.ModalityType.APPLICATION_MODAL)
        lateinit var worker: SwingWorker<Triple<SchemaSnapshot, SchemaSnapshot, List<DiffItem>>, String>
        val cancel = JButton(t("common.cancel")).apply { addActionListener { worker.cancel(false); text = t("compare.cancelling"); isEnabled = false } }
        dialog.contentPane.layout = BorderLayout(0, 8)
        dialog.contentPane.add(
            JPanel(BorderLayout(0, 8)).apply { border = BorderFactory.createEmptyBorder(14, 14, 6, 14); add(progress, BorderLayout.NORTH); add(JProgressBar().apply { isIndeterminate = true }, BorderLayout.CENTER) },
            BorderLayout.CENTER,
        )
        dialog.contentPane.add(JPanel(FlowLayout(FlowLayout.RIGHT)).apply { add(cancel) }, BorderLayout.SOUTH)
        dialog.defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
        dialog.size = Dimension(520, 150)
        dialog.setLocationRelativeTo(host.owner)

        worker = object : SwingWorker<Triple<SchemaSnapshot, SchemaSnapshot, List<DiffItem>>, String>() {
            override fun doInBackground(): Triple<SchemaSnapshot, SchemaSnapshot, List<DiffItem>> {
                fun load(entry: DbEntry): SchemaSnapshot {
                    val existing = host.dbOf(entry)
                    val db = existing ?: Db(entry.profile(passwords.getValue(entry)), entry.name)
                    try {
                        val data = (if (existing != null) host.objectsOf(entry) else null) ?: db.objects()
                        val c = db.openConnection(TxKind.NONE)
                        try {
                            return SchemaSnapshot.load(db.engine.metadata(c), data, { publish("${entry.name}: $it") }, { isCancelled })
                        } finally {
                            db.release(c)
                        }
                    } finally {
                        if (existing == null) runCatching { db.close() }
                    }
                }
                val a = load(request.source)
                val b = load(request.target)
                publish(t("compare.comparing"))
                return Triple(a, b, SchemaCompare.diff(a, b, request.options))
            }

            override fun process(chunks: List<String>) { progress.text = chunks.last() }

            override fun done() {
                dialog.dispose()
                if (isCancelled) return
                val result = try {
                    get()
                } catch (e: Exception) {
                    val cause = e.cause ?: e
                    if (cause is java.util.concurrent.CancellationException) return
                    JOptionPane.showMessageDialog(host.owner, errorMessage(cause), t("common.error"), JOptionPane.ERROR_MESSAGE)
                    return
                }
                CompareWindow(host, request, result.first, result.second, result.third).isVisible = true
            }
        }
        worker.execute()
        dialog.isVisible = true
    }
}

/** Узел дерева различий: [leaf] у узла объекта, у остальных null. */
private class DiffNode(val label: String, val kind: Kind? = null, val items: List<DiffItem> = emptyList(), val leaf: Boolean = false, val isFinal: Boolean = false) :
    DefaultMutableTreeNode(label) {
    var checked = false
    val group: DiffAction? get() = items.firstOrNull()?.group
}

/**
 * Окно различий: слева действия над объектами (создать, изменить, удалить) с отметками, справа скрипт выбранного и определение
 * объекта в целевой базе. «Итоговый скрипт» собирается из отмеченного.
 */
class CompareWindow(
    private val host: CompareHost, private val request: CompareRequest,
    private val source: SchemaSnapshot, private val target: SchemaSnapshot, private val items: List<DiffItem>,
) : JDialog(host.owner, t("compare.title", request.source.name, request.target.name), java.awt.Dialog.ModalityType.MODELESS) {
    private val root = DiffNode("")
    private val finalNode = DiffNode(t("compare.final"), isFinal = true)
    private val model = DefaultTreeModel(root)
    private val tree = JTree(model).apply { isRootVisible = false; showsRootHandles = true; rowHeight = 24 }
    private fun area() = CodeEditor(10, 80, editable = false)
    private val scriptArea = area()
    private val targetArea = area()
    private val scriptTitle = JLabel(" ")
    private val summary = JLabel(" ")

    init {
        buildTree()
        val left = JScrollPane(tree)
        val upper = JPanel(BorderLayout()).apply { add(scriptTitle.apply { border = BorderFactory.createEmptyBorder(4, 8, 4, 8); font = font.deriveFont(Font.BOLD) }, BorderLayout.NORTH); add(RTextScrollPane(scriptArea), BorderLayout.CENTER) }
        val lower = JPanel(BorderLayout()).apply {
            add(JLabel(t("compare.targetDefinition", request.target.name)).apply { border = BorderFactory.createEmptyBorder(4, 8, 4, 8); font = font.deriveFont(Font.BOLD) }, BorderLayout.NORTH)
            add(RTextScrollPane(targetArea), BorderLayout.CENTER)
        }
        val right = JSplitPane(JSplitPane.VERTICAL_SPLIT, upper, lower).apply { resizeWeight = 0.6; isContinuousLayout = true }
        val split = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, right).apply { dividerLocation = 380; isContinuousLayout = true }
        val bar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4)).apply {
            add(Ui.button(t("compare.selectAll")) { setAll(true) })
            add(Ui.button(t("compare.clearAll")) { setAll(false) })
            add(Ui.button(t("action.copy")) { Ui.copyToClipboard(finalScript()) })
            add(Ui.button(t("compare.save")) { saveToFile() })
            add(Ui.button(t("compare.openInEditor", request.target.name)) { host.openScript(request.target, finalScript()) })
            add(summary)
        }
        contentPane.layout = BorderLayout()
        contentPane.add(bar, BorderLayout.NORTH)
        contentPane.add(split, BorderLayout.CENTER)
        defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
        size = Dimension(1320, 820)
        setLocationRelativeTo(host.owner)

        tree.cellRenderer = TreeCellRenderer { _, value, selected, _, _, _, _ ->
            val n = value as DiffNode
            // флажок и подпись в одном ряду по центру высоты строки (иначе стрелки раскрытия и флажки идут вразнобой)
            val panel = JPanel(BorderLayout(4, 0)).apply { isOpaque = false; border = BorderFactory.createEmptyBorder(0, 2, 0, 2) }
            if (!n.isFinal) {
                val state = stateOf(n)
                panel.add(
                    JCheckBox().apply {
                        isOpaque = false; isSelected = state == true; margin = Insets(0, 0, 0, 0); border = null
                        putClientProperty("JCheckBox.selectedState", if (state == null) "indeterminate" else null)
                    },
                    BorderLayout.WEST,
                )
            }
            val label = JLabel(n.label).apply {
                icon = when {
                    n.isFinal -> Icons.action("run")
                    n.leaf -> n.kind?.let { Icons.of(it) }
                    n.kind != null -> Icons.of(n.kind)
                    else -> null
                }
                font = font.deriveFont(if (n.leaf) Font.PLAIN else Font.BOLD)
                if (selected) { isOpaque = true; background = javax.swing.UIManager.getColor("Tree.selectionBackground"); foreground = javax.swing.UIManager.getColor("Tree.selectionForeground") }
            }
            panel.add(label, BorderLayout.CENTER)
            panel
        }
        tree.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                val row = tree.getRowForLocation(e.x, e.y)
                if (row < 0) return
                val node = tree.getPathForRow(row).lastPathComponent as DiffNode
                if (!node.isFinal && e.x - tree.getRowBounds(row).x < 24) toggle(node)
            }
        })
        tree.addKeyListener(object : java.awt.event.KeyAdapter() {
            override fun keyPressed(e: java.awt.event.KeyEvent) {
                if (e.keyCode == java.awt.event.KeyEvent.VK_SPACE) (tree.lastSelectedPathComponent as? DiffNode)?.takeIf { !it.isFinal }?.let { toggle(it) }
            }
        })
        tree.addTreeSelectionListener { showSelected() }
        // группы раскрыты, объекты свёрнуты
        for (i in 0 until root.childCount) tree.expandPath(TreePath((root.getChildAt(i) as DiffNode).path))
        tree.selectionPath = TreePath(finalNode.path)
        updateSummary()
    }

    private fun buildTree() {
        val groups = listOf(DiffAction.CREATE to t("compare.create"), DiffAction.ALTER to t("compare.alter"), DiffAction.DROP to t("compare.drop"))
        val kindOrder = listOf(
            Kind.DOMAINS, Kind.ROLES, Kind.FUNCTIONS, Kind.GENERATORS, Kind.EXCEPTIONS, Kind.TABLES, Kind.VIEWS, Kind.PACKAGES, Kind.PROCEDURES,
            Kind.INTERNAL_FUNCTIONS, Kind.TRIGGERS, Kind.USERS,
        )
        for ((action, title) in groups) {
            val ofGroup = items.filter { it.group == action }
            if (ofGroup.isEmpty()) continue
            val objects = ofGroup.groupBy { it.kind to it.name }
            val groupNode = DiffNode("$title (${objects.size})")
            for (kind in kindOrder) {
                val ofKind = objects.filterKeys { it.first == kind }.toSortedMap(compareBy { it.second })
                if (ofKind.isEmpty()) continue
                val kindNode = DiffNode("${kind.title} (${ofKind.size})", kind)
                for ((key, list) in ofKind) {
                    // удаляющая правка существующей таблицы (поля, ограничения, индексы) подписана, чтобы не путать с удалением таблицы
                    val partial = action == DiffAction.DROP && list.any { it.action == DiffAction.ALTER }
                    val partialText = if (kind == Kind.TABLES) t("compare.partialDrop") else t("compare.partialRevoke")
                    val leaf = DiffNode(key.second + if (partial) " — $partialText" else "", kind, list, leaf = true)
                    leaf.checked = true
                    kindNode.add(leaf)
                }
                groupNode.add(kindNode)
            }
            root.add(groupNode)
        }
        root.add(finalNode)
        model.reload()
    }

    private fun leaves(n: DiffNode): List<DiffNode> =
        if (n.leaf) listOf(n) else (0 until n.childCount).flatMap { leaves(n.getChildAt(it) as DiffNode) }

    /** true все отмечены, false ни один, null часть. */
    private fun stateOf(n: DiffNode): Boolean? {
        val l = leaves(n)
        return when { l.isEmpty() -> false; l.all { it.checked } -> true; l.none { it.checked } -> false; else -> null }
    }

    private fun toggle(n: DiffNode) {
        val on = stateOf(n) != true
        leaves(n).forEach { it.checked = on }
        tree.repaint()
        updateSummary()
        showSelected()
    }

    private fun setAll(on: Boolean) {
        leaves(root).forEach { it.checked = on }
        tree.repaint()
        updateSummary()
        showSelected()
    }

    private fun selectedItems(): List<DiffItem> = leaves(root).filter { it.checked }.flatMap { it.items }

    private fun finalScript() = request.target.ending.apply(SchemaCompare.assemble(selectedItems(), request.source.name, request.target.name, commentDestructive = false))

    private fun updateSummary() {
        val all = leaves(root)
        summary.text = t("compare.summary", all.count { it.checked }, all.size)
    }

    private fun showSelected() {
        val n = tree.lastSelectedPathComponent as? DiffNode ?: return
        val text = when {
            n.isFinal -> finalScript()
            else -> {
                val list = leaves(n).flatMap { it.items }.sortedWith(compareBy({ it.phase }, { it.seq }))
                val joined = StringBuilder()
                for (i in list) { if (joined.length > 400_000) { joined.append("\n-- ").append(t("compare.tooBig")); break }; joined.append(i.sql) }
                request.target.ending.apply(joined.toString())
            }
        }
        scriptTitle.text = if (n.isFinal) t("compare.finalTitle", request.target.name) else n.label
        scriptArea.text = text
        scriptArea.caretPosition = 0
        scriptArea.discardAllEdits()
        val def = if (n.leaf && n.group != DiffAction.CREATE && n.kind != null) SchemaCompare.definition(target, n.kind, n.items.first().name) else ""
        targetArea.text = def
        targetArea.caretPosition = 0
        targetArea.discardAllEdits()
    }

    private fun saveToFile() {
        val chooser = FileChoosers.create("script").apply { dialogTitle = t("compare.save") }
        val file = FileChoosers.save(this, "script", chooser) ?: return
        runCatching { file.writeText(finalScript(), charset(request.target.logCharset)) }
            .onFailure { JOptionPane.showMessageDialog(this, errorMessage(it), t("common.error"), JOptionPane.ERROR_MESSAGE) }
    }
}
