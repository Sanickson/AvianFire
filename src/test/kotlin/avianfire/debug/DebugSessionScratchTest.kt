package avianfire.debug

import avianfire.Metadata
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Шаги, точки останова и вычисление выражений на процедурах из `debug/interpreter-scratch.sql` (см. [ScratchDb]). */
class DebugSessionScratchTest {
    private class Collector : DebugListener {
        val events = LinkedBlockingQueue<Any>()
        val rows = ArrayList<List<Any?>>()
        override fun paused(info: PauseInfo) { events.put(info) }
        override fun row(columns: List<String>, values: List<Any?>) { rows += values }
        override fun finished(result: DebugResult) { events.put(result) }
        override fun log(message: String) {}
        fun next(): Any = assertNotNull(events.poll(20, TimeUnit.SECONDS), "no event from the debug session")
        fun pause(): PauseInfo = next() as PauseInfo
        fun result(): DebugResult = next() as DebugResult
    }

    private fun session(c: java.sql.Connection, name: String, args: List<Any?>, listener: DebugListener, breakpoints: MutableSet<Pair<String, Int>> = java.util.concurrent.ConcurrentHashMap.newKeySet(), knownNames: Boolean = false): DebugSession {
        val m = Metadata(c)
        val types = TypeResolver(m)
        val cache = HashMap<String, ProcDef?>()
        val loader = { n: String -> cache.getOrPut(n) { m.procedure(n)?.let { ProcDef.from(it) } } }
        return DebugSession(c, loader(name)!!, loader, types::resolve, args, listener, breakpoints, functions = { n -> m.function(n)?.let { r -> ProcDef.from(r) } },
            knownProcedures = if (knownNames) setOf("P_ROWS", "P_ROWS_INS") else null, knownFunctions = if (knownNames) setOf("F_SQ", "F_TAG") else null)
    }

    /** Пропуск оператора: вызов не выполняется (в процедуру не входим, `R1` остаётся пустым), остановка на следующем операторе. */
    @Test
    fun skipStatementDoesNotExecuteIt() {
        val c = ScratchDb.connect() ?: return println("DebugSessionScratchTest skipped: no AVF_SCRATCH_URL")
        c.use {
            val l = Collector()
            val s = session(it, "P_CALL", listOf(3), l)
            s.start()
            val start = l.pause()
            val firstLine = start.frames[0].line
            s.skip()
            val next = l.pause()
            assertEquals(listOf("P_CALL"), next.frames.map { f -> f.procName })
            assertEquals(PauseReason.STEP, next.reason)
            assertTrue(next.frames[0].line > firstLine)
            assertEquals(null, next.frames[0].vars.first { v -> v.name == "R1" }.value)
            s.resume(StepMode.CONTINUE)
            l.result()
        }
    }

    @Test
    fun stepIntoOutOverAndContinue() {
        val c = ScratchDb.connect() ?: return println("DebugSessionScratchTest skipped: no AVF_SCRATCH_URL")
        c.use {
            val l = Collector()
            val s = session(it, "P_CALL", listOf(3), l)
            s.start()
            val start = l.pause()
            assertEquals(PauseReason.START, start.reason)
            assertEquals(listOf("P_CALL"), start.frames.map { f -> f.procName })
            val firstCallLine = start.frames[0].line

            s.resume(StepMode.INTO)
            val inner = l.pause()
            assertEquals(listOf("P_INNER", "P_CALL"), inner.frames.map { f -> f.procName })
            assertEquals(firstCallLine, inner.frames[1].line)
            assertEquals("3", inner.frames[0].vars.first { v -> v.name == "A" }.value.toString())

            s.resume(StepMode.OUT)
            val back = l.pause()
            assertEquals(listOf("P_CALL"), back.frames.map { f -> f.procName })
            assertTrue(back.frames[0].line > firstCallLine)

            s.resume(StepMode.OVER)
            val over = l.pause()
            assertEquals(listOf("P_CALL"), over.frames.map { f -> f.procName })
            assertTrue(over.frames[0].line > back.frames[0].line)
            // выходной параметр r1 уже получил значение первого вызова и выделен как изменённый
            val r1 = over.frames[0].vars.first { v -> v.name == "R1" }
            assertEquals("15", r1.value.toString())

            s.resume(StepMode.CONTINUE)
            val done = l.result()
            assertEquals(null, done.error)
            assertEquals(listOf("21", "6", "r=6"), done.outputs!!.values.map { v -> v?.toString() })
            it.rollback()
        }
    }

