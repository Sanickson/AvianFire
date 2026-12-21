package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ErrorFirstPlaceTest {
    @Test fun firstPlaceIsInnermostEntry() {
        val text = "exception 4\nEXC_IFACETBL\nтекст\nAt procedure 'NEW_PROCEDURE' line: 17, col: 2"
        assertEquals(Kind.PROCEDURES to "NEW_PROCEDURE", ObjectTextArea.Ref.firstPlace(text))
        val sub = "At sub function 'F' line: 3, col: 1\nAt procedure 'P' line: 9, col: 1"
        assertEquals(Kind.INTERNAL_FUNCTIONS to "F", ObjectTextArea.Ref.firstPlace(sub))
        assertNull(ObjectTextArea.Ref.firstPlace("plain error"))
    }
}
