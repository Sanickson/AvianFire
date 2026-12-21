package avianfire

import kotlin.math.max

/** Регистр слов при форматировании: как набрано, строчные, ЗАГЛАВНЫЕ, Первая заглавная. */
enum class TextCase {
    KEEP, LOWER, UPPER, CAPITALIZE;

    fun apply(word: String): String = when (this) {
        KEEP -> word
        LOWER -> word.lowercase()
        UPPER -> word.uppercase()
        CAPITALIZE -> word.lowercase().replaceFirstChar { it.uppercase() }
    }
}

/**
 * Настройки форматтера; умолчания сняты с процедур реальной базы (4 пробела, ключевые слова и типы строчными, `NULL` заглавными).
 * Регистр меняется только у слов без кавычек, поэтому смысл текста не меняется. [objectNames] это имена объектов базы
 * (строчными): их регистр задаёт [objects]; пусто, если базы нет.
 */
class FormatOptions(
    val indent: Int = 4,
    val keywords: TextCase = TextCase.LOWER,
    val dataTypes: TextCase = TextCase.LOWER,
    /** Встроенные функции (слово со скобкой после него). */
    val functions: TextCase = TextCase.KEEP,
    /** `NULL`, `TRUE`, `FALSE` и `NOT` перед `NULL`. */
    val constants: TextCase = TextCase.UPPER,
    val objects: TextCase = TextCase.KEEP,
    val objectNames: Set<String> = emptySet(),
)

/** Текст нельзя отформатировать (не разобрался или результат отличается от исходного по лексемам). */
class FormatException(message: String) : Exception(message)

internal enum class FKind { WORD, QIDENT, STRING, NUMBER, SYM, LINE_COMMENT, BLOCK_COMMENT, EOF }

/**
 * Лексема форматтера: в отличие от `PsqlLexer` хранит комментарии и положение в исходном тексте:
 * [nl] переводов строки перед лексемой, [gap] есть ли пробельные символы перед ней, [col] её столбец в строке,
 * [lineIndent] отступ физической строки, на которой она стоит.
 */
internal class FTok(val kind: FKind, val text: String, val nl: Int, val gap: Boolean, val col: Int, val lineIndent: Int) {
    val lower: String = if (kind == FKind.WORD) text.lowercase() else ""
    val isComment get() = kind == FKind.LINE_COMMENT || kind == FKind.BLOCK_COMMENT
    fun isWord(w: String) = kind == FKind.WORD && lower == w
    fun isSym(c: Char) = kind == FKind.SYM && text[0] == c
}

internal object FmtLexer {
    private const val TAB = 4

