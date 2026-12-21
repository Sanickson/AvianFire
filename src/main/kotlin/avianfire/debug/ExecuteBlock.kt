package avianfire.debug

/** Параметр `EXECUTE BLOCK`: у входного [default] это значение, с которым блок будет запущен (`= 5`, `= ?`, `= current_date`). */
class BlockParam(val name: String, val type: String, val default: String?)

/**
 * Разобранный `EXECUTE BLOCK`: [inputs] и [outputs], [display] (текст целиком, как в редакторе) и [body] (тот же текст, где всё
 * до `AS` включительно, строки `SET TERM` и завершающие `^` и `;` заменены пробелами: так отладчик видит тело, а номера строк остаются).
 */
class BlockDef(val inputs: List<BlockParam>, val outputs: List<BlockParam>, val display: String, val body: String)

object ExecuteBlockParser {
    private val setTerm = Regex("(?im)^[ \\t]*set\\s+term\\b[^\\r\\n]*")

    private fun blank(text: String, from: Int, to: Int): String {
        val sb = StringBuilder(text)
        for (i in from until to) if (sb[i] != '\n' && sb[i] != '\r') sb[i] = ' '
        return sb.toString()
    }

    /** Текст начинается с `EXECUTE BLOCK` (комментарии и `SET TERM` перед ним не мешают). */
    fun isBlock(text: String): Boolean {
        val toks = PsqlLexer.tokenize(setTerm.replace(text) { " ".repeat(it.value.length) }).filter { it.kind != TokKind.EOF }
        return toks.size >= 2 && toks[0].isWord("EXECUTE") && toks[1].isWord("BLOCK")
    }

    /** null, если это не `EXECUTE BLOCK`; [PsqlParseException], если блок разобрать не удалось. */
    fun parse(input: String): BlockDef? {
        val text = avianfire.LineEnding.unify(input) // смещения в тексте блока считаются по `\n`, как в редакторе отладки
        val cleaned = setTerm.replace(text) { " ".repeat(it.value.length) }
        val toks = PsqlLexer.tokenize(cleaned).filter { it.kind != TokKind.EOF }
        if (toks.size < 2 || !toks[0].isWord("EXECUTE") || !toks[1].isWord("BLOCK")) return null
        var i = 2
        fun fail(message: String): Nothing = throw PsqlParseException(message, toks.getOrNull(i)?.start ?: cleaned.length)
        fun closing(open: Int): Int {
            var depth = 0
            for (k in open until toks.size) {
                if (toks[k].isSym('(')) depth++
                if (toks[k].isSym(')')) { depth--; if (depth == 0) return k }
            }
            fail("unbalanced parentheses in the EXECUTE BLOCK header")
        }
        fun params(inner: String, withDefault: Boolean): List<BlockParam> = splitTopLevel(inner).map { item ->
            val t = PsqlLexer.tokenize(item).filter { it.kind != TokKind.EOF }
            val nameTok = t.firstOrNull()?.takeIf { it.kind == TokKind.WORD || it.kind == TokKind.QIDENT } ?: fail("parameter name expected: $item")
            var depth = 0
            var eq = -1
            for (k in 1 until t.size) {
                if (t[k].isSym('(')) depth++
                if (t[k].isSym(')')) depth--
                if (depth == 0 && t[k].isSym('=')) { eq = k; break }
            }
            val typeEnd = if (eq >= 0) t[eq].start else item.length
            val type = item.substring(nameTok.end, typeEnd).trim()
            if (type.isEmpty()) fail("parameter type expected: $item")
            val default = if (eq >= 0 && withDefault) item.substring(t[eq].end).trim().takeIf { it.isNotEmpty() } else null
            BlockParam(normalizeName(nameTok.text), type, default)
        }
        var inputs = emptyList<BlockParam>()
        var outputs = emptyList<BlockParam>()
        if (toks.getOrNull(i)?.isSym('(') == true) {
            val close = closing(i)
            inputs = params(cleaned.substring(toks[i].end, toks[close].start), withDefault = true)
            i = close + 1
        }
        if (toks.getOrNull(i)?.isWord("RETURNS") == true) {
            i++
            if (toks.getOrNull(i)?.isSym('(') != true) fail("( expected after RETURNS")
            val close = closing(i)
            outputs = params(cleaned.substring(toks[i].end, toks[close].start), withDefault = false)
            i = close + 1
        }
        val asTok = toks.getOrNull(i)?.takeIf { it.isWord("AS") } ?: fail("AS expected in the EXECUTE BLOCK header")
        var body = blank(cleaned, 0, asTok.end)
        var end = body.length
        while (end > asTok.end && (body[end - 1] == '^' || body[end - 1] == ';' || body[end - 1].isWhitespace())) end--
        body = blank(body, end, body.length)
        return BlockDef(inputs, outputs, text, body)
    }
}
