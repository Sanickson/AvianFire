package avianfire.debug

import avianfire.PlanNode
import avianfire.PlanParser
import java.sql.Connection

/** Индекс по данным `RDB$INDICES` и `RDB$INDEX_SEGMENTS`: поля и статистика (доля одного значения среди ключей, то есть 1 / число разных ключей). */
class IndexStat(
    val name: String,
    val table: String,
    val unique: Boolean,
    val foreignKey: Boolean,
    val columns: List<String>,
    /** Статистика по префиксам: на позиции i селективность первых i+1 полей. */
    val segmentStats: List<Double>,
    val statistics: Double,
)

/** Сведения, нужные проверке плана: размер таблиц и индексы. Данные те, которыми пользуется и сам оптимизатор (статистика индексов). */
interface PlanStats {
    /** Примерное число строк; `null`, если оценить нечем. */
    fun rows(table: String): Long?
    fun index(name: String): IndexStat?
}

/** Статистика с соединения. Кэширует ответы на время жизни объекта. Запросы идут по одному: при автокоммите следующий закрывает курсор предыдущего. */
class DbPlanStats(private val c: Connection) : PlanStats {
    private val rowCache = HashMap<String, Long?>()
    private val indexCache = HashMap<String, IndexStat?>()

    /**
     * Число строк по статистике уникального индекса (1 / селективность), без `count(*)`: на таблице в миллионы строк он идёт секундами.
     * Статистика обновляется не при каждой вставке, поэтому число приблизительное (проверено: занижает на 5-10% при устаревшей статистике).
     */
    override fun rows(table: String): Long? {
        if (rowCache.containsKey(table)) return rowCache[table]
        return (fromIndexes(table, unique = true) ?: fromIndexes(table, unique = false) ?: probe(table)).also { rowCache[table] = it }
    }

    /**
     * По статистике индексов: у уникального это размер таблицы, у обычного число различных ключей, то есть нижняя граница размера
     * (у таблицы 4 млн строк с одними внешними ключами вышло 2,5 млн: для вывода «таблица большая» достаточно).
     */
    private fun fromIndexes(table: String, unique: Boolean): Long? =
        c.prepareStatement("select min(rdb\$statistics) from rdb\$indices where rdb\$relation_name = ? and coalesce(rdb\$unique_flag, 0) = ${if (unique) 1 else 0} and coalesce(rdb\$index_inactive, 0) = 0 and rdb\$statistics > 0").use { ps ->
            ps.setString(1, table)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getDouble(1).takeIf { it > 0 }?.let { Math.round(1.0 / it) } else null }
        }

    /**
     * Индексов со статистикой нет (таблица без индексов или статистика не считалась): читаются первые [PROBE_ROWS] строк. Меньше: это размер
     * таблицы; ровно столько: таблица не маленькая, а оценить её нечем (`null`, замечание «ошибка оценки»). Не удалось прочитать (нет прав и т. п.): тоже `null`.
     */
    private fun probe(table: String): Long? = try {
        c.prepareStatement("select count(*) from (select 1 from \"${table.replace("\"", "\"\"")}\" rows $PROBE_ROWS)").use { ps ->
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1).takeIf { it < PROBE_ROWS } else null }
        }
    } catch (e: java.sql.SQLException) { null }

    companion object {
        /** Сколько строк читает пробный запрос, когда размер по индексам не оценить. */
        const val PROBE_ROWS = 1000
    }

    override fun index(name: String): IndexStat? = indexCache.getOrPut(name) {
        class Head(val table: String, val unique: Boolean, val foreignKey: Boolean, val statistics: Double)
        val head = c.prepareStatement("select rdb\$relation_name, rdb\$unique_flag, rdb\$foreign_key, rdb\$statistics from rdb\$indices where rdb\$index_name = ?").use { ps ->
            ps.setString(1, name)
            ps.executeQuery().use { rs -> if (rs.next()) Head(rs.getString(1).trim(), rs.getInt(2) == 1, rs.getString(3) != null, rs.getDouble(4)) else null }
        } ?: return@getOrPut null
        val columns = ArrayList<String>()
        val stats = ArrayList<Double>()
        c.prepareStatement("select rdb\$field_name, rdb\$statistics from rdb\$index_segments where rdb\$index_name = ? order by rdb\$field_position").use { ps ->
            ps.setString(1, name)
            ps.executeQuery().use { rs -> while (rs.next()) { columns += rs.getString(1).trim(); stats += rs.getDouble(2) } }
        }
        IndexStat(name, head.table, head.unique, head.foreignKey, columns, stats, head.statistics)
    }
}

