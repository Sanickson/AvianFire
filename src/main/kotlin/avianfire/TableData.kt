package avianfire

import java.awt.BorderLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import java.math.BigDecimal
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Types
import javax.swing.JFileChooser
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.table.AbstractTableModel

private const val FETCH_BATCH = 1000

object DataSupport {
    fun editableType(type: Int) = when (type) {
        Types.BLOB, Types.CLOB, Types.LONGVARCHAR, Types.LONGVARBINARY, Types.BINARY, Types.VARBINARY, Types.ARRAY, Types.OTHER -> false
        else -> true
    }

    private fun isText(type: Int) = type == Types.CHAR || type == Types.VARCHAR || type == Types.NCHAR || type == Types.NVARCHAR

    /** Разбирает введённый текст в значение для параметра по типу столбца JDBC. Пустое значение нетекстового типа это NULL. */
    fun parse(text: String, type: Int): Any? {
        val v = text.trim()
        if (v.isEmpty() && !isText(type)) return null
        return when (type) {
            Types.SMALLINT, Types.INTEGER, Types.BIGINT, Types.TINYINT -> v.toLong()
            Types.NUMERIC, Types.DECIMAL -> BigDecimal(v.replace(',', '.'))
            Types.FLOAT, Types.REAL, Types.DOUBLE -> v.replace(',', '.').toDouble()
            Types.DATE -> java.sql.Date.valueOf(v)
            Types.TIME -> java.sql.Time.valueOf(v.substringBefore('.'))
            Types.TIMESTAMP -> java.sql.Timestamp.valueOf(v.replace('T', ' '))
            Types.BOOLEAN, Types.BIT -> v.lowercase() in setOf("true", "1", "t", "y", "yes", "да")
            else -> text
        }
    }

    fun bind(ps: PreparedStatement, index: Int, value: Any?, type: Int) {
        when (value) {
            null -> ps.setNull(index, type)
            is ByteArray -> ps.setBytes(index, value)
            is BinaryValue -> ps.setBytes(index, value.bytes)
            else -> ps.setObject(index, value)
        }
    }
}

/** Результат первой порции данных таблицы: типизированные строки, `RDB$DB_KEY` строк (только у таблицы без первичного ключа) и открытый курсор, если есть что дочитывать. */
private class DataResult(
    val columns: List<GridColumn>, val rows: ArrayList<Array<Any?>>, val dbKeys: ArrayList<Array<Any?>>?, val end: ReadEnd, val cursor: ResultCursor?,
)

/** Порция строк, прочитанная в фоне: строки и их `RDB$DB_KEY` (если нужны) приходят в таблицу вместе. */
private class FetchedChunk(val rows: List<Array<Any?>>, val keys: List<Array<Any?>>?)

/**
 * Данные таблицы на общей таблице [DataGrid] ведут себя как результат SQL-редактора: вкладка сама строит `select * from …` (с `WHERE` из
 * поля условия), читает первую порцию, а курсор остаётся открытым на собственном соединении вкладки; «Ещё порция» и «Прочитать все»
 * дочитывают из него, «Остановить чтение» закрывает его. Условие `WHERE` выполняет сервер, сортировка заголовком локальная, по уже
 * прочитанным строкам (точный порядок по всей таблице: `ORDER BY` в SQL-редакторе). Правку, добавление, клонирование и удаление строк даёт сама
 * таблица (`DataGrid.editSource`); запись идёт отдельным соединением из пула с фиксацией сразу, поэтому открытый курсор не затрагивается.
 */
class DataSection(private val ctx: TableContext) : Section(t("table.tab.data"), "data") {
    private val grid = DataGrid().apply {
        exportName = ctx.tableName
        openScript = { text -> ctx.editorHost.openScript(text) }
    }
    private val filter = JTextField(34).apply {
        putClientProperty(com.formdev.flatlaf.FlatClientProperties.PLACEHOLDER_TEXT, t("data.filterHint"))
        addActionListener { load() }
    }
    override fun focusMain() = grid.focusTable()

