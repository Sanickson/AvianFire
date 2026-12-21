package avianfire

import java.awt.GraphicsEnvironment
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import javax.swing.JTextField
import kotlin.test.Test
import kotlin.test.assertEquals

/** Вставка из буфера обмена (Cmd+V) в поля ввода параметров: лишние пробелы и переводы строк не должны отбрасывать вставку. */
class ParamPasteTest {
    /** Тексты полей [ParamEditor] после вставки [clip] в первое поле; null без экрана (буфер обмена недоступен). */
    private fun paste(spec: InputSpec, clip: String): List<String>? {
        if (GraphicsEnvironment.isHeadless()) return null
        val editor = ParamEditor(spec)
        val fields = editor.inputs().filterIsInstance<JTextField>()
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(clip), null)
        fields.first().paste()
        return fields.map { it.text }
    }

    private fun check(expected: String, spec: InputSpec, clip: String) {
        val got = paste(spec, clip) ?: return
        assertEquals(expected, got.first(), "paste of '${clip.replace("\n", "\\n")}'")
    }

    @Test
    fun numbersIgnoreWhitespaceAroundAndInside() {
        val int = InputSpec(ValueKind.INTEGER, 32)
        check("123", int, "123")
        check("123", int, "123 ")
        check("123", int, "123\n")
        check("1234", int, "1 234")
        check("-5", int, " -5\r\n")
        check("12,5", InputSpec(ValueKind.DECIMAL, 64, 18, 2), "12,5\n")
    }

    @Test
    fun textDropsTrailingNewlineAndIsCutToTheLength() {
        check("abc", InputSpec(ValueKind.TEXT, maxLength = 20), "abc\n")
        check("a b", InputSpec(ValueKind.TEXT, maxLength = 20), "a\nb\n")
        check("abc", InputSpec(ValueKind.TEXT, maxLength = 3), "abcdef")
        check("01234567891234", InputSpec(ValueKind.TEXT, maxLength = 14), "01234567891234\n")
    }

    @Test
    fun datesAndTimesAcceptIsoAndUiFormats() {
        check("13.10.2026", InputSpec(ValueKind.DATE), "13.10.2026\n")
        check("13.10.2026", InputSpec(ValueKind.DATE), "2026-10-13")
        check("13.10.2026", InputSpec(ValueKind.DATE), "2026-10-13 00:00:00.0")
        check("12:34:56", InputSpec(ValueKind.TIME), "12:34:56 ")
        val both = paste(InputSpec(ValueKind.TIMESTAMP), "2026-10-13 12:34:56.0") ?: return
        assertEquals(listOf("13.10.2026", "12:34:56"), both)
    }
}
