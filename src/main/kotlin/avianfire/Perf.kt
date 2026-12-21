package avianfire

import java.sql.Connection

class TableStat(
    val name: String,
    val seqReads: Long, val idxReads: Long, val inserts: Long, val updates: Long, val deletes: Long,
    val backouts: Long, val purges: Long, val expunges: Long,
) {
    val total: Long get() = seqReads + idxReads + inserts + updates + deletes + backouts + purges + expunges

    operator fun minus(o: TableStat) = TableStat(
        name, seqReads - o.seqReads, idxReads - o.idxReads, inserts - o.inserts, updates - o.updates, deletes - o.deletes,
        backouts - o.backouts, purges - o.purges, expunges - o.expunges,
    )
}

class StatSnapshot(
    /** reads, writes, fetches, marks */
    val io: LongArray,
    val memoryUsed: Long,
    val memoryMax: Long,
    val buffers: Long,
    val tables: Map<String, TableStat>,
)

/** Результат измерения одного оператора. Время в миллисекундах (с дробной частью). */
class PerfResult(
    val prepareMs: Double,
    val executeMs: Double,
    val fetchMs: Double,
    val rows: Int,
    val reads: Long, val writes: Long, val fetches: Long, val marks: Long,
    val memoryCurrent: Long,
    val memoryMax: Long,
    val buffers: Long,
    val tables: List<TableStat>,
) {
    val avgFetchMs: Double get() = if (rows > 0) fetchMs / rows else 0.0

    fun asText(): String = buildString {
        fun ms(v: Double) = "%.1f ms".format(v)
        appendLine("Query Time")
        appendLine("  Prepare: ${ms(prepareMs)}")
        appendLine("  Execute: ${ms(executeMs)}")
        appendLine("  Fetch: ${ms(fetchMs)} ($rows rows, avg ${"%.3f".format(avgFetchMs)} ms/row)")
        appendLine("Memory")
        appendLine("  Current: $memoryCurrent")
        appendLine("  Max: $memoryMax")
        appendLine("  Buffers: $buffers")
        appendLine("Operations")
        appendLine("  Reads: $reads")
        appendLine("  Writes: $writes")
        appendLine("  Fetches: $fetches")
        appendLine("  Marks: $marks")
        appendLine("Tables")
        appendLine("  Table\tTotal\tIR\tNIR\tUPD\tDEL\tINS\tBackouts\tPurges\tExpunges")
        tables.forEach { appendLine("  ${it.name}\t${it.total}\t${it.idxReads}\t${it.seqReads}\t${it.updates}\t${it.deletes}\t${it.inserts}\t${it.backouts}\t${it.purges}\t${it.expunges}") }
    }
}

/**
 * Статистика текущего соединения из MON$-таблиц. Идентификаторы статистики действуют только внутри одного снимка,
 * поэтому каждый запрос связывает данные с MON$ATTACHMENTS сам. Соединение [monitor] должно быть отдельным и в режиме автокоммита.
 */
object Perf {
    /** `MON$TABLE_STATS` (счётчики по таблицам) есть с Firebird 3; версия известна драйверу без обращения к серверу. */
    private fun hasTableStats(c: Connection) = runCatching { c.metaData.databaseMajorVersion >= 3 }.getOrDefault(true)

    /**
     * Номер соединения [c]. Для Firebird 2.5 соединение запоминается: счётчики по таблицам там даёт только запрос `isc_database_info`
     * к самому измеряемому соединению (см. [LegacyTableStats]), а снимки читаются через отдельное соединение монитора по этому номеру.
     */
    fun attachmentId(c: Connection): Long {
        val id = c.createStatement().use { st -> st.executeQuery("select current_connection from rdb\$database").use { it.next(); it.getLong(1) } }
        if (!hasTableStats(c)) LegacyTableStats.register(c, id)
        return id
    }