    @Test
    fun breakpointStopsInsideLoopAndEvaluateWorks() {
        val c = ScratchDb.connect() ?: return println("DebugSessionScratchTest skipped: no AVF_SCRATCH_URL")
        c.use {
            val l = Collector()
            val m = Metadata(it)
            val def = ProcDef.from(m.procedure("P_LOOP")!!)
            // точка останова на операторе `s = s + i * 2`
            val line = statementLines(def).first { n -> def.source.lines()[n - 1].contains("s = s + i") }
            // без остановки на первом операторе
            val breakpoints = java.util.concurrent.ConcurrentHashMap.newKeySet<Pair<String, Int>>().also { b -> b += "P_LOOP" to line }
            val noStart = DebugSession(it, def, { null }, TypeResolver(m)::resolve, listOf(4), l, breakpoints, stopAtStart = false)
            noStart.start()
            val hit1 = l.pause()
            assertEquals(PauseReason.BREAKPOINT, hit1.reason)
            assertEquals(line, hit1.frames[0].line)
            var value: Result<QueryResult>? = null
            noStart.query("i * 10 + s", 0) { r -> value = r }
            noStart.resume(StepMode.CONTINUE)
            val hit2 = l.pause()
            assertEquals("2", hit2.frames[0].vars.first { v -> v.name == "I" }.value.toString())
            assertEquals("10", value!!.getOrThrow().rows[0][0].toString())
            // результат кадра: колонки выходных параметров и строки, уже выданные на SUSPEND (на втором заходе их ещё нет)
            assertEquals(listOf("I", "S"), hit2.frames[0].resultColumns)
            assertEquals(0, hit2.frames[0].resultRows.size)
            noStart.resume(StepMode.CONTINUE)
            val hit3 = l.pause()
            assertEquals(listOf("2", "6"), hit3.frames[0].resultRows.single().map { v -> v.toString() })
            noStart.stop()
            val stopped = l.result()
            assertTrue(stopped.stopped)
            it.rollback()
        }
    }

    @Test
    fun stopsOnUncaughtErrorButNotOnHandledOne() {
        val c = ScratchDb.connect() ?: return println("DebugSessionScratchTest skipped: no AVF_SCRATCH_URL")
        c.use {
            val m = Metadata(it)
            val types = TypeResolver(m)
            val cache = HashMap<String, ProcDef?>()
            val loader = { n: String -> cache.getOrPut(n) { m.procedure(n)?.let { p -> ProcDef.from(p) } } }

            // ошибка, которую ловит WHEN ANY: остановки нет
            val handled = Collector()
            val s1 = DebugSession(it, loader("P_ERR")!!, loader, types::resolve, listOf(1), handled, stopAtStart = false)
            s1.start()
            val done1 = handled.result()
            assertEquals(null, done1.error)

            // необработанная ошибка во вложенной процедуре: остановка на строке исключения, стек из двух кадров
            val l = Collector()
            val s2 = DebugSession(it, loader("P_FAIL_OUTER")!!, loader, types::resolve, emptyList(), l, stopAtStart = false)
            s2.start()
            val pause = l.pause()
            assertEquals(PauseReason.ERROR, pause.reason)
            assertEquals(listOf("P_FAIL", "P_FAIL_OUTER"), pause.frames.map { f -> f.procName })
            assertTrue(pause.error!!.contains("boom"), pause.error)
            assertEquals("1", pause.frames[0].vars.first { v -> v.name == "R" }.value.toString())
            s2.resume(StepMode.CONTINUE)
            val done2 = l.result()
            assertNotNull(done2.error)
            it.rollback()

            // пропуск ошибки: оператор считается выполненным, остановка на следующем, дальше без ошибки
            val l3 = Collector()
            val s3 = DebugSession(it, loader("P_FAIL_OUTER")!!, loader, types::resolve, emptyList(), l3, stopAtStart = false)
            s3.start()
            val failed = l3.pause()
            assertEquals(PauseReason.ERROR, failed.reason)
            val failedLine = failed.frames[0].line
            s3.skip()
            val after = l3.pause()
            assertEquals(PauseReason.STEP, after.reason)
            assertEquals(listOf("P_FAIL", "P_FAIL_OUTER"), after.frames.map { f -> f.procName })
            assertTrue(after.frames[0].line > failedLine)
            s3.resume(StepMode.CONTINUE)
            assertEquals(null, l3.result().error)
            it.rollback()
        }
    }

