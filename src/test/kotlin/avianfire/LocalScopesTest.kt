package avianfire

import avianfire.debug.ExecuteBlockParser
import kotlin.test.Test
import kotlin.test.assertEquals

class LocalScopesTest {
    private val block = """
        EXECUTE BLOCK (P INTEGER = ?) RETURNS (R INTEGER)
        AS
        DECLARE VARIABLE ID TYPE OF COLUMN MARKERS.ID;
        declare function f(a integer) returns integer as begin return :a; end
        BEGIN
          FOR SELECT 1 FROM RDB${'$'}DATABASE WHERE 1 = :ID INTO :R DO SUSPEND;
        END
    """.trimIndent()

    @Test fun blockVariablesAndRoutinesAtCaret() {
        val def = ExecuteBlockParser.parse(block)!!
        assertEquals(listOf("P"), def.inputs.map { it.name })
        val at = block.indexOf(":ID") + 3
        val scope = LocalScopes.at(def.body, at)!!
        assertEquals(listOf("ID"), scope.rootVars.map { it.first })
        assertEquals(listOf("f"), scope.routines.map { it.first })
        assertEquals(null, scope.vars)
        val inside = LocalScopes.at(def.body, block.indexOf(":a") + 2)!!
        assertEquals(listOf("a"), inside.vars!!.map { it.first })
    }
}
