package avianfire.debug

import avianfire.Metadata
import java.sql.Connection
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Отладка триггера таблицы: NEW и OLD как переменные, флаги события, итоговая строка NEW у BEFORE-триггера, запросы с `new.поле`. */
class TriggerDebugScratchTest {
    private class Collector : DebugListener {
        val events = LinkedBlockingQueue<Any>()
        override fun paused(info: PauseInfo) { events.put(info) }
        override fun row(columns: List<String>, values: List<Any?>) {}
        override fun finished(result: DebugResult) { events.put(result) }
        override fun log(message: String) {}
        fun next(): Any = assertNotNull(events.poll(20, TimeUnit.SECONDS), "no event from the debug session")
        fun pause(): PauseInfo = next() as PauseInfo
        fun result(): DebugResult = next() as DebugResult
    }

    private fun exec(c: Connection, sql: String) = c.createStatement().use { it.execute(sql) }

    private fun setup(c: Connection) {
        for (t in listOf("TG_LOG", "TG_T")) runCatching { exec(c, "drop table $t") }
        exec(c, "create table TG_T (ID integer, CODE varchar(10), QTY integer, PRICE numeric(9,2), TOTAL numeric(12,2), NOTE varchar(20), ST integer default 5)")
        exec(c, "create table TG_LOG (A varchar(10), B varchar(10), N integer)")
        exec(c, """create trigger TG_T_BI for TG_T active before insert or update position 0 as
            declare variable n integer;
            begin
              if (inserting) then new.note = 'ins'; else new.note = 'upd';
              if (:new.qty < 0) then new.qty = 0;
              new.total = new.qty * new.price;
              if (new.code is null) then new.code = 'AUTO';
              select count(*) from TG_T where code = new.code into :n;
              if (n > 0) then new.note = new.note || '+dup';
            end""")
        exec(c, """create trigger TG_T_AU for TG_T active after update position 0 as
            begin
              insert into TG_LOG (A, B, N) values (old.code, new.code, old.qty);
            end""")
        c.commit()
    }

    private fun values(def: ProcDef, event: String, old: Map<String, String?>, new: Map<String, String?>): List<String?> = def.inputs.map { p ->
        when {
            p.name == "INSERTING" -> (event == "INSERT").toString()
            p.name == "UPDATING" -> (event == "UPDATE").toString()
            p.name == "DELETING" -> (event == "DELETE").toString()
            p.name.startsWith("NEW.") -> new[p.name.removePrefix("NEW.")]
            else -> old[p.name.removePrefix("OLD.")]
        }
    }

    private fun session(c: Connection, def: ProcDef, args: List<Any?>, l: DebugListener, stopAtStart: Boolean): DebugSession {
        val m = Metadata(c)
        return DebugSession(c, def, { null }, TypeResolver(m)::resolve, args, l, java.util.concurrent.ConcurrentHashMap.newKeySet(), stopAtStart)
    }

