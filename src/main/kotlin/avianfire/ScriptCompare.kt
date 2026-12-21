package avianfire

/** Объект с кодом PSQL, на который скрипт действует: [dropped] скрипт его удаляет, иначе [text] это его последняя версия в скрипте. */
class ScriptObject(val kind: Kind, val name: String, val dropped: Boolean, val text: String, val offset: Int) {
    val key: Pair<Kind, String> get() = kind to name
}

/** Что сделает скрипт с объектом по сравнению с тем, что сейчас в базе. */
enum class CompareState { CHANGED, NEW, SAME, DROPPED }

/** Объект скрипта и его текущая версия в базе (null: такого объекта в базе нет). */
class CompareItem(val obj: ScriptObject, rawDb: String?) {
    /** Версия в базе; заголовок, отличающийся от скриптового только оформлением, взят из скрипта, чтобы различия показывали настоящие правки. */
    val db: String? = if (obj.dropped) rawDb else rawDb?.let { ScriptObjects.alignHeader(it, obj.text) }
    val state: CompareState = when {
        obj.dropped -> CompareState.DROPPED
        db == null -> CompareState.NEW
        ScriptObjects.sameText(db, obj.text) -> CompareState.SAME
        else -> CompareState.CHANGED
    }
}

/** Объекты одного вида внутри группы дерева сравнения. */
class CompareKindGroup(val kind: Kind, val items: List<CompareItem>)

/** Верхний узел дерева сравнения: все объекты скрипта с одним [state], разложенные по видам. */
class CompareGroup(val state: CompareState, val kinds: List<CompareKindGroup>) {
    val count: Int get() = kinds.sumOf { it.items.size }
}

/** Дерево сравнения: группы «новые, изменяются, удаляются, без изменений», в них виды объектов; пустые группы и виды не создаются. */
object CompareTree {
    private val states = listOf(CompareState.NEW, CompareState.CHANGED, CompareState.DROPPED, CompareState.SAME)
    private val kinds = listOf(Kind.PROCEDURES, Kind.INTERNAL_FUNCTIONS, Kind.TRIGGERS)

    fun build(items: List<CompareItem>): List<CompareGroup> = states.mapNotNull { state ->
        val inState = items.filter { it.state == state }
        val byKind = kinds.mapNotNull { kind -> inState.filter { it.obj.kind == kind }.takeIf { it.isNotEmpty() }?.let { CompareKindGroup(kind, it.sortedBy { i -> i.obj.name }) } }
        if (byKind.isEmpty()) null else CompareGroup(state, byKind)
    }
}

/**
 * Процедуры, функции и триггеры, которые создаёт, меняет и удаляет скрипт, для сравнения с базой. Если объект в скрипте встречается несколько раз
 * (скрипт отказа от UDF сначала отключает объект заглушкой, потом возвращает его с новым кодом), берётся последний оператор: он и определяет,
 * каким объект станет после выполнения скрипта.
 */
object ScriptObjects {
    private val head = Regex(
        "^(create\\s+or\\s+alter|create\\s+or\\s+replace|recreate|create|alter|drop)\\s+(procedure|function|trigger)\\s+(\"[^\"]+\"|[\\p{L}\\p{N}_$]+)",
        RegexOption.IGNORE_CASE,
    )
    private val verb = Regex("^(?:create\\s+or\\s+alter|create\\s+or\\s+replace|recreate|create|alter)\\s+(procedure|function|trigger)\\b", RegexOption.IGNORE_CASE)

    private fun kindOf(word: String) = when (word.lowercase()) { "procedure" -> Kind.PROCEDURES; "function" -> Kind.INTERNAL_FUNCTIONS; else -> Kind.TRIGGERS }

    fun extract(statements: List<SqlStatement>): List<ScriptObject> {
        val result = LinkedHashMap<Pair<Kind, String>, ScriptObject>()
        for (raw in statements) {
            val start = ScriptOutline.codeStart(raw.text)
            val code = raw.text.substring(start).trimEnd()
            val m = head.find(code) ?: continue
            val kind = kindOf(m.groupValues[2])
            val rawName = m.groupValues[3]
            val name = if (rawName.startsWith("\"")) rawName.trim('"') else rawName.uppercase()
            val dropped = m.groupValues[1].equals("drop", ignoreCase = true)
            // в сравнении любое «создать» это CREATE OR ALTER: так объект в базе выглядит у генератора DDL
            val text = if (dropped) "" else normalizeBodyStart(LineEnding.unify(verb.replace(code) { "CREATE OR ALTER " + it.groupValues[1].uppercase() }))
            result[kind to name] = ScriptObject(kind, name, dropped, text, raw.offset + start)
        }
        return result.values.toList()
    }