    fun tokenize(src: String): List<FTok> {
        val out = ArrayList<FTok>()
        val n = src.length
        var i = 0
        var prevEnd = 0
        fun wordStart(c: Char) = c.isLetter() || c == '_' || c == '$'
        fun wordPart(c: Char) = c.isLetterOrDigit() || c == '_' || c == '$'
        fun quoted(from: Int): Int {
            val q = src[from]
            var j = from + 1
            while (j < n) {
                if (src[j] == q) { if (j + 1 < n && src[j + 1] == q) j += 2 else return j + 1 } else j++
            }
            return n
        }
        fun add(kind: FKind, end: Int) {
            val start = i
            val ls = src.lastIndexOf('\n', start - 1) + 1
            var col = 0
            for (k in ls until start) col += if (src[k] == '\t') TAB else 1
            var indent = 0
            var k = ls
            while (k < n && (src[k] == ' ' || src[k] == '\t')) { indent += if (src[k] == '\t') TAB else 1; k++ }
            val gapText = src.substring(prevEnd, start)
            out += FTok(kind, src.substring(start, end).let { if (kind == FKind.LINE_COMMENT) it.trimEnd() else it }, gapText.count { it == '\n' }, gapText.isNotEmpty(), col, indent)
            i = end
            prevEnd = end
        }
        while (i < n) {
            val c = src[i]
            when {
                c.isWhitespace() -> i++
                src.startsWith("--", i) -> add(FKind.LINE_COMMENT, src.indexOf('\n', i).let { if (it < 0) n else it })
                src.startsWith("/*", i) -> add(FKind.BLOCK_COMMENT, src.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 })
                (c == 'q' || c == 'Q') && i + 2 < n && src[i + 1] == '\'' && (i == 0 || !wordPart(src[i - 1])) -> {
                    val open = src[i + 2]
                    val close = when (open) { '(' -> ')'; '[' -> ']'; '{' -> '}'; '<' -> '>'; else -> open }
                    add(FKind.STRING, src.indexOf("$close'", i + 3).let { if (it < 0) n else it + 2 })
                }
                c == '\'' -> add(FKind.STRING, quoted(i))
                c == '"' -> add(FKind.QIDENT, quoted(i))
                c.isDigit() || (c == '.' && i + 1 < n && src[i + 1].isDigit()) -> {
                    var e = i
                    while (e < n && (src[e].isDigit() || src[e] == '.')) e++
                    if (e < n && (src[e] == 'e' || src[e] == 'E') && e + 1 < n && (src[e + 1].isDigit() || ((src[e + 1] == '+' || src[e + 1] == '-') && e + 2 < n && src[e + 2].isDigit()))) {
                        e += 2
                        while (e < n && src[e].isDigit()) e++
                    }
                    add(FKind.NUMBER, e)
                }
                wordStart(c) -> {
                    var e = i + 1
                    while (e < n && wordPart(src[e])) e++
                    add(FKind.WORD, e)
                }
                else -> add(FKind.SYM, i + 1)
            }
        }
        val tail = src.substring(prevEnd)
        out += FTok(FKind.EOF, "", tail.count { it == '\n' }, tail.isNotEmpty(), 0, 0)
        return out
    }
}

/**
 * Форматтер SQL и PSQL по токенам, без полного разбора. Стиль как в процедурах реальной базы: отступ 4, `begin` и `else` на своей строке,
 * `for` и запрос под ним, `do` на отдельной строке, ключевые слова запроса выровнены по правому краю («река»:
 * `select`, ` from`, `where`, `  into`). Всё, что форматтер не разбирает (выражения, списки, вложенные запросы), сохраняет
 * свои переносы строк и взаимное расположение строк, сдвигаясь вместе с родителем; пробелы внутри строки схлопываются
 * только там, где они были (`a,b` остаётся `a,b`). После форматирования список лексем сверяется с исходным: если они
 * различаются хотя бы в одном символе (кроме регистра ключевых слов), текст не меняется.
 */
object SqlFormatter {
    /** Форматирует текст (скрипт, запрос или тело процедуры). Бросает [FormatException], если не удалось. */
    fun format(src: String, opts: FormatOptions = FormatOptions()): String {
        val toks = FmtLexer.tokenize(src)
        val body = try {
            Layout(toks, opts).layout()
        } catch (e: FormatException) {
            throw e
        } catch (e: Exception) {
            throw FormatException("${e.javaClass.simpleName}: ${e.message}")
        }
        val result = body + if (src.endsWith("\n")) "\n" else ""
        val before = signature(toks)
        val after = signature(FmtLexer.tokenize(result))
        if (before != after) {
            val at = before.zip(after).indexOfFirst { it.first != it.second }.let { if (it < 0) minOf(before.size, after.size) else it }
            throw FormatException("лексемы изменились около #$at: ${before.getOrNull(at)} → ${after.getOrNull(at)}")
        }
        return result
    }

    private fun signature(t: List<FTok>) = t.filter { it.kind != FKind.EOF }.map { if (it.kind == FKind.WORD) it.lower else it.text.trimEnd() }
}

private class Layout(private val t: List<FTok>, private val o: FormatOptions) {
    private val sb = StringBuilder()
    private var col = 0
    private var p = 0
    private var atLineStart = true
    private var lineIndentNow = 0
    private var lineCommentOpen = false
    private var term = ";"

    private val ind get() = o.indent
    private fun peek(k: Int = 0) = t[minOf(p + k, t.size - 1)]
    private fun eof() = peek().kind == FKind.EOF
    private fun lower(i: Int) = t.getOrNull(i)?.lower.orEmpty()

    private enum class Clause { NONE, SELECT, FROM, WHERE, HAVING, OTHER }

