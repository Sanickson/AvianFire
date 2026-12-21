package avianfire.debug

import java.sql.Connection
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue

/** Как продолжить после остановки. */
enum class StepMode { INTO, OVER, OUT, TO_CURSOR, CONTINUE }

/** Чем является переменная: входным параметром, выходным (или результатом триггера) или локальной переменной. */
enum class VarRole { INPUT, OUTPUT, LOCAL }

class VarView(val name: String, val type: String?, val value: Any?, val changed: Boolean, val role: VarRole = VarRole.LOCAL)

/** Кадр стека для показа: [line] с 1 в тексте [source] процедуры [procName]. */
class FrameView(
    val id: Int, val procName: String, val source: String, val line: Int, val depth: Int, val vars: List<VarView>,
    /** Выходные параметры процедуры и строки, которые она уже выдала на `SUSPEND`: «результат» кадра. */
    val resultColumns: List<String> = emptyList(), val resultRows: List<List<Any?>> = emptyList(),
    /** Подпись в стеке: у локальной подпрограммы `ПРОЦЕДУРА.ПОДПРОГРАММА`, [procName] у неё родительский. */
    val label: String = procName,
    /** Локальные подпрограммы, видимые в кадре (их можно вызвать отдельно). */
    val locals: List<LocalView> = emptyList(),
    /** Процедуры, в которые можно войти из запроса текущего оператора (только у самого вложенного кадра), по порядку в тексте. */
    val probes: List<ProbeView> = emptyList(),
)

/** Вызов процедуры в запросе оператора: [start]..[end) смещения в тексте [FrameView.source], [args] текст аргументов. */
class ProbeView(val name: String, val args: String, val start: Int, val end: Int, val isFunction: Boolean = false)

/** Локальная подпрограмма кадра для показа и вызова: параметры как в объявлении (тип текстом). */
class LocalView(val name: String, val isFunction: Boolean, val inputs: List<LocalParam>)

class LocalParam(val name: String, val type: String, val default: String?)

/** Состояние остановки: [frames] от самого вложенного к внешнему. */
class PauseInfo(
    val frames: List<FrameView>, val reason: PauseReason, val error: String? = null,
    /** Сколько обращений к серверу сделал интерпретатор с начала запуска и сколько миллисекунд они заняли. */
    val serverCalls: Int = 0, val serverMillis: Long = 0,
)

enum class PauseReason { START, STEP, BREAKPOINT, CURSOR, ERROR }

class DebugResult(val outputs: Map<String, Any?>?, val error: Throwable?, val stopped: Boolean, val rows: Int)

/** Итог вызова процедуры из остановленной сессии ([DebugSession.callProcedure]): строки выборочной процедуры или выходные параметры исполняемой. */
class CallResult(val procName: String, val columns: List<String>, val rows: List<List<Any?>>)

/** Что известно об аргументах входа из запроса ([DebugSession.probePlan]): [values] по параметрам, [known] у каких значение вычислено. */
class ProbePlanView(val name: String, val isFunction: Boolean, val values: List<Any?>, val known: List<Boolean>)

/** События сессии приходят из рабочего потока; интерфейс переносит их в свой поток сам. */
interface DebugListener {
    fun paused(info: PauseInfo)
    fun row(columns: List<String>, values: List<Any?>)
    fun finished(result: DebugResult)
    fun log(message: String)

    /** Значения переменных изменены пользователем при остановке: обновлённый снимок тех же кадров. */
    fun refreshed(info: PauseInfo) {}
}

/** Номера строк (с 1) всех операторов процедуры: на них можно ставить точки останова. */
fun statementLines(def: ProcDef): Set<Int> = statementLines(def.body)

fun statementLines(body: Block): Set<Int> {
    val lines = sortedSetOf<Int>()
    fun walk(s: Stmt) {
        if (s !is Block) lines += s.span.line
        when (s) {
            is Block -> { s.body.forEach { walk(it) }; s.handlers.forEach { walk(it.body) } }
            is If -> { walk(s.then); s.otherwise?.let { walk(it) } }
            is While -> walk(s.body)
            is ForSelect -> walk(s.body)
            is Autonomous -> walk(s.body)
            else -> {}
        }
    }
    fun walkDecls(b: Block) {
        for (d in b.decls) if (d is SubRoutineDecl) { walk(d.body); walkDecls(d.body) }
    }
    walk(body)
    walkDecls(body)
    return lines
}

