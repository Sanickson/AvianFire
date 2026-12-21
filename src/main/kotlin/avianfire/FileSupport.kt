package avianfire

import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextArea

/** Определение и выбор кодировки файлов скриптов. */
object FileEncoding {
    val choices = listOf("UTF-8", "windows-1251", "IBM866", "KOI8-R", "ISO-8859-1", "UTF-16LE", "UTF-16BE")

    class Detected(val charset: Charset, val bomLength: Int, /** true, если это предположение, а не уверенный вывод. */ val guess: Boolean)

    fun isValidUtf8(bytes: ByteArray): Boolean {
        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        return try { decoder.decode(ByteBuffer.wrap(bytes)); true } catch (_: java.nio.charset.CharacterCodingException) { false }
    }

    fun detect(bytes: ByteArray): Detected {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) return Detected(Charsets.UTF_8, 3, false)
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) return Detected(Charsets.UTF_16LE, 2, false)
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) return Detected(Charsets.UTF_16BE, 2, false)
        if (bytes.all { it >= 0 }) return Detected(Charsets.UTF_8, 0, false)
        if (isValidUtf8(bytes)) return Detected(Charsets.UTF_8, 0, false)
        return Detected(Charset.forName("windows-1251"), 0, true)
    }

    fun decode(bytes: ByteArray, charset: Charset, skip: Int = 0): String = String(bytes, skip, bytes.size - skip, charset)

    /** Символы, которых нет в кодировке (при сохранении они превратились бы в `?`). */
    fun unmappable(text: String, charset: Charset): List<String> {
        val encoder = charset.newEncoder()
        return text.codePoints().distinct().toArray().map { String(Character.toChars(it)) }.filter { !encoder.canEncode(it) }
    }

    /** BOM для записи: сохраняем его, если он был в исходном файле. */
    fun bomFor(charset: Charset, hadBom: Boolean): ByteArray = when {
        !hadBom -> ByteArray(0)
        charset == Charsets.UTF_8 -> byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        charset == Charsets.UTF_16LE -> byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        charset == Charsets.UTF_16BE -> byteArrayOf(0xFE.toByte(), 0xFF.toByte())
        else -> ByteArray(0)
    }

    fun looksBroken(text: String) = text.contains('\uFFFD')

    /**
     * Фрагмент для предпросмотра: если в начале файла один английский текст, разница между кодировками не видна,
     * поэтому показывается место с первыми не-ASCII символами (с несколькими строками перед ним).
     */
    fun previewText(bytes: ByteArray, charset: Charset, skip: Int): String {
        val text = decode(bytes.copyOf(minOf(bytes.size, 200_000)), charset, skip)
        val firstHigh = text.indexOfFirst { it.code > 127 }
        if (firstHigh < 0) return text.take(1500)
        var start = text.lastIndexOf('\n', firstHigh) + 1
        repeat(3) { if (start > 0) start = text.lastIndexOf('\n', start - 2) + 1 }
        val line = text.substring(0, start).count { it == '\n' } + 1
        val header = if (start > 0) "… (${t("file.previewFromLine", line)})\n" else ""
        return header + text.substring(start).take(1500)
    }

    /** Диалог выбора кодировки с предпросмотром. Возвращает выбор или null при отмене. */
    fun ask(owner: Component?, bytes: ByteArray, initial: Charset, skip: Int): Charset? {
        val combo = JComboBox((choices + initial.name()).distinct().toTypedArray()).apply { isEditable = true; selectedItem = initial.name() }
        val preview = JTextArea(14, 70).apply { isEditable = false; font = Font(Font.MONOSPACED, Font.PLAIN, 12) }
        fun refresh() {
            val cs = runCatching { Charset.forName((combo.selectedItem as String).trim()) }.getOrNull()
            preview.text = if (cs == null) t("file.badCharset") else previewText(bytes, cs, skip)
            preview.caretPosition = 0
        }
        combo.addActionListener { refresh() }
        refresh()
        val panel = JPanel(BorderLayout(0, 6)).apply {
            add(JPanel(BorderLayout(6, 0)).apply { add(JLabel(t("file.charset")), BorderLayout.WEST); add(combo, BorderLayout.CENTER) }, BorderLayout.NORTH)
            add(JScrollPane(preview), BorderLayout.CENTER)
            add(JLabel(t("file.preview")), BorderLayout.SOUTH)
            preferredSize = Dimension(640, 360)
        }
        if (!Forms.confirm(owner, t("file.chooseCharset"), panel)) return null
        return runCatching { Charset.forName((combo.selectedItem as String).trim()) }.getOrNull()
    }
}
