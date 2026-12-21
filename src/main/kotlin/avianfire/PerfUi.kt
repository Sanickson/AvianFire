package avianfire

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.RenderingHints
import javax.swing.BorderFactory
import javax.swing.JLabel
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTabbedPane
import javax.swing.JTree
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.KeyStroke
import javax.swing.UIManager
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeCellRenderer
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

private val readIdx = Color(0x3FA34D)
private val readSeq = Color(0xD64545)
private val updates = Color(0xE08A1E)
private val deletes = Color(0x8E5BC0)
private val inserts = Color(0x3B7DD8)

/**
 * Столбчатая диаграмма операций по таблицам. Пункты легенды кликабельны: щелчок скрывает или
 * показывает тип операции, так же включаются системные таблицы (по умолчанию скрыты). Число в колонке между названием и столбцом это сумма показанных операций,
 * внутри цветной части подписано её значение, если часть достаточно широкая.
 */
private class PerfChart : JPanel() {
    var tables: List<TableStat> = emptyList()
        set(value) { field = value; revalidate(); repaint() }

    private val shownKinds = BooleanArray(5) { true }
    private var showSystem = false
    private val legendRects = mutableListOf<java.awt.Rectangle>()

    /** Легенда стоит над прокруткой и не двигается вместе с таблицами. */
    val legend: JPanel = object : JPanel() {
        override fun getPreferredSize() = Dimension(600, 32)
        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            paintLegend(g as Graphics2D)
        }
    }.apply { background = Color.WHITE }

    init {
        background = Color.WHITE
        val legendHit = object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                val i = legendRects.indexOfFirst { it.contains(e.point) }
                if (i < 0) return
                if (i < shownKinds.size) shownKinds[i] = !shownKinds[i] else showSystem = !showSystem
                revalidate(); repaint(); legend.repaint()
            }
            override fun mouseMoved(e: java.awt.event.MouseEvent) {
                legend.cursor = if (legendRects.any { it.contains(e.point) }) java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR) else java.awt.Cursor.getDefaultCursor()
            }
        }
        legend.addMouseListener(legendHit)
        legend.addMouseMotionListener(legendHit)
    }

    private fun values(tb: TableStat) = listOf(tb.idxReads, tb.seqReads, tb.updates, tb.deletes, tb.inserts)

    private fun visibleSum(tb: TableStat) = values(tb).filterIndexed { i, _ -> shownKinds[i] }.sum()

    private fun visibleTables() = tables
        .filter { showSystem || !SystemObjects.isSystem(it.name) }
        .filter { visibleSum(it) > 0 }
        .sortedByDescending { visibleSum(it) }

    override fun getPreferredSize() = Dimension(600, 40 + visibleTables().size * 30)

    private val colors = listOf(readIdx, readSeq, updates, deletes, inserts)

    private fun paintLegend(g2: Graphics2D) {
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        val fm: FontMetrics = g2.fontMetrics
        val labels = listOf(t("perf.legend.idx"), t("perf.legend.seq"), t("perf.legend.upd"), t("perf.legend.del"), t("perf.legend.ins"), t("perf.legend.sys"))
        // легенда: выключенный пункт рисуется бледным
        legendRects.clear()
        var x = 12
        labels.forEachIndexed { i, label ->
            val on = if (i < shownKinds.size) shownKinds[i] else showSystem
            val w = 16 + fm.stringWidth(label)
            legendRects += java.awt.Rectangle(x - 2, 6, w + 4, 20)
            if (i < colors.size) {
                g2.color = if (on) colors[i] else Color(0xE0E0E0)
                g2.fillRect(x, 10, 12, 12)
            } else {
                g2.color = Color.GRAY
                g2.drawRect(x, 10, 11, 11)
                if (on) { g2.drawLine(x + 2, 16, x + 5, 19); g2.drawLine(x + 5, 19, x + 10, 12) }
            }
            g2.color = if (on) Color.DARK_GRAY else Color.LIGHT_GRAY
            g2.drawString(label, x + 16, 21)
            x += w + 18
        }
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        val fm: FontMetrics = g2.fontMetrics
        val rows = visibleTables()
        if (rows.isEmpty()) {
            g2.color = Color.GRAY
            g2.drawString(if (tables.isEmpty()) t("perf.noTables") else t("perf.allHidden"), 12, 20)
            return
        }
        val nameWidth = (rows.maxOf { fm.stringWidth(it.name) } + 16).coerceAtMost(260)
        val sums = rows.map { visibleSum(it) }
        val totalWidth = sums.maxOf { fm.stringWidth(it.toString()) } + 16
        val totalRight = 12 + nameWidth + totalWidth
        val barLeft = totalRight + 8
        val max = sums.max().coerceAtLeast(1)
        val available = (width - barLeft - 24).coerceAtLeast(50)
        rows.forEachIndexed { i, tb ->
            val y = 8 + i * 30
            g2.color = Color.BLACK
            g2.drawString(tb.name.take(40), 12, y + 15)
            val sum = sums[i].toString()
            g2.color = Color.DARK_GRAY
            g2.drawString(sum, totalRight - fm.stringWidth(sum), y + 15)
            var bx = barLeft
            values(tb).forEachIndexed { k, value ->
                if (!shownKinds[k] || value <= 0) return@forEachIndexed
                val w = (value.toDouble() / max * available).toInt().coerceAtLeast(2)
                g2.color = colors[k]
                g2.fillRect(bx, y, w, 20)
                val text = value.toString()
                val tw = fm.stringWidth(text)
                if (tw + 6 <= w) {
                    g2.color = Color.WHITE
                    g2.drawString(text, bx + (w - tw) / 2, y + 15)
                }
                bx += w
            }
        }
    }
}

