package avianfire.debug

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Правила [PlanReviewer] на планах, снятых с рабочей базы (расширенный план Firebird 5), и подставной статистике. */
class PlanReviewTest {
    private class Fake(val rows: Map<String, Long>, val indexes: List<IndexStat>) : PlanStats {
        override fun rows(table: String) = rows[table]
        override fun index(name: String) = indexes.firstOrNull { it.name == name }
    }

    private fun idx(name: String, table: String, vararg cols: String, unique: Boolean = false, fk: Boolean = false, sel: Double) =
        IndexStat(name, table, unique, fk, cols.toList(), cols.map { sel }, sel)

    private val stats = Fake(
        mapOf("DOCUMENT" to 165_000L, "WM_TASK" to 446_000L, "WM_TASK_WARES" to 2_760_000L, "CARGO" to 3_790_000L),
        listOf(
            idx("RDB\$PRIMARY22", "DOCUMENT", "DOCID", unique = true, sel = 1.0 / 165_000),
            idx("RDB\$FOREIGN121", "DOCUMENT", "FROMOBJ", fk = true, sel = 1.0 / 530),
            idx("DOCUMENT_IDX_STATUS", "DOCUMENT", "STATUS", sel = 1.0 / 9),
            idx("RDB\$FOREIGN273", "DOCUMENT", "DOCTYPE", fk = true, sel = 1.0 / 9),
            idx("F_WM_TASK", "WM_TASK", "DOCID", fk = true, sel = 1.0 / 110_000),
            idx("RDB\$FOREIGN448", "WM_TASK_WARES", "TASKID", fk = true, sel = 1.0 / 310_000),
            idx("F_TASKWARES_WARESUNIT", "WM_TASK_WARES", "WARESUNITID", fk = true, sel = 1.0 / 7_700),
            idx("RDB\$FOREIGN358", "CARGO", "WARESUNITID", fk = true, sel = 1.0 / 7_700),
        ),
    )

    private val loopPlan = """
        Select Expression
            -> Aggregate
                -> Nested Loop Join (inner)
                    -> Filter
                        -> Table "DOCUMENT" as "D" Access By ID
                            -> Bitmap And
                                -> Bitmap
                                    -> Index "RDB${'$'}FOREIGN121" Range Scan (full match)
                                -> Bitmap
                                    -> Index "DOCUMENT_IDX_STATUS" Range Scan (full match)
                    -> Filter
                        -> Table "WM_TASK" as "T" Access By ID
                            -> Bitmap
                                -> Index "F_WM_TASK" Range Scan (full match)
                    -> Filter
                        -> Table "WM_TASK_WARES" as "TW" Access By ID
                            -> Bitmap And
                                -> Bitmap
                                    -> Index "RDB${'$'}FOREIGN448" Range Scan (full match)
                                -> Bitmap
                                    -> Index "F_TASKWARES_WARESUNIT" Range Scan (full match)
    """.trimIndent()

    private val queryTemplate = """
        select sum(tw.quantity)
          from document d
               left join wm_task t
                    left join wm_task_wares tw on tw.taskid = t.taskid
                 on t.docid = d.docid and t.tasktypeid = :ttid
         where d.doctype = :dtid and d.fromobj = :whid
           and %s
    """.trimIndent()

    private fun wideFindings(condition: String?) =
        PlanReviewer.review(loopPlan, stats, condition?.let { queryTemplate.format(it) }).findings.filter { it.key.startsWith("plan.review.wideAnd") }

    @Test
    fun wideIndexKeyFromAParameterGivesNoNote() {
        assertEquals(emptyList(), wideFindings("tw.waresunitid = :waresunitid"))
        assertEquals(emptyList(), wideFindings(":waresunitid = tw.waresunitid"))
        assertEquals(emptyList(), wideFindings("tw.waresunitid = cast(:w as integer) + 1"))
        assertEquals(emptyList(), wideFindings("tw.waresunitid = 35631"))
    }

    @Test
    fun wideIndexKeyFromAnotherTableIsAWarning() {
        val f = wideFindings("tw.waresunitid = d.bailorid")
        assertEquals(listOf("plan.review.wideAnd"), f.map { it.key })
        assertEquals(FindingLevel.WARN, f[0].level)
        assertEquals("WM_TASK_WARES (TW)", f[0].args[0])
        assertEquals("F_TASKWARES_WARESUNIT", f[0].args[1])
    }