/** Откуда берётся значение, по которому ищет индекс: параметр или константа (одно на весь запрос), столбец другой таблицы (своё на каждую строку внешней стороны) или не определить. */
enum class KeyKind { INVARIANT, DEPENDENT, UNKNOWN }

/**
 * Разбор условий `алиас.поле = выражение` в тексте запроса (по токенам, без полного разбора SQL). Для индекса внутри цикла важно, зависит ли
 * ключ от внешней строки: ключ из параметра или константы сервер ищет один раз (битовая карта строится один раз и запоминается), ключ из
 * столбца другой таблицы ищется заново на каждой строке внешней стороны. `IN`, `BETWEEN`, неравенства и условия без алиаса не разбираются: UNKNOWN.
 */
object SqlKeys {
    private class Tok(val text: String, val kind: Char) // w слово, d имя с точкой, p параметр, n литерал, s знак

    /** Слова, которыми кончается выражение: связки условий, части соединения (`... on a = b left join ...`) и конец раздела запроса. */
    private val delimiters = setOf("and", "or", "where", "on", "when", "then", "else", "join", "select", "having", "from", "left", "right", "inner", "outer", "full", "cross", "natural", "group", "order", "union", "plan", "rows", "into", "returning", "for", "with")
    /** Слова, которые могут стоять в выражении из параметров и констант без ссылки на столбец. */
    private val harmless = setOf("as", "integer", "int", "bigint", "smallint", "varchar", "char", "character", "varying", "date", "time", "timestamp", "numeric", "decimal", "double", "precision", "float", "null", "true", "false", "current_date", "current_time", "current_timestamp", "current_user", "now")

    private fun tokenize(sql: String): List<Tok> {
        val out = ArrayList<Tok>()
        var i = 0
        fun identChar(c: Char) = c.isLetterOrDigit() || c == '_' || c == '$'
        while (i < sql.length) {
            val c = sql[i]
            when {
                c.isWhitespace() -> i++
                c == '-' && sql.startsWith("--", i) -> { while (i < sql.length && sql[i] != '\n') i++ }
                c == '/' && sql.startsWith("/*", i) -> { val e = sql.indexOf("*/", i + 2); i = if (e < 0) sql.length else e + 2 }
                c == '\'' -> { var j = i + 1; while (j < sql.length) { if (sql[j] == '\'') { if (j + 1 < sql.length && sql[j + 1] == '\'') j++ else break }; j++ }; out += Tok("'", 'n'); i = j + 1 }
                c == ':' && i + 1 < sql.length && identChar(sql[i + 1]) -> { var j = i + 1; while (j < sql.length && (identChar(sql[j]) || sql[j] == '.')) j++; out += Tok(sql.substring(i, j), 'p'); i = j }
                c == '?' -> { out += Tok("?", 'p'); i++ }
                c.isDigit() -> { var j = i; while (j < sql.length && (sql[j].isLetterOrDigit() || sql[j] == '.')) j++; out += Tok(sql.substring(i, j), 'n'); i = j }
                identChar(c) || c == '"' -> {
                    val parts = ArrayList<String>()
                    var j = i
                    while (true) {
                        val start = j
                        if (j < sql.length && sql[j] == '"') { j++; while (j < sql.length && sql[j] != '"') j++; j++ } else while (j < sql.length && identChar(sql[j])) j++
                        parts += sql.substring(start, j).trim('"')
                        if (j < sql.length && sql[j] == '.' && j + 1 < sql.length && (identChar(sql[j + 1]) || sql[j + 1] == '"')) j++ else break
                    }
                    out += Tok(parts.joinToString("."), if (parts.size > 1) 'd' else 'w')
                    i = j
                }
                else -> {
                    val two = sql.substring(i, minOf(i + 2, sql.length))
                    if (two in setOf("<>", "<=", ">=", "!=", "||", "^=", "~=")) { out += Tok(two, 's'); i += 2 } else { out += Tok(c.toString(), 's'); i++ }
                }
            }
        }
        return out
    }

    private fun isDelimiter(t: Tok) = (t.kind == 's' && t.text == ",") || (t.kind == 'w' && t.text.lowercase() in delimiters)

