package avianfire

/** Грубый разбор текста объекта: какие операции (S, U, I, D) он выполняет над таблицей или представлением. */
object DependencyOps {
    private val comments = Regex("--[^\\n]*|/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)
    private val strings = Regex("'(?:[^']|'')*'")

    fun clean(source: String): String = source.replace(comments, " ").replace(strings, "''")

    /** Буквы операций в порядке S, U, I, D; [source] уже очищен через [clean]. */
    fun detect(source: String, relation: String): String {
        val n = "(?:\"${Regex.escape(relation)}\"|(?<![\\p{L}\\p{N}_$\"])${Regex.escape(relation)}(?![\\p{L}\\p{N}_$\"]))"
        val ci = RegexOption.IGNORE_CASE
        val delete = Regex("\\bdelete\\s+from\\s+$n", ci)
        val insert = Regex("\\binsert\\s+into\\s+$n", ci)
        val updateOrInsert = Regex("\\bupdate\\s+or\\s+insert\\s+into\\s+$n", ci)
        val merge = Regex("\\bmerge\\s+into\\s+$n", ci)
        val update = Regex("\\bupdate\\s+$n", ci)
        val select = Regex("\\b(?:from|join)\\s+$n", ci)
        val hasDelete = delete.containsMatchIn(source)
        val hasMerge = merge.containsMatchIn(source)
        val hasUpdateOrInsert = updateOrInsert.containsMatchIn(source)
        // Найденные операторы вырезаются, чтобы DELETE FROM не считался выборкой, а UPDATE OR INSERT вставкой и обновлением.
        val rest = source.replace(delete, " ").replace(updateOrInsert, " ").replace(merge, " ")
        val sb = StringBuilder()
        if (select.containsMatchIn(rest)) sb.append('S')
        if (hasUpdateOrInsert || hasMerge || update.containsMatchIn(rest)) sb.append('U')
        if (hasUpdateOrInsert || hasMerge || insert.containsMatchIn(rest)) sb.append('I')
        if (hasDelete) sb.append('D')
        return sb.toString()
    }

    /**
     * Операции над полями [fields] таблицы [relation]: приближённо, по тексту операторов, в которых таблица встречается.
     * I: поле в списке колонок INSERT; U: поле слева от `=` в SET; S: поле упомянуто иначе.
     * Если поле нашлось в зависимостях, но ни одна эвристика не сработала, считается выборкой.
     */
    fun detectFields(source: String, relation: String, fields: Collection<String>): Map<String, String> {
        val n = "(?:\"${Regex.escape(relation)}\"|(?<![\\p{L}\\p{N}_$\"])${Regex.escape(relation)}(?![\\p{L}\\p{N}_$\"]))"
        val ci = RegexOption.IGNORE_CASE
        val mention = Regex(n, ci)
        val insertCols = Regex("\\binsert\\s+into\\s+$n\\s*\\(([^)]*)\\)", ci)
        val setClause = Regex("\\bupdate\\s+$n(?:\\s+(?!set\\b)[\\p{L}\\p{N}_$]+)?\\s+set\\s+(.*?)(?=\\bwhere\\b|\\breturning\\b|$)", setOf(ci, RegexOption.DOT_MATCHES_ALL))
        val assigned = Regex("(?:^|,)\\s*(?:[\\p{L}\\p{N}_$]+\\.)?\"?([\\p{L}\\p{N}_$]+)\"?\\s*=(?!=)")
        val result = fields.associateWith { StringBuilder() }
        fun mark(field: String, op: Char) {
            val sb = result.entries.firstOrNull { it.key.equals(field, true) }?.value ?: return
            if (op !in sb) sb.append(op)
        }
        for (statement in source.split(';')) {
            if (!mention.containsMatchIn(statement)) continue
            var text = statement
            insertCols.find(text)?.let { m ->
                m.groupValues[1].split(',').map { it.trim().trim('"') }.forEach { if (it.isNotEmpty()) mark(it, 'I') }
                text = text.replace(m.value, " ")
            }
            setClause.find(text)?.let { m ->
                val clause = m.groupValues[1]
                assigned.findAll(clause).forEach { a -> mark(a.groupValues[1], 'U') }
                // Поле слева от «=» в SET само по себе выборкой не считается.
                val stripped = assigned.replace(clause) { r -> r.value.replace(r.groupValues[1], " ") }
                text = text.replaceRange(m.groups[1]!!.range, stripped)
            }
            for (f in fields) {
                if (Regex("(?<![\\p{L}\\p{N}_$])${Regex.escape(f)}(?![\\p{L}\\p{N}_$])", ci).containsMatchIn(text)) mark(f, 'S')
            }
        }
        return result.mapValues { (_, sb) -> if (sb.isEmpty()) "S" else "SUI".filter { it in sb } }
    }
}

/** Достаёт из текста процедуры строковые литералы операторов EXECUTE STATEMENT, чтобы разобрать их как SQL. */
object ExecuteStatements {
    private sealed interface Token
    private class Lit(val text: String) : Token
    private class Word(val text: String) : Token
    private class Sym(val ch: Char) : Token

    private fun tokenize(src: String): List<Token> {
        val out = ArrayList<Token>()
        var i = 0
        while (i < src.length) {
            val c = src[i]
            when {
                c == '-' && src.startsWith("--", i) -> i = src.indexOf('\n', i).let { if (it < 0) src.length else it }
                c == '/' && src.startsWith("/*", i) -> i = src.indexOf("*/", i + 2).let { if (it < 0) src.length else it + 2 }
                c == '\'' -> {
                    val sb = StringBuilder()
                    i++
                    while (i < src.length) {
                        if (src[i] == '\'') { if (i + 1 < src.length && src[i + 1] == '\'') { sb.append('\''); i += 2; continue } else break }
                        sb.append(src[i]); i++
                    }
                    i++
                    out += Lit(sb.toString())
                }
                c.isLetter() || c == '_' -> {
                    val start = i
                    while (i < src.length && (src[i].isLetterOrDigit() || src[i] == '_' || src[i] == '$')) i++
                    out += Word(src.substring(start, i))
                }
                c.isWhitespace() -> i++
                else -> { out += Sym(c); i++ }
            }
        }
        return out
    }

    /**
     * Все строковые литералы объекта через пробел. Нужны, когда запрос собирается в переменной заранее
     * (`sql = '… round(x) …'; execute statement :sql;`): [literals] такой запрос не видит.
     */
    fun allLiterals(source: String): String = tokenize(source).filterIsInstance<Lit>().joinToString(" ") { it.text }

    /**
     * Литералы всех операторов EXECUTE STATEMENT одного объекта, через пробел. Запрос в переменной (`execute statement :sql`)
     * не разбирается, из запроса, собранного через `||`, берутся только литеральные части.
     */
    fun literals(source: String): String {
        val tokens = tokenize(source)
        val sb = StringBuilder()
        var i = 0
        while (i < tokens.size - 1) {
            val a = tokens[i]; val b = tokens[i + 1]
            if (a is Word && a.text.equals("execute", true) && b is Word && b.text.equals("statement", true)) {
                i += 2
                while (i < tokens.size && !(tokens[i] is Sym && (tokens[i] as Sym).ch == ';')) {
                    (tokens[i] as? Lit)?.let { sb.append(it.text).append(' ') }
                    i++
                }
            } else i++
        }
        return sb.toString().trim()
    }
}
