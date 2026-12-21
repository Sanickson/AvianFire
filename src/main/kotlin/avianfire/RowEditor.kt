package avianfire

import java.awt.Component
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Types
import javax.swing.JOptionPane
import javax.swing.JButton

/** Как редактор строк обращается к базе: метаданные читаются отдельно, запись идёт через хранилище, которое отвечает за транзакцию. */
interface RowStore {
    /** Чтение метаданных таблицы (первичный ключ, столбцы). */
    fun <T> meta(work: (Metadata) -> T, done: (Result<T>) -> Unit)

    /** Чтение данных (например, полной строки для клонирования, строк связанной таблицы): отдельное соединение, ничего не меняет. */
    fun <T> read(work: (Connection) -> T, done: (Result<T>) -> Unit)

    /** Запись: [work] выполняет операторы, а атомарность (всё или ничего) и фиксацию обеспечивает хранилище. */
    fun <T> write(work: (Connection) -> T, done: (Result<T>) -> Unit)

    fun fail(e: Throwable)

    /** Правки ячеек записаны в базу (хранилище может сообщить об этом пользователю). */
    fun saved(rows: Int) {}

    /** Почему править сейчас нельзя (например, в транзакции вкладки есть неподтверждённые изменения); null: можно. Без побочных действий. */
    fun editBlocked(): String? = null
    val dialogParent: Component?
    fun canWrite(): Boolean
}

/** Выполняет [work] на соединении одной транзакцией с фиксацией; при ошибке откатывает. Автокоммит соединения восстанавливается. */
fun <T> atomically(c: Connection, work: (Connection) -> T): T {
    val auto = c.autoCommit
    c.autoCommit = false
    try {
        return work(c).also { c.commit() }
    } catch (e: Throwable) {
        runCatching { c.rollback() }
        throw e
    } finally {
        c.autoCommit = auto
    }
}

/** Сведения о таблице базы: столбцы первичного ключа (null: ключа нет) и все столбцы. */
class TableInfo(
    val key: List<String>?, val columns: List<ColumnInfo>,
    /** Внешние ключи из одного поля: имя поля (в верхнем регистре) -> связанная таблица и поле. */
    val foreign: Map<String, Pair<String, String>> = emptyMap(),
)

/** Значение поля текстом для формы: даты и время как их понимает ввод, числа без экспоненты. */
fun valueText(v: Any?): String = when (v) {
    null, is Placeholder -> ""
    is java.math.BigDecimal -> v.toPlainString()
    else -> v.toString()
}

/**
 * Таблица базы, с которой работает таблица на экране. Если у неё есть первичный ключ и все его столбцы есть в результате, строки
 * можно править, добавлять, клонировать и удалять. [dbKeys]: для таблицы без первичного ключа `RDB$DB_KEY` каждой строки по порядку
 * строк (его читает и ведёт владелец и редактор при вставке и удалении).
 */
class EditSource(val table: String, val store: RowStore) {
    var dbKeys: ArrayList<Array<Any?>>? = null
    internal var info: TableInfo? = null
}

/** Тип JDBC по типу поля из метаданных: по нему разбирается введённый текст; неизвестные типы передаются серверу строкой. */
fun jdbcTypeOf(baseType: String): Int = when (baseType.uppercase()) {
    "SMALLINT" -> Types.SMALLINT
    "INTEGER" -> Types.INTEGER
    "BIGINT", "INT128" -> Types.BIGINT
    "NUMERIC" -> Types.NUMERIC
    "DECIMAL" -> Types.DECIMAL
    "FLOAT" -> Types.FLOAT
    "DOUBLE PRECISION" -> Types.DOUBLE
    "DATE" -> Types.DATE
    "TIME" -> Types.TIME
    "TIMESTAMP" -> Types.TIMESTAMP
    "BOOLEAN" -> Types.BOOLEAN
    "CHAR", "VARCHAR" -> Types.VARCHAR
    else -> Types.OTHER
}