    fun snapshot(monitor: Connection, attachment: Long): StatSnapshot {
        val io = LongArray(4)
        var used = 0L
        var max = 0L
        var buffers = 0L
        val tables = LinkedHashMap<String, TableStat>()
        monitor.prepareStatement(
            "select io.mon\$page_reads, io.mon\$page_writes, io.mon\$page_fetches, io.mon\$page_marks from mon\$io_stats io " +
                "join mon\$attachments a on a.mon\$stat_id = io.mon\$stat_id where a.mon\$attachment_id = ? and io.mon\$stat_group = 1",
        ).use { ps ->
            ps.setLong(1, attachment)
            ps.executeQuery().use { rs -> if (rs.next()) for (i in 0..3) io[i] = rs.getLong(i + 1) }
        }
        monitor.prepareStatement(
            "select m.mon\$memory_used, m.mon\$max_memory_used from mon\$memory_usage m " +
                "join mon\$attachments a on a.mon\$stat_id = m.mon\$stat_id where a.mon\$attachment_id = ? and m.mon\$stat_group = 1",
        ).use { ps ->
            ps.setLong(1, attachment)
            ps.executeQuery().use { rs -> if (rs.next()) { used = rs.getLong(1); max = rs.getLong(2) } }
        }
        monitor.createStatement().use { st -> st.executeQuery("select mon\$page_buffers from mon\$database").use { if (it.next()) buffers = it.getLong(1) } }
        if (!hasTableStats(monitor)) tables += LegacyTableStats.read(monitor, attachment)
        else monitor.prepareStatement(
            "select ts.mon\$table_name, r.mon\$record_seq_reads, r.mon\$record_idx_reads, r.mon\$record_inserts, r.mon\$record_updates, " +
                "r.mon\$record_deletes, r.mon\$record_backouts, r.mon\$record_purges, r.mon\$record_expunges " +
                "from mon\$table_stats ts join mon\$record_stats r on r.mon\$stat_id = ts.mon\$record_stat_id " +
                "join mon\$attachments a on a.mon\$stat_id = ts.mon\$stat_id where a.mon\$attachment_id = ? and ts.mon\$stat_group = 1",
        ).use { ps ->
            ps.setLong(1, attachment)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val name = rs.getString(1).trim()
                    tables[name] = TableStat(name, rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getLong(6), rs.getLong(7), rs.getLong(8), rs.getLong(9))
                }
            }
        }
        return StatSnapshot(io, used, max, buffers, tables)
    }

    /** Пустой снимок: у оператора счётчики начинаются с нуля, вычитать нечего. */
    val EMPTY = StatSnapshot(LongArray(4), 0, 0, 0, emptyMap())

    /**
     * Статистика самого свежего оператора соединения [attachment]: у открытого, ещё не дочитанного запроса она есть и растёт по мере
     * чтения (в отличие от счётчиков соединения, которые сервер пополняет при закрытии оператора). null, если у соединения нет операторов.
     * [before]: снимок соединения до запроса, нужен только на Firebird 2.5 (там прирост счётчиков соединения, а не оператора).
     */
    fun statementSnapshot(monitor: Connection, attachment: Long, before: StatSnapshot = EMPTY): StatSnapshot? {
        // у Firebird 2.5 счётчиков отдельного оператора нет, но счётчики соединения по таблицам растут и при открытом курсоре (проверено на 2.5.9):
        // берётся их прирост с начала запроса; страницы и память не показываются
        if (!hasTableStats(monitor)) {
            val zero = { n: String -> TableStat(n, 0, 0, 0, 0, 0, 0, 0, 0) }
            val now = LegacyTableStats.read(monitor, attachment)
            if (now.isEmpty()) return null
            return StatSnapshot(LongArray(4), 0, 0, 0, now.mapValues { (n, v) -> v - (before.tables[n] ?: zero(n)) }.filterValues { it.total != 0L })
        }
        // идентификаторы статистики меняются от снимка к снимку, поэтому стабильный номер оператора берётся отдельно, а каждый запрос
        // связывает с ним статистику сам
        val statement = monitor.prepareStatement("select first 1 st.mon\$statement_id from mon\$statements st where st.mon\$attachment_id = ? order by st.mon\$statement_id desc").use { ps ->
            ps.setLong(1, attachment)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else return null }
        }
        val io = LongArray(4)
        var used = 0L
        var max = 0L
        var buffers = 0L
        val tables = LinkedHashMap<String, TableStat>()
        monitor.prepareStatement(
            "select io.mon\$page_reads, io.mon\$page_writes, io.mon\$page_fetches, io.mon\$page_marks from mon\$io_stats io " +
                "join mon\$statements st on st.mon\$stat_id = io.mon\$stat_id where st.mon\$statement_id = ? and io.mon\$stat_group = 3",
        ).use { ps ->
            ps.setLong(1, statement)
            ps.executeQuery().use { rs -> if (rs.next()) for (i in 0..3) io[i] = rs.getLong(i + 1) }
        }
        monitor.prepareStatement(
            "select m.mon\$memory_used, m.mon\$max_memory_used from mon\$memory_usage m " +
                "join mon\$statements st on st.mon\$stat_id = m.mon\$stat_id where st.mon\$statement_id = ? and m.mon\$stat_group = 3",
        ).use { ps ->
            ps.setLong(1, statement)
            ps.executeQuery().use { rs -> if (rs.next()) { used = rs.getLong(1); max = rs.getLong(2) } }
        }
        monitor.createStatement().use { st -> st.executeQuery("select mon\$page_buffers from mon\$database").use { if (it.next()) buffers = it.getLong(1) } }
        monitor.prepareStatement(
            "select ts.mon\$table_name, r.mon\$record_seq_reads, r.mon\$record_idx_reads, r.mon\$record_inserts, r.mon\$record_updates, " +
                "r.mon\$record_deletes, r.mon\$record_backouts, r.mon\$record_purges, r.mon\$record_expunges " +
                "from mon\$table_stats ts join mon\$record_stats r on r.mon\$stat_id = ts.mon\$record_stat_id " +
                "join mon\$statements st on st.mon\$stat_id = ts.mon\$stat_id where st.mon\$statement_id = ? and ts.mon\$stat_group = 3",
        ).use { ps ->
            ps.setLong(1, statement)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val name = rs.getString(1).trim()
                    tables[name] = TableStat(name, rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getLong(6), rs.getLong(7), rs.getLong(8), rs.getLong(9))
                }
            }
        }
        return StatSnapshot(io, used, max, buffers, tables)
    }

    fun result(before: StatSnapshot, after: StatSnapshot, prepareMs: Double, executeMs: Double, fetchMs: Double, rows: Int): PerfResult {
        val zero = { n: String -> TableStat(n, 0, 0, 0, 0, 0, 0, 0, 0) }
        val changed = after.tables.values.map { it - (before.tables[it.name] ?: zero(it.name)) }.filter { it.total != 0L }.sortedByDescending { it.total }
        return PerfResult(
            prepareMs, executeMs, fetchMs, rows,
            after.io[0] - before.io[0], after.io[1] - before.io[1], after.io[2] - before.io[2], after.io[3] - before.io[3],
            after.memoryUsed, after.memoryMax, after.buffers, changed,
        )
    }
}

