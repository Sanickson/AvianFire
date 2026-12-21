package avianfire

import java.awt.Color
import java.awt.Dimension
import java.math.BigDecimal
import java.math.MathContext
import javax.swing.BorderFactory
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JRadioButtonMenuItem
import javax.swing.SwingConstants
import javax.swing.event.ChangeEvent
import javax.swing.event.TableColumnModelEvent
import javax.swing.event.TableColumnModelListener

/** Итог под столбцом: название, значок (в ячейке вместо названия, чтобы итог помещался) и ключ подсказки с пояснением. */
enum class Aggregate(val title: String?, val symbol: String, val tipKey: String) {
    NONE(null, "▾", "agg.none.tip"),
    SUM("SUM", "Σ", "agg.sum.tip"),
    AVG("AVG", "μ", "agg.avg.tip"),
    COUNT("COUNT", "#", "agg.count.tip"),
    COUNT_DISTINCT("COUNT DISTINCT", "U", "agg.distinct.tip"),
    MAX("MAX", "↑", "agg.max.tip"),
    MIN("MIN", "↓", "agg.min.tip");

    /** Какие итоги имеют смысл для столбца этого типа. */
    fun allowedFor(type: ColType) = when (this) {
        NONE, COUNT -> true
        SUM, AVG -> type.numeric
        COUNT_DISTINCT, MAX, MIN -> type != ColType.BINARY && type != ColType.OTHER
    }
}

/** Накопитель одного итога по столбцу: значения подаются по одному, результат берётся [text]. */
class AggAcc(val col: GridColumn, val agg: Aggregate, val order: Comparator<Any?>) {
    var n = 0L
    var sum = BigDecimal.ZERO
    var best: Any? = null
    val distinct: HashSet<Any> = HashSet()

    fun add(v: Any?) {
        if (v == null) return
        n++
        when (agg) {
            Aggregate.SUM, Aggregate.AVG -> sum += when (v) {
                is BigDecimal -> v
                is java.math.BigInteger -> BigDecimal(v)
                is Double -> if (v.isFinite()) BigDecimal.valueOf(v) else return
                is Float -> if (v.isFinite()) BigDecimal.valueOf(v.toDouble()) else return
                is Number -> BigDecimal.valueOf(v.toLong())
                else -> return
            }
            Aggregate.COUNT_DISTINCT -> distinct += v
            Aggregate.MAX -> if (best == null || order.compare(v, best) > 0) best = v
            Aggregate.MIN -> if (best == null || order.compare(v, best) < 0) best = v
            else -> Unit
        }
    }

    fun text(f: GridFormat): String = when (agg) {
        Aggregate.COUNT -> f.integer(n)
        Aggregate.COUNT_DISTINCT -> f.integer(distinct.size.toLong())
        Aggregate.SUM -> if (n == 0L) "—" else f.text(col, sum)
        Aggregate.AVG -> if (n == 0L) "—" else f.average(sum.divide(BigDecimal.valueOf(n), MathContext.DECIMAL64))
        Aggregate.MAX, Aggregate.MIN -> best?.let { f.text(col, it) } ?: "—"
        Aggregate.NONE -> ""
    }
}

/**
 * Строка итогов под таблицей: у каждого столбца выбирается итог (щелчок по ячейке). Считается по показанным строкам
 * (после фильтра); NULL не учитываются, как в SQL. Ячейки стоят под столбцами и двигаются вместе с ними и с прокруткой.
 */
class GridFooter(private val grid: DataGrid, private val scroll: javax.swing.JScrollPane) : JPanel(null) {
    private val ops = HashMap<Int, Aggregate>()

    /** Выбранные итоги по столбцам (номера в модели). */
    val selected: Map<Int, Aggregate> get() = ops
    private var cells: List<JLabel> = emptyList()
    private val timer = javax.swing.Timer(150) { compute() }.apply { isRepeats = false }

    init {
        border = BorderFactory.createMatteBorder(1, 0, 0, 0, Color(0xD5DAE1))
        preferredSize = Dimension(10, 26)
        val table = grid.table
        table.columnModel.addColumnModelListener(object : TableColumnModelListener {
            override fun columnAdded(e: TableColumnModelEvent) = place()
            override fun columnRemoved(e: TableColumnModelEvent) = place()
            override fun columnMoved(e: TableColumnModelEvent) = place()
            override fun columnMarginChanged(e: ChangeEvent) = place()
            override fun columnSelectionChanged(e: javax.swing.event.ListSelectionEvent) = Unit
        })
        scroll.viewport.addChangeListener { place() }
        addComponentListener(object : java.awt.event.ComponentAdapter() {
            override fun componentResized(e: java.awt.event.ComponentEvent) = place()
        })
    }