    private val moreButton = Ui.iconButton("fetch-more", t("sql.fetch.more"), null) { fetchMore(SettingsStore.current.fetchChunk) }.apply { isEnabled = false }
    private val allButton = Ui.iconButton("fetch-all", t("sql.fetch.all"), null) { fetchMore(Int.MAX_VALUE) }.apply { isEnabled = false }
    private val stopButton = Ui.iconButton("stop", t("sql.fetch.stop"), null) { stopFetching() }.apply { isEnabled = false }

    /** Открытый курсор последнего чтения (null: всё прочитано, остановлено или чтения ещё не было); меняется в потоке интерфейса. */
    private var cursor: ResultCursor? = null
    /** Номер чтения: результат запоздавшего чтения отбрасывается. */
    private var generation = 0
    /** Идёт дочитывание из курсора; флаг остановки. */
    private var fetchStop: java.util.concurrent.atomic.AtomicBoolean? = null
    private val model: GridModel get() = grid.model

    /**
     * Как таблица на экране пишет в базу: через общее соединение из пула, каждая запись одной транзакцией с фиксацией; собственное
     * соединение вкладки занято открытым курсором и остаётся только для чтения данных.
     */
    private val store = object : RowStore {
        override fun <T> meta(work: (Metadata) -> T, done: (Result<T>) -> Unit) = ctx.run({ m, _ -> work(m) }, done)

        override fun <T> read(work: (Connection) -> T, done: (Result<T>) -> Unit) = ctx.run({ _, c -> work(c) }, done)

        override fun <T> write(work: (Connection) -> T, done: (Result<T>) -> Unit) {
            ctx.errors.reset()
            ctx.run({ _, c -> atomically(c, work) }) { r -> r.onSuccess { ctx.errors.clear() }; done(r) }
        }

        override fun fail(e: Throwable) = ctx.fail(e)
        override fun saved(rows: Int) = ctx.notices.success(t("notice.saved"), always = true)
        override val dialogParent get() = ctx.dialogParent
        override fun canWrite() = ctx.canWrite()
    }
    private val source = EditSource(ctx.tableName, store)

    /** Есть правки ячеек, которые ещё не записаны в базу. */
    val hasPending: Boolean get() = grid.hasPending

    init {
        add(Ui.buttons(Ui.iconButton("refresh", t("action.refresh"), HotkeyAction.REFRESH) { load() }, filter), BorderLayout.NORTH)
        // выгрузка «до конца»: остаток читается из курсора прямо во время записи
        grid.remaining = RemainingRows(available = { cursor != null && fetchStop == null }, open = { openTail() })
        grid.addLeading(moreButton)
        grid.addLeading(allButton)
        grid.addLeading(stopButton)
        add(grid, BorderLayout.CENTER)
        grid.cellFilter = { col, value -> filterBy(col, value) }
        grid.extraCellMenu = { _, _ ->
            listOfNotNull(
                if (filter.text.isNotBlank()) Ui.item(t("data.clearFilter")) { filter.text = ""; load() } else null,
                Ui.item(t("action.refresh")) { load() },
            )
        }
    }

    /** Перечитывание; если в таблице есть несохранённые правки, сначала спрашивает «Сохранить?». */
    override fun load() = grid.resolvePending { loadNow() }

    /** Прерывает дочитывание и забывает курсор; закрывается он на собственном соединении при следующем чтении ([loadNow]) или остановке. */
    private fun releaseCursor(): ResultCursor? {
        val old = cursor
        fetchStop?.let { it.set(true); old?.let { c -> runCatching { c.statement.cancel() } } }
        fetchStop = null // запоздавший хвост прерванного дочитывания состояния не меняет: его чтение устарело (generation)
        cursor = null
        ctx.holdOwnConnection(false)
        syncButtons(ReadEnd.END)
        return old
    }

