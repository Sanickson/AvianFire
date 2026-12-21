package avianfire.debug

import avianfire.ConnectionProfile
import avianfire.DataGrid
import avianfire.Db
import avianfire.DbEntry
import avianfire.EditorHost
import avianfire.TableEditorTab
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** «Данные» таблицы читаются на собственном соединении вкладки: общее соединение пула занято, а данные всё равно загружаются. */
class DataOwnConnectionScratchTest {
    private fun field(target: Any, name: String): Any {
        val f = generateSequence<Class<*>>(target.javaClass) { it.superclass }.firstNotNullOf { c -> c.declaredFields.firstOrNull { it.name == name } }
        f.isAccessible = true
        return f.get(target)
    }

    @Test
    fun dataLoadsWhileSharedConnectionIsBusy() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("DataOwnConnectionScratchTest skipped: no AVF_SCRATCH_URL")
        val setup = ScratchDb.connect()!!
        setup.autoCommit = true
        runCatching { setup.createStatement().use { it.execute("drop table DO_T") } }
        setup.createStatement().use {
            it.execute("create table DO_T (ID integer not null primary key, NAME varchar(20))")
            it.execute("insert into DO_T values (1, 'one')")
            it.execute("insert into DO_T values (2, 'two')")
        }
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        val entry = DbEntry("scratch", path = path, charset = "WIN1251")
        val db = Db(ConnectionProfile(path = path, user = System.getenv("AVF_SCRATCH_USER") ?: "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
        val release = CountDownLatch(1)
        val held = CountDownLatch(1)
        try {
            // общее соединение пула (размер 1) занято «долгой операцией»
            val holder = Thread { db.pooled(false) { _, _ -> held.countDown(); release.await(30, TimeUnit.SECONDS) } }.apply { isDaemon = true; start() }
            assertTrue(held.await(10, TimeUnit.SECONDS))
            val host = EditorHost(
                entry = entry, dbProvider = { db }, objectsProvider = { null }, hint = {}, openObject = { _, _ -> }, openSql = {}, openDebugger = { _, _ -> },
                openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
            )
            var tab: TableEditorTab? = null
            SwingUtilities.invokeAndWait { tab = TableEditorTab(host, "DO_T", false) }
            @Suppress("UNCHECKED_CAST")
            val data = (field(tab!!, "sections") as List<Any>).first { it.javaClass.simpleName == "DataSection" }
            SwingUtilities.invokeAndWait { (data as avianfire.Section).ensureLoaded() }
            val grid = field(data, "grid") as DataGrid
            val end = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < end && grid.model.rowCount != 2) Thread.sleep(100)
            assertEquals(2, grid.model.rowCount, "data must load on the tab's own connection while the pool is busy")
            release.countDown()
            holder.join(10_000)
            SwingUtilities.invokeAndWait { tab.dispose() }
        } finally {
            release.countDown()
            runCatching { setup.createStatement().use { it.execute("drop table DO_T") } }
            db.close()
        }
    }