    /** Операнд слева от знака в позиции [at]. */
    private fun left(t: List<Tok>, at: Int): List<Tok> {
        val side = ArrayList<Tok>()
        var depth = 0
        var j = at - 1
        while (j >= 0) {
            val x = t[j]
            if (x.kind == 's' && x.text == ")") depth++
            else if (x.kind == 's' && x.text == "(") { if (depth == 0) break else depth-- }
            else if (depth == 0 && isDelimiter(x)) break
            side += x
            j--
        }
        return side.reversed()
    }

    private fun right(t: List<Tok>, at: Int): List<Tok> {
        val side = ArrayList<Tok>()
        var depth = 0
        var j = at + 1
        while (j < t.size) {
            val x = t[j]
            if (x.kind == 's' && x.text == "(") depth++
            else if (x.kind == 's' && x.text == ")") { if (depth == 0) break else depth-- }
            else if (depth == 0 && isDelimiter(x)) break
            side += x
            j++
        }
        return side
    }

    private fun isKey(side: List<Tok>, qualifiers: Set<String>, column: String): Boolean {
        if (side.size != 1 || side[0].kind != 'd') return false
        val parts = side[0].text.split('.')
        return parts.size == 2 && parts[1].equals(column, true) && qualifiers.any { it.equals(parts[0], true) }
    }

    private fun valueKind(side: List<Tok>): KeyKind {
        if (side.isEmpty()) return KeyKind.UNKNOWN
        if (side.any { it.kind == 'd' }) return KeyKind.DEPENDENT
        for ((i, x) in side.withIndex()) {
            if (x.kind != 'w') continue
            val call = side.getOrNull(i + 1)?.let { it.kind == 's' && it.text == "(" } == true
            if (!call && x.text.lowercase() !in harmless) return KeyKind.UNKNOWN
        }
        return KeyKind.INVARIANT
    }

    /** Откуда берётся значение у поля [column] таблицы с именем или алиасом из [qualifiers], по условиям вида `алиас.поле = выражение`. */
    fun classify(sql: String, qualifiers: Set<String>, column: String): KeyKind {
        val t = tokenize(sql)
        var dependent = false
        for ((i, x) in t.withIndex()) {
            if (x.kind != 's' || x.text != "=") continue
            val l = left(t, i)
            val r = right(t, i)
            val other = when { isKey(l, qualifiers, column) -> r; isKey(r, qualifiers, column) -> l; else -> continue }
            when (valueKind(other)) {
                KeyKind.INVARIANT -> return KeyKind.INVARIANT
                KeyKind.DEPENDENT -> dependent = true
                KeyKind.UNKNOWN -> Unit
            }
        }
        return if (dependent) KeyKind.DEPENDENT else KeyKind.UNKNOWN
    }

    /** Ключ индекса по его первым полям: INVARIANT, если все значения постоянны; DEPENDENT, если хоть одно берётся из другой таблицы. */
    fun classify(sql: String, qualifiers: Set<String>, columns: List<String>): KeyKind {
        if (columns.isEmpty()) return KeyKind.UNKNOWN
        val kinds = columns.map { classify(sql, qualifiers, it) }
        return when {
            kinds.any { it == KeyKind.DEPENDENT } -> KeyKind.DEPENDENT
            kinds.all { it == KeyKind.INVARIANT } -> KeyKind.INVARIANT
            else -> KeyKind.UNKNOWN
        }
    }
}

/** [ESTIMATE]: проверка не смогла оценить (размер таблицы); считается отдельно от предупреждений и справочных замечаний. */
enum class FindingLevel { WARN, INFO, ESTIMATE }

/** Замечание: ключ сообщения в `messages*.properties` и его параметры (текст собирает интерфейс). */
class PlanFinding(val level: FindingLevel, val key: String, val args: List<String>)

/** Доступ к одной таблице плана. */
class AccessRow(
    val table: String,
    val alias: String?,
    val rows: Long?,
    /** `Access By ID` или `Full Scan`. */
    val access: String,
    /** Индексы доступа по порядку плана (несколько: объединены в `Bitmap And/Or`). */
    val indexes: List<IndexUse>,
    /** Таблица читается на каждую строку внешнего цикла (внутренняя сторона `Nested Loop Join`). */
    val inLoop: Boolean,
)

/** Использование индекса: сколько полей из скольких, сколько строк в среднем на один ключ. */
class IndexUse(val name: String, val columns: List<String>, val match: String, val used: Int, val total: Int, val perKey: Double?, val foreignKey: Boolean)