/**
 * Правка строк таблицы на экране в таблице базы. Значения ячеек сначала копятся (подсвечиваются), «Сохранить» пишет каждую
 * изменённую строку одним `UPDATE` со всеми изменёнными полями, все строки одной транзакцией. Добавление строки (в том числе
 * копией выбранной) выполняет `INSERT … RETURNING`, поэтому значения от умолчаний, генераторов и триггеров видны сразу;
 * удаление убирает строку из таблицы на экране. Данные при этом не перечитываются.
 */
class RowEditor(private val grid: DataGrid, private val model: GridModel, private val source: EditSource) {
    private val store = source.store
    private var key: List<String>? = null
    private var keyIdx: List<Int> = emptyList()
    private var tableColumns: List<ColumnInfo> = emptyList()

    /** Метаданные получены и строки можно править. */
    var ready = false
        private set

    val hasPending: Boolean get() = model.changes.isNotEmpty()

    /** Правка разрешена: хранилище не запретило и база не только для чтения; причина запрета показывается там, где хранилище показывает ошибки. */
    private fun allowed(): Boolean {
        store.editBlocked()?.let { store.fail(IllegalStateException(it)); return false }
        return store.canWrite()
    }

    /** Причина, по которой правка недоступна (для строки сведений таблицы). */
    val blockedReason: String? get() = store.editBlocked()

    fun attach() {
        source.info?.let { return configure(it) }
        store.meta({ m ->
            val constraints = m.constraints(source.table)
            val foreign = constraints.filter { it.type == ConstraintType.FOREIGN && it.columns.size == 1 && it.refTable != null && it.refColumns.size == 1 }
                .associate { it.columns[0].uppercase() to (it.refTable!! to it.refColumns[0]) }
            TableInfo(constraints.firstOrNull { it.type == ConstraintType.PRIMARY }?.columns, m.columns(source.table), foreign)
        }) { r ->
            r.onSuccess { source.info = it; if (grid.model === model) configure(it) }
        }
    }

    private fun configure(info: TableInfo) {
        key = info.key
        tableColumns = info.columns
        val own = { c: GridColumn -> c.table.equals(source.table, true) }
        keyIdx = info.key?.map { name -> model.columns.indexOfFirst { own(it) && it.name.equals(name, true) } }.orEmpty()
        val usable = if (info.key != null) keyIdx.all { it >= 0 } else source.dbKeys != null
        noKeyReason = if (usable) null else if (info.key != null) t("data.mode.none.cols", info.key.joinToString(", ")) else t("data.mode.none.nokey")
        if (!usable) return grid.editorStateChanged()
        // поле можно править по своей природе (не вычисляемое и т. п.); от состояния транзакции зависит только само разрешение,
        // поэтому ввод по типу ставится на такие поля сразу, а когда править нельзя, ячейки просто не открываются
        val editableByNature = { col: Int ->
            val c = model.columns[col]
            own(c) && (DataSupport.editableType(c.sqlType) || isTextBlob(c) || isBinaryBlob(c)) &&
                tableColumns.firstOrNull { it.name.equals(c.name, true) }?.let { it.computedSource == null && it.identity?.contains("ALWAYS") != true } == true
        }
        model.editable = { col -> store.editBlocked() == null && editableByNature(col) }
        model.onEdit = { row, col, text -> stageCell(row, col, text) }
        // ввод в ячейке по типу поля (число, дата с календарём, время, логическое, текст); у внешнего ключа ещё кнопка выбора из таблицы
        val editors = HashMap<Int, javax.swing.table.TableCellEditor>()
        model.columns.forEachIndexed { i, c ->
            if (!editableByNature(i)) return@forEachIndexed
            val column = tableColumns.firstOrNull { it.name.equals(c.name, true) } ?: return@forEachIndexed
            if (isTextBlob(c) || isBinaryBlob(c)) {
                editors[i] = BlobCellEditor { viewRow, done -> grid.dataRowAt(viewRow)?.let { openBlobEditor(it, i, done) } ?: done() }
                return@forEachIndexed
            }
            val input = valueInputFor(column, compact = true)
            val fk = info.foreign[c.name.uppercase()]
            editors[i] = if (fk != null) ForeignKeyCellEditor(input, c.sqlType) { current -> RowPicker.pick(store.dialogParent, store, fk.first, fk.second, current) }
            else InputCellEditor(input, c.sqlType)
        }
        grid.installCellEditors(editors)
        ready = true
        grid.editorStateChanged()
    }

