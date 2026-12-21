package avianfire.debug

/**
 * Разбор тела процедуры (текст после `AS`: объявления и `BEGIN … END`) в дерево операторов для отладчика.
 * SQL-запросы и выражения остаются текстом: их выполняет сервер. Разбирается только структура PSQL.
 */
class PsqlParser private constructor(private val src: String) {
    private val toks = PsqlLexer.tokenize(src)
    private var p = 0
    private val lineStarts = ArrayList<Int>().also { l -> l += 0; src.forEachIndexed { i, c -> if (c == '\n') l += i + 1 } }

    companion object {
        /** Разбирает тело; при ошибке бросает [PsqlParseException]. */
        fun parse(source: String): Block = PsqlParser(source).routine()

        private val sqlVerbs = setOf("SELECT", "WITH", "INSERT", "UPDATE", "DELETE", "MERGE")
    }

    // ---------- базовые операции ----------

    private fun peek(k: Int = 0) = toks[minOf(p + k, toks.size - 1)]

    private fun next(): Tok = toks[p].also { if (p < toks.size - 1) p++ }

    private fun fail(message: String): Nothing = throw PsqlParseException(message, peek().start)

    private fun line(offset: Int): Int {
        var lo = 0
        var hi = lineStarts.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (lineStarts[mid] <= offset) lo = mid else hi = mid - 1
        }
        return lo + 1
    }

    /** Диапазон от лексемы с индексом [from] до последней съеденной. */
    private fun spanFrom(from: Int): Span {
        val start = toks[from].start
        val end = if (p > from) toks[p - 1].end else start
        return Span(start, end, line(start))
    }

    private fun text(from: Int, to: Int): String = if (to <= from) "" else src.substring(toks[from].start, toks[to - 1].end).trim()

    private fun expectWord(w: String): Tok = if (peek().isWord(w)) next() else fail("expected $w, found '${peek().text}'")

    private fun expectSym(c: Char): Tok = if (peek().isSym(c)) next() else fail("expected '$c', found '${peek().text}'")

    private fun skipSemicolons() { while (peek().isSym(';')) next() }

    /**
     * Индекс первой лексемы от [from], на которой [stop] верно вне скобок и вне `CASE … END`. Позиция [p] не меняется.
     * Конец блока `END` считается концом оператора, только когда это не конец `CASE`.
     */
    private fun findTop(from: Int, stop: (Tok) -> Boolean): Int {
        var depth = 0
        var cases = 0
        var i = from
        while (i < toks.size) {
            val t = toks[i]
            if (t.kind == TokKind.EOF) return i
            if (depth <= 0 && cases == 0 && stop(t)) return i
            when {
                t.isSym('(') -> depth++
                t.isSym(')') -> depth--
                t.isWord("CASE") -> cases++
                t.isWord("END") && cases > 0 -> cases--
            }
            i++
        }
        return i
    }

    private fun endOfStatement(from: Int) = findTop(from) { it.isSym(';') || it.isWord("END") }

    /** Сопоставляет `(` на позиции [open] с `)`; возвращает индекс закрывающей. */
    private fun matchParen(open: Int): Int {
        var depth = 0
        var i = open
        while (i < toks.size && toks[i].kind != TokKind.EOF) {
            if (toks[i].isSym('(')) depth++
            if (toks[i].isSym(')')) { depth--; if (depth == 0) return i }
            i++
        }
        fail("unbalanced parentheses")
    }

    private fun isName(t: Tok) = t.kind == TokKind.WORD || t.kind == TokKind.QIDENT

    /** Имена переменных из диапазона (`:a, :b`, возможно в скобках). */
    private fun variables(from: Int, to: Int): List<String> {
        val result = ArrayList<String>()
        var i = from
        while (i < to) {
            val t = toks[i]
            if (isName(t)) {
                var name = t.text
                while (i + 2 < to && toks[i + 1].isSym('.') && isName(toks[i + 2])) { name += "." + toks[i + 2].text; i += 2 }
                result += name
            }
            i++
        }
        return result
    }

    /**
     * Вынимает `INTO переменные` из диапазона [from, to). Для SELECT и WITH это первое `INTO` вне скобок, для остальных
     * запросов `INTO` после RETURNING. Возвращает текст запроса без INTO и список переменных.
     */
    private fun extractInto(from: Int, to: Int, selectLike: Boolean): Pair<String, List<String>> {
        var returningSeen = selectLike
        var depth = 0
        var cases = 0
        var i = from
        while (i < to) {
            val t = toks[i]
            when {
                t.isSym('(') -> depth++
                t.isSym(')') -> depth--
                t.isWord("CASE") -> cases++
                t.isWord("END") && cases > 0 -> cases--
                depth == 0 && cases == 0 && t.isWord("RETURNING") -> returningSeen = true
                depth == 0 && cases == 0 && returningSeen && t.isWord("INTO") -> {
                    var j = i + 1
                    while (j < to) {
                        if (toks[j].isSym(':')) j++
                        if (j < to && isName(toks[j])) {
                            j++
                            while (j + 1 < to && toks[j].isSym('.') && isName(toks[j + 1])) j += 2
                        } else break
                        if (j < to && toks[j].isSym(',')) j++ else break
                    }
                    val vars = variables(i + 1, j)
                    val before = if (i > from) src.substring(toks[from].start, toks[i - 1].end) else ""
                    val after = if (j < to) src.substring(toks[j].start, toks[to - 1].end) else ""
                    return (before + " " + after).trim() to vars
                }
            }
            i++
        }
        return text(from, to) to emptyList()
    }

    // ---------- объявления и блоки ----------

    private fun routine(): Block {
        val start = p
        val decls = parseDecls()
        if (!peek().isWord("BEGIN")) fail("expected BEGIN, found '${peek().text}'")
        next()
        val block = blockAfterBegin(start, decls)
        skipSemicolons()
        if (peek().kind != TokKind.EOF) fail("unexpected text after END: '${peek().text}'")
        return block
    }

    private fun parseDecls(): List<Decl> {
        val decls = ArrayList<Decl>()
        while (peek().isWord("DECLARE")) decls += declaration()
        return decls
    }

    private fun declaration(): Decl {
        val start = p
        expectWord("DECLARE")
        if (peek().isWord("PROCEDURE") || peek().isWord("FUNCTION")) return subRoutine(start)
        if (peek().isWord("VARIABLE")) next()
        if (!isName(peek())) fail("expected a name after DECLARE")
        val name = next().text
        while (peek().isWord("SCROLL") || peek().isWord("NO")) next()
        if (peek().isWord("CURSOR")) {
            next()
            expectWord("FOR")
            if (!peek().isSym('(')) fail("expected ( after CURSOR FOR")
            val close = matchParen(p)
            val query = text(p + 1, close)
            p = close + 1
            expectSym(';')
            return CursorDecl(spanFrom(start), name, query)
        }
        val end = findTop(p) { it.isSym(';') }
        val eq = findTop(p) { it.isSym('=') || it.isWord("DEFAULT") || it.isSym(';') }
        val typeEnd = if (eq < end) eq else end
        val type = text(p, typeEnd)
        val default = if (eq < end) text(eq + 1, end) else null
        if (type.isEmpty()) fail("variable '$name' without a type")
        p = end
        expectSym(';')
        return VarDecl(spanFrom(start), name, type, default)
    }

    /**
     * `DECLARE PROCEDURE/FUNCTION имя [(параметры)] [RETURNS …] AS объявления BEGIN … END`; вызывается после `DECLARE`. Тело разбирается
     * как у обычной процедуры (вместе со вложенными подпрограммами), номера строк остаются от начала всего текста.
     */
    private fun subRoutine(start: Int): Decl {
        val isFunction = next().isWord("FUNCTION")
        if (!isName(peek())) fail("expected a routine name after DECLARE ${if (isFunction) "FUNCTION" else "PROCEDURE"}")
        val name = next().text
        var inputs = emptyList<ParamDecl>()
        var outputs = emptyList<ParamDecl>()
        var returnType: String? = null
        if (peek().isSym('(')) {
            val close = matchParen(p)
            inputs = paramList(p + 1, close)
            p = close + 1
        }
        if (peek().isWord("RETURNS")) {
            next()
            if (isFunction) {
                val asAt = findTop(p) { it.isWord("AS") }
                returnType = text(p, asAt).replace(Regex("\\s+DETERMINISTIC\\s*$", RegexOption.IGNORE_CASE), "").replace(Regex("\\s+NOT\\s+NULL\\s*$", RegexOption.IGNORE_CASE), "").trim()
                if (returnType.isEmpty()) fail("local function $name has no result type")
                p = asAt
            } else {
                if (!peek().isSym('(')) fail("expected ( after RETURNS")
                val close = matchParen(p)
                outputs = paramList(p + 1, close)
                p = close + 1
            }
        }
        if (peek().isWord("DETERMINISTIC")) next()
        if (peek().isSym(';')) fail("forward declaration of local routine $name is not supported")
        expectWord("AS")
        val bodyStart = p
        val decls = parseDecls()
        if (!peek().isWord("BEGIN")) fail("expected BEGIN in local routine $name, found '${peek().text}'")
        next()
        val body = blockAfterBegin(bodyStart, decls)
        if (peek().isSym(';')) next()
        return SubRoutineDecl(spanFrom(start), isFunction, name, inputs, outputs, returnType, body)
    }

    /** Параметры из диапазона лексем [from, to) внутри скобок: `имя тип [NOT NULL] [= умолчание]`, через запятую. */
    private fun paramList(from: Int, to: Int): List<ParamDecl> {
        val result = ArrayList<ParamDecl>()
        var i = from
        while (i < to) {
            val end = minOf(findTop(i) { it.isSym(',') }, to)
            if (!isName(toks[i])) fail("expected a parameter name, found '${toks[i].text}'")
            val name = toks[i].text
            val eq = minOf(findTop(i + 1) { it.isSym('=') || it.isWord("DEFAULT") }, end)
            val type = text(i + 1, eq).replace(Regex("\\s+NOT\\s+NULL\\s*$", RegexOption.IGNORE_CASE), "").trim()
            if (type.isEmpty()) fail("parameter '$name' without a type")
            val default = if (eq < end) text(eq + 1, end) else null
            result += ParamDecl(name, type, default)
            i = end + 1
        }
        return result
    }

    private fun blockAfterBegin(start: Int, outerDecls: List<Decl> = emptyList()): Block {
        val decls = outerDecls + parseDecls()
        val body = ArrayList<Stmt>()
        val handlers = ArrayList<Handler>()
        while (true) {
            skipSemicolons()
            val t = peek()
            when {
                t.kind == TokKind.EOF -> fail("missing END")
                t.isWord("END") -> { next(); return Block(spanFrom(start), decls, body, handlers) }
                t.isWord("WHEN") -> handlers += handler()
                else -> body += statement()
            }
        }
    }

    private fun handler(): Handler {
        val start = p
        expectWord("WHEN")
        val doIdx = findTop(p) { it.isWord("DO") }
        if (toks[doIdx].kind == TokKind.EOF) fail("WHEN without DO")
        val conditions = text(p, doIdx)
        p = doIdx + 1
        val body = statement()
        return Handler(spanFrom(start), conditions, body)
    }

    // ---------- операторы ----------

    private fun statement(label: String? = null): Stmt {
        val start = p
        val t = peek()
        if (isName(t) && peek(1).isSym(':') && !peek(2).isSym('=') && (peek(2).isWord("WHILE") || peek(2).isWord("FOR"))) {
            val name = next().text
            next()
            return statement(name)
        }
        if (t.kind == TokKind.WORD) {
            when (t.text.uppercase()) {
                "BEGIN" -> { next(); return blockAfterBegin(start) }
                "IF" -> return ifStatement(start)
                "WHILE" -> return whileStatement(start, label)
                "FOR" -> return forStatement(start, label)
                "BREAK" -> { next(); endSimple(); return Leave(spanFrom(start), null) } // старый синоним LEAVE
                "LEAVE" -> { next(); val l = optLabel(); endSimple(); return Leave(spanFrom(start), l) }
                "CONTINUE" -> { next(); val l = optLabel(); endSimple(); return Continue(spanFrom(start), l) }
                "EXIT" -> { next(); endSimple(); return Exit(spanFrom(start)) }
                "SUSPEND" -> { next(); endSimple(); return Suspend(spanFrom(start)) }
                "RETURN" -> { next(); val e = restOfStatement(); return Return(spanFrom(start), e) }
                "EXCEPTION" -> return raise(start)
                "POST_EVENT" -> { next(); val e = restOfStatement(); return PostEvent(spanFrom(start), e) }
                "EXECUTE" -> return execute(start)
                "OPEN" -> { next(); val n = next().text; endSimple(); return OpenCursor(spanFrom(start), n) }
                "CLOSE" -> { next(); val n = next().text; endSimple(); return CloseCursor(spanFrom(start), n) }
                "FETCH" -> return fetch(start)
                "IN" -> if (peek(1).isWord("AUTONOMOUS")) return autonomous(start)
                in sqlVerbs -> return sql(start)
            }
        }
        if (isAssignment()) return assignment(start)
        if (isName(t) && peek(1).isSym('(')) return callStatement(start)
        val end = endOfStatement(p)
        if (end == p) fail("unexpected '${peek().text}'")
        val raw = text(p, end)
        p = end
        if (peek().isSym(';')) next()
        return Unknown(spanFrom(start), raw)
    }

    private fun optLabel(): String? = if (isName(peek()) && !peek().isSym(';')) next().text else null

    private fun endSimple() { if (peek().isSym(';')) next() else if (!peek().isWord("END")) fail("expected ; found '${peek().text}'") }

    /** Текст до конца оператора; `;` съедается. */
    private fun restOfStatement(): String {
        val end = endOfStatement(p)
        val raw = text(p, end)
        p = end
        if (peek().isSym(';')) next()
        return raw
    }

    private fun isAssignment(): Boolean {
        var i = p
        if (toks[i].isSym(':')) i++
        if (!isName(toks[minOf(i, toks.size - 1)])) return false
        i++
        while (i + 1 < toks.size && toks[i].isSym('.') && isName(toks[i + 1])) i += 2
        return toks[minOf(i, toks.size - 1)].isSym('=')
    }

    private fun assignment(start: Int): Stmt {
        if (peek().isSym(':')) next()
        var target = next().text
        while (peek().isSym('.')) { next(); target += "." + next().text }
        expectSym('=')
        val expr = restOfStatement()
        return Assign(spanFrom(start), target, expr)
    }

    /** Вызов функции как оператор (`rdb$set_context(...);`): выполняется как `SELECT вызов FROM RDB$DATABASE`. */
    private fun callStatement(start: Int): Stmt {
        val raw = restOfStatement()
        return Sql(spanFrom(start), "CALL", raw, emptyList())
    }

    private fun ifStatement(start: Int): Stmt {
        expectWord("IF")
        if (!peek().isSym('(')) fail("expected ( after IF")
        val close = matchParen(p)
        val cond = text(p + 1, close)
        p = close + 1
        expectWord("THEN")
        val then = statement()
        var otherwise: Stmt? = null
        if (peek().isWord("ELSE")) { next(); otherwise = statement() }
        return If(spanFrom(start), cond, then, otherwise)
    }

    private fun whileStatement(start: Int, label: String?): Stmt {
        expectWord("WHILE")
        if (!peek().isSym('(')) fail("expected ( after WHILE")
        val close = matchParen(p)
        val cond = text(p + 1, close)
        p = close + 1
        expectWord("DO")
        return While(spanFrom(start), label, cond, statement())
    }

    private fun forStatement(start: Int, label: String?): Stmt {
        expectWord("FOR")
        val dynamic = peek().isWord("EXECUTE")
        if (!dynamic && !peek().isWord("SELECT") && !peek().isWord("WITH")) fail("FOR must be followed by SELECT, WITH or EXECUTE STATEMENT")
        val doIdx = findTop(p) { it.isWord("DO") }
        if (toks[doIdx].kind == TokKind.EOF) fail("FOR without DO")
        var end = doIdx
        var cursor: String? = null
        if (end - 3 >= p && toks[end - 2].isWord("CURSOR") && toks[end - 3].isWord("AS") && isName(toks[end - 1])) {
            cursor = toks[end - 1].text
            end -= 3
        }
        val (query, into) = extractInto(p, end, selectLike = true)
        p = doIdx + 1
        return ForSelect(spanFrom(start), label, query, into, cursor, dynamic, statement())
    }

    private fun raise(start: Int): Stmt {
        expectWord("EXCEPTION")
        val name = if (isName(peek())) next().text else null
        val rest = restOfStatement()
        return Raise(spanFrom(start), name, rest)
    }

    private fun execute(start: Int): Stmt {
        expectWord("EXECUTE")
        when {
            peek().isWord("PROCEDURE") -> {
                next()
                if (!isName(peek())) fail("expected a procedure name")
                var name = next().text
                while (peek().isSym('.')) { next(); name += "." + next().text }
                val end = endOfStatement(p)
                val ret = findTop(p) { it.isWord("RETURNING_VALUES") || it.isSym(';') || it.isWord("END") }
                var args = text(p, ret)
                if (args.startsWith("(") && args.endsWith(")") && matchParen(p) == ret - 1) args = args.substring(1, args.length - 1).trim()
                val returning = if (ret < end) variables(ret + 1, end) else emptyList()
                p = end
                if (peek().isSym(';')) next()
                return ExecProcedure(spanFrom(start), name, args, returning)
            }
            peek().isWord("STATEMENT") -> {
                val end = endOfStatement(p - 1)
                val (query, into) = extractInto(p - 1, end, selectLike = true)
                p = end
                if (peek().isSym(';')) next()
                return ExecStatement(spanFrom(start), query, into)
            }
            else -> {
                p = start
                val end = endOfStatement(p)
                val raw = text(p, end)
                p = end
                if (peek().isSym(';')) next()
                return Unknown(spanFrom(start), raw)
            }
        }
    }

    private fun sql(start: Int): Stmt {
        val verb = peek().text.uppercase()
        val end = endOfStatement(p)
        val (query, into) = extractInto(p, end, selectLike = verb == "SELECT" || verb == "WITH")
        p = end
        if (peek().isSym(';')) next()
        return Sql(spanFrom(start), verb, query, into)
    }

    private fun fetch(start: Int): Stmt {
        expectWord("FETCH")
        val name = next().text
        val end = endOfStatement(p)
        val intoIdx = (p until end).firstOrNull { toks[it].isWord("INTO") } ?: fail("FETCH without INTO")
        val direction = text(p, intoIdx)
        val into = variables(intoIdx + 1, end)
        p = end
        if (peek().isSym(';')) next()
        return FetchCursor(spanFrom(start), name, direction, into)
    }

    private fun autonomous(start: Int): Stmt {
        expectWord("IN")
        expectWord("AUTONOMOUS")
        expectWord("TRANSACTION")
        expectWord("DO")
        return Autonomous(spanFrom(start), statement())
    }
}
