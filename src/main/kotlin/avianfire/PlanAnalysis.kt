package avianfire

import avianfire.debug.PlanReview
import avianfire.debug.PlanReviewer
import avianfire.debug.ProcDef
import avianfire.debug.ProcPlans
import avianfire.debug.TypeResolver
import avianfire.debug.DbPlanStats
import avianfire.debug.failedEstimate
import java.awt.BorderLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.sql.Connection
import java.sql.Types
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JProgressBar
import javax.swing.SwingUtilities

/** Одно место с замечаниями: запрос [sql] объекта [name] вида [kind], [line] в тексте редактора объекта. */
internal class PlanHit(val kind: Kind, val name: String, val line: Int, val review: PlanReview, val sql: String)

/** Один запрос объекта: оператор ([verb]: `SELECT`, `FOR SELECT`…), строка в редакторе, текст, проверка ([review] `null`: плана нет, причина в [error]). */
internal class PlanStmt(val verb: String, val line: Int, val sql: String, val review: PlanReview?, val error: String?)

/** Результат по одному объекту: все запросы тела ([statements]) и места с замечаниями ([hits]). */
internal class PlanObject(val kind: Kind, val name: String, val statements: List<PlanStmt>, val hits: List<PlanHit>) {
    val queries get() = statements.size
    /** Запросы с ошибкой оценки: плана нет или не удалось оценить размер таблицы (столбец «О»). */
    val errors get() = statements.count { it.review.failedEstimate }
    /** Запросов с предупреждениями и запросов со справочными замечаниями (запрос с обоими считается в оба счётчика). */
    val warnings get() = hits.count { it.review.warnings > 0 }
    val notes get() = hits.count { it.review.infos > 0 }
}

/** Итог обхода: объекты с запросами и число не разобранных. */
internal class PlanScanResult(val objects: List<PlanObject>, val checked: Int, val unparsed: Int)

/**
 * Проверка планов всех процедур, хранимых функций и триггеров таблиц базы (Firebird 3+): для каждого объекта планы запросов тела
 * готовятся без выполнения ([ProcPlans]) и проверяются [PlanReviewer] на статистике индексов ([DbPlanStats]).
 * Работа идёт на собственном соединении (общее из пула остаётся свободным), между объектами проверяется остановка.
 */
internal object PlanScanner {
    const val BATCH = 64