    private val usesDbKey: Boolean get() = key == null

    /** Строки находятся по `RDB$DB_KEY` (у таблицы нет первичного ключа), а не по первичному ключу. */
    internal val byDbKey: Boolean get() = usesDbKey

    /** Почему ключ строки не получен и правка недоступна (подсказка серого значка); null: ключ есть. */
    internal var noKeyReason: String? = null
        private set

    /** Столбец таблицы с текстовым BLOB (SUB_TYPE TEXT): правится окном редактора BLOB. */
    private fun isTextBlob(c: GridColumn): Boolean =
        tableColumns.firstOrNull { it.name.equals(c.name, true) }?.let { it.baseType.equals("BLOB", true) && it.subType == 1 } == true

    /** Столбец таблицы с двоичным BLOB (любой SUB_TYPE, кроме TEXT): правится двоичным редактором. */
    private fun isBinaryBlob(c: GridColumn): Boolean =
        tableColumns.firstOrNull { it.name.equals(c.name, true) }?.let { it.baseType.equals("BLOB", true) && (it.subType ?: 0) != 1 } == true

    /**
     * Открывает редактор текстового BLOB ячейки ([row] номер в [GridModel.rows]): показывает отложенное значение ячейки, а если его нет,
     * весь текст из базы (в таблице показаны только первые символы). Результат откладывается, как остальные правки ячеек.
     */
    internal fun openBlobEditor(row: Int, col: Int, done: () -> Unit) {
        if (!allowed()) return done()
        val column = model.columns[col]
        val title = t("blob.title", column.name)
        if (isBinaryBlob(column)) return openBinaryEditor(row, col, title, done)
        fun edit(text: String?) {
            when (val edit = BlobTextDialog.show(store.dialogParent, title, text)) {
                is BlobEdit.Text -> stageBlob(row, col, edit.value)
                BlobEdit.Null -> stageBlob(row, col, null)
                null -> Unit
            }
            done()
        }
        val staged = model.changes[row]
        if (staged != null && staged.containsKey(col)) return edit(staged[col] as? String)
        val rowKey = keyOf(row) ?: return done()
        val sql = "select ${quoteIdentifier(column.name)} from ${quoteIdentifier(source.table)} where ${whereKey()}"
        store.read({ c ->
            c.prepareStatement(sql).use { ps ->
                bindKey(ps, 1, rowKey)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        }) { r -> r.onSuccess { edit(it) }.onFailure { store.fail(it); done() } }
    }

    /** Окно двоичного редактора; тест подменяет его, чтобы обойтись без модального окна. */
    internal var binaryEditorUi: (java.awt.Component?, String, ByteArray?) -> BinaryEdit? = BlobBinaryDialog::show

    /** Двоичный редактор: байты из отложенного значения ячейки или из базы целиком. */
    private fun openBinaryEditor(row: Int, col: Int, title: String, done: () -> Unit) {
        fun edit(bytes: ByteArray?) {
            binaryEditorUi(store.dialogParent, title, bytes)?.let { stageBinary(row, col, it.bytes) }
            done()
        }
        val staged = model.changes[row]
        if (staged != null && staged.containsKey(col)) return edit((staged[col] as? BinaryValue)?.bytes)
        val rowKey = keyOf(row) ?: return done()
        val column = model.columns[col]
        val sql = "select ${quoteIdentifier(column.name)} from ${quoteIdentifier(source.table)} where ${whereKey()}"
        store.read({ c ->
            c.prepareStatement(sql).use { ps ->
                bindKey(ps, 1, rowKey)
                ps.executeQuery().use { rs ->
                    if (!rs.next()) null
                    else rs.getBlob(1)?.let { blob ->
                        if (blob.length() > BlobBinaryDialog.MAX_BYTES) throw IllegalStateException(t("blob.bin.tooBig", (BlobBinaryDialog.MAX_BYTES / 1024 / 1024).toString()))
                        blob.getBytes(1, blob.length().toInt())
                    }
                }
            }
        }) { r -> r.onSuccess { edit(it) }.onFailure { store.fail(it); done() } }
    }

    /** Откладывает двоичное значение BLOB (null это NULL). */
    internal fun stageBinary(row: Int, col: Int, bytes: ByteArray?) {
        if (!allowed()) return
        model.stage(row, col, bytes?.let { BinaryValue(it) })
        grid.editorStateChanged()
    }

    /** Откладывает текст BLOB (пустой текст это NULL). */
    internal fun stageBlob(row: Int, col: Int, text: String?) {
        if (!allowed()) return
        model.stage(row, col, text?.takeIf { it.isNotEmpty() })
        grid.editorStateChanged()
    }

    private fun keyOf(row: Int): Array<Any?>? =
        if (usesDbKey) source.dbKeys?.getOrNull(row) else Array(keyIdx.size) { model.rows[row][keyIdx[it]] }

    private fun whereKey() = if (usesDbKey) "rdb\$db_key = ?" else key!!.joinToString(" and ") { "${quoteIdentifier(it)} = ?" }

    private fun bindKey(ps: PreparedStatement, first: Int, values: Array<Any?>) {
        values.forEachIndexed { i, v -> DataSupport.bind(ps, first + i, v, if (usesDbKey) Types.BINARY else model.columns[keyIdx[i]].sqlType) }
    }

    // ---------- правка ячеек ----------

    private fun stageCell(row: Int, col: Int, text: String) {
        if (!allowed()) return
        val value = try {
            DataSupport.parse(text, model.columns[col].sqlType)
        } catch (e: Exception) {
            store.fail(IllegalArgumentException(t("data.badValue", text)))
            return
        }
        model.stage(row, col, value)
        grid.editorStateChanged()
    }

    /** Значение выбранной ячейки откладывается как NULL. */
    fun setNull(row: Int, col: Int) {
        if (model.editable?.invoke(col) != true || !allowed()) return
        model.stage(row, col, null)
        grid.editorStateChanged()
    }

    /**
     * Выполняет [action], когда несохранённых правок нет: если они есть, спрашивает «Сохранить?». «Да» записывает правки и
     * продолжает, «Нет» отбрасывает их и продолжает, «Отмена» оставляет всё как есть.
     */
    fun resolvePending(action: () -> Unit) {
        if (!hasPending) return action()
        val answer = JOptionPane.showConfirmDialog(store.dialogParent, t("data.pending.ask", model.changes.size), t("data.pending.title"), JOptionPane.YES_NO_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE)
        when (answer) {
            JOptionPane.YES_OPTION -> save(action)
            JOptionPane.NO_OPTION -> { discard(); action() }
            else -> Unit
        }
    }

    fun discard() {
        model.discardChanges()
        grid.editorStateChanged()
    }

    /** Записывает правки: по одному `UPDATE` на изменённую строку со всеми её изменёнными полями. */
    fun save(then: () -> Unit = {}) {
        if (!hasPending) return then()
        if (!allowed()) return
        val batch = model.changes.map { (row, cols) -> Triple(row, keyOf(row) ?: return, cols.toMap()) }
        val columns = model.columns
        store.write({ c ->
            for ((_, rowKey, cols) in batch) {
                val names = cols.keys.toList()
                val sql = "update ${quoteIdentifier(source.table)} set ${names.joinToString(", ") { quoteIdentifier(columns[it].name) + " = ?" }} where ${whereKey()}"
                c.prepareStatement(sql).use { ps ->
                    names.forEachIndexed { i, col -> DataSupport.bind(ps, i + 1, cols[col], columns[col].sqlType) }
                    bindKey(ps, names.size + 1, rowKey)
                    val n = ps.executeUpdate()
                    if (n != 1) throw IllegalStateException(t("data.updatedRows", n))
                }
            }
        }) { r ->
            r.onSuccess {
                // изменённые ключевые поля: ключ по значениям строки обновится сам, ключ RDB$DB_KEY при правке не меняется
                model.acceptChanges()
                grid.editorStateChanged()
                grid.setInfoTemporary(t("data.saved.rows", batch.size))
                store.saved(batch.size)
                then()
            }.onFailure { store.fail(it) }
        }
    }

    // ---------- добавление и клонирование ----------

    fun add() = form(null)

    /** Форма добавления с теми же значениями, что в строке [row]; поля первичного ключа остаются пустыми (их даст генератор или ввод). */
    fun clone(row: Int) = form(row)

    private fun form(cloneOf: Int?) {
        if (!allowed()) return
        if (cloneOf == null) return openForm(emptyMap(), false)
        readRow(cloneOf) { openForm(it, true) }
    }

    /**
     * Читает строку [row] из базы целиком (имя поля в верхнем регистре -> значение): в таблице на экране могут быть не все поля.
     * Несохранённые правки этой строки накладываются поверх.
     */
    internal fun readRow(row: Int, then: (Map<String, Any?>) -> Unit) {
        val rowKey = keyOf(row) ?: return
        val names = tableColumns.map { quoteIdentifier(it.name) }
        val sql = "select ${names.joinToString(", ")} from ${quoteIdentifier(source.table)} where ${whereKey()}"
        store.read({ c ->
            c.prepareStatement(sql).use { ps ->
                bindKey(ps, 1, rowKey)
                ps.executeQuery().use { rs ->
                    if (!rs.next()) return@use emptyMap<String, Any?>()
                    tableColumns.mapIndexed { i, col -> col.name.uppercase() to ResultCursor.cell(rs.getObject(i + 1)) }.toMap()
                }
            }
        }) { r ->
            r.onSuccess { stored ->
                val values = HashMap(stored)
                model.changes[row]?.forEach { (col, v) -> values[model.columns[col].name.uppercase()] = v }
                then(values)
            }.onFailure { store.fail(it) }
        }
    }

    private fun openForm(values: Map<String, Any?>, cloning: Boolean) {
        val columns = tableColumns.filter { it.computedSource == null && it.identity?.contains("ALWAYS") != true }
        val isKey = { name: String -> key?.any { it.equals(name, true) } == true }
        val rows = columns.map { c ->
            val input = valueInputFor(c)
            if (cloning && !isKey(c.name) && values.containsKey(c.name.uppercase())) input.text = valueText(values[c.name.uppercase()])
            val extra = foreignKey(c.name)?.let { (refTable, refColumn) ->
                JButton("…").apply {
                    toolTipText = t("picker.tip", refTable)
                    isFocusable = false
                    addActionListener { RowPicker.pick(store.dialogParent, store, refTable, refColumn)?.let { picked -> input.text = picked } }
                }
            }
            FormRow("${c.name}  (${c.declaredType.replace(Regex("\\s+SEGMENT SIZE \\d+", RegexOption.IGNORE_CASE), "")})", c.notNull && c.defaultSource == null && c.identity == null && !isKey(c.name), input, extra)
        }
        if (!FormDialog.show(store.dialogParent, t(if (cloning) "data.cloneRow" else "data.newRow"), rows)) return
        val given = try {
            rows.zip(columns).filter { it.first.input.text.isNotEmpty() }.map { (row, c) -> c.name to DataSupport.parse(row.input.text, jdbcTypeOf(c.baseType)) }
        } catch (e: Exception) {
            store.fail(IllegalArgumentException(t("data.badValue", e.message)))
            return
        }
        insertRow(given)
    }

    /** Таблица и поле, на которое ссылается внешний ключ из одного поля [column] (null: поле не внешний ключ). */
    internal fun foreignKey(column: String): Pair<String, String>? = source.info?.foreign?.get(column.uppercase())

    /**
     * Добавляет строку и показывает её внизу таблицы без перечитывания. Значения, которые заполнили умолчания, генераторы и
     * триггеры, приходят из самой вставки (`RETURNING`). При сортировке на сервере строка стоит в конце, пока данные не перечитают.
     */
    fun insertRow(values: List<Pair<String, Any?>>) {
        if (!allowed()) return
        val table = quoteIdentifier(source.table)
        val offset = if (usesDbKey) 1 else 0
        val returning = (if (usesDbKey) listOf("RDB\$DB_KEY") else emptyList()) + tableColumns.map { quoteIdentifier(it.name) }
        val sql = (if (values.isEmpty()) "insert into $table default values"
        else "insert into $table (${values.joinToString(", ") { quoteIdentifier(it.first) }}) values (${values.joinToString(", ") { "?" }})") +
            " returning " + returning.joinToString(", ")
        val columns = model.columns
        store.write({ c ->
            c.prepareStatement(sql).use { ps ->
                values.forEachIndexed { i, (name, v) ->
                    DataSupport.bind(ps, i + 1, v, jdbcTypeOf(tableColumns.first { it.name.equals(name, true) }.baseType))
                }
                val rs = if (ps.execute()) ps.resultSet else null
                rs.use {
                    if (it == null || !it.next()) return@use null
                    val returned = Array(tableColumns.size) { i ->
                        when (val v = it.getObject(i + 1 + offset)) {
                            is java.sql.Clob -> v.getSubString(1, minOf(v.length(), 300L).toInt())
                            else -> ResultCursor.cell(v)
                        }
                    }
                    returned to (if (usesDbKey) arrayOf<Any?>(it.getBytes(1)) else null)
                }
            }
        }) { r ->
            r.onSuccess { added ->
                if (added == null) return@onSuccess
                // столбцы результата: значения по именам полей таблицы, вычисляемые и чужие столбцы пустые
                val row = Array(columns.size) { j ->
                    val c = columns[j]
                    val at = if (c.table.equals(source.table, true)) tableColumns.indexOfFirst { it.name.equals(c.name, true) } else -1
                    if (at >= 0) added.first[at] else null
                }
                model.append(listOf(row))
                added.second?.let { source.dbKeys?.add(it) }
                grid.editorStateChanged()
                grid.revealRow(model.rowCount - 1)
            }.onFailure { store.fail(it) }
        }
    }

    // ---------- удаление ----------

    fun delete(row: Int) {
        if (!allowed()) return
        if (JOptionPane.showConfirmDialog(store.dialogParent, t("data.deleteConfirm"), t("action.delete"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
        deleteRow(row)
    }

    /** Удаляет строку [row] в базе и убирает её из таблицы на экране; данные заново не читаются. */
    fun deleteRow(row: Int) {
        val rowKey = keyOf(row) ?: return
        val sql = "delete from ${quoteIdentifier(source.table)} where ${whereKey()}"
        store.write({ c -> c.prepareStatement(sql).use { ps -> bindKey(ps, 1, rowKey); ps.executeUpdate() } }) { r ->
            r.onSuccess { n ->
                if (n != 1) {
                    store.fail(IllegalStateException(t("data.updatedRows", n)))
                    return@onSuccess
                }
                model.removeRow(row)
                source.dbKeys?.removeAt(row)
                grid.editorStateChanged()
            }.onFailure { store.fail(it) }
        }
    }
}
