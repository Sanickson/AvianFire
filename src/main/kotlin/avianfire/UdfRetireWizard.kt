package avianfire

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.sql.Types
import java.util.concurrent.CancellationException
import javax.swing.BorderFactory
import javax.swing.DefaultCellEditor
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTable
import javax.swing.UIManager
import javax.swing.event.HyperlinkEvent
import javax.swing.table.TableCellRenderer

/**
 * Мастер отказа от внешних функций (UDF) сразу по всей базе: анализ всех UDF одним проходом ([UdfAnalyzer]), таблица «функция → как от неё
 * отказаться» на общей таблице данных [DataGrid] (фильтр, группировка, выгрузка) и общий скрипт по отмеченным ([UdfRetirement.planMany]),
 * который открывается в редакторе скриптов со сравнением «в базе сейчас / после скрипта». Ячейка «Замена» открывает окно выбора замены ([UdfRetireDialog.pick]); свои замены хранятся по базе
 * ([DbEntry.udfTemplates]). Галочки выбора строк даёт сама таблица (`DataGrid.checkColumn`): галочка в левом верхнем углу отмечает и снимает все показанные функции. Результат анализа нигде не
 * сохраняется: он пересчитывается при открытии и по кнопке «Анализ заново».
 */
class UdfRetireWizardTab(host: EditorHost) : ObjectTab(host, Kind.FUNCTIONS, null) {
    private val grid = DataGrid().apply { checkColumn = CHECK; exportName = "udf" }
    private val details = JEditorPane("text/html", "").apply {
        isEditable = false
        putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, true)
        border = BorderFactory.createEmptyBorder(8, 10, 8, 10)
        addHyperlinkListener { e -> if (e.eventType == HyperlinkEvent.EventType.ACTIVATED) openLink(e.description) }
    }
    private val analyzeButton = Ui.iconButton("refresh", t("udf.wiz.analyze"), null) { reload() }
    private val stopButton = Ui.iconButton("stop", t("udf.wiz.stop"), null) { cancel = true }.apply { isVisible = false }
    private val buildButton = Ui.button(t("udf.wiz.build", 0)) { buildScript() }
    /** Версия, для которой строятся замены: на базе старее 3.0 как для новой ([UdfRetirement.planningVersion]); скрипт открывается с предупреждением. */
    private val serverVersion: FbVersion get() = UdfRetirement.planningVersion(host.version())
    private val legacyBase: Boolean get() = UdfRetirement.isLegacy(host.version())

    /** Строки анализа; строка таблицы с тем же номером в [GridModel.rows] (фильтр и группировка живут в самой таблице). */
    private var all: List<UdfRow> = emptyList()
    private var analysis: UdfAnalysis? = null

    /** Отмеченные функции (по имени): набор из таблицы, который пережил бы новый анализ. */
    private fun checkedNames(): Set<String> = grid.checkedRows().mapNotNullTo(HashSet()) { all.getOrNull(it)?.name }

    /** Отмеченные функции: по ним строится скрипт. */
    private fun checkedRows(): List<UdfRow> {
        val names = checkedNames()
        return all.filter { it.name in names }
    }

    /** Подтверждения из файла состояния: действуют, пока объекты с вызовом в строках те же, что при подтверждении (новый объект снимает подтверждение). */
    private fun applyConfirmations() {
        val lapsed = ArrayList<String>()
        all.forEach { row ->
            val saved = state.esConfirmed[row.name]?.toSet()
            val keys = row.esUsages.mapTo(HashSet()) { "${it.typeCode}:${it.name}" }
            row.esConfirmed = keys.isNotEmpty() && saved != null && saved.containsAll(keys)
            if (saved != null && !row.esConfirmed) lapsed += row.name
        }
        if (lapsed.isNotEmpty()) {
            lapsed.forEach { state.esConfirmed.remove(it) }
            UdfStateStore.save(entry, state)
            notices.warning(t("udf.wiz.es.lapsed", lapsed.joinToString(", ")), always = true)
        }
    }

    /**
     * UDF, которые нужно удалить раньше [row] (в этом же скрипте или раньше), но они ещё объявлены в базе и не отмечены: хранимая функция замены
     * (`RFUNC_SOFTROUND`) использует встроенные `round` и `power`, а пока одноимённые UDF объявлены, они их перекрывают.
     */
    private fun missingFirst(row: UdfRow): List<String> {
        val declared = all.mapTo(HashSet()) { it.name.uppercase() }
        val checked = checkedNames().mapTo(HashSet()) { it.uppercase() }
        return row.needsDroppedFirst.filter { it in declared && it !in checked }.sorted()
    }

    private var building = false

    /** Ячейка кружка статуса: свой компонент, чтобы значок не попадал в ячейки других столбцов через общий рисователь таблицы. */
    private val lightLabel = javax.swing.JLabel().apply { isOpaque = true; horizontalAlignment = javax.swing.SwingConstants.CENTER }

    /** Состояние мастера по этой базе (свои замены, подтверждённые места в строках): отдельный файл, [UdfStateStore]. */
    private val state: UdfState = run {
        val hadId = entry.id.isNotEmpty()
        UdfStateStore.load(entry) { host.saveEntry() }.also { if (!hadId) host.saveEntry() }
    }

    @Volatile private var cancel = false
    private var running = false

    init {
        // «Анализ заново» и «Остановить» отдельной группой, затем главное действие со значком запуска и отступом от сведений о строках
        buildButton.icon = Icons.action("run")
        buildButton.iconTextGap = 6
        grid.addLeading(analyzeButton)
        grid.addLeading(stopButton)
        grid.addLeading(javax.swing.JToolBar.Separator())
        grid.addLeading(buildButton)
        grid.addLeading(javax.swing.Box.createHorizontalStrut(10))
        grid.rowCheckable = { all.getOrNull(it)?.let { r -> r.selectable && missingFirst(r).isEmpty() } == true }
        grid.onCheckRejected = { row ->
            all.getOrNull(row)?.let { r ->
                val first = missingFirst(r)
                when {
                    r.selectable && first.isNotEmpty() -> notices.warning(t("udf.wiz.cannotCheckFirst", r.name, first.joinToString(", ")), always = true)
                    else -> notices.warning(t(if (r.replacementReady) "udf.wiz.cannotCheckEs" else "udf.wiz.cannotCheck", r.name, r.esUsages.size), always = true)
                }
            }
        }
        grid.onCheckedChanged = { updateBuildState() }
        grid.extraCellMenu = { row, _ -> cellMenu(row) }
        grid.table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showDetails() }
        grid.table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.button != MouseEvent.BUTTON1) return
                val (row, column) = cellAt(e) ?: return
                // двойной щелчок по ES: места в строках проверены (включить функцию в скрипт можно) или нет
                if (column == ES && e.clickCount == 2 && row.esUsages.isNotEmpty()) return toggleEs(row)
                if (e.clickCount != 1) return
                if (column == REPLACEMENT && row.status != UdfStatus.UNUSED) pickReplacement(row)
            }
        })
        // рука над ячейкой «Замена»: по ней можно щёлкнуть
        // подсказки: заголовок «Ст» (что за столбец и все цвета), ячейки статуса, ES и замены
        grid.headerTip = { column -> when (column) { LIGHT -> lightHeaderHtml(); OTHERS -> "<html>" + esc(t("udf.wiz.others.tip")).replace("\n", "<br>") + "</html>"; else -> null } }
        grid.cellTip = { dataRow, column ->
            val r = all.getOrNull(dataRow)
            when {
                r == null -> null
                column == LIGHT -> lightHtml(r)
                column == ES && r.esUsages.isNotEmpty() -> t(if (r.esConfirmed) "udf.wiz.es.tip.confirmed" else "udf.wiz.es.tip.pending", r.esUsages.size)
                column == OTHERS && r.others.isNotEmpty() -> "<html>" + esc(t("udf.wiz.others.tip")).replace("\n", "<br>") + "</html>"
                column == REPLACEMENT && r.status != UdfStatus.UNUSED -> t("udf.wiz.replacement.tip")
                else -> null
            }
        }
        grid.table.addMouseMotionListener(object : MouseAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val hit = cellAt(e)
                grid.table.cursor = java.awt.Cursor.getPredefinedCursor(if (hit != null && ((hit.second == REPLACEMENT && hit.first.status != UdfStatus.UNUSED) || (hit.second == ES && hit.first.esUsages.isNotEmpty()))) java.awt.Cursor.HAND_CURSOR else java.awt.Cursor.DEFAULT_CURSOR)
            }
        })
        val split = JSplitPane(JSplitPane.VERTICAL_SPLIT, grid, JScrollPane(details)).apply { resizeWeight = 0.6; Ui.quietDivider(this) }
        add(stripe, BorderLayout.NORTH)
        add(split, BorderLayout.CENTER)
        showDetails()
        reload()
    }

    override fun reload() {
        if (running) return
        running = true
        cancel = false
        analyzeButton.isEnabled = false
        stopButton.isVisible = true
        grid.setInfo(t("udf.wiz.running"))
        val version = serverVersion
        val templates = state.templates.toMap()
        userAsync({ m, _ -> UdfAnalyzer.analyze(m, version, templates) { if (cancel) throw CancellationException() } }) { r ->
            running = false
            analyzeButton.isEnabled = true
            stopButton.isVisible = false
            r.onSuccess { a ->
                val keep = checkedNames()
                analysis = a
                all = a.sortedRows()
                applyConfirmations()
                showRows(keep)
                updateBuildState()
                showDetails()
            }.onFailure {
                grid.setInfo(countText())
                if (!(it is CancellationException || it.cause is CancellationException)) showError(it) else grid.setInfo(t("udf.wiz.stopped"))
            }
        }
    }

    override fun dispose() { cancel = true; super.dispose() }

    // ---------- таблица

    private fun rowOf(r: UdfRow, checked: Boolean): Array<Any?> = arrayOf(checked && r.selectable, r.name, r.light.label(), r.module, statusLabel(r), r.objectCount, r.esUsages.size, r.others.size, replacementText(r))

    /** Строки анализа в таблицу (функции из [checked] остаются отмеченными); фильтр, группировка и поиск, если они были, остаются. */
    private fun showRows(checked: Set<String>) {
        val model = GridModel(COLUMNS, ArrayList(all.map { rowOf(it, it.name in checked) }))
        grid.setModel(model, keepView = true)
        grid.setInfo(countText())
        decorate()
    }

    private fun countText() = t("udf.wiz.count", all.size)

    /** Вид столбцов (галочки, цвет статуса, ссылка в «Замене») ставится заново после каждой смены модели: таблица создаёт столбцы заново. */
    private fun decorate() {
        val columns = grid.table.columnModel
        for (i in 0 until columns.columnCount) {
            val column = columns.getColumn(i)
            when (column.modelIndex) {
                STATUS -> column.cellRenderer = styled { c, row, selected -> if (row != null) if (!selected) c.foreground = if (row.needsAttention) ATTENTION else statusColor(row.status) }
                // только кружок цвета состояния; название (для группировки, фильтра и сортировки) стоит в значении ячейки и в подсказке.
                // Свой рисователь: у общего значок остался бы в ячейках других столбцов
                LIGHT -> column.cellRenderer = TableCellRenderer { t, value, selected, focus, row, col ->
                    val base = t.getDefaultRenderer(Any::class.java).getTableCellRendererComponent(t, value, selected, focus, row, col) as JComponent
                    lightLabel.background = base.background
                    lightLabel.border = base.border
                    lightLabel.icon = rowAtView(row)?.let { lightIcon(it.light) }
                    lightLabel
                }
                ES -> column.cellRenderer = styled { c, row, selected ->
                    val n = row?.esUsages?.size ?: 0
                    if (row != null && n > 0) {
                        (c as? javax.swing.JLabel)?.let { it.text = (if (row.esConfirmed) "\u2713 " else "") + n }
                        if (!selected) c.foreground = if (row.esConfirmed) Color(0x2E7D32) else ATTENTION
                    }
                }
                OTHERS -> column.cellRenderer = styled { c, row, selected ->
                    if (row != null && row.others.isNotEmpty() && !selected) c.foreground = ATTENTION
                }
                REPLACEMENT -> column.cellRenderer = styled { c, row, selected ->
                    val clickable = row != null && row.status != UdfStatus.UNUSED
                    if (clickable) c.font = c.font.deriveFont(mapOf(java.awt.font.TextAttribute.UNDERLINE to java.awt.font.TextAttribute.UNDERLINE_ON))
                    if (!selected) c.foreground = if (clickable) Color(0x1A73E8) else Color.GRAY
                }
            }
        }
        grid.table.tableHeader.repaint()
    }

    /** Строка анализа в [row] таблицы на экране (null: строка группы). */
    private fun rowAtView(viewRow: Int): UdfRow? = grid.dataRowAt(viewRow)?.let { all.getOrNull(it) }

    /** Строка анализа и столбец модели под мышью. */
    private fun cellAt(e: MouseEvent): Pair<UdfRow, Int>? {
        val vr = grid.table.rowAtPoint(e.point)
        val vc = grid.table.columnAtPoint(e.point)
        if (vr < 0 || vc < 0) return null
        return (rowAtView(vr) ?: return null) to grid.table.convertColumnIndexToModel(vc)
    }

    /** Рисует ячейку общей таблицей (подсветка найденного фильтром сохраняется), потом [adjust] меняет цвет и шрифт. */
    private fun styled(adjust: (JComponent, UdfRow?, Boolean) -> Unit) = TableCellRenderer { t, value, selected, focus, row, column ->
        val c = t.getDefaultRenderer(Any::class.java).getTableCellRendererComponent(t, value, selected, focus, row, column)
        (c as? JComponent)?.let { adjust(it, rowAtView(row), selected) }
        c
    }

    /** Переключает «места в EXECUTE STATEMENT проверены»: подтверждённую функцию можно отметить для скрипта (и она сразу отмечается), снятое подтверждение снимает отметку. */
    private fun toggleEs(row: UdfRow) {
        val index = all.indexOf(row)
        if (index < 0) return
        row.esConfirmed = !row.esConfirmed
        if (row.esConfirmed) state.esConfirmed[row.name] = row.esUsages.map { "${it.typeCode}:${it.name}" } else state.esConfirmed.remove(row.name)
        UdfStateStore.save(entry, state)
        grid.setChecked(listOf(index), row.esConfirmed && row.selectable)
        grid.model.setValue(index, LIGHT, row.light.label())
        grid.table.repaint()
        updateBuildState()
        showDetails()
        if (row.esConfirmed && !row.replacementReady) notices.warning(t("udf.wiz.cannotCheck", row.name), always = true)
    }

    private fun cellMenu(dataRow: Int?): List<javax.swing.JMenuItem?> {
        val row = dataRow?.let { all.getOrNull(it) }
        return listOfNotNull(
            if (row != null && row.esUsages.isNotEmpty()) Ui.item(t(if (row.esConfirmed) "udf.wiz.es.unconfirm" else "udf.wiz.es.confirm")) { toggleEs(row) } else null,
            if (row != null && row.status != UdfStatus.UNUSED) Ui.item(t("udf.wiz.pick")) { pickReplacement(row) } else null,
            if (row != null && row.decision.custom != null) Ui.item(t("udf.wiz.resetOurs")) { setTemplate(row, null) } else null,
        )
    }

    // ---------- общий скрипт

    /** Строит общий скрипт по отмеченным функциям и открывает его в редакторе скриптов сразу со сравнением объектов с базой. */
    private fun buildScript() {
        if (running || building) return
        val selected = checkedRows()
        if (selected.isEmpty()) return notices.warning(t("udf.wiz.nothingChecked"), always = true)
        selected.firstNotNullOfOrNull { r -> missingFirst(r).takeIf { it.isNotEmpty() }?.let { r to it } }?.let { (r, first) ->
            return notices.warning(t("udf.wiz.cannotCheckFirst", r.name, first.joinToString(", ")), always = true)
        }
        building = true
        cancel = false
        buildButton.isEnabled = false
        val version = serverVersion
        userAsync({ m, _ -> UdfRetirement.planMany(m, selected, version) { if (cancel) throw CancellationException() } }) { r ->
            building = false
            buildButton.isEnabled = true
            // идёт полоска выполнения вкладки, а готовый скрипт открывается в новой вкладке: ни подписи о построении, ни уведомления не нужно
            r.onSuccess { plan ->
                host.openScript(if (legacyBase) UdfRetirement.legacyScript(plan.script) else plan.script)
                // не всё переписалось само: причины и списки в описании в начале скрипта
                if (plan.blocked.isNotEmpty() || plan.kept.isNotEmpty()) notices.warning(t("udf.wiz.leftover", plan.blocked.size, plan.kept.size), always = true)
            }.onFailure { if (!(it is CancellationException || it.cause is CancellationException)) showError(it) }
        }
    }

    /** Подпись кнопки «Построить скрипт (N)». */
    private fun updateBuildState() {
        buildButton.text = t("udf.wiz.build", grid.checkedRows().size)
    }

    // ---------- замена

    private fun pickReplacement(row: UdfRow) {
        if (row.status == UdfStatus.UNUSED) return notices.warning(t("udf.wiz.unusedNoReplacement"), always = true)
        val version = serverVersion
        val ours = UdfRetirement.describe(row.decision.udf, version, null).also { it.legacyBase = legacyBase }
        val actions = RetireActions(
            ending = host.entry.ending,
            context = EditorContext.of(host),
            openScript = { host.openScript(if (legacyBase) UdfRetirement.legacyScript(it) else it) },
            rebuild = { template, variant, done -> userAsync({ m, _ -> UdfRetirement.plan(m, row.name, version, template = template, variant = variant).also { it.legacyBase = legacyBase } }) { r -> done(r) } },
            evaluate = { expr, done ->
                async({ _, c -> c.createStatement().use { st -> st.executeQuery("select $expr from rdb\$database").use { rs -> EvalResult.read(rs) } } }) { r -> done(r) }
            },
            openAt = { kind, name, line -> host.openObjectAt(kind, name, line, 1) },
        )
        UdfRetireDialog.pick(this, ours, actions, UdfRetireDialog.Pick(usageText(row), row.decision.custom, { template -> setTemplate(row, template) }, row.attention))
    }

    /** Запоминает замену функции в базе ([DbEntry.udfTemplates]) и пересчитывает её строку; null возвращает нашу замену. */
    private fun setTemplate(row: UdfRow, template: String?) {
        val custom = template?.trim()?.takeIf { it.isNotEmpty() }
        if (custom == null) { state.templates.remove(row.name); state.templates.remove(row.name.uppercase()) } else state.templates[row.name] = custom
        UdfStateStore.save(entry, state)
        val decision = try { UdfRetirement.decide(row.decision.udf, serverVersion, custom) } catch (e: IllegalArgumentException) { return showError(e) }
        val updated = UdfRow(decision, row.usages, row.others, row.unconfirmed, null, if (custom == null && row.decision.custom == null) row.attention else emptyMap())
        updated.esConfirmed = row.esConfirmed
        val index = all.indexOfFirst { it.name == row.name }
        if (index < 0) return
        all = all.toMutableList().also { it[index] = updated }
        // меняются только ячейки этой строки: выбор, фильтр и группы остаются
        val wasChecked = grid.model.rows[index][CHECK] == true
        val values = rowOf(updated, wasChecked)
        for (c in LIGHT..REPLACEMENT) if (c != CHECK) grid.model.setValue(index, c, values[c])
        grid.setChecked(listOf(index), wasChecked && updated.selectable)
        updateBuildState()
        showDetails()
        // что выбрано: рекомендация, альтернатива или своя замена
        notices.success(t(when { custom == null -> "udf.wiz.oursSet"; updated.status == UdfStatus.ALTERNATIVE -> "udf.wiz.alternativeSet"; else -> "udf.wiz.customSet" }, row.name), always = true)
    }

    // ---------- подробности

    private fun openLink(href: String) {
        val parts = href.split(':', limit = 3)
        if (parts.size == 2 && parts[0] == "places") return showPlaces(parts[1])
        if (parts.size == 3 && parts[0] == "chk") return host.openConstraint(parts[1], parts[2])
        if (parts.size != 3 || parts[0] != "obj") return
        val kind = Kind.values().firstOrNull { it.name == parts[1] } ?: return
        host.openObject(kind, parts[2])
    }

    /** Места, где у выбранной функции сработало пояснение: читает объекты базы (как построение плана) и показывает список. */
    private fun showPlaces(key: String) {
        val row = grid.selectedModelRow()?.let { all.getOrNull(it) } ?: return
        val version = serverVersion
        userAsync({ m, _ -> UdfRetirement.plan(m, row.name, version, template = row.decision.custom) }) { r ->
            r.onSuccess { plan ->
                val places = UdfRetireDialog.notePlaces(plan, key)
                if (places.isNotEmpty()) UdfRetireDialog.showPlaces(this, key, places) { kind, name, line -> host.openObjectAt(kind, name, line, 1) }
            }.onFailure { showError(it) }
        }
    }

    /** Название состояния функции с номером (по нему идёт сортировка, группировка и фильтр): «2. Нет замены». */
    private fun UdfLight.label(): String = "${ordinal + 1}. " + t("udf.wiz.light." + name.lowercase())

    /** Подсказка к ячейке «Статус»: название и смысл цвета, ниже почему у этой функции именно он. */
    private fun lightHtml(r: UdfRow): String {
        fun e(s: String) = esc(s)
        return "<html><b>" + e(t("udf.wiz.col.light.full")) + ": " + e(r.light.label()) + "</b><br>" + e(t("udf.wiz.light." + r.light.name.lowercase() + ".tip").substringAfter(": ")) +
            "<br><br><b>" + e(t("udf.wiz.light.whyTitle")) + "</b><br>" + e(lightWhy(r)) + "</html>"
    }

    /** Почему у функции такой цвет. */
    private fun lightWhy(r: UdfRow): String = when (r.light) {
        UdfLight.UNUSED -> if (r.dropOnly) t("udf.wiz.light.why.dropOnly", r.esUsages.size) else t("udf.wiz.light.why.unused")
        UdfLight.NO_REPLACEMENT -> when {
            r.status == UdfStatus.NEEDS_SERVER -> t("udf.wiz.light.why.notApplicable")
            !RfuncRules.isRfuncModule(r.module) -> t("udf.wiz.light.why.notRfunc", r.module)
            else -> t("udf.wiz.light.why.noRule")
        }
        UdfLight.CHECK -> if (r.onlyInStrings) t("udf.wiz.light.why.checkOnly", r.esUsages.size) else t("udf.wiz.light.why.check", r.esUsages.size)
        UdfLight.SHADOW -> t("udf.wiz.light.why.shadow", r.name)
        UdfLight.REST -> t("udf.wiz.light.why.rest", statusText(r.status))
    }

    /** Подсказка заголовка «Ст»: что за столбец и все цвета. */
    private fun lightHeaderHtml(): String = "<html><b>" + esc(t("udf.wiz.col.light.full")) + "</b>" +
        UdfLight.values().joinToString("") { "<br><font color='#%06x'>&#9679;</font> ".format(LIGHT_COLORS.getValue(it).rgb and 0xFFFFFF) + esc(lightTip(it)) } + "</html>"

    private fun lightTip(l: UdfLight): String = l.label() + ": " + t("udf.wiz.light." + l.name.lowercase() + ".tip")

    private fun lightIcon(l: UdfLight): javax.swing.Icon = LIGHT_ICONS.getValue(l)

    private fun showDetails() {
        val row = grid.selectedModelRow()?.let { all.getOrNull(it) }
        details.text = if (row == null) summaryHtml() else detailsHtml(row)
        details.caretPosition = 0
    }

    /** Итог анализа, пока в таблице ничего не выбрано: сколько функций в каком состоянии и что делать дальше. */
    private fun summaryHtml(): String = page {
        val a = analysis
        if (a == null) {
            append("<p style='color:gray'>").append(esc(t("udf.wiz.details.none"))).append("</p>")
            return@page
        }
        val counts = a.rows.groupingBy { it.status }.eachCount()
        append("<p><b>").append(esc(t("udf.wiz.summary.title", a.rows.size))).append("</b><br>")
            .append(esc(t("udf.wiz.summary.scanned", a.objectsScanned, "%.1f".format(a.millis / 1000.0)))).append("</p>")
        append("<p>")
        UdfStatus.values().filter { (counts[it] ?: 0) > 0 }.forEach { st ->
            append("&nbsp;&bull;&nbsp;<font color='").append("#%06x".format(statusColor(st).rgb and 0xFFFFFF)).append("'>").append(esc(statusText(st))).append("</font>: ")
                .append(counts[st]).append("<br>")
        }
        val attention = a.rows.count { it.needsAttention }
        val nuances = a.rows.count { it.hasNuances }
        if (nuances > 0) append("&nbsp;&bull;&nbsp;").append(esc(t("udf.wiz.summary.nuances", nuances))).append("<br>")
        if (attention > 0) append("&nbsp;&bull;&nbsp;<font color='#E65100'>").append(esc(t("udf.wiz.summary.attention", attention))).append("</font><br>")
        append("</p><p><b>").append(esc(t("udf.wiz.light.title"))).append("</b>")
        a.rows.groupBy { it.light }.toSortedMap().forEach { (l, rs) ->
            append("<br>&nbsp;&bull;&nbsp;<font color='#%06x'>&#9679;</font> ".format(LIGHT_COLORS.getValue(l).rgb and 0xFFFFFF)).append(esc(lightTip(l))).append(": ").append(rs.size)
        }
        append("</p><p style='color:gray'>").append(esc(t("udf.wiz.details.none"))).append("</p>")
    }

    private fun detailsHtml(row: UdfRow): String = page {
        append("<p><b>").append(esc(row.decision.meta.signature)).append("</b><br>").append(esc(t("udf.wiz.details.module", row.module))).append("<br>").append(esc(lightTip(row.light))).append("</p>")
        append("<p>").append(esc(statusText(row.status))).append(": ").append(esc(usageText(row))).append("</p>")
        if (row.forcedNewer && row.decision.custom == null) {
            val n = row.attention["udf.note.computedStart"] ?: 0
            append("<p><font color='#C62828'><b>").append(esc(t("udf.wiz.details.legacyStart"))).append("</b> <a href='places:udf.note.computedStart'>")
                .append(esc(t("udf.note.calls", n))).append("</a></font></p>")
        }
        if (row.needsAttention) {
            append("<p><font color='#E65100'><b>").append(esc(t("udf.wiz.details.attention"))).append("</b>")
            row.serious.forEach { (k, v) -> append("<br>&nbsp;&bull;&nbsp;").append(esc(t(k))).append(" <a href='places:").append(k).append("'>").append(esc(t("udf.note.calls", v))).append("</a>").append(UdfRetireDialog.noteTail(k)) }
            append("</font></p>")
        }
        if (row.nuances.isNotEmpty() && (row.needsAttention || row.hasNuances)) {
            append("<p><b>").append(esc(t("udf.wiz.details.nuances"))).append("</b>")
            row.nuances.forEach { (k, v) -> append("<br>&nbsp;&bull;&nbsp;").append(esc(t(k))).append(" <a href='places:").append(k).append("'>").append(esc(t("udf.note.calls", v))).append("</a>").append(UdfRetireDialog.noteTail(k)) }
            append("</p>")
        }
        if (row.shadowed) append("<p>").append(esc(t("udf.wiz.details.shadowed"))).append("</p>")
        row.templateError?.let { append("<p style='color:#C62828'>").append(esc(t("udf.wiz.templateError", it))).append("</p>") }
        if (row.esUsages.isNotEmpty()) {
            append("<p><font color='").append(if (row.esConfirmed) "#2E7D32" else "#E65100").append("'><b>")
                .append(esc(t(if (row.esConfirmed) "udf.wiz.details.esConfirmed" else "udf.wiz.details.esPending", row.esUsages.size))).append("</b></font>")
            row.esUsages.forEach { u ->
                append("<br>&nbsp;&bull;&nbsp;").append(link(u.kind, u.name))
                if (u.snippets.isNotEmpty()) append(" &mdash; <code>").append(esc(u.snippets.joinToString("  ") { "'…" + it.trim() + "…'" })).append("</code>")
                if (!u.hasExecuteStatement) append(" <i>").append(esc(t("udf.wiz.details.noEs"))).append("</i>")
            }
            append("</p>")
        }
        if (row.usages.isNotEmpty()) {
            append("<p><b>").append(esc(t("udf.wiz.details.objects"))).append("</b>")
            row.usages.forEach { u ->
                append("<br>&nbsp;&bull;&nbsp;").append(link(u.kind, u.name)).append(" &mdash; ").append(esc(t("udf.wiz.details.calls", u.calls)))
                if (u.inStrings > 0) append(", ").append(esc(t("udf.wiz.details.strings", u.inStrings)))
            }
            append("</p>")
        }
        if (row.others.isNotEmpty()) {
            append("<p><b>").append(esc(t("udf.wiz.details.others"))).append("</b>")
            row.others.forEach { d -> append("<br>&nbsp;&bull;&nbsp;").append(dependencyLink(d)) }
            append("</p>")
        }
        if (row.unconfirmed.isNotEmpty()) {
            append("<p><b>").append(esc(t("udf.wiz.details.unconfirmed"))).append("</b>")
            row.unconfirmed.forEach { d -> append("<br>&nbsp;&bull;&nbsp;").append(dependencyLink(d)) }
            append("</p>")
        }
    }

    private fun link(kind: Kind, name: String) = "<a href='obj:${kind.name}:${esc(name)}'>${esc(name)}</a>"

    private fun dependencyLink(d: DependencyInfo): String {
        val label = esc(d.typeName.lowercase() + " ")
        // CHECK: имя ограничения, таблица в поле; вычисляемое поле и столбец представления: имя таблицы или представления, поле отдельно
        if (d.typeCode == 4 && d.field != null) return label + "<a href='chk:${esc(d.field)}:${esc(d.name)}'>${esc(d.name)}</a> (${esc(d.field)})"
        val kind = when (d.typeCode) { 0, 3 -> Kind.TABLES; 1 -> Kind.VIEWS; 2 -> Kind.TRIGGERS; 5 -> Kind.PROCEDURES; 6, 10 -> Kind.INDEXES; 15 -> Kind.INTERNAL_FUNCTIONS; 18, 19 -> Kind.PACKAGES; else -> null }
        val field = if (d.typeCode == 3 || d.typeCode == 1) d.field?.let { ".${esc(it)}" } ?: "" else ""
        return label + if (kind != null) link(kind, d.name) + field else esc(d.name + (d.field?.let { ".$it" } ?: ""))
    }

    private fun page(build: StringBuilder.() -> Unit): String = buildString {
        val label = UIManager.getFont("Label.font")
        val fg = UIManager.getColor("Label.foreground") ?: Color.BLACK
        append("<html><body style='font-family:").append(label.family).append("; font-size:").append(label.size).append("pt; color:")
            .append("#%02x%02x%02x".format(fg.red, fg.green, fg.blue)).append("'>")
        build()
        append("</body></html>")
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("'", "&#39;")

    private companion object {
        /** Столбцы таблицы (номера в модели). */
        const val CHECK = 0
        const val LIGHT = 2
        const val STATUS = 4
        const val ES = 6
        const val OTHERS = 7
        const val REPLACEMENT = 8

        val COLUMNS = listOf(
            GridColumn("", Types.BOOLEAN, 0, false, "BOOLEAN"),
            GridColumn(t("udf.wiz.col.name"), Types.VARCHAR, 0, false, "VARCHAR"),
            GridColumn(t("udf.wiz.col.light"), Types.VARCHAR, 0, false, "VARCHAR"),
            GridColumn(t("udf.module"), Types.VARCHAR, 0, false, "VARCHAR"),
            GridColumn(t("udf.wiz.col.status"), Types.VARCHAR, 0, false, "VARCHAR"),
            GridColumn(t("udf.wiz.col.objects"), Types.INTEGER, 0, false, "INTEGER"),
            GridColumn(t("udf.wiz.col.es"), Types.INTEGER, 0, false, "INTEGER"),
            GridColumn(t("udf.wiz.col.others"), Types.INTEGER, 0, false, "INTEGER"),
            GridColumn(t("udf.wiz.col.replacement"), Types.VARCHAR, 0, false, "VARCHAR"),
        )

        val LIGHT_COLORS = mapOf(
            UdfLight.UNUSED to Color(0x2E9E4F), UdfLight.NO_REPLACEMENT to Color(0xD32F2F), UdfLight.CHECK to Color(0xF57C00),
            UdfLight.SHADOW to Color(0xF2C200), UdfLight.REST to Color(0x9E9E9E),
        )

        val LIGHT_ICONS: Map<UdfLight, javax.swing.Icon> = LIGHT_COLORS.mapValues { (_, color) ->
            object : javax.swing.Icon {
                override fun getIconWidth() = 14
                override fun getIconHeight() = 14
                override fun paintIcon(c: Component?, g: java.awt.Graphics, x: Int, y: Int) {
                    val g2 = g.create() as java.awt.Graphics2D
                    g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
                    g2.color = color
                    g2.fillOval(x + 1, y + 1, 12, 12)
                    g2.dispose()
                }
            }
        }

        /** Цвет «Автозамена: проверить» (поведение замены у части вызовов отличается). */
        val ATTENTION = Color(0xE65100)

        fun statusLabel(r: UdfRow): String = when {
            r.dropOnly -> t("udf.wiz.status.onlyStrings.done")
            r.onlyInStrings -> t("udf.wiz.status.onlyStrings")
            r.needsAttention -> t("udf.wiz.status.attention", statusText(r.status))
            r.hasNuances -> t("udf.wiz.status.nuances", statusText(r.status))
            else -> statusText(r.status)
        }

        fun statusText(s: UdfStatus) = t("udf.wiz.status." + s.name.lowercase())

        fun statusColor(s: UdfStatus): Color = when (s) {
            UdfStatus.UNUSED -> Color(0x546E7A)
            UdfStatus.AUTO -> Color(0x2E7D32)
            UdfStatus.ALTERNATIVE, UdfStatus.CUSTOM -> Color(0x1565C0)
            UdfStatus.NEEDS_REPLACEMENT -> Color(0xC62828)
            UdfStatus.NEEDS_SERVER -> Color(0xE65100)
        }

        /** Текст ячейки «Замена»: чем будут заменены вызовы. */
        fun replacementText(row: UdfRow): String {
            val meta = row.decision.meta
            return when {
                row.status == UdfStatus.UNUSED -> t("udf.wiz.replacement.unused")
                // сам шаблон замены; чья она (автозамена или своя), говорит столбец «Что делать»
                row.decision.custom != null -> UdfTemplate.summary(row.decision.custom)
                meta.defaultTemplate != null && row.status == UdfStatus.NEEDS_SERVER -> t("udf.wiz.replacement.server", meta.defaultTemplate, (row.decision.requiredVersion ?: FbVersion.V3_0).orNewer)
                meta.defaultTemplate != null -> meta.defaultTemplate
                else -> t("udf.wiz.replacement.none")
            }
        }

        /** Где функция используется (одной строкой, для таблицы подробностей и окна выбора замены). */
        fun usageText(row: UdfRow): String {
            if (row.objectCount == 0) return t("udf.wiz.usage.none")
            return buildList {
                add(t("udf.wiz.usage.psql", row.usages.size, row.calls))
                if (row.callsInStrings > 0) add(t("udf.wiz.usage.strings", row.callsInStrings))
                if (row.others.isNotEmpty()) add(t("udf.wiz.usage.others", row.others.size))
                if (row.unconfirmed.isNotEmpty()) add(t("udf.wiz.usage.unconfirmed", row.unconfirmed.size))
            }.joinToString("; ")
        }
    }
}
