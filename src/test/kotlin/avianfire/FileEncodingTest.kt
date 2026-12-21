package avianfire

import java.nio.charset.Charset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FileEncodingTest {
    private val cp1251 = Charset.forName("windows-1251")

    @Test
    fun asciiAndUtf8() {
        assertEquals(Charsets.UTF_8, FileEncoding.detect("select 1".toByteArray()).charset)
        val d = FileEncoding.detect("select 'Привет'".toByteArray(Charsets.UTF_8))
        assertEquals(Charsets.UTF_8, d.charset)
        assertFalse(d.guess)
    }

    @Test
    fun windows1251IsAGuess() {
        val d = FileEncoding.detect("select 'Привет'".toByteArray(cp1251))
        assertEquals(cp1251, d.charset)
        assertTrue(d.guess)
    }

    @Test
    fun bomIsSkipped() {
        val bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "ok".toByteArray()
        val d = FileEncoding.detect(bytes)
        assertEquals(3, d.bomLength)
        assertEquals("ok", FileEncoding.decode(bytes, d.charset, d.bomLength))
    }

    @Test
    fun unmappableCharacters() {
        assertEquals(emptyList<String>(), FileEncoding.unmappable("Привет", cp1251))
        assertEquals(listOf("ж", "ё"), FileEncoding.unmappable("ёж", Charsets.ISO_8859_1).sorted())
        assertEquals(emptyList<String>(), FileEncoding.unmappable("a😀", Charsets.UTF_8))
    }
}

class FileEncodingPreviewTest {
    @Test
    fun previewJumpsToFirstNonAscii() {
        I18n.init("ru")
        val cp1251 = Charset.forName("windows-1251")
        val text = (1..50).joinToString("\n") { "line $it" } + "\n-- Привет\nselect 1"
        val preview = FileEncoding.previewText(text.toByteArray(cp1251), cp1251, 0)
        assertTrue(preview.contains("Привет"))
        assertTrue(preview.startsWith("…"))
        val wrong = FileEncoding.previewText(text.toByteArray(cp1251), Charsets.UTF_8, 0)
        assertTrue(wrong.contains('�'))
        assertEquals("select 1", FileEncoding.previewText("select 1".toByteArray(), Charsets.UTF_8, 0))
    }
}
