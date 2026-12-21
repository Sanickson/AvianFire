package avianfire

/** Именованные параметры `:имя` в тексте запроса: сервер знает только `?`, поэтому для плана они заменяются на `?`. */
object NamedParams {
    /** Заменяет `:имя` вне строк, кавычек и комментариев на `?`. Значения параметров плану не нужны. */
    fun toPositional(sql: String, placeholder: String = "?"): String = toPositional(sql) { placeholder }

    /** То же, но заменитель выбирается по имени параметра (`:имя` без двоеточия, как в тексте): например `cast(? as тип)` с типом из объявления. */
    fun toPositional(sql: String, placeholderFor: (String) -> String): String {
        val out = StringBuilder(sql.length)
        var i = 0
        val n = sql.length
        while (i < n) {
            val c = sql[i]
            when {
                c == '\'' || c == '"' -> {
                    val q = c
                    out.append(c); i++
                    while (i < n) {
                        out.append(sql[i])
                        if (sql[i] == q) { if (i + 1 < n && sql[i + 1] == q) { out.append(sql[i + 1]); i += 2; continue }; i++; break }
                        i++
                    }
                }
                c == '-' && i + 1 < n && sql[i + 1] == '-' -> {
                    while (i < n && sql[i] != '\n') out.append(sql[i++])
                }
                c == '/' && i + 1 < n && sql[i + 1] == '*' -> {
                    val end = sql.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 }
                    out.append(sql, i, end); i = end
                }
                c == ':' && i + 1 < n && (sql[i + 1].isLetter() || sql[i + 1] == '_') -> {
                    i++
                    val from = i
                    while (i < n && (sql[i].isLetterOrDigit() || sql[i] == '_' || sql[i] == '$')) i++
                    out.append(placeholderFor(sql.substring(from, i)))
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }
}
