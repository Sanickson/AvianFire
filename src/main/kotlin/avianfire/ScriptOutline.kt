package avianfire

/**
 * Один оператор в структуре скрипта: подпись и смещение начала кода в тексте. [start] и [end] границы всего оператора вместе с
 * предшествующими комментариями и терминатором (для комментирования и удаления); [textEnd] конец текста без терминатора (для копирования).
 */
class OutlineStatement(val label: String, val offset: Int, val start: Int = offset, val end: Int = offset, val textEnd: Int = end)

/** Объект, к которому относятся операторы скрипта (например, процедура, которую скрипт создаёт). */
class OutlineObject(val name: String, val statements: List<OutlineStatement>)

/** Категория структуры: вид объекта ([kind] null: операторы, не относящиеся к объектам). */
class OutlineCategory(val kind: Kind?, val objects: List<OutlineObject>, val other: List<OutlineStatement> = emptyList()) {
    val count get() = if (kind == null) other.size else objects.size

    /** Одинаковые операторы (например, десятки COMMIT) собраны в одну группу с количеством. */
    val otherGroups: List<OutlineObject> get() = other.groupBy { it.label }.map { (label, list) -> OutlineObject(label, list) }
}

/** Начала строк текста: номер строки по смещению находится двоичным поиском, а не подсчётом `\n` от начала (иначе разбор больших скриптов квадратичный). */
class LineIndex(text: String) {
    private val starts: IntArray

    init {
        var count = 1
        for (c in text) if (c == '\n') count++
        starts = IntArray(count)
        var k = 1
        for (i in text.indices) if (text[i] == '\n') starts[k++] = i + 1
    }

    /** Номер строки (с 1), в которой лежит [offset]. */
    fun lineOf(offset: Int): Int {
        val i = java.util.Arrays.binarySearch(starts, offset.coerceAtLeast(0))
        return if (i >= 0) i + 1 else -i - 1
    }
}

/** Структура скрипта по видам объектов: что именно он создаёт, меняет и удаляет. */
object ScriptOutline {
    private val head = Regex(
        "^(create\\s+or\\s+alter|create\\s+or\\s+replace|recreate|create|alter|drop|declare)\\s+(?:global\\s+temporary\\s+|unique\\s+|ascending\\s+|descending\\s+)*" +
            "(procedure|external\\s+function|function|trigger|view|table|domain|generator|sequence|exception|index|package\\s+body|package|role)\\s+(\"[^\"]+\"|[\\p{L}\\p{N}_$]+)",
        RegexOption.IGNORE_CASE,
    )

    private val order = listOf(
        Kind.DOMAINS, Kind.TABLES, Kind.VIEWS, Kind.PROCEDURES, Kind.INTERNAL_FUNCTIONS, Kind.FUNCTIONS, Kind.PACKAGES, Kind.TRIGGERS,
        Kind.EXCEPTIONS, Kind.GENERATORS, Kind.INDEXES, Kind.ROLES,
    )

    private fun kindOf(word: String): Kind = when (word.lowercase().replace(Regex("\\s+"), " ")) {
        "procedure" -> Kind.PROCEDURES
        "function" -> Kind.INTERNAL_FUNCTIONS
        "external function" -> Kind.FUNCTIONS
        "trigger" -> Kind.TRIGGERS
        "view" -> Kind.VIEWS
        "table" -> Kind.TABLES
        "domain" -> Kind.DOMAINS
        "generator", "sequence" -> Kind.GENERATORS
        "exception" -> Kind.EXCEPTIONS
        "index" -> Kind.INDEXES
        "package", "package body" -> Kind.PACKAGES
        else -> Kind.ROLES
    }