/** Вкладка «Анализ производительности»: график и подробные показатели. */
/** Анализ производительности одной панелью: график и «Подробно» внутренними вкладками (SQL-редактор, отладка). */
class PerfPanel(debug: Boolean = false) : JPanel(BorderLayout()) {
    private val views = PerfViews(debug)
    private val tabs = JTabbedPane()
    private val message = JLabel(t("perf.empty")).apply { border = BorderFactory.createEmptyBorder(12, 12, 12, 12) }

    /** Показанный сейчас результат замера (для автоматических проверок). */
    val shown: PerfResult? get() = views.shown

    init {
        tabs.addTab("1. " + t("perf.tab.graph"), views.graph)
        tabs.addTab("2. " + t("perf.tab.additional"), views.details)
        add(message, BorderLayout.NORTH)
        add(tabs, BorderLayout.CENTER)
        tabs.isVisible = false
    }

    fun show(result: PerfResult?, note: String? = null) {
        views.show(result)
        message.text = if (result == null) note ?: t("perf.empty") else ""
        message.isVisible = result == null
        tabs.isVisible = result != null
    }
}

/**
 * Анализ производительности отдельными страницами «Анализ» (график) и «Подробно» (время, память, операции, таблицы): их показывают
 * рядом с остальными вкладками (SQL-редактор, запуск процедуры). При недоступной статистике вместо данных причина.
 */
/** Насколько полна показанная статистика: идёт чтение результата (жёлтый), прочитано всё (зелёный), чтение остановлено, не всё прочитано (красный). */
enum class PerfState(val color: Color) {
    PARTIAL(Color(0xF2B01E)), COMPLETE(Color(0x2E9E44)), STOPPED(Color(0xD93025));

    /** Кружок цвета состояния для подписи над статистикой. */
    val dot: javax.swing.Icon get() = object : javax.swing.Icon {
        override fun getIconWidth() = 12
        override fun getIconHeight() = 12
        override fun paintIcon(c: java.awt.Component?, g: java.awt.Graphics, x: Int, y: Int) {
            val g2 = g.create() as java.awt.Graphics2D
            g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = color
            g2.fillOval(x + 1, y + 1, 10, 10)
            g2.dispose()
        }
    }

    fun text(rows: Int): String = when (this) {
        PARTIAL -> t("perf.partial", rows)
        COMPLETE -> t("perf.complete", rows)
        STOPPED -> t("perf.stopped", rows)
    }
}

class PerfPages(debug: Boolean = false) {
    private val views = PerfViews(debug)
    private val graphNote = JLabel().apply { border = BorderFactory.createEmptyBorder(8, 12, 8, 12); isVisible = false }
    private val detailsNote = JLabel().apply { border = BorderFactory.createEmptyBorder(8, 12, 8, 12); isVisible = false }

    val graphPanel = JPanel(BorderLayout()).apply { add(graphNote, BorderLayout.NORTH); add(views.graph, BorderLayout.CENTER) }
    val detailsPanel = JPanel(BorderLayout()).apply { add(detailsNote, BorderLayout.NORTH); add(views.details, BorderLayout.CENTER) }

    /** Показанный сейчас результат замера (для автоматических проверок). */
    val shown: PerfResult? get() = views.shown