    @Test
    fun stepIntoProcedureUsedInForSelect() {
        val c = ScratchDb.connect() ?: return println("DebugSessionScratchTest skipped: no AVF_SCRATCH_URL")
        c.use {
            val l = Collector()
            val s = session(it, "P_USE_GEN", listOf(10), l)
            s.start()
            l.pause() // total = 0
            s.resume(StepMode.OVER); l.pause() // cnt = 0
            s.resume(StepMode.OVER)
            val atFor = l.pause()
            assertEquals(listOf("P_USE_GEN"), atFor.frames.map { f -> f.procName })

            // шаг внутрь на строке FOR входит в P_GEN
            s.resume(StepMode.INTO)
            val inside = l.pause()
            assertEquals(listOf("P_GEN", "P_USE_GEN"), inside.frames.map { f -> f.procName })

            // шаг из процедуры возвращает в тело цикла с первой строкой
            s.resume(StepMode.OUT)
            val body = l.pause()
            assertEquals(listOf("P_USE_GEN"), body.frames.map { f -> f.procName })
            assertEquals("1", body.frames[0].vars.first { v -> v.name == "A" }.value.toString())
            assertEquals("1", body.frames[0].vars.first { v -> v.name == "B" }.value.toString())

            s.resume(StepMode.CONTINUE)
            val done = l.result()
            assertEquals(null, done.error)
            assertEquals(listOf("21", "3"), done.outputs!!.values.map { v -> v?.toString() })
            it.rollback()
        }
    }

    @Test
    fun stepIntoProcedureInSingletonSelect() {
        val c = ScratchDb.connect() ?: return println("DebugSessionScratchTest skipped: no AVF_SCRATCH_URL")
        c.use {
            val l = Collector()
            val s = session(it, "P_SEL_ONE", listOf(2), l)
            s.start()
            l.pause() // x = -1
            s.resume(StepMode.OVER); l.pause() // begin
            s.resume(StepMode.OVER)
            val atSelect = l.pause()
            assertEquals(listOf("P_SEL_ONE"), atSelect.frames.map { f -> f.procName })
            // шаг внутрь на `select … into … from процедура(…)` входит в процедуру
            s.resume(StepMode.INTO)
            val inside = l.pause()
            assertEquals(listOf("P_LOOP", "P_SEL_ONE"), inside.frames.map { f -> f.procName })
            s.resume(StepMode.CONTINUE)
            val done = l.result()
            assertEquals(null, done.error)
            // первая и единственная строка (i = 2, s = 2*1 + 2*2 = 6) попала в переменные
            assertEquals(listOf("2", "6", "1"), done.outputs!!.values.map { v -> v?.toString() })
            it.rollback()
        }
    }

    /** EXECUTE BLOCK из редактора запросов отлаживается как процедура и даёт то же, что сервер. */
    @Test
    fun executeBlockRunsLikeOnServer() {
        val c = ScratchDb.connect() ?: return println("DebugSessionScratchTest skipped: no AVF_SCRATCH_URL")
        c.use {
            val text = "execute block (a integer = ?) returns (r integer, s integer, t varchar(30)) as\n  declare variable x integer;\nbegin\n" +
                "  select i, s from p_loop(:a) into :r, :s;\n  execute procedure p_inner(:a, 3) returning_values :x, :t;\n  r = r + x;\n  suspend;\nend"
            val block = ExecuteBlockParser.parse(text)!!
            val m = Metadata(it)
            val types = TypeResolver(m)
            val cache = HashMap<String, ProcDef?>()
            val loader = { n: String -> cache.getOrPut(n) { m.procedure(n)?.let { r -> ProcDef.from(r) } } }
            val def = ProcDef("EXECUTE BLOCK", block.inputs.map { p -> ProcParam(p.name, p.type, null) }, block.outputs.map { p -> ProcParam(p.name, p.type, null) }, PsqlParser.parse(block.body), block.display)
            val l = Collector()
            val s = DebugSession(it, def, loader, types::resolve, listOf(2), l, java.util.concurrent.ConcurrentHashMap.newKeySet())
            s.start()
            val atSelect = l.pause() // первый оператор: SELECT … INTO … FROM p_loop(:a)
            assertEquals(listOf("EXECUTE BLOCK"), atSelect.frames.map { f -> f.procName })
            // шаг внутрь входит в процедуру из SELECT … INTO внутри блока
            s.resume(StepMode.INTO)
            assertEquals(listOf("P_LOOP", "EXECUTE BLOCK"), l.pause().frames.map { f -> f.procName })
            s.resume(StepMode.CONTINUE)
            val done = l.result()
            assertEquals(null, done.error)
            val real = it.prepareStatement(text).use { ps -> ps.setInt(1, 2); ps.executeQuery().use { rs -> rs.next(); List(3) { i -> rs.getObject(i + 1)?.toString() } } }
            assertEquals(real, done.outputs!!.values.map { v -> v?.toString() })
            it.rollback()
        }
    }