    private class Starter(val clause: Clause, val offset: Int)

    // ---- вывод ----

    private fun lineBreak(indent: Int, blank: Boolean = false) {
        while (sb.isNotEmpty() && sb.last() == ' ') sb.setLength(sb.length - 1)
        if (sb.isNotEmpty()) {
            if (!sb.endsWith("\n")) sb.append('\n')
            if (blank && !sb.endsWith("\n\n")) sb.append('\n')
        }
        repeat(indent) { sb.append(' ') }
        col = indent
        lineIndentNow = indent
        atLineStart = true
        lineCommentOpen = false
    }

    private fun render(i: Int): String {
        val tk = t[i]
        if (tk.kind != FKind.WORD) return tk.text
        val w = tk.lower
        val case = when {
            w in CONSTANTS || (w == "not" && lower(i + 1) == "null") -> o.constants
            w in KEYWORDS -> o.keywords
            // `set term`, `position N` в заголовке триггера: слова-омонимы имён, но здесь это ключевые слова
            (w == "term" && lower(i - 1) == "set") || (w == "position" && t.getOrNull(i + 1)?.kind == FKind.NUMBER && lower(i - 1) in TRIGGER_EVENTS) -> o.keywords
            w in TYPES -> o.dataTypes
            w in FUNCTIONS && t.getOrNull(i + 1)?.isSym('(') == true -> o.functions
            w in o.objectNames -> o.objects
            else -> TextCase.KEEP
        }
        return case.apply(tk.text)
    }

    private fun put(i: Int, space: Boolean) {
        if (lineCommentOpen) lineBreak(lineIndentNow)
        if (space && !atLineStart) { sb.append(' '); col++ }
        val s = render(i)
        sb.append(s)
        col = if ('\n' in s) s.length - s.lastIndexOf('\n') - 1 else col + s.length
        atLineStart = false
        if (t[i].kind == FKind.LINE_COMMENT) lineCommentOpen = true
    }

    private fun putNext(space: Boolean) { put(p, space); p++ }

    /** Комментарии, стоящие на той же строке, что только что выведенная лексема. */
    private fun trailing() {
        while (peek().isComment && peek().nl == 0) putNext(true)
    }

    // ---- поиск границ ----

    private fun termLen(i: Int): Int {
        var s = ""
        var j = i
        while (j < t.size && t[j].kind != FKind.EOF && s.length < term.length) {
            if (j > i && t[j].gap) return 0
            s += t[j].text
            j++
        }
        return if (s == term) j - i else 0
    }

    /** Первая лексема от [from] на нулевой глубине (скобки и CASE), для которой [stop] истинно; на `end` и конце текста тоже останавливается. */
    private fun findTop(from: Int, stopAtTerm: Boolean = false, stop: (FTok) -> Boolean): Int {
        var depth = 0
        var cases = 0
        var i = from
        while (i < t.size) {
            val tk = t[i]
            if (tk.kind == FKind.EOF) return i
            if (tk.kind == FKind.SYM && tk.text[0] == '(') depth++
            else if (tk.kind == FKind.SYM && tk.text[0] == ')') { if (depth == 0) return i; depth-- }
            else if (depth == 0) {
                if (tk.isWord("case")) cases++
                else if (tk.isWord("end")) { if (cases == 0) return i; cases-- }
                else if (cases == 0 && (stop(tk) || (stopAtTerm && termLen(i) > 0))) return i
            }
            i++
        }
        return i
    }

    private fun stmtEnd(from: Int) = findTop(from) { it.isSym(';') }
    private fun scriptEnd(from: Int) = findTop(from, stopAtTerm = true) { false }

    // ---- запрос и простые выражения ----

