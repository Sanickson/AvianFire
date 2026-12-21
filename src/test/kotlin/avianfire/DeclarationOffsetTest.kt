package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DeclarationOffsetTest {
    private val text = "create procedure p (a_in integer, b_in varchar(10))\nreturns (r integer)\nas\ndeclare variable v integer;\nbegin\n  v = :a_in;\n  r = v;\nend"

    @Test
    fun findsParametersAndVariables() {
        assertEquals(text.indexOf("a_in"), declarationOffset(text, "a_in"))
        assertEquals(text.indexOf("r integer"), declarationOffset(text, "R"))
        assertEquals(text.indexOf("v integer"), declarationOffset(text, "v"))
        assertNull(declarationOffset(text, "zzz"))
    }
}

class LocalDeclarationTest {
    private val body = "declare variable v integer;\ndeclare function f(p integer) returns integer as\ndeclare variable v varchar(5);\nbegin return p; end\nbegin v = f(1); end"

    @Test
    fun innerScopeWinsInsideLocalRoutine() {
        val innerV = body.indexOf("v varchar")
        assertEquals(innerV, LocalScopes.declarationAt(body, body.indexOf("return p"), "v"))
        assertEquals(body.indexOf("p integer"), LocalScopes.declarationAt(body, body.indexOf("return p"), "P"))
        assertEquals(body.indexOf("v integer"), LocalScopes.declarationAt(body, body.indexOf("v = f"), "v"))
    }
}