    private fun ask(s: DebugSession, sql: String, frame: Int = 0): Result<QueryResult> {
        val q = LinkedBlockingQueue<Result<QueryResult>>()
        s.query(sql, frame) { q.put(it) }
        return assertNotNull(q.poll(20, TimeUnit.SECONDS), "no answer to the query")
    }

    @Test
    fun queryInDebugTransactionSeesTemporaryTablesAndVariables() {
        val c = ScratchDb.connect() ?: return println("DebugSessionScratchTest skipped: no AVF_SCRATCH_URL")
        c.use {
            val l = Collector()
            val s = session(it, "P_TMP", listOf(5), l)
            s.start()
            l.pause() // первая вставка
            s.resume(StepMode.OVER); l.pause() // вторая вставка
            s.resume(StepMode.OVER); l.pause() // r = n: обе вставки уже сделаны

            // временная таблица видна только в этой транзакции
            val rows = ask(s, "select x from g_tmp order by x").getOrThrow()
            assertEquals(listOf("5", "6"), rows.rows.map { r -> r[0].toString() })
            // переменная кадра подставляется как :имя и как голое имя в выражении
            assertEquals("10", ask(s, "select :n * 2 from rdb\$database").getOrThrow().rows[0][0].toString())
            assertEquals("6", ask(s, "n + 1").getOrThrow().rows[0][0].toString())
            // изменение данных остаётся в транзакции отладки и видно следующим запросам
            assertEquals("2", ask(s, "update g_tmp set x = x + 100").getOrThrow().message)
            assertEquals("2", ask(s, "select count(*) from g_tmp where x > 100").getOrThrow().rows[0][0].toString())
            assertTrue(ask(s, "select * from no_such_table").isFailure)

            s.resume(StepMode.CONTINUE)
            assertEquals(null, l.result().error)
            it.rollback()
        }
    }

    private fun change(s: DebugSession, name: String, text: String?, frame: Int = 0): Result<Unit> {
        val q = LinkedBlockingQueue<Result<Unit>>()
        s.setVariable(frame, name, text) { q.put(it) }
        return assertNotNull(q.poll(20, TimeUnit.SECONDS), "no answer to the variable change")
    }

    @Test
    fun variableCanBeChangedWhilePaused() {
        val c = ScratchDb.connect() ?: return println("DebugSessionScratchTest skipped: no AVF_SCRATCH_URL")
        c.use {
            val l = Collector()
            val m = Metadata(it)
            val def = ProcDef.from(m.procedure("P_LOOP")!!)
            val line = statementLines(def).first { n -> def.source.lines()[n - 1].contains("s = s + i") }
            val breakpoints = java.util.concurrent.ConcurrentHashMap.newKeySet<Pair<String, Int>>().also { b -> b += "P_LOOP" to line }
            val s = DebugSession(it, def, { null }, TypeResolver(m)::resolve, listOf(4), l, breakpoints, stopAtStart = false)
            s.start()
            l.pause() // i = 1, s = 0, ещё до s = s + i * 2
            assertEquals(null, change(s, "S", "100").exceptionOrNull())
            val refreshed = ask(s, "s").getOrThrow()
            assertEquals("100", refreshed.rows[0][0].toString())
            // неподходящий текст не меняет значение
            assertNotNull(change(s, "I", "abc").exceptionOrNull())
            assertEquals("1", ask(s, "i").getOrThrow().rows[0][0].toString())
            // NULL
            assertEquals(null, change(s, "I", null).exceptionOrNull())
            assertEquals(null, ask(s, "i").getOrThrow().rows[0][0])
            assertEquals(null, change(s, "I", "1").exceptionOrNull())

            // правка влияет на ход выполнения: первая выданная строка (i = 2) получает s = 100 + 2 + 4
            s.resume(StepMode.CONTINUE)
            l.pause() // i = 2
            s.resume(StepMode.CONTINUE)
            val third = l.pause() // i = 3: на SUSPEND при i = 2 уже выдана строка
            assertEquals(listOf("2", "106"), third.frames[0].resultRows.single().map { v -> v.toString() })
            s.stop()
            l.result()
            it.rollback()
        }
    }

