package avianfire

/** Столбец списка выбора CTE: [name] имя результата (null, если не определить), [qualifier] и [col] исходное поле, если это просто поле, [star] «*» (пусто) или «алиас.*». */
class CteItem(val name: String?, val qualifier: String?, val col: String?, val star: String?)

/** Одно выражение `WITH имя [(поля)] AS (тело)`: [declared] явный список полей, [body] текст тела (комментарии убраны, строки замаскированы). */
class Cte(val name: String, val declared: List<String>?, val body: String, val items: List<CteItem>)

/** Разбор выражений `WITH` оператора для автодополнения: какие есть CTE и какие у них поля. */
object CteParser {
    private val head = Regex("\\bwith\\s+(?:recursive\\s+)?($IDENT)\\s*(?:\\(([^)]*)\\))?\\s*as\\s*\\(", RegexOption.IGNORE_CASE)
    private val next = Regex("^\\s*,\\s*($IDENT)\\s*(?:\\(([^)]*)\\))?\\s*as\\s*\\(", RegexOption.IGNORE_CASE)
    private val selectWord = Regex("\\bselect\\b", RegexOption.IGNORE_CASE)
    private val fromWord = Regex("\\bfrom\\b", RegexOption.IGNORE_CASE)
    private val modifiers = Regex("^\\s*(?:(?:distinct|all)\\s+|(?:first|skip)\\s+(?:\\d+|:[\\w$]+|\\([^)]*\\))\\s+)+", RegexOption.IGNORE_CASE)
    private val starAll = Regex("^\\s*\\*\\s*$")
    private val starOf = Regex("^\\s*($IDENT)\\s*\\.\\s*\\*\\s*$")
    private val withAs = Regex("^(.*?)\\s+as\\s+($IDENT)\\s*$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val simple = Regex("^\\s*(?:($IDENT)\\s*\\.\\s*)?($IDENT)\\s*$")
    private val trailing = Regex("^(.*[\\p{L}\\p{N}_$\"')])\\s+($IDENT)\\s*$", RegexOption.DOT_MATCHES_ALL)
    private val notAlias = setOf("null", "not", "is", "and", "or", "like", "in", "between", "end", "then", "else", "when", "distinct", "containing", "starting", "similar", "to", "escape", "collate", "from")

    /** Комментарии заменяются пробелами, содержимое строк буквами `x` (кавычки остаются), длина текста не меняется. */
    fun mask(text: String): String {
        val sb = StringBuilder(text.length)
        var i = 0
        val n = text.length
        while (i < n) {
            when {
                text.startsWith("--", i) -> { while (i < n && text[i] != '\n') { sb.append(' '); i++ } }
                text.startsWith("/*", i) -> {
                    val e = text.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 }
                    while (i < e) { sb.append(if (text[i] == '\n') '\n' else ' '); i++ }
                }
                text[i] == '\'' -> {
                    sb.append('\''); i++
                    while (i < n) {
                        if (text[i] == '\'') { if (i + 1 < n && text[i + 1] == '\'') { sb.append("xx"); i += 2; continue } else break }
                        sb.append('x'); i++
                    }
                    if (i < n) { sb.append('\''); i++ }
                }
                else -> { sb.append(text[i]); i++ }
            }
        }
        return sb.toString()
    }

    private fun close(masked: String, open: Int): Int {
        var depth = 0
        for (i in open until masked.length) {
            if (masked[i] == '(') depth++ else if (masked[i] == ')') { depth--; if (depth == 0) return i }
        }
        return -1
    }

    fun parse(statement: String): List<Cte> {
        val masked = mask(statement)
        val result = ArrayList<Cte>()
        var consumed = 0
        for (m in head.findAll(masked)) {
            if (m.range.first < consumed) continue
            var name = m.groupValues[1]
            var declared = m.groupValues[2]
            var open = m.range.last
            while (true) {
                val end = close(masked, open)
                val bodyEnd = if (end < 0) masked.length else end
                val body = masked.substring(open + 1, bodyEnd)
                result += Cte(name, declared.takeIf { it.isNotBlank() }?.split(',')?.map { it.trim() }, body, items(body))
                consumed = bodyEnd + 1
                if (end < 0) break
                val more = next.find(masked.substring(end + 1)) ?: break
                name = more.groupValues[1]
                declared = more.groupValues[2]
                open = end + 1 + more.range.last
            }
        }
        return result
    }

    /** Столбцы первого `SELECT` верхнего уровня тела (у `UNION` они одни и те же). */
    private fun items(body: String): List<CteItem> {
        // всё внутри скобок гасится: запятые и слова подзапросов не мешают
        val top = StringBuilder(body)
        var depth = 0
        for (i in body.indices) {
            val c = body[i]
            if (c == '(') { depth++; top.setCharAt(i, ' ') } else if (c == ')') { depth--; top.setCharAt(i, ' ') } else if (depth > 0) top.setCharAt(i, ' ')
        }
        val t = top.toString()
        val sel = selectWord.find(t) ?: return emptyList()
        val from = fromWord.find(t, sel.range.last + 1)?.range?.first ?: t.length
        var start = sel.range.last + 1
        val list = ArrayList<String>()
        for (i in start until from) if (t[i] == ',') { list += body.substring(start, i); start = i + 1 }
        list += body.substring(start, from)
        val result = ArrayList<CteItem>()
        list.forEachIndexed { index, raw ->
            val text = if (index == 0) raw.replaceFirst(modifiers, "") else raw
            result += item(text) ?: return@forEachIndexed
        }
        return result
    }

    private fun item(text: String): CteItem? {
        if (starAll.matches(text)) return CteItem(null, null, null, "")
        starOf.find(text)?.let { return CteItem(null, null, null, it.groupValues[1]) }
        val plain = simple.find(text)
        if (plain != null) return CteItem(unquote(plain.groupValues[2]), plain.groupValues[1].takeIf { it.isNotEmpty() }, unquote(plain.groupValues[2]), null)
        val alias = withAs.find(text)?.let { it.groupValues[2] to it.groupValues[1] }
            ?: trailing.find(text)?.takeIf { it.groupValues[2].lowercase() !in notAlias }?.let { it.groupValues[2] to it.groupValues[1] }
            ?: return null
        val src = simple.find(alias.second)
        return CteItem(unquote(alias.first), src?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }, src?.let { unquote(it.groupValues[2]) }, null)
    }
}
