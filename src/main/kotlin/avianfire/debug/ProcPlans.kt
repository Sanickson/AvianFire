package avianfire.debug

import avianfire.Engine
import java.sql.Connection

/**
 * План одного запроса из тела процедуры. [classic] и [explained] пусты у операторов без плана (INSERT … VALUES),
 * [error] заполнен, если сервер не смог подготовить запрос.
 */
class StatementPlan(
    /** Строка начала оператора в тексте тела (с 1). */
    val line: Int,
    /** Вид оператора: `SELECT`, `FOR SELECT`, `CURSOR имя`, `INSERT`, … */
    val kind: String,
    /** Текст запроса; первая строка с тем отступом, с каким запрос стоит в исходнике (как в редакторе), остальные строки как были. */
    val sql: String,
    val classic: String?,
    val explained: String?,
    val error: String?,
)

/**
 * Планы запросов внутри процедуры или функции. Сервер отдаёт для вызова процедуры только «Procedure Scan» без внутренних
 * запросов, поэтому каждый запрос тела (SELECT, FOR SELECT, курсоры, INSERT, UPDATE, DELETE, MERGE) готовится отдельно:
 * переменные подставляются как `CAST(? AS тип)`, но не выполняются. Динамический SQL (`EXECUTE STATEMENT`) и вызовы
 * процедур без запроса планов не имеют.
 */
class ProcPlans(private val planner: (String) -> Pair<String, String>, private val resolveType: (String) -> String) {
    /** Исходный текст разбираемого объекта: по нему первой строке запроса возвращается отступ. */
    private var source = ""
    private val planned = setOf("SELECT", "WITH", "INSERT", "UPDATE", "DELETE", "MERGE")

    /** Планы всех запросов тела, включая тела локальных подпрограмм, по порядку в тексте. */
    fun collect(def: ProcDef): List<StatementPlan> {
        source = def.source
        val out = ArrayList<StatementPlan>()
        val scope = HashMap<String, Variable>()
        (def.inputs + def.outputs).forEach { scope[it.name] = Variable(it.name, it.type, null) }
        block(def.body, scope, out)
        return out
    }

    private fun block(b: Block, parent: Map<String, Variable>, out: MutableList<StatementPlan>) {
        val scope = HashMap(parent)
        for (d in b.decls) when (d) {
            is VarDecl -> scope[normalizeName(d.name)] = Variable(normalizeName(d.name), resolveType(d.type), null)
            is CursorDecl -> query(d.span.line, d.span.start, "CURSOR " + d.name, d.query, scope, out)
            is SubRoutineDecl -> {
                val inner = HashMap(scope)
                (d.inputs + d.outputs).forEach { inner[normalizeName(it.name)] = Variable(normalizeName(it.name), resolveType(it.type), null) }
                block(d.body, inner, out)
            }
        }
        b.body.forEach { stmt(it, scope, out) }
        b.handlers.forEach { stmt(it.body, scope, out) }
    }

    private fun stmt(s: Stmt, scope: Map<String, Variable>, out: MutableList<StatementPlan>) {
        when (s) {
            is Block -> block(s, scope, out)
            is If -> { stmt(s.then, scope, out); s.otherwise?.let { stmt(it, scope, out) } }
            is While -> stmt(s.body, scope, out)
            is ForSelect -> {
                if (!s.dynamic) query(s.span.line, s.span.start, "FOR SELECT", s.query, scope, out)
                stmt(s.body, scope, out)
            }
            is Sql -> if (s.verb.uppercase() in planned) query(s.span.line, s.span.start, s.verb.uppercase(), s.text, scope, out)
            is Autonomous -> stmt(s.body, scope, out)
            else -> Unit
        }
    }

    private fun bind(text: String, scope: Map<String, Variable>, bare: Boolean) =
        SqlBinder.bind(text, { scope[it] }, 0, { _, _ -> false to null }, bare).sql

    /** Отступ первой строки запроса [sql], найденного в исходнике от позиции [from]: всё, что стоит в строке левее него (`for`, `declare cursor`), заменяется пробелами. */
    private fun indentOf(sql: String, from: Int): String {
        val at = source.indexOf(sql, from.coerceIn(0, source.length))
        if (at < 0) return ""
        val before = source.substring(source.lastIndexOf('\n', at - 1) + 1, at)
        return before.map { if (it == '\t') it else ' ' }.joinToString("")
    }

    private fun query(line: Int, from: Int, kind: String, text: String, scope: Map<String, Variable>, out: MutableList<StatementPlan>) {
        val sql = text.trim()
        val shown = indentOf(sql, from) + sql
        var failure: Exception? = null
        // сначала только `:переменные`; если сервер не принял, то ещё и голые имена переменных (так тоже можно писать в PSQL)
        for (bare in listOf(false, true)) {
            try {
                val (classic, explained) = planner(bind(sql, scope, bare))
                out += StatementPlan(line, kind, shown, classic, explained, null)
                return
            } catch (e: Exception) {
                failure = failure ?: e
            }
        }
        out += StatementPlan(line, kind, shown, null, null, failure?.message?.lineSequence()?.firstOrNull { it.isNotBlank() } ?: failure.toString())
    }

    companion object {
        /** Планировщик на соединении: запрос готовится и закрывается без выполнения. */
        fun planner(c: Connection, engine: Engine): (String) -> Pair<String, String> = { sql ->
            c.prepareStatement(sql).use { ps -> engine.plan(ps) }
        }
    }
}