    @Test
    fun queryOnExternalSeesUncommittedExternalChangesOfTheProcedure() {
        val c = ScratchDb.connect() ?: return println("DebugSessionScratchTest skipped: no AVF_SCRATCH_URL")
        val db = ScratchDb.db()!!
        c.use {
            val l = Collector()
            val m = Metadata(it)
            val types = TypeResolver(m)
            val cache = HashMap<String, ProcDef?>()
            val loader = { n: String -> cache.getOrPut(n) { m.procedure(n)?.let { p -> ProcDef.from(p) } } }
            val externals = db.connectionProvider()
            val s = DebugSession(it, loader("P_EXT")!!, loader, types::resolve, emptyList(), l, stopAtStart = true, connections = externals)
            s.start()
            l.pause() // перед внешней вставкой
            s.resume(StepMode.OVER)
            l.pause() // вставка во внешнюю базу уже сделана, но не зафиксирована
            val ext = "execute statement 'select count(*) from t where id = 901' on external 'localhost:/tmp/avf_scratch.fdb' as user 'SYSDBA' password 'masterkey'"
            // запрос на внешнюю базу в окне «Запрос» идёт тем же общим внешним соединением и видит вставку
            assertEquals("1", ask(s, ext).getOrThrow().rows[0][0].toString())
            // локальная транзакция её не видит
            assertEquals("0", ask(s, "select count(*) from t where id = 901").getOrThrow().rows[0][0].toString())
            s.stop()
            l.result()
            externals.rollback(); externals.close()
            it.rollback()
        }
        db.close()
    }

    @Test
    fun stepsIntoLocalProcedures() {
        val c = ScratchDb.connect() ?: return println("DebugSessionScratchTest skipped: no AVF_SCRATCH_URL")
        c.use {
            val l = Collector()
            val m = Metadata(it)
            val def = ProcDef.from(m.procedure("P_LOCAL")!!)
            // точка останова внутри локальной процедуры GEN (строка есть в списке допустимых)
            val line = statementLines(def).first { n -> def.source.lines()[n - 1].contains("v = k * k") }
            val s = session(it, "P_LOCAL", listOf(4), l, java.util.concurrent.ConcurrentHashMap.newKeySet<Pair<String, Int>>().also { b -> b += "P_LOCAL" to line })
            s.start()
            assertEquals(PauseReason.START, l.pause().reason)

            // до `execute procedure add_it(n)` два оператора (`total = 0`, `cnt = 0`), затем шаг внутрь: кадр локальной процедуры,
            // текст и имя у него родительские, подпись своя
            repeat(2) { s.resume(StepMode.INTO); assertEquals(1, l.pause().frames.size) }
            s.resume(StepMode.INTO)
            val into = l.pause()
            assertEquals(listOf("P_LOCAL", "P_LOCAL"), into.frames.map { f -> f.procName })
            assertEquals(listOf("P_LOCAL.ADD_IT", "P_LOCAL"), into.frames.map { f -> f.label })
            val vars = into.frames[0].vars.associate { v -> v.name to v.value?.toString() }
            assertEquals("4", vars["A"])
            assertEquals("10", vars["B"]) // значение параметра по умолчанию
            assertTrue(def.source.lines()[into.frames[0].line - 1].contains("s = a + b"))

            // до точки останова в GEN (она вызвана из цикла `FOR SELECT … FROM gen(…)`)
            s.resume(StepMode.CONTINUE)
            val stop = l.pause()
            assertEquals(PauseReason.BREAKPOINT, stop.reason)
            assertEquals("P_LOCAL.GEN", stop.frames[0].label)
            assertEquals("4", stop.frames[0].vars.first { v -> v.name == "LIM" }.value.toString())

            // остальное выполняется до конца: ADD_IT(4) = 14, сумма квадратов 1..4 = 30, TWICE(44) = 88, FACT(6) = 720
            s.breakpoints.clear()
            s.resume(StepMode.CONTINUE)
            val done = l.result()
            assertEquals(null, done.error)
            assertEquals(listOf("88", "4", "720", "total=88"), done.outputs!!.values.map { v -> v?.toString() })
            it.rollback()
        }
    }