    private fun starterAt(i: Int, first: String): Starter? {
        val tk = t[i]
        if (tk.kind != FKind.WORD) return null
        return when (tk.lower) {
            "select" -> Starter(Clause.SELECT, 0)
            "from" -> if (lower(i - 1) == "delete") null else Starter(Clause.FROM, 2)
            "where" -> Starter(Clause.WHERE, 1)
            "group" -> if (lower(i + 1) == "by") Starter(Clause.OTHER, 1) else null
            "order" -> if (lower(i + 1) == "by") Starter(Clause.OTHER, 1) else null
            "having" -> Starter(Clause.HAVING, 0)
            "into" -> if (lower(i - 1) == "insert") null else Starter(Clause.OTHER, 2)
            "union" -> Starter(Clause.OTHER, 1)
            "set" -> if (first == "update" && lower(i - 1) != "or") Starter(Clause.OTHER, 3) else null
            "values", "returning" -> Starter(Clause.OTHER, 0)
            else -> null
        }
    }

    private fun isJoinStart(i: Int): Boolean {
        val w = t[i]
        if (w.kind != FKind.WORD) return false
        val next = lower(i + 1)
        val prev = lower(i - 1)
        return when (w.lower) {
            "join" -> prev !in JOIN_MODIFIERS
            "left", "right", "full" -> next == "outer" || next == "join"
            "inner", "cross" -> next == "join"
            "natural" -> next == "join" || next in JOIN_MODIFIERS
            else -> false
        }
    }

    /**
     * Выводит лексемы [from, to). Курсор стоит там, куда ставится первая; [at] это столбец начала (у «реки» столбец слова
     * `select`), [ref] исходный столбец первой лексемы для сдвига вложенных строк.
     */
    private fun emit(from: Int, to: Int, at: Int, river: Boolean, ref: Int = t[from].lineIndent, firstSpace: Boolean = false) {
        if (from >= to) return
        val first = t[from].lower
        var delta = col + (if (firstSpace && t[from].gap && !atLineStart) 1 else 0) - ref
        var depth = 0
        var cases = 0
        var clause = Clause.NONE
        var contBase = at + RIVER
        var contOrig = -1 // исходный столбец тела предложения; -1: ещё не знаем (первая лексема тела)
        var needOrig = false
        for (i in from until to) {
            val tk = t[i]
            val top = depth == 0 && cases == 0
            if (needOrig && !tk.isComment && !(tk.kind == FKind.WORD && tk.lower in CLAUSE_TAILS && lower(i - 1) in CLAUSE_HEADS)) {
                // тело предложения: строки продолжения стоят от столбца его первой лексемы (у слов «реки» это at + 7)
                contOrig = if (tk.nl > 0) tk.lineIndent else tk.col
                contBase = if (tk.nl > 0) at + RIVER else col + (if (tk.gap && !atLineStart) 1 else 0)
                needOrig = false
            }
            var breakTo = -1
            var track = false
            if (i == from) {
                if (river) {
                    clause = starterAt(i, first)?.clause ?: Clause.OTHER
                    needOrig = true
                }
            } else if (river && top) {
                val st = starterAt(i, first)
                if (st != null && !tk.isComment) {
                    breakTo = at + st.offset
                    clause = st.clause
                    contBase = at + RIVER
                    contOrig = -1
                    needOrig = true
                    track = true
                } else if (clause == Clause.FROM && tk.nl == 0 && isJoinStart(i)) {
                    breakTo = at + RIVER
                    contOrig = if (tk.nl > 0) tk.lineIndent else tk.col
                    track = true
                } else if (tk.nl > 0) {
                    breakTo = if ((clause == Clause.WHERE || clause == Clause.HAVING) && (tk.isWord("and") || tk.isWord("or"))) at + (if (tk.isWord("and")) 3 else 4)
                    else contBase + max(0, tk.lineIndent - (if (contOrig < 0) tk.lineIndent else contOrig))
                    track = true
                }
            } else if (tk.nl > 0) {
                breakTo = max(0, tk.lineIndent + delta)
            }
            if (breakTo >= 0) {
                lineBreak(breakTo)
                if (track) delta = breakTo - tk.col
            }
            put(i, tk.gap && (i > from || firstSpace) && !atLineStart)
            if (tk.kind == FKind.SYM && tk.text[0] == '(') depth++
            else if (tk.kind == FKind.SYM && tk.text[0] == ')') depth--
            else if (tk.isWord("case")) cases++
            else if (tk.isWord("end") && cases > 0) cases--
        }
        p = to
    }