    /** Результат замера; без результата показывается [note] или подсказка «Выполните одиночный запрос…», [note] при результате (например «частично») идёт над ним. */
    fun show(result: PerfResult?, note: String? = null, state: PerfState? = null) {
        views.show(result)
        // со статистикой подпись говорит, насколько она полна, и несёт кружок цвета состояния
        val text = if (result != null && state != null) state.text(result.rows) else note ?: if (result == null) t("perf.empty") else null
        for (label in listOf(graphNote, detailsNote)) {
            label.icon = if (result != null) state?.dot else null
            label.text = text.orEmpty()
            label.isVisible = !text.isNullOrBlank()
        }
    }

    /** Идёт дочитывание результата: показанные цифры не меняются, подпись говорит, что они обновятся после остановки чтения. */
    fun reading() {
        for (label in listOf(graphNote, detailsNote)) {
            label.icon = PerfState.PARTIAL.dot
            label.text = t("perf.reading")
            label.isVisible = true
        }
    }

    /** Состояние и подпись, показанные сейчас (для автоматических проверок). */
    val noteText: String get() = graphNote.text.takeIf { graphNote.isVisible }.orEmpty()
    val noteIcon: javax.swing.Icon? get() = graphNote.icon
}

/**
 * Два представления результата замера, которые можно разместить по отдельности: [graph] (график по таблицам) и [details] (время,
 * память, операции и таблица счётчиков). [debug]: накопленная статистика отладки, поэтому из времени только «работа без остановок».
 */
class PerfViews(private val debug: Boolean = false) {
    private val chart = PerfChart()
    private val summary = JPanel(GridBagLayout()).apply { background = Color(0xF4F4F4) }
    private val tableModel = ReadOnlyModel(
        listOf(t("col.tableName"), t("perf.col.total"), "IR", "NIR", "UPD", "DEL", "INS", "Backouts", "Purges", "Expunges"),
    )
    private var last: PerfResult? = null

    /** Показанный сейчас результат замера (для автоматических проверок). */
    val shown: PerfResult? get() = last

    val graph: JComponent = JPanel(BorderLayout()).apply {
        add(chart.legend, BorderLayout.NORTH)
        add(JScrollPane(chart), BorderLayout.CENTER)
    }
    /** Сводка слева: ширина подгоняется под самые длинные значения («1 ч 05 мин 05 с 176 мс», большие счётчики), иначе они обрезаются. */
    private val summaryScroll = JScrollPane(summary).apply { preferredSize = Dimension(280, 100); border = null }
    val details: JComponent = JPanel(BorderLayout()).apply {
        add(summaryScroll, BorderLayout.WEST)
        add(JScrollPane(Ui.table(tableModel, resizeOff = false)), BorderLayout.CENTER)
    }

    fun show(result: PerfResult?) {
        last = result
        if (result == null) {
            chart.tables = emptyList()
            tableModel.rows = emptyList()
            summary.removeAll(); summary.revalidate(); summary.repaint()
            return
        }
        chart.tables = result.tables
        chart.legend.repaint()
        tableModel.rows = result.tables.map { listOf(it.name, it.total, it.idxReads, it.seqReads, it.updates, it.deletes, it.inserts, it.backouts, it.purges, it.expunges) }
        fillSummary(result)
    }