/** Узел дерева плана. */
class PlanNode(val text: String, val level: Int, val procedure: String? = null) {
    val children = ArrayList<PlanNode>()

    val fullScan: Boolean get() = text.contains("Full Scan", true)
    val indexed: Boolean get() = text.startsWith("Index ", true)
    val sort: Boolean get() = text.startsWith("Sort", true)
    override fun toString() = text
}

object PlanParser {
    /** Разбирает «explained plan» Firebird: корни без `->`, вложенность по отступу. */
    fun parse(plan: String): List<PlanNode> {
        val roots = ArrayList<PlanNode>()
        val stack = ArrayList<PlanNode>()
        for (line in plan.lines()) {
            if (line.isBlank()) continue
            val arrow = line.indexOf("->")
            val indent = if (arrow >= 0) arrow else line.takeWhile { it == ' ' }.length
            val text = (if (arrow >= 0) line.substring(arrow + 2) else line).trim()
            val node = PlanNode(text, indent)
            while (stack.isNotEmpty() && stack.last().level >= indent) stack.removeAt(stack.size - 1)
            if (stack.isEmpty()) roots += node else stack.last().children += node
            stack += node
        }
        return roots
    }

    /**
     * Дерево из классического плана (`PLAN JOIN (A NATURAL, B INDEX (I))`), когда расширенного нет (Firebird 2.5): сервер
     * называет в нём только псевдонимы таблиц. Не разобрав текст, возвращает пусто.
     */
    fun fromClassic(plan: String, aliases: Map<String, String> = emptyMap(), procedures: List<String> = emptyList(), queryNames: Set<String>? = null): List<PlanNode> {
        val procNames = procedures.iterator()
        val tokens = Regex("""\(|\)|,|[^\s(),]+""").findAll(plan).map { it.value }.toList()
        var pos = 0
        fun peek() = tokens.getOrNull(pos)
        fun eat(s: String? = null): String? {
            val x = peek() ?: return null
            if (s != null && !x.equals(s, true)) return null
            pos++; return x
        }
        var inProc = 0
        lateinit var expr0: (Int) -> PlanNode
        // Таблица без псевдонима из запроса, пока в запросе есть ещё не названная процедура: это таблица из тела процедуры (так 2.5 показывает вторую и следующие процедуры)
        fun expr(level: Int): PlanNode {
            val n = expr0(level)
            if (queryNames == null || inProc > 0 || !procNames.hasNext()) return n
            val m = Regex("^Table \"([^\"]+)\" (?:Full Scan|Access By Index)$").find(n.text) ?: return n
            if (m.groupValues[1].uppercase() in queryNames) return n
            val proc = procNames.next()
            return PlanNode("Procedure Scan \"$proc\"", level, proc).also { it.children += n }
        }
        expr0 = fun(level: Int): PlanNode {
            val word = peek() ?: throw IllegalStateException()
            if (word == "(") {
                // Выборка из процедуры в Firebird 2.5: имени нет, её план идёт в скобках `(S NATURAL)` и повторяется как `PLAN (S NATURAL)`.
                pos++
                inProc++
                val inner = expr(level + 1)
                if (eat(")") == null) throw IllegalStateException()
                val proc = if (procNames.hasNext()) procNames.next() else null
                val node = PlanNode(if (proc != null) "Procedure Scan \"$proc\"" else "Procedure Scan", level, proc)
                if (peek().equals("PLAN", true) && tokens.getOrNull(pos + 1) == "(") {
                    pos += 2
                    node.children += expr(level + 1)
                    if (eat(")") == null) throw IllegalStateException()
                } else node.children += inner
                inProc--
                return node
            }
            val kind = when (word.uppercase()) {
                "JOIN" -> "Nested Loop Join"
                "MERGE" -> "Merge Join"
                "HASH" -> "Hash Join"
                "SORT" -> "Sort"
                else -> null
            }
            if (kind != null && tokens.getOrNull(pos + 1) == "(") {
                pos += 2
                val node = PlanNode(kind, level)
                do { node.children += expr(level + 1) } while (eat(",") != null || peek() == "(")
                if (eat(")") == null) throw IllegalStateException()
                return node
            }
            val names = ArrayList<String>()
            while (peek() != null && peek()!!.uppercase() !in setOf("NATURAL", "INDEX", "ORDER")) names += eat()!!
            if (names.isEmpty()) throw IllegalStateException()
            val alias = names.last()
            val real = aliases[alias.uppercase()] ?: alias
            val label = if (names.size == 1 && real == alias) "\"$alias\"" else "\"$real\" as \"${names.joinToString(" ")}\""
            if (eat("NATURAL") != null) return PlanNode("Table $label Full Scan", level)
            val node = PlanNode("Table $label Access By Index", level)
            fun indexList() {
                if (eat("(") == null) throw IllegalStateException()
                do { node.children += PlanNode("Index \"${eat()}\"", level + 1) } while (eat(",") != null)
                if (eat(")") == null) throw IllegalStateException()
            }
            if (eat("ORDER") != null) {
                node.children += PlanNode("Index \"${eat()}\" Order", level + 1)
                if (eat("INDEX") != null) indexList()
            } else if (eat("INDEX") != null) indexList() else throw IllegalStateException()
            return node
        }
        return try {
            if (peek()?.equals("PLAN", true) != true) return emptyList()
            val roots = ArrayList<PlanNode>()
            while (eat("PLAN") != null) {
                val wrapped = eat("(") != null
                roots += expr(0)
                if (wrapped && eat(")") == null) throw IllegalStateException()
            }
            if (pos < tokens.size) emptyList() else roots
        } catch (_: Exception) { emptyList() }
    }