    @Test
    fun stepsIntoLocalFunctionFromExpression() {
        val c = ScratchDb.connect() ?: return println("DebugSessionScratchTest skipped: no AVF_SCRATCH_URL")
        c.use {
            val l = Collector()
            val s = session(it, "P_LOCAL_FN", listOf(4), l)
            s.start()
            assertEquals(PauseReason.START, l.pause().reason)
            // `a = sq(n) + sq(2)`: шаг внутрь входит в первый вызов функции прямо из выражения
            s.resume(StepMode.INTO)
            val into = l.pause()
            assertEquals(listOf("P_LOCAL_FN.SQ", "P_LOCAL_FN"), into.frames.map { f -> f.label })
            assertEquals("4", into.frames[0].vars.first { v -> v.name == "X" }.value.toString())
            // выход из функции: оба её вызова в одном выражении, остановка на следующем операторе вызывающей
            s.resume(StepMode.OUT)
            val out = l.pause()
            assertEquals(listOf("P_LOCAL_FN"), out.frames.map { f -> f.label })
            assertTrue(out.frames[0].source.lines()[out.frames[0].line - 1].contains("b = tag(n)"))
            s.resume(StepMode.CONTINUE)
            val done = l.result()
            assertEquals(null, done.error)
            assertEquals(listOf("20", "v-16", "21", "1"), done.outputs!!.values.map { v -> v?.toString() })
            it.rollback()
        }
    }

    @Test
    fun stepsIntoStoredFunctionAndCallsItFromPause() {
        val c = ScratchDb.connect() ?: return println("DebugSessionScratchTest skipped: no AVF_SCRATCH_URL")
        c.use {
            val l = Collector()
            val s = session(it, "P_USE_FN", listOf(3), l)
            s.start()
            assertEquals(PauseReason.START, l.pause().reason)
            // `a = f_sq(n) + 1`: шаг внутрь входит в хранимую функцию прямо из выражения
            s.resume(StepMode.INTO)
            val into = l.pause()
            assertEquals(listOf("F_SQ", "P_USE_FN"), into.frames.map { f -> f.label })
            assertEquals("3", into.frames[0].vars.first { v -> v.name == "X" }.value.toString())

            // вызов функции из остановки: возвращает значение (в «Запрос» это столбец RESULT)
            val results = java.util.concurrent.LinkedBlockingQueue<Result<CallResult>>()
            s.callProcedure("F_TAG", listOf(5, "q"), 0) { r -> results.put(r) }
            val inCall = l.pause()
            assertEquals("F_TAG", inCall.frames[0].label)
            s.breakpoints.clear()
            s.resume(StepMode.CONTINUE)
            val callResult = assertNotNull(results.poll(20, TimeUnit.SECONDS)).getOrThrow()
            assertEquals(listOf("RESULT"), callResult.columns)
            assertEquals("q:25", callResult.rows.single().single().toString())
            val back = l.pause()
            assertEquals(listOf("F_SQ", "P_USE_FN"), back.frames.map { f -> f.label })

            s.resume(StepMode.CONTINUE)
            val done = l.result()
            assertEquals(null, done.error)
            // c считает сервер (запрос по столбцам): сумма квадратов 1..3
            assertEquals(listOf("10", "f:9", "14"), done.outputs!!.values.map { v -> v?.toString() })
            it.rollback()
        }
    }

