package avianfire

/** Объявление в начале тела: `DECLARE VARIABLE` или `DECLARE ... CURSOR`. */
class Declaration(
    val cursor: Boolean,
    var name: String,
    /** Для переменной: тип (с `NOT NULL`, если есть). Для курсора: текст запроса внутри скобок. */
    var type: String,
    var default: String?,
    /** Комментарий, стоявший перед объявлением. */
    var comment: String = "",
    /** `SCROLL`/`NO SCROLL` и т. п. перед CURSOR. */
    var cursorMode: String = "",
)

class TriggerHeader(
    var relation: String?,
    var active: Boolean,
    var after: Boolean,
    var events: List<String>,
    /** CONNECT, DISCONNECT, TRANSACTION START/COMMIT/ROLLBACK для триггеров базы. */
    var databaseEvent: String?,
    var position: Int,
)

class ParsedRoutine(
    val kind: Kind,
    val name: String,
    val inputs: List<ParamInfo>,
    val outputs: List<ParamInfo>,
    /** Тип возвращаемого значения функции. */
    val returns: String?,
    /** Слова между RETURNS и AS (например DETERMINISTIC). */
    val headerExtra: String,
    val trigger: TriggerHeader?,
    val declarations: List<Declaration>,
    /** Всё после объявлений: `begin ... end`, а также локальные подпрограммы. */
    val body: String,
)

/**
 * Разбор текста процедуры, функции или триггера для ленивого режима.
 * Если текст не удаётся разобрать без потерь, возвращается null и причина в [lastError].
 */
object RoutineParser {
    var lastError: String = ""

    /** Где в тексте последнего разбора начинается всё после `AS` (-1, если до `AS` разбор не дошёл); нужен, чтобы отделить заголовок от тела. */
    var lastBodyStart: Int = -1
        private set

    /** Заголовок (по `AS` включительно) и всё после него; null, если заголовок не разобрать. Объявления переменных остаются во второй части. */
    fun splitHeader(text: String): Pair<String, String>? {
        parse(text)
        val at = lastBodyStart
        return if (at < 0) null else text.substring(0, at) to text.substring(at)
    }

    private class Scanner(val s: String) {
        var i = 0

        /** Встретился комментарий среди пропущенного: в заголовке это повод отказаться от разбора, чтобы не потерять текст. */
        var commentSeen = false

        fun eof() = i >= s.length

        fun skipNoise(): String {
            val start = i
            while (i < s.length) {
                when {
                    s[i].isWhitespace() -> i++
                    s.startsWith("--", i) -> { commentSeen = true; i = s.indexOf('\n', i).let { if (it < 0) s.length else it } }
                    s.startsWith("/*", i) -> { commentSeen = true; i = s.indexOf("*/", i + 2).let { if (it < 0) s.length else it + 2 } }
                    else -> return s.substring(start, i)
                }
            }
            return s.substring(start, i)
        }

        fun word(): String? {
            skipNoise()
            if (eof()) return null
            val start = i
            if (s[i] == '"') {
                i = s.indexOf('"', i + 1).let { if (it < 0) s.length else it + 1 }
            } else {
                while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_' || s[i] == '$')) i++
                if (i == start) return null
            }
            return s.substring(start, i)
        }

        fun peekWord(): String? { val save = i; val w = word(); i = save; return w }

        fun accept(w: String): Boolean {
            val save = i
            val x = word()
            if (x != null && x.equals(w, true)) return true
            i = save
            return false
        }

        fun acceptChar(c: Char): Boolean {
            skipNoise()
            if (!eof() && s[i] == c) { i++; return true }
            return false
        }

