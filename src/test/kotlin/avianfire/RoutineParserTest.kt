package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RoutineParserTest {
    @Test
    fun procedureWithParamsAndVariables() {
        val text = """
            CREATE OR ALTER PROCEDURE P_TEST (
                A INTEGER NOT NULL,
                B VARCHAR(10) CHARACTER SET WIN1251 = 'x'
            )
            RETURNS (
                RES NUMERIC(18, 2),
                NAME TYPE OF COLUMN T.NAME
            )
            AS
            -- счётчик
            declare variable I integer = 0;
            declare variable S varchar(100);
            declare c cursor for (select id, name from t where x = ';');
            begin
              suspend;
            end
        """.trimIndent()
        val p = assertNotNull(RoutineParser.parse(text))
        assertEquals(Kind.PROCEDURES, p.kind)
        assertEquals("P_TEST", p.name)
        assertEquals(listOf("A", "B"), p.inputs.map { it.name })
        assertEquals("INTEGER", p.inputs[0].typeText)
        assertTrue(p.inputs[0].notNull)
        assertEquals("VARCHAR(10) CHARACTER SET WIN1251", p.inputs[1].typeText)
        assertEquals("= 'x'", p.inputs[1].defaultSource)
        assertEquals(listOf("RES", "NAME"), p.outputs.map { it.name })
        assertEquals("NUMERIC(18, 2)", p.outputs[0].typeText)
        assertEquals(3, p.declarations.size)
        assertEquals("-- счётчик", p.declarations[0].comment)
        assertEquals("integer", p.declarations[0].type)
        assertEquals("= 0", p.declarations[0].default)
        assertTrue(p.declarations[2].cursor)
        assertEquals("select id, name from t where x = ';'", p.declarations[2].type)
        assertEquals("begin\n  suspend;\nend", p.body)
    }

    @Test
    fun functionWithReturnsAndDeterministic() {
        val p = assertNotNull(RoutineParser.parse("CREATE OR ALTER FUNCTION F (A INTEGER) RETURNS VARCHAR(10) DETERMINISTIC AS begin return 'a'; end"))
        assertEquals(Kind.INTERNAL_FUNCTIONS, p.kind)
        assertEquals("VARCHAR(10)", p.returns)
        assertEquals("DETERMINISTIC", p.headerExtra)
        assertEquals(0, p.declarations.size)
        assertEquals("begin return 'a'; end", p.body.trim())
    }

    @Test
    fun triggerHeaderParsing() {
        val p = assertNotNull(RoutineParser.parse("CREATE OR ALTER TRIGGER T_BI FOR COUNTRY\nACTIVE BEFORE INSERT OR UPDATE POSITION 5\nAS\ndeclare variable x integer;\nbegin\nend"))
        val h = assertNotNull(p.trigger)
        assertEquals("COUNTRY", h.relation)
        assertTrue(h.active)
        assertEquals(false, h.after)
        assertEquals(listOf("INSERT", "UPDATE"), h.events)
        assertEquals(5, h.position)
        assertEquals(1, p.declarations.size)
    }

    @Test
    fun databaseTrigger() {
        val p = assertNotNull(RoutineParser.parse("CREATE OR ALTER TRIGGER TD INACTIVE ON TRANSACTION COMMIT POSITION 0 AS begin end"))
        assertEquals("TRANSACTION COMMIT", p.trigger!!.databaseEvent)
        assertEquals(false, p.trigger!!.active)
    }

    @Test
    fun subroutinesStayInBody() {
        val p = assertNotNull(RoutineParser.parse("CREATE OR ALTER PROCEDURE P AS\ndeclare variable a integer;\ndeclare function f returns integer as begin return 1; end\nbegin end"))
        assertEquals(1, p.declarations.size)
        assertTrue(p.body.startsWith("declare function"))
    }

    @Test
    fun refusesCommentsInParameterList() {
        assertNull(RoutineParser.parse("CREATE PROCEDURE P (A INTEGER, -- note\n B INTEGER) AS begin end"))
        assertTrue(RoutineParser.lastError.contains("comments"))
    }

    @Test
    fun buildRoundTrip() {
        val text = "CREATE OR ALTER PROCEDURE P (\n    A INTEGER = 1\n)\nRETURNS (\n    R INTEGER\n)\nAS\ndeclare variable v integer = 2;\nbegin\n  R = A + v;\n  suspend;\nend"
        val p = assertNotNull(RoutineParser.parse(text))
        val again = RoutineParser.build(p.kind, p.name, p.inputs, p.outputs, p.returns, p.headerExtra, p.trigger, p.declarations, p.body)
        assertEquals(text, again)
    }
}