    /** Смещение первого символа кода: комментарии перед оператором (`--127`, `/* … */`) в начало не входят. */
    internal fun codeStart(text: String): Int {
        var i = 0
        while (i < text.length) {
            when {
                text[i].isWhitespace() -> i++
                text.startsWith("--", i) -> i = text.indexOf('\n', i).let { if (it < 0) text.length else it + 1 }
                text.startsWith("/*", i) -> i = text.indexOf("*/", i + 2).let { if (it < 0) text.length else it + 2 }
                else -> return i
            }
        }
        return 0
    }

    private val ident = "(\"[^\"]+\"|[\\p{L}\\p{N}_$]+)"
    private val commentOn = Regex("^comment\\s+on\\s+(table|view|procedure|function|trigger|domain|generator|sequence|exception|index|package|role|column|parameter)\\s+$ident", RegexOption.IGNORE_CASE)
    private val grant = Regex(
        "^(?:grant|revoke)\\b.*?\\bon\\s+(?:(table|view|procedure|function|package|sequence|generator|exception|domain)\\s+)?$ident\\s+(?:to|from)\\b",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val setGenerator = Regex("^set\\s+generator\\s+$ident\\s+to\\b", RegexOption.IGNORE_CASE)

    private val commentsAndStrings = Regex("'(?:[^']|'')*'|--[^\\n]*|/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)

    /** Текст без комментариев, строки остаются (для подписей в дереве). */
    private fun withoutComments(text: String) = commentsAndStrings.replace(text) { if (it.value.startsWith("'")) it.value else " " }

    /** COMMENT ON, GRANT, REVOKE, SET GENERATOR: операторы относятся к объекту, о котором идёт речь. */
    private fun attached(text: String): Pair<Kind, String>? {
        fun nm(raw: String) = if (raw.startsWith("\"")) raw.trim('"') else raw.uppercase()
        commentOn.find(text)?.let { m ->
            val kind = when (m.groupValues[1].lowercase()) {
                "column" -> Kind.TABLES
                "parameter" -> Kind.PROCEDURES
                else -> kindOf(m.groupValues[1])
            }
            return kind to nm(m.groupValues[2])
        }
        grant.find(text)?.let { m ->
            val kind = if (m.groupValues[1].isEmpty()) Kind.TABLES else kindOf(m.groupValues[1])
            return kind to nm(m.groupValues[2])
        }
        setGenerator.find(text)?.let { m -> return Kind.GENERATORS to nm(m.groupValues[1]) }
        return null
    }

    private fun oneLine(text: String, max: Int) = text.replace(Regex("\\s+"), " ").trim().let { if (it.length > max) it.take(max) + "…" else it }

    /** [source]: весь скрипт, нужен для номера строки в подписях операторов без имени (например, EXECUTE BLOCK). */
    fun build(statements: List<SqlStatement>, source: String? = null): List<OutlineCategory> {
        val byKind = LinkedHashMap<Kind, LinkedHashMap<String, MutableList<OutlineStatement>>>()
        val other = ArrayList<OutlineStatement>()
        val lines = source?.let { LineIndex(it) }
        val blockHead = Regex("^execute\\s+block\\b", RegexOption.IGNORE_CASE)
        for (raw in statements) {
            val s = SqlStatement(raw.text, raw.offset + codeStart(raw.text))
            val text = DependencyOps.clean(s.text).trim()
            val m = head.find(text)
            val link = if (m == null) attached(text) else null
            if (link != null) {
                byKind.getOrPut(link.first) { LinkedHashMap() }.getOrPut(link.second) { ArrayList() } += OutlineStatement(oneLine(withoutComments(s.text), 80), s.offset, raw.offset, raw.end, raw.offset + raw.text.length)
                continue
            }
            if (m == null) {
                val isBlock = blockHead.containsMatchIn(text)
                val label = if (isBlock) {
                    "Execute block" + (lines?.let { " (${t("outline.line", it.lineOf(s.offset.coerceIn(0, source.length)))})" } ?: "")
                } else {
                    oneLine(withoutComments(s.text).ifBlank { s.text }, 80)
                }
                other += OutlineStatement(label, s.offset, raw.offset, raw.end, raw.offset + raw.text.length)
                continue
            }
            val verb = m.groupValues[1].lowercase().replace(Regex("\\s+"), " ")
            val kind = kindOf(m.groupValues[2])
            val rawName = m.groupValues[3]
            val name = if (rawName.startsWith("\"")) rawName.trim('"') else rawName.uppercase()
            val noun = m.groupValues[2].lowercase().replace(Regex("\\s+"), " ")
            // «Create or alter P1»: вид объекта виден по категории, поэтому слово дописывается только для тела пакета
            val label = if (verb.startsWith("create") || verb == "recreate") {
                verb.replaceFirstChar { it.uppercase() } + (if (noun == "package body") " package body" else "") + " " + name
            } else {
                oneLine(withoutComments(s.text), 80)
            }
            byKind.getOrPut(kind) { LinkedHashMap() }.getOrPut(name) { ArrayList() } += OutlineStatement(label, s.offset, raw.offset, raw.end, raw.offset + raw.text.length)
        }
        val result = order.mapNotNull { kind ->
            byKind[kind]?.let { objs -> OutlineCategory(kind, objs.map { (name, list) -> OutlineObject(name, list) }.sortedBy { it.name }) }
        }.toMutableList()
        if (other.isNotEmpty()) result += OutlineCategory(null, emptyList(), other)
        return result
    }
}
