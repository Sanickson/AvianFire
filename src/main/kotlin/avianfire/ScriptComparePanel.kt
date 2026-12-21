package avianfire

import java.awt.BorderLayout
import java.awt.Component
import javax.swing.BorderFactory
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeCellRenderer
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/**
 * Вкладка «Сравнение» редактора скриптов: слева дерево процедур, функций и триггеров, которые создаёт, меняет или удаляет скрипт
 * (группы «Новые», «Изменяются», «Удаляются», «Без изменений» с числом объектов, в них виды объектов, как в дереве базы), справа выбранный объект
 * в две колонки: что в базе сейчас и каким он станет после скрипта ([DiffView]). Тексты объектов из базы читает [fetch] (в фоне) и запоминаются
 * до [forgetDb]: пока пользователь правит скрипт, база не опрашивается заново. [goTo] переводит курсор редактора к оператору выбранного объекта.
 */
class ScriptComparePanel(
    /** Полоска выполнения над панелью: бежит, пока объекты читаются из базы. */
    private val stripe: RunStripe,
    /** Читает версии из базы пачками: ключи, «пачка N из M» (в потоке интерфейса), «отменено?» (из любого потока), результат. */
    private val fetch: (List<Pair<Kind, String>>, (Int, Int) -> Unit, () -> Boolean, (Result<Map<Pair<Kind, String>, String?>>) -> Unit) -> Unit,
    private val goTo: (Int) -> Unit,
) : JPanel(BorderLayout()) {
    private val diff = DiffView(t("compare.script.db"), t("compare.script.script"))
    private val tree = JTree(DefaultTreeModel(DefaultMutableTreeNode())).apply {
        isRootVisible = false
        showsRootHandles = true
        rowHeight = 22
    }
    /** Состояние под деревом: чтение из базы, ошибка, «нет объектов»; при обычной работе пусто и не занимает места. */
    private val status = JLabel(" ").apply { border = BorderFactory.createEmptyBorder(3, 8, 3, 8); foreground = java.awt.Color.GRAY; isVisible = false }

    private val cache = HashMap<Pair<Kind, String>, String?>()
    private var objects: List<ScriptObject> = emptyList()
    private var generation = 0
    private var rebuilding = false
    private var firstBuild = true

    /** Сколько чтений из базы ещё не закончилось (результат устаревшего чтения отбрасывается, но полоска гаснет только после всех). */
    private var pending = 0

    /** Владелец узнаёт, что чтение из базы началось (`true`) и закончилось (`false`, второй параметр: с ошибкой): пометка в заголовке вкладки. */
    var onWork: (busy: Boolean, failed: Boolean) -> Unit = { _, _ -> }

    /** Объекты скрипта с их версиями в базе (для проверок). */
    var items: List<CompareItem> = emptyList()
        private set

    /** Узел группы («Изменяются») и узел вида в ней («Процедуры»): число объектов в подписи. */
    private class GroupNode(val state: CompareState, val count: Int) { val key get() = "g:${state.name}" }
    private class KindNode(val state: CompareState, val kind: Kind, val count: Int) { val key get() = "k:${state.name}:${kind.name}" }

    init {
        tree.cellRenderer = object : DefaultTreeCellRenderer() {
            override fun getTreeCellRendererComponent(t: JTree, value: Any?, sel: Boolean, exp: Boolean, leaf: Boolean, row: Int, focus: Boolean): Component {
                super.getTreeCellRendererComponent(t, value, sel, exp, leaf, row, focus)
                val blue = if (sel) "inherit" else "#1a4fd6"
                when (val data = (value as? DefaultMutableTreeNode)?.userObject) {
                    is GroupNode -> { icon = null; text = "<html><b>${stateTitle(data.state)}</b> <font color='$blue'>(${data.count})</font></html>" }
                    is KindNode -> { icon = Icons.of(data.kind); text = "<html><b>${esc(data.kind.title)}</b> <font color='$blue'>(${data.count})</font></html>" }
                    is CompareItem -> { icon = Icons.of(data.obj.kind); text = data.obj.name }
                }
                return this
            }
        }
        tree.addTreeSelectionListener { if (!rebuilding) showSelected(jump = true) }
        // «Обновить» в правом краю строки инструментов сравнения: объекты читаются из базы заново
        diff.addTrailing(Ui.iconButton("refresh", t("compare.script.refresh"), null) { refreshFromDb() })
        tree.componentPopupMenu = javax.swing.JPopupMenu().apply { add(Ui.item(t("compare.script.refresh")) { refreshFromDb() }) }
        val left = JPanel(BorderLayout()).apply { add(JScrollPane(tree), BorderLayout.CENTER); add(status, BorderLayout.SOUTH) }
        val split = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, diff).apply { dividerLocation = 300; Ui.quietDivider(this) }
        add(stripe, BorderLayout.NORTH)
        add(split, BorderLayout.CENTER)
    }

    /** Показывает сравнение для объектов скрипта [found] (скрипт уже разобран владельцем); версии, которых нет в запомненных, читаются из базы. */
    fun update(found: List<ScriptObject>) {
        objects = found
        continueUpdate(++generation)
    }

    private var keptExpanded: Set<String>? = null
    private var keptSelected: Pair<Kind, String>? = null

    /**
     * Убирает результаты прежнего сравнения (дерево и обе колонки), пока читаются объекты заново: иначе на экране остаётся то, что относится
     * к другой базе или к прежнему состоянию, и непонятно, что это. [keep]: запомнить раскрытое и выбранное для нового дерева (то же сравнение заново).
     */
    private fun clearResults(keep: Boolean) {
        val hasTree = (tree.model.root as? DefaultMutableTreeNode)?.childCount.let { it != null && it > 0 }
        if (!keep) { keptExpanded = null; keptSelected = null } else if (hasTree) { keptExpanded = expandedKeys(); keptSelected = selectedKey() }
        rebuilding = true
        try { tree.model = DefaultTreeModel(DefaultMutableTreeNode()) } finally { rebuilding = false }
        items = emptyList()
        diff.show("", "", jumpToFirst = false)
    }

    /** Объекты скрипта известны: недостающие версии читаются из базы, потом строится дерево. */
    private fun continueUpdate(gen: Int) {
        val missing = objects.map { it.key }.filter { it !in cache }
        if (missing.isEmpty()) return rebuild()
        // читается всё заново (первый раз, «Обновить», фиксация DDL), а не одна новая функция из правки скрипта: старое дерево не показываем
        if (missing.size == objects.size) clearResults(keep = true)
        showStatus(t("compare.script.loading"))
        pending++
        stripe.busy = true
        if (pending == 1) onWork(true, false)
        fetch(missing, { n, total -> if (gen == generation) showStatus(t("compare.script.loading.batch", n, total)) }, { gen != generation }) { r ->
            pending--
            if (pending == 0) { stripe.busy = false; onWork(false, r.isFailure) }
            if (gen != generation) return@fetch
            r.onSuccess { cache.putAll(it); rebuild() }.onFailure { showStatus(errorMessage(it).lineSequence().firstOrNull().orEmpty()) }
        }
    }

    /** Запомненные версии объектов в базе устарели (в базе выполнен DDL): при следующем показе они читаются заново. */
    fun forgetDb() = cache.clear()

    /** Скрипт перенесён в другую базу: запомненные версии чужие, идущее чтение устарело и прервётся между пачками. */
    fun reset() {
        forgetDb()
        generation++
        clearResults(keep = false)
    }

    /** Перечитывает объекты из базы сейчас (кнопка панели). */
    fun refreshFromDb() {
        forgetDb()
        continueUpdate(++generation)
    }

    private fun rebuild() {
        items = objects.map { CompareItem(it, cache[it.key]) }
        showStatus(if (items.isEmpty()) t("compare.script.none") else "")
        val groups = CompareTree.build(items)
        // раскрытое и выбранное берётся из дерева, а если его очистили перед перечитыванием, из запомненного при очистке
        val expanded = keptExpanded ?: expandedKeys()
        val selected = keptSelected ?: selectedKey()
        keptExpanded = null; keptSelected = null
        val root = DefaultMutableTreeNode()
        for (g in groups) {
            val groupNode = DefaultMutableTreeNode(GroupNode(g.state, g.count))
            for (k in g.kinds) {
                val kindNode = DefaultMutableTreeNode(KindNode(g.state, k.kind, k.items.size))
                k.items.forEach { kindNode.add(DefaultMutableTreeNode(it)) }
                groupNode.add(kindNode)
            }
            root.add(groupNode)
        }
        rebuilding = true
        try {
            tree.model = DefaultTreeModel(root)
            // раскрытое остаётся раскрытым; в первый раз раскрыты группы с изменениями, а виды внутри них, если объектов немного
            for (i in 0 until root.childCount) {
                val groupNode = root.getChildAt(i) as DefaultMutableTreeNode
                val g = groupNode.userObject as GroupNode
                val path = TreePath(groupNode.path)
                if (if (firstBuild) g.state != CompareState.SAME else g.key in expanded) tree.expandPath(path)
                for (j in 0 until groupNode.childCount) {
                    val kindNode = groupNode.getChildAt(j) as DefaultMutableTreeNode
                    val k = kindNode.userObject as KindNode
                    if (if (firstBuild) g.state != CompareState.SAME && g.count <= SMALL else k.key in expanded) tree.expandPath(TreePath(kindNode.path))
                }
            }
            firstBuild = false
            val target = findLeaf(root, selected) ?: firstLeaf(root)
            if (target != null) {
                val path = TreePath(target.path)
                tree.selectionPath = path
                tree.scrollPathToVisible(path)
            }
        } finally {
            rebuilding = false
        }
        showSelected(jump = false)
    }

    private fun showStatus(text: String) {
        status.text = text.ifEmpty { " " }
        status.isVisible = text.isNotEmpty()
    }

    private fun expandedKeys(): Set<String> {
        val root = tree.model.root as? DefaultMutableTreeNode ?: return emptySet()
        val result = HashSet<String>()
        val expanded = tree.getExpandedDescendants(TreePath(root.path)) ?: return result
        while (expanded.hasMoreElements()) {
            when (val data = ((expanded.nextElement().lastPathComponent) as? DefaultMutableTreeNode)?.userObject) {
                is GroupNode -> result += data.key
                is KindNode -> result += data.key
            }
        }
        return result
    }

    private fun selectedKey(): Pair<Kind, String>? = ((tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? CompareItem)?.obj?.key

    private fun findLeaf(node: DefaultMutableTreeNode, key: Pair<Kind, String>?): DefaultMutableTreeNode? {
        if (key == null) return null
        for (child in node.children()) {
            val c = child as DefaultMutableTreeNode
            if ((c.userObject as? CompareItem)?.obj?.key == key) return c
            findLeaf(c, key)?.let { return it }
        }
        return null
    }

    private fun firstLeaf(node: DefaultMutableTreeNode): DefaultMutableTreeNode? = node.firstLeaf.takeIf { it !== node && it.userObject is CompareItem }

    private fun showSelected(jump: Boolean) {
        val item = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? CompareItem
        if (item == null) { diff.show("", "", jumpToFirst = false); return }
        diff.show(item.db.orEmpty(), item.obj.text)
        if (jump) goTo(item.obj.offset)
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    companion object {
        /** В группе не больше стольких объектов: виды внутри неё раскрыты сразу. */
        private const val SMALL = 60

        fun stateTitle(s: CompareState) = t("compare.script.group." + s.name.lowercase())
    }
}