    /** [onProgress] (сделано объектов, всего, результаты по объектам) вызывается после каждого объекта; [cancelled] проверяется между объектами. */
    fun scan(
        engine: Engine, c: Connection, m: Metadata, categories: List<CategoryData>,
        cancelled: () -> Boolean, onProgress: (done: Int, total: Int, objects: List<PlanObject>) -> Unit,
    ): PlanScanResult {
        fun names(kind: Kind) = categories.firstOrNull { it.kind == kind }?.names.orEmpty()
        val procedures = names(Kind.PROCEDURES); val functions = names(Kind.INTERNAL_FUNCTIONS); val triggers = names(Kind.TRIGGERS)
        val total = procedures.size + functions.size + triggers.size
        val resolver = TypeResolver(m)
        val planner = ProcPlans(ProcPlans.planner(c, engine)) { resolver.resolve(it) }
        val stats = DbPlanStats(c)
        val results = ArrayList<PlanObject>()
        var done = 0; var unparsed = 0
        val columnsOf = HashMap<String, List<ColumnInfo>>()

        fun check(kind: Kind, name: String, def: ProcDef, shift: Int) {
            val plans = try { planner.collect(def) } catch (e: Exception) { unparsed++; return }
            if (plans.isEmpty()) return
            val found = ArrayList<PlanHit>()
            val all = ArrayList<PlanStmt>()
            for (p in plans) {
                val explained = p.explained?.takeIf { p.error == null }
                var failure = p.error
                val review = explained?.let { try { PlanReviewer.review(it, stats, p.sql) } catch (e: Exception) { failure = e.message; null } }
                all += PlanStmt(p.kind, p.line + shift, p.sql, review, if (review == null) failure else null)
                if (review != null && review.findings.isNotEmpty()) found += PlanHit(kind, name, p.line + shift, review, p.sql)
            }
            results += PlanObject(kind, name, all, found)
        }

        fun step() { done++; onProgress(done, total, results) }

        for (chunk in procedures.chunked(BATCH)) {
            val infos = m.procedures(chunk)
            for (name in chunk) {
                if (cancelled()) return PlanScanResult(results, done, unparsed)
                val info = infos[name.trim()]
                if (info == null) unparsed++ else {
                    val def = try { ProcDef.from(info) } catch (e: Exception) { null }
                    if (def == null) unparsed++ else check(Kind.PROCEDURES, name, def, shift(Ddl.routineHeader(info.kind, info.name, info.inputs, info.outputs, info.returns, deterministic = info.deterministic), info.source))
                }
                step()
            }
        }
        for (chunk in functions.chunked(BATCH)) {
            val infos = m.functions(chunk)
            for (name in chunk) {
                if (cancelled()) return PlanScanResult(results, done, unparsed)
                val info = infos[name.trim()]
                if (info == null) unparsed++ else {
                    val def = try { ProcDef.from(info) } catch (e: Exception) { null }
                    if (def == null) unparsed++ else check(Kind.INTERNAL_FUNCTIONS, name, def, shift(Ddl.routineHeader(info.kind, info.name, info.inputs, info.outputs, info.returns, deterministic = info.deterministic), info.source))
                }
                step()
            }
        }
        for (chunk in triggers.chunked(BATCH)) {
            val infos = m.triggers(chunk)
            for (name in chunk) {
                if (cancelled()) return PlanScanResult(results, done, unparsed)
                val info = infos[name.trim()]
                // триггеры на события базы и DDL-триггеры не разбираются (как в отладчике)
                if (info != null && info.relation != null && !info.isDdl && !info.isDatabase) {
                    val columns = columnsOf.getOrPut(info.relation.trim()) { m.columns(info.relation.trim()) }
                    val def = try { ProcDef.fromTrigger(info, columns) } catch (e: Exception) { null }
                    if (def == null) unparsed++ else check(Kind.TRIGGERS, name, def, shift(Ddl.triggerHeader(info), info.source))
                }
                step()
            }
        }
        return PlanScanResult(results, done, unparsed)
    }

    /** Тело в редакторе идёт после заголовка и перевода строки, а ведущие пустые строки источника отброшены ([Ddl.sourceBody]). */
    private fun shift(header: String, source: String): Int =
        header.count { it == '\n' } + 1 - source.takeWhile { it == '\r' || it == '\n' }.count { it == '\n' }
}

/**
 * Вкладка «Анализ планов» (меню «Инструменты»): проверка планов всех процедур, функций и триггеров базы. Вверху ход проверки (полоса,
 * счётчик, «Остановить»), ниже общая таблица объектов (тип значком, наименование, запросов всего, с предупреждениями, со справочными
 * замечаниями, ошибками оценки; фильтр, группировка, выгрузка) и строка итогов. Двойной щелчок открывает объект на первом запросе с
 * замечаниями, «Подробно» окошко со списком запросов объекта и их замечаниями. Результат нигде не хранится: «Проверить заново».
 */
class PlanAnalysisTab(host: EditorHost) : ObjectTab(host, Kind.PROCEDURES, null) {
    private val grid = DataGrid().apply { exportName = "plan-analysis" }
    private val progress = JProgressBar(0, 1).apply { isStringPainted = false }
    private val progressText = JLabel(" ")
    private val stopButton = Ui.button(t("plans.stop")) { cancel = true; progressText.text = t("plans.stopping") }
    private val analyzeButton = Ui.iconButton("refresh", t("plans.analyze"), null) { reload() }
    private val progressPanel = JPanel(BorderLayout(8, 0)).apply {
        border = BorderFactory.createEmptyBorder(6, 10, 6, 10)
        add(progressText, BorderLayout.WEST)
        add(progress, BorderLayout.CENTER)
        add(stopButton, BorderLayout.EAST)
        isVisible = false
    }

