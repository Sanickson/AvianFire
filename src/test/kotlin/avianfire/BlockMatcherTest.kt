package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class BlockMatcherTest {
    private val sql = """
        begin
          if (a = 1) then begin
            x = case when 1 = 1 then 'end' else 2 end; -- end begin
            :end = 1;
          end
        end
    """.trimIndent()

    @Test
    fun matchesNestedBlocksIgnoringStringsCommentsAndNames() {
        val outerBegin = sql.indexOf("begin")
        val outerEnd = sql.lastIndexOf("end")
        assertEquals(outerEnd, BlockMatcher.find(sql, outerBegin + 2)!!.partner!!.first)
        assertEquals(outerBegin, BlockMatcher.find(sql, outerEnd + 3)!!.partner!!.first)
        val innerBegin = sql.indexOf("begin", outerBegin + 1)
        val innerEnd = sql.lastIndexOf("end", outerEnd - 1)
        assertEquals(innerEnd, BlockMatcher.find(sql, innerBegin)!!.partner!!.first)
        val case = sql.indexOf("case")
        val caseEnd = sql.indexOf("end;")
        assertEquals(caseEnd, BlockMatcher.find(sql, case)!!.partner!!.first)
        assertEquals(case, BlockMatcher.find(sql, caseEnd)!!.partner!!.first)
    }

    @Test
    fun matchesNestedBrackets() {
        val t = "x = f(a, (b + c) * d) + ')'"
        val open = t.indexOf('(')
        val close = t.lastIndexOf(')', t.length - 4)
        // курсор после закрывающей и перед открывающей скобкой
        assertEquals(open, BlockMatcher.find(t, close + 1)!!.partner!!.first)
        assertEquals(close, BlockMatcher.find(t, open)!!.partner!!.first)
        val inner = t.indexOf("(b")
        assertEquals(t.indexOf("c)") + 1, BlockMatcher.find(t, inner)!!.partner!!.first)
        assertEquals(BlockMatcher.Kind.BRACKET, BlockMatcher.find(t, inner)!!.kind)
    }

    @Test
    fun caretAfterCarriageReturnCountsAsEndOfWord() {
        val t = "do\r\nbegin\r\n  x = f(1)\r\nend\r\n"
        val begin = t.indexOf("begin")
        // конец строки в Swing: после `\r`, перед `\n`
        assertEquals(t.indexOf("end"), BlockMatcher.find(t, begin + 5 + 1)!!.partner!!.first)
        assertEquals(begin, BlockMatcher.find(t, t.indexOf("end") + 3 + 1)!!.partner!!.first)
        val paren = t.indexOf(")")
        assertEquals(t.indexOf("("), BlockMatcher.find(t, paren + 1 + 1)!!.partner!!.first)
    }

    @Test
    fun unpairedElementsAreFoundWithoutPartner() {
        assertNull(BlockMatcher.find("begin select 1", 2)!!.partner)
        assertNull(BlockMatcher.find("select 1 end", 11)!!.partner)
        assertNull(BlockMatcher.find("f(a, b", 1)!!.partner)
        assertNull(BlockMatcher.find("f(a))", 5)!!.partner)
        assertNotNull(BlockMatcher.find("f(a)", 1)!!.partner)
        assertNull(BlockMatcher.find("select a from t", 3))
    }

    @Test
    fun matchesLoopsAndHandlersWithTheirDo() {
        val t = "for select a, (select 1 from d) from t where x in (1, 2)\ninto :a\ndo\nbegin\n  while (a < 3) do a = a + 1;\n  when any do exit;\nend"
        val f = t.indexOf("for")
        val doAfterFor = t.indexOf("do\nbegin")
        assertEquals(doAfterFor, BlockMatcher.find(t, f + 1)!!.partner!!.first)
        assertEquals(f, BlockMatcher.find(t, doAfterFor + 1)!!.partner!!.first)
        val w = t.indexOf("while")
        assertEquals(t.indexOf("do a"), BlockMatcher.find(t, w)!!.partner!!.first)
        val wh = t.indexOf("when")
        assertEquals(t.indexOf("do exit"), BlockMatcher.find(t, wh)!!.partner!!.first)
    }

    @Test
    fun forUpdateAndCaseWhenAreNotLoops() {
        assertNull(BlockMatcher.find("select a from t for update", 22))
        assertNull(BlockMatcher.find("x = case when a = 1 then 2 end", 9))
    }
}
