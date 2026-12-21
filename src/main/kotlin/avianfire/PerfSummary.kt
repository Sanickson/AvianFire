package avianfire

/** Текст сводки «Итого» по замеру запроса: время и таблица «вставок, изменений, удалений» по затронутым таблицам (SQL-редактор и режим SQL отладки). */
object PerfSummary {
    private fun blankZero(n: Long) = if (n == 0L) "" else n.toString()

    fun text(p: PerfResult?, ms: Long, outcomeText: String, perfNote: String?): String = buildString {
        if (p == null) {
            outcomeText.takeIf { it.isNotBlank() }?.let { appendLine(it); appendLine() }
            appendLine(t("perf.queryTime") + ": " + Duration.format(ms.toDouble()))
            perfNote?.let { appendLine(t("perf.unavailable", it)) }
            return@buildString
        }
        appendLine(
            t("perf.queryTime") + ": " + listOf(
                t("perf.prepare") to p.prepareMs, t("perf.execute") to p.executeMs, t("perf.fetch") to p.fetchMs, t("perf.avgFetch") to p.avgFetchMs,
            ).joinToString("; ") { (label, ms) -> label + " " + Duration.format(ms) },
        )
        appendLine()
        // таблица в тексте: имя таблицы и число вставок, изменений и удалений
        val changed = p.tables.filter { it.inserts + it.updates + it.deletes > 0 }.sortedBy { it.name }
        if (changed.isEmpty()) { appendLine(t("sql.summary.noChanges")); return@buildString }
        val head = listOf(t("sql.summary.table"), t("sql.summary.inserts"), t("sql.summary.updates"), t("sql.summary.deletes"))
        val rows = changed.map { listOf(it.name, blankZero(it.inserts), blankZero(it.updates), blankZero(it.deletes)) } +
            listOf(listOf(t("sql.summary.total"), changed.sumOf { it.inserts }.toString(), changed.sumOf { it.updates }.toString(), changed.sumOf { it.deletes }.toString()))
        val widths = head.indices.map { c -> (rows + listOf(head)).maxOf { it[c].length } }
        fun line(r: List<String>) = r.indices.joinToString("  ") { c -> if (c == 0) r[c].padEnd(widths[c]) else r[c].padStart(widths[c]) }
        appendLine(line(head))
        appendLine(widths.joinToString("  ") { "-".repeat(it) })
        rows.dropLast(1).forEach { appendLine(line(it)) }
        appendLine(widths.joinToString("  ") { "-".repeat(it) })
        appendLine(line(rows.last()))
    }.trimEnd()
}
