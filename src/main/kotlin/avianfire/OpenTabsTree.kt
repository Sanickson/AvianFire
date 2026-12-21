package avianfire

import java.awt.Component
import java.awt.Font
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.Icon
import javax.swing.JPopupMenu
import javax.swing.JTree
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeCellRenderer
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

/** Открытая вкладка базы в дереве «Открытые вкладки». */
class OpenTab(
    val title: String,
    val icon: Icon?,
    val groupKey: String,
    val groupTitle: String,
    val groupIcon: Icon?,
    val component: Component,
    val selected: Boolean,
)

private class TabGroupNode(val key: String, val title: String, val icon: Icon?, val count: Int) {
    override fun toString() = title
}

private class TabNode(val tab: OpenTab) {
    override fun toString() = tab.title
}

/**
 * Дерево открытых вкладок выбранной базы, сгруппированных по видам (запросы, скрипты, отладка, затем виды объектов).
 * Щелчок и Enter выбирают вкладку, средняя кнопка и Delete закрывают, правый щелчок даёт меню вкладки. Список обновляется по таймеру,
 * пока дерево на виду, и сразу по [refresh]; перестраивается только если что-то изменилось.
 */
class OpenTabsTree(
    private val tabs: () -> List<OpenTab>,
    private val onSelect: (Component) -> Unit,
    private val onClose: (Component) -> Unit,
    private val menuFor: (Component) -> JPopupMenu?,
) {
    private val root = DefaultMutableTreeNode()
    private val model = DefaultTreeModel(root)
    val tree = JTree(model)
    private val collapsed = HashSet<String>()
    private var signature: List<String>? = null
    private var needle = ""
    private var rebuilding = false

    private val timer = Timer(600) { if (tree.isShowing) refresh() }

    init {
        tree.apply {
            isRootVisible = false
            showsRootHandles = true
            rowHeight = 22
            selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
            cellRenderer = Renderer()
        }
        tree.addTreeExpansionListener(object : javax.swing.event.TreeExpansionListener {
            private fun remember(e: javax.swing.event.TreeExpansionEvent, open: Boolean) {
                if (rebuilding) return
                val g = (e.path.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? TabGroupNode ?: return
                if (open) collapsed -= g.key else collapsed += g.key
            }
            override fun treeExpanded(e: javax.swing.event.TreeExpansionEvent) = remember(e, true)
            override fun treeCollapsed(e: javax.swing.event.TreeExpansionEvent) = remember(e, false)
        })
        tree.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = popup(e)
            override fun mouseReleased(e: MouseEvent) = popup(e)
            override fun mouseClicked(e: MouseEvent) {
                if (e.isPopupTrigger) return
                val tab = tabAt(e.x, e.y) ?: return
                when {
                    SwingUtilities.isMiddleMouseButton(e) -> { onClose(tab.component); SwingUtilities.invokeLater { refresh() } }
                    SwingUtilities.isLeftMouseButton(e) && e.clickCount == 1 -> onSelect(tab.component)
                }
            }
            private fun popup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val tab = tabAt(e.x, e.y) ?: return
                menuFor(tab.component)?.show(e.component, e.x, e.y)
            }
        })
        tree.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                val tab = selectedTab() ?: return
                when (e.keyCode) {
                    KeyEvent.VK_ENTER -> { onSelect(tab.component); e.consume() }
                    KeyEvent.VK_DELETE, KeyEvent.VK_BACK_SPACE -> { onClose(tab.component); SwingUtilities.invokeLater { refresh() }; e.consume() }
                }
            }
        })
        timer.start()
    }

    private fun tabAt(x: Int, y: Int): OpenTab? {
        val path = tree.getClosestPathForLocation(x, y) ?: return null
        val bounds = tree.getPathBounds(path) ?: return null
        if (y < bounds.y || y >= bounds.y + bounds.height) return null
        return ((path.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? TabNode)?.tab
    }

    private fun selectedTab(): OpenTab? =
        ((tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? TabNode)?.tab

    /** Фильтр по названию вкладки (общее поле фильтра панели). */
    fun filter(text: String) {
        needle = text.trim().lowercase()
        signature = null
        refresh()
    }

    /** Перечитывает вкладки; дерево трогается, только если набор, названия или выбранная вкладка изменились. */
    fun refresh() {
        val all = tabs().filter { needle.isEmpty() || it.title.lowercase().contains(needle) }
        val sig = all.map { "${it.groupKey}|${it.title}|${it.selected}|${System.identityHashCode(it.component)}" }
        if (sig == signature) return
        signature = sig
        rebuilding = true
        try {
            root.removeAllChildren()
            var selectedPath: TreePath? = null
            // группы идут в порядке первого появления вида в списке; сам список уже отсортирован владельцем
            val groups = LinkedHashMap<String, MutableList<OpenTab>>()
            all.forEach { groups.getOrPut(it.groupKey) { mutableListOf() }.add(it) }
            for ((key, items) in groups) {
                val first = items.first()
                val groupNode = DefaultMutableTreeNode(TabGroupNode(key, first.groupTitle, first.groupIcon, items.size), true)
                items.forEach { tab ->
                    val node = DefaultMutableTreeNode(TabNode(tab), false)
                    groupNode.add(node)
                    if (tab.selected) selectedPath = TreePath(arrayOf(root, groupNode, node))
                }
                root.add(groupNode)
            }
            model.nodeStructureChanged(root)
            for (i in 0 until root.childCount) {
                val g = root.getChildAt(i) as DefaultMutableTreeNode
                if ((g.userObject as TabGroupNode).key !in collapsed) tree.expandPath(TreePath(g.path))
            }
            selectedPath?.let { tree.selectionPath = it }
        } finally {
            rebuilding = false
        }
    }

    private class Renderer : DefaultTreeCellRenderer() {
        override fun getTreeCellRendererComponent(
            tree: JTree, value: Any?, sel: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean,
        ): Component {
            super.getTreeCellRendererComponent(tree, value, sel, expanded, leaf, row, hasFocus)
            var bold = false
            when (val e = (value as? DefaultMutableTreeNode)?.userObject) {
                is TabGroupNode -> { icon = e.icon; text = "${e.title} (${e.count})"; bold = true }
                is TabNode -> { icon = e.tab.icon; bold = e.tab.selected }
            }
            font = tree.font.deriveFont(if (bold) Font.BOLD else Font.PLAIN)
            return this
        }
    }
}