        /** Читает содержимое скобок, когда следующий значимый символ `(`. */
        fun balanced(): String? {
            skipNoise()
            if (eof() || s[i] != '(') return null
            val start = i + 1
            var depth = 0
            while (i < s.length) {
                val c = s[i]
                when {
                    c == '\'' || c == '"' -> { i = skipQuoted(s, i); continue }
                    s.startsWith("--", i) -> { i = s.indexOf('\n', i).let { if (it < 0) s.length else it }; continue }
                    s.startsWith("/*", i) -> { i = s.indexOf("*/", i + 2).let { if (it < 0) s.length else it + 2 }; continue }
                    c == '(' -> depth++
                    c == ')' -> { depth--; if (depth == 0) { i++; return s.substring(start, i - 1) } }
                }
                i++
            }
            return null
        }

        /** Текст до `;` верхнего уровня (сама `;` поглощается). null, если `;` нет. */
        fun untilSemicolon(): String? {
            val start = i
            var depth = 0
            while (i < s.length) {
                val c = s[i]
                when {
                    c == '\'' || c == '"' -> { i = skipQuoted(s, i); continue }
                    s.startsWith("--", i) -> { i = s.indexOf('\n', i).let { if (it < 0) s.length else it }; continue }
                    s.startsWith("/*", i) -> { i = s.indexOf("*/", i + 2).let { if (it < 0) s.length else it + 2 }; continue }
                    c == '(' -> depth++
                    c == ')' -> depth--
                    c == ';' && depth == 0 -> { val r = s.substring(start, i); i++; return r }
                }
                i++
            }
            return null
        }
    }

    private fun skipQuoted(s: String, from: Int): Int {
        val q = s[from]
        var j = from + 1
        while (j < s.length) {
            if (s[j] == q) { if (j + 1 < s.length && s[j + 1] == q) j += 2 else return j + 1 } else j++
        }
        return s.length
    }

