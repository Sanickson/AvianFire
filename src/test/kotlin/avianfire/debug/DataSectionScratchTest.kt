package avianfire.debug

import avianfire.ConnectionProfile
import avianfire.DataGrid
import avianfire.Db
import avianfire.DbEntry
import avianfire.EditorHost
import avianfire.TableEditorTab
import javax.swing.JLabel
import javax.swing.JTextField
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Вкладка «Данные» на общей таблице: типизированные значения, правка ячейки в базу, сортировка и условие на сервере. */
class DataSectionScratchTest {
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
    fun dataTabLoadsEditsAndSorts() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("DataSectionScratchTest skipped: no AVF_SCRATCH_URL")
        val setup = ScratchDb.connect()!!
        setup.autoCommit = true
        runCatching { setup.createStatement().use { it.execute("drop table DG_T") } }
        setup.createStatement().use {
            it.execute("create table DG_T (ID integer not null primary key, NAME varchar(20), AMT numeric(9,2), D date, DEFLT integer default 5)")
            it.execute("insert into DG_T (ID, NAME, AMT, D) values (1, 'one', 10.50, '2026-10-01')")
            it.execute("insert into DG_T (ID, NAME) values (2, 'two')")
            it.execute("insert into DG_T (ID, NAME, AMT, D) values (3, 'three', 3.25, '2026-10-03')")
        }
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        val entry = DbEntry("scratch", path = path, charset = "WIN1251")
        val db = Db(ConnectionProfile(path = path, user = System.getenv("AVF_SCRATCH_USER") ?: "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
        try {
            val host = EditorHost(
                entry = entry, dbProvider = { db }, objectsProvider = { null }, hint = {}, openObject = { _, _ -> }, openSql = {}, openDebugger = { _, _ -> },
                openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
            )
            var tab: TableEditorTab? = null
            SwingUtilities.invokeAndWait { tab = TableEditorTab(host, "DG_T", false) }
            @Suppress("UNCHECKED_CAST")
            val sections = field(tab!!, "sections") as List<Any>
            val data = sections.first { it.javaClass.simpleName == "DataSection" }
            SwingUtilities.invokeAndWait { (data as avianfire.Section).ensureLoaded() }
            val grid = field(data, "grid") as DataGrid
            waitFor("rows loaded") { grid.model.rowCount == 3 }
            // значения типизированы: число, строка, NUMERIC со своим масштабом, дата
            assertEquals(listOf("ID", "NAME", "AMT", "D", "DEFLT"), grid.model.columns.map { it.label })
            assertTrue(grid.model.rows[0][0] is Number && grid.model.rows[0][1] is String && grid.model.rows[0][2] is java.math.BigDecimal && grid.model.rows[0][3] is java.sql.Date)
            assertEquals("DG_T", grid.model.columns[0].table)

            val section = data as avianfire.DataSection
            waitFor("editor ready") { grid.rowEditor?.ready == true }
            fun dbValue(sql: String) = setup.createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getString(1) } }
            // правки двух полей одной строки откладываются: в базе пока старые значения, ячейки подсвечены
            SwingUtilities.invokeAndWait { grid.table.setValueAt("ONE!", 0, 1); grid.table.setValueAt("7,5", 0, 2) }
            assertEquals("one", dbValue("select NAME from DG_T where ID = 1"))
            assertTrue(grid.model.isChanged(0, 1) && grid.model.isChanged(0, 2) && section.hasPending)
            // «Сохранить» пишет строку одним UPDATE со всеми полями, одной транзакцией
            SwingUtilities.invokeAndWait { grid.rowEditor!!.save() }
            waitFor("both fields saved") { dbValue("select NAME from DG_T where ID = 1") == "ONE!" && dbValue("select cast(AMT as varchar(10)) from DG_T where ID = 1") == "7.50" }
            assertTrue(!section.hasPending && grid.model.rows[0][1] == "ONE!")

            // настоящий редактор ячейки: ввод текста, Enter (stopCellEditing), «Сохранить»
            SwingUtilities.invokeAndWait {
                grid.table.editCellAt(0, 1)
                val editor = (grid.table.editorComponent as javax.swing.JPanel).getComponent(0) as JTextField
                editor.text = "typed"
                grid.table.cellEditor.stopCellEditing()
            }
            assertTrue(section.hasPending)
            SwingUtilities.invokeAndWait { grid.rowEditor!!.save() }
            waitFor("typed saved") { dbValue("select NAME from DG_T where ID = 1") == "typed" }
            SwingUtilities.invokeAndWait { (data as avianfire.Section).reload() }
            Thread.sleep(500)
            waitFor("reloaded after edit") { grid.model.rowCount == 3 && grid.model.rows[0][1] == "typed" }

            // правка начата, но не подтверждена, и нажато «Обновить»: прежний редактор не должен остаться над новыми данными
            SwingUtilities.invokeAndWait {
                grid.table.editCellAt(1, 1)
                ((grid.table.editorComponent as javax.swing.JPanel).getComponent(0) as JTextField).text = "half-typed"
                (data as avianfire.Section).reload()
            }
            Thread.sleep(800)
            SwingUtilities.invokeAndWait { assertEquals(false, grid.table.isEditing) }
            waitFor("rows unchanged after refresh") { grid.model.rowCount == 3 }
            assertTrue(grid.model.rows.none { it[1] == "half-typed" })
            setup.createStatement().use { st -> st.executeQuery("select count(*) from DG_T where NAME = 'half-typed'").use { rs -> rs.next(); assertEquals(0, rs.getInt(1)) } }
            // общее «Обновить» вкладки объекта
            SwingUtilities.invokeAndWait { tab.onRefresh() }
            Thread.sleep(800)
            waitFor("rows after tab refresh") { (field(data, "grid") as DataGrid).model.rowCount == 3 }

            // добавление: строка появляется в таблице без перечитывания, значения умолчаний приходят из самой вставки
            val modelBefore = grid.model
            SwingUtilities.invokeAndWait { grid.rowEditor!!.insertRow(listOf("ID" to 4, "NAME" to "four")) }
            waitFor("row appended") { grid.model.rowCount == 4 }
            assertTrue(grid.model === modelBefore, "data must not be re-read")
            assertEquals(4, grid.model.rows[3][0])
            assertEquals(5, grid.model.rows[3][4]) // DEFLT = 5 заполнен сервером
            assertEquals("four", dbValue("select NAME from DG_T where ID = 4"))
            // удаление: строка исчезает без перечитывания, ключи остальных строк не сбились
            SwingUtilities.invokeAndWait { grid.rowEditor!!.deleteRow(0) }
            waitFor("row removed") { grid.model.rowCount == 3 }
            assertTrue(grid.model === modelBefore)
            assertEquals("0", dbValue("select count(*) from DG_T where ID = 1"))
            SwingUtilities.invokeAndWait { grid.table.setValueAt("two!", 0, 1) } // теперь первая строка это ID = 2
            SwingUtilities.invokeAndWait { grid.rowEditor!!.save() }
            waitFor("edit after delete saved") { dbValue("select NAME from DG_T where ID = 2") == "two!" }
            // у таблицы без первичного ключа возвращается RDB$DB_KEY
            setup.createStatement().use { st ->
                st.execute("create table DG_NK (A integer)")
                st.execute("insert into DG_NK values (1)")
            }
            setup.prepareStatement("insert into DG_NK (A) values (?) returning rdb\$db_key, A").use { ps ->
                ps.setInt(1, 2)
                assertTrue(ps.execute())
                ps.resultSet.use { rs -> assertTrue(rs.next() && rs.getBytes(1).isNotEmpty() && rs.getInt(2) == 2) }
            }
            runCatching { setup.createStatement().use { it.execute("drop table DG_NK") } }

            // сортировка по заголовку локальная: данные не перечитываются, порядок меняется только на экране, а правка уходит в нужную строку
            val modelBeforeSort = grid.model
            assertEquals(null, grid.serverSort)
            SwingUtilities.invokeAndWait { grid.table.rowSorter.sortKeys = listOf(javax.swing.RowSorter.SortKey(0, javax.swing.SortOrder.DESCENDING)) }
            assertTrue(grid.model === modelBeforeSort, "sorting must not re-read the data")
            SwingUtilities.invokeAndWait { assertEquals(4, grid.table.getValueAt(0, 0)) }
            SwingUtilities.invokeAndWait { grid.table.setValueAt("top!", 0, 1) } // первая строка на экране это ID = 4
            SwingUtilities.invokeAndWait { grid.rowEditor!!.save() }
            waitFor("edit through sorted view") { dbValue("select NAME from DG_T where ID = 4") == "top!" }
            assertEquals("two!", dbValue("select NAME from DG_T where ID = 2"))
            SwingUtilities.invokeAndWait { grid.table.rowSorter.sortKeys = emptyList() }

            // группировка и сортировка независимы от сервера
            SwingUtilities.invokeAndWait { grid.setGroups(listOf(1)) }
            waitFor("grouped") { grid.table.model.javaClass.simpleName == "GroupedModel" }
            SwingUtilities.invokeAndWait { grid.setGroups(emptyList()) }

            // условие запроса: только строки подходящие под WHERE
            SwingUtilities.invokeAndWait { (field(data, "filter") as JTextField).text = "ID > 2" ; (field(data, "filter") as JTextField).postActionEvent() }
            waitFor("filtered") { grid.model.rowCount == 2 }

            // недописанное условие: ошибка не в модальном окне, а в панели внизу вкладки, с самим условием
            SwingUtilities.invokeAndWait { (field(data, "filter") as JTextField).text = "ID >" ; (field(data, "filter") as JTextField).postActionEvent() }
            val panel = field(tab, "errorPanel") as avianfire.ErrorPanel
            waitFor("error panel") { panel.shown.contains("ID >") }
            assertTrue(panel.shown.contains(avianfire.t("data.queryFailed", "ID >", "").substringBefore("Ошибка")))
            // следующее чтение прошло без ошибки: текст стёрт, панель закрыта
            SwingUtilities.invokeAndWait { (field(data, "filter") as JTextField).text = "ID > 2" ; (field(data, "filter") as JTextField).postActionEvent() }
            waitFor("error panel closed") { panel.shown.isEmpty() && !panel.isVisible }
        } finally {
            runCatching { setup.createStatement().use { it.execute("drop table DG_T") } }
            setup.close()
            db.close()
        }
    }
}
