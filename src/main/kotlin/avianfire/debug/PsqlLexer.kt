package avianfire.debug

enum class TokKind { WORD, QIDENT, STRING, NUMBER, SYM, EOF }

/** Лексема PSQL: [start, end) в исходном тексте. */
class Tok(val kind: TokKind, val text: String, val start: Int, val end: Int) {
    fun isWord(w: String) = kind == TokKind.WORD && text.equals(w, ignoreCase = true)
    fun isSym(c: Char) = kind == TokKind.SYM && text[0] == c
    override fun toString() = text
}

/** Разбивает текст PSQL на лексемы; комментарии и пробелы отбрасываются. */
object PsqlLexer {
    /** [onComment] получает [начало, конец) каждого комментария (`--` до перевода строки, `/* … */`); сами комментарии в результат не входят. */
    fun tokenize(src: String, onComment: ((Int, Int) -> Unit)? = null): List<Tok> {
        val out = ArrayList<Tok>()
        var i = 0
        val n = src.length
        fun wordStart(c: Char) = c.isLetter() || c == '_' || c == '$'
        fun wordPart(c: Char) = c.isLetterOrDigit() || c == '_' || c == '$'
        while (i < n) {
            val c = src[i]
            when {
                c.isWhitespace() -> i++
                src.startsWith("--", i) -> { val e = src.indexOf('\n', i).let { if (it < 0) n else it }; onComment?.invoke(i, e); i = e }
                src.startsWith("/*", i) -> { val e = src.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 }; onComment?.invoke(i, e); i = e }
                (c == 'q' || c == 'Q') && i + 2 < n && src[i + 1] == '\'' && (i == 0 || !wordPart(src[i - 1])) -> {
                    val open = src[i + 2]
                    val close = when (open) { '(' -> ')'; '[' -> ']'; '{' -> '}'; '<' -> '>'; else -> open }
                    val e = src.indexOf("$close'", i + 3).let { if (it < 0) n else it + 2 }
                    out += Tok(TokKind.STRING, src.substring(i, e), i, e); i = e
                }
                c == '\'' -> { val e = skipQuoted(src, i); out += Tok(TokKind.STRING, src.substring(i, e), i, e); i = e }
                c == '"' -> { val e = skipQuoted(src, i); out += Tok(TokKind.QIDENT, src.substring(i, e), i, e); i = e }
                c.isDigit() || (c == '.' && i + 1 < n && src[i + 1].isDigit()) -> {
                    var e = i
                    while (e < n && (src[e].isDigit() || src[e] == '.')) e++
                    if (e < n && (src[e] == 'e' || src[e] == 'E') && e + 1 < n && (src[e + 1].isDigit() || ((src[e + 1] == '+' || src[e + 1] == '-') && e + 2 < n && src[e + 2].isDigit()))) {
                        e += 2
                        while (e < n && src[e].isDigit()) e++
                    }
                    out += Tok(TokKind.NUMBER, src.substring(i, e), i, e); i = e
                }
                wordStart(c) -> {
                    var e = i + 1
                    while (e < n && wordPart(src[e])) e++
                    out += Tok(TokKind.WORD, src.substring(i, e), i, e); i = e
                }
                else -> { out += Tok(TokKind.SYM, c.toString(), i, i + 1); i++ }
            }
        }
        out += Tok(TokKind.EOF, "", n, n)
        return out
    }

    private fun skipQuoted(s: String, from: Int): Int {
        val q = s[from]
        var j = from + 1
        while (j < s.length) {
            if (s[j] == q) { if (j + 1 < s.length && s[j + 1] == q) j += 2 else return j + 1 } else j++
        }
        return s.length
    }
}
