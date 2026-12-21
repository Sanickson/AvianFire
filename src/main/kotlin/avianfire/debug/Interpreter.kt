package avianfire.debug

import avianfire.ParamInfo
import avianfire.RoutineInfo
import avianfire.RoutineKind
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException

/** Параметр процедуры для интерпретатора; [type] это реальный тип SQL (без `TYPE OF` и набора символов). */
class ProcParam(val name: String, val type: String?, val defaultSource: String?)

/** Процедура, разобранная для отладки. */
class ProcDef(
    val name: String, val inputs: List<ProcParam>, val outputs: List<ProcParam>, val body: Block, val source: String,
    /** Как показывать в стеке: у локальной подпрограммы `ПРОЦЕДУРА.ПОДПРОГРАММА` (имя и текст у неё родительские). */
    val label: String = name,
    /** Тип результата функции; у процедуры null. */
    val returnType: String? = null,
    /**
     * Переменные, значения которых по окончании считаются результатом, хотя это не выходные параметры: у `BEFORE`-триггера итоговые
     * поля `NEW.*` (то, что будет записано в строку).
     */
    val extraResults: List<String> = emptyList(),
) {
    companion object {
        /** Имена переменных-флагов события триггера. */
        val EVENT_FLAGS = listOf("INSERTING", "UPDATING", "DELETING")

        /**
         * Триггер таблицы как процедура для отладки: входы это флаги `INSERTING`, `UPDATING`, `DELETING`, затем поля `NEW.*` и
         * `OLD.*` (имена с точкой, обращения `NEW.ПОЛЕ` и `:NEW.ПОЛЕ` подставляет [SqlBinder]); значения задаёт форма запуска.
         * Вычисляемые поля пропускаются. У `BEFORE`-триггера на вставку или изменение результат это итоговая строка `NEW`.
         */
        fun fromTrigger(info: avianfire.TriggerInfo, columns: List<avianfire.ColumnInfo>): ProcDef {
            val fields = columns.filter { it.computedSource == null }
            fun type(c: avianfire.ColumnInfo) = c.typeText.replace(Regex("\\s+SEGMENT\\s+SIZE\\s+\\d+", RegexOption.IGNORE_CASE), "")
            val inputs = EVENT_FLAGS.map { ProcParam(it, "BOOLEAN", null) } +
                fields.map { ProcParam("NEW." + normalizeName(it.name), type(it), null) } +
                fields.map { ProcParam("OLD." + normalizeName(it.name), type(it), null) }
            val changes = !info.after && info.events.any { it == "INSERT" || it == "UPDATE" }
            // в тексте триггера, в отличие от процедуры, перед объявлениями стоит `AS`: для разбора он заменяется пробелами (строки те же)
            // переносы приводятся к `\n` один раз: разбор и редактор отладки работают с одним и тем же текстом, смещения совпадают
            val source = avianfire.LineEnding.unify(info.source)
            val body = Regex("^(\\s*)as\\b", RegexOption.IGNORE_CASE).replace(source) { m -> m.groupValues[1] + "  " }
            return ProcDef(
                info.name, inputs, emptyList(), PsqlParser.parse(body), source,
                extraResults = if (changes) fields.map { "NEW." + normalizeName(it.name) } else emptyList(),
            )
        }

        fun from(info: RoutineInfo): ProcDef {
            fun p(x: ParamInfo) = ProcParam(normalizeName(x.name), (x.realType ?: x.typeText).takeIf { it.isNotBlank() }, x.defaultSource)
            val returnType = if (info.kind == RoutineKind.FUNCTION) {
                (info.returns?.let { it.realType ?: it.typeText })?.takeIf { it.isNotBlank() } ?: throw PsqlParseException("function ${info.name}: unknown result type", 0)
            } else null
            val source = avianfire.LineEnding.unify(info.source) // см. fromTrigger
            return ProcDef(info.name, info.inputs.map { p(it) }, info.outputs.map { p(it) }, PsqlParser.parse(source), source, returnType = returnType)
        }
    }

    /** Столбцы результата запуска: у функции один (`RESULT`), у процедуры её выходные параметры, у триггера ещё итоговые поля `NEW.*`. */
    val resultColumns: List<String> get() = if (returnType != null) listOf(RESULT) else outputs.map { it.name } + extraResults
}

/** Ошибка выполнения оператора на сервере или `EXCEPTION`; может быть перехвачена `WHEN`. */
class PsqlError(val gdscode: Int, val sqlState: String?, val exceptionName: String?, message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** Отладчик уже остановился на этой ошибке (или она заведомо обработана): повторно не останавливаться. */
    var reported = false

    /** Новая ошибка с теми же свойствами: повторный выброс `EXCEPTION;` из обработчика проходит остановку заново. */
    fun copy() = PsqlError(gdscode, sqlState, exceptionName, message ?: "", cause)

    companion object {
        private val exceptionRegex = Regex("exception\\s+\\d+\\s*[;\\-\\r\\n ]*([\\p{L}\\p{N}_$]+)", RegexOption.IGNORE_CASE)

        fun from(e: SQLException): PsqlError {
            val message = generateSequence<Throwable>(e) { it.cause }.mapNotNull { it.message }.firstOrNull() ?: ""
            val name = exceptionRegex.find(message)?.groupValues?.get(1)
            return PsqlError(e.errorCode, e.sqlState, name, message, e)
        }
    }
}

/** Оператор, который интерпретатор пока не поддерживает. */
class UnsupportedPsql(message: String) : Exception(message)

/** Аргументы вызова процедуры из запроса не вычислить (в них столбцы запроса): значения должен задать пользователь. */
class ProbeArgumentsException(message: String) : Exception(message)

/** Выполнение остановлено пользователем; `WHEN` его не перехватывает. */
class ExecutionStopped : RuntimeException() {
    override fun fillInStackTrace(): Throwable = this
}

/** Результат запроса, выполненного в состоянии остановки. [message] заполнен, если строк нет (изменено столько-то). */
class QueryResult(
    val columns: List<String>, val rows: List<List<Any?>>, val message: String?, val truncated: Boolean,
    /** Столбцы с типами для общей таблицы результата; таблица источника стёрта: правка в окне запроса отладки не предлагается. */
    val gridColumns: List<avianfire.GridColumn> = emptyList(),
)

/** Потребитель строк процедуры (цикл `FOR SELECT … FROM процедура`) больше не нужен: процедура прерывается. */
private class RowConsumerDone : RuntimeException() {
    override fun fillInStackTrace(): Throwable = this
}

/** Обратные вызовы для отладчика: остановка перед оператором, вход и выход из процедуры. */
interface DebugHooks {
    /** Остановка перед оператором; true: оператор пропустить (не выполнять, без побочных эффектов). */
    fun before(frame: Frame, stmt: Stmt): Boolean = false
    fun enter(frame: Frame) {}
    fun leave(frame: Frame) {}

    /**
     * Ошибка не будет обработана ни одним `WHEN` вверх по стеку: последняя возможность посмотреть состояние до завершения.
     * true: ошибку проигнорировать, оператор считается выполненным и выполнение идёт дальше.
     */
    fun uncaught(frame: Frame, error: PsqlError): Boolean = false

    /** Пояснение пользователю, где поведение отладчика отличается от сервера (например, автономная транзакция). */
    fun note(kind: String) {}
}

class CursorState(val query: String?) {
    var rs: ResultSet? = null
    var ps: java.sql.PreparedStatement? = null
    var row: Map<String, Any?> = emptyMap()

    fun close() {
        runCatching { rs?.close() }
        runCatching { ps?.close() }
        rs = null; ps = null
    }
}

/** Кадр вызова процедуры: переменные, курсоры, `ROW_COUNT`, текущая обрабатываемая ошибка. */
class Frame(val proc: ProcDef, val parent: Frame?, val executable: Boolean, /** Вызов из отладчика поверх остановки: ошибка не уходит в обработчики `WHEN` вызывающего кадра. */ val isolated: Boolean = false) {
    /** Уникальный номер вызова: отладчик помнит по нему данные кадра (например, текст запроса). */
    val id: Int = nextId.incrementAndGet()
    val vars = LinkedHashMap<String, Variable>()
    val cursors = HashMap<String, CursorState>()

    /** Локальные подпрограммы, видимые в этом кадре (объявленные в нём и в объемлющих до места объявления). */
    val subs = LinkedHashMap<String, LocalRoutine>()
    var rowCount = 0

    /** Строки, которые процедура уже выдала на `SUSPEND` (для показа результата кадра в отладчике; не больше [MAX_EMITTED]). */
    val emitted = ArrayList<List<Any?>>()
    var error: PsqlError? = null
    var current: Stmt? = null

    /** Вызов должен быть атомарным (ошибка откатывает его изменения), а точка сохранения ставится лениво, перед первым оператором, который может менять данные. */
    var atomic = false
    var savepoint: java.sql.Savepoint? = null

    /** Результат функции после `RETURN`. */
    var returnValue: Any? = null

