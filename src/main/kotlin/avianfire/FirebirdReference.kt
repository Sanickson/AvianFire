package avianfire

/** Версии сервера Firebird, которые знает справочник слов. Младше 2.5 приравнивается к 2.5, новее 5.0 к 5.0. */
enum class FbVersion(val major: Int, val minor: Int) {
    V2_5(2, 5), V3_0(3, 0), V4_0(4, 0), V5_0(5, 0);

    val label: String get() = "$major.$minor"

    /** Для подписи «нужен Firebird 3+»: подходят эта и все более новые версии (3.0, 4.0 и 5.0 это «3+»). */
    val orNewer: String get() = if (minor == 0) "$major+" else "$major.$minor+"

    companion object {
        val OLDEST = values().first()
        val LATEST = values().last()

        /** Ближайшая известная версия не новее [major].[minor]; для более старой сервер возвращает [OLDEST]. */
        fun of(major: Int, minor: Int): FbVersion =
            values().lastOrNull { it.major < major || (it.major == major && it.minor <= minor) } ?: OLDEST

        fun parse(label: String): FbVersion? = values().firstOrNull { it.label == label }
    }
}

/** Вид слова в справочнике. */
enum class WordKind(val key: String) {
    /** Ключевое слово, подсвечивается. */
    KEYWORD("keyword"),

    /** Тип данных. */
    TYPE("type"),

    /** Встроенная функция (подсвечивается как функция перед скобкой). */
    FUNCTION("function"),

    /** Неключевое слово Firebird: подсвечивается своим цветом и есть в автодополнении, но регистр форматтером не меняется (часто бывает именем поля). */
    WORD("word");

    companion object {
        fun byKey(key: String) = values().firstOrNull { it.key == key }
    }
}

/** Слово справочника: с какой по какую версию оно есть и в каких зарезервировано. `null` у [until] значит «до последней». */
class RefEntry(
    val name: String,
    val kind: WordKind,
    val since: FbVersion,
    val until: FbVersion?,
    val reservedSince: FbVersion?,
    val reservedUntil: FbVersion?,
) {
    fun existsIn(v: FbVersion) = v >= since && (until == null || v <= until)

    fun reservedIn(v: FbVersion) = reservedSince != null && v >= reservedSince && (reservedUntil == null || v <= reservedUntil)
}

/**
 * Справочник слов Firebird по версиям: ключевые слова, типы, встроенные функции, зарезервированные слова (ресурс `firebird/reference.tsv`).
 * Подсветка, автодополнение и кавычки в сгенерированных скриптах берут слова отсюда, чтобы на базе 3.0 не выделялось то,
 * что появилось в 5.0. Формат файла описан в его шапке.
 */
object FirebirdReference {
    private const val RESOURCE = "/firebird/reference.tsv"

    val entries: List<RefEntry> by lazy { parse(FirebirdReference::class.java.getResourceAsStream(RESOURCE)?.bufferedReader(Charsets.UTF_8)?.readText() ?: error("Нет ресурса $RESOURCE")) }

    fun parse(text: String): List<RefEntry> = text.lineSequence().filter { it.isNotBlank() && !it.startsWith("#") }.map { line ->
        val c = line.split('\t')
        val (since, until) = range(c[2]) ?: error("Нет диапазона существования: $line")
        val reserved = c.getOrNull(3)?.let { range(it) }
        RefEntry(c[0], WordKind.byKey(c[1]) ?: error("Неизвестный вид: $line"), since, until, reserved?.first, reserved?.second)
    }.toList()

    /** `3.0-` (с 3.0 и дальше), `2.5-3.0` (обе границы включены), пусто: диапазона нет. */
    private fun range(text: String): Pair<FbVersion, FbVersion?>? {
        if (text.isBlank()) return null
        val (from, to) = text.split('-', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        val since = FbVersion.parse(from) ?: error("Неизвестная версия: $text")
        return since to if (to.isEmpty()) null else (FbVersion.parse(to) ?: error("Неизвестная версия: $text"))
    }

    private val cache = java.util.concurrent.ConcurrentHashMap<Pair<WordKind, FbVersion>, Set<String>>()

    /** Слова вида [kind] в версии [version], строчными. */
    fun words(kind: WordKind, version: FbVersion): Set<String> = cache.getOrPut(kind to version) {
        entries.filter { it.kind == kind && it.existsIn(version) }.map { it.name.lowercase() }.toSet()
    }

    fun keywords(version: FbVersion = FbVersion.LATEST) = words(WordKind.KEYWORD, version)

    fun types(version: FbVersion = FbVersion.LATEST) = words(WordKind.TYPE, version)

    fun functions(version: FbVersion = FbVersion.LATEST) = words(WordKind.FUNCTION, version)

    /** Слова, которые предлагаются в автодополнении: ключевые слова, неключевые слова (`word`), типы и функции. */
    fun highlighted(version: FbVersion = FbVersion.LATEST) = keywords(version) + words(WordKind.WORD, version) + types(version) + functions(version)

    /** Зарезервированные слова версии (заглавными): без кавычек их нельзя использовать как имена. */
    fun reserved(version: FbVersion): Set<String> = reservedCache.getOrPut(version) {
        entries.filter { it.reservedIn(version) }.map { it.name.uppercase() }.toSet()
    }

    private val reservedCache = java.util.concurrent.ConcurrentHashMap<FbVersion, Set<String>>()

    /**
     * Зарезервированные слова любой из версий. В скриптах такие имена берутся в кавычки всегда, чтобы скрипт
     * выполнялся и на более новом сервере (например, `COMMENT` зарезервировано с 4.0, `SCHEMA` с 5.0).
     */
    val reservedAnyVersion: Set<String> by lazy { entries.filter { it.reservedSince != null }.map { it.name.uppercase() }.toSet() }

    /** Записи слова (в любом регистре): например, чтобы показать «появилось в 4.0». */
    fun lookup(name: String): List<RefEntry> = byName[name.uppercase()].orEmpty()

    private val byName: Map<String, List<RefEntry>> by lazy { entries.groupBy { it.name.uppercase() } }
}
