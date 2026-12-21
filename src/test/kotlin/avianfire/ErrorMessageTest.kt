package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals

class ErrorMessageTest {
    @Test fun noRepeatedParts() {
        val e = java.sql.SQLException("exception 326; EXC_X; Не задано!; At procedure 'P' line: 65, col: 51 [SQLState:HY000, ISC error code:335544517]")
        e.setNextException(java.sql.SQLException("exception 326"))
        e.nextException.setNextException(java.sql.SQLException("EXC_X"))
        e.nextException.nextException.setNextException(java.sql.SQLException("Не задано!"))
        e.nextException.nextException.nextException.setNextException(java.sql.SQLException("At procedure 'P' line: 65, col: 51"))
        assertEquals("exception 326\nEXC_X\nНе задано!\nAt procedure 'P' line: 65, col: 51\n[SQLState:HY000, ISC error code:335544517]", errorMessage(e))
    }

    @Test fun plainAndWrapped() {
        assertEquals("boom", errorMessage(RuntimeException("boom")))
        assertEquals("outer\ninner", errorMessage(RuntimeException("outer", RuntimeException("inner"))))
    }
}
