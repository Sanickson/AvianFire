package avianfire

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

class ScriptOutlineScaleTest {
    @Test
    fun lineIndexMatchesCounting() {
        val text = "a\nbb\n\nccc\nd"
        val idx = LineIndex(text)
        for (o in 0..text.length) assertEquals(text.substring(0, o).count { it == '\n' } + 1, idx.lineOf(o), "offset $o")
        assertEquals(1, LineIndex("").lineOf(0))
    }

    /** Много операторов с одинаковой подписью и много EXECUTE BLOCK: раньше номер строки считался от начала текста для каждого (квадратично). */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    fun manyStatementsStayLinear() {
        val sb = StringBuilder()
        repeat(150_000) { sb.append("INSERT INTO T (A, B, C, D, E, F, G, H, I, J, K, L) VALUES (").append(it).append(", 'x');\n") }
        repeat(20_000) { sb.append("execute block as begin end;\n") }
        val text = sb.toString()
        val statements = ScriptParser.parse(text)
        val cats = ScriptOutline.build(statements, text)
        val idx = LineIndex(text)
        var n = 0
        for (c in cats) c.otherGroups.forEach { g -> g.statements.forEach { s -> idx.lineOf(s.offset); n++ } }
        assertEquals(170_000, n)
        assertTrue(cats.isNotEmpty())
    }
}