    // ---- операторы PSQL ----

    private fun startLine(indent: Int, tk: FTok = peek(), keepBlank: Boolean = true) {
        lineBreak(indent, blank = keepBlank && tk.nl >= 2 && sb.isNotEmpty() && !sb.endsWith("\n\n"))
    }

    /** Блок операторов до `end` (его не потребляет). */
    private fun stmts(indent: Int) {
        var firstInBlock = true
        var inlineComment = false
        while (true) {
            val tk = peek()
            when {
                eof() || tk.isWord("end") -> return
                tk.isComment -> {
                    if (tk.nl > 0) { startLine(indent, tk, !firstInBlock); putNext(false) } else putNext(true)
                    // блочный комментарий в начале строки перед оператором остаётся с ним на одной строке
                    inlineComment = tk.kind == FKind.BLOCK_COMMENT && peek().nl == 0 && !peek().isComment && !eof() && !peek().isWord("end")
                }
                tk.isSym(';') -> putNext(false)
                inlineComment -> { inlineComment = false; sb.append(' '); col++; stmt(indent) }
                else -> { startLine(indent, tk, !firstInBlock); stmt(indent) }
            }
            firstInBlock = false
        }
    }

    private fun stmt(indent: Int) {
        val tk = peek()
        if (tk.kind == FKind.WORD) when (tk.lower) {
            "begin" -> return block(indent, nested = true)
            "declare" -> return declare(indent)
            "if" -> return ifStmt(indent, inline = false)
            "while", "when" -> return doStmt(indent)
            "in" -> if (lower(p + 1) == "autonomous") return doStmt(indent)
            "for" -> return forStmt(indent)
            "select", "insert", "update", "delete", "with", "merge" -> return query(indent)
        }
        simple(indent)
    }

    private fun simple(indent: Int) {
        val end = stmtEnd(p)
        if (end == p) throw FormatException("пустой оператор около лексемы #$p")
        emit(p, end, indent, river = false)
        endStatement()
    }

    private fun query(indent: Int) {
        val end = stmtEnd(p)
        emit(p, end, indent, river = true)
        endStatement()
    }

    private fun endStatement() {
        if (peek().isSym(';')) putNext(false)
        trailing()
    }

    private fun block(indent: Int, nested: Boolean) {
        if (!peek().isWord("begin")) throw FormatException("ожидалось begin")
        putNext(false)
        trailing()
        stmts(indent + ind)
        if (!peek().isWord("end")) throw FormatException("не найден end для begin")
        startLine(indent, keepBlank = false)
        putNext(false)
        if (nested && peek().isSym(';') && peek().nl == 0) putNext(false)
        trailing()
    }

    private fun body(indent: Int) {
        while (peek().isComment && peek().nl > 0) { startLine(indent + ind, keepBlank = false); putNext(false) }
        if (peek().isWord("begin")) { startLine(indent, keepBlank = false); block(indent, nested = true) }
        else { startLine(indent + ind, keepBlank = false); stmt(indent + ind) }
    }

    private fun ifStmt(indent: Int, inline: Boolean) {
        val then = findTop(p) { it.isWord("then") }
        if (!t[then].isWord("then")) throw FormatException("if без then")
        emit(p, then + 1, indent, river = false, ref = if (inline) t[p].col else t[p].lineIndent, firstSpace = inline)
        trailing()
        body(indent)
        var q = p
        while (t[q].isComment) q++
        if (t[q].isWord("else")) {
            while (p < q) { startLine(indent); putNext(false) }
            startLine(indent, keepBlank = false)
            putNext(false)
            trailing()
            if (peek().isWord("if")) ifStmt(indent, inline = true) else body(indent)
        }
    }

    /** `while (...) do`, `when ... do`, `in autonomous transaction do` и тело после них. */
    private fun doStmt(indent: Int) {
        val d = findTop(p) { it.isWord("do") }
        if (!t[d].isWord("do")) throw FormatException("нет do после лексемы #$p")
        emit(p, d + 1, indent, river = false)
        trailing()
        body(indent)
    }