    /**
     * Firebird хранит исходник с первого токена после `AS`: пробелы и переводы строк между `AS` и ним отбрасываются, а в скрипте они есть
     * (`AS` и ниже `  DECLARE …`). Чтобы версия скрипта не отличалась от версии в базе только этим, тело начинается с новой строки без отступа,
     * как у генератора DDL.
     */
    internal fun normalizeBodyStart(code: String): String {
        val at = bodyStart(code)
        if (at < 0) return code
        return code.substring(0, at).trimEnd() + "\n" + code.substring(at).trimStart()
    }

    private val defaultSegment = Regex("segmentsize80(?![0-9])")

    /** Заголовок без пробелов и регистра (вне кавычек); `SEGMENT SIZE 80` (размер по умолчанию, генератор DDL пишет его у BLOB всегда) отброшен. */
    private fun canonHeader(head: String): String = canonRaw(head).replace(defaultSegment, "")

    private fun canonRaw(head: String): String = buildString {
        var quote = 0.toChar()
        for (ch in head) {
            when {
                quote != 0.toChar() -> { append(ch); if (ch == quote) quote = 0.toChar() }
                ch == '\'' || ch == '"' -> { quote = ch; append(ch) }
                ch.isWhitespace() -> Unit
                else -> append(ch.lowercaseChar())
            }
        }
    }

    /**
     * Версия из базы с заголовком скрипта, если заголовки отличаются только оформлением (переносы, пробелы, регистр): генератор DDL пишет
     * параметры столбиком, скрипт строкой, и в сравнении это не изменение. Если заголовки разные по сути, версия из базы остаётся как есть.
     */
    fun alignHeader(db: String, script: String): String {
        val a = bodyStart(db)
        val b = bodyStart(script)
        if (a < 0 || b < 0) return db
        return if (canonHeader(db.substring(0, a)) == canonHeader(script.substring(0, b))) script.substring(0, b) + db.substring(a) else db
    }

    /** Позиция сразу после слова `AS` заголовка (вне скобок, строк и комментариев) или -1. */
    private fun bodyStart(code: String): Int {
        var i = 0
        var depth = 0
        val n = code.length
        while (i < n) {
            val ch = code[i]
            when {
                ch == '\'' || ch == '"' -> { i = code.indexOf(ch, i + 1).let { if (it < 0) n else it + 1 }; continue }
                ch == '-' && code.startsWith("--", i) -> { i = code.indexOf('\n', i).let { if (it < 0) n else it + 1 }; continue }
                ch == '/' && code.startsWith("/*", i) -> { i = code.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 }; continue }
                ch == '(' -> depth++
                ch == ')' -> depth--
                depth == 0 && (ch == 'a' || ch == 'A') && i + 1 < n && (code[i + 1] == 's' || code[i + 1] == 'S') &&
                    (i == 0 || !(code[i - 1].isLetterOrDigit() || code[i - 1] == '_' || code[i - 1] == '$')) &&
                    (i + 2 >= n || !(code[i + 2].isLetterOrDigit() || code[i + 2] == '_' || code[i + 2] == '$')) -> return i + 2
            }
            i++
        }
        return -1
    }

    /** Тексты совпадают, если отличаются только переносами строк, пробелами в конце строк и пустыми строками по краям. */
    fun sameText(a: String, b: String): Boolean = normalize(a) == normalize(b)

    private fun normalize(text: String) = TextDiff.lines(text).map { it.trimEnd() }.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }

    /** Текст процедуры, функции или триггера в базе в виде, который строит генератор DDL (заголовок и тело, без `SET TERM`); null: такого объекта нет. */
    fun fromDb(m: Metadata, kind: Kind, name: String): String? = when (kind) {
        Kind.PROCEDURES -> m.procedure(name)?.let(::routineText)
        Kind.INTERNAL_FUNCTIONS -> m.function(name)?.let(::routineText)
        Kind.TRIGGERS -> m.trigger(name)?.let { normalizeBodyStart(Ddl.triggerHeader(it) + "\n" + Ddl.sourceBody(it.source)) }
        else -> null
    }

    /** То же для списка объектов одного вида одним обращением к базе (пачка); ключ результата это запрошенное имя, null: объекта нет. */
    fun fromDbBatch(m: Metadata, kind: Kind, names: List<String>): Map<String, String?> {
        val found: Map<String, String> = when (kind) {
            Kind.PROCEDURES -> m.procedures(names).mapValues { routineText(it.value) }
            Kind.INTERNAL_FUNCTIONS -> m.functions(names).mapValues { routineText(it.value) }
            Kind.TRIGGERS -> m.triggers(names).mapValues { normalizeBodyStart(Ddl.triggerHeader(it.value) + "\n" + Ddl.sourceBody(it.value.source)) }
            else -> emptyMap()
        }
        return names.associateWith { found[it] }
    }

    private fun routineText(r: RoutineInfo) =
        normalizeBodyStart(Ddl.routineHeader(r.kind, r.name, r.inputs, r.outputs, r.returns, deterministic = r.deterministic) + "\n" + Ddl.sourceBody(r.source))
}