    /**
     * «Ещё порция» дочитывает строки из открытого курсора, а не перечитывает таблицу: модель и прежние строки те же, добавляются только новые;
     * в конце курсор закрывается, кнопки гаснут. Правка идёт отдельным соединением и открытый курсор не затрагивает.
     */
    @Test
    fun morePortionContinuesTheOpenCursor() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("DataOwnConnectionScratchTest skipped: no AVF_SCRATCH_URL")
        val setup = ScratchDb.connect()!!
        setup.autoCommit = true
        runCatching { setup.createStatement().use { it.execute("drop table DO_E") } }
        setup.createStatement().use {
            it.execute("create table DO_E (ID integer not null primary key, NAME varchar(20))")
            for (i in 1..5) it.execute("insert into DO_E values ($i, 'n$i')")
        }
        fun dbValue(id: Int) = setup.createStatement().use { st -> st.executeQuery("select NAME from DO_E where ID = $id").use { rs -> rs.next(); rs.getString(1) } }
        fun waitFor(what: String, check: () -> Boolean) {
            val end = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < end) { if (check()) return; Thread.sleep(100) }
            throw AssertionError("timeout: $what")
        }
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        val entry = DbEntry("scratch", path = path, charset = "WIN1251")
        val db = Db(ConnectionProfile(path = path, user = System.getenv("AVF_SCRATCH_USER") ?: "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
        val settings = avianfire.SettingsStore.current
        val oldChunk = settings.fetchChunk
        try {
            settings.fetchChunk = 2
            val host = EditorHost(
                entry = entry, dbProvider = { db }, objectsProvider = { null }, hint = {}, openObject = { _, _ -> }, openSql = {}, openDebugger = { _, _ -> },
                openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
            )
            var tab: TableEditorTab? = null
            SwingUtilities.invokeAndWait { tab = TableEditorTab(host, "DO_E", false) }
            @Suppress("UNCHECKED_CAST")
            val data = (field(tab!!, "sections") as List<Any>).first { it.javaClass.simpleName == "DataSection" }
            SwingUtilities.invokeAndWait { (data as avianfire.Section).ensureLoaded() }
            val grid = field(data, "grid") as DataGrid
            val more = field(data, "moreButton") as javax.swing.JButton
            val all = field(data, "allButton") as javax.swing.JButton
            val stop = field(data, "stopButton") as javax.swing.JButton
            val section = data as avianfire.DataSection
            waitFor("first portion") { grid.model.rowCount == 2 && more.isEnabled }
            assertTrue(stop.isEnabled, "the cursor is open")
            val model = grid.model
            val firstRow = model.rows[0]
            waitFor("editor ready") { grid.rowEditor?.ready == true }

            // правка при открытом курсоре: пишется отдельным соединением, курсор жив
            SwingUtilities.invokeAndWait { grid.table.setValueAt("edited", 0, 1) }
            SwingUtilities.invokeAndWait { grid.rowEditor!!.save() }
            waitFor("saved while cursor is open") { dbValue(1) == "edited" }
            assertTrue(!section.hasPending)
            assertTrue(more.isEnabled && stop.isEnabled, "the cursor must survive the save")

            // «Ещё порция»: та же модель, прежние строки на месте, добавлены следующие
            SwingUtilities.invokeAndWait { more.doClick() }
            waitFor("second portion") { grid.model.rowCount == 4 }
            assertTrue(grid.model === model && model.rows[0] === firstRow, "the data must not be re-read")
            waitFor("buttons after portion") { more.isEnabled }
            SwingUtilities.invokeAndWait { more.doClick() }
            waitFor("last portion") { grid.model.rowCount == 5 }
            waitFor("cursor closed at the end") { !more.isEnabled && !all.isEnabled && !stop.isEnabled }
            assertEquals(listOf(1, 2, 3, 4, 5), model.rows.map { it[0] })
            SwingUtilities.invokeAndWait { tab.dispose() }
        } finally {
            settings.fetchChunk = oldChunk
            runCatching { setup.createStatement().use { it.execute("drop table DO_E") } }
            db.close()
        }
    }

    /** «Остановить чтение» закрывает курсор: прочитанное остаётся, кнопки гаснут, а повторное чтение (Обновить) начинается заново. */
    @Test
    fun stopClosesTheCursorAndReloadStartsAgain() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("DataOwnConnectionScratchTest skipped: no AVF_SCRATCH_URL")
        val setup = ScratchDb.connect()!!
        setup.autoCommit = true
        runCatching { setup.createStatement().use { it.execute("drop table DO_S") } }
        setup.createStatement().use {
            it.execute("create table DO_S (ID integer not null primary key)")
            for (i in 1..5) it.execute("insert into DO_S values ($i)")
        }
        fun waitFor(what: String, check: () -> Boolean) {
            val end = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < end) { if (check()) return; Thread.sleep(100) }
            throw AssertionError("timeout: $what")
        }
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        val entry = DbEntry("scratch", path = path, charset = "WIN1251")
        val db = Db(ConnectionProfile(path = path, user = System.getenv("AVF_SCRATCH_USER") ?: "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
        val settings = avianfire.SettingsStore.current
        val oldChunk = settings.fetchChunk
        try {
            settings.fetchChunk = 2
            val host = EditorHost(
                entry = entry, dbProvider = { db }, objectsProvider = { null }, hint = {}, openObject = { _, _ -> }, openSql = {}, openDebugger = { _, _ -> },
                openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
            )
            var tab: TableEditorTab? = null
            SwingUtilities.invokeAndWait { tab = TableEditorTab(host, "DO_S", false) }
            @Suppress("UNCHECKED_CAST")
            val data = (field(tab!!, "sections") as List<Any>).first { it.javaClass.simpleName == "DataSection" }
            SwingUtilities.invokeAndWait { (data as avianfire.Section).ensureLoaded() }
            val grid = field(data, "grid") as DataGrid
            val more = field(data, "moreButton") as javax.swing.JButton
            val stop = field(data, "stopButton") as javax.swing.JButton
            waitFor("first portion") { grid.model.rowCount == 2 && more.isEnabled }
            SwingUtilities.invokeAndWait { stop.doClick() }
            waitFor("buttons off") { !more.isEnabled && !stop.isEnabled }
            assertEquals(2, grid.model.rowCount, "what was read stays")
            SwingUtilities.invokeAndWait { (data as avianfire.Section).reload() }
            waitFor("read again") { grid.model.rowCount == 2 && more.isEnabled && stop.isEnabled }
            SwingUtilities.invokeAndWait { tab.dispose() }
        } finally {
            settings.fetchChunk = oldChunk
            runCatching { setup.createStatement().use { it.execute("drop table DO_S") } }
            db.close()
        }
    }

    /** Таблица без первичного ключа (строки находятся по RDB$DB_KEY): после локальной сортировки правка и удаление попадают в ту же строку, что на экране. */
    @Test
    fun keylessTableEditsRightRowAfterLocalSort() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("DataOwnConnectionScratchTest skipped: no AVF_SCRATCH_URL")
        val setup = ScratchDb.connect()!!
        setup.autoCommit = true
        runCatching { setup.createStatement().use { it.execute("drop table DO_NK") } }
        setup.createStatement().use {
            it.execute("create table DO_NK (A integer, B varchar(20))")
            for ((a, b) in listOf(1 to "a", 2 to "b", 3 to "c")) it.execute("insert into DO_NK values ($a, '$b')")
        }
        fun dbValue(a: Int) = setup.createStatement().use { st -> st.executeQuery("select B from DO_NK where A = $a").use { rs -> if (rs.next()) rs.getString(1) else null } }
        fun waitFor(what: String, check: () -> Boolean) {
            val end = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < end) { if (check()) return; Thread.sleep(100) }
            throw AssertionError("timeout: $what")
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
            SwingUtilities.invokeAndWait { tab = TableEditorTab(host, "DO_NK", false) }
            @Suppress("UNCHECKED_CAST")
            val data = (field(tab!!, "sections") as List<Any>).first { it.javaClass.simpleName == "DataSection" }
            SwingUtilities.invokeAndWait { (data as avianfire.Section).ensureLoaded() }
            val grid = field(data, "grid") as DataGrid
            waitFor("rows loaded") { grid.model.rowCount == 3 }
            waitFor("editor ready") { grid.rowEditor?.ready == true }
            assertEquals(listOf("A", "B"), grid.model.columns.map { it.label }, "RDB\$DB_KEY must not be shown")
            SwingUtilities.invokeAndWait { grid.table.rowSorter.sortKeys = listOf(javax.swing.RowSorter.SortKey(0, javax.swing.SortOrder.DESCENDING)) }
            SwingUtilities.invokeAndWait { assertEquals(3, grid.table.getValueAt(0, 0)) }
            SwingUtilities.invokeAndWait { grid.table.setValueAt("c!", 0, 1) }
            SwingUtilities.invokeAndWait { grid.rowEditor!!.save() }
            waitFor("edited by db key") { dbValue(3) == "c!" }
            assertEquals("a", dbValue(1)); assertEquals("b", dbValue(2))
            // удаление строки, видимой первой после сортировки (A = 3)
            SwingUtilities.invokeAndWait { grid.rowEditor!!.deleteRow(grid.table.convertRowIndexToModel(0)) }
            waitFor("deleted by db key") { dbValue(3) == null }
            assertEquals("a", dbValue(1)); assertEquals("b", dbValue(2))
            SwingUtilities.invokeAndWait { tab.dispose() }
        } finally {
            runCatching { setup.createStatement().use { it.execute("drop table DO_NK") } }
            db.close()
        }
    }

    /** Дойдя до предела строк из настроек, «Ещё порция» и «Прочитать все» гаснут: перечитывать то же самое незачем. */
    @Test
    fun moreButtonsAreDisabledAtTheRowLimit() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("DataOwnConnectionScratchTest skipped: no AVF_SCRATCH_URL")
        val setup = ScratchDb.connect()!!
        setup.autoCommit = true
        runCatching { setup.createStatement().use { it.execute("drop table DO_L") } }
        setup.createStatement().use {
            it.execute("create table DO_L (ID integer not null primary key)")
            for (i in 1..5) it.execute("insert into DO_L values ($i)")
        }
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        val entry = DbEntry("scratch", path = path, charset = "WIN1251")
        val db = Db(ConnectionProfile(path = path, user = System.getenv("AVF_SCRATCH_USER") ?: "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
        val settings = avianfire.SettingsStore.current
        val oldMax = settings.maxResultRows
        val oldChunk = settings.fetchChunk
        try {
            settings.fetchChunk = 2; settings.maxResultRows = 4
            val host = EditorHost(
                entry = entry, dbProvider = { db }, objectsProvider = { null }, hint = {}, openObject = { _, _ -> }, openSql = {}, openDebugger = { _, _ -> },
                openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
            )
            var tab: TableEditorTab? = null
            SwingUtilities.invokeAndWait { tab = TableEditorTab(host, "DO_L", false) }
            @Suppress("UNCHECKED_CAST")
            val data = (field(tab!!, "sections") as List<Any>).first { it.javaClass.simpleName == "DataSection" }
            SwingUtilities.invokeAndWait { (data as avianfire.Section).ensureLoaded() }
            val grid = field(data, "grid") as DataGrid
            val more = field(data, "moreButton") as javax.swing.JButton
            val all = field(data, "allButton") as javax.swing.JButton
            fun waitFor(what: String, check: () -> Boolean) {
                val end = System.currentTimeMillis() + 15_000
                while (System.currentTimeMillis() < end) { if (check()) return; Thread.sleep(100) }
                throw AssertionError("timeout: $what")
            }
            waitFor("first portion") { grid.model.rowCount == 2 }
            waitFor("buttons on") { more.isEnabled && all.isEnabled }
            SwingUtilities.invokeAndWait { all.doClick() } // до предела 4, строк в таблице 5
            waitFor("limit reached") { grid.model.rowCount == 4 }
            Thread.sleep(300)
            assertTrue(!more.isEnabled && !all.isEnabled, "buttons must be disabled at the limit")
            SwingUtilities.invokeAndWait { tab.dispose() }
        } finally {
            settings.maxResultRows = oldMax; settings.fetchChunk = oldChunk
            runCatching { setup.createStatement().use { it.execute("drop table DO_L") } }
            db.close()
        }
    }
}