class PlanReview(val access: List<AccessRow>, val findings: List<PlanFinding>) {
    val warnings get() = findings.count { it.level == FindingLevel.WARN }

    /** Справочные замечания (не предупреждения). */
    val infos get() = findings.count { it.level == FindingLevel.INFO }

    /** Места, которые проверка не смогла оценить (например, размер таблицы без индексов). */
    val estimateErrors get() = findings.count { it.level == FindingLevel.ESTIMATE }

    /** Для значка в списке запросов: 2 есть предупреждения, 1 только справочные замечания, `null` замечаний нет. */
    val rank: Int? get() = when { warnings > 0 -> 2; infos > 0 -> 1; else -> null }
}

/** Столбец «О» (ошибки оценки): плана нет ([PlanReview] `null`) или проверка не смогла что-то оценить. */
val PlanReview?.failedEstimate: Boolean get() = this == null || estimateErrors > 0

/**
 * Проверка расширенного плана Firebird 3+ на места, которые могут тормозить. Не оптимизатор: сравнивает выбор сервера со статистикой индексов
 * и выдаёт подозрения, а не вердикты (статистика средняя по ключам, а параметры запроса неизвестны). Правила:
 *  - индекс с большим числом строк на ключ, объединённый через `Bitmap And` с гораздо более узким, внутри цикла: если значение ключа широкого
 *    индекса берётся из другой таблицы ([SqlKeys]), это предупреждение (весь диапазон читается на каждую строку внешней стороны); если это
 *    параметр или константа, замечания нет (карта строится один раз: на запросе с параметром `waresunitid` в рабочей базе вышло 3,7 тыс.
 *    чтений, а не сотни тысяч); если по тексту запроса не определить, справочное замечание;
 *  - полное чтение таблицы внутри цикла или большой таблицы;
 *  - в индексе использована только часть полей;
 *  - полный проход по индексу (навигация без границ), особенно внутри цикла;
 *  - широкий индекс на внутренней стороне цикла без узкого напарника (справочная информация).
 */
object PlanReviewer {
    /** Больше этого числа строк на ключ индекс считается широким. */
    const val WIDE_KEY = 100.0
    /** Во сколько раз узкий индекс должен быть уже широкого, чтобы широкий считался лишним. */
    const val NARROW_RATIO = 10.0
    /** Число строк в таблице, начиная с которого полное чтение вне цикла считается предупреждением (пока константа, значение условное). */
    const val BIG_TABLE = 1_000L
    /** Число строк, начиная с которого полное чтение внутри цикла считается опасным. */
    const val BIG_IN_LOOP = 1_000L
    const val WIDE_SINGLE = 1_000.0
    private val PROBE_LABEL = DbPlanStats.PROBE_ROWS.toString()

    private val tableNode = Regex("^Table \"([^\"]+)\"(?: as \"([^\"]+)\")? (.+)$")
    private val indexNode = Regex("^Index \"([^\"]+)\" (.+)$")
    private val ratio = Regex("(\\d+)/(\\d+)")

    fun review(explained: String, stats: PlanStats, sql: String? = null): PlanReview {
        val access = ArrayList<AccessRow>()
        val findings = ArrayList<PlanFinding>()
        fun walk(n: PlanNode, looped: Boolean) {
            val t = tableNode.find(n.text)
            if (t != null) {
                access += table(n, t, looped, stats, findings, sql)
                return
            }
            if (n.text.startsWith("Nested Loop Join", true)) n.children.forEachIndexed { i, ch -> walk(ch, looped || i > 0) }
            else n.children.forEach { walk(it, looped) }
        }
        PlanParser.parse(explained).forEach { walk(it, false) }
        return PlanReview(access, findings)
    }

