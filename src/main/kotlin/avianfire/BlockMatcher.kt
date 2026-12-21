package avianfire

import avianfire.debug.PsqlLexer
import avianfire.debug.Tok
import avianfire.debug.TokKind

/**
 * Парные элементы PSQL: `begin` и `case` закрываются `end`, `(` закрывается `)`, `for select|execute`, `while` и обработчик
 * `when any|sqlcode|gdscode|sqlstate|exception` закрываются своим `do` (на том же уровне скобок). Работает по лексемам (комментарии, строки
 * и кавычки пропускаются), поэтому подходит и для текста, который ещё набирается: у непарного элемента просто нет пары.
 */
object BlockMatcher {
    enum class Kind { BLOCK, BRACKET }

    /** Диапазон [start, end) элемента под курсором и его пары (null: пара не найдена). */
    class Match(val kind: Kind, val word: IntRange, val partner: IntRange?)

    fun find(text: String, caret0: Int): Match? {
        // В конце строки с переводом `\r\n` курсор может стоять между `\r` и `\n`: выглядит как конец слова, но на символ правее
        var caret = caret0.coerceIn(0, text.length)
        while (caret > 0 && text[caret - 1] == '\r') caret--
        val tokens = PsqlLexer.tokenize(text)
        val partner = HashMap<Int, Int>()
        val candidates = ArrayList<Int>()
        val blocks = ArrayList<Int>()
        val brackets = ArrayList<Int>()
        val loops = ArrayList<Pair<Int, Int>>() // открытые `for`/`while`/`when`: индекс лексемы и глубина скобок
        for ((i, t) in tokens.withIndex()) {
            if (t.kind == TokKind.WORD) {
                // `:end`, `new.end`, `t.case`: это имя, а не слово блока
                val prev = tokens.getOrNull(i - 1)
                if (prev != null && prev.kind == TokKind.SYM && prev.end == t.start && (prev.text == ":" || prev.text == ".")) continue
                when (t.text.lowercase()) {
                    "begin", "case" -> { blocks += i; candidates += i }
                    "end" -> { candidates += i; pair(blocks, i, partner) }
                    "for" -> if (tokens.getOrNull(i + 1)?.text?.lowercase() in setOf("select", "execute", "with")) { loops += i to brackets.size; candidates += i }
                    "while" -> { loops += i to brackets.size; candidates += i }
                    "when" -> if (tokens.getOrNull(i + 1)?.text?.lowercase() in setOf("any", "sqlcode", "gdscode", "sqlstate", "exception")) { loops += i to brackets.size; candidates += i }
                    "do" -> {
                        candidates += i
                        if (loops.isNotEmpty() && loops.last().second == brackets.size) {
                            val o = loops.removeAt(loops.size - 1).first
                            partner[o] = i
                            partner[i] = o
                        }
                    }
                }
            } else if (t.kind == TokKind.SYM && (t.text == "(" || t.text == ")")) {
                candidates += i
                if (t.text == "(") brackets += i else pair(brackets, i, partner)
            }
        }
        fun word(i: Int) = tokens[i].kind == TokKind.WORD
        // слово под курсором (в том числе сразу после него), иначе скобка слева от курсора, иначе справа
        val at = candidates.firstOrNull { word(it) && caret >= tokens[it].start && caret <= tokens[it].end }
            ?: candidates.firstOrNull { !word(it) && tokens[it].start == caret - 1 }
            ?: candidates.firstOrNull { !word(it) && tokens[it].start == caret }
            ?: return null
        val a = tokens[at]
        val b = partner[at]?.let { tokens[it] }
        return Match(if (word(at)) Kind.BLOCK else Kind.BRACKET, range(a), b?.let { range(it) })
    }

    private fun range(t: Tok) = t.start until t.end

    private fun pair(open: MutableList<Int>, close: Int, partner: MutableMap<Int, Int>) {
        if (open.isEmpty()) return
        val o = open.removeAt(open.size - 1)
        partner[o] = close
        partner[close] = o
    }
}