/** Содержит ли процедура `SUSPEND`: тогда это выборочная процедура, иначе вызывается как исполняемая. */
fun isSelectable(def: ProcDef): Boolean {
    var found = false
    fun walk(s: Stmt) {
        when (s) {
            is Suspend -> found = true
            is Block -> { s.body.forEach { walk(it) }; s.handlers.forEach { walk(it.body) } }
            is If -> { walk(s.then); s.otherwise?.let { walk(it) } }
            is While -> walk(s.body)
            is ForSelect -> walk(s.body)
            is Autonomous -> walk(s.body)
            else -> {}
        }
    }
    walk(def.body)
    return found
}

/**
 * Один запуск процедуры под отладкой: интерпретатор работает в своём потоке и останавливается перед операторами по правилам
 * шага или на точках останова, пока интерфейс не пришлёт команду ([resume], [evaluate], [stop]). Транзакцией [conn] владеет вызывающий:
 * сессия её не фиксирует и не откатывает.
 */
class DebugSession(
    private val conn: Connection,
    private val def: ProcDef,
    private val loader: (String) -> ProcDef?,
    private val types: (String) -> String,
    private val args: List<Any?>,
    private val listener: DebugListener,
    val breakpoints: MutableSet<Pair<String, Int>> = ConcurrentHashMap.newKeySet(),
    private val stopAtStart: Boolean = true,
    private val connections: ConnectionProvider? = null,
    /** Хранимая функция по имени или null: вызовы таких функций в выражениях выполняются со входом в них. */
    private val functions: (String) -> ProcDef? = { null },
    /** Имена хранимых процедур и функций (верхний регистр) для поиска вызовов в запросах без обращений к серверу; null: спрашивать сервер. */
    private val knownProcedures: Set<String>? = null,
    private val knownFunctions: Set<String>? = null,
) : DebugHooks {
    private sealed class Command {
        class Resume(val mode: StepMode, val target: Pair<String, Int>?, val skip: Boolean = false) : Command()
        class Query(val sql: String, val frame: Int, val done: (Result<QueryResult>) -> Unit) : Command()
        class Fetch(val count: Int, val done: (Result<QueryResult>) -> Unit) : Command()
        object CloseQuery : Command()
        class SetVar(val frame: Int, val name: String, val text: String?, val done: (Result<Unit>) -> Unit) : Command()
        class Call(val name: String, val args: List<Any?>, val frame: Int, val done: (Result<CallResult>) -> Unit) : Command()
        class ProbePlan(val index: Int, val done: (Result<ProbePlanView>) -> Unit) : Command()
        class Probe(val index: Int, val args: List<Any?>?, val done: (Result<CallResult>) -> Unit) : Command()
        object Stop : Command()
    }

    private val commands = LinkedBlockingQueue<Command>()
    @Volatile private var stopRequested = false
    @Volatile var running = false
        private set
    private var mode = if (stopAtStart) StepMode.INTO else StepMode.CONTINUE
    private var baseDepth = 0
    private var target: Pair<String, Int>? = null
    private var first = true
    private val previous = IdentityHashMap<Frame, Map<String, String?>>()

    /** Значения переменных на прошлой остановке: от них считается, что изменилось на этой (в том числе правками пользователя). */
    private var pauseBaseline = IdentityHashMap<Frame, Map<String, String?>>()
    private var pausedFrames: List<Frame> = emptyList()
    private lateinit var interpreter: Interpreter
    private var thread: Thread? = null

    fun start() {
        check(thread == null) { "session already started" }
        running = true
        thread = Thread({ run() }, "avianfire-debug").apply { isDaemon = true; start() }
    }

    private fun run() {
        var rows = 0
        val result = try {
            interpreter = Interpreter(conn, ::load, types, this, connections, ::loadFunction, knownProcedures, knownFunctions)
            val columns = def.outputs.map { it.name }
            val out = interpreter.call(def, args, executable = !isSelectable(def)) { row ->
                rows++
                listener.row(columns, row.values.toList())
                true
            }
            DebugResult(out, null, false, rows)
        } catch (e: ExecutionStopped) {
            DebugResult(null, null, true, rows)
        } catch (e: Throwable) {
            DebugResult(null, e, false, rows)
        } finally {
            runCatching { interpreter.closeQuery() }
            running = false
        }
        listener.finished(result)
    }

    private fun load(name: String): ProcDef? = try {
        loader(name)
    } catch (e: PsqlParseException) {
        listener.log("$name: ${e.message}; debugging this procedure is not possible, it runs as a whole")
        null
    }

    private fun loadFunction(name: String): ProcDef? = try {
        functions(name)
    } catch (e: PsqlParseException) {
        listener.log("$name: ${e.message}; debugging this function is not possible, it runs as a whole")
        null
    }

    // ---------- команды из интерфейса ----------

    fun resume(mode: StepMode, targetProc: String? = null, targetLine: Int = 0) {
        commands.put(Command.Resume(mode, targetProc?.let { normalizeName(it) to targetLine }))
    }

    /**
     * Пропускает оператор, на котором стоит выполнение, целиком (составной вместе с телом и ветками): он не выполняется, переменные
     * не меняются, и остановка наступает на следующем операторе того же кадра. На остановке по ошибке: ошибка игнорируется, оператор считается выполненным.
     */
    fun skip() { commands.put(Command.Resume(StepMode.OVER, null, skip = true)) }

    /**
     * Запрос или выражение в кадре [frame] (0 это самый вложенный) в транзакции отладки; выполняется, пока сессия остановлена.
     * Изменения данных остаются в транзакции, как и сделанные самой процедурой.
     */
    fun query(sql: String, frame: Int, done: (Result<QueryResult>) -> Unit) { commands.put(Command.Query(sql, frame, done)) }

    /** Следующая порция строк запроса, если курсор ещё открыт; только пока сессия остановлена. */
    fun fetchQuery(count: Int, done: (Result<QueryResult>) -> Unit) { commands.put(Command.Fetch(count, done)) }

    /** Закрывает курсор запроса, не дочитывая («Остановить чтение»). */
    fun closeQuery() { commands.put(Command.CloseQuery) }

    /** Меняет значение переменной в кадре [frame] (0 самый вложенный); `text` null это NULL. Только пока сессия остановлена. */
    fun setVariable(frame: Int, name: String, text: String?, done: (Result<Unit>) -> Unit) { commands.put(Command.SetVar(frame, name, text, done)) }

    /**
     * Вызывает процедуру или функцию [name] под отладкой поверх остановки (локальную подпрограмму кадра [frame] (0 самый вложенный),
     * иначе хранимую процедуру, иначе хранимую функцию): новым кадром над текущим стеком, в транзакции сессии, с остановкой
     * на первом операторе (иначе после ввода параметров вызов выполнился бы целиком). Те же шаги и точки останова. Как и при входе
     * из запроса (F7), всё сделанное вызовом откатывается к точке сохранения: это просмотр работы подпрограммы, а не часть
     * выполнения отлаживаемой процедуры, и он не должен менять данные, на которых идёт отладка (генераторы не откатываются).
     * Когда вызов закончился, сессия снова стоит там, где остановилась. Только пока сессия остановлена; [done] вызывается из
     * рабочего потока.
     */
    fun callProcedure(name: String, args: List<Any?>, frame: Int = 0, done: (Result<CallResult>) -> Unit) {
        commands.put(Command.Call(name, args, frame, done))
    }

    /**
     * Входит в процедуру [index] из запроса текущего оператора ([FrameView.probes] самого вложенного кадра): аргументы вычисляются из
     * переменных, процедура выполняется под отладкой, как при [callProcedure], а потом всё сделанное ею откатывается к точке
     * сохранения, чтобы сам запрос потом выполнился на сервере один раз на прежних данных. Генераторы и внешние соединения
     * откату не подлежат. Сессия остаётся на этом операторе. Если [args] нет, значения вычисляются из переменных; когда это невозможно (столбцы
     * запроса в аргументах), результат это [ProbeArgumentsException]: интерфейс спрашивает значения и вызывает снова с [args].
     */
    /** Какие аргументы входа [index] известны (константы, переменные, выражения без столбцов запроса), а какие нет. Только пока сессия остановлена. */
    fun probePlan(index: Int, done: (Result<ProbePlanView>) -> Unit) { commands.put(Command.ProbePlan(index, done)) }

    fun probe(index: Int, args: List<Any?>? = null, done: (Result<CallResult>) -> Unit) {
        commands.put(Command.Probe(index, args, done))
    }

    fun stop() {
        stopRequested = true
        commands.put(Command.Stop)
    }

    // ---------- DebugHooks (рабочий поток) ----------

    override fun before(frame: Frame, stmt: Stmt): Boolean {
        if (stopRequested) throw ExecutionStopped()
        val line = stmt.span.line
        val here = normalizeName(frame.proc.name) to line
        val startPause = first && stopAtStart
        first = false
        val reason = when {
            startPause -> PauseReason.START
            here in breakpoints -> PauseReason.BREAKPOINT
            mode == StepMode.INTO -> PauseReason.STEP
            mode == StepMode.OVER && frame.depth <= baseDepth -> PauseReason.STEP
            mode == StepMode.OUT && frame.depth < baseDepth -> PauseReason.STEP
            mode == StepMode.TO_CURSOR && target == here -> PauseReason.CURSOR
            else -> null
        }
        if (reason == null) return false
        skipRequested = false
        pause(frame, reason)
        return skipRequested.also { skipRequested = false }
    }

    /** Выставляется командой пропуска из остановки и читается в [before] сразу после возврата из [pause]. */
    private var skipRequested = false

    private val noted = HashSet<String>()

    /** Пояснения о расхождениях с сервером: каждое один раз за запуск, в «Сообщения». */
    override fun note(kind: String) {
        if (noted.add(kind)) listener.log(avianfire.t("debug.note.$kind"))
    }

    override fun uncaught(frame: Frame, error: PsqlError): Boolean {
        if (stopRequested) throw ExecutionStopped()
        skipRequested = false
        pause(frame, PauseReason.ERROR, error.message)
        return skipRequested.also { skipRequested = false }
    }

    private fun pause(frame: Frame, reason: PauseReason, error: String? = null) {
        val chain = generateSequence(frame) { it.parent }.toList()
        pausedFrames = chain
        pauseBaseline = IdentityHashMap(previous)
        listener.paused(PauseInfo(chain.map { view(it, pauseBaseline, update = true, probes = it === frame) }, reason, error, interpreter.serverCalls, interpreter.serverNanos / 1_000_000))
        while (true) {
            when (val c = commands.take()) {
                is Command.Resume -> {
                    interpreter.closeQuery()
                    mode = c.mode
                    baseDepth = frame.depth
                    target = c.target
                    skipRequested = c.skip
                    return
                }
                is Command.Query -> c.done(runCatching { interpreter.query(c.sql, pausedFrames.getOrElse(c.frame) { frame }, avianfire.SettingsStore.current.fetchChunk) })
                is Command.Fetch -> c.done(runCatching { interpreter.fetchQuery(c.count) })
                is Command.CloseQuery -> interpreter.closeQuery()
                is Command.SetVar -> {
                    interpreter.closeQuery()
                    val result = runCatching { interpreter.setVariable(pausedFrames.getOrElse(c.frame) { frame }, c.name, c.text) }
                    if (result.isSuccess) listener.refreshed(PauseInfo(pausedFrames.map { view(it, pauseBaseline, update = false, probes = it === frame) }, reason, error, interpreter.serverCalls, interpreter.serverNanos / 1_000_000))
                    c.done(result)
                }
                is Command.Call -> runCall(c, frame, reason, error)
                is Command.Probe -> runProbe(c, frame, reason, error)
                is Command.ProbePlan -> c.done(runCatching {
                    val stmt = frame.current ?: throw IllegalStateException("no current statement")
                    val candidate = interpreter.probeCandidates(stmt, frame).getOrNull(c.index) ?: throw IllegalStateException("no call at index ${c.index}")
                    interpreter.probePlan(candidate, frame).let { ProbePlanView(candidate.name, it.isFunction, it.values, it.known) }
                })
                is Command.Stop -> throw ExecutionStopped()
            }
        }
    }

    /** Вызов процедуры из остановки (рабочий поток): состояние остановки сохраняется и возвращается после вызова. */
    private fun runCall(c: Command.Call, frame: Frame, reason: PauseReason, error: String?) =
        runNested(frame, reason, error, c.done, rollback = true) {
            val key = normalizeName(c.name)
            val local = pausedFrames.getOrElse(c.frame) { frame }.subs[key]
            val def = local?.def ?: load(key) ?: loadFunction(key) ?: throw IllegalStateException("${c.name} not found or cannot be parsed")
            Nested(def, c.args, local?.scope, local?.decl?.name)
        }

    /** Вход в процедуру из запроса оператора, на котором стоит [frame]: после неё изменения откатываются к точке сохранения. */
    private fun runProbe(c: Command.Probe, frame: Frame, reason: PauseReason, error: String?) =
        runNested(frame, reason, error, c.done, rollback = true) {
            val stmt = frame.current ?: throw IllegalStateException("no current statement")
            val candidate = interpreter.probeCandidates(stmt, frame).getOrNull(c.index) ?: throw IllegalStateException("no procedure call at index ${c.index}")
            val target = interpreter.probeTarget(candidate, frame, c.args)
            Nested(target.def, target.args, target.scope, null)
        }

    private class Nested(val def: ProcDef, val args: List<Any?>, val scope: Map<String, LocalRoutine>?, val localName: String?)

    private fun runNested(frame: Frame, reason: PauseReason, error: String?, done: (Result<CallResult>) -> Unit, rollback: Boolean, prepare: () -> Nested) {
        interpreter.closeQuery()
        val savedFrames = pausedFrames
        val savedBaseline = pauseBaseline
        val savedMode = mode
        val savedBase = baseDepth
        val savedTarget = target
        var outcome: Result<CallResult>
        var savepoint: java.sql.Savepoint? = null
        try {
            val n = prepare()
            val def = n.def
            if (rollback) savepoint = conn.setSavepoint()
            mode = StepMode.INTO
            baseDepth = frame.depth
            target = null
            val rows = ArrayList<List<Any?>>()
            val selectable = isSelectable(def)
            val out = interpreter.call(def, n.args, executable = !selectable, parent = frame, isolated = true, scope = n.scope) { row -> rows += row.values.toList(); true }
            if (!selectable && out.isNotEmpty()) rows.add(out.values.toList())
            outcome = Result.success(CallResult(n.localName ?: def.name, if (selectable) def.outputs.map { it.name } else out.keys.toList(), rows))
        } catch (e: ExecutionStopped) {
            throw e
        } catch (e: Exception) {
            outcome = Result.failure(e)
        }
        savepoint?.let { sp ->
            try { conn.rollback(sp) } catch (e: Exception) { listener.log("rollback to savepoint failed: ${e.message}") }
        }
        pausedFrames = savedFrames
        pauseBaseline = savedBaseline
        mode = savedMode
        baseDepth = savedBase
        target = savedTarget
        done(outcome)
        listener.paused(PauseInfo(savedFrames.map { view(it, savedBaseline, update = false, probes = it === savedFrames.firstOrNull()) }, reason, error, interpreter.serverCalls, interpreter.serverNanos / 1_000_000))
    }

    private fun view(f: Frame, baseline: Map<Frame, Map<String, String?>>, update: Boolean, probes: Boolean = false): FrameView {
        val before = baseline[f]
        val vars = f.vars.values.map { v ->
            val text = v.value?.toString()
            val role = when {
                f.proc.inputs.any { it.name == v.name } -> VarRole.INPUT
                f.proc.outputs.any { it.name == v.name } || v.name in f.proc.extraResults -> VarRole.OUTPUT
                else -> VarRole.LOCAL
            }
            VarView(v.name, v.type, v.value, before != null && before[v.name] != text, role)
        }
        if (update) previous[f] = f.vars.values.associate { it.name to it.value?.toString() }
        return FrameView(f.id, f.proc.name, f.proc.source, f.current?.span?.line ?: 0, f.depth, vars, f.proc.outputs.map { it.name } + f.proc.extraResults, ArrayList(f.emitted), f.proc.label,
            f.subs.values.map { r -> LocalView(r.decl.name, r.decl.isFunction, r.decl.inputs.map { LocalParam(it.name, it.type, it.default) }) },
            if (probes) probeViews(f) else emptyList())
    }

    private fun probeViews(f: Frame): List<ProbeView> {
        val stmt = f.current ?: return emptyList()
        return try {
            interpreter.probeCandidates(stmt, f).map { ProbeView(it.name, it.argTexts.joinToString(", ") { a -> a.trim() }, it.start, it.end, it.isFunction) }
        } catch (e: Exception) {
            emptyList()
        }
    }
}