    private fun forStmt(indent: Int) {
        putNext(false)
        trailing()
        val d = findTop(p) { it.isWord("do") }
        if (!t[d].isWord("do")) throw FormatException("for без do")
        startLine(indent + ind, keepBlank = false)
        emit(p, d, indent + ind, river = peek().isWord("select") || peek().isWord("with"))
        startLine(indent, keepBlank = false)
        putNext(false)
        trailing()
        body(indent)
    }

    private fun declare(indent: Int) {
        if (lower(p + 1) == "procedure" || lower(p + 1) == "function") return subroutine(indent)
        simple(indent)
    }

    private fun subroutine(indent: Int) {
        val a = findTop(p) { it.isWord("as") }
        if (!t[a].isWord("as")) throw FormatException("подпрограмма без as")
        emit(p, a + 1, indent, river = false)
        trailing()
        routineBody(indent, nested = true)
    }

    /** `declare …` и один блок `begin … end`. */
    private fun routineBody(indent: Int, nested: Boolean) {
        while (true) {
            val tk = peek()
            when {
                tk.isComment -> { if (tk.nl > 0) { startLine(indent, tk); putNext(false) } else putNext(true) }
                tk.isWord("declare") -> { startLine(indent, tk); declare(indent) }
                tk.isWord("begin") -> { startLine(indent, tk); return block(indent, nested) }
                else -> throw FormatException("ожидалось declare или begin около лексемы #$p")
            }
        }
    }

    // ---- скрипт ----

    fun layout(): String {
        var firstStatement = true
        while (!eof()) {
            val tk = peek()
            when {
                tk.isComment -> {
                    if (tk.nl > 0 || firstStatement) { startLine(0, tk, !firstStatement); putNext(false) } else putNext(true)
                }
                termLen(p) > 0 && !tk.isWord("set") -> { repeat(termLen(p)) { putNext(false) }; trailing() }
                tk.isSym(';') -> putNext(false)
                else -> { startLine(0, tk, !firstStatement); scriptStatement() }
            }
            firstStatement = false
        }
        while (sb.isNotEmpty() && (sb.last() == ' ' || sb.last() == '\n')) sb.setLength(sb.length - 1)
        return sb.toString()
    }

    private fun scriptStatement() {
        val w = peek().lower
        when {
            w == "set" && lower(p + 1) == "term" -> setTerm()
            w == "declare" || w == "begin" -> { routineBody(0, nested = false); scriptTerm() }
            w in ROUTINE_STARTERS && routineKind() != null -> routineDdl()
            w in QUERY_STARTERS -> { val e = scriptEnd(p); emit(p, e, 0, river = true); p = e; scriptTerm() }
            else -> { val e = scriptEnd(p); if (e == p) throw FormatException("пустой оператор"); emit(p, e, 0, river = false); p = e; scriptTerm() }
        }
    }

    private fun scriptTerm() {
        val n = termLen(p)
        if (n > 0) {
            val sp = peek().gap && peek().nl == 0 && lastWasEnd()
            repeat(n) { putNext(sp && it == 0) }
        }
        trailing()
    }

    private fun lastWasEnd() = p > 0 && t[p - 1].isWord("end")

    /** `create/alter/recreate [or alter] procedure|function|trigger`, `execute block`, `create view`: что именно. */
    private fun routineKind(): String? {
        var i = p
        val w = t[i].lower
        if (w == "execute") return if (lower(i + 1) == "block") "block" else null
        i++
        while (lower(i) == "or") i += 2 // or alter, or replace
        val k = lower(i)
        return if (k == "procedure" || k == "function" || k == "trigger" || k == "view") k else null
    }

    private fun routineDdl() {
        val kind = routineKind()
        val a = findTop(p, stopAtTerm = true) { it.isWord("as") }
        if (!t[a].isWord("as")) {
            val e = scriptEnd(p); emit(p, e, 0, river = false); p = e; scriptTerm(); return
        }
        emit(p, a + 1, 0, river = false)
        trailing()
        if (kind == "view") {
            startLine(0, keepBlank = false)
            val e = scriptEnd(p)
            emit(p, e, 0, river = true)
            scriptTerm()
            return
        }
        routineBody(0, nested = false)
        scriptTerm()
    }