    /** Все имена из `FROM`/`JOIN` запроса: таблицы и псевдонимы (ВЕРХНИМ РЕГИСТРОМ). */
    fun queryNames(sql: String): Set<String> =
        fromRef.findAll(sql).flatMap { m -> listOf(m.groupValues[1], m.groupValues[2]) }.map { it.trim('"').uppercase() }.filter { it.isNotEmpty() }.toSet()

    private val procCall = Regex("""\b(?:from|join)\s+("[^"]+"|[A-Za-z_][\w$]*)\s*\(""", RegexOption.IGNORE_CASE)

    /** Имена вызываемых в `FROM`/`JOIN` процедур по порядку появления в запросе; из [known] (ВЕРХНИМ РЕГИСТРОМ), остальное это не процедуры. */
    fun procedureCalls(sql: String, known: Set<String>): List<String> =
        procCall.findAll(sql).map { it.groupValues[1].trim('"') }.filter { it.uppercase() in known }.map { it.uppercase() }.toList()

    private val fromRef = Regex("""\b(?:from|join)\s+("[^"]+"|[A-Za-z_][\w$]*)(?:\s+(?:as\s+)?("[^"]+"|[A-Za-z_][\w$]*))?""", RegexOption.IGNORE_CASE)
    private val notAlias = setOf("WHERE", "JOIN", "LEFT", "RIGHT", "FULL", "INNER", "OUTER", "CROSS", "NATURAL", "ON", "GROUP", "ORDER", "HAVING",
        "UNION", "PLAN", "ROWS", "WITH", "INTO", "FOR", "FETCH", "OFFSET", "SELECT", "WINDOW")