    /** Делит по запятым верхнего уровня (вне скобок и кавычек). */
    private fun splitTop(text: String): List<String> {
        val parts = ArrayList<String>()
        var depth = 0
        var start = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '\'' || c == '"' -> { i = skipQuoted(text, i); continue }
                c == '(' -> depth++
                c == ')' -> depth--
                c == ',' && depth == 0 -> { parts += text.substring(start, i); start = i + 1 }
            }
            i++
        }
        parts += text.substring(start)
        return parts.filter { it.isNotBlank() }
    }

    /** Индекс первого `=` или слова DEFAULT на верхнем уровне. */
    private fun defaultIndex(text: String): Int {
        var depth = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '\'' || c == '"' -> { i = skipQuoted(text, i); continue }
                c == '(' -> depth++
                c == ')' -> depth--
                depth == 0 && c == '=' -> return i
                depth == 0 && (c == 'd' || c == 'D') && text.regionMatches(i, "default", 0, 7, true) &&
                    (i == 0 || !text[i - 1].let { it.isLetterOrDigit() || it == '_' }) &&
                    (i + 7 >= text.length || !text[i + 7].let { it.isLetterOrDigit() || it == '_' }) -> return i
            }
            i++
        }
        return -1
    }

    private val notNullTail = Regex("\\s+NOT\\s+NULL\\s*$", RegexOption.IGNORE_CASE)

    private fun param(piece: String): ParamInfo? {
        val sc = Scanner(piece)
        val name = sc.word() ?: return null
        val rest = piece.substring(sc.i).trim()
        val idx = defaultIndex(rest)
        val typePart = (if (idx >= 0) rest.substring(0, idx) else rest).trim()
        val default = if (idx >= 0) rest.substring(idx).trim() else null
        val notNull = notNullTail.containsMatchIn(typePart)
        val type = typePart.replace(notNullTail, "").trim()
        if (type.isEmpty()) return null
        return ParamInfo(name, type, notNull, default, null, rawName = true)
    }

    private fun <T> fail(reason: String): T? { lastError = reason; return null }

    fun parse(text: String): ParsedRoutine? {
        lastError = ""
        lastBodyStart = -1
        val sc = Scanner(text)
        val first = sc.word()
        if (first == null || first.lowercase() !in setOf("create", "alter", "recreate")) return fail("no CREATE")
        if (sc.accept("OR")) { if (!sc.accept("ALTER")) return fail("OR ALTER") }
        val kindWord = sc.word()?.lowercase() ?: return fail("kind")
        val kind = when (kindWord) {
            "procedure" -> Kind.PROCEDURES
            "function" -> Kind.INTERNAL_FUNCTIONS
            "trigger" -> Kind.TRIGGERS
            else -> return fail("unsupported object $kindWord")
        }
        val rawName = sc.word() ?: return fail("name")
        val name = rawName

        var trigger: TriggerHeader? = null
        var inputs = emptyList<ParamInfo>()
        var outputs = emptyList<ParamInfo>()
        var returns: String? = null
        var extra = ""

        if (kind == Kind.TRIGGERS) {
            trigger = triggerHeader(sc) ?: return null
        } else {
            val save = sc.i
            sc.skipNoise()
            if (!sc.eof() && text[sc.i] == '(') {
                val inner = sc.balanced() ?: return fail("params")
                if (hasComment(inner)) return fail("comments in the parameter list")
                inputs = splitTop(inner).map { param(it) ?: return fail("param: $it") }
            } else sc.i = save
            if (sc.accept("RETURNS")) {
                sc.skipNoise()
                if (kind == Kind.PROCEDURES) {
                    val inner = sc.balanced() ?: return fail("returns")
                    if (hasComment(inner)) return fail("comments in the parameter list")
                    outputs = splitTop(inner).map { param(it) ?: return fail("param: $it") }
                } else {
                    val start = sc.i
                    var depth = 0
                    var end = -1
                    var k = sc.i
                    while (k < text.length) {
                        val c = text[k]
                        if (c == '\'' || c == '"') { k = skipQuoted(text, k); continue }
                        if (c == '(') depth++ else if (c == ')') depth--
                        if (depth == 0 && (c == 'a' || c == 'A') && text.regionMatches(k, "as", 0, 2, true) &&
                            (k == 0 || text[k - 1].isWhitespace() || text[k - 1] == ')') &&
                            (k + 2 >= text.length || text[k + 2].isWhitespace())
                        ) { end = k; break }
                        k++
                    }
                    if (end < 0) return fail("AS")
                    var typeText = text.substring(start, end).trim()
                    val m = Regex("\\s+(DETERMINISTIC)\\s*$", RegexOption.IGNORE_CASE).find(typeText)
                    if (m != null) { extra = m.groupValues[1]; typeText = typeText.substring(0, m.range.first).trim() }
                    if (hasComment(typeText)) return fail("comments in the header")
                    returns = typeText
                    sc.i = end
                }
            }
        }
        if (!sc.accept("AS")) return fail("AS expected")
        lastBodyStart = sc.i
        if (sc.commentSeen) return fail("comments in the header")

        val rest = text.substring(sc.i)
        val rs = Scanner(rest)
        val decls = ArrayList<Declaration>()
        while (true) {
            val save = rs.i
            val noise = rs.skipNoise()
            if (!rs.accept("DECLARE")) { rs.i = save; break }
            val next = rs.peekWord()
            if (next == null || next.equals("FUNCTION", true) || next.equals("PROCEDURE", true)) { rs.i = save; break }
            if (next.equals("VARIABLE", true)) rs.word()
            val declName = rs.word() ?: return fail("declare name")
            val def = rs.untilSemicolon() ?: return fail("declare without ;")
            if (hasComment(def)) return fail("comment inside a declaration")
            val cursor = Regex("^\\s*((?:NO\\s+)?SCROLL\\s+)?CURSOR\\s+FOR\\s*\\((.*)\\)\\s*$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(def)
            val declared = if (cursor != null) {
                Declaration(true, declName, cursor.groupValues[2].trim(), null, noise.trim(), cursor.groupValues[1].trim())
            } else {
                val idx = defaultIndex(def)
                val type = (if (idx >= 0) def.substring(0, idx) else def).trim()
                Declaration(false, declName, type, if (idx >= 0) def.substring(idx).trim() else null, noise.trim())
            }
            if (!declared.cursor && declared.type.isEmpty()) return fail("declare type")
            decls += declared
        }
        val body = rest.substring(rs.i).trimStart('\r', '\n')
        return ParsedRoutine(kind, name, inputs, outputs, returns, extra, trigger, decls, body)
    }

    private fun hasComment(s: String) = s.contains("--") || s.contains("/*")

    private fun triggerHeader(sc: Scanner): TriggerHeader? {
        var relation: String? = null
        var active = true
        var after = false
        val events = ArrayList<String>()
        var dbEvent: String? = null
        var position = 0
        while (true) {
            val save = sc.i
            val w = sc.word() ?: return fail("trigger header")
            when (w.uppercase()) {
                "AS" -> { sc.i = save; break }
                "FOR" -> relation = sc.word() ?: return fail("FOR")
                "ACTIVE" -> active = true
                "INACTIVE" -> active = false
                "BEFORE" -> after = false
                "AFTER" -> after = true
                "INSERT", "UPDATE", "DELETE" -> events += w.uppercase()
                "OR" -> {}
                "ON" -> {
                    val e = sc.word()?.uppercase() ?: return fail("ON")
                    dbEvent = if (e == "TRANSACTION") "TRANSACTION " + (sc.word()?.uppercase() ?: return fail("ON TRANSACTION")) else e
                    if (dbEvent !in TriggerInfo.databaseEvents) return fail("unsupported trigger event $dbEvent")
                }
                "POSITION" -> position = sc.word()?.toIntOrNull() ?: return fail("POSITION")
                else -> return fail("unsupported trigger clause $w")
            }
        }
        if (dbEvent == null && events.isEmpty()) return fail("trigger events")
        return TriggerHeader(relation, active, after, events, dbEvent, position)
    }

    // ---------- сборка текста ----------

    fun triggerHeaderText(name: String, h: TriggerHeader): String = buildString {
        append("CREATE OR ALTER TRIGGER ").append(name)
        if (h.relation != null && h.databaseEvent == null) append(" FOR ").append(h.relation!!)
        append('\n').append(if (h.active) "ACTIVE " else "INACTIVE ")
        if (h.databaseEvent != null) append("ON ").append(h.databaseEvent)
        else append(if (h.after) "AFTER " else "BEFORE ").append(h.events.joinToString(" OR "))
        append(" POSITION ").append(h.position)
    }

    fun declarationText(d: Declaration): String = buildString {
        if (d.comment.isNotEmpty()) append(d.comment).append('\n')
        if (d.cursor) {
            append("declare ").append(d.name).append(' ')
            if (d.cursorMode.isNotEmpty()) append(d.cursorMode).append(' ')
            append("cursor for (").append(d.type).append(");")
        } else {
            append("declare variable ").append(d.name).append(' ').append(d.type)
            d.default?.let { append(' ').append(it) }
            append(';')
        }
    }

    /** Полный текст: заголовок, объявления, тело. */
    fun build(
        kind: Kind, name: String, inputs: List<ParamInfo>, outputs: List<ParamInfo>, returns: String?, extra: String,
        trigger: TriggerHeader?, declarations: List<Declaration>, body: String,
    ): String = buildString {
        if (kind == Kind.TRIGGERS) {
            append(triggerHeaderText(name, trigger!!)).append("\nAS")
        } else {
            val rk = if (kind == Kind.PROCEDURES) RoutineKind.PROCEDURE else RoutineKind.FUNCTION
            val ret = returns?.let { ParamInfo("", it, false, null, null) }
            val header = Ddl.routineHeader(rk, name, inputs, outputs, ret, rawName = true)
            // функции: DETERMINISTIC после типа результата
            append(if (extra.isNotEmpty()) header.replace("\nAS", " $extra\nAS") else header)
        }
        append('\n')
        declarations.forEach { append(declarationText(it)).append('\n') }
        append(body)
    }

    fun normalizeDefault(text: String, forVariable: Boolean = false): String? {
        val t = text.trim()
        if (t.isEmpty()) return null
        return if (t.startsWith("=") || t.startsWith("default ", true)) t else "= $t"
    }
}
