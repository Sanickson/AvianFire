package avianfire

import avianfire.debug.PsqlParser
import avianfire.debug.SubRoutineDecl

/**
 * Делит «тело» процедуры на локальные подпрограммы (`DECLARE FUNCTION/PROCEDURE … END;`) и главный блок `BEGIN … END` для вкладки
 * «Подпрограммы» ленивого режима. Комментарии между подпрограммами остаются у следующей. Если тело не разбирается, всё остаётся главным текстом.
 */
object SubRoutineSplit {
    class Result(val subs: List<String>, val main: String)

    private val header = Regex("""declare\s+(function|procedure)\s+("[^"]+"|\w+)""", RegexOption.IGNORE_CASE)

    fun split(body: String): Result {
        val root = try { PsqlParser.parse(body) } catch (_: Exception) { return Result(emptyList(), body) }
        val subs = root.decls.filterIsInstance<SubRoutineDecl>()
        if (subs.isEmpty() || subs.size != root.decls.size) return Result(emptyList(), body)
        var from = 0
        val list = ArrayList<String>()
        for (s in subs) {
            list += body.substring(from, s.span.end).trimStart('\r', '\n').trimEnd()
            from = s.span.end
        }
        return Result(list, body.substring(from).trimStart('\r', '\n'))
    }

    fun join(subs: List<String>, main: String): String = (subs.map { it.trimEnd() } + main).filter { it.isNotEmpty() }.joinToString("\n")

    /** Подпись для списка: имя подпрограммы и её вид; для текста без заголовка просто начало текста. */
    fun name(text: String): String = header.find(text)?.groupValues?.get(2) ?: text.trim().lineSequence().firstOrNull().orEmpty()

    fun isFunction(text: String): Boolean = header.find(text)?.groupValues?.get(1)?.equals("function", true) ?: false
}