    @Test
    fun beforeTriggerReturnsTheFinalNewRow() {
        val c = ScratchDb.connect() ?: return println("TriggerDebugScratchTest skipped: no AVF_SCRATCH_URL")
        c.use {
            setup(it)
            try {
                val m = Metadata(it)
                val def = ProcDef.fromTrigger(m.trigger("TG_T_BI")!!, m.columns("TG_T"))
                // у BEFORE-триггера результат это итоговые поля NEW
                assertEquals(listOf("NEW.ID", "NEW.CODE", "NEW.QTY", "NEW.PRICE", "NEW.TOTAL", "NEW.NOTE", "NEW.ST"), def.resultColumns)
                // вставка: код пустой, количество и цена заданы; ST пришло умолчанием сервера
                val defaults = avianfire.TriggerRunDialog.serverDefaults(it, "TG_T")
                assertEquals("5", defaults["ST"])
                val l = Collector()
                val args = values(def, "INSERT", emptyMap(), mapOf("QTY" to "3", "PRICE" to "2.50", "ST" to defaults["ST"]))
                session(it, def, args, l, stopAtStart = false).start()
                val done = l.result()
                assertEquals(null, done.error)
                val out = done.outputs!!
                assertEquals("7.50", out["NEW.TOTAL"].toString())
                assertEquals("ins", out["NEW.NOTE"])
                assertEquals("AUTO", out["NEW.CODE"])
                assertEquals("5", out["NEW.ST"].toString())
                it.rollback()

                // изменение: в таблице уже есть строка с таким кодом, поэтому запрос с new.code находит её; отрицательное количество обнуляется
                exec(it, "insert into TG_T (ID, CODE, QTY, PRICE) values (1, 'X', 1, 1)")
                val l2 = Collector()
                val old = mapOf("ID" to "1", "CODE" to "X", "QTY" to "1", "PRICE" to "1")
                session(it, def, values(def, "UPDATE", old, mapOf("ID" to "1", "CODE" to "X", "QTY" to "-5", "PRICE" to "4")), l2, stopAtStart = false).start()
                val out2 = l2.result().outputs!!
                assertEquals("0", out2["NEW.QTY"].toString())
                assertEquals("0.00", out2["NEW.TOTAL"].toString())
                assertEquals("upd+dup", out2["NEW.NOTE"])
            } finally {
                it.rollback()
                for (t in listOf("TG_LOG", "TG_T")) runCatching { exec(it, "drop table $t") }
                it.commit()
            }
        }
    }

