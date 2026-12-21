package avianfire.debug

/** Переменная процедуры. [type] это реальный тип SQL для `CAST` (null, если неизвестен). */
class Variable(val name: String, val type: String?, var value: Any?)

/**
 * Тип для `CAST`: у строки длиннее 8191 символа в соединении UTF8 (4 байта на символ) сервер отвечает «Implementation limit exceeded»
 * (предел 32765 байт), например на параметре `VARCHAR(16383)`. Если значение короче, тип сужается до `VARCHAR(8191)`: значение от этого не меняется.
 */
fun castType(type: String, value: Any? = null): String {
    val m = Regex("^\\s*(?:VARCHAR|CHAR(?:ACTER)?(?:\\s+VARYING)?)\\s*\\(\\s*(\\d+)\\s*\\)(.*)$", RegexOption.IGNORE_CASE).find(type) ?: return type
    val n = m.groupValues[1].toInt()
    if (n <= 8191) return type
    if (value is String && value.length > 8191) return type
    return "VARCHAR(8191)" + m.groupValues[2]
}

/** Запрос с `?` вместо переменных и значения параметров по порядку. */
class BoundSql(val sql: String, val params: List<Any?>)

/** Внешнее имя переменной в хранилище: без кавычек в верхнем регистре, в кавычках как есть. */
fun normalizeName(name: String): String =
    if (name.length > 1 && name.startsWith("\"") && name.endsWith("\"")) name.substring(1, name.length - 1).replace("\"\"", "\"") else name.uppercase()

/**
 * Подставляет переменные в текст запроса или выражения: `:имя` (и, в выражениях, голое имя) заменяется на `CAST(? AS тип)`.
 * Тип нужен серверу: в `? + ?` тип параметров неизвестен. Контекстная переменная `ROW_COUNT` и поля курсора `курсор.поле` тоже
 * подставляются значениями.
 */
object SqlBinder {
    fun bind(text: String, scope: (String) -> Variable?, rowCount: Int, cursorField: (String, String) -> Pair<Boolean, Any?>, bare: Boolean): BoundSql {
        val toks = PsqlLexer.tokenize(text)
        val out = StringBuilder()
        val params = ArrayList<Any?>()
        var pos = 0
        fun cast(type: String?, value: Any?) = if (type == null) "?" else "CAST(? AS ${castType(type, value)})"
        var i = 0
        while (i < toks.size) {
            val t = toks[i]
            if (t.kind == TokKind.EOF) break
            val prev = toks.getOrNull(i - 1)
            val next = toks.getOrNull(i + 1)
            val afterDot = prev != null && prev.isSym('.') && prev.end == t.start
            var consumedTo = -1
            var replacement: String? = null
            // запись с полем: `NEW.ПОЛЕ` и `:NEW.ПОЛЕ` в триггере (переменная с именем «NEW.ПОЛЕ»)
            val fieldTok = toks.getOrNull(i + 3)
            val colonField = t.isSym(':') && next != null && (next.kind == TokKind.WORD || next.kind == TokKind.QIDENT) && next.start == t.end &&
                toks.getOrNull(i + 2)?.let { it.isSym('.') && it.start == next.end } == true && fieldTok != null && (fieldTok.kind == TokKind.WORD || fieldTok.kind == TokKind.QIDENT)
            val colonRecord = if (colonField) scope(normalizeName(next.text) + "." + normalizeName(fieldTok.text)) else null
            when {
                colonRecord != null -> {
                    replacement = cast(colonRecord.type, colonRecord.value); params += colonRecord.value; consumedTo = i + 3
                }
                t.kind == TokKind.WORD && !afterDot && next?.isSym('.') == true && next.start == t.end &&
                    toks.getOrNull(i + 2)?.let { it.kind == TokKind.WORD || it.kind == TokKind.QIDENT } == true &&
                    scope(normalizeName(t.text) + "." + normalizeName(toks[i + 2].text)) != null -> {
                    val record = scope(normalizeName(t.text) + "." + normalizeName(toks[i + 2].text))!!
                    replacement = cast(record.type, record.value); params += record.value; consumedTo = i + 2
                }
                t.isSym(':') && next != null && (next.kind == TokKind.WORD || next.kind == TokKind.QIDENT) && next.start == t.end -> {
                    val v = scope(normalizeName(next.text))
                    if (v != null && !(toks.getOrNull(i + 2)?.isSym('.') == true && toks.getOrNull(i + 2)!!.start == next.end)) {
                        replacement = cast(v.type, v.value); params += v.value; consumedTo = i + 1
                    }
                }
                t.kind == TokKind.WORD && !afterDot && next?.isSym('.') == true && next.start == t.end && toks.getOrNull(i + 2)?.let { it.kind == TokKind.WORD || it.kind == TokKind.QIDENT } == true -> {
                    val (found, value) = cursorField(normalizeName(t.text), normalizeName(toks[i + 2].text))
                    if (found) { replacement = "?"; params += value; consumedTo = i + 2 }
                }
                t.kind == TokKind.WORD && t.text.equals("ROW_COUNT", true) && !afterDot -> {
                    replacement = "CAST(? AS INTEGER)"; params += rowCount; consumedTo = i
                }
                bare && (t.kind == TokKind.WORD || t.kind == TokKind.QIDENT) && !afterDot && !(prev?.isSym(':') == true && prev.end == t.start) &&
                    !(next?.isSym('(') == true) && !(next?.isSym('.') == true) -> {
                    val v = scope(normalizeName(t.text))
                    if (v != null) { replacement = cast(v.type, v.value); params += v.value; consumedTo = i }
                }
            }
            if (replacement != null) {
                out.append(text, pos, t.start).append(replacement)
                pos = toks[consumedTo].end
                i = consumedTo + 1
            } else {
                i++
            }
        }
        out.append(text, pos, text.length)
        return BoundSql(out.toString(), params)
    }
}
