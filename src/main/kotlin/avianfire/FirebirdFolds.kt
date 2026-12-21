package avianfire

import avianfire.debug.PsqlLexer
import avianfire.debug.Tok
import avianfire.debug.TokKind
import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import org.fife.ui.rsyntaxtextarea.folding.Fold
import org.fife.ui.rsyntaxtextarea.folding.FoldParser
import org.fife.ui.rsyntaxtextarea.folding.FoldType

/**
 * Сворачивание в PSQL. Сворачиваемое всегда идёт от строки открывающего слова до строки перед закрывающим, строка закрывающего
 * остаётся видимой. Блоки в одну-две строки не сворачиваются (прятать нечего). Что сворачивается:
 * - входные и выходные параметры процедуры, функции, триггера и `EXECUTE BLOCK`: от `(` до `)`;
 * - объявления: от `AS` до `begin` тела (переменные, курсоры, локальные подпрограммы);
 * - запрос цикла `for select … do`, условие `while … do` и заголовок обработчика `when … do`: от слова открытия до строки перед `do`;
 * - многострочные операторы `select`, `insert`, `update` (в том числе `update or insert`), `delete`, `merge` (три строки и больше): от первой
 *   строки до `;` включительно, остаётся только первая строка;
 * - многострочные комментарии `/* … */` и серии из трёх и больше строк подряд, целиком занятых `--` (закомментированный код):
 *   остаётся первая строка;
 * - вложенные `begin … end` и `case … end`, а также тела локальных подпрограмм; тело самой процедуры не сворачивается.
 * В очень длинном тексте не работает: разбор идёт при каждой правке.
 */
object FirebirdFolds : FoldParser {
    private const val MAX_LENGTH = 400_000
    private val statements = setOf("select", "insert", "update", "delete", "merge")

    /** Диапазон сворачивания: смещения слова открытия и слова закрытия. */
    /**
     * Диапазон сворачивания: смещения слова открытия и слова закрытия. [statement]: прячутся все строки после первой, включая строку закрытия
     * (операторы и комментарии, от трёх строк); иначе строка закрытия остаётся видимой. [comment]: свёртка комментария.
     */
    class Range(val open: Int, val close: Int, val statement: Boolean = false, val comment: Boolean = false)

    private enum class Stage { HEADER, DECLS, BODY }
    private class Routine(var stage: Stage = Stage.HEADER) {
        var asOffset = -1
        var parens = 0 // сколько скобок уже встретилось в заголовке
    }
    private class Open(val offset: Int, val routine: Routine?, val isBody: Boolean)

    /** Диапазоны текста по возрастанию открытия. */
    fun ranges(text: String): List<Range> {
        val comments = ArrayList<IntArray>()
        val tokens = PsqlLexer.tokenize(text) { s, e -> comments += intArrayOf(s, e) }
        val out = ArrayList<Range>()
        val routines = ArrayList<Routine>()
        val blocks = ArrayList<Open>()
        val parens = ArrayList<Int>() // открытые скобки: индекс лексемы; параметры помечены в [paramOpen]
        val paramOpen = HashSet<Int>()
        var stmtOpen = -1 // начало оператора `select`/`insert`/… на верхнем уровне скобок, пока не встретилась его `;`
        var caseDepth = 0
        val loops = ArrayList<Pair<Int, Int>>() // открытые `for`/`while`/`when`: смещение слова и глубина скобок
        fun word(t: Tok?) = t != null && t.kind == TokKind.WORD
        fun lower(t: Tok?) = if (word(t)) t!!.text.lowercase() else ""
        for ((i, t) in tokens.withIndex()) {
            val prev = tokens.getOrNull(i - 1)
            if (t.kind == TokKind.SYM) {
                when (t.text) {
                    "(" -> {
                        val r = routines.lastOrNull()
                        if (r != null && r.stage == Stage.HEADER && parens.isEmpty()) {
                            // первая скобка заголовка (входные параметры) и скобка после `returns`
                            if (r.parens == 0 || lower(prev) == "returns") paramOpen += i
                            r.parens++
                        }
                        parens += i
                    }
                    ")" -> if (parens.isNotEmpty()) {
                        val o = parens.removeAt(parens.size - 1)
                        if (o in paramOpen) out += Range(tokens[o].start, t.start)
                    }
                    ";" -> if (parens.isEmpty()) {
                        if (routines.lastOrNull()?.stage == Stage.HEADER) routines.removeAt(routines.size - 1) // объявление без тела
                        if (stmtOpen >= 0) { out += Range(stmtOpen, t.start, statement = true); stmtOpen = -1 }
                    }
                }
                continue
            }
            if (!word(t)) continue
            // `:end`, `new.end`: это имя, а не слово блока
            if (prev != null && prev.kind == TokKind.SYM && prev.end == t.start && (prev.text == ":" || prev.text == ".")) continue
            val lw = t.text.lowercase()
            if (stmtOpen < 0) {
                // оператор начинается после `;`, `^`, `begin`, `do`, `then`, `else` или в начале текста (не `for select`, не слова в заголовке триггера)
                val boundary = prev == null || (prev.kind == TokKind.SYM && (prev.text == ";" || prev.text == "^")) || lower(prev) in setOf("begin", "do", "then", "else")
                if (parens.isEmpty() && boundary && lw in statements) { stmtOpen = t.start; caseDepth = 0 }
            } else when (lw) {
                // слова, после которых `;` уже не относится к началу оператора: `end` без `;` перед ним, `case … end` внутри запроса не в счёт
                "case" -> caseDepth++
                "end" -> if (caseDepth > 0) caseDepth-- else stmtOpen = -1
                "begin", "do" -> stmtOpen = -1
            }
            when (lw) {
                "procedure", "function", "trigger" ->
                    if (parens.isEmpty() && lower(prev) in setOf("create", "alter", "recreate", "declare")) routines += Routine()
                "block" -> if (parens.isEmpty() && lower(prev) == "execute") routines += Routine()
                "as" -> routines.lastOrNull()?.let { r -> if (parens.isEmpty() && r.stage == Stage.HEADER) { r.stage = Stage.DECLS; r.asOffset = t.start } }
                "begin" -> {
                    val r = routines.lastOrNull()
                    if (r != null && r.stage != Stage.BODY) {
                        if (r.stage == Stage.DECLS) out += Range(r.asOffset, t.start)
                        r.stage = Stage.BODY
                        blocks += Open(t.start, r, isBody = true)
                    } else blocks += Open(t.start, null, false)
                }
                "case" -> blocks += Open(t.start, null, false)
                // запрос цикла (от `for` до строки перед `do`), условие `while`, заголовок обработчика `when`
                "for" -> if (tokens.getOrNull(i + 1)?.text?.lowercase() in setOf("select", "execute", "with")) loops += t.start to parens.size
                "while" -> loops += t.start to parens.size
                "when" -> if (tokens.getOrNull(i + 1)?.text?.lowercase() in setOf("any", "sqlcode", "gdscode", "sqlstate", "exception")) loops += t.start to parens.size
                "do" -> if (loops.isNotEmpty() && loops.last().second == parens.size) out += Range(loops.removeAt(loops.size - 1).first, t.start)
                "end" -> if (blocks.isNotEmpty()) {
                    val o = blocks.removeAt(blocks.size - 1)
                    if (o.isBody) {
                        // тело самой процедуры не сворачивается, тело локальной подпрограммы да
                        if (routines.size > 1) out += Range(o.offset, t.start)
                        routines.remove(o.routine)
                    } else out += Range(o.offset, t.start)
                }
            }
        }
        out += commentRanges(text, comments)
        out.sortBy { it.open }
        return out
    }

    /** Многострочные `/* … */` и серии из трёх и больше строк, целиком занятых `--`-комментариями. */
    private fun commentRanges(text: String, comments: List<IntArray>): List<Range> {
        val out = ArrayList<Range>()
        fun lineStartBlank(pos: Int): Boolean {
            var j = pos - 1
            while (j >= 0 && text[j] != '\n') { if (text[j] != ' ' && text[j] != '\t' && text[j] != '\r') return false; j-- }
            return true
        }
        fun lineRestBlank(pos: Int): Boolean {
            var j = pos
            while (j < text.length && text[j] != '\n') { if (text[j] != ' ' && text[j] != '\t' && text[j] != '\r') return false; j++ }
            return true
        }
        var runStart = -1
        var runLast = -1
        var runEnd = -1
        var runLines = 0
        fun endRun() {
            if (runLines >= 3) out += Range(runStart, runLast, statement = true, comment = true)
            runStart = -1; runLines = 0
        }
        for ((s, e) in comments.map { it[0] to it[1] }) {
            if (text.startsWith("/*", s)) {
                endRun()
                // после `*/` на строке ничего нет: иначе свёртка спрятала бы и чужой код
                if (e - 1 > s && lineRestBlank(e)) out += Range(s, e - 1, statement = true, comment = true)
            } else if (lineStartBlank(s)) {
                // серия идёт, если между концом предыдущего комментария и этим один перевод строки и пробелы
                val adjacent = runStart >= 0 && text.substring(runEnd, s).let { gap -> gap.count { it == '\n' } == 1 && gap.isBlank() }
                if (!adjacent) { endRun(); runStart = s; runLines = 0 }
                runLast = s
                runEnd = e
                runLines++
            } else endRun()
        }
        endRun()
        return out
    }

    override fun getFolds(area: RSyntaxTextArea): List<Fold> {
        val text = area.text
        if (text.length > MAX_LENGTH) return emptyList()
        val roots = ArrayList<Fold>()
        class Opened(val fold: Fold, val close: Int)
        val stack = ArrayList<Opened>()
        val startLines = HashSet<Int>()
        val lineStarts = ArrayList<Int>().also { l -> l += 0; text.forEachIndexed { i, c -> if (c == '\n') l += i + 1 } }.toIntArray()
        for (r in ranges(text)) {
            var nl: Int
            if (r.statement) {
                // оператор: прячутся все строки после первой до строки с `;` включительно; меньше трёх строк не сворачиваем
                val firstNl = text.indexOf('\n', r.open)
                if (firstNl < 0 || firstNl >= r.close) continue
                val secondNl = text.indexOf('\n', firstNl + 1)
                if (secondNl < 0 || secondNl >= r.close) continue
                nl = text.indexOf('\n', r.close).let { if (it < 0) text.length - 1 else it }
            } else {
                // последний перевод строки перед словом закрытия: конец предыдущей строки, она и будет последней в свёрнутом блоке
                nl = text.lastIndexOf('\n', r.close)
                if (nl < 0 || nl <= r.open) continue
                val firstNl = text.indexOf('\n', r.open)
                if (firstNl < 0 || firstNl >= nl) continue // прятать нечего
            }
            // две свёртки не начинаются на одной строке
            val startLine = java.util.Arrays.binarySearch(lineStarts, r.open).let { if (it >= 0) it else -it - 2 }
            if (!startLines.add(startLine)) continue
            if (nl > 0 && nl < text.length && text[nl - 1] == '\r') nl--
            while (stack.isNotEmpty() && stack.last().close <= r.open) stack.removeAt(stack.size - 1)
            try {
                val parent = stack.lastOrNull()?.fold
                val type = if (r.comment) FoldType.COMMENT else FoldType.CODE
                val fold = parent?.createChild(type, r.open) ?: Fold(type, area, r.open).also { roots += it }
                fold.endOffset = nl
                stack += Opened(fold, r.close)
            } catch (_: javax.swing.text.BadLocationException) {
            }
        }
        return roots
    }
}