    /** Область содержимого: либо одна таблица объектов, либо таблица сверху (40% высоты) и подробности выбранного объекта снизу (60%). */
    private val content = JPanel(BorderLayout())
    private var detailSplit: javax.swing.JSplitPane? = null
    private var detailFor: PlanObject? = null

    @Volatile private var cancel = false
    private var running = false
    private var objects: List<PlanObject> = emptyList()
    override val tabIcon: javax.swing.Icon get() = Icons.action("search")
    private val iconLabel = JLabel().apply { isOpaque = true; horizontalAlignment = javax.swing.SwingConstants.CENTER }

    init {
        grid.addLeading(analyzeButton)
        grid.addLeading(javax.swing.Box.createHorizontalStrut(10))
        // обычный щелчок по строке открывает «Подробно» (если закрыто), смена строки перестраивает его под выбранный объект; двойных щелчков нет
        grid.table.addMouseListener(object : MouseAdapter() {
            override fun mouseReleased(e: MouseEvent) {
                if (e.button == MouseEvent.BUTTON1 && grid.table.rowAtPoint(e.point) >= 0 && detailSplit == null) showDetails()
            }
        })
        grid.table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting && detailSplit != null) showDetails() }
        grid.headerTip = { column ->
            when (column) {
                KIND -> t("plans.col.kind.tip"); NAME -> t("plans.col.object.tip"); FLAG -> t("plans.col.flag.tip"); TOTAL -> t("plans.col.total.tip")
                WARN -> t("plans.col.warn.tip"); NOTE -> t("plans.col.note.tip"); NOPLAN -> t("plans.col.error.tip"); else -> null
            }
        }
        val top = JPanel(BorderLayout()).apply { add(stripe, BorderLayout.NORTH); add(progressPanel, BorderLayout.CENTER) }
        add(top, BorderLayout.NORTH)
        content.add(grid, BorderLayout.CENTER)
        add(content, BorderLayout.CENTER)
        showObjects(emptyList())
        reload()
    }

    private fun selected(): PlanObject? {
        val row = grid.table.selectedRow.takeIf { it >= 0 } ?: return null
        val name = grid.table.getValueAt(row, NAME)?.toString() ?: return null
        val kind = grid.table.getValueAt(row, KIND)?.toString()
        return objects.firstOrNull { it.name == name && it.kind.title == kind }
    }

    /** Двойной щелчок: объект на первом запросе с замечаниями (с предупреждением, если есть), иначе просто объект. */
    private fun openSelected() {
        val o = selected() ?: return
        val hit = o.hits.firstOrNull { it.review.warnings > 0 } ?: o.hits.firstOrNull()
        if (hit != null) host.openObjectAt(o.kind, o.name, hit.line, 1) else host.openObject(o.kind, o.name)
    }


    private fun closeDetails() {
        if (detailSplit == null) return
        detailSplit = null; detailFor = null
        content.removeAll()
        content.add(grid, BorderLayout.CENTER)
        content.revalidate(); content.repaint()
        grid.table.requestFocusInWindow()
    }

    /** Подробности объекта рядом с таблицей: слева его запросы с замечаниями (строка, предупреждения, справочные), справа замечания выбранного. */
    private fun showDetails() {
        val o = selected() ?: return
        // та же строка (таблица объектов перестраивается по ходу проверки): подробности не трогаем, чтобы не терять выбранный запрос
        if (detailSplit != null && detailFor?.let { it.kind == o.kind && it.name == o.name && it.statements.size == o.statements.size } == true) return
        detailFor = o
        val panel = avianfire.debug.PlanReviewPanel()
        val sqlArea = avianfire.debug.planSqlEditor(EditorContext.of(host))
        val sorted = o.statements.sortedWith(compareByDescending<PlanStmt> { it.review?.warnings ?: 0 }.thenByDescending { it.review?.infos ?: 0 }.thenByDescending { it.review.failedEstimate }.thenBy { it.line })
        val model = ReadOnlyModel(
            listOf(t("plans.col.stmt"), t("plans.col.line"), t("plans.col.warn.short"), t("plans.col.note.short"), t("plans.col.error.short")),
            sorted.map { listOf(it.verb, it.line, it.review?.warnings ?: 0, it.review?.infos ?: 0, if (it.review.failedEstimate) 1 else 0) },
        )
        fun colored(column: Int, color: java.awt.Color?) = object : javax.swing.table.DefaultTableCellRenderer() {
            init { horizontalAlignment = RIGHT }
            override fun getTableCellRendererComponent(t: javax.swing.JTable, value: Any?, sel: Boolean, focus: Boolean, row: Int, col: Int): java.awt.Component {
                super.getTableCellRendererComponent(t, value, sel, focus, row, col)
                foreground = if (!sel && color != null && (value as? Number)?.toInt()?.let { it > 0 } == true) color else t.foreground
                return this
            }
        }
        val list = ZebraTable(model).apply {
            setSelectionMode(javax.swing.ListSelectionModel.SINGLE_SELECTION)
            columnModel.getColumn(2).cellRenderer = colored(2, Icons.noteColor(true))
            columnModel.getColumn(3).cellRenderer = colored(3, Icons.noteColor(false))
            columnModel.getColumn(4).cellRenderer = colored(4, Icons.errorColor())
            for (i in 2..4) columnModel.getColumn(i).apply { preferredWidth = 34; maxWidth = 44 }
            columnModel.getColumn(0).preferredWidth = 90
            columnModel.getColumn(1).preferredWidth = 54
            tableHeader.defaultRenderer.let { base ->
                tableHeader.defaultRenderer = javax.swing.table.TableCellRenderer { t, v, s, f, r, c ->
                    (base.getTableCellRendererComponent(t, v, s, f, r, c) as JLabel).also {
                        it.horizontalAlignment = if (c >= 2) javax.swing.SwingConstants.CENTER else javax.swing.SwingConstants.LEADING
                        it.toolTipText = when (c) { 2 -> t("plans.col.warn"); 3 -> t("plans.col.note"); 4 -> t("plans.col.error"); else -> null }
                    }
                }
            }
            selectionModel.addListSelectionListener {
                if (it.valueIsAdjusting || selectedRow < 0) return@addListSelectionListener
                val st = sorted[selectedRow]
                panel.show(st.review, false, st.error)
                sqlArea.text = st.sql
                sqlArea.caretPosition = 0
                sqlArea.discardAllEdits()
            }
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.clickCount == 2 && selectedRow >= 0) { val st = sorted[selectedRow]; host.openObjectAt(o.kind, o.name, st.line, 1) }
                }
            })
            if (sorted.isNotEmpty()) setRowSelectionInterval(0, 0)
        }
        val right = javax.swing.JSplitPane(javax.swing.JSplitPane.VERTICAL_SPLIT, org.fife.ui.rtextarea.RTextScrollPane(sqlArea), panel).apply { resizeWeight = 0.25; dividerLocation = 110 }
        val inner = javax.swing.JSplitPane(javax.swing.JSplitPane.HORIZONTAL_SPLIT, JScrollPane(list).apply { preferredSize = java.awt.Dimension(320, 100) }, right).apply { dividerLocation = 320 }
        val header = JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(4, 8, 4, 4)
            val prefix = t("plans.dialog", "\u0000").substringBefore('\u0000')
            val link = JLabel(o.name).apply {
                font = font.deriveFont(mapOf(java.awt.font.TextAttribute.UNDERLINE to java.awt.font.TextAttribute.UNDERLINE_ON, java.awt.font.TextAttribute.WEIGHT to java.awt.font.TextAttribute.WEIGHT_BOLD))
                foreground = javax.swing.UIManager.getColor("Component.accentColor") ?: java.awt.Color(0x2470B8)
                cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
                toolTipText = t("plans.open.tip")
                addMouseListener(object : MouseAdapter() { override fun mouseClicked(e: MouseEvent) { if (e.button == MouseEvent.BUTTON1) host.openObject(o.kind, o.name) } })
            }
            add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0)).apply {
                add(JLabel(prefix).apply { font = font.deriveFont(java.awt.Font.BOLD) }); add(link)
            }, BorderLayout.CENTER)
            add(Ui.iconButton("close", t("action.close"), null) { closeDetails() }, BorderLayout.EAST)
        }
        val detail = JPanel(BorderLayout()).apply { add(header, BorderLayout.NORTH); add(inner, BorderLayout.CENTER) }
        detail.registerKeyboardAction({ closeDetails() }, javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), javax.swing.JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
        val existing = detailSplit
        if (existing != null) {
            val location = existing.dividerLocation
            existing.rightComponent = detail
            existing.dividerLocation = location
        } else {
            val split = javax.swing.JSplitPane(javax.swing.JSplitPane.VERTICAL_SPLIT, grid, detail).apply { resizeWeight = 0.4; border = null }
            detailSplit = split
            content.removeAll()
            content.add(split, BorderLayout.CENTER)
            content.revalidate()
            // 40% высоты таблице объектов, 60% подробностям снизу
            SwingUtilities.invokeLater { split.setDividerLocation(0.4) }
        }
    }

    override fun reload() {
        if (running) return
        val db = host.dbProvider() ?: return showError(IllegalStateException(t("sql.notConnected", entry.name)))
        val categories = host.objectsProvider() ?: return
        running = true
        cancel = false
        analyzeButton.isEnabled = false
        progressPanel.isVisible = true
        progress.isIndeterminate = true
        progressText.text = t("plans.reading")
        stripe.busy = true
        errorPanel.reset()
        Thread({
            val result = runCatching {
                val c = db.openConnection(TxKind.DATA)
                try {
                    c.isReadOnly = true
                    c.autoCommit = true
                    PlanScanner.scan(db.engine, c, db.engine.metadata(c), categories, { cancel }) { done, total, found ->
                        val snapshot = found.toList()
                        SwingUtilities.invokeLater { if (running) showProgress(done, total, snapshot) }
                    }
                } finally {
                    db.release(c)
                }
            }
            SwingUtilities.invokeLater { finish(result) }
        }, "avianfire-plan-analysis").apply { isDaemon = true }.start()
    }

    private var lastShown = 0L

    /** Ход: число объектов и мест с замечаниями; таблица обновляется не чаще раза в полсекунды, чтобы не тормозить проверку. */
    private fun showProgress(done: Int, total: Int, found: List<PlanObject>) {
        progress.isIndeterminate = false
        progress.maximum = total.coerceAtLeast(1)
        progress.value = done
        if (!cancel) progressText.text = t("plans.progress", done, total, found.sumOf { it.hits.size })
        val now = System.currentTimeMillis()
        if (now - lastShown > 500) { lastShown = now; showObjects(found) }
    }

    private fun finish(result: Result<PlanScanResult>) {
        running = false
        analyzeButton.isEnabled = true
        progressPanel.isVisible = false
        stripe.busy = false
        result.onSuccess { r ->
            showObjects(r.objects)
            val summary = t("plans.done", r.checked, r.objects.sumOf { it.queries }, r.objects.sumOf { it.hits.size })
            // итоги по объектам и запросам в строке итогов таблицы, здесь только то, чего там нет
            grid.setInfo("")
            if (cancel) notices.warning(t("plans.stopped"), always = true)
            else notices.success(summary, always = false)
            if (r.unparsed > 0) notices.warning(t("plans.unparsed", r.unparsed), always = false)
        }.onFailure {
            showObjects(objects)
            host.dbProvider()?.noteFailure(it)
            showError(it)
        }
    }

    private fun showObjects(found: List<PlanObject>) {
        objects = found
        val rows = found.sortedWith(compareByDescending<PlanObject> { it.warnings }.thenByDescending { it.notes }.thenBy { it.name }).map {
            // галочка (true или пусто: итог «число» считает непустые) у объекта с предупреждениями, замечаниями или ошибками оценки
            arrayOf<Any?>(it.kind.title, it.name, if (it.warnings > 0 || it.notes > 0 || it.errors > 0) true else null, it.queries, it.warnings, it.notes, it.errors)
        }
        grid.setModel(GridModel(COLUMNS, ArrayList(rows)), keepView = true)
        decorate()
        grid.showFooter(mapOf(NAME to Aggregate.COUNT, FLAG to Aggregate.COUNT, TOTAL to Aggregate.SUM, WARN to Aggregate.SUM, NOTE to Aggregate.SUM, NOPLAN to Aggregate.SUM))
        grid.setInfo("")
    }

    /** Тип объекта значком (название в подсказке, для фильтра и группировки оно в значении ячейки), числа с замечаниями цветом значков. */
    private fun decorate() {
        val columns = grid.table.columnModel
        for (i in 0 until columns.columnCount) {
            val column = columns.getColumn(i)
            when (column.modelIndex) {
                KIND -> {
                    column.maxWidth = 60; column.preferredWidth = 50
                    column.cellRenderer = javax.swing.table.TableCellRenderer { t, value, selected, focus, row, col ->
                        val base = t.getDefaultRenderer(Any::class.java).getTableCellRendererComponent(t, value, selected, focus, row, col) as javax.swing.JComponent
                        iconLabel.background = base.background
                        iconLabel.border = base.border
                        iconLabel.icon = objects.firstOrNull { it.kind.title == value }?.let { Icons.of(it.kind) }
                        iconLabel.toolTipText = value?.toString()
                        iconLabel
                    }
                }
                FLAG -> {
                    column.maxWidth = 70; column.preferredWidth = 60
                    column.cellRenderer = object : javax.swing.table.DefaultTableCellRenderer() {
                        init { horizontalAlignment = CENTER }
                        override fun getTableCellRendererComponent(t: javax.swing.JTable, value: Any?, sel: Boolean, focus: Boolean, row: Int, col: Int): java.awt.Component {
                            super.getTableCellRendererComponent(t, if (value == true) "\u2713" else "", sel, focus, row, col)
                            foreground = if (!sel && value == true) Icons.noteColor(true) else t.foreground
                            return this
                        }
                    }
                }
                WARN, NOTE, NOPLAN -> {
                    val color = if (column.modelIndex == NOPLAN) Icons.errorColor() else Icons.noteColor(column.modelIndex == WARN)
                    column.cellRenderer = object : javax.swing.table.DefaultTableCellRenderer() {
                        init { horizontalAlignment = RIGHT }
                        override fun getTableCellRendererComponent(t: javax.swing.JTable, value: Any?, sel: Boolean, focus: Boolean, row: Int, col: Int): java.awt.Component {
                            super.getTableCellRendererComponent(t, value, sel, focus, row, col)
                            foreground = if (!sel && (value as? Number)?.toInt()?.let { it > 0 } == true) color else t.foreground
                            return this
                        }
                    }
                }
            }
        }
    }

    override fun dispose() { cancel = true; super.dispose() }

    private companion object {
        const val KIND = 0
        const val NAME = 1
        const val FLAG = 2
        const val TOTAL = 3
        const val WARN = 4
        const val NOTE = 5
        const val NOPLAN = 6

        val COLUMNS = listOf(
            GridColumn(t("plans.col.kind"), Types.VARCHAR, 0, false, "VARCHAR"),
            GridColumn(t("plans.col.object"), Types.VARCHAR, 0, false, "VARCHAR"),
            GridColumn(t("plans.col.flag"), Types.BOOLEAN, 0, false, "BOOLEAN"),
            GridColumn(t("plans.col.total"), Types.INTEGER, 0, false, "INTEGER"),
            GridColumn(t("plans.col.warn"), Types.INTEGER, 0, false, "INTEGER"),
            GridColumn(t("plans.col.note"), Types.INTEGER, 0, false, "INTEGER"),
            GridColumn(t("plans.col.error"), Types.INTEGER, 0, false, "INTEGER"),
        )
    }
}
