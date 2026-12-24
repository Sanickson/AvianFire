package avianfire

import java.awt.Color
import java.sql.Connection
import javax.swing.JOptionPane
import javax.swing.JToolBar
import javax.swing.SwingWorker

/** Сколько строк читается за один шаг дочитывания; после каждого шага они попадают в таблицу. */
private const val FETCH_BATCH = 1000

/**
 * Редактор запросов: команда за командой, в основном работа с данными (можно выполнить и изменение метаданных). Одна команда за запуск
 * (выделенная или весь текст), результат читается порциями и правится в таблице, статистика и план, ленивое закрытие чистой транзакции,
 * история запросов базы.
 */
class QueryTab(
    entryRef: DbEntry,
    dbProvider: () -> Db?,
    objectsProvider: () -> List<CategoryData>?,
    openObject: (Kind, String) -> Unit,
    ddlCommitted: (List<String>) -> Unit,
    databases: () -> List<DbEntry> = { emptyList() },
    onMove: (DbEntry) -> Unit = {},
    openScript: (String) -> Unit = {},
    /** Открыть вкладку отладки `EXECUTE BLOCK` с этим текстом. */
    private val openBlockDebugger: (String) -> Unit = {},
    openObjectAt: (Kind, String, Int, Int) -> Unit = { kind, name, _, _ -> openObject(kind, name) },
) : SqlTab(entryRef, dbProvider, objectsProvider, openObject, ddlCommitted, databases, onMove, openScript, openObjectAt) {
    override val scriptMode: Boolean get() = false
    override val txKind: TxKind get() = TxKind.DATA

    private val moreButton = Ui.iconButton("fetch-more", t("sql.fetch.more"), null) { fetchMore(SettingsStore.current.fetchChunk) }.apply { isEnabled = false }
    private val allButton = Ui.iconButton("fetch-all", t("sql.fetch.all"), null) { fetchMore(Int.MAX_VALUE) }.apply { isEnabled = false }
    private val stopFetchButton = Ui.iconButton("stop", t("sql.fetch.stop"), null) { stopFetching() }.apply { isEnabled = false }

    /** Чем закончилось чтение результата: от этого зависит состояние статистики (всё прочитано или нет). */
    private var resultEnd: ReadEnd = ReadEnd.END
    /**
     * Как таблица результата пишет правки в базу (когда запрос из одной таблицы с её первичным ключом): отдельным соединением и
     * сразу с фиксацией (открытый курсор результата не страдает, транзакция вкладки не затрагивается). Если в транзакции вкладки
     * есть неподтверждённые изменения, править в таблице нельзя ([RowStore.editBlocked]): иначе правки копились бы в ней
     * вперемешку с запросами, и при откате было бы неясно, что откатывается.
     */
    private val rowStore = object : RowStore {
        private fun noDb() = Result.failure<Nothing>(IllegalStateException(t("sql.notConnected", entry.name)))

        override fun <T> meta(work: (Metadata) -> T, done: (Result<T>) -> Unit) {
            val d = dbProvider() ?: return done(noDb())
            async({ d.pooled(entry.readOnly) { m, _ -> work(m) } }, done)
        }

        override fun <T> read(work: (Connection) -> T, done: (Result<T>) -> Unit) {
            val d = dbProvider() ?: return done(noDb())
            async({ d.pooled(entry.readOnly) { _, c -> work(c) } }, done)
        }

        override fun <T> write(work: (Connection) -> T, done: (Result<T>) -> Unit) {
            resultErrors.reset()
            val onDone: (Result<T>) -> Unit = { r -> r.onSuccess { resultErrors.clear() }; done(r) }
            val d = dbProvider() ?: return onDone(noDb())
            editBlocked()?.let { return onDone(Result.failure(IllegalStateException(it))) }
            // отдельное соединение и фиксация сразу: транзакция вкладки (и открытый курсор результата) не затрагиваются
            async({ d.pooled(entry.readOnly) { _, c -> atomically(c, work) } }, onDone)
        }

        override fun editBlocked(): String? = if (dirty) t("data.editBlocked") else null

        override fun saved(rows: Int) = notices.success(t("notice.saved"), always = true)

        override fun fail(e: Throwable) {
            errorParts(e).let { (text, full) -> resultErrors.show(text, full) }
        }

        override val dialogParent: java.awt.Component get() = this@QueryTab
        override fun canWrite() = !entry.readOnly
    }

    private val perfPages = PerfPages()
    private val planPanel = PlanPanel().apply {
        db = { dbProvider() }
        procedures = { objectsProvider()?.filter { it.kind == Kind.PROCEDURES }?.flatMap { it.names }?.map { it.uppercase() }?.toSet().orEmpty() }
        openProcedure = { openObject(Kind.PROCEDURES, it) }
    }
    private val runAllButton = Ui.toolButton("run-all", t("menu.runFetchAll"), HotkeyAction.RUN_ALL, t("sql.runAll.tip")) { onRunAll() }
    private val debugButton = Ui.toolButton("debug", t("sql.debug"), null, t("sql.debug.tip")) { debugBlock() }
    private val planButton = Ui.toolButton("compile", t("sql.plan"), HotkeyAction.RUN_COMPILE, t("sql.plan.tip")) { plan() }

    /** Курсор последнего результата: открыт, пока из него можно дочитывать строки. */
    private var cursor: ResultCursor? = null
    private var resultGen = 0
    private var monitorConn: Connection? = null
    private var monitorDb: Db? = null
    private var attachmentId: Long? = null

    /** Ленивый режим: транзакция без изменений закрывается сама ([endCleanTransaction]); обычный: только вручную. Выбор помнят новые вкладки. */
    @Volatile private var closeClean = SettingsStore.current.closeCleanTransaction
    /** Переключатель со значком ленивого режима, как у редактора процедур: нажат ленивый, отжат обычный. */
    /** Подсказка из двух строк: ленивый и обычный режим, у включённого название и состояние жирным. */
    private fun lazyTip(): String {
        fun line(title: String, on: Boolean, description: String): String {
            val head = title + ": " + t(if (on) "sql.mode.on" else "sql.mode.off")
            return (if (on) "<b>$head</b>" else head) + " — " + description
        }
        return "<html>" + line(t("sql.lazyTx.title"), closeClean, t("sql.lazyTx.desc")) + "<br>" +
            line(t("sql.normalTx.title"), !closeClean, t("sql.normalTx.desc")) + "</html>"
    }

    private val lazyButton = javax.swing.JToggleButton(Icons.large("lazy"), closeClean).apply {
        toolTipText = lazyTip()
        putClientProperty(com.formdev.flatlaf.FlatClientProperties.BUTTON_TYPE, com.formdev.flatlaf.FlatClientProperties.BUTTON_TYPE_TOOLBAR_BUTTON)
        isFocusable = false
    }

    /** Отладка: выделенный текст или весь; это должен быть `EXECUTE BLOCK`, он запускается в отдельной вкладке как процедура. */
    private fun debugBlock() {
        val text = editor.selectedText?.takeIf { it.isNotBlank() } ?: editor.text
        try {
            if (avianfire.debug.ExecuteBlockParser.parse(text) == null) {
                JOptionPane.showMessageDialog(this, t("sql.debug.notBlock"), t("sql.debug.title"), JOptionPane.INFORMATION_MESSAGE)
                return
            }
        } catch (e: avianfire.debug.PsqlParseException) {
            JOptionPane.showMessageDialog(this, t("sql.debug.parseFailed", e.message ?: ""), t("sql.debug.title"), JOptionPane.WARNING_MESSAGE)
            return
        }
        openBlockDebugger(text)
    }


    private val perfTab: Int get() = pages.indexOfComponent(perfPages.graphPanel)
    private val detailsTab: Int get() = pages.indexOfComponent(perfPages.detailsPanel)
    private val planTab: Int get() = pages.indexOfComponent(planPanel)

    override fun toolbarItems(): List<java.awt.Component> = listOf(
        runButton, applyButton, runAllButton, JToolBar.Separator(),
        formatButton, JToolBar.Separator(),
        planButton, debugButton, JToolBar.Separator(),
        stopButton, JToolBar.Separator(),
        lazyButton, commitButton, rollbackButton,
    )

    override fun statementsToRun(selected: String?): List<SqlStatement>? = queryStatements(selected)
    override val historyInsertable: Boolean get() = true
    override val analyzesSingle: Boolean get() = true
    override val keepsCursor: Boolean get() = true
    override val hasOpenCursor: Boolean get() = cursor != null
    override val monitorOpen: Boolean get() = monitorConn != null
    override val reading: Boolean get() = fetchStop != null

    override fun extraTab(tab: InnerTab): Int = when (tab) {
        InnerTab.ANALYSIS -> perfTab
        InnerTab.DETAILS -> detailsTab
        InnerTab.PLAN -> planTab
        else -> -1
    }

    override fun stopReading(): Boolean {
        if (fetchStop == null) return false
        stopFetching()
        return true
    }

    override fun refreshExtraControls() {
        runAllButton.isEnabled = !running
        planButton.isEnabled = !running
        moreButton.isEnabled = !running && cursor != null
        allButton.isEnabled = !running && cursor != null
        stopFetchButton.isEnabled = cursor != null && (!running || fetchStop != null)
    }

    override fun releaseMonitor() {
        monitorConn?.let { monitorDb?.release(it) }
        monitorConn = null
        monitorDb = null
        attachmentId = null
    }

    override fun forgetMonitor() {
        monitorConn = null
        monitorDb = null
        attachmentId = null
    }

    override fun abandonCursor() {
        cursor?.let { cur -> cursor = null; Thread({ runCatching { cur.close() } }, "abort-cursor").apply { isDaemon = true }.start() }
    }

    override fun disposeExtras() {
        cursor?.close()
        cursor = null
        monitorConn?.let { monitorDb?.release(it) }
        monitorConn = null
    }

    override fun onNewConnection() {
        attachmentId = null
    }

    /** Запрос, статистика которого показала, что данные не менялись, не оставляет открытой транзакции (в ленивом режиме). */
    override fun afterStatements(c: Connection, steps: List<Step>) {
        (steps.lastOrNull() as? Ok)?.let { endCleanTransaction(c, it.outcome) }
    }

    override fun afterRun(failed: Failed?, readRest: Boolean) {
        if (readRest && failed == null && cursor != null) fetchMore(Int.MAX_VALUE)
    }

    override fun prepareResult(r: QueryResult) {
        // запрос из одной таблицы: результат можно править, добавлять, клонировать и удалять строки
        dataGrid.editSource = GridColumn.singleTable(r.columns)?.takeIf { !entry.readOnly && !SystemObjects.readOnlyData(it, objectsProvider()) }?.let { EditSource(it, rowStore) }
    }

    override fun resultShown(r: QueryResult) {
        cursor = r.cursor
        resultEnd = r.end
        resultGen++
        if (r.cursor != null) refreshPartialPerf()
    }

    override fun noResult(step: Ok) {
        // запрос без результата (процедура, DML): что менялось, видно в анализе
        when (SettingsStore.current.afterNoResultMode) {
            AfterNoResult.ANALYSIS -> pages.selectedIndex = perfTab
            AfterNoResult.DETAILS -> pages.selectedIndex = detailsTab
            AfterNoResult.STAY -> summaryPanel.show(summaryText(step))
        }
    }

    override fun showAnalysis(step: Ok) {
        if (step.outcome.plan != null || step.outcome.perf != null || step.outcome.perfNote != null) {
            planPanel.show(step.outcome.plan?.first, step.outcome.plan?.second, step.stmt.text)
            markDirtyByStats(step.outcome.perf)
            perfPages.show(
                step.outcome.perf, if (step.outcome.perfPending) t("perf.pending") else step.outcome.perfNote?.let { t("perf.unavailable", it) },
                // курсор закрыт сразу: либо результат прочитан весь (или это не запрос), либо читать дальше уже нечем
                if (step.outcome.result?.end?.let { it != ReadEnd.END } == true) PerfState.STOPPED else PerfState.COMPLETE,
            )
        }
    }

    /** После отката или коммита запрос разобран по анализу, дальше обычно новый: возвращаемся к тексту. */
    override fun afterFinish() {
        if (pages.selectedIndex in listOf(perfTab, detailsTab)) {
            pages.selectedIndex = TAB_TEXT
            editor.requestFocusInWindow()
        }
    }

    // ---------- история запросов базы ----------

    override val historyShowsResult: Boolean get() = false

    override fun addHistory(time: String, ms: Long, result: String, sql: String, detail: String, failed: Boolean, event: Boolean) {
        // коммит и откат вкладки в историю не пишутся: она нужна, чтобы быстро найти сам запрос
        if (event || SettingsStore.current.sqlHistorySize <= 0) return
        // запрос можно искать по дню: время хранится с датой
        val stamp = java.time.LocalDate.now().toString() + " " + time
        SqlHistory.add(SqlHistory.key(entryRef), SqlHistoryEntry(stamp, ms, result, sql, detail))
        pushHistoryRow(0, stamp, ms, result, sql, detail)
        trimHistory()
        selectHistoryRow(0)
    }

    private fun trimHistory() {
        val keep = SettingsStore.current.sqlHistorySize
        while (historySql.size > keep) {
            removeHistoryRow(historySql.size - 1)
        }
        refreshHistory()
    }

    /** Подгружает сохранённую историю базы при открытии вкладки (новые сверху). */
    private fun loadHistory() {
        SqlHistory.list(SqlHistory.key(entryRef)).filterNot { it.sql == "COMMIT" || it.sql == "ROLLBACK" }.forEach { pushHistoryRow(historySql.size, it.time, it.ms, it.result, it.sql, it.detail) }
        if (historySql.isNotEmpty()) trimHistory() else refreshHistory()
    }

    // ---------- выполнение с замером ----------

    /** Соединение статистики одно на вкладку, а им пользуются запуск запроса и фоновые пересчёты: обращения идут по одному. */
    private val monitorLock = Any()

    private fun <T> withMonitor(d: Db, block: (Connection) -> T): T = synchronized(monitorLock) { block(monitor(d)) }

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

    private fun millis(nanos: Long) = nanos / 1_000_000.0

    /** Выполнение одного оператора с замером: подготовка, выполнение, выборка и счётчики из MON$. */
    override fun executeMeasured(c: Connection, sql: String, d: Db, keepOpen: Boolean, fetchAll: Boolean): Outcome {
        val t0 = System.nanoTime()
        val ps = c.prepareStatement(sql)
        val prepareMs = millis(System.nanoTime() - t0)
        var plan: Pair<String?, String?>? = null
        var note: String? = null
        var before: StatSnapshot? = null
        var mon: Connection? = null
        var att = 0L
        val base: Outcome
        var executeMs = 0.0
        var fetchMs = 0.0
        var kept: ResultCursor? = null
        try {
            currentStmt = ps
            plan = try {
                d.engine.plan(ps)
            } catch (_: Exception) {
                null
            }
            try {
                mon = monitor(d)
                att = attachmentId ?: Perf.attachmentId(c).also { attachmentId = it }
                before = withMonitor(d) { Perf.snapshot(it, att) }
            } catch (e: Exception) {
                note = errorText(e).lineSequence().first()
            }
            val t1 = System.nanoTime()
            val hasResult = ps.execute()
            executeMs = millis(System.nanoTime() - t1)
            if (hasResult) {
                val t2 = System.nanoTime()
                base = readFirst(ps, ps.resultSet, keepOpen, fetchAll)
                fetchMs = millis(System.nanoTime() - t2)
                kept = base.result?.cursor
                kept?.let { k ->
                    k.fetchMs = fetchMs
                    if (before != null) k.perfStart = PerfStart(before, att, prepareMs, executeMs)
                }
            } else {
                val n = ps.updateCount
                base = Outcome(null, if (n > 0) t("sql.rowsChanged", n) else t("sql.done"))
            }
        } finally {
            currentStmt = null
            // счётчики таблиц сервер сливает в статистику соединения при закрытии оператора
            if (kept == null) runCatching { ps.close() }
        }
        var perf: PerfResult? = null
        if (before != null && mon != null && kept == null) {
            try {
                perf = Perf.result(before, withMonitor(d) { Perf.snapshot(it, att) }, prepareMs, executeMs, fetchMs, base.result?.rows?.size ?: 0)
            } catch (e: Exception) {
                note = errorText(e).lineSequence().first()
            }
        }
        // у `execute procedure` сервер счётчик строк не отдаёт (Jaybird даёт -1), поэтому итог берётся из статистики таблиц
        val text = if (base.result == null && base.text == t("sql.done") && perf != null) changesText(perf) ?: base.text else base.text
        return Outcome(base.result, text, perf, plan, note, perfPending = kept != null && before != null)
    }

    /** «Выполнено. Вставлено: 2, изменено: 4 (DOCOBJ 4, …)» по счётчикам несистемных таблиц; `null`, если данные не менялись. */
    private fun changesText(perf: PerfResult): String? {
        val rows = perf.tables.filter { !SystemObjects.isSystem(it.name) && it.inserts + it.updates + it.deletes > 0 }
        if (rows.isEmpty()) return null
        val parts = listOf(
            "sql.stat.ins" to rows.sumOf { it.inserts }, "sql.stat.upd" to rows.sumOf { it.updates }, "sql.stat.del" to rows.sumOf { it.deletes },
        ).filter { it.second > 0 }.joinToString(", ") { t(it.first, it.second) }
        val tables = rows.sortedByDescending { it.inserts + it.updates + it.deletes }.joinToString(", ") { r ->
            r.name + " " + listOf("+" to r.inserts, "~" to r.updates, "-" to r.deletes).filter { it.second > 0 }.joinToString("") { it.first + it.second }
        }
        return t("sql.doneStats", parts, tables)
    }

    /**
     * Редактор запросов выполняет одну команду: выделенное, а без выделения весь текст. Если команд несколько, сообщает об этом и
     * возвращает null (несколько команд это `EXECUTE BLOCK` или редактор скриптов).
     */
    private fun queryStatements(selected: String?): List<SqlStatement>? {
        val parsed = if (selected != null) ScriptParser.parse(selected, editor.selectionStart) else ScriptParser.parse(editor.text)
        if (parsed.size > 1) { showError(t("sql.oneCommand")); return null }
        return parsed
    }

    /**
     * Запрос, который статистика признала не менявшим данные, не оставляет открытой транзакции: она закрывается сама (иначе вкладка
     * держит её сколько угодно, а сервер не может чистить старые версии записей). Транзакция с изменениями, открытый курсор и запрос без
     * статистики (непонятно, менял ли он данные, например `SELECT … FROM процедура`) остаются как есть.
     */
    private fun endCleanTransaction(c: Connection, o: Outcome) {
        if (!closeClean || dirty || o.result?.cursor != null) return
        val perf = o.perf ?: return
        if (perf.tables.any { it.inserts + it.updates + it.deletes > 0 }) return
        runCatching { c.commit() }
    }

    /** Закрывает открытый курсор; строки, уже попавшие в таблицу, остаются. Статистика запроса досчитывается в фоне. */
    override fun closeCursor() {
        val cur = cursor ?: return
        cursor = null
        cur.close()
        updateControls()
        val start = cur.perfStart ?: return
        val d = connDb ?: return
        val loaded = dataGrid.model.rowCount
        val gen = resultGen
        val epoch = txEpoch
        val state = if (resultEnd == ReadEnd.END) PerfState.COMPLETE else PerfState.STOPPED
        async({
            Perf.result(start.before, withMonitor(d) { Perf.snapshot(it, start.attachment) }, start.prepareMs, start.executeMs, cur.fetchMs, loaded)
        }) { r ->
            r.onSuccess { if (gen == resultGen) { perfPages.show(it, null, state); markDirtyByStats(it, epoch) } }
        }
    }

    /** Остановить чтение: курсор закрывается, в таблице остаются уже прочитанные строки; статистика помечается как неполная. */
    private fun stopFetching() {
        val cur = cursor ?: return
        // чтение идёт: просим фоновый поток закончить после текущей порции и отменяем запрос, чтобы не ждать долгую выборку на сервере
        fetchStop?.let { it.set(true); runCatching { cur.statement.cancel() }; return }
        if (running) return
        resultEnd = ReadEnd.STOPPED
        val n = dataGrid.model.rowCount
        dataGrid.setInfo(rowsText(n, ReadEnd.STOPPED))
        dataGrid.partial = true
        closeCursor()
    }

    /**
     * Пока курсор открыт, «Анализ» и «Подробно» показывают статистику самого оператора на сейчас (частичную: сколько прочитано, столько
     * и посчитано); итоговая, по соединению, появляется при закрытии курсора ([closeCursor]).
     */
    private fun refreshPartialPerf() {
        val cur = cursor ?: return
        val start = cur.perfStart ?: return
        val d = connDb ?: return
        val gen = resultGen
        val epoch = txEpoch
        val loaded = dataGrid.model.rowCount
        val fetchMs = cur.fetchMs
        async({
            withMonitor(d) { Perf.statementSnapshot(it, start.attachment, start.before) }?.let { Perf.result(Perf.EMPTY, it, start.prepareMs, start.executeMs, fetchMs, loaded) }
        }) { r ->
            r.onSuccess { p -> // запоздавший результат не должен затереть подпись «идёт чтение»
            if (p != null && gen == resultGen && cursor === cur && fetchStop == null) { perfPages.show(p, null, PerfState.PARTIAL); markDirtyByStats(p, epoch) } }
        }
    }

    /**
     * Остаток запроса для выгрузки «до конца»: строки читаются из открытого курсора по ходу записи, в таблицу не добавляются. Пока идёт
     * запись, вкладка занята (другой запуск невозможен); по окончании курсор закрывается, дальше дочитать нельзя.
     */
    private fun openTail(): RowTail? {
        val cur = cursor ?: return null
        if (running) return null
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val buffer = java.util.ArrayDeque<Array<Any?>>()
        var exhausted = false
        setRunning(true)
        currentStmt = cur.statement
        return RowTail(
            read = {
                if (buffer.isEmpty() && !exhausted && !stop.get()) {
                    val batch = ArrayList<Array<Any?>>()
                    val end = try { cur.read(FETCH_BATCH, Int.MAX_VALUE, batch) } catch (e: Exception) { if (stop.get()) ReadEnd.STOPPED else throw e }
                    buffer.addAll(batch)
                    if (end == ReadEnd.MEMORY) throw IllegalStateException(t("export.memory"))
                    if (end != ReadEnd.MORE && end != ReadEnd.LIMIT) exhausted = true
                }
                buffer.pollFirst()
            },
            cancelRead = { stop.set(true); runCatching { cur.statement.cancel() } },
            finishRead = {
                currentStmt = null
                resultEnd = ReadEnd.STOPPED
                dataGrid.setInfo(rowsText(dataGrid.model.rowCount, ReadEnd.STOPPED))
                dataGrid.partial = true
                setRunning(false)
                closeCursor()
            },
        )
    }

    /** Остановка идущего дочитывания (кнопка «Остановить чтение», пока строки читаются). */
    @Volatile private var fetchStop: java.util.concurrent.atomic.AtomicBoolean? = null

    /**
     * Дочитывает строки из открытого курсора ([count]: сколько, но не больше предела из настроек). Читает порциями в фоне и по мере чтения
     * добавляет их в таблицу: число строк растёт, статистика обновляется только когда чтение остановилось, чтение можно остановить кнопкой («Остановить чтение»): прочитанное остаётся.
     */
    private fun fetchMore(count: Int) {
        val cur = cursor ?: return
        val model = dataGrid.model
        if (running) return
        val room = SettingsStore.current.maxResultRows - model.rowCount
        if (room <= 0) {
            dataGrid.setInfo(rowsText(model.rowCount, ReadEnd.LIMIT))
            closeCursor()
            return
        }
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        fetchStop = stop
        // пока идёт чтение, статистика не пересчитывается: она обновится, когда чтение остановится или закончится
        perfPages.reading()
        setRunning(true)
        currentStmt = cur.statement
        val t0 = System.nanoTime()
        var failure: Throwable? = null
        object : SwingWorker<ReadEnd, List<Array<Any?>>>() {
            override fun doInBackground(): ReadEnd {
                val want = minOf(count, room)
                var got = 0
                try {
                    while (got < want && !stop.get()) {
                        val batch = ArrayList<Array<Any?>>()
                        val end = cur.read(minOf(FETCH_BATCH, want - got), room - got, batch)
                        got += batch.size
                        if (batch.isNotEmpty()) publish(batch)
                        if (end == ReadEnd.END || end == ReadEnd.MEMORY) return end
                    }
                } catch (e: Exception) {
                    // отмена запроса самой кнопкой остановки ошибкой не считается
                    if (!stop.get()) failure = e
                    return ReadEnd.STOPPED
                }
                return if (stop.get()) ReadEnd.STOPPED else if (room <= got) ReadEnd.LIMIT else ReadEnd.MORE
            }

            override fun process(chunks: List<List<Array<Any?>>>) {
                chunks.forEach { model.append(it) }
                val text = t("sql.rows.reading", model.rowCount)
                dataGrid.setInfo(text)
            }

            override fun done() {
                currentStmt = null
                fetchStop = null
                val end = runCatching { get() }.getOrDefault(ReadEnd.STOPPED)
                cur.fetchMs += (System.nanoTime() - t0) / 1_000_000.0
                failure?.let { showFailure(it) }
                if (failure == null) notices.success(t("notice.done"), always = false) else notices.error(t("notice.errorRun"), always = false)
                resultEnd = end
                val text = rowsText(model.rowCount, end)
                dataGrid.setInfo(text)
                dataGrid.partial = end != ReadEnd.END
                setRunning(false)
                if (end != ReadEnd.MORE) closeCursor() else refreshPartialPerf()
            }
        }.execute()
    }


    /** Текст панели «Итого»: время запроса и общее число чтений, изменений, вставок и удалений по таблицам. */
    private fun summaryText(step: Ok): String = PerfSummary.text(step.outcome.perf, step.ms, step.outcome.text, step.outcome.perfNote)

    /**
     * Запрос вида `SELECT … FROM процедура` может менять данные, по тексту этого не видно; статистика замера видит вставки, изменения и
     * удаления, и тогда транзакция считается изменённой (кнопки «Коммит» и «Откат» становятся активными).
     */
    private fun markDirtyByStats(perf: PerfResult?, epoch: Int = txEpoch) {
        if (perf == null || dirty || epoch != txEpoch) return
        if (perf.tables.any { it.inserts + it.updates + it.deletes > 0 }) { dirty = true; updateControls() }
    }

    /** Cmd+Enter в редакторе запросов (как «Компилировать» в процедуре) строит план; выполнение на F9. */
    override fun onCompile() = plan()

    override fun plan() {
        if (running) return
        val d = dbProvider() ?: return notConnected()
        val stmt = ScriptParser.parse(editor.selectedText?.takeIf { it.isNotBlank() } ?: editor.text).firstOrNull() ?: return
        setRunning(true)
        errorPanel.reset()
        async({
            val c = ensureConnection(d)
            c.prepareStatement(NamedParams.toPositional(stmt.text)).use { ps ->
                d.engine.plan(ps)
            }
        }) { r ->
            setRunning(false)
            r.onSuccess { (plan, explained) ->
                errorPanel.clear()
                planPanel.show(plan, explained, stmt.text)
                pages.selectedIndex = planTab
                notices.success(t("notice.planDone"), always = false)
            }.onFailure {
                showFailure(it) { m -> t("sql.plan.failed", m) }
                notices.error(t("notice.errorPlan"), always = false)
            }
        }
    }

    // последним: вкладки и кнопки собираются из полей выше
    init {
        loadHistory()
        lazyButton.addActionListener {
            closeClean = lazyButton.isSelected
            lazyButton.toolTipText = lazyTip()
            SettingsStore.rememberCloseCleanTransaction(closeClean)
        }
        // выгрузка «до конца»: остаток запроса читается из курсора прямо во время записи
        dataGrid.remaining = RemainingRows(available = { cursor != null && !running }, open = { openTail() })
        dataGrid.addLeading(moreButton); dataGrid.addLeading(allButton); dataGrid.addLeading(stopFetchButton)
        listOf<javax.swing.JComponent>(perfPages.graphPanel, perfPages.detailsPanel, planPanel).forEach { TabGap.mark(it) }
        addTextTab()
        addResultTab()
        addHistoryTab("sql.tab.history", "sql.history")
        pages.addTab(t("routine.tab.perf"), null, perfPages.graphPanel, TabTips.text("perf", HotkeyAction.TAB_ANALYSIS))
        pages.addTab(t("routine.tab.details"), null, perfPages.detailsPanel, TabTips.text("details", HotkeyAction.TAB_DETAILS))
        pages.addTab(t("sql.tab.plan"), null, planPanel, TabTips.text("plan", HotkeyAction.TAB_PLAN))
        finishInit()
    }
}
