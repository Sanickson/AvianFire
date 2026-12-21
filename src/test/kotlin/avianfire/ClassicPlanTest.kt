package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ClassicPlanTest {
    private fun dump(n: PlanNode, out: MutableList<String> = ArrayList(), d: Int = 0): List<String> {
        out += "  ".repeat(d) + n.text; n.children.forEach { dump(it, out, d + 1) }; return out
    }

    @Test fun simple() {
        val r = PlanParser.fromClassic("PLAN (D INDEX (RDB\$PRIMARY22))")
        assertEquals(listOf("Table \"D\" Access By Index", "  Index \"RDB\$PRIMARY22\""), dump(r.single()))
    }

    @Test fun joinSort() {
        val r = PlanParser.fromClassic("PLAN SORT (JOIN (A NATURAL, B ORDER IDX1 INDEX (IDX2)))")
        assertEquals(
            listOf("Sort", "  Nested Loop Join", "    Table \"A\" Full Scan", "    Table \"B\" Access By Index", "      Index \"IDX1\" Order", "      Index \"IDX2\""),
            dump(r.single()),
        )
    }

    @Test fun garbage() = assertEquals(0, PlanParser.fromClassic("PLAN (").size)

    @Test fun aliasesResolved() {
        val a = PlanParser.aliases("select * from document d join \"Items\" as i on i.id = d.id left join cl where 1=1")
        assertEquals(mapOf("D" to "DOCUMENT", "I" to "ITEMS"), a)
        val r = PlanParser.fromClassic("PLAN JOIN (D NATURAL, I INDEX (X))", a)
        assertEquals("Table \"DOCUMENT\" as \"D\" Full Scan", r.single().children[0].text)
    }

    @Test fun procedureInJoin25() {
        val r = PlanParser.fromClassic("PLAN SORT (JOIN (JOIN (T INDEX (I1), TW INDEX (I2))(S NATURAL)\nPLAN (S NATURAL)))")
        assertEquals(1, r.size)
        val join = r[0].children[0]
        assertEquals(2, join.children.size)
        assertTrue(join.children[1].text.startsWith("Procedure Scan"))
        assertEquals("Table \"S\" Full Scan", join.children[1].children[0].text)
    }

    @Test fun procedureNamedFromQuery() {
        val sql = "select 1 from t left join shift_by_datetime(tw.endtime) sh on 1=1 left join (select 1 from x) q on 1=1"
        val names = PlanParser.procedureCalls(sql, setOf("SHIFT_BY_DATETIME"))
        assertEquals(listOf("SHIFT_BY_DATETIME"), names)
        val r = PlanParser.fromClassic("PLAN SORT (JOIN (T INDEX (I1), (S NATURAL)\nPLAN (S NATURAL)))".replace("T INDEX (I1), ", "T INDEX (I1)"), procedures = names)
        val proc = r[0].children[0].children[1]
        assertEquals("SHIFT_BY_DATETIME", proc.procedure)
        assertEquals("Procedure Scan \"SHIFT_BY_DATETIME\"", proc.text)
    }

    @Test fun secondProcedureTable() {
        val sql = "select 1 from task_t t left join proc_a(t.x) a on 1=1 left join proc_b(t.y) n on 1=1"
        val r = PlanParser.fromClassic("PLAN JOIN (JOIN (T INDEX (I1))(S NATURAL) PLAN (S NATURAL), GETOBJECTNAME NATURAL)",
            PlanParser.aliases(sql), PlanParser.procedureCalls(sql, setOf("PROC_A", "PROC_B")), PlanParser.queryNames(sql))
        val join = r[0]
        assertEquals(3, join.children.size)
        assertEquals("PROC_A", join.children[1].procedure)
        assertEquals("PROC_B", join.children[2].procedure)
        assertEquals("Table \"GETOBJECTNAME\" Full Scan", join.children[2].children[0].text)
    }
}
