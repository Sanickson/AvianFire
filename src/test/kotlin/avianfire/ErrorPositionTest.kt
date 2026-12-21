package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ErrorPositionTest {
    private val text = "exception 4\nEXC_X\nAt procedure 'P1' line: 5, col: 3\nAt procedure 'P2' line: 7, col: 3\nAt trigger 'T_X' line: 2, col: 1"

    @Test
    fun findsPlaceByObjectName() {
        assertEquals(5 to 3, ObjectTextArea.Ref.position(text, "P1"))
        assertEquals(7 to 3, ObjectTextArea.Ref.position(text, "p2"))
        assertEquals(2 to 1, ObjectTextArea.Ref.position(text, "T_X"))
        assertNull(ObjectTextArea.Ref.position(text, "EXC_X"))
    }

    @Test
    fun subRoutineOpensItsParentAtItsOwnLine() {
        val sub = "exception 1\nEXC_X\nAt sub procedure 'SP1' line: 7, col: 5\nAt procedure 'P3' line: 15, col: 3\nAt block line: 5, col: 2"
        assertEquals(15 to 3, ObjectTextArea.Ref.position(sub, "P3"))
        assertNull(ObjectTextArea.Ref.position(sub, "SP1"))
        assertEquals(ObjectTextArea.Ref.Target(Kind.PROCEDURES, "P3", 7, 5), ObjectTextArea.Ref.subTarget(sub, "sp1"))
        assertEquals(listOf(Kind.PROCEDURES to "SP1"), ObjectTextArea.Ref.subRoutines(sub))
        val nested = "At sub function 'A' line: 6, col: 5; At sub procedure 'B' line: 9, col: 1; At procedure 'P4' line: 10, col: 3 [SQLState:HY000]"
        assertEquals(ObjectTextArea.Ref.Target(Kind.PROCEDURES, "P4", 6, 5), ObjectTextArea.Ref.subTarget(nested, "A"))
        assertEquals(ObjectTextArea.Ref.Target(Kind.PROCEDURES, "P4", 9, 1), ObjectTextArea.Ref.subTarget(nested, "B"))
    }
}
