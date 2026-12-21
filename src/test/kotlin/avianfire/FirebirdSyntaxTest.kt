package avianfire

import org.fife.ui.rsyntaxtextarea.Token
import javax.swing.text.Segment
import kotlin.test.Test
import kotlin.test.assertEquals

class FirebirdSyntaxTest {
    private fun tokens(line: String, initial: Int = Token.NULL): List<Pair<String, Int>> {
        val seg = Segment(line.toCharArray(), 0, line.length)
        var t: Token? = FirebirdTokenMaker().getTokenList(seg, initial, 0)
        val out = ArrayList<Pair<String, Int>>()
        while (t != null && t.isPaintable) { out += t.lexeme to t.type; t = t.nextToken }
        return out.filter { it.second != Token.WHITESPACE }
    }

    private fun types(line: String) = tokens(line).associate { it.first.lowercase() to it.second }

    @Test
    fun psqlKeywordsAreHighlighted() {
        val t = types("declare variable x integer; begin for select 1 from t into :x do suspend; end")
        for (w in listOf("declare", "variable", "begin", "for", "select", "from", "into", "do", "suspend", "end")) assertEquals(Token.RESERVED_WORD, t[w], w)
        assertEquals(Token.DATA_TYPE, t["integer"])
        assertEquals(Token.VARIABLE, t[":x"])
    }

    @Test
    fun procedureAndTriggerWords() {
        val t = types("create or alter procedure p returns (r integer) as trigger exception when any do exit")
        for (w in listOf("create", "alter", "procedure", "returns", "as", "trigger", "exception", "when", "any", "do", "exit")) assertEquals(Token.RESERVED_WORD, t[w], w)
    }

    @Test
    fun caseInsensitiveAndFunctions() {
        assertEquals(Token.RESERVED_WORD, types("BEGIN")["begin"])
        assertEquals(Token.FUNCTION, types("coalesce(a, 1)")["coalesce"])
        assertEquals(Token.IDENTIFIER, types("my_table")["my_table"])
    }

    @Test
    fun leftAndRightAreKeywordsInJoinsAndFunctionsBeforeParenthesis() {
        val join = types("select * from a left join b on 1 = 1 right join c on 1 = 1")
        assertEquals(Token.RESERVED_WORD, join["left"])
        assertEquals(Token.RESERVED_WORD, join["right"])
        assertEquals(join["join"], join["left"])
        val call = types("select left(s, 2), right (s, 1) from t")
        assertEquals(Token.FUNCTION, call["left"])
        assertEquals(Token.FUNCTION, call["right"])
    }

    @Test
    fun commentsStringsAndNumbers() {
        assertEquals(Token.COMMENT_EOL, tokens("-- note").first().second)
        assertEquals(Token.COMMENT_MULTILINE, tokens("/* x */").first().second)
        assertEquals(Token.COMMENT_MULTILINE, tokens("/* open").first().second)
        assertEquals(Token.LITERAL_STRING_DOUBLE_QUOTE, tokens("'it''s'").first().second)
        assertEquals(1, tokens("'it''s'").size)
        assertEquals(Token.LITERAL_NUMBER_DECIMAL_INT, tokens("42").first().second)
        assertEquals(Token.LITERAL_NUMBER_FLOAT, tokens("4.2").first().second)
    }

    @Test
    fun multilineContinuation() {
        val inComment = tokens("still comment */ select", Token.COMMENT_MULTILINE)
        assertEquals(Token.COMMENT_MULTILINE, inComment.first().second)
        assertEquals(Token.RESERVED_WORD, inComment.last().second)
        val inString = tokens("rest of string' from", Token.LITERAL_STRING_DOUBLE_QUOTE)
        assertEquals(Token.LITERAL_STRING_DOUBLE_QUOTE, inString.first().second)
    }
}

class SyntaxColorsTest {
    @Test
    fun encodeDecode() {
        val spec = SyntaxStyleSpec(java.awt.Color(0x12, 0xAB, 0xEF), bold = true, italic = true)
        assertEquals("12ABEF,b,i", spec.encode())
        assertEquals(spec, SyntaxStyleSpec.decode("12ABEF,b,i"))
        assertEquals(SyntaxStyleSpec(java.awt.Color(0, 0, 0)), SyntaxStyleSpec.decode("000000"))
        assertEquals(null, SyntaxStyleSpec.decode("zz"))
    }

    @Test
    fun underlineAndDisabledAreStored() {
        val spec = SyntaxStyleSpec(java.awt.Color(1, 2, 3), underline = true, enabled = false)
        assertEquals("010203,u,off", spec.encode())
        assertEquals(spec, SyntaxStyleSpec.decode("010203,u,off"))
        assertEquals(true, SyntaxStyleSpec.decode("010203")!!.enabled)
        assertEquals(true, SyntaxColors.default(SyntaxCategory.OBJECT).underline)
    }

    @Test
    fun overrideWinsOverDefault() {
        val custom = SyntaxStyleSpec(java.awt.Color(0x80, 0x80, 0x80))
        assertEquals(custom, SyntaxColors.spec(SyntaxCategory.VARIABLE, mapOf("VARIABLE" to custom.encode())))
        assertEquals(SyntaxColors.default(SyntaxCategory.VARIABLE), SyntaxColors.spec(SyntaxCategory.VARIABLE, emptyMap()))
    }
}
