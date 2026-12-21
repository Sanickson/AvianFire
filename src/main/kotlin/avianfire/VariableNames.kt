package avianfire

import avianfire.debug.PsqlLexer
import avianfire.debug.TokKind

/**
 * Имена переменных и параметров PSQL, объявленных в тексте: `declare [variable] имя …`, входные и выходные параметры процедуры,
 * функции, триггера и `EXECUTE BLOCK`. Нужны подсветке: слово без двоеточия, которое здесь есть и больше ничем не подсвечено,
 * красится как переменная. Работает по лексемам, поэтому годится и для текста, который ещё набирается. Имена в верхнем регистре.
 */
object VariableNames {
    private const val MAX_LENGTH = 400_000

    /** [names]: объявленные имена; [routine]: в тексте есть заголовок процедуры, функции, триггера или `EXECUTE BLOCK`, то есть объявления видны целиком. */
    class Result(val names: Set<String>, val routine: Boolean)

    fun collect(text: String): Set<String> = analyze(text).names

    fun analyze(text: String): Result {
        if (text.length > MAX_LENGTH) return Result(emptySet(), false)
        var routine = false
        val tokens = PsqlLexer.tokenize(text)
        val out = HashSet<String>()
        fun word(i: Int) = tokens.getOrNull(i)?.takeIf { it.kind == TokKind.WORD }?.text?.lowercase()
        var header = false // между `procedure|function|trigger|execute block` и `as`
        var depth = 0
        var i = 0
        while (i < tokens.size) {
            val t = tokens[i]
            if (t.kind == TokKind.SYM) {
                when (t.text) {
                    "(" -> depth++
                    ")" -> if (depth > 0) depth--
                    ";" -> if (depth == 0) header = false
                    "," -> if (header && depth == 1) word(i + 1)?.let { out += it.uppercase() }
                }
                if (t.text == "(" && header && depth == 1) word(i + 1)?.let { out += it.uppercase() }
                i++
                continue
            }
            val w = word(i)
            when (w) {
                "procedure", "function", "trigger" ->
                    if (depth == 0 && word(i - 1) in setOf("create", "alter", "recreate", "declare")) { header = true; routine = true }
                "block" -> if (depth == 0 && word(i - 1) == "execute") { header = true; routine = true }
                "as" -> if (depth == 0) header = false
                "declare" -> {
                    // `declare variable x …` и `declare x …`; курсоры и подпрограммы переменными не считаются
                    var j = i + 1
                    if (word(j) == "variable") j++
                    val name = word(j)
                    if (name != null && name != "procedure" && name != "function" && name != "cursor" && word(j + 1) != "cursor" && word(j + 1) != "scroll") out += name.uppercase()
                }
            }
            i++
        }
        return Result(out, routine)
    }
}
