package avianfire.debug

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ProcPlansTest {
    private val source = """
        declare variable v integer;
        declare c cursor for (select id from t where x = :p_in);
        begin
          for select a, b from t2 where k = :v into :a, :b do begin
            insert into t3 (a) values (:a);
          end
          update t set z = :p_in where id = :v;
          if (p_in > 0) then select count(*) from t4 into :v;
          execute statement 'select 1';
        end
    """.trimIndent()

    private fun def() = ProcDef("P", listOf(ProcParam("P_IN", "INTEGER", null)), emptyList(), PsqlParser.parse(source), source)

    @Test
    fun collectsEveryQueryInTheBodyWithBoundVariables() {
        val seen = ArrayList<String>()
        val plans = ProcPlans({ sql -> seen += sql; "PLAN (T NATURAL)" to "Select Expression\n    -> Table \"T\" Full Scan" }) { it }.collect(def())
        assertEquals(listOf("CURSOR c", "FOR SELECT", "INSERT", "UPDATE", "SELECT"), plans.map { it.kind })
        assertEquals(listOf(2, 4, 5, 7, 8), plans.map { it.line })
        assertTrue(seen[0].contains("x = CAST(? AS INTEGER)"), seen[0])
        assertTrue(seen[3].contains("z = CAST(? AS INTEGER) where id = CAST(? AS integer)"), seen[3])
        // «EXECUTE STATEMENT» плана не имеет и в список не попадает; в запрос без INTO переменные из INTO не входят
        assertTrue(plans.none { it.sql.contains("select 1") })
        assertTrue(plans[4].sql.trimStart().startsWith("select count(*) from t4") && !plans[4].sql.contains("into"))
        assertEquals("PLAN (T NATURAL)", plans[0].classic)
    }

    @Test
    fun serverRejectionIsReportedPerStatement() {
        var calls = 0
        val plans = ProcPlans({ sql -> calls++; if (sql.contains("t3")) throw IllegalStateException("Table unknown\nT3") else "PLAN" to "Select Expression" }) { it }.collect(def())
        val failed = assertNotNull(plans.firstOrNull { it.error != null })
        assertEquals("INSERT", failed.kind)
        assertEquals("Table unknown", failed.error)
        assertEquals(4, plans.count { it.error == null })
        assertEquals(5 + 1, calls) // неудачный запрос пробуется ещё раз с голыми именами переменных
    }
}