    /** Кнопки порций и остановки по тому, чем закончилось чтение. */
    private fun syncButtons(end: ReadEnd) {
        val open = cursor != null
        val idle = fetchStop == null
        moreButton.isEnabled = open && idle && end == ReadEnd.MORE
        allButton.isEnabled = open && idle && end == ReadEnd.MORE
        stopButton.isEnabled = open
    }

    private fun loadNow() {
        val where = filter.text.trim()
        val chunk = SettingsStore.current.fetchChunk
        val max = SettingsStore.current.maxResultRows
        val old = releaseCursor()
        val gen = ++generation
        grid.setInfo(t("sql.running"))
        ctx.errors.reset()
        ctx.runOwn({ m, c ->
            old?.close()
            val pk = if (ctx.isView) null else m.constraints(ctx.tableName).firstOrNull { it.type == ConstraintType.PRIMARY }?.columns
            val dbKey = !ctx.isView && pk == null
            val sql = buildString {
                append("select ")
                if (dbKey) append("AVF_T.RDB\$DB_KEY, ")
                append("AVF_T.* from ${quoteIdentifier(ctx.tableName)} AVF_T")
                if (where.isNotEmpty()) append(" where ").append(where.removePrefix("where ").removePrefix("WHERE "))
            }
            val st = c.createStatement()
            try {
                val rs = st.executeQuery(sql)
                val meta = rs.metaData
                val offset = if (dbKey) 1 else 0
                val count = meta.columnCount - offset
                val columns = (1..count).map { GridColumn.of(meta, it + offset) }
                val cur = ResultCursor(st, rs, count, offset)
                val rows = ArrayList<Array<Any?>>()
                val keys = if (dbKey) ArrayList<Array<Any?>>() else null
                val end = cur.read(chunk, max, rows, keys)
                // курсор остаётся открытым, только пока из него есть что дочитывать
                if (end != ReadEnd.MORE) cur.close()
                DataResult(columns, rows, keys, end, cur.takeIf { end == ReadEnd.MORE })
            } catch (e: Throwable) {
                runCatching { st.close() }
                throw e
            }
        }) { r ->
            if (gen != generation) {
                // за время чтения запущено другое: этот результат не нужен, курсор закрывается
                r.getOrNull()?.cursor?.let { stale -> ctx.runOwn({ _, _ -> stale.close() }, {}) }
                return@runOwn
            }
            r.onSuccess { d ->
                ctx.errors.clear()
                // правка включается, если это таблица (не представление) и база открыта на запись
                source.dbKeys = d.dbKeys
                source.info = null // метаданные читаются заново: ключ и столбцы могли измениться
                grid.editSource = if (!ctx.isView && !ctx.editorHost.entry.readOnly && !SystemObjects.readOnlyData(ctx.tableName, ctx.editorHost.objectsProvider())) source else null
                grid.setModel(GridModel(d.columns, d.rows), keepView = true)
                grid.setInfo(rowsInfo(d.rows.size, d.end))
                grid.partial = d.end != ReadEnd.END
                cursor = d.cursor
                ctx.holdOwnConnection(d.cursor != null)
                syncButtons(d.end)
            }.onFailure {
                grid.setInfo(" ")
                syncButtons(ReadEnd.END)
                // чаще всего виновато недописанное условие в поле WHERE: показываем его рядом с ошибкой сервера
                ctx.fail(if (where.isBlank()) it else IllegalStateException(t("data.queryFailed", where, errorMessage(it).lineSequence().first())))
            }
        }
    }