    @Test
    fun undeterminedKeyIsOnlyInformational() {
        // нет текста запроса, нет условия по полю, неравенство, IN: по тексту не определить
        for (cond in listOf(null, "tw.status <> '2'", "tw.waresunitid in (:a, :b)", "waresunitid = :w")) {
            val f = wideFindings(cond)
            assertEquals(listOf("plan.review.wideAndUnknown"), f.map { it.key }, "условие: $cond")
            assertEquals(FindingLevel.INFO, f[0].level)
        }
    }

    @Test
    fun wideAndOutsideLoopIsNotChecked() {
        val r = PlanReviewer.review(loopPlan, stats, queryTemplate.format("tw.waresunitid = d.bailorid"))
        assertEquals(listOf(false, true, true), r.access.map { it.inLoop })
        assertEquals(1, r.findings.count { it.key == "plan.review.wideAnd" }, "у ведущей D два индекса в Bitmap And, но она не в цикле")
    }

    @Test
    fun keyClassifierReadsConditionsIgnoringCommentsAndStrings() {
        val q = "select 1 from a x join b y on y.id = x.id -- y.k = x.z\n where y.k = :p and x.s = 'y.k = x.z' /* y.k = x.q */"
        assertEquals(KeyKind.INVARIANT, SqlKeys.classify(q, setOf("Y"), "K"))
        assertEquals(KeyKind.DEPENDENT, SqlKeys.classify(q, setOf("y"), "id"))
        assertEquals(KeyKind.UNKNOWN, SqlKeys.classify(q, setOf("y"), "nothing"))
        assertEquals(KeyKind.INVARIANT, SqlKeys.classify("select 1 from t where t.a = :x and t.b = current_date", setOf("t"), listOf("a", "b")))
        assertEquals(KeyKind.DEPENDENT, SqlKeys.classify("select 1 from t join u on u.a = t.a where t.b = :x", setOf("u"), listOf("a", "b")))
    }

    /** Запрос с вложенным left join, сервер идёт от слабого фильтра по DOCBONDTYPE и читает DOCBOND по широкому индексу. Утилита вложенных JOIN подтвердила: линейная запись меняет ведущую таблицу. */
    @Test
    fun nestedLeftJoinCaseFromTheWorkingDatabaseIsAWarning() {
        val s = Fake(
            mapOf("DOCBONDTYPE" to 12L, "DOCBOND" to 788_720L),
            listOf(
                idx("RDB\$FOREIGN411", "DOCBOND", "DOCBONDTID", fk = true, sel = 0.3333333432674408),
                idx("RDB\$FOREIGN413", "DOCBOND", "DOC1ID", fk = true, sel = 1.516555471425818e-06),
            ),
        )
        val plan = """
            Select Expression
                -> Sort (record length: 148, key length: 12)
                    -> Filter
                        -> Hash Join (inner)
                            -> Nested Loop Join (inner)
                                -> Filter
                                    -> Table "DOCBONDTYPE" as "DBT" Full Scan
                                -> Filter
                                    -> Table "DOCBOND" as "DB" Access By ID
                                        -> Bitmap And
                                            -> Bitmap
                                                -> Index "RDB${'$'}FOREIGN411" Range Scan (full match)
                                            -> Bitmap
                                                -> Index "RDB${'$'}FOREIGN413" Range Scan (full match)
        """.trimIndent()
        val sql = """
            select db.doc2id
              from docbond db
                   left join docbondtype dbt on dbt.docbondtid=db.docbondtid
                   left join document d
                        left join doctype dt on dt.doctid=d.doctype
                     on d.docid=db.doc2id
             where db.doc1id = :docid_shipmlist
               and dbt.code = 'SHIPMENT'
               and dt.code = 'SALE'
             order by db.doc2id
        """.trimIndent()
        val r = PlanReviewer.review(plan, s, sql)
        val f = r.findings.single()
        assertEquals("plan.review.wideAnd", f.key)
        assertEquals(FindingLevel.WARN, f.level)
        assertEquals(listOf("DOCBOND (DB)", "RDB\$FOREIGN411", "262907", "RDB\$FOREIGN413", "%.1f".format(1.2)), f.args)
    }

