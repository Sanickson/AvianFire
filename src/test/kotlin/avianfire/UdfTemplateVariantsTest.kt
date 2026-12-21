package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class UdfTemplateVariantsTest {
    private val template = UdfTemplate.encode(listOf(
        UdfTemplate.Variant(mapOf(1 to UdfTemplate.ArgKind.STRING_FILLED), "position(:p1, :p2)"),
        UdfTemplate.Variant(mapOf(1 to UdfTemplate.ArgKind.NUMBER, 2 to UdfTemplate.ArgKind.NULL), "0"),
        UdfTemplate.Variant(emptyMap(), "iif(:p1 = '', 0, position(:p1, :p2))"),
    ))

    private fun call(vararg a: String) = UdfTemplate.substitute(template, a.map { CallArg(it) })

    @Test
    fun plainTemplateStaysOneExpression() {
        assertEquals("rfunc_x(:p1, :p3)", UdfTemplate.encode(UdfTemplate.parse("rfunc_x(:p1, :p3)")))
        assertEquals(1, UdfTemplate.parse("rfunc_x(:p1)").size)
    }

    @Test
    fun roundTrip() {
        val v = UdfTemplate.parse(template)
        assertEquals(3, v.size)
        assertEquals(template, UdfTemplate.encode(v))
        assertEquals(UdfTemplate.ArgKind.NULL, v[1].conditions[2])
    }

    @Test
    fun firstMatchingVariantWinsAndLastIsOtherwise() {
        assertEquals("position('abc', X)", call("'abc'", "X"))
        assertEquals("0", call("5", "null"))
        assertEquals("iif(A = '', 0, position(A, X))", call("A", "X"))
        assertEquals("iif('' = '', 0, position('', X))", call("''", "X")) // пустая строка не «непустая»
    }

    @Test
    fun validation() {
        UdfTemplate.validate(template, 2)
        assertFailsWith<IllegalArgumentException> { UdfTemplate.validate(template, 1) } // :p2
        assertFailsWith<IllegalArgumentException> { UdfTemplate.validate("?p1=number\nabs(:p1)", 1) } // нет «в остальных случаях»
        assertTrue(UdfTemplate.summary(template).endsWith("(+2)"))
    }
}

class UdfTemplateEditorTest {
    @Test
    fun editorKeepsTemplateText() {
        val font = java.awt.Font("Monospaced", java.awt.Font.PLAIN, 12)
        val tpl = "?p1=stringFilled\nposition(:p1, :p2)\n?\niif(:p1 = '', 0, position(:p1, :p2))"
        val editor = UdfTemplateEditor(2, font, tpl)
        assertEquals(tpl, editor.text)
        editor.text = "abs(:p1)" // одно выражение остаётся одним
        assertEquals("abs(:p1)", editor.text)
    }
}
