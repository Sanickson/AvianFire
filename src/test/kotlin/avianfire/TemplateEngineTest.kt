package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TemplateEngineTest {
    private fun ctx(clipboard: String = "", fields: List<String> = emptyList()) =
        TemplateContext(clipboard, "Ivan", "01.02.2026", "10:20:30") { fields }

    private fun expand(text: String, c: TemplateContext = ctx(), mode: CaseMode = CaseMode.AS_IS) =
        TemplateEngine.expand(Template("t", text, true, mode), c)

    @Test
    fun cursorMarker() {
        val e = expand("if (|) then")
        assertEquals("if () then", e.text)
        assertEquals(4, e.cursor)
    }

    @Test
    fun cursorAtEndWithoutMarker() {
        assertEquals(3, expand("abc").cursor)
    }

    @Test
    fun insertTemplateFromIbExpertScreenshot() {
        val e = expand("insert into # (~{ #,}^)\nvalues (~{ ,}^)", ctx("T", listOf("A", "B", "C")))
        assertEquals("insert into T ( A, B, C)\nvalues ( , , )", e.text)
    }

    @Test
    fun emptyLoopDoesNotEatPrecedingLetter() {
        val sel = "select~{ #,}^\nfrom #\nwhere |"
        val e = expand(sel, ctx(clipboard = "2026-10-13 12:34:56.0"))
        assertEquals("select\nfrom 2026-10-13 12:34:56.0\nwhere ", e.text)
        assertTrue(e.needsTable)
        assertEquals("select a, b\nfrom T\nwhere ", expand(sel, ctx(clipboard = "T", fields = listOf("a", "b"))).text)
    }

    @Test
    fun loopWithoutTableSetsFlag() {
        val e = expand("x ~{ #,}^ y")
        assertTrue(e.needsTable)
    }

    @Test
    fun authorDateTime() {
        assertEquals("/* Ivan 01.02.2026 10:20:30 */", expand("/* #author #date #TIME */").text)
    }

    @Test
    fun escapes() {
        assertEquals("a || b # ^", expand("a \\|\\| b \\# \\^").text)
    }

    @Test
    fun caseModesAffectOnlyLiteralText() {
        val c = ctx("MyTable")
        assertEquals("SELECT * FROM MyTable", expand("select * from #", c, CaseMode.UPPER).text)
        assertEquals("select * from MyTable", expand("SELECT * FROM #", c, CaseMode.LOWER).text)
        assertEquals("Select * From MyTable", expand("select * from #", c, CaseMode.NAME_CASE).text)
        assertEquals("Select * from MyTable", expand("select * from #", c, CaseMode.FIRST_UPPER).text)
    }

    @Test
    fun indentShiftsCursor() {
        val e = TemplateEngine.indent(expand("a\n  |\nb"), "    ")
        assertEquals("a\n      \n    b", e.text)
        assertEquals(2 + 4 + 2, e.cursor)
    }
}
