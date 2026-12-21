package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlanParserTest {
    private val plan = """
        Select Expression
            -> Filter
                -> Sort (record length: 188, key length: 84)
                    -> Nested Loop Join (outer)
                        -> Filter
                            -> Table "COUNTRY" as "C" Access By ID
                                -> Bitmap
                                    -> Index "RDB${'$'}PRIMARY269" Range Scan (lower bound: 1/1)
                        -> Filter
                            -> Table "COUNTRYCATEGORY" as "CC" Full Scan
    """.trimIndent()

    @Test
    fun buildsTreeByIndentation() {
        val roots = PlanParser.parse(plan)
        assertEquals(1, roots.size)
        assertEquals("Select Expression", roots[0].text)
        assertEquals("Filter", roots[0].children[0].text)
        assertTrue(roots[0].children[0].children[0].sort)
    }

    @Test
    fun accessSummaryListsTablesAndIndexes() {
        val rows = PlanParser.accessSummary(PlanParser.parse(plan))
        assertEquals(2, rows.size)
        assertEquals(listOf("COUNTRY", "C", "Access By ID"), rows[0].take(3))
        assertTrue(rows[0][3].contains("RDB\$PRIMARY269"))
        assertEquals(listOf("COUNTRYCATEGORY", "CC", "Full Scan", ""), rows[1])
    }

    @Test
    fun statsDifferenceKeepsOnlyChangedTables() {
        val a = StatSnapshot(longArrayOf(1, 2, 3, 4), 100, 200, 2048, mapOf("T1" to TableStat("T1", 1, 2, 0, 0, 0, 0, 0, 0)))
        val b = StatSnapshot(longArrayOf(1, 2, 13, 5), 150, 250, 2048, mapOf("T1" to TableStat("T1", 1, 7, 0, 0, 0, 0, 0, 0), "T2" to TableStat("T2", 3, 0, 0, 0, 0, 0, 0, 0)))
        val r = Perf.result(a, b, 1.0, 2.0, 3.0, 10)
        assertEquals(10, r.fetches)
        assertEquals(listOf("T1", "T2"), r.tables.map { it.name }.sorted())
        assertEquals(5, r.tables.first { it.name == "T1" }.idxReads)
    }
}