    /** Псевдонимы таблиц из текста запроса (ВЕРХНИМ РЕГИСТРОМ → имя таблицы), для подстановки в классический план. */
    fun aliases(sql: String): Map<String, String> {
        val map = HashMap<String, String>()
        for (m in fromRef.findAll(sql)) {
            val table = m.groupValues[1].trim('"')
            val alias = m.groupValues[2].trim('"')
            if (alias.isEmpty() || alias.uppercase() in notAlias) continue
            map.putIfAbsent(alias.uppercase(), table.uppercase())
        }
        return map
    }

    private val tableRef = Regex("^Table \"([^\"]+)\"(?: as \"([^\"]+)\")? (.+)$")

    /** Таблицы плана: имя, алиас, способ доступа и используемые индексы. */
    fun accessSummary(roots: List<PlanNode>): List<List<String>> {
        val rows = ArrayList<List<String>>()
        fun walk(n: PlanNode) {
            val m = tableRef.find(n.text)
            if (m != null) {
                val indexes = ArrayList<String>()
                fun idx(x: PlanNode) { if (x.indexed) indexes += x.text; x.children.forEach(::idx) }
                n.children.forEach(::idx)
                rows += listOf(m.groupValues[1], m.groupValues[2], m.groupValues[3], indexes.joinToString("; "))
            }
            n.children.forEach(::walk)
        }
        roots.forEach(::walk)
        return rows
    }
}

/**
 * Счётчики по таблицам для Firebird 2.5, где нет `MON$TABLE_STATS`: информация о базе (`isc_database_info`, элементы
 * `isc_info_read_seq_count` 23 … `isc_info_expunge_count` 30). Сервер отдаёт их только для того соединения, которое спрашивает, как
 * список пар «номер таблицы, счётчик» с начала соединения; номер переводится в имя по `RDB$RELATIONS`. К драйверу обращение через
 * рефлексию: Jaybird 5 лежит в своём загрузчике классов.
 */
object LegacyTableStats {
    private class Source(val connection: java.lang.ref.WeakReference<Connection>)

    private val sources = java.util.concurrent.ConcurrentHashMap<Pair<String, Long>, Source>()
    private val names = java.util.concurrent.ConcurrentHashMap<String, Map<Int, String>>()

    private fun key(c: Connection, attachment: Long) = Pair(runCatching { c.metaData.url }.getOrNull().orEmpty(), attachment)

