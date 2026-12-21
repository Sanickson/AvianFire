package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals

class DdlTest {
    private fun trigger(type: Int) = TriggerInfo("T", "R", type, 0, false, "", null)

    @Test
    fun triggerTypeDecoding() {
        assertEquals("BEFORE INSERT", trigger(1).typeText)
        assertEquals("AFTER INSERT", trigger(2).typeText)
        assertEquals("BEFORE UPDATE", trigger(3).typeText)
        assertEquals("AFTER DELETE", trigger(6).typeText)
        assertEquals("BEFORE INSERT OR UPDATE", trigger(17).typeText)
        assertEquals("AFTER INSERT OR DELETE", trigger(26).typeText)
        assertEquals("BEFORE INSERT OR UPDATE OR DELETE", trigger(113).typeText)
        assertEquals("ON CONNECT", trigger(8192).typeText)
        assertEquals("ON TRANSACTION ROLLBACK", trigger(8196).typeText)
    }

    @Test
    fun triggerTypeEncodingRoundTrip() {
        for (code in listOf(1, 2, 3, 4, 5, 6, 17, 18, 25, 26, 27, 28, 113, 114)) {
            val t = trigger(code)
            assertEquals(code, TriggerInfo.code(t.after, t.events), "code $code")
        }
    }

    @Test
    fun identifierQuoting() {
        assertEquals("COUNTRY", quoteIdentifier("COUNTRY"))
        assertEquals("\"orders\"", quoteIdentifier("orders"))
        assertEquals("\"PROCEDURE\"", quoteIdentifier("PROCEDURE"))
        assertEquals("\"MY COL\"", quoteIdentifier("MY COL"))
        assertEquals("T\$1", quoteIdentifier("T\$1"))
    }

    @Test
    fun wrapTermAddsTerminator() {
        assertEquals("SET TERM ^ ;\nCREATE X^\nSET TERM ; ^\n\n", Ddl.wrapTerm("CREATE X\n"))
        // подряд идущие блоки разделены пустой строкой между закрывающим и открывающим SET TERM
        assertEquals("SET TERM ; ^\n\nSET TERM ^ ;", (Ddl.wrapTerm("A") + Ddl.wrapTerm("B")).substringAfter("A^\n").substringBefore("\nB^").trimEnd())
    }
}