    @Test
    fun stepIntoProcedureFromQueryAndRollBackIt() {
        val c = ScratchDb.connect() ?: return println("DebugSessionScratchTest skipped: no AVF_SCRATCH_URL")
        c.use {
            val l = Collector()
            val s = session(it, "P_PROBE_Q", listOf(3), l)
            s.start()
            val start = l.pause()
            val probes = start.frames[0].probes
            assertEquals(1, probes.size)
            assertEquals("P_ROWS", normalizeName(probes[0].name))
            assertEquals(":n", probes[0].args)
            assertTrue(start.frames[0].source.substring(probes[0].start, probes[0].end).lowercase().startsWith("p_rows(:n)"))

            val done = LinkedBlockingQueue<Result<CallResult>>()
            s.probe(0) { r -> done.put(r) }
            val inner = l.pause()
            assertEquals(listOf("P_ROWS", "P_PROBE_Q"), inner.frames.map { f -> f.procName })
            s.resume(StepMode.CONTINUE)
            val call = assertNotNull(done.poll(20, TimeUnit.SECONDS)).getOrThrow()
            assertEquals(3, call.rows.size)
            // после входа сессия снова стоит на том же операторе
            val back = l.pause()
            assertEquals(listOf("P_PROBE_Q"), back.frames.map { f -> f.procName })
            assertEquals(start.frames[0].line, back.frames[0].line)

            // второй запрос: процедура меняет данные, вход откатывает их
            s.resume(StepMode.OVER)
            val second = l.pause()
            assertEquals("P_ROWS_INS", normalizeName(second.frames[0].probes.single().name))
            s.probe(0) { r -> done.put(r) }
            l.pause()
            s.resume(StepMode.CONTINUE)
            assertNotNull(done.poll(20, TimeUnit.SECONDS)).getOrThrow()
            l.pause()
            val count = LinkedBlockingQueue<Result<QueryResult>>()
            s.query("select count(*) from t where name = 'probe'", 0) { r -> count.put(r) }
            assertEquals("0", assertNotNull(count.poll(20, TimeUnit.SECONDS)).getOrThrow().rows[0][0].toString())

            // сам запрос выполняется один раз
            s.resume(StepMode.CONTINUE)
            val end = l.result()
            assertEquals(null, end.error)
            assertEquals(listOf("50", "1"), end.outputs!!.values.take(2).map { v -> v?.toString() })
            val inDb = c.createStatement().use { st -> st.executeQuery("select count(*) from t where name = 'probe'").use { rs -> rs.next(); rs.getInt(1) } }
            assertEquals(1, inDb)
            it.rollback()
        }
    }

    @Test
    fun probeChoosesAmongSeveralAndRejectsColumnArguments() {
        val c = ScratchDb.connect() ?: return println("DebugSessionScratchTest skipped: no AVF_SCRATCH_URL")
        c.use {
            val l = Collector()
            val s = session(it, "P_PROBE_TWO", listOf(3), l)
            s.start()
            val start = l.pause()
            assertEquals(listOf(":n", ":n + 1"), start.frames[0].probes.map { p -> p.args })
            val done = LinkedBlockingQueue<Result<CallResult>>()
            s.probe(1) { r -> done.put(r) }
            l.pause()
            s.resume(StepMode.CONTINUE)
            assertEquals(4, assertNotNull(done.poll(20, TimeUnit.SECONDS)).getOrThrow().rows.size)
            l.pause()
            s.stop()
            l.result()

            val l2 = Collector()
            val s2 = session(it, "P_PROBE_CORR", emptyList(), l2)
            s2.start()
            val start2 = l2.pause()
            assertEquals(1, start2.frames[0].probes.size)
            s2.probe(0) { r -> done.put(r) }
            val failure = assertNotNull(done.poll(20, TimeUnit.SECONDS))
            assertTrue(failure.isFailure)
            assertTrue(failure.exceptionOrNull() is ProbeArgumentsException)
            assertTrue(failure.exceptionOrNull()!!.message!!.contains("depend on query columns"))
            l2.pause()
            // значения задаёт пользователь: вход с ними
            s2.probe(0, listOf(2)) { r -> done.put(r) }
            l2.pause()
            s2.resume(StepMode.CONTINUE)
            assertEquals(2, assertNotNull(done.poll(20, TimeUnit.SECONDS)).getOrThrow().rows.size)
            l2.pause()
            s2.stop()
            l2.result()
            it.rollback()
        }
    }

