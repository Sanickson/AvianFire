package avianfire

import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ErrorPartsTest {
    @Test
    fun splitsJoinedJaybirdMessage() {
        val joined = "exception 317; EXC_WRONG_BARCODE; Не найден товар по GTIN=0460; At procedure 'A' line: 38, col: 13\nAt procedure 'B' line: 240, col: 17 [SQLState:HY000, ISC error code:335544517]"
        val (parts, full) = errorParts(SQLException(joined))
        assertEquals("exception 317\nEXC_WRONG_BARCODE\nНе найден товар по GTIN=0460\nAt procedure 'A' line: 38, col: 13\nAt procedure 'B' line: 240, col: 17", parts)
        assertEquals(joined, full)
    }

    @Test
    fun otherMessagesStayOneView() {
        val (parts, full) = errorParts(SQLException("validation error for column X"))
        assertEquals("validation error for column X", parts)
        assertNull(full)
    }
}