    private fun table(n: PlanNode, t: MatchResult, looped: Boolean, stats: PlanStats, findings: MutableList<PlanFinding>, sql: String?): AccessRow {
        val table = t.groupValues[1]
        val alias = t.groupValues[2].ifEmpty { null }
        val label = alias?.let { "$table ($it)" } ?: table
        val rows = stats.rows(table)
        val scan = t.groupValues[3]
        val hasAnd = generateSequence(listOf(n)) { level -> level.flatMap { it.children }.ifEmpty { null } }.flatten().any { it.text.startsWith("Bitmap And", true) }
        val uses = ArrayList<IndexUse>()
        fun collect(x: PlanNode) { if (x.indexed) uses += use(x, rows, stats); x.children.forEach(::collect) }
        n.children.forEach(::collect)
        val row = AccessRow(table, alias, rows, scan, uses, looped)
        if (rows == null) findings += PlanFinding(FindingLevel.ESTIMATE, "plan.review.noSize", listOf(label, PROBE_LABEL))

        if (scan.contains("Full Scan", true)) {
            when {
                looped && (rows == null || rows >= BIG_IN_LOOP) -> findings += PlanFinding(FindingLevel.WARN, "plan.review.naturalLoop", listOf(label, count(rows)))
                !looped && rows != null && rows >= BIG_TABLE -> findings += PlanFinding(FindingLevel.WARN, "plan.review.natural", listOf(label, count(rows)))
            }
        }
        for (u in uses) {
            if (u.used in 1 until u.total) findings += PlanFinding(FindingLevel.INFO, "plan.review.partial", listOf(label, u.name, u.used.toString(), u.total.toString(), u.columns.drop(u.used).joinToString(", ")))
            if (u.match.contains("Full Scan", true) && u.total > 0) {
                findings += PlanFinding(if (looped) FindingLevel.WARN else FindingLevel.INFO, if (looped) "plan.review.indexFullLoop" else "plan.review.indexFull", listOf(label, u.name))
            }
        }
        val measured = uses.filter { it.perKey != null }
        if (looped && hasAnd && measured.size >= 2) {
            val wide = measured.maxBy { it.perKey!! }
            val narrow = measured.minBy { it.perKey!! }
            if (wide.perKey!! >= WIDE_KEY && wide.perKey >= narrow.perKey!! * NARROW_RATIO) {
                // ключ из параметра или константы: карта строится один раз, замечания нет; из другой таблицы: читается на каждую строку внешней стороны
                val key = if (sql == null) KeyKind.UNKNOWN else SqlKeys.classify(sql, setOfNotNull(alias, table), wide.columns.take(wide.used.coerceAtLeast(1)))
                val args = listOf(label, wide.name, number(wide.perKey), narrow.name, number(narrow.perKey))
                when (key) {
                    KeyKind.DEPENDENT -> findings += PlanFinding(FindingLevel.WARN, "plan.review.wideAnd", args)
                    KeyKind.UNKNOWN -> findings += PlanFinding(FindingLevel.INFO, "plan.review.wideAndUnknown", args)
                    KeyKind.INVARIANT -> Unit
                }
            }
        } else if (looped && measured.size == 1 && measured[0].perKey!! >= WIDE_SINGLE && !measured[0].columns.isEmpty() && !isUnique(measured[0], stats)) {
            findings += PlanFinding(FindingLevel.INFO, "plan.review.wideSingle", listOf(label, measured[0].name, number(measured[0].perKey)))
        }
        return row
    }

    private fun isUnique(u: IndexUse, stats: PlanStats): Boolean = stats.index(u.name)?.unique == true && u.used == u.total

    private fun use(x: PlanNode, rows: Long?, stats: PlanStats): IndexUse {
        val m = indexNode.find(x.text)
        val name = m?.groupValues?.get(1) ?: x.text
        val match = m?.groupValues?.get(2).orEmpty()
        val info = m?.let { stats.index(name) }
        val total = info?.columns?.size ?: 0
        // «full match», «partial match: 1/3», «lower bound: 1/3, upper bound: 2/3»: берётся наибольшее число использованных полей
        val used = when {
            match.contains("full match", true) || match.contains("Unique Scan", true) -> total
            else -> ratio.findAll(match).map { it.groupValues[1].toInt() }.maxOrNull() ?: if (match.contains("Full Scan", true)) 0 else total
        }
        val sel = if (used > 0) info?.segmentStats?.getOrNull(used - 1)?.takeIf { it > 0 } ?: info?.statistics?.takeIf { it > 0 } else null
        val perKey = when {
            info == null || used == 0 -> null
            info.unique && used == total -> 1.0
            sel != null && rows != null -> rows * sel
            else -> null
        }
        return IndexUse(name, info?.columns.orEmpty(), match, used, total, perKey, info?.foreignKey == true)
    }

    private fun count(rows: Long?) = rows?.let { "%,d".format(it).replace(',', ' ') } ?: "?"
    private fun number(v: Double?) = v?.let { if (it >= 10) Math.round(it).toString() else "%.1f".format(it) } ?: "?"
}
