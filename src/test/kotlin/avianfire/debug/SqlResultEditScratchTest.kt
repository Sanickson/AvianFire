package avianfire.debug

import avianfire.DataGrid
import avianfire.DbEntry
import avianfire.QueryTab
import avianfire.SqlTab
import javax.swing.JLabel
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Результат SQL-запроса из одной таблицы правится как данные таблицы: по ключу, с псевдонимами полей, в автокоммите и в транзакции вкладки. */
class SqlResultEditScratchTest {
    private fun field(target: Any, name: String): Any {
        val f = generateSequence<Class<*>>(target.javaClass) { it.superclass }.firstNotNullOf { c -> c.declaredFields.firstOrNull { it.name == name } }
        f.isAccessible = true
        return f.get(target)
    }

    private fun waitFor(what: String, check: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < end) { if (check()) return; Thread.sleep(100) }
        throw AssertionError("timeout: $what")
    }

    @Test
    fun queryResultFromOneTableIsEditable() {
        if (System.getenv("AVF_SCRATCH_URL") == null) return println("SqlResultEditScratchTest skipped: no AVF_SCRATCH_URL")
        val setup = ScratchDb.connect()!!
        setup.autoCommit = true
        runCatching { setup.createStatement().use { it.execute("drop table DG_Q") } }
        runCatching { setup.createStatement().use { it.execute("drop table DG_REF") } }
        setup.createStatement().use {
            it.execute("create table DG_REF (ID integer not null primary key, TITLE varchar(20))")
            it.execute("insert into DG_REF values (1, 'ref one')")
            it.execute("create table DG_Q (ID integer not null primary key, NAME varchar(20), AMT numeric(9,2), REFID integer references DG_REF(ID))")
            it.execute("insert into DG_Q (ID, NAME, AMT) values (1, 'one', 1.5)")
            it.execute("insert into DG_Q (ID, NAME, AMT) values (2, 'two', 2.5)")
            it.execute("insert into DG_Q (ID, NAME, AMT) values (3, 'three', 3.5)")
        }
        fun dbValue(sql: String) = setup.createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getString(1) } }
        val db = ScratchDb.db()!!
        try {
            var tab: SqlTab? = null
            SwingUtilities.invokeAndWait { tab = QueryTab(DbEntry("scratch"), { db }, { null }, { _, _ -> }, { }) }
            val t = tab!!
            val grid = field(t, "dataGrid") as DataGrid
            fun runQuery(sql: String, rows: Int) {
                SwingUtilities.invokeAndWait { t.editor.text = sql; t.run() }
                waitFor("rows for $sql") { grid.model.rowCount == rows && grid.rowEditor != null }
                waitFor("editor ready") { grid.rowEditor?.ready == true }
            }

            // запрос к одной системной таблице (не MON$): результат только для чтения, таблица правку не включает
            SwingUtilities.invokeAndWait { t.editor.text = "select rdb\$relation_name from rdb\$relations where rdb\$relation_name = 'DG_Q'"; t.run() }
            waitFor("system table rows") { grid.model.rowCount == 1 }
            Thread.sleep(500)
            assertEquals(null, grid.rowEditor)
            assertEquals(null, grid.editSource)

            // псевдоним поля: правка пишется в настоящий столбец NAME, ключ берётся из значений строки
            runQuery("select ID, NAME as N, AMT from DG_Q where ID > 1 order by ID", 2)
            assertEquals(listOf("ID", "N", "AMT"), grid.model.columns.map { it.label })
            assertEquals("NAME", grid.model.columns[1].name)
            SwingUtilities.invokeAndWait { grid.table.setValueAt("TWO!", 0, 1); grid.table.setValueAt("9,5", 0, 2) }
            assertEquals("two", dbValue("select NAME from DG_Q where ID = 2"))
            SwingUtilities.invokeAndWait { grid.rowEditor!!.save() }
            waitFor("alias edit saved") { dbValue("select NAME from DG_Q where ID = 2") == "TWO!" && dbValue("select cast(AMT as varchar(10)) from DG_Q where ID = 2") == "9.50" }

            // добавление: строка приходит из RETURNING и ложится в столбцы результата по именам; удаление убирает строку
            val before = grid.model
            SwingUtilities.invokeAndWait { grid.rowEditor!!.insertRow(listOf("ID" to 7, "NAME" to "seven")) }
            waitFor("row appended") { grid.model.rowCount == 3 }
            assertTrue(grid.model === before)
            assertEquals(listOf<Any?>(7, "seven", null), grid.model.rows[2].toList())
            SwingUtilities.invokeAndWait { grid.rowEditor!!.deleteRow(0) }
            waitFor("row removed") { grid.model.rowCount == 2 }
            assertEquals("0", dbValue("select count(*) from DG_Q where ID = 2"))

            // полная строка для клонирования читается из базы, даже если части полей в результате нет; внешний ключ распознаётся
            runQuery("select ID, NAME from DG_Q where ID = 3", 1)
            var stored: Map<String, Any?>? = null
            SwingUtilities.invokeAndWait { grid.rowEditor!!.readRow(0) { stored = it } }
            waitFor("stored row read") { stored != null }
            assertEquals(3, stored!!["ID"])
            assertEquals("three", stored!!["NAME"])
            assertEquals(java.math.BigDecimal("3.50"), stored!!["AMT"]) // поле AMT в результате не выбиралось
            assertEquals("DG_REF" to "ID", grid.rowEditor!!.foreignKey("REFID"))
            assertEquals(null, grid.rowEditor!!.foreignKey("NAME"))

            // у поля внешнего ключа в таблице свой редактор ячейки с кнопкой выбора из связанной таблицы
            runQuery("select ID, NAME, REFID from DG_Q where ID = 3", 1)
            waitFor("new result with three columns") { grid.model.columns.size == 3 && grid.rowEditor?.ready == true }
            val refColumn = (0 until grid.table.columnModel.columnCount).map { grid.table.columnModel.getColumn(it) }.first { it.modelIndex == 2 }
            assertTrue(refColumn.cellEditor is avianfire.ForeignKeyCellEditor)
            assertTrue((0 until grid.table.columnModel.columnCount).map { grid.table.columnModel.getColumn(it) }.first { it.modelIndex == 1 }.cellEditor is avianfire.InputCellEditor) // обычное поле: ввод по типу

            // запрос без ключа в столбцах или с выражениями править нельзя
            runQueryNoEdit(t, grid, "select NAME, AMT from DG_Q", 3)
            runQueryNoEdit(t, grid, "select count(*) from DG_Q", 1)

            // режим транзакции: правка идёт в соединении вкладки и в базе появляется после «Коммит»
            SwingUtilities.invokeAndWait { (field(t, "autoCommit") as javax.swing.JCheckBox).doClick() }
            runQuery("select ID, NAME from DG_Q where ID = 1", 1)
            SwingUtilities.invokeAndWait { grid.table.setValueAt("ONE tx", 0, 1); grid.rowEditor!!.save() }
            waitFor("in-transaction edit visible in the tab") { grid.model.rows[0][1] == "ONE tx" }
            Thread.sleep(300)
            assertEquals("one", dbValue("select NAME from DG_Q where ID = 1")) // другая транзакция ещё не видит
            SwingUtilities.invokeAndWait { t.commit() }
            waitFor("committed") { dbValue("select NAME from DG_Q where ID = 1") == "ONE tx" }
            SwingUtilities.invokeAndWait { t.dispose() }
        } finally {
            runCatching { setup.createStatement().use { it.execute("drop table DG_Q") } }
            runCatching { setup.createStatement().use { it.execute("drop table DG_REF") } }
            setup.close()
            db.close()
        }
    }

    private fun runQueryNoEdit(t: SqlTab, grid: DataGrid, sql: String, rows: Int) {
        SwingUtilities.invokeAndWait { t.editor.text = sql; t.run() }
        waitFor("rows for $sql") { grid.model.rowCount == rows }
        Thread.sleep(600)
        assertEquals(false, grid.rowEditor?.ready == true, sql)
    }

    /** Пока курсор открыт и результат не дочитан, «Анализ» и «Подробно» показывают статистику оператора на сейчас. */
    @Test
    fun partialStatisticsWhileCursorIsOpen() {
        if (System.getenv("AVF_SCRATCH_URL") == null) return println("SqlResultEditScratchTest skipped: no AVF_SCRATCH_URL")
        ScratchDb.connect()?.close()
        val db = ScratchDb.db()!!
        try {
            var tab: SqlTab? = null
            SwingUtilities.invokeAndWait { tab = QueryTab(DbEntry("scratch"), { db }, { null }, { _, _ -> }, { }) }
            val t = tab!!
            val grid = field(t, "dataGrid") as DataGrid
            val pages = field(t, "perfPages") as avianfire.PerfPages
            SwingUtilities.invokeAndWait { t.editor.text = "select f.rdb\$field_name, y.rdb\$type_name from rdb\$relation_fields f, rdb\$types y"; t.run() }
            waitFor("first chunk") { grid.model.rowCount > 0 }
            assertTrue(grid.partial, "the result must not be read to the end for this check")
            waitFor("partial statistics") { pages.shown?.tables?.any { it.name == "RDB\$TYPES" && it.seqReads > 0 } == true }
            val partial = pages.shown!!
            assertEquals(grid.model.rowCount, partial.rows)
            // дочитывание обновляет статистику: чтений больше
            val before = partial.tables.first { it.name == "RDB\$TYPES" }.seqReads
            SwingUtilities.invokeAndWait { t.run(fetchAll = true) }
            waitFor("more statistics") { pages.shown?.tables?.firstOrNull { it.name == "RDB\$TYPES" }?.let { it.seqReads > before } == true }
            waitFor("complete state") { pages.noteText == avianfire.t("perf.complete", grid.model.rowCount) }

            // остановка чтения: курсор закрывается, статистика помечена неполной (красный кружок)
            SwingUtilities.invokeAndWait { t.editor.text = "select f.rdb\$field_name, y.rdb\$type_name from rdb\$relation_fields f, rdb\$types y"; t.run() }
            waitFor("first chunk again") { grid.model.rowCount in 1..9999 && grid.partial }
            waitFor("partial state") { pages.noteText.startsWith("Частично") || pages.noteText.startsWith("Partial") }
            val stopButton = field(t, "stopFetchButton") as javax.swing.JButton
            waitFor("stop enabled") { stopButton.isEnabled }
            val rows = grid.model.rowCount
            SwingUtilities.invokeAndWait { stopButton.doClick() }
            waitFor("stopped state") { pages.noteText == avianfire.t("perf.stopped", rows) }
            assertTrue(!stopButton.isEnabled && grid.model.rowCount == rows)
        } finally {
            db.close()
        }
    }

    /** «Прочитать все» читает порциями: число строк растёт, чтение можно остановить кнопкой, прочитанное остаётся. */
    @Test
    fun readAllGrowsAndCanBeStopped() {
        if (System.getenv("AVF_SCRATCH_URL") == null) return println("SqlResultEditScratchTest skipped: no AVF_SCRATCH_URL")
        ScratchDb.connect()?.close()
        val db = ScratchDb.db()!!
        try {
            var tab: SqlTab? = null
            SwingUtilities.invokeAndWait { tab = QueryTab(DbEntry("scratch"), { db }, { null }, { _, _ -> }, { }) }
            val t = tab!!
            val grid = field(t, "dataGrid") as DataGrid
            val pages = field(t, "perfPages") as avianfire.PerfPages
            val allButton = field(t, "allButton") as javax.swing.JButton
            val stopButton = field(t, "stopFetchButton") as javax.swing.JButton
            // три таблицы в произведении: строк больше предела, читать можно долго
            SwingUtilities.invokeAndWait { t.editor.text = "select f.rdb\$field_name, y.rdb\$type_name, z.rdb\$type_name from rdb\$relation_fields f, rdb\$types y, rdb\$types z"; t.run() }
            waitFor("first chunk") { grid.model.rowCount in 1..1999 && allButton.isEnabled }
            SwingUtilities.invokeAndWait { allButton.doClick() }
            // число строк растёт, пока идёт чтение, и кнопка остановки доступна
            val seen = sortedSetOf<Int>()
            waitFor("rows grow while reading") { seen += grid.model.rowCount; stopButton.isEnabled && seen.size >= 3 && grid.model.rowCount > 5000 }
            val before = grid.model.rowCount
            // во время чтения статистика не пересчитывается, подпись об этом говорит
            assertEquals(avianfire.t("perf.reading"), pages.noteText)
            SwingUtilities.invokeAndWait { stopButton.doClick() }
            waitFor("reading stopped") { !stopButton.isEnabled && pages.noteText.startsWith("Чтение остановлено") }
            val rows = grid.model.rowCount
            assertTrue(rows >= before && rows < 1_000_000, "stopped before the limit: $rows rows")
            assertEquals(avianfire.t("perf.stopped", rows), pages.noteText)
        } finally {
            db.close()
        }
    }
}
