package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ParamEditorTest {
    private fun typed(editor: ParamEditor, text: String) {
        val field = editor.inputs().filterIsInstance<javax.swing.JTextField>().first()
        field.text = ""
        // Ввод по символам, как с клавиатуры: фильтр отбрасывает недопустимые.
        text.forEach { c -> field.document.insertString(field.document.length, c.toString(), null) }
    }

    @Test fun integerRejectsLetters() {
        I18n.init("ru")
        val e = ParamEditor(InputSpec(ValueKind.INTEGER, bits = 32))
        typed(e, "12ab3-")
        assertEquals("123", e.inputs().filterIsInstance<javax.swing.JTextField>().first().text)
        assertNull(e.validate())
        typed(e, "3000000000")
        assertNotNull(e.validate())
        typed(e, "-5")
        assertEquals("-5", e.sqlValue())
    }

    @Test fun decimalScaleAndComma() {
        I18n.init("ru")
        val e = ParamEditor(InputSpec(ValueKind.DECIMAL, bits = 64, precision = 10, scale = 2))
        typed(e, "12,345")
        assertNotNull(e.validate())
        typed(e, "12,3")
        assertNull(e.validate())
        assertEquals("12.3", e.sqlValue())
        typed(e, "123456789")
        assertNotNull(e.validate())
        val whole = ParamEditor(InputSpec(ValueKind.DECIMAL, bits = 32, precision = 9, scale = 0))
        typed(whole, "1.5")
        assertEquals("15", whole.inputs().filterIsInstance<javax.swing.JTextField>().first().text)
    }

    @Test fun dateAndTimestamp() {
        I18n.init("ru")
        val d = ParamEditor(InputSpec(ValueKind.DATE))
        assertNotNull(d.validate())
        d.setValue("2025-07-22")
        assertNull(d.validate())
        assertEquals("2025-07-22", d.sqlValue())
        val bad = ParamEditor(InputSpec(ValueKind.DATE))
        bad.setValue("31.02.2025")
        assertNotNull(bad.validate())
        val ts = ParamEditor(InputSpec(ValueKind.TIMESTAMP))
        ts.setValue("2025-07-22 13:05:09")
        assertNull(ts.validate())
        assertEquals("2025-07-22 13:05:09", ts.sqlValue())
        val dateOnly = ParamEditor(InputSpec(ValueKind.TIMESTAMP))
        dateOnly.setValue("2025-07-22")
        assertEquals("2025-07-22 00:00:00", dateOnly.sqlValue())
    }

    @Test fun textLimitAndBoolean() {
        I18n.init("ru")
        val t = ParamEditor(InputSpec(ValueKind.TEXT, maxLength = 3))
        typed(t, "abcdef")
        assertEquals("abc", t.sqlValue())
        val b = ParamEditor(InputSpec(ValueKind.BOOLEAN))
        b.setValue("false")
        assertEquals("false", b.sqlValue())
    }
}