    /** Новая модель: итоги сбрасываются, ячейки создаются заново. */
    fun reset() {
        ops.clear()
        removeAll()
        cells = grid.model.columns.indices.map { mc -> cell(mc) }
        cells.forEach { add(it) }
        place()
        revalidate()
        repaint()
        schedule()
    }

    /** Возвращает выбранные итоги после перечитывания данных тех же столбцов. */
    fun restore(selected: Map<Int, Aggregate>) {
        ops.putAll(selected)
        compute()
    }

    /** Выбирает итог столбца программно (то же, что выбор в меню ячейки). */
    fun choose(mc: Int, agg: Aggregate) {
        if (agg == Aggregate.NONE) ops.remove(mc) else ops[mc] = agg
        compute()
    }

    fun cellText(mc: Int): String = cells[mc].text

    fun schedule() { if (isVisible) timer.restart() }

    override fun setVisible(value: Boolean) {
        super.setVisible(value)
        if (value) { place(); compute() }
    }

    private fun cell(mc: Int) = JLabel("▾", SwingConstants.RIGHT).apply {
        foreground = Color.GRAY
        isOpaque = true
        background = Color(0xF4F7FB)
        border = BorderFactory.createCompoundBorder(
            BorderFactory.createMatteBorder(0, 0, 0, 1, Color(0xD5DAE1)), BorderFactory.createEmptyBorder(0, 4, 0, 6),
        )
        toolTipText = t("footer.tip")
        addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mousePressed(e: java.awt.event.MouseEvent) = menu(mc, this@apply, e)
        })
    }

    private fun menu(mc: Int, source: java.awt.Component, e: java.awt.event.MouseEvent) {
        if (mc == grid.checkColumn) return // у столбца галочек вместо итога число отмеченных, выбирать нечего
        val type = grid.model.columns[mc].kind
        val popup = JPopupMenu()
        val group = javax.swing.ButtonGroup()
        for (a in Aggregate.entries) {
            if (!a.allowedFor(type)) continue
            popup.add(JRadioButtonMenuItem("${a.symbol}   ${a.title ?: t("footer.none")}", (ops[mc] ?: Aggregate.NONE) == a).apply {
                toolTipText = t(a.tipKey)
                group.add(this)
                addActionListener { if (a == Aggregate.NONE) ops.remove(mc) else ops[mc] = a; compute() }
            })
        }
        popup.show(source, e.x, e.y)
    }

    /** Ставит ячейки под столбцы с учётом порядка, ширины и горизонтальной прокрутки. */
    private fun place() {
        if (cells.size != grid.model.columnCount) return
        val table = grid.table
        val offset = scroll.viewport.viewPosition.x
        val height = height.takeIf { it > 0 } ?: preferredSize.height
        cells.forEachIndexed { mc, label ->
            val vc = table.convertColumnIndexToView(mc)
            if (vc < 0) { label.isVisible = false; return@forEachIndexed }
            val r = table.tableHeader.getHeaderRect(vc)
            label.isVisible = true
            label.setBounds(r.x - offset, 0, r.width, height)
        }
        repaint()
    }

    private fun compute() {
        if (cells.size != grid.model.columnCount) return
        val m = grid.model
        val accs = HashMap<Int, AggAcc>()
        for ((mc, agg) in ops) accs[mc] = AggAcc(m.columns[mc], agg, grid.comparatorOf(m.columns[mc]))
        if (accs.isNotEmpty()) grid.forEachVisible { row -> for ((mc, a) in accs) a.add(row[mc]) }
        val f = GridFormat.current()
        val note = if (grid.partial) t("footer.partial", grid.visibleCount) else t("footer.rows", grid.visibleCount)
        val check = grid.checkColumn
        var checked = 0
        if (check in cells.indices) grid.forEachVisible { row -> if (row[check] == true) checked++ }
        cells.forEachIndexed { mc, label ->
            if (mc == check) {
                // столбец галочек: число отмеченных среди показанных строк
                label.text = f.integer(checked.toLong())
                label.foreground = Color.BLACK
                label.toolTipText = t("grid.checked.tip", checked) + ". " + note
                return@forEachIndexed
            }
            val a = accs[mc]
            if (a == null) {
                label.text = "▾"
                label.foreground = Color.GRAY
                label.toolTipText = t("footer.tip")
            } else {
                label.text = "${a.agg.symbol} ${a.text(f)}"
                label.foreground = Color.BLACK
                label.toolTipText = "${a.agg.title}: ${t(a.agg.tipKey)}. $note"
            }
        }
        grid.totalsChanged()
    }
}