    /**
     * Дочитывает строки из открытого курсора ([count]: сколько, но не больше предела из настроек): порциями в фоне, по мере чтения
     * добавляя их в таблицу. Остановка кнопкой оставляет прочитанное.
     */
    private fun fetchMore(count: Int) {
        val cur = cursor ?: return
        if (fetchStop != null) return
        val gridModel = grid.model
        val room = SettingsStore.current.maxResultRows - gridModel.rowCount
        if (room <= 0) {
            finishFetch(cur, gridModel, ReadEnd.LIMIT)
            return
        }
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        fetchStop = stop
        val gen = generation
        val keyed = source.dbKeys != null
        syncButtons(ReadEnd.MORE)
        grid.setInfo(t("sql.rows.reading", gridModel.rowCount))
        var failure: Throwable? = null
        object : javax.swing.SwingWorker<ReadEnd, FetchedChunk>() {
            override fun doInBackground(): ReadEnd {
                val want = minOf(count, room)
                var got = 0
                try {
                    while (got < want && !stop.get()) {
                        val batch = ArrayList<Array<Any?>>()
                        val keys = if (keyed) ArrayList<Array<Any?>>() else null
                        val end = cur.read(minOf(FETCH_BATCH, want - got), room - got, batch, keys)
                        got += batch.size
                        if (batch.isNotEmpty()) publish(FetchedChunk(batch, keys))
                        if (end == ReadEnd.END || end == ReadEnd.MEMORY) return end
                    }
                } catch (e: Exception) {
                    // отмена запроса самой кнопкой остановки ошибкой не считается
                    if (!stop.get()) failure = e
                    return ReadEnd.STOPPED
                }
                return if (stop.get()) ReadEnd.STOPPED else if (room <= got) ReadEnd.LIMIT else ReadEnd.MORE
            }

            override fun process(chunks: List<FetchedChunk>) {
                if (gen != generation || grid.model !== gridModel) return
                for (c in chunks) {
                    gridModel.append(c.rows)
                    c.keys?.let { source.dbKeys?.addAll(it) }
                }
                grid.setInfo(t("sql.rows.reading", gridModel.rowCount))
            }

            override fun done() {
                if (gen != generation) return // чтение сменилось: состояние уже у нового
                fetchStop = null
                val end = runCatching { get() }.getOrDefault(ReadEnd.STOPPED)
                failure?.let { ctx.fail(it) }
                finishFetch(cur, gridModel, end)
            }
        }.execute()
    }

    /** Остаток для выгрузки «до конца»: строки читаются из курсора по ходу записи, в таблицу не добавляются; по окончании курсор закрывается. */
    private fun openTail(): RowTail? {
        val cur = cursor ?: return null
        if (fetchStop != null) return null
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        fetchStop = stop
        syncButtons(ReadEnd.MORE)
        val buffer = java.util.ArrayDeque<Array<Any?>>()
        var exhausted = false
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
                fetchStop = null
                finishFetch(cur, grid.model, ReadEnd.STOPPED)
            },
        )
    }

    /** Итог дочитывания: подпись, кнопки; курсор закрывается, если читать больше нечего или чтение остановлено. */
    private fun finishFetch(cur: ResultCursor, gridModel: GridModel, end: ReadEnd) {
        grid.setInfo(rowsInfo(gridModel.rowCount, end))
        grid.partial = end != ReadEnd.END
        if (end != ReadEnd.MORE) {
            cursor = null
            ctx.holdOwnConnection(false)
            ctx.runOwn({ _, _ -> cur.close() }, {})
        }
        syncButtons(end)
    }

    /** «Остановить чтение»: идущее дочитывание прерывается, иначе открытый курсор закрывается; прочитанные строки остаются. */
    private fun stopFetching() {
        val cur = cursor ?: return
        val stop = fetchStop
        if (stop != null) {
            stop.set(true)
            runCatching { cur.statement.cancel() }
            return
        }
        finishFetch(cur, grid.model, ReadEnd.STOPPED)
    }

    /** Подставляет в условие запроса значение выбранной ячейки и перечитывает данные. */
    private fun filterBy(col: Int, value: Any?) {
        val name = quoteIdentifier(model.columns[col].label)
        val cond = when (value) {
            null -> "$name is null"
            is Number, is Boolean -> "$name = $value"
            else -> "$name = '" + value.toString().replace("'", "''") + "'"
        }
        filter.text = cond
        load()
    }
}