    @Test
    fun uniqueLookupInsideLoopIsFine() {
        val plan = """
            Select Expression
                -> Nested Loop Join (inner)
                    -> Filter
                        -> Table "CARGO" as "CG" Access By ID
                            -> Bitmap
                                -> Index "RDB${'$'}FOREIGN358" Range Scan (full match)
                    -> Filter
                        -> Table "DOCUMENT" as "D" Access By ID
                            -> Bitmap
                                -> Index "RDB${'$'}PRIMARY22" Unique Scan
        """.trimIndent()
        val r = PlanReviewer.review(plan, stats)
        assertTrue(r.findings.isEmpty(), r.findings.joinToString { it.key })
        assertEquals(1.0, r.access[1].indexes[0].perKey)
    }

    @Test
    fun fullScanInsideLoopIsFlaggedAndOutsideOnlyWhenBig() {
        val inner = """
            Select Expression
                -> Nested Loop Join (inner)
                    -> Table "DOCUMENT" as "D" Access By ID
                        -> Bitmap
                            -> Index "RDB${'$'}FOREIGN121" Range Scan (full match)
                    -> Table "CARGO" as "CG" Full Scan
        """.trimIndent()
        assertEquals(listOf("plan.review.naturalLoop"), PlanReviewer.review(inner, stats).findings.map { it.key })
        val outer = """
            Select Expression
                -> Table "CARGO" Full Scan
        """.trimIndent()
        assertEquals(listOf("plan.review.natural"), PlanReviewer.review(outer, stats).findings.map { it.key })
        assertEquals(1, PlanReviewer.review(outer, stats).warnings)
        val small = PlanReviewer.review("Select Expression\n    -> Table \"DOCUMENT\" Full Scan", Fake(mapOf("DOCUMENT" to 500L), emptyList()))
        assertTrue(small.findings.isEmpty())
        val edge = { n: Long -> PlanReviewer.review("Select Expression\n    -> Table \"T\" Full Scan", Fake(mapOf("T" to n), emptyList())).warnings }
        assertEquals(0, edge(PlanReviewer.BIG_TABLE - 1))
        assertEquals(1, edge(PlanReviewer.BIG_TABLE))
    }

    @Test
    fun tableWithUnknownSizeIsAnEstimationErrorNotAWarning() {
        // таблица без индексов, пробное чтение не дошло до конца: размер неизвестен
        val plan = "Select Expression\n    -> Table \"WM_TASK_LOT\" as \"TL\" Full Scan"
        val r = PlanReviewer.review(plan, Fake(emptyMap(), emptyList()))
        assertEquals(listOf("plan.review.noSize"), r.findings.map { it.key })
        assertEquals(FindingLevel.ESTIMATE, r.findings[0].level)
        assertEquals(0, r.warnings)
        assertEquals(0, r.infos)
        assertEquals(1, r.estimateErrors)
        assertTrue(r.failedEstimate)
        assertTrue((null as PlanReview?).failedEstimate)
        assertTrue(!PlanReviewer.review(plan, Fake(mapOf("WM_TASK_LOT" to 50L), emptyList())).failedEstimate)
    }

    @Test
    fun partialMatchAndIndexFullScanAreReported() {
        val s = Fake(mapOf("T" to 1_000_000L), listOf(idx("IX", "T", "A", "B", "C", sel = 1.0 / 5_000)))
        val plan = """
            Select Expression
                -> Table "T" Access By ID
                    -> Bitmap
                        -> Index "IX" Range Scan (partial match: 1/3)
        """.trimIndent()
        val f = PlanReviewer.review(plan, s).findings
        assertEquals(listOf("plan.review.partial"), f.map { it.key })
        assertEquals(listOf("T", "IX", "1", "3", "B, C"), f[0].args)
        val nav = PlanReviewer.review("Select Expression\n    -> Table \"T\" Access By ID\n        -> Index \"IX\" Full Scan", s).findings
        assertEquals(listOf("plan.review.indexFull"), nav.map { it.key })
    }
}
