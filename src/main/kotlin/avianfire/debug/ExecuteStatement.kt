package avianfire.debug

import java.sql.Connection

/** Параметр `EXECUTE STATEMENT`: [name] null у позиционного (`?` в тексте), иначе именованный (`:имя` в тексте). */
class ExecParam(val name: String?, val expr: String)

/**
 * Разобранный оператор `EXECUTE STATEMENT текст [(параметры)] [WITH AUTONOMOUS TRANSACTION] [ON EXTERNAL источник]
 * [AS USER имя] [PASSWORD пароль] [ROLE роль]`: тексты выражений, которые вычисляются при выполнении.
 */
class ExecStatementSpec(
    val sql: String, val params: List<ExecParam>, val autonomous: Boolean,
    val external: String?, val user: String?, val password: String?, val role: String?,
)

/**
 * Соединения, которых у интерпретатора нет: независимая транзакция и внешняя база. Внешние соединения ведут себя как на сервере:
 * по умолчанию (`COMMON TRANSACTION`) все вызовы к одному источнику и тем же учётным данным используют одно соединение
 * и одну внешнюю транзакцию, которая фиксируется или откатывается вместе с отлаживаемой ([commit], [rollback]).
 * `WITH AUTONOMOUS TRANSACTION` открывает отдельное соединение и фиксирует сразу; его закрывает вызывающий.
 */
interface ConnectionProvider {
    /** Новое соединение с той же базой (автокоммит): для `WITH AUTONOMOUS TRANSACTION` без внешнего источника. Закрывает вызывающий. */
    fun autonomous(): Connection

    /**
     * Соединение с базой [source] (`сервер/порт:путь`, путь или пусто: та же база) под пользователем [user]. Общее (транзакция
     * открыта, закрывать нельзя) или, при [autonomous], отдельное с автокоммитом (закрывает вызывающий).
     */
    fun external(source: String, user: String?, password: String?, role: String?, autonomous: Boolean): Connection

    /** Фиксирует и откатывает внешние транзакции общих соединений; [close] закрывает их. */
    fun commit()
    fun rollback()
    fun close()
}

/** Адрес внешней базы из текста `ON EXTERNAL`. */
class ExternalSource(val host: String, val port: Int, val path: String) {
    companion object {
        /** Разбирает `сервер:путь`, `сервер/порт:путь`, `inet://сервер:порт/путь` или просто путь на сервере [defaultHost]; пусто даёт null (та же база). */
        fun parse(source: String, defaultHost: String, defaultPort: Int): ExternalSource? {
            val s = source.trim()
            if (s.isEmpty()) return null
            if (s.startsWith("inet://", true)) {
                val rest = s.substring(7)
                val slash = rest.indexOf('/')
                val hostPort = if (slash < 0) rest else rest.substring(0, slash)
                val path = if (slash < 0) "" else rest.substring(slash + 1)
                return ExternalSource(hostPort.substringBefore(':'), hostPort.substringAfter(':', "").toIntOrNull() ?: defaultPort, path)
            }
            val m = Regex("^\\[?([^\\]/:\\\\]+)]?(?:/(\\d+))?:(.+)$").find(s)
            if (m != null) {
                val host = m.groupValues[1]
                val path = m.groupValues[3]
                // `C:\base.fdb` это диск Windows, а не сервер C
                if (!(host.length == 1 && (path.startsWith("\\") || path.startsWith("/")))) {
                    return ExternalSource(host, m.groupValues[2].toIntOrNull() ?: defaultPort, path)
                }
            }
            return ExternalSource(defaultHost, defaultPort, s)
        }
    }
}

/** Делит текст по запятым верхнего уровня (вне скобок и строк). */
internal fun splitTopLevel(text: String): List<String> {
    if (text.isBlank()) return emptyList()
    val parts = ArrayList<String>()
    var depth = 0
    var start = 0
    for (t in PsqlLexer.tokenize(text)) {
        when {
            t.isSym('(') -> depth++
            t.isSym(')') -> depth--
            t.isSym(',') && depth == 0 -> { parts += text.substring(start, t.start); start = t.end }
        }
    }
    parts += text.substring(start)
    return parts.map { it.trim() }
}