    @Test
    fun probeFindsFunctionsAndFillsKnownArguments() {
        val c = ScratchDb.connect() ?: return println("DebugSessionScratchTest skipped: no AVF_SCRATCH_URL")
        c.use {
            val l = Collector()
            val s = session(it, "P_PROBE_FN", listOf(3), l)
            s.start()
            val start = l.pause()
            assertEquals(listOf("F_SQ", "F_TAG"), start.frames[0].probes.map { p -> normalizeName(p.name) })
            val plans = LinkedBlockingQueue<Result<ProbePlanView>>()
            s.probePlan(0) { r -> plans.put(r) }
            val sq = assertNotNull(plans.poll(20, TimeUnit.SECONDS)).getOrThrow()
            assertEquals(listOf(true), sq.known)
            assertEquals("3", sq.values[0].toString())
            s.probePlan(1) { r -> plans.put(r) }
            val tag = assertNotNull(plans.poll(20, TimeUnit.SECONDS)).getOrThrow()
            assertEquals(listOf(false, true), tag.known)
            assertEquals("3x", tag.values[1])

            // вход в функцию с известными аргументами
            val done = LinkedBlockingQueue<Result<CallResult>>()
            s.probe(0, sq.values) { r -> done.put(r) }
            l.pause()
            s.resume(StepMode.CONTINUE)
            val call = assertNotNull(done.poll(20, TimeUnit.SECONDS)).getOrThrow()
            assertEquals("9", call.rows.single().single().toString())
            l.pause()
            s.stop()
            l.result()
            it.rollback()
        }
    }

    @Test
    fun probeFindsCallsInExpressionStatementsAndCursors() {
        val c = ScratchDb.connect() ?: return println("DebugSessionScratchTest skipped: no AVF_SCRATCH_URL")
        c.use {
            val l = Collector()
            val s = session(it, "P_PROBE_EXPR", listOf(3), l, knownNames = true)
            s.start()
            val seen = ArrayList<Pair<String, List<String>>>()
            var info = l.pause()
            while (true) {
                val f = info.frames[0]
                seen += f.source.lines()[f.line - 1].trim() to f.probes.map { p -> normalizeName(p.name) }
                // вызов находится в тексте там, где ожидается
                f.probes.forEach { p -> assertTrue(f.source.substring(p.start, p.end).lowercase().let { t -> t.startsWith("p_rows(") || t.startsWith("f_sq(") }) }
                s.resume(StepMode.OVER)
                val next = l.events.poll(20, TimeUnit.SECONDS) ?: error("no event")
                if (next is DebugResult) break
                info = next as PauseInfo
            }
            fun at(prefix: String) = seen.firstOrNull { (line, _) -> line.startsWith(prefix) }?.second
            assertEquals(listOf("F_SQ", "P_ROWS"), at("x = (select sum(f_sq("))
            assertEquals(emptyList(), at("x = x + f_sq(:n);"))
            assertEquals(listOf("P_ROWS"), at("if (exists(select 1 "))
            assertEquals(listOf("P_ROWS"), at("while ((select cou"))
            assertEquals(listOf("P_ROWS"), at("open c;"))
            assertEquals(emptyList(), at("x = x + 1;"))
            it.rollback()
        }
    }

    @Test
    fun readOnlyProcedureTakesNoSavepoint() {
        val c = ScratchDb.connect() ?: return println("DebugSessionScratchTest skipped: no AVF_SCRATCH_URL")
        c.use {
            val m = Metadata(it)
            fun def(n: String) = ProcDef.from(m.procedure(n)!!)
            val loader = { n: String -> m.procedure(n)?.let { r -> ProcDef.from(r) } }
            val names = setOf("P_ROWS", "P_ROWS_INS")
            val read = Interpreter(it, loader, TypeResolver(m)::resolve, knownProcedures = names, knownFunctions = emptySet())
            // чистое вычисление без SQL: ни точки сохранения, ни обращений к серверу кроме выражений
            val before = read.serverCalls
            read.call(def("P_ROWS"), listOf(3)) { true }
            val pure = read.serverCalls - before
            val withSavepoint = Interpreter(it, loader, TypeResolver(m)::resolve)
            val b2 = withSavepoint.serverCalls
            withSavepoint.call(def("P_ROWS"), listOf(3)) { true }
            // без списка имён каждый вызов, где неизвестно, пишет ли он, ставит точку сохранения: не меньше обращений
            assertEquals(pure + 2, withSavepoint.serverCalls - b2)
            it.rollback()
        }
    }
}