    @Test
    fun stepsShowNewAndOldAndAfterTriggerRunsItsStatements() {
        val c = ScratchDb.connect() ?: return println("TriggerDebugScratchTest skipped: no AVF_SCRATCH_URL")
        c.use {
            setup(it)
            try {
                val m = Metadata(it)
                val bi = ProcDef.fromTrigger(m.trigger("TG_T_BI")!!, m.columns("TG_T"))
                val l = Collector()
                val args = values(bi, "INSERT", emptyMap(), mapOf("QTY" to "2", "PRICE" to "3"))
                val s = session(it, bi, args, l, stopAtStart = true)
                s.start()
                val start = l.pause()
                val vars = start.frames[0].vars.associate { v -> v.name to v.value?.toString() }
                assertEquals("true", vars["INSERTING"])
                assertEquals("2", vars["NEW.QTY"])
                assertEquals(null, vars["OLD.QTY"]) // у вставки OLD нет
                // значение NEW можно поправить на остановке: триггер продолжит с ним
                val set = LinkedBlockingQueue<Result<Unit>>()
                s.setVariable(0, "NEW.QTY", "10") { r -> set.put(r) }
                assertTrue(set.poll(10, TimeUnit.SECONDS)!!.isSuccess)
                s.resume(StepMode.CONTINUE)
                assertEquals("30.00", l.result().outputs!!["NEW.TOTAL"].toString())
                it.rollback()

                // AFTER-триггер: результата нет, но его INSERT в журнал выполнен в транзакции отладки (видим OLD и NEW)
                val au = ProcDef.fromTrigger(m.trigger("TG_T_AU")!!, m.columns("TG_T"))
                assertEquals(emptyList(), au.resultColumns)
                val l2 = Collector()
                val old = mapOf("CODE" to "OLD", "QTY" to "7")
                session(it, au, values(au, "UPDATE", old, mapOf("CODE" to "NEW", "QTY" to "8")), l2, stopAtStart = false).start()
                assertEquals(null, l2.result().error)
                it.createStatement().use { st -> st.executeQuery("select A, B, N from TG_LOG").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(listOf("OLD", "NEW", "7"), listOf(rs.getString(1), rs.getString(2), rs.getString(3)))
                } }
            } finally {
                it.rollback()
                for (t in listOf("TG_LOG", "TG_T")) runCatching { exec(it, "drop table $t") }
                it.commit()
            }
        }
    }

    /** Вкладка отладки триггера: загрузка, запуск с заданными значениями, остановка на первом операторе, итоговая строка NEW в результате. */
    @Test
    fun debugTabRunsATrigger() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("TriggerDebugScratchTest skipped: no AVF_SCRATCH_URL")
        val setup = ScratchDb.connect()!!
        setup(setup)
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        val db = avianfire.Db(avianfire.ConnectionProfile(path = path, user = System.getenv("AVF_SCRATCH_USER") ?: "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
        try {
            val host = avianfire.EditorHost(
                entry = avianfire.DbEntry("scratch", path = path, charset = "WIN1251"), dbProvider = { db }, objectsProvider = { null }, hint = {}, openObject = { _, _ -> }, openSql = {},
                openDebugger = { _, _ -> }, openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
            )
            var tab: avianfire.DebugTab? = null
            javax.swing.SwingUtilities.invokeAndWait { tab = avianfire.DebugTab(host, "TG_T_BI", avianfire.Kind.TRIGGERS) }
            val t = tab!!
            fun waitFor(what: String, condition: () -> Boolean) {
                val end = System.currentTimeMillis() + 20_000
                while (System.currentTimeMillis() < end) {
                    var ok = false
                    javax.swing.SwingUtilities.invokeAndWait { ok = condition() }
                    if (ok) return
                    Thread.sleep(50)
                }
                var state = ""
                javax.swing.SwingUtilities.invokeAndWait { state = t.stateName + " log=" + t.logText }
                throw AssertionError("timeout waiting for $what; state=$state")
            }
            waitFor("idle") { t.stateName == "IDLE" }
            var columns = emptyList<String>()
            // триггеры на события базы не отлаживаются: понятное сообщение, запуск недоступен
            runCatching { exec(setup, "drop trigger TG_CONN") }
            exec(setup, "create trigger TG_CONN on connect as begin end")
            setup.commit()
            var db2: avianfire.DebugTab? = null
            javax.swing.SwingUtilities.invokeAndWait { db2 = avianfire.DebugTab(host, "TG_CONN", avianfire.Kind.TRIGGERS) }
            waitFor("unsupported message") { db2!!.logText.contains(avianfire.t("debug.cannot.trigger")) }
            javax.swing.SwingUtilities.invokeAndWait { db2!!.dispose() }
            runCatching { exec(setup, "drop trigger TG_CONN") }
            setup.commit()

            javax.swing.SwingUtilities.invokeAndWait { columns = t.resultColumnNames }
            assertTrue("NEW.TOTAL" in columns && "NEW.NOTE" in columns, columns.toString())
            val news = mapOf("QTY" to "3", "PRICE" to "2.50", "ST" to "5")
            javax.swing.SwingUtilities.invokeAndWait { t.presetTriggerRunForTest(avianfire.TriggerRun("INSERT", emptyMap(), news)); t.onDebug(avianfire.DebugCommand.INTO) }
            waitFor("first pause") { t.stateName == "PAUSED" }
            var qty: String? = null
            var inserting: String? = null
            javax.swing.SwingUtilities.invokeAndWait { qty = t.variable("NEW.QTY"); inserting = t.variable("INSERTING") }
            assertEquals("3", qty)
            assertEquals("true", inserting)
            javax.swing.SwingUtilities.invokeAndWait { t.onRun() } // до конца
            waitFor("finished") { t.stateName == "IDLE" && t.resultRowCount == 1 }
            var total: String? = null
            var note: String? = null
            javax.swing.SwingUtilities.invokeAndWait {
                val cols = t.resultColumnNames
                total = t.resultCell(0, cols.indexOf("NEW.TOTAL")); note = t.resultCell(0, cols.indexOf("NEW.NOTE"))
            }
            assertEquals("7.50", total)
            assertEquals("ins", note)
            javax.swing.SwingUtilities.invokeAndWait { t.dispose() }
        } finally {
            for (tb in listOf("TG_LOG", "TG_T")) runCatching { exec(setup, "drop table $tb") }
            setup.commit(); setup.close(); db.close()
        }
    }
}