    private fun fillSummary(r: PerfResult) {
        summary.removeAll()
        var row = 0
        fun heading(text: String) {
            summary.add(JLabel(text).apply { font = font.deriveFont(Font.BOLD, 13f); border = BorderFactory.createMatteBorder(0, 0, 1, 0, Color.GRAY) },
                GridBagConstraints().apply { gridx = 0; gridy = row++; gridwidth = 2; fill = GridBagConstraints.HORIZONTAL; insets = Insets(10, 8, 4, 8); weightx = 1.0 })
        }
        fun line(label: String, value: String) {
            summary.add(JLabel(label), GridBagConstraints().apply { gridx = 0; gridy = row; anchor = GridBagConstraints.WEST; insets = Insets(2, 14, 2, 8) })
            summary.add(JLabel(value), GridBagConstraints().apply { gridx = 1; gridy = row++; anchor = GridBagConstraints.EAST; insets = Insets(2, 8, 2, 14) })
        }
        fun ms(v: Double) = Duration.format(v)
        fun num(v: Long) = "%,d".format(v).replace(',', ' ')
        if (debug) {
            heading(t("debug.perf.time"))
            line(t("perf.execute"), ms(r.executeMs))
        } else {
            heading(t("perf.queryTime"))
            line(t("perf.prepare"), ms(r.prepareMs)); line(t("perf.execute"), ms(r.executeMs)); line(t("perf.fetch"), ms(r.fetchMs))
            line(t("perf.avgFetch"), ms(r.avgFetchMs))
        }
        heading(t("perf.memory"))
        line(t("perf.current"), num(r.memoryCurrent)); line(t("perf.max"), num(r.memoryMax)); line(t("perf.buffers"), num(r.buffers))
        heading(t("perf.operations"))
        line(t("perf.reads"), num(r.reads)); line(t("perf.writes"), num(r.writes)); line(t("perf.fetches"), num(r.fetches)); line(t("perf.marks"), num(r.marks))
        summary.add(
            Ui.button(t("perf.copy")) { last?.let { Ui.copyToClipboard(it.asText()) } },
            GridBagConstraints().apply { gridx = 0; gridy = row++; gridwidth = 2; insets = Insets(14, 8, 8, 8); fill = GridBagConstraints.HORIZONTAL },
        )
        summary.add(JPanel().apply { isOpaque = false }, GridBagConstraints().apply { gridx = 0; gridy = row; weighty = 1.0 })
        val width = (summary.preferredSize.width + summaryScroll.verticalScrollBar.preferredSize.width + 4).coerceAtLeast(280)
        if (summaryScroll.preferredSize.width != width) {
            summaryScroll.preferredSize = Dimension(width, 100)
            summaryScroll.parent?.revalidate()
        }
        summary.revalidate(); summary.repaint()
    }
}

