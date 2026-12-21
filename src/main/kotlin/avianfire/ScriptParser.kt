package avianfire

import java.util.regex.Pattern

/**
 * Один оператор скрипта. [offset] смещение его первого символа в исходном тексте (с учётом baseOffset); [end] смещение за терминатором
 * (`;`, `^`): весь оператор вместе с ним занимает `offset until end`. У последнего оператора без терминатора это конец его текста.
 */
class SqlStatement(val text: String, val offset: Int, var end: Int = offset + text.length)

/**
 * Делит скрипт на операторы: учитывает строки, идентификаторы в кавычках, комментарии
 * и смену терминатора командой `SET TERM`. Сами команды `SET TERM` в результат не попадают.
 */
object ScriptParser {
    private val setTerm = Pattern.compile("SET\\s+TERM\\s+(\\S+)", Pattern.CASE_INSENSITIVE)

    fun parse(src: String, baseOffset: Int = 0): List<SqlStatement> {
        val result = ArrayList<SqlStatement>()
        val buf = StringBuilder()
        var term = ";"
        var start = -1
        var hasCode = false
        var i = 0
        val n = src.length

        // EXECUTE BLOCK при обычном терминаторе «;» содержит точки с запятой внутри: оператор заканчивается на END, закрывающем блок.
        var firstWord: String? = null
        var secondWord: String? = null
        var blockMode = false
        var blockStarted = false
        var depth = 0

        fun flush() {
            if (hasCode) result += SqlStatement(buf.toString().trim(), baseOffset + start)
            buf.setLength(0)
            start = -1
            hasCode = false
            firstWord = null; secondWord = null
            blockMode = false; blockStarted = false; depth = 0
        }

        fun take(from: Int, to: Int) {
            if (start < 0) start = from
            buf.append(src, from, to)
        }

        while (i < n) {
            val c = src[i]
            if (buf.isEmpty() && c.isWhitespace()) { i++; continue }

            if (!hasCode && (c == 's' || c == 'S')) {
                val m = setTerm.matcher(src)
                m.region(i, n)
                if (m.lookingAt()) {
                    var newTerm = m.group(1)
                    var j = m.end()
                    if (newTerm.length > term.length && newTerm.endsWith(term)) {
                        newTerm = newTerm.dropLast(term.length) // «SET TERM ^;» без пробела
                    } else {
                        var k = j
                        while (k < n && (src[k] == ' ' || src[k] == '\t')) k++
                        if (src.startsWith(term, k)) j = k + term.length
                    }
                    term = newTerm
                    buf.setLength(0)
                    start = -1
                    i = j
                    continue
                }
            }

            if (src.startsWith(term, i) && !(blockMode && term == ";" && !(blockStarted && depth == 0))) {
                val before = result.size
                flush()
                i += term.length
                if (result.size > before) result.last().end = baseOffset + i
                continue
            }
            if (src.startsWith("--", i)) {
                val end = src.indexOf('\n', i).let { if (it < 0) n else it }
                take(i, end)
                i = end
                continue
            }
            if (src.startsWith("/*", i)) {
                val end = src.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 }
                take(i, end)
                i = end
                continue
            }
            if (c == '\'' || c == '"') {
                var j = i + 1
                while (j < n) {
                    if (src[j] == c) {
                        if (j + 1 < n && src[j + 1] == c) j += 2 else { j++; break }
                    } else {
                        j++
                    }
                }
                take(i, j)
                hasCode = true
                i = j
                continue
            }
            if ((c.isLetter() || c == '_') && (i == 0 || !(src[i - 1].isLetterOrDigit() || src[i - 1] == '_' || src[i - 1] == '$'))) {
                var j = i
                while (j < n && (src[j].isLetterOrDigit() || src[j] == '_' || src[j] == '$')) j++
                val word = src.substring(i, j).lowercase()
                if (firstWord == null) firstWord = word else if (secondWord == null) secondWord = word
                if (firstWord == "execute" && secondWord == "block") blockMode = true
                if (blockMode) {
                    when (word) {
                        "begin" -> { depth++; blockStarted = true }
                        "case" -> depth++
                        "end" -> depth--
                    }
                }
                take(i, j)
                hasCode = true
                i = j
                // END, закрывающий блок, заканчивает оператор и без «;» (так выполняют такие скрипты IBExpert и isql)
                if (blockMode && term == ";" && blockStarted && depth == 0 && word == "end") {
                    val before = result.size
                    flush()
                    var k = i
                    while (k < n && (src[k] == ' ' || src[k] == '\t' || src[k] == '\r')) k++
                    if (k < n && src[k] == ';') i = k + 1
                    if (result.size > before) result.last().end = baseOffset + i
                }
                continue
            }
            take(i, i + 1)
            if (!c.isWhitespace()) hasCode = true
            i++
        }
        flush()
        return result
    }
}