    fun register(c: Connection, attachment: Long) {
        sources[key(c, attachment)] = Source(java.lang.ref.WeakReference(c))
    }

    /** Счётчики соединения [attachment]; пусто, если соединение не регистрировалось ([Perf.attachmentId]) или драйвер не умеет. */
    fun read(monitor: Connection, attachment: Long): Map<String, TableStat> {
        val source = sources[key(monitor, attachment)]?.connection?.get()?.takeIf { runCatching { !it.isClosed }.getOrDefault(false) } ?: return emptyMap()
        val counters = try { counters(source) } catch (e: Exception) { return emptyMap() }
        val ids = counters.values.flatMap { it.keys }.toSet()
        val relationNames = relationNames(monitor, ids)
        val result = LinkedHashMap<String, TableStat>()
        for (id in ids) {
            val name = relationNames[id] ?: continue
            fun of(item: Int) = counters[item]?.get(id) ?: 0L
            result[name] = TableStat(name, of(SEQ), of(IDX), of(INSERT), of(UPDATE), of(DELETE), of(BACKOUT), of(PURGE), of(EXPUNGE))
        }
        return result
    }

    /** Размер ответа; больше 32767 сервер 2.5 отвергает («Incorrect parameters ... INF_database_info»). */
    private const val INFO_BUFFER = 32000
    private const val SEQ = 23
    private const val IDX = 24
    private const val INSERT = 25
    private const val UPDATE = 26
    private const val DELETE = 27
    private const val BACKOUT = 28
    private const val PURGE = 29
    private const val EXPUNGE = 30

    /** Элемент информации → (номер таблицы → счётчик). */
    private fun counters(source: Connection): Map<Int, Map<Int, Long>> {
        val loader = source.javaClass.classLoader
        val connectionType = Class.forName("org.firebirdsql.jdbc.FirebirdConnection", true, loader)
        val database = connectionType.getMethod("getFbDatabase").invoke(source.unwrap(connectionType))
        val databaseType = Class.forName("org.firebirdsql.gds.ng.FbDatabase", true, loader)
        val items = byteArrayOf(SEQ.toByte(), IDX.toByte(), INSERT.toByte(), UPDATE.toByte(), DELETE.toByte(), BACKOUT.toByte(), PURGE.toByte(), EXPUNGE.toByte(), 1)
        val answer = databaseType.getMethod("getDatabaseInfo", ByteArray::class.java, Int::class.javaPrimitiveType).invoke(database, items, INFO_BUFFER) as ByteArray
        return parse(answer)
    }

    internal fun parse(answer: ByteArray): Map<Int, Map<Int, Long>> {
        val result = LinkedHashMap<Int, MutableMap<Int, Long>>()
        fun u8(i: Int) = answer[i].toInt() and 0xff
        var i = 0
        while (i + 3 <= answer.size && u8(i) != 1) {
            val item = u8(i)
            val length = u8(i + 1) or (u8(i + 2) shl 8)
            i += 3
            val end = minOf(i + length, answer.size)
            val entries = result.getOrPut(item) { LinkedHashMap() }
            while (i + 6 <= end) {
                val relation = u8(i) or (u8(i + 1) shl 8)
                val count = u8(i + 2).toLong() or (u8(i + 3).toLong() shl 8) or (u8(i + 4).toLong() shl 16) or (u8(i + 5).toLong() shl 24)
                entries[relation] = count
                i += 6
            }
            i = end
        }
        return result
    }

    /** Имена таблиц по номерам; справочник читается один раз на базу и перечитывается, когда встретился неизвестный номер. */
    private fun relationNames(monitor: Connection, needed: Set<Int>): Map<Int, String> {
        val url = runCatching { monitor.metaData.url }.getOrNull().orEmpty()
        names[url]?.takeIf { it.keys.containsAll(needed) }?.let { return it }
        val loaded = monitor.createStatement().use { st ->
            st.executeQuery("select rdb\$relation_id, rdb\$relation_name from rdb\$relations where rdb\$relation_id is not null").use { rs ->
                buildMap { while (rs.next()) put(rs.getInt(1), rs.getString(2).trim()) }
            }
        }
        names[url] = loaded
        return loaded
    }
}