/** Вкладка «Анализ плана»: дерево подробного плана и сводка доступа к таблицам. */
class PlanPanel : JPanel(BorderLayout()) {
    private val classic = javax.swing.JTextArea(" ").apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        border = BorderFactory.createEmptyBorder(6, 8, 6, 8)
        isOpaque = false
        font = UIManager.getFont("Label.font") ?: font
    }
    private val tree = JTree(DefaultTreeModel(DefaultMutableTreeNode("")))
    private val indexInfo = javax.swing.JEditorPane("text/html", " ").apply {
        isEditable = false
        isOpaque = false
        border = BorderFactory.createEmptyBorder(6, 8, 6, 8)
        putClientProperty(javax.swing.JEditorPane.HONOR_DISPLAY_PROPERTIES, true)
        font = UIManager.getFont("Label.font") ?: font
        addHyperlinkListener { e ->
            if (e.eventType == javax.swing.event.HyperlinkEvent.EventType.ACTIVATED && e.description.startsWith("proc:")) openProcedure?.invoke(e.description.removePrefix("proc:"))
        }
    }
    private var indexSeq = 0
    private var lastIndex: IndexDescription? = null
    private var compactIndex = false

    /** Короткие поля (уникальный, порядок, статус) идут в одну строку, если иначе всё не помещается по высоте. */
    private fun renderIndex() {
        val i = lastIndex
        if (i == null) { indexInfo.text = " "; return }
        indexInfo.text = indexHtml(i, false)
        val h = (indexInfo.parent as? javax.swing.JViewport)?.height ?: 0
        compactIndex = h > 0 && indexInfo.preferredSize.height > h
        if (compactIndex) indexInfo.text = indexHtml(i, true)
        indexInfo.caretPosition = 0
        indexInfo.scrollRectToVisible(java.awt.Rectangle(0, 0, 1, 1))
    }
    /** Читает расшифровку индекса в фоне; задаёт владелец вкладки (нужна база). Без неё строка расшифровки пуста. */
    var db: (() -> Db?)? = null
    /** Имена хранимых процедур базы (ВЕРХНИМ РЕГИСТРОМ), чтобы назвать в плане выборку из процедуры; без них узел без имени. */
    var procedures: (() -> Set<String>)? = null
    /** Открыть процедуру по двойному щелчку на узле плана. */
    var openProcedure: ((String) -> Unit)? = null
    private val accessModel = ReadOnlyModel(listOf(t("col.tableName"), t("plan.alias"), t("plan.access"), t("plan.indexes")))

    init {
        tree.isRootVisible = false
        tree.cellRenderer = object : DefaultTreeCellRenderer() {
            override fun getTreeCellRendererComponent(t: JTree, value: Any?, sel: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean): Component {
                super.getTreeCellRendererComponent(t, value, sel, expanded, leaf, row, hasFocus)
                val n = (value as? DefaultMutableTreeNode)?.userObject as? PlanNode
                icon = null
                if (n != null && !sel) {
                    foreground = when {
                        n.fullScan -> Color(0xC62828)
                        n.indexed -> Color(0x2E7D32)
                        n.sort -> Color(0xB36B00)
                        else -> Color.BLACK
                    }
                }
                if (n != null) font = t.font.deriveFont(if (n.fullScan || n.sort) Font.BOLD else Font.PLAIN)
                return this
            }
        }
        // «Индексы» забирает всю оставшуюся ширину, остальные столбцы по содержимому
        val accessTable = Ui.table(accessModel).apply {
            autoResizeMode = javax.swing.JTable.AUTO_RESIZE_ALL_COLUMNS
            // «Таблица» и «Индексы» делят остаток, «Алиас» и «Доступ» узкие и не растягиваются
            columnModel.getColumn(0).preferredWidth = 250
            columnModel.getColumn(3).preferredWidth = 250
            columnModel.getColumn(1).apply { minWidth = 50; maxWidth = 90; preferredWidth = 70 }
            columnModel.getColumn(2).apply { minWidth = 80; maxWidth = 150; preferredWidth = 120 }
        }
        val access = JScrollPane(accessTable)
        fun copy(text: String) = java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(text), null)
        fun treeText(): String {
            val sb = StringBuilder()
            fun walk(n: DefaultMutableTreeNode, depth: Int) {
                (n.userObject as? PlanNode)?.let { sb.append("    ".repeat(depth)).append(it.text).append('\n') }
                n.children().toList().forEach { walk(it as DefaultMutableTreeNode, depth + 1) }
            }
            (tree.model.root as DefaultMutableTreeNode).children().toList().forEach { walk(it as DefaultMutableTreeNode, 0) }
            return sb.toString().trimEnd()
        }
        val menu = JPopupMenu().apply {
            add(JMenuItem(t("plan.copyLine")).apply { addActionListener { copy(classic.text) } })
            add(JMenuItem(t("plan.copyTree")).apply { addActionListener { copy(treeText()) } })
        }
        classic.componentPopupMenu = menu
        tree.componentPopupMenu = menu
        tree.getInputMap(JComponent.WHEN_FOCUSED).put(
            KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_C, java.awt.Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx), "copyPlan")
        tree.actionMap.put("copyPlan", object : javax.swing.AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent?) { copy(treeText()) }
        })
        tree.addTreeSelectionListener { describeSelected() }
        indexInfo.addAncestorListener(object : javax.swing.event.AncestorListener {
            override fun ancestorAdded(e: javax.swing.event.AncestorEvent?) {
                (indexInfo.parent as? javax.swing.JViewport)?.addComponentListener(object : java.awt.event.ComponentAdapter() {
                    var last = 0
                    override fun componentResized(ev: java.awt.event.ComponentEvent?) {
                        val h = (indexInfo.parent as? javax.swing.JViewport)?.height ?: 0
                        if (h != last) { last = h; if (lastIndex != null) renderIndex() }
                    }
                })
                indexInfo.removeAncestorListener(this)
            }
            override fun ancestorRemoved(e: javax.swing.event.AncestorEvent?) {}
            override fun ancestorMoved(e: javax.swing.event.AncestorEvent?) {}
        })
        // дерево слева, расшифровка выбранного индекса справа: строк в дереве по одной на индекс, они короткие
        val top = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, JScrollPane(tree), JScrollPane(indexInfo).apply { border = BorderFactory.createLineBorder(javax.swing.UIManager.getColor("Component.borderColor") ?: java.awt.Color.GRAY) }).apply {
            resizeWeight = 0.7; border = null
            // начальное положение разделителя 70/30 ставится, когда у панели появилась ширина
            addComponentListener(object : java.awt.event.ComponentAdapter() {
                var done = false
                override fun componentResized(e: java.awt.event.ComponentEvent?) {
                    if (!done && width > 0) { done = true; setDividerLocation(0.7) }
                }
            })
        }
        add(classic, BorderLayout.NORTH)
        add(JSplitPane(JSplitPane.VERTICAL_SPLIT, top, access).apply { resizeWeight = 0.7 }, BorderLayout.CENTER)
    }

    private fun describeSelected() {
        val seq = ++indexSeq
        indexInfo.text = " "; lastIndex = null
        val treeNode = tree.lastSelectedPathComponent as? DefaultMutableTreeNode
        val node = treeNode?.userObject as? PlanNode ?: return
        // строка плана из процедуры: сама процедура или что-то внутри неё
        var up: DefaultMutableTreeNode? = treeNode
        while (up != null && (up.userObject as? PlanNode)?.procedure == null) up = up.parent as? DefaultMutableTreeNode
        (up?.userObject as? PlanNode)?.procedure?.let { proc ->
            val esc = proc.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            val href = proc.replace("\"", "")
            indexInfo.text = "<html><body style='font-family:sans-serif'>" + t("plan.fromProcedure") + "<br><a href='proc:$href'>$esc</a></body></html>"
            indexInfo.caretPosition = 0
            return
        }
        if (!node.indexed) return
        val name = Regex("\"([^\"]+)\"").find(node.text)?.groupValues?.get(1) ?: return
        val d = db?.invoke() ?: return
        Thread {
            val info = runCatching { d.indexDescription(name) }.getOrNull()
            javax.swing.SwingUtilities.invokeLater { if (seq == indexSeq) { lastIndex = info; renderIndex(); indexInfo.scrollRectToVisible(java.awt.Rectangle(0, 0, 1, 1)) } }
        }.apply { isDaemon = true }.start()
    }

    /** Те же сведения, что в редакторе индекса, но заголовок над значением, одним столбцом; для внешнего ключа ещё «Ссылается на». */
    private fun indexHtml(i: IndexDescription, compact: Boolean): String {
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val kind = when (i.constraintType) {
            "FOREIGN KEY" -> t("plan.idx.fk"); "PRIMARY KEY" -> t("plan.idx.pk"); "UNIQUE" -> t("plan.idx.uq"); else -> null
        }
        val fields = ArrayList<Pair<String, String>>()
        fields += t("col.name") to i.name
        fields += t("kind.tables") to i.relation
        fields += t("col.columns") to (i.expression ?: i.columns.joinToString(", "))
        fields += t("col.unique") to (if (i.unique) "✓" else "—")
        fields += t("col.direction") to (if (i.descending) "DESC" else "ASC")
        fields += t("col.status") to t(if (i.inactive) "index.inactive" else "index.active")
        fields += t("col.selectivity") to (i.selectivity?.let { "%.6f".format(it) } ?: "—")
        fields += t("col.constraint") to (i.constraintName?.let { if (kind != null) "$it ($kind)" else it } ?: "—")
        if (i.refTable != null) fields += t("plan.idx.refers") to i.refTable + " (" + i.refColumns.joinToString(", ") + ")"
        fun cell(f: Pair<String, String>, span: Int = 1) = "<td colspan='$span'><font color='gray' size='-1'>${esc(f.first)}</font><br>${esc(f.second)}</td>"
        val shortKeys = setOf(t("col.unique"), t("col.direction"), t("col.status"))
        val rows = if (!compact) fields.joinToString("") { "<tr>${cell(it)}</tr>" } else {
            val short = fields.filter { it.first in shortKeys }
            val sb = StringBuilder()
            var placed = false
            for (f in fields) {
                if (f.first in shortKeys) {
                    if (!placed) { placed = true; sb.append("<tr>").append(short.joinToString("") { cell(it) }).append("</tr>") }
                } else sb.append("<tr>").append(cell(f, short.size)).append("</tr>")
            }
            sb.toString()
        }
        return "<html><table cellspacing='0' cellpadding='4'>$rows</table></html>"
    }

    fun show(classicPlan: String?, explained: String?, sql: String? = null) {
        classic.text = classicPlan?.takeIf { it.isNotBlank() }?.replace(Regex("\\s*\\R\\s*"), " ") ?: t("plan.none")
        val roots = PlanParser.parse(explained.orEmpty()).ifEmpty { PlanParser.fromClassic(classicPlan.orEmpty(), PlanParser.aliases(sql.orEmpty()), PlanParser.procedureCalls(sql.orEmpty(), procedures?.invoke().orEmpty()), PlanParser.queryNames(sql.orEmpty())) }
        val root = DefaultMutableTreeNode("")
        fun add(parent: DefaultMutableTreeNode, n: PlanNode) {
            val node = DefaultMutableTreeNode(n)
            parent.add(node)
            n.children.forEach { add(node, it) }
        }
        roots.forEach { add(root, it) }
        tree.model = DefaultTreeModel(root)
        var i = 0
        while (i < tree.rowCount) tree.expandRow(i++)
        accessModel.rows = PlanParser.accessSummary(roots)
        if (roots.isNotEmpty()) tree.scrollPathToVisible(TreePath((root.firstChild as DefaultMutableTreeNode).path))
    }
}