    /** Блоки с `WHEN`, которые сейчас выполняются в этом кадре (самый внутренний последний). */
    val activeHandlers = ArrayList<Block>()
    val depth: Int get() = (parent?.depth ?: -1) + 1

    fun lookup(name: String): Variable? = vars[normalizeName(name)]

    companion object { const val MAX_EMITTED = 1000 }
}

/** Локальная подпрограмма: определение строится при первом вызове, [scope] это подпрограммы, видимые в её теле (в том числе она сама). */
class LocalRoutine(val decl: SubRoutineDecl, val scope: MutableMap<String, LocalRoutine>, build: () -> ProcDef) {
    val def: ProcDef by lazy(build)
}

const val RESULT = "RESULT"

private val nextId = java.util.concurrent.atomic.AtomicInteger()

private sealed class Flow {
    object Normal : Flow()
    object Exit : Flow()
    class Leave(val label: String?) : Flow()
    class Continue(val label: String?) : Flow()
}

/**
 * Интерпретатор тела процедуры: операторы PSQL выполняются по одному на клиенте, SQL-запросы и выражения на сервере в той же
 * транзакции [conn] (автокоммит должен быть выключен). Вызываемые процедуры берутся через [procs] и тоже интерпретируются.
 */
class Interpreter(
    private val conn: Connection,
    private val procs: (String) -> ProcDef?,
    private val resolveType: (String) -> String,
    private val hooks: DebugHooks = object : DebugHooks {},
    /** Соединения для `EXECUTE STATEMENT … WITH AUTONOMOUS TRANSACTION` и `ON EXTERNAL`; без него эти формы не поддерживаются. */
    private val connections: ConnectionProvider? = null,
    /** Хранимая функция по имени (null, если такой нет или её нельзя разобрать): её вызовы в выражениях выполняются со входом в неё. */
    private val functions: (String) -> ProcDef? = { null },
    /**
     * Имена хранимых процедур и функций базы (в верхнем регистре) из дерева объектов: по ним поиск вызовов для входа из запроса идёт
     * без обращений к серверу (на удалённой базе каждый запрос это задержка). null: имён нет, тогда определения спрашиваются у сервера.
     */
    private val knownProcedures: Set<String>? = null,
    private val knownFunctions: Set<String>? = null,
) {
    private val noCursorField: (String, String) -> Pair<Boolean, Any?> = { _, _ -> false to null }

    /** Выполняет процедуру как выборочную: строки результата приходят в [onRow] (false останавливает), в конце возвращаются выходные значения. */
    fun call(def: ProcDef, args: List<Any?>, executable: Boolean = false, parent: Frame? = null, atomic: Boolean = true, isolated: Boolean = false, scope: Map<String, LocalRoutine>? = null, onRow: (Map<String, Any?>) -> Boolean = { true }): Map<String, Any?> {
        val frame = Frame(def, parent, executable, isolated)
        scope?.let { frame.subs.putAll(it) }
        def.inputs.forEachIndexed { i, p -> frame.vars[p.name] = Variable(p.name, p.type, coerce(args.getOrNull(i), p.type)) }
        def.outputs.forEach { frame.vars[it.name] = Variable(it.name, it.type, null) }
        frame.atomic = atomic
        hooks.enter(frame)
        try {
            exec(def.body, frame, onRow)
            frame.savepoint?.let { sp -> counted { runCatching { conn.releaseSavepoint(sp) } } }
        } catch (e: Exception) {
            frame.savepoint?.let { sp -> counted { runCatching { conn.rollback(sp) } } }
            throw e
        } finally {
            frame.cursors.values.forEach { it.close() }
            hooks.leave(frame)
        }
        return outputs(frame)
    }

    private fun outputs(frame: Frame): Map<String, Any?> = LinkedHashMap<String, Any?>().also { m ->
        if (frame.proc.returnType != null) m[RESULT] = frame.returnValue
        frame.proc.outputs.forEach { m[it.name] = frame.vars[it.name]?.value }
        frame.proc.extraResults.forEach { m[it] = frame.vars[it]?.value }
    }

    // ---------- операторы ----------

    private fun exec(stmt: Stmt, f: Frame, onRow: (Map<String, Any?>) -> Boolean): Flow {
        if (stmt !is Block) { f.current = stmt; if (hooks.before(f, stmt)) return Flow.Normal; armSavepoint(stmt, f) }
        return try {
            execStatement(stmt, f, onRow)
        } catch (e: PsqlError) {
            if (reportUncaught(f, e)) return Flow.Normal
            throw e
        }
    }

    /** Сообщает отладчику об ошибке один раз, на самом глубоком операторе, и только если ни один `WHEN` её не перехватит. */
    private fun reportUncaught(f: Frame, e: PsqlError): Boolean {
        if (e.reported) return false
        e.reported = true
        val handled = generateSequence(f) { if (it.isolated) null else it.parent }.any { frame -> frame.activeHandlers.any { b -> b.handlers.any { matches(it.conditions, e) } } }
        return !handled && hooks.uncaught(f, e)
    }

    private fun execStatement(stmt: Stmt, f: Frame, onRow: (Map<String, Any?>) -> Boolean): Flow {
        return when (stmt) {
            is Block -> block(stmt, f, onRow)
            is Assign -> {
                val v = f.lookup(stmt.target) ?: throw UnsupportedPsql("assignment to ${stmt.target}: unknown variable")
                v.value = eval(stmt.expr, f, v.type)
                Flow.Normal
            }
            is If -> if (evalBool(stmt.cond, f)) exec(stmt.then, f, onRow) else stmt.otherwise?.let { exec(it, f, onRow) } ?: Flow.Normal
            is While -> loopWhile(stmt, f, onRow)
            is ForSelect -> loopFor(stmt, f, onRow)
            is Leave -> Flow.Leave(stmt.label?.let { normalizeName(it) })
            is Continue -> Flow.Continue(stmt.label?.let { normalizeName(it) })
            is Exit -> Flow.Exit
            is Suspend -> {
                if (f.executable) Flow.Exit else {
                    val out = outputs(f)
                    if (f.emitted.size < Frame.MAX_EMITTED) f.emitted += out.values.toList()
                    if (onRow(out)) Flow.Normal else throw RowConsumerDone()
                }
            }
            is Raise -> raise(stmt, f)
            is PostEvent -> Flow.Normal
            is ExecProcedure -> { callProcedure(stmt, f); Flow.Normal }
            is Sql -> { runSql(stmt, f); Flow.Normal }
            is OpenCursor -> { openCursor(stmt, f); Flow.Normal }
            is FetchCursor -> { fetchCursor(stmt, f); Flow.Normal }
            is CloseCursor -> { f.cursors[normalizeName(stmt.name)]?.close(); Flow.Normal }
            is Return -> {
                val type = f.proc.returnType ?: throw UnsupportedPsql("RETURN outside a function (line ${stmt.span.line})")
                f.returnValue = eval(stmt.expr, f, type)
                Flow.Exit
            }
            is ExecStatement -> { runExecStatement(stmt, f); Flow.Normal }
            is Autonomous -> autonomous(stmt, f, onRow)
            is Unknown -> throw UnsupportedPsql("unknown statement at line ${stmt.span.line}: ${stmt.text.take(60)}")
        }
    }

    private fun block(b: Block, f: Frame, onRow: (Map<String, Any?>) -> Boolean): Flow {
        for (d in b.decls) declare(d, f)
        if (b.handlers.isEmpty()) return statements(b, f, onRow)
        return try {
            f.activeHandlers += b
            try { statements(b, f, onRow) } finally { f.activeHandlers.removeAt(f.activeHandlers.size - 1) }
        } catch (e: PsqlError) {
            handle(b, e, f, onRow)
        }
    }

    /**
     * Обработчики `WHEN` по порядку (поведение Firebird 5.0, проверено на сервере): подходящий обработчик с условием выполняется,
     * только если ошибку ещё никто не обработал, а `WHEN ANY` выполняется всегда. Изменения, уже сделанные в блоке, не откатываются:
     * отменяется только оператор, на котором произошла ошибка.
     */
    private fun handle(b: Block, e: PsqlError, f: Frame, onRow: (Map<String, Any?>) -> Boolean): Flow {
        var handled = false
        var result: Flow = Flow.Normal
        val saved = f.error
        f.error = e
        try {
            for (h in b.handlers) {
                if (!matches(h.conditions, e)) continue
                val any = h.conditions.trim().equals("ANY", true)
                if (handled && !any) continue
                handled = true
                f.current = h.body
                val flow = exec(h.body, f, onRow)
                if (flow !is Flow.Normal) result = flow
            }
        } finally {
            f.error = saved
        }
        if (!handled) throw e
        return result
    }

    private fun statements(b: Block, f: Frame, onRow: (Map<String, Any?>) -> Boolean): Flow {
        for (s in b.body) {
            val flow = exec(s, f, onRow)
            if (flow !is Flow.Normal) return flow
        }
        return Flow.Normal
    }

    private fun declare(d: Decl, f: Frame) {
        when (d) {
            is VarDecl -> {
                val type = resolveType(d.type)
                val v = Variable(normalizeName(d.name), type, null)
                f.vars[v.name] = v
                if (d.default != null) v.value = eval(d.default, f, type)
            }
            is CursorDecl -> f.cursors[normalizeName(d.name)] = CursorState(d.query)
            is SubRoutineDecl -> declareLocal(d, f)
        }
    }

    private fun loopWhile(w: While, f: Frame, onRow: (Map<String, Any?>) -> Boolean): Flow {
        val label = w.label?.let { normalizeName(it) }
        while (evalBool(w.cond, f)) {
            when (val flow = exec(w.body, f, onRow)) {
                is Flow.Normal -> {}
                is Flow.Leave -> if (flow.label == null || flow.label == label) break else return flow
                is Flow.Continue -> if (flow.label == null || flow.label == label) continue else return flow
                is Flow.Exit -> return flow
            }
            f.current = w
            if (hooks.before(f, w)) break
        }
        return Flow.Normal
    }

    private fun loopFor(s: ForSelect, f: Frame, onRow: (Map<String, Any?>) -> Boolean): Flow {
        if (!s.dynamic) procSource(s.query, f)?.let { return loopOverProcedure(s, it, f, onRow) }
        val label = s.label?.let { normalizeName(it) }
        val cursorName = s.cursor?.let { normalizeName(it) }
        val cursor = cursorName?.let { CursorState(null).also { c -> f.cursors[it] = c } }
        try {
            if (s.dynamic) {
                return openDynamic(s.query, f).use { d ->
                    val rs = d.resultSet ?: throw PsqlError(0, null, null, "EXECUTE STATEMENT in FOR returns no rows")
                    iterate(rs, s, f, onRow, label, cursor)
                }
            }
            val bound = bind(s.query, f, bare = false)
            return server { conn.prepareStatement(bound.sql) }.use { ps ->
                bindParams(ps, bound.params)
                server { ps.executeQuery() }.use { rs -> iterate(rs, s, f, onRow, label, cursor) }
            }
        } finally {
            if (cursorName != null) f.cursors.remove(cursorName)
        }
    }

    /** Тело цикла для каждой строки набора. */
    private fun iterate(rs: ResultSet, s: ForSelect, f: Frame, onRow: (Map<String, Any?>) -> Boolean, label: String?, cursor: CursorState?): Flow {
        while (server { rs.next() }) {
            if (cursor != null) cursor.row = rowMap(rs)
            s.into.forEachIndexed { i, name -> setVar(f, name, rs.getObject(i + 1)) }
            when (val flow = exec(s.body, f, onRow)) {
                is Flow.Normal -> {}
                is Flow.Leave -> if (flow.label == null || flow.label == label) break else return flow
                is Flow.Continue -> if (flow.label == null || flow.label == label) continue else return flow
                is Flow.Exit -> return flow
            }
        }
        return Flow.Normal
    }

    // ---------- EXECUTE STATEMENT ----------

    /** Выполняемый динамический оператор: [resultSet] есть у запроса, у остальных операторов null и [updateCount]. Закрывает всё, что открыл. */
    private class Dynamic(val ps: java.sql.PreparedStatement, val extra: Connection?) : AutoCloseable {
        var resultSet: ResultSet? = null
        var updateCount = 0

        override fun close() {
            runCatching { resultSet?.close() }
            runCatching { ps.close() }
            runCatching { extra?.close() }
        }
    }

    /**
     * Готовит и запускает динамический оператор по тексту `EXECUTE STATEMENT …`: вычисляет текст запроса и параметры, подставляет
     * именованные `:имя` как `?`, выбирает соединение (то же, независимое или внешнее).
     */
    private fun openDynamic(text: String, f: Frame): Dynamic {
        val spec = try { ExecuteStatementParser.parse(text) } catch (e: PsqlParseException) { throw UnsupportedPsql("EXECUTE STATEMENT: ${e.message}") }
        val sql = eval(spec.sql, f, null)?.toString() ?: throw PsqlError(0, null, null, "EXECUTE STATEMENT: the statement text is NULL")
        val values = spec.params.map { eval(it.expr, f, null) }
        // именованные параметры: каждое `:имя` в тексте заменяется на `?` со значением по имени, `?` берёт следующий позиционный
        val named = spec.params.mapIndexedNotNull { i, p -> p.name?.let { normalizeName(it) to values[i] } }.toMap()
        val positional = spec.params.indices.filter { spec.params[it].name == null }.map { values[it] }.iterator()
        val toks = PsqlLexer.tokenize(sql)
        val out = StringBuilder()
        val bound = ArrayList<Any?>()
        var pos = 0
        var i = 0
        while (i < toks.size) {
            val t = toks[i]
            val next = toks.getOrNull(i + 1)
            if (t.isSym(':') && next != null && (next.kind == TokKind.WORD || next.kind == TokKind.QIDENT) && next.start == t.end && normalizeName(next.text) in named) {
                out.append(sql, pos, t.start).append('?'); bound += named[normalizeName(next.text)]; pos = next.end; i += 2
            } else if (t.isSym('?') && positional.hasNext()) {
                bound += positional.next(); i++
            } else i++
        }
        out.append(sql, pos, sql.length)

        var extra: Connection? = null
        val target: Connection = when {
            spec.external != null -> {
                val provider = connections ?: throw UnsupportedPsql("EXECUTE STATEMENT … ON EXTERNAL: no connection provider")
                val source = eval(spec.external, f, null)?.toString().orEmpty()
                val user = spec.user?.let { eval(it, f, null)?.toString() }
                val password = spec.password?.let { eval(it, f, null)?.toString() }
                val role = spec.role?.let { eval(it, f, null)?.toString() }
                // общее внешнее соединение живёт, пока идёт отладка, и закрывается провайдером; отдельное закрывается вместе с оператором
                server { provider.external(source, user, password, role, spec.autonomous) }.also { c -> if (spec.autonomous) extra = c }
            }
            // как и IN AUTONOMOUS TRANSACTION: отдельной транзакции нет, оператор идёт в транзакции отладки (ничего не фиксируется)
            spec.autonomous -> { hooks.note("autonomous"); conn }
            else -> conn
        }
        val ps = try { server { target.prepareStatement(out.toString()) } } catch (e: Exception) { runCatching { extra?.close() }; throw e }
        val d = Dynamic(ps, extra)
        try {
            bindParams(ps, bound)
            if (server { ps.execute() }) d.resultSet = ps.resultSet else d.updateCount = ps.updateCount
        } catch (e: Exception) {
            d.close()
            throw e
        }
        return d
    }

    /** `EXECUTE STATEMENT` не меняет `ROW_COUNT` (проверено на Firebird 5.0), поэтому счётчик здесь не трогается. */
    private fun runExecStatement(s: ExecStatement, f: Frame) {
        openDynamic(s.text, f).use { d ->
            val rs = d.resultSet
            if (s.into.isNotEmpty()) {
                rs ?: throw PsqlError(0, null, null, "EXECUTE STATEMENT … INTO: the statement returns no rows")
                if (server { rs.next() }) {
                    s.into.forEachIndexed { i, name -> setVar(f, name, rs.getObject(i + 1)) }
                    if (server { rs.next() }) throw PsqlError(335544652, "21000", null, "multiple rows in singleton select")
                }
            } else if (rs != null) {
                while (server { rs.next() }) { /* строки не нужны */ }
            }
        }
    }

    /**
     * `IN AUTONOMOUS TRANSACTION DO …`: отдельной транзакции здесь нет, блок выполняется в транзакции отладки под точкой
     * сохранения. Последующий код видит изменения блока, как после фиксации на сервере, а в конце отладки всё откатывается вместе
     * с остальным. Ошибка блока отменяет только его изменения и идёт дальше, как на сервере.
     */
    private fun autonomous(stmt: Autonomous, f: Frame, onRow: (Map<String, Any?>) -> Boolean): Flow {
        hooks.note("autonomous")
        val savepoint = counted { runCatching { conn.setSavepoint() }.getOrNull() }
        return try {
            exec(stmt.body, f, onRow).also { savepoint?.let { runCatching { conn.releaseSavepoint(it) } } }
        } catch (e: RowConsumerDone) {
            savepoint?.let { runCatching { conn.releaseSavepoint(it) } }
            throw e
        } catch (e: Exception) {
            savepoint?.let { runCatching { conn.rollback(it) } }
            throw e
        }
    }

    private fun raise(s: Raise, f: Frame): Flow {
        val name = s.name
        if (name == null) throw f.error?.copy() ?: PsqlError(0, null, null, "EXCEPTION without a name outside WHEN")
        val message = s.rest.trim()
        val tail = if (message.isEmpty()) "" else " " + (eval(message, f, null)?.toString()?.let { "'" + it.replace("'", "''") + "'" } ?: "NULL")
        val sql = "EXECUTE BLOCK AS BEGIN EXCEPTION $name$tail; END"
        try {
            conn.createStatement().use { it.execute(sql) }
        } catch (e: SQLException) {
            throw PsqlError.from(e)
        }
        throw PsqlError(0, null, name, "exception $name")
    }

    // ---------- SQL ----------

    private fun <T> server(block: () -> T): T = try { counted(block) } catch (e: SQLException) { throw PsqlError.from(e) }

    /** Сколько обращений к серверу сделал интерпретатор и сколько они заняли (на удалённой базе это главная задержка). */
    @Volatile var serverCalls = 0
        private set
    @Volatile var serverNanos = 0L
        private set

    private fun <T> counted(block: () -> T): T {
        val started = System.nanoTime()
        try { return block() } finally { serverCalls++; serverNanos += System.nanoTime() - started }
    }

    /**
     * Точка сохранения вызова ставится лениво: перед первым оператором, который может менять данные (INSERT/UPDATE/DELETE/MERGE,
     * вызов процедуры, `EXECUTE STATEMENT`, запрос или выражение, в котором есть процедура или функция базы). Процедура, которая только
     * читает, обходится без неё: на удалённой базе это два обращения к серверу на каждый вызов.
     */
    private fun armSavepoint(stmt: Stmt, f: Frame) {
        if (!f.atomic || f.savepoint != null || !mayWrite(stmt, f)) return
        f.savepoint = counted { runCatching { conn.setSavepoint() }.getOrNull() }
    }

    private fun mayWrite(stmt: Stmt, f: Frame): Boolean = when (stmt) {
        is Sql -> stmt.verb in writeVerbs || stmt.verb == "CALL" || mentionsRoutine(stmt.text, f)
        is ExecProcedure, is ExecStatement -> true
        is ForSelect -> stmt.dynamic || mentionsRoutine(stmt.query, f)
        is Assign -> mentionsRoutine(stmt.expr, f)
        is If -> mentionsRoutine(stmt.cond, f)
        is While -> mentionsRoutine(stmt.cond, f)
        is Return -> mentionsRoutine(stmt.expr, f)
        is OpenCursor -> f.cursors[normalizeName(stmt.name)]?.query?.let { mentionsRoutine(it, f) } ?: true
        is FetchCursor, is CloseCursor -> false
        is Autonomous -> true
        is Unknown -> true
        else -> false
    }

    private val writeVerbs = setOf("INSERT", "UPDATE", "DELETE", "MERGE")

    /** В тексте есть имя процедуры или функции (из дерева объектов или локальной): она может менять данные. Без списка имён считается, что есть. */
    private fun mentionsRoutine(text: String, f: Frame): Boolean {
        val procedures = knownProcedures ?: return true
        val functions = knownFunctions ?: return true
        return PsqlLexer.tokenize(text).any { t ->
            (t.kind == TokKind.WORD || t.kind == TokKind.QIDENT) && normalizeName(t.text).let { it in procedures || it in functions || f.subs.containsKey(it) }
        }
    }

    /** Определение процедуры для вызова: локальная подпрограмма кадра (она главнее хранимой с тем же именем) или хранимая. */
    private class Callee(val def: ProcDef, val scope: Map<String, LocalRoutine>?)

    private fun callee(name: String, f: Frame): Callee? {
        val key = normalizeName(name)
        f.subs[key]?.takeIf { !it.decl.isFunction }?.let { return Callee(it.def, it.scope) }
        return procs(key)?.let { Callee(it, null) }
    }

    /** `DECLARE PROCEDURE/FUNCTION` выполнена: подпрограмма становится видимой дальше в этом кадре; в её теле видны ранее объявленные и она сама. */
    private fun declareLocal(d: SubRoutineDecl, f: Frame) {
        val key = normalizeName(d.name)
        val scope = LinkedHashMap(f.subs)
        val parentDef = f.proc
        val routine = LocalRoutine(d, scope) {
            fun p(x: ParamDecl) = ProcParam(normalizeName(x.name), resolveType(x.type), x.default)
            ProcDef(
                parentDef.name, d.inputs.map { p(it) }, d.outputs.map { p(it) }, d.body, parentDef.source,
                label = parentDef.label + "." + key, returnType = d.returnType?.let { resolveType(it) },
            )
        }
        scope[key] = routine
        f.subs[key] = routine
    }

    /** Запрос не должен ссылаться на локальную процедуру: сервер её не знает (поддержаны `EXECUTE PROCEDURE` и простой `FOR SELECT … FROM`). */
    private fun checkNoLocalInQuery(text: String, f: Frame) {
        if (f.subs.isEmpty() || f.subs.values.none { !it.decl.isFunction }) return
        val toks = PsqlLexer.tokenize(text).filter { it.kind != TokKind.EOF }
        for ((i, t) in toks.withIndex()) {
            if ((t.kind != TokKind.WORD && t.kind != TokKind.QIDENT) || i == 0) continue
            val before = toks[i - 1]
            if (!(before.isWord("FROM") || before.isWord("JOIN"))) continue
            if (f.subs[normalizeName(t.text)]?.decl?.isFunction == false) {
                throw UnsupportedPsql("local procedure ${t.text} inside a query: only EXECUTE PROCEDURE and a simple FOR SELECT columns FROM ${t.text}(…) are supported")
            }
        }
    }

    /**
     * Вызовы локальных функций в тексте: функция выполняется интерпретатором (со входом в неё), а в текст вместо вызова подставляется
     * временная переменная с результатом (`:__FN1`). Аргументы считаются заранее и всегда, даже если сервер не дошёл бы до вызова
     * (например, во второй ветке `IIF`); внутри запроса по столбцам таблиц это невозможно.
     */
    private fun inlineFunctions(text: String, f: Frame, bare: Boolean): Pair<String, Map<String, Variable>> {
        val localFunctions = f.subs.filterValues { it.decl.isFunction }
        val toks = PsqlLexer.tokenize(text).filter { it.kind != TokKind.EOF }
        var out: StringBuilder? = null
        var pos = 0
        val temps = LinkedHashMap<String, Variable>()
        var i = 0
        while (i < toks.size) {
            val t = toks[i]
            val prev = toks.getOrNull(i - 1)
            val callable = (t.kind == TokKind.WORD || t.kind == TokKind.QIDENT) && toks.getOrNull(i + 1)?.isSym('(') == true &&
                !(prev != null && (prev.isSym('.') || prev.isSym(':')) && prev.end == t.start)
            val key = normalizeName(t.text)
            val local = if (callable) localFunctions[key] else null
            // хранимая функция: только в выражениях PSQL; в запросе по столбцам её выполняет сервер
            val stored = if (callable && local == null && bare) functions(key) else null
            if (local == null && stored == null) { i++; continue }
            var depth = 0
            var close = -1
            for (j in i + 1 until toks.size) {
                if (toks[j].isSym('(')) depth++
                if (toks[j].isSym(')')) { depth--; if (depth == 0) { close = j; break } }
            }
            if (close < 0) { i++; continue }
            val argsText = if (close > i + 2) text.substring(toks[i + 2].start, toks[close - 1].end) else ""
            val def = local?.def ?: stored!!
            val value = try {
                callFunction(def, local?.scope, splitArgs(argsText), f, t.text, mustEvaluate = local != null)
            } catch (_: ArgsNotAvailable) {
                // аргументы из столбцов запроса: клиент их не знает, вызов остаётся серверу
                i = close + 1
                continue
            }
            val name = "__FN" + (++tempCounter)
            temps[name] = Variable(name, def.returnType, value)
            (out ?: StringBuilder().also { out = it }).append(text, pos, t.start).append(':').append(name)
            pos = toks[close].end
            i = close + 1
        }
        val result = out ?: return text to emptyMap()
        return result.append(text, pos, text.length).toString() to temps
    }

    private var tempCounter = 0

    /** Аргументы вызова функции не вычислить на клиенте (в них столбцы запроса). */
    private class ArgsNotAvailable : RuntimeException() {
        override fun fillInStackTrace(): Throwable = this
    }

    /** Вызов функции [def] с аргументами из текста [argTexts]; [mustEvaluate] (локальная функция): без столбцов запроса в аргументах. */
    private fun callFunction(def: ProcDef, scope: Map<String, LocalRoutine>?, argTexts: List<String>, f: Frame, shownName: String, mustEvaluate: Boolean): Any? {
        val args = try {
            evalArgs(def, argTexts, f)
        } catch (e: PsqlError) {
            if (e.message?.contains("Column unknown", true) == true || e.message?.contains("Table unknown", true) == true) {
                if (!mustEvaluate) throw ArgsNotAvailable()
                throw UnsupportedPsql("local function $shownName with columns of a query in its arguments: only calls in PSQL expressions are supported")
            }
            throw e
        }
        return call(def, args, executable = true, parent = f, scope = scope)[RESULT]
    }

    private fun bind(text: String, f: Frame, bare: Boolean): BoundSql {
        checkNoLocalInQuery(text, f)
        val (source, temps) = inlineFunctions(text, f, bare)
        return bindText(source, f, bare, temps)
    }

    private fun bindText(text: String, f: Frame, bare: Boolean, temps: Map<String, Variable>): BoundSql = SqlBinder.bind(
        text, { temps[it] ?: f.lookup(it) }, f.rowCount,
        { cursor, field ->
            val row = f.cursors[cursor]?.row
            if (row != null && row.isNotEmpty()) (field in row) to row[field] else false to null
        },
        bare,
    )

    private fun bindParams(ps: java.sql.PreparedStatement, params: List<Any?>) {
        params.forEachIndexed { i, v -> if (v == null) ps.setObject(i + 1, null) else ps.setObject(i + 1, v) }
    }

    private fun rowMap(rs: ResultSet): Map<String, Any?> {
        val meta = rs.metaData
        val m = LinkedHashMap<String, Any?>()
        for (i in 1..meta.columnCount) m[meta.getColumnLabel(i).uppercase()] = rs.getObject(i)
        return m
    }

    private fun setVar(f: Frame, name: String, value: Any?) {
        val v = f.lookup(name) ?: throw UnsupportedPsql("INTO $name: unknown variable")
        v.value = coerce(value, v.type)
    }

    /**
     * Задаёт значение переменной кадра [f] из текста (правка в отладчике): `null` это NULL, иначе текст приводится к типу переменной
     * сервером (число, дата в виде ISO и так далее). При ошибке приведения значение не меняется.
     */
    fun setVariable(f: Frame, name: String, text: String?) {
        val v = f.lookup(name) ?: throw UnsupportedPsql("unknown variable $name")
        val type = v.type
        v.value = when {
            text == null -> null
            type == null -> text
            else -> server {
                conn.prepareStatement("SELECT CAST(? AS $type) FROM RDB\$DATABASE").use { ps ->
                    ps.setString(1, text)
                    ps.executeQuery().use { rs -> if (rs.next()) rs.getObject(1) else null }
                }
            }
        }
    }

    /** Приводит значение к типу переменной, как сервер при присваивании; совпадающие типы проходят без обращения к серверу. */
    private fun coerce(value: Any?, type: String?): Any? {
        if (value == null || type == null) return value
        val t = type.uppercase().trim()
        val same = when (value) {
            is Int -> t == "INTEGER"
            is Long -> t == "BIGINT"
            is Short -> t == "SMALLINT"
            is Double -> t == "DOUBLE PRECISION"
            is Float -> t == "FLOAT"
            is Boolean -> t == "BOOLEAN"
            is String -> t.startsWith("VARCHAR") || t.startsWith("CHAR")
            is java.sql.Timestamp -> t == "TIMESTAMP"
            is java.sql.Date -> t == "DATE"
            is java.sql.Time -> t == "TIME"
            else -> false
        }
        if (same) return value
        return server {
            conn.prepareStatement("SELECT CAST(? AS ${castType(type, value)}) FROM RDB\$DATABASE").use { ps ->
                ps.setObject(1, value)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getObject(1) else null }
            }
        }
    }

    /** Значение выражения; тип [type] приводит результат, как при присваивании переменной. */
    fun eval(expr: String, f: Frame, type: String?, bare: Boolean = true): Any? {
        val bound = bind(expr, f, bare = bare)
        // длинную строку не приводим: в UTF8 такой тип сервер отвергает, а значение и так строка
        val sql = if (type != null && castType(type) == type) "SELECT CAST((${bound.sql}) AS $type) FROM RDB\$DATABASE" else "SELECT (${bound.sql}) FROM RDB\$DATABASE"
        return server {
            conn.prepareStatement(sql).use { ps ->
                bindParams(ps, bound.params)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getObject(1) else null }
            }
        }
    }

    /** Открытый курсор запроса окна «Запрос»: остаётся, пока в нём могут быть строки, читается порциями ([fetchQuery]). */
    private class QueryCursor(val rs: ResultSet, val closer: AutoCloseable, val columns: List<String>, val grid: List<avianfire.GridColumn>) {
        /** Строка, прочитанная на шаг вперёд, чтобы знать, что строки ещё есть; выдаётся первой в следующей порции. */
        var pending: List<Any?>? = null
    }

    private var queryCursor: QueryCursor? = null

    /** Закрывает курсор запроса (новый запрос, продолжение выполнения, вызов процедуры, конец сессии, «Остановить чтение»). Только из рабочего потока. */
    fun closeQuery() {
        val c = queryCursor ?: return
        queryCursor = null
        runCatching { c.rs.close() }
        runCatching { c.closer.close() }
    }

    val queryOpen: Boolean get() = queryCursor != null

    /**
     * Выполняет запрос пользователя в транзакции отладки, пока выполнение остановлено: `:имя` подставляет переменную кадра [f].
     * Разрешены SELECT, WITH, EXECUTE PROCEDURE и изменение данных; всё остальное считается выражением и вычисляется как
     * `SELECT (выражение) FROM RDB$DATABASE` (в нём переменные можно писать и без двоеточия). Читает первые [chunk] строк;
     * если курсор не исчерпан, он остаётся открытым (`truncated` в результате), остальное берёт [fetchQuery].
     */
    fun query(text: String, f: Frame, chunk: Int = 1000): QueryResult {
        closeQuery()
        val body = text.trim().trimEnd(';').trim()
        if (body.isEmpty()) return QueryResult(emptyList(), emptyList(), null, false)
        val head = PsqlLexer.tokenize(body)
        val verb = head.firstOrNull()?.takeIf { it.kind == TokKind.WORD }?.text?.uppercase()
        // EXECUTE STATEMENT выполняется своим механизмом (как в процедуре), в том числе на общем внешнем соединении отладки:
        // запрос к внешней базе видит незафиксированные изменения, сделанные выше `EXECUTE STATEMENT … ON EXTERNAL`
        if (verb == "EXECUTE" && head.getOrNull(1)?.isWord("STATEMENT") == true) {
            val d = openDynamic(body, f)
            val rs = d.resultSet
            if (rs == null) { val n = d.updateCount; d.close(); return QueryResult(emptyList(), emptyList(), "$n", false) }
            return open(rs, d, chunk)
        }
        return when (verb) {
            "SELECT", "WITH", "EXECUTE", "INSERT", "UPDATE", "DELETE", "MERGE" -> {
                val bound = bind(body, f, bare = false)
                val (ps, rs) = server {
                    val ps = conn.prepareStatement(bound.sql)
                    try {
                        bindParams(ps, bound.params)
                        ps to (if (ps.execute()) ps.resultSet else null)
                    } catch (e: Throwable) { runCatching { ps.close() }; throw e }
                }
                if (rs == null) { val n = runCatching { ps.updateCount }.getOrDefault(0); ps.close(); QueryResult(emptyList(), emptyList(), "$n", false) } else open(rs, ps, chunk)
            }
            else -> {
                val bound = bind(body, f, bare = true)
                val label = body.lineSequence().first().take(60)
                val ps = server {
                    conn.prepareStatement("SELECT (${bound.sql}) FROM RDB\$DATABASE").also { p -> try { bindParams(p, bound.params) } catch (e: Throwable) { runCatching { p.close() }; throw e } }
                }
                ps.use {
                    val rs = server { ps.executeQuery() }
                    rs.use {
                        val grid = gridColumns(rs).take(1).map { g -> avianfire.GridColumn(label, g.sqlType, g.scale, g.notNull, g.typeText) }
                        readChunk(QueryCursor(rs, AutoCloseable { }, listOf(label), grid), Int.MAX_VALUE, keep = false)
                    }
                }
            }
        }
    }

    /** Следующая порция открытого курсора запроса; без курсора пустой результат. */
    fun fetchQuery(count: Int): QueryResult {
        val c = queryCursor ?: return QueryResult(emptyList(), emptyList(), null, false)
        return try { readChunk(c, count) } catch (e: Throwable) { closeQuery(); throw e }
    }

    private fun gridColumns(rs: ResultSet): List<avianfire.GridColumn> {
        val meta = rs.metaData
        // таблица источника стирается: правка в окне запроса отладки не предлагается
        return (1..meta.columnCount).map { c -> avianfire.GridColumn.of(meta, c).let { g -> avianfire.GridColumn(g.label, g.sqlType, g.scale, g.notNull, g.typeText) } }
    }

    private fun open(rs: ResultSet, closer: AutoCloseable, chunk: Int): QueryResult {
        val grid = gridColumns(rs)
        val c = QueryCursor(rs, closer, grid.map { it.label }, grid)
        return try { readChunk(c, chunk, keep = true) } catch (e: Throwable) { runCatching { rs.close() }; runCatching { closer.close() }; throw e }
    }

    /** Читает до [count] строк; пока порция полная, курсор остаётся открытым (при [keep]) и становится текущим, иначе закрывается. */
    private fun readChunk(c: QueryCursor, count: Int, keep: Boolean = true): QueryResult {
        val rows = ArrayList<List<Any?>>()
        var more = false
        server {
            c.pending?.let { rows += it; c.pending = null }
            while (rows.size < count && c.rs.next()) rows += c.columns.indices.map { avianfire.ResultCursor.cell(c.rs.getObject(it + 1)) }
            // порция полная: смотрим на одну строку вперёд, чтобы не оставлять курсор открытым зря
            if (keep && rows.size >= count && c.rs.next()) { c.pending = c.columns.indices.map { avianfire.ResultCursor.cell(c.rs.getObject(it + 1)) }; more = true }
        }
        if (more) queryCursor = c else { if (queryCursor === c) queryCursor = null; if (keep) { runCatching { c.rs.close() }; runCatching { c.closer.close() } } }
        return QueryResult(c.columns, rows, null, more, c.grid)
    }

    private fun evalBool(cond: String, f: Frame): Boolean {
        val bound = bind(cond, f, bare = true)
        val sql = "SELECT CASE WHEN (${bound.sql}) THEN 1 ELSE 0 END FROM RDB\$DATABASE"
        return server {
            conn.prepareStatement(sql).use { ps ->
                bindParams(ps, bound.params)
                ps.executeQuery().use { rs -> rs.next() && rs.getInt(1) == 1 }
            }
        }
    }

    private fun runSql(s: Sql, f: Frame) {
        if (s.verb == "CALL") { eval(s.text, f, null); return }
        // простой `SELECT … INTO … FROM процедура(…)`: процедуру выполняет интерпретатор, в неё можно войти
        if (s.verb == "SELECT" && s.into.isNotEmpty()) procSource(s.text, f)?.let { return singleOverProcedure(s, it, f) }
        val bound = bind(s.text, f, bare = false)
        val select = s.verb == "SELECT" || s.verb == "WITH"
        server {
            conn.prepareStatement(bound.sql).use { ps ->
                bindParams(ps, bound.params)
                if (select && s.into.isNotEmpty()) {
                    ps.executeQuery().use { rs ->
                        if (rs.next()) {
                            s.into.forEachIndexed { i, name -> setVar(f, name, rs.getObject(i + 1)) }
                            if (rs.next()) throw SQLException("multiple rows in singleton select", "21000", 335544652)
                            f.rowCount = 1
                        } else {
                            f.rowCount = 0
                        }
                    }
                } else if (s.into.isNotEmpty()) {
                    val hasResult = ps.execute()
                    if (hasResult) ps.resultSet.use { rs ->
                        if (rs.next()) s.into.forEachIndexed { i, name -> setVar(f, name, rs.getObject(i + 1)) }
                    }
                    f.rowCount = ps.updateCount.takeIf { it >= 0 } ?: 1
                } else if (select) {
                    ps.executeQuery().use { rs -> var n = 0; while (rs.next()) n++; f.rowCount = n }
                } else {
                    f.rowCount = ps.executeUpdate()
                }
            }
        }
    }

    private fun openCursor(s: OpenCursor, f: Frame) {
        val c = f.cursors[normalizeName(s.name)] ?: throw UnsupportedPsql("cursor ${s.name} is not declared")
        c.close()
        val bound = bind(c.query ?: throw UnsupportedPsql("cursor ${s.name} has no query"), f, bare = false)
        c.ps = server { conn.prepareStatement(bound.sql) }
        bindParams(c.ps!!, bound.params)
        c.rs = server { c.ps!!.executeQuery() }
    }

    private fun fetchCursor(s: FetchCursor, f: Frame) {
        val c = f.cursors[normalizeName(s.name)] ?: throw UnsupportedPsql("cursor ${s.name} is not declared")
        val rs = c.rs ?: throw UnsupportedPsql("cursor ${s.name} is not open")
        if (server { rs.next() }) {
            c.row = rowMap(rs)
            s.into.forEachIndexed { i, name -> setVar(f, name, rs.getObject(i + 1)) }
            f.rowCount = 1
        } else {
            f.rowCount = 0
        }
    }

    // ---------- вызов процедур ----------

    private fun splitArgs(text: String): List<String> = splitTopLevel(text)

    /** Значения аргументов вызова по параметрам процедуры; недостающие берутся из значений по умолчанию. */
    /** Текст выражения аргумента [i] вызова: заданный в вызове или значение по умолчанию параметра; null, если его нет. */
    private fun argExpr(p: ProcParam, argTexts: List<String>, i: Int): String? = argTexts.getOrNull(i)
        ?: p.defaultSource?.trim()?.let { Regex("^(?:=|default)\\s*", RegexOption.IGNORE_CASE).replace(it, "") }

    private fun evalArgs(def: ProcDef, argTexts: List<String>, f: Frame, bare: Boolean = true): List<Any?> = def.inputs.mapIndexed { i, p ->
        val text = argExpr(p, argTexts, i) ?: throw UnsupportedPsql("${def.name}: argument ${p.name} is missing")
        eval(text, f, p.type, bare)
    }

    // ---------- вход в процедуру из запроса ----------

    /**
     * Вызов процедуры или функции в запросе оператора (`FROM p(…)`, `JOIN p(…)`, `f(…)` в выражении): [start]..[end) положение
     * в тексте процедуры кадра, [argTexts] тексты аргументов.
     */
    class ProbeCandidate(val name: String, val argTexts: List<String>, val start: Int, val end: Int, val isFunction: Boolean = false)

    /** Имена, про которые уже известно, что это не процедуры и не функции: на каждой остановке сервер о них не спрашивается. */
    private val notProcedures = HashSet<String>()
    private val notFunctions = HashSet<String>()

    /** Слова, за которыми стоит скобка, но это не функции пользователя: встроенные функции и ключевые слова. */
    private val builtinWords = setOf(
        "COALESCE", "COUNT", "SUM", "MIN", "MAX", "AVG", "CAST", "UPPER", "LOWER", "TRIM", "SUBSTRING", "IIF", "NULLIF", "EXTRACT", "EXISTS", "IN",
        "AND", "OR", "NOT", "ON", "WHERE", "SELECT", "VALUES", "INTO", "USING", "LIST", "REPLACE", "POSITION", "OVERLAY", "GEN_ID", "NEXT", "ROUND",
        "FLOOR", "CEIL", "CEILING", "ABS", "DATEADD", "DATEDIFF", "LPAD", "RPAD", "LEFT", "RIGHT", "MOD", "OVER", "CASE", "WHEN", "THEN", "ELSE",
        "ANY", "ALL", "SOME", "IF", "WHILE", "FOR", "CURSOR", "DECLARE", "VARIABLE", "DO", "EXECUTE", "OPEN", "CLOSE", "RETURN", "SUSPEND", "EXIT", "LEAVE", "AS", "BY", "ORDER", "GROUP", "HAVING", "UNION", "PLAN", "ROWS", "FIRST", "SKIP", "DISTINCT", "WITH", "FROM", "JOIN",
        "CHAR_LENGTH", "CHARACTER_LENGTH", "OCTET_LENGTH", "BIT_LENGTH", "LENGTH", "HASH", "REVERSE", "MAXVALUE", "MINVALUE", "RDB\$GET_CONTEXT",
        "RDB\$SET_CONTEXT", "BIN_AND", "BIN_OR", "BIN_XOR", "UUID_TO_CHAR", "CHAR_TO_UUID", "GEN_UUID", "LOG", "LN", "POWER", "SQRT", "SIGN", "TRUNC",
        "ROW_NUMBER", "RANK", "DENSE_RANK", "SET", "UPDATE", "INSERT", "DELETE", "MERGE", "MATCHING", "RETURNING", "BETWEEN", "LIKE", "CONTAINING", "STARTING",
    )

    /**
     * Процедуры и функции, которые вызывает запрос оператора [stmt] кадра [f] и в которые можно войти отдельно от запроса.
     * Простой `SELECT … FROM процедура(…)` сюда не входит: в него интерпретатор входит сам.
     */
    fun probeCandidates(stmt: Stmt, f: Frame): List<ProbeCandidate> {
        val source = f.proc.source
        val range = probeRange(stmt, f) ?: return emptyList()
        val (from, to) = range
        if (from < 0 || to > source.length || from >= to) return emptyList()
        // в выражениях PSQL (присваивание, условие, RETURN) функции с известными аргументами интерпретатор выполняет сам: берутся только вызовы внутри подзапросов
        val subselectOnly = stmt !is ForSelect && stmt !is Sql && stmt !is OpenCursor
        val base = from
        val toks = PsqlLexer.tokenize(source.substring(from, to)).filter { it.kind != TokKind.EOF }
        // внутри какого-то подзапроса (скобка, за которой SELECT или WITH) стоит токен
        val inSubselect = BooleanArray(toks.size)
        run {
            val stack = ArrayList<Boolean>()
            var open = 0
            for ((i, t) in toks.withIndex()) {
                if (t.isSym(')') && stack.isNotEmpty()) { if (stack.removeAt(stack.size - 1)) open-- }
                inSubselect[i] = open > 0
                if (t.isSym('(')) {
                    val sub = toks.getOrNull(i + 1)?.let { it.isWord("SELECT") || it.isWord("WITH") } == true
                    stack += sub
                    if (sub) open++
                }
            }
        }
        val found = ArrayList<ProbeCandidate>()
        for (i in 1 until toks.size - 1) {
            val t = toks[i]
            if ((t.kind != TokKind.WORD && t.kind != TokKind.QIDENT) || !toks[i + 1].isSym('(')) continue
            if (subselectOnly && !inSubselect[i]) continue
            val prev = toks[i - 1]
            if ((prev.isSym('.') || prev.isSym(':')) && prev.end == t.start) continue
            val key = normalizeName(t.text)
            var isFunction = false
            var ok = false
            if (prev.isWord("FROM") || prev.isWord("JOIN") || prev.isSym(',')) {
                if (f.subs[key]?.takeIf { !it.decl.isFunction } != null) ok = true
                else if (knownProcedures != null) ok = key in knownProcedures
                else if (key !in notProcedures) {
                    val callee = callee(t.text, f)
                    if (callee == null) notProcedures += key
                    else if (callee.def.outputs.isNotEmpty() && isSelectable(callee.def)) ok = true
                }
            }
            if (!ok && key !in builtinWords && key !in notFunctions) {
                val local = f.subs[key]?.takeIf { it.decl.isFunction }
                val known = if (knownFunctions != null) key in knownFunctions else functions(key) != null
                if (local != null || known) { ok = true; isFunction = true } else notFunctions += key
            }
            if (!ok) continue
            var depth = 0
            var close = -1
            for (j in i + 1 until toks.size) {
                if (toks[j].isSym('(')) depth++
                if (toks[j].isSym(')')) { depth--; if (depth == 0) { close = j; break } }
            }
            if (close < 0) continue
            val args = if (close > i + 2) source.substring(base + toks[i + 2].start, base + toks[close - 1].end) else ""
            found += ProbeCandidate(t.text, splitArgs(args), base + t.start, base + toks[close].end, isFunction)
        }
        return found
    }

    /**
     * Часть текста процедуры, где оператор [stmt] содержит запрос: весь оператор (`FOR SELECT`, SQL), правая часть присваивания, значение
     * `RETURN`, условие `IF`/`WHILE`, объявление курсора для `OPEN`; null, если у оператора запроса нет или он простой и интерпретатор входит в него сам.
     */
    private fun probeRange(stmt: Stmt, f: Frame): Pair<Int, Int>? {
        val source = f.proc.source
        val span = stmt.span
        if (span.start < 0 || span.end > source.length || span.start >= span.end) return null
        return when (stmt) {
            is ForSelect -> if (stmt.dynamic || procSource(stmt.query, f) != null) null else span.start to span.end
            is Sql -> if (stmt.verb == "CALL" || (stmt.verb == "SELECT" && stmt.into.isNotEmpty() && procSource(stmt.text, f) != null)) null else span.start to span.end
            is Assign, is Return, is If, is While -> {
                val toks = PsqlLexer.tokenize(source.substring(span.start, span.end)).filter { it.kind != TokKind.EOF }
                when (stmt) {
                    is Assign -> toks.indexOfFirst { it.isSym('=') }.takeIf { it >= 0 && it + 1 < toks.size }?.let { span.start + toks[it + 1].start to span.end }
                    is Return -> toks.indexOfFirst { it.isWord("RETURN") }.takeIf { it >= 0 && it + 1 < toks.size }?.let { span.start + toks[it + 1].start to span.end }
                    else -> {
                        // условие: скобки после IF или WHILE; дальше идут ветви и тело, их вызовы к этому оператору не относятся
                        val kw = toks.indexOfFirst { it.isWord(if (stmt is If) "IF" else "WHILE") }
                        val open = if (kw >= 0 && toks.getOrNull(kw + 1)?.isSym('(') == true) kw + 1 else -1
                        if (open < 0) null else {
                            var depth = 0
                            var close = -1
                            for (j in open until toks.size) {
                                if (toks[j].isSym('(')) depth++
                                if (toks[j].isSym(')')) { depth--; if (depth == 0) { close = j; break } }
                            }
                            if (close < 0) null else span.start + toks[open].start to span.start + toks[close].end
                        }
                    }
                }
            }
            is OpenCursor -> findCursorDecl(f.proc.body, normalizeName(stmt.name))?.span?.let { it.start to it.end }
            else -> null
        }
    }

    private fun findCursorDecl(block: Block, name: String): CursorDecl? {
        for (d in block.decls) {
            if (d is CursorDecl && normalizeName(d.name) == name) return d
        }
        fun walk(s: Stmt): CursorDecl? = when (s) {
            is Block -> findCursorDecl(s, name) ?: s.body.firstNotNullOfOrNull { walk(it) } ?: s.handlers.firstNotNullOfOrNull { walk(it.body) }
            is If -> walk(s.then) ?: s.otherwise?.let { walk(it) }
            is While -> walk(s.body)
            is ForSelect -> walk(s.body)
            is Autonomous -> walk(s.body)
            else -> null
        }
        return block.body.firstNotNullOfOrNull { walk(it) }
    }

    /** Процедура и значения аргументов для входа из запроса. */
    class ProbeTarget(val def: ProcDef, val scope: Map<String, LocalRoutine>?, val args: List<Any?>)

    private fun probeRoutine(candidate: ProbeCandidate, f: Frame): Pair<ProcDef, Map<String, LocalRoutine>?> {
        if (candidate.isFunction) {
            val key = normalizeName(candidate.name)
            f.subs[key]?.takeIf { it.decl.isFunction }?.let { return it.def to it.scope }
            return (functions(key) ?: throw UnsupportedPsql("${candidate.name} not found")) to null
        }
        val callee = callee(candidate.name, f) ?: throw UnsupportedPsql("${candidate.name} not found")
        return callee.def to callee.scope
    }

    /**
     * Готовит вход в [candidate]: значения аргументов берутся из [given] (их задал пользователь) или вычисляются только из
     * переменных (`:имя`) и выражений; если аргумент ссылается на столбец запроса, значения у него нет: [ProbeArgumentsException].
     */
    fun probeTarget(candidate: ProbeCandidate, f: Frame, given: List<Any?>? = null): ProbeTarget {
        val (def, scope) = probeRoutine(candidate, f)
        val args = given ?: try {
            evalArgs(def, candidate.argTexts, f, bare = false)
        } catch (e: PsqlError) {
            throw ProbeArgumentsException("${candidate.name}: arguments depend on query columns or cannot be evaluated: ${e.message?.lineSequence()?.firstOrNull() ?: ""}")
        }
        return ProbeTarget(def, scope, args)
    }

    /** Что известно об аргументах вызова: [values] по параметрам, [known] у каких значение вычислено (константа, переменная, выражение без столбцов). */
    class ProbePlan(val name: String, val isFunction: Boolean, val values: List<Any?>, val known: List<Boolean>)

    fun probePlan(candidate: ProbeCandidate, f: Frame): ProbePlan {
        val (def, _) = probeRoutine(candidate, f)
        val values = ArrayList<Any?>()
        val known = ArrayList<Boolean>()
        def.inputs.forEachIndexed { i, p ->
            val text = argExpr(p, candidate.argTexts, i)
            val value = try { text?.let { eval(it, f, p.type, bare = false) }.also { known += text != null } } catch (e: PsqlError) { known += false; null }
            values += value
        }
        return ProbePlan(def.label, candidate.isFunction, values, known)
    }

    // ---------- FOR SELECT … FROM процедура(…) ----------

    /** Запрос вида `SELECT столбцы FROM процедура(аргументы) [алиас]`: [columns] это пары (выходной параметр, подпись столбца). */
    private class ProcSource(val def: ProcDef, val scope: Map<String, LocalRoutine>?, val argTexts: List<String>, val columns: List<Pair<String, String>>)

    /**
     * Узнаёт простой запрос к выборочной процедуре, который можно выполнить без сервера: только столбцы процедуры (или `*`),
     * ни `WHERE`, ни `JOIN`, ни сортировки, ни выражений. Всё остальное выполняет сервер как обычный запрос.
     */
    private fun procSource(query: String, f: Frame): ProcSource? {
        val toks = PsqlLexer.tokenize(query).filter { it.kind != TokKind.EOF }
        if (toks.size < 5 || !toks[0].isWord("SELECT")) return null
        var depth = 0
        var from = -1
        for (i in 1 until toks.size) {
            val t = toks[i]
            if (t.isSym('(')) depth++
            if (t.isSym(')')) depth--
            if (depth == 0 && t.isWord("FROM")) { from = i; break }
        }
        if (from < 0 || toks.subList(1, from).any { it.isSym('(') || it.isSym(')') }) return null
        if (toks[1].isWord("FIRST") || toks[1].isWord("SKIP") || toks[1].isWord("DISTINCT") || toks[1].isWord("ALL")) return null
        val nameTok = toks.getOrNull(from + 1) ?: return null
        if ((nameTok.kind != TokKind.WORD && nameTok.kind != TokKind.QIDENT) || !(toks.getOrNull(from + 2)?.isSym('(') ?: false)) return null
        var d = 0
        var close = -1
        for (i in from + 2 until toks.size) {
            if (toks[i].isSym('(')) d++
            if (toks[i].isSym(')')) { d--; if (d == 0) { close = i; break } }
        }
        if (close < 0) return null
        val tail = toks.subList(close + 1, toks.size)
        val tailOk = when (tail.size) {
            0 -> true
            1 -> tail[0].kind == TokKind.WORD || tail[0].kind == TokKind.QIDENT
            2 -> tail[0].isWord("AS") && (tail[1].kind == TokKind.WORD || tail[1].kind == TokKind.QIDENT)
            else -> false
        }
        if (!tailOk || (tail.isNotEmpty() && listOf("WHERE", "JOIN", "LEFT", "RIGHT", "INNER", "FULL", "CROSS", "GROUP", "ORDER", "UNION", "HAVING", "PLAN", "ROWS", "WITH").any { tail[0].isWord(it) })) return null
        val callee = callee(nameTok.text, f) ?: return null
        val def = callee.def
        if (def.outputs.isEmpty() || !isSelectable(def)) return null
        val argsText = if (close > from + 3) query.substring(toks[from + 3].start, toks[close - 1].end) else ""
        // столбцы
        val items = ArrayList<List<Tok>>()
        var cur = ArrayList<Tok>()
        for (t in toks.subList(1, from)) { if (t.isSym(',')) { items += cur; cur = ArrayList() } else cur += t }
        items += cur
        val columns = ArrayList<Pair<String, String>>()
        for (item in items) {
            var parts = item
            var alias: String? = null
            if (parts.size >= 3 && parts[parts.size - 2].isWord("AS")) { alias = parts.last().text; parts = parts.subList(0, parts.size - 2) }
            else if (parts.size == 2 && parts[0].kind != TokKind.SYM && parts[1].kind != TokKind.SYM) { alias = parts.last().text; parts = parts.subList(0, 1) }
            val star = parts.size == 1 && parts[0].isSym('*') || parts.size == 3 && parts[1].isSym('.') && parts[2].isSym('*')
            if (star) { if (alias != null) return null; def.outputs.forEach { columns += it.name to it.name }; continue }
            val colTok = when {
                parts.size == 1 && (parts[0].kind == TokKind.WORD || parts[0].kind == TokKind.QIDENT) -> parts[0]
                parts.size == 3 && parts[1].isSym('.') && (parts[2].kind == TokKind.WORD || parts[2].kind == TokKind.QIDENT) -> parts[2]
                else -> return null
            }
            val output = normalizeName(colTok.text)
            if (def.outputs.none { it.name == output }) return null
            columns += output to normalizeName(alias ?: colTok.text)
        }
        return ProcSource(def, callee.scope, splitArgs(argsText), columns)
    }

    /**
     * `SELECT … INTO … FROM процедура(…)`: первая строка процедуры попадает в переменные, вторая это ошибка «multiple rows in singleton
     * select», как на сервере; если строк нет, переменные не меняются. Ошибка бросается уже после выхода из процедуры, чтобы её не перехватил
     * `WHEN` самой процедуры.
     */
    private fun singleOverProcedure(s: Sql, src: ProcSource, f: Frame) {
        val args = evalArgs(src.def, src.argTexts, f)
        var rows = 0
        var tooMany = false
        var first: List<Any?>? = null
        try {
            call(src.def, args, executable = false, parent = f, atomic = false, scope = src.scope) { out ->
                rows++
                if (rows == 1) {
                    first = src.columns.map { out[it.first] }
                    true
                } else {
                    tooMany = true
                    false
                }
            }
        } catch (_: RowConsumerDone) {
            // процедура остановлена, остаток строк не нужен
        }
        // при второй строке сервер переменные не трогает: значения присваиваются, только если строка одна
        if (tooMany) throw PsqlError(335544652, "21000", null, "multiple rows in singleton select")
        first?.let { values -> s.into.forEachIndexed { i, name -> if (i < values.size) setVar(f, name, values[i]) } }
        f.rowCount = minOf(rows, 1)
    }

    /** Цикл по строкам процедуры: она выполняется интерпретатором, тело цикла вызывается на каждый её `SUSPEND`. */
    private fun loopOverProcedure(s: ForSelect, src: ProcSource, f: Frame, onRow: (Map<String, Any?>) -> Boolean): Flow {
        val label = s.label?.let { normalizeName(it) }
        val cursorName = s.cursor?.let { normalizeName(it) }
        val cursor = cursorName?.let { CursorState(null).also { c -> f.cursors[it] = c } }
        val args = evalArgs(src.def, src.argTexts, f)
        var pending: Flow = Flow.Normal
        // Ошибка в теле цикла не должна попасть в WHEN самой процедуры: она приостановлена на SUSPEND и ошибку не видит
        var bodyError: PsqlError? = null
        try {
            try {
                call(src.def, args, executable = false, parent = f, atomic = false, scope = src.scope) { out ->
                    val values = src.columns.map { out[it.first] }
                    if (cursor != null) cursor.row = LinkedHashMap<String, Any?>().also { m -> src.columns.forEachIndexed { i, c -> m[c.second] = values[i] } }
                    s.into.forEachIndexed { i, name -> if (i < values.size) setVar(f, name, values[i]) }
                    try {
                        when (val flow = exec(s.body, f, onRow)) {
                            is Flow.Normal -> true
                            is Flow.Continue -> if (flow.label == null || flow.label == label) true else { pending = flow; false }
                            is Flow.Leave -> if (flow.label == null || flow.label == label) false else { pending = flow; false }
                            is Flow.Exit -> { pending = flow; false }
                        }
                    } catch (e: PsqlError) {
                        bodyError = e
                        false
                    }
                }
            } catch (_: RowConsumerDone) {
                // цикл закончился раньше процедуры (LEAVE, EXIT): остаток её строк не нужен
            }
        } finally {
            if (cursorName != null) f.cursors.remove(cursorName)
        }
        bodyError?.let { throw it }
        return pending
    }

    private fun callProcedure(s: ExecProcedure, f: Frame) {
        val callee = callee(s.name, f)
        val def = callee?.def
        val argTexts = splitArgs(s.args)
        if (def == null) {
            // Процедура недоступна для интерпретации: вызов целиком на сервере
            val bound = bind(s.args, f, bare = true)
            val sql = "EXECUTE PROCEDURE ${s.name}" + if (s.args.isBlank()) "" else " (${bound.sql})"
            server {
                conn.prepareStatement(sql).use { ps ->
                    bindParams(ps, bound.params)
                    if (ps.execute() && s.returning.isNotEmpty()) ps.resultSet.use { rs ->
                        if (rs.next()) s.returning.forEachIndexed { i, name -> setVar(f, name, rs.getObject(i + 1)) }
                    }
                }
            }
            return
        }
        val args = evalArgs(def, argTexts, f)
        val out = call(def, args, executable = true, parent = f, scope = callee.scope)
        s.returning.forEachIndexed { i, name -> def.outputs.getOrNull(i)?.let { setVar(f, name, out[it.name]) } }
    }

    // ---------- WHEN ----------

    private val gdsNames = mapOf(
        "UNIQUE_KEY_VIOLATION" to 335544665, "FOREIGN_KEY" to 335544466, "CHECK_CONSTRAINT" to 335544558, "NO_RECORD" to 335544345,
        "LOCK_CONFLICT" to 335544345, "DEADLOCK" to 335544336, "ARITH_EXCEPT" to 335544321, "STRING_TRUNCATION" to 335544914,
        "EXCEPTION_RAISED" to 335544517, "NO_DATA_FOUND" to 335544344, "TOO_MANY_ROWS" to 335544652, "STRING_TRUNC" to 335544914,
    )

    /** Подходит ли ошибка под список условий `WHEN`: ANY, SQLCODE, GDSCODE, SQLSTATE или имя исключения. */
    private fun matches(conditions: String, e: PsqlError): Boolean = splitArgs(conditions).any { c ->
        val words = c.trim().split(Regex("\\s+"), limit = 2)
        when (words[0].uppercase()) {
            "ANY" -> true
            "SQLSTATE" -> e.sqlState != null && e.sqlState == words.getOrNull(1)?.trim('\'')
            "GDSCODE" -> {
                val x = words.getOrNull(1)?.trim() ?: ""
                (x.toIntOrNull() ?: gdsNames[x.uppercase()]) == e.gdscode
            }
            "SQLCODE" -> false
            "EXCEPTION" -> e.exceptionName != null && e.exceptionName.equals(normalizeName(words.getOrNull(1)?.trim() ?: ""), true)
            else -> e.exceptionName != null && e.exceptionName.equals(normalizeName(words[0]), true)
        }
    }
}
