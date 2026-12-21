package avianfire

import avianfire.debug.Block
import avianfire.debug.PsqlParser
import avianfire.debug.SubRoutineDecl
import avianfire.debug.VarDecl

/**
 * Что видно в позиции курсора внутри процедуры или `EXECUTE BLOCK` с локальными подпрограммами (`DECLARE FUNCTION/PROCEDURE`).
 * Внутри подпрограммы видны только её параметры и переменные (не родителя), а также подпрограммы, объявленные выше, и она сама.
 */
object LocalScopes {
    /** [vars]: параметры и переменные подпрограммы, в которой стоит курсор (null вне подпрограмм); [rootVars]: переменные верхнего блока. */
    class Scope(val vars: List<Pair<String, String>>?, val routines: List<Pair<String, String>>, val rootVars: List<Pair<String, String>>)

    /**
     * Где в [source] (объявления и тело без заголовка) описана переменная или параметр [name], видимый в позиции [offset]: сначала в
     * самой внутренней подпрограмме, содержащей позицию (её `DECLARE VARIABLE` или список параметров), затем в охватывающих; null, если не найдено.
     * Параметры самой процедуры, чей заголовок вне [source], не ищутся.
     */
    fun declarationAt(source: String, offset: Int, name: String): Int? {
        val root = try { PsqlParser.parse(source) } catch (_: Exception) { return null }
        val chain = ArrayList<SubRoutineDecl>()
        var block: Block = root
        while (true) {
            val inside = block.decls.filterIsInstance<SubRoutineDecl>().firstOrNull { offset >= it.span.start && offset <= it.span.end } ?: break
            chain += inside
            block = inside.body
        }
        val n = Regex.escape(name)
        fun variable(b: Block): Int? {
            val d = b.decls.filterIsInstance<VarDecl>().firstOrNull { it.name.equals(name, ignoreCase = true) } ?: return null
            return Regex("(?i)\\bdeclare\\s+(?:variable\\s+)?($n)(?![\\w$])").find(source, d.span.start)?.groups?.get(1)?.range?.first ?: d.span.start
        }
        for (sub in chain.asReversed()) {
            variable(sub.body)?.let { return it }
            if ((sub.inputs + sub.outputs).any { it.name.equals(name, ignoreCase = true) }) {
                val header = source.substring(sub.span.start, sub.body.span.start.coerceAtLeast(sub.span.start))
                val from = header.indexOf('(').coerceAtLeast(0)
                Regex("(?i)(?<![:\\w$.])$n(?![\\w$])").find(header, from)?.let { return sub.span.start + it.range.first }
            }
        }
        return variable(root)
    }

    fun signature(it: SubRoutineDecl): String {
        // параметры с типами и значениями по умолчанию: по этой строке строится и подсказка при вводе вызова (`ParamHint`)
        val params = it.inputs.joinToString(", ") { p -> p.name + " " + p.type + (p.default?.let { d -> " = $d" } ?: "") }
        val tail = it.returnType?.let { r -> " : $r" } ?: if (it.outputs.isNotEmpty()) " → " + it.outputs.joinToString(", ") { p -> p.name + " " + p.type } else ""
        return (if (it.isFunction) t("completion.localFunction") else t("completion.localProcedure")) + " (" + params + ")" + tail
    }

    /** Область видимости в позиции [offset] текста [source] (объявления и тело без заголовка); null, если текст не разбирается. */
    fun at(source: String, offset: Int): Scope? {
        val root = try { PsqlParser.parse(source) } catch (_: Exception) { return null }
        val routines = ArrayList<Pair<String, String>>()
        var vars: List<Pair<String, String>>? = null
        var block: Block = root
        while (true) {
            val subs = block.decls.filterIsInstance<SubRoutineDecl>()
            subs.filter { it.span.end <= offset || (offset >= it.span.start && offset <= it.span.end) }.forEach { routines += it.name to signature(it) }
            val inside = subs.firstOrNull { offset >= it.span.start && offset <= it.span.end } ?: break
            vars = inside.inputs.map { it.name to it.type } + inside.outputs.map { it.name to it.type } +
                inside.body.decls.filterIsInstance<VarDecl>().map { it.name to it.type }
            block = inside.body
        }
        return Scope(vars, routines, root.decls.filterIsInstance<VarDecl>().map { it.name to it.type })
    }
}