    private fun setTerm() {
        val end = run {
            var i = p + 2
            while (t[i].kind != FKind.EOF && (i == p + 2 || t[i].nl == 0)) i++
            i
        }
        // лексемы после `term` до конца строки: новый разделитель, затем старый
        val rest = (p + 2 until end).map { t[it] }
        val groups = ArrayList<StringBuilder>()
        for ((k, tk) in rest.withIndex()) if (k == 0 || tk.gap) groups.add(StringBuilder(tk.text)) else groups.last().append(tk.text)
        val old = term
        term = when {
            groups.isEmpty() -> term
            groups.size >= 2 -> groups[0].toString()
            groups[0].length > old.length && groups[0].endsWith(old) -> groups[0].removeSuffix(old).toString()
            else -> groups[0].toString()
        }
        emit(p, end, 0, river = false)
        trailing()
    }

    private companion object {
        const val RIVER = 7
        val CLAUSE_TAILS = setOf("by", "all", "distinct")
        val CLAUSE_HEADS = setOf("group", "order", "union")
        val JOIN_MODIFIERS = setOf("left", "right", "full", "inner", "outer", "cross", "natural")
        val QUERY_STARTERS = setOf("select", "insert", "update", "delete", "with")
        val ROUTINE_STARTERS = setOf("create", "alter", "recreate", "execute")

        val CONSTANTS = setOf("null", "true", "false")
        val TRIGGER_EVENTS = setOf("insert", "update", "delete", "or")

        /** Слова, которые часто бывают именами полей и типов: регистр им не меняется. */
        val AMBIGUOUS = setOf(
            "value", "type", "key", "position", "size", "text", "start", "first", "last", "row", "rows", "comment", "user", "zone", "sequence",
            "role", "date", "time", "timestamp", "source", "domain", "index", "column", "table", "view", "current", "range", "block", "no",
        )
        val KEYWORDS: Set<String> by lazy { FirebirdSyntax.keywords - AMBIGUOUS - CONSTANTS }
        val TYPES: Set<String> by lazy { FirebirdSyntax.dataTypes - AMBIGUOUS - FirebirdSyntax.keywords }
        val FUNCTIONS: Set<String> by lazy { FirebirdSyntax.functions - FirebirdSyntax.keywords - FirebirdSyntax.dataTypes }
    }
}

/** Форматирование текста в редакторе: выделенные строки или весь текст, одним шагом отмены. */
object EditorFormat {
    /** Имена объектов подключённой базы строчными (для регистра имён); пусто без подключения. */
    fun objectNames(provider: () -> List<CategoryData>?): Set<String> =
        provider()?.filter { it.kind !in setOf(Kind.USERS, Kind.ROLES, Kind.SYSTEM_TABLES) }?.flatMap { it.names }?.map { it.lowercase() }?.toSet().orEmpty()

    /**
     * Форматирует [area]; при [useSelection] только выделенные строки (если выделения нет, весь текст). Возвращает причину
     * неудачи или `null`; при неудаче текст не меняется.
     */
    fun apply(area: org.fife.ui.rsyntaxtextarea.RSyntaxTextArea, objectNames: Set<String>, useSelection: Boolean = true): String? {
        val text = area.text
        var from = 0
        var to = text.length
        if (useSelection && area.selectionStart != area.selectionEnd) {
            from = text.lastIndexOf('\n', area.selectionStart - 1) + 1
            var end = area.selectionEnd
            if (end > from && text[end - 1] == '\n') end--
            to = text.indexOf('\n', end).let { if (it < 0) text.length else it }
        }
        val part = text.substring(from, to)
        if (part.isBlank()) return null
        val formatted = try {
            SqlFormatter.format(part, SettingsStore.current.formatOptions(objectNames))
        } catch (e: FormatException) {
            return e.message ?: ""
        }
        if (formatted == part) return null
        val caret = area.caretPosition
        area.beginAtomicEdit()
        try {
            area.replaceRange(formatted, from, to)
        } finally {
            area.endAtomicEdit()
        }
        area.caretPosition = minOf(if (caret < from) caret else from, area.document.length)
        area.requestFocusInWindow()
        return null
    }
}