object ExecuteStatementParser {
    private val namedParam = Regex("^([\\p{L}\\p{N}_$]+|\"[^\"]+\")\\s*:=\\s*(.*)$", RegexOption.DOT_MATCHES_ALL)

    fun parse(text: String): ExecStatementSpec {
        val toks = PsqlLexer.tokenize(text).filter { it.kind != TokKind.EOF }
        var i = 0
        fun fail(message: String): Nothing = throw PsqlParseException(message, toks.getOrNull(i)?.start ?: text.length)
        if (toks.size < 3 || !toks[0].isWord("EXECUTE") || !toks[1].isWord("STATEMENT")) fail("not an EXECUTE STATEMENT")
        i = 2

        /** Сопоставляет `(` на позиции [open] с `)`. */
        fun close(open: Int): Int {
            var d = 0
            for (j in open until toks.size) {
                if (toks[j].isSym('(')) d++
                if (toks[j].isSym(')')) { d--; if (d == 0) return j }
            }
            fail("unbalanced parentheses")
        }

        /** Начинается ли на лексеме [j] один из параметров после текста запроса. */
        fun optionAt(j: Int): Boolean {
            val t = toks[j]
            return t.isWord("WITH") || t.isWord("PASSWORD") || t.isWord("ROLE") ||
                (t.isWord("ON") && toks.getOrNull(j + 1)?.isWord("EXTERNAL") == true) ||
                (t.isWord("AS") && toks.getOrNull(j + 1)?.isWord("USER") == true)
        }

        /** Выражение с лексемы [from] до следующего параметра или конца; возвращает текст и позицию после него. */
        fun expressionFrom(from: Int): Pair<String, Int> {
            var depth = 0
            var j = from
            while (j < toks.size) {
                val t = toks[j]
                if (t.isSym('(')) depth++
                if (t.isSym(')')) depth--
                if (depth == 0 && j > from && optionAt(j)) break
                j++
            }
            if (j == from) fail("expression expected")
            return text.substring(toks[from].start, toks[j - 1].end) to j
        }

        // текст запроса: в скобках или выражение до параметров
        val sql: String
        if (toks.getOrNull(i)?.isSym('(') == true) {
            val c = close(i)
            sql = text.substring(toks[i].end, toks[c].start).trim()
            i = c + 1
        } else {
            val (expr, next) = expressionFrom(i)
            sql = expr
            i = next
        }
        if (sql.isEmpty()) fail("statement text expected")

        // параметры
        var params = emptyList<ExecParam>()
        if (toks.getOrNull(i)?.isSym('(') == true) {
            val c = close(i)
            val inner = text.substring(toks[i].end, toks[c].start)
            params = splitTopLevel(inner).map { piece ->
                val m = namedParam.find(piece)
                if (m != null) ExecParam(m.groupValues[1], m.groupValues[2].trim()) else ExecParam(null, piece)
            }
            i = c + 1
        }

        var autonomous = false
        var external: String? = null
        var user: String? = null
        var password: String? = null
        var role: String? = null
        while (i < toks.size) {
            val t = toks[i]
            when {
                t.isWord("WITH") -> {
                    // WITH AUTONOMOUS TRANSACTION | WITH COMMON TRANSACTION | WITH CALLER PRIVILEGES
                    if (toks.getOrNull(i + 1)?.isWord("AUTONOMOUS") == true) autonomous = true
                    i += 3
                }
                t.isWord("ON") -> {
                    i += 2 // ON EXTERNAL
                    if (toks.getOrNull(i)?.isWord("DATA") == true) i += 2 // DATA SOURCE
                    val (e, next) = expressionFrom(i); external = e; i = next
                }
                t.isWord("AS") -> { i += 2; val (e, next) = expressionFrom(i); user = e; i = next }
                t.isWord("PASSWORD") -> { i++; val (e, next) = expressionFrom(i); password = e; i = next }
                t.isWord("ROLE") -> { i++; val (e, next) = expressionFrom(i); role = e; i = next }
                else -> fail("unexpected '${t.text}' in EXECUTE STATEMENT")
            }
        }
        return ExecStatementSpec(sql, params, autonomous, external, user, password, role)
    }
}
