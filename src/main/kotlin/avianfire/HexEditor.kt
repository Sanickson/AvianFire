package avianfire

import java.awt.Color
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.UIManager

/**
 * Двоичный редактор: смещение, 16 байт в шестнадцатеричном виде и те же байты символами. Курсор стоит в одной из двух областей
 * (Tab переключает): в HEX набираются цифры, в текстовой области символы ASCII. Режим по умолчанию «перезапись», Insert включает
 * «вставку»; Delete и Backspace удаляют байт или выделение, Cmd+C и Cmd+V копируют и вставляют HEX-текст.
 */
class HexEditor(initial: ByteArray = ByteArray(0)) : JComponent(), Scrollable {
    private var data = initial.copyOf()
    private var length = data.size

    /** Позиция курсора: номер байта (от 0 до [length], в конце можно дописывать) и полубайт (0 старший, 1 младший). */
    private var pos = 0
    private var nibble = 0
    private var anchor = -1
    private var inText = false
    var insertMode = false
        private set

    /** Вызывается при любой смене содержимого, курсора или режима. */
    var onChange: () -> Unit = {}

    private val metrics get() = getFontMetrics(font)
    private val charW get() = metrics.charWidth('0')
    private val lineH get() = metrics.height + 3

    private val offsetChars = 8
    private val hexLeft get() = (offsetChars + 2) * charW
    private fun hexX(col: Int) = hexLeft + col * 3 * charW + if (col >= 8) charW else 0
    private val textLeft get() = hexX(BYTES_PER_ROW - 1) + 3 * charW + 2 * charW
    private fun textX(col: Int) = textLeft + col * charW

    val size: Int get() = length
    val position: Int get() = pos

    fun bytes(): ByteArray = data.copyOf(length)

    fun setBytes(bytes: ByteArray) {
        data = bytes.copyOf()
        length = data.size
        pos = 0; nibble = 0; anchor = -1
        revalidate(); repaint(); changed()
    }

    init {
        font = EditorFont.create()
        isFocusable = true
        isOpaque = true
        focusTraversalKeysEnabled = false
        background = UIManager.getColor("TextArea.background") ?: Color.WHITE
        addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) = onKey(e)
            override fun keyTyped(e: KeyEvent) = onTyped(e)
        })
        val mouse = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                requestFocusInWindow()
                if (!locate(e)) return
                if (!e.isShiftDown) anchor = pos
                else if (anchor < 0) anchor = pos
                repaint(); changed()
            }
            override fun mouseDragged(e: MouseEvent) {
                val a = anchor.takeIf { it >= 0 } ?: pos
                if (locate(e)) { anchor = a; scrollToCaret(); repaint(); changed() }
            }
        }
        addMouseListener(mouse)
        addMouseMotionListener(mouse)
    }

    /** Ставит курсор по точке мыши (байт и область); false, если точка вне байтов. */
    private fun locate(e: MouseEvent): Boolean {
        val row = (e.y / lineH).coerceAtLeast(0)
        val x = e.x
        val col: Int
        if (x >= textLeft - charW) {
            col = ((x - textLeft) / charW).coerceIn(0, BYTES_PER_ROW - 1)
            inText = true; nibble = 0
        } else {
            col = (0 until BYTES_PER_ROW).lastOrNull { x >= hexX(it) }?.coerceAtLeast(0) ?: 0
            inText = false
            nibble = if (x >= hexX(col) + charW) 1 else 0
        }
        val p = row * BYTES_PER_ROW + col
        pos = p.coerceAtMost(length)
        if (pos == length) nibble = 0
        return true
    }

    private fun changed() = onChange()

    private fun selection(): IntRange? {
        if (anchor < 0 || anchor == pos) return null
        return minOf(anchor, pos) until maxOf(anchor, pos).coerceAtMost(length)
    }

    private fun move(newPos: Int, extend: Boolean) {
        if (extend) { if (anchor < 0) anchor = pos } else anchor = -1
        pos = newPos.coerceIn(0, length)
        nibble = 0
        scrollToCaret(); repaint(); changed()
    }

    private fun onKey(e: KeyEvent) {
        val menu = Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx
        val shortcut = e.modifiersEx and menu != 0
        if (shortcut) {
            when (e.keyCode) {
                KeyEvent.VK_A -> { anchor = 0; pos = length; repaint(); changed(); e.consume() }
                KeyEvent.VK_C -> { copy(); e.consume() }
                KeyEvent.VK_X -> { copy(); deleteSelection(); e.consume() }
                KeyEvent.VK_V -> { paste(); e.consume() }
            }
            return
        }
        val extend = e.isShiftDown
        val page = (visibleRect.height / lineH).coerceAtLeast(1) * BYTES_PER_ROW
        when (e.keyCode) {
            KeyEvent.VK_LEFT -> move(pos - 1, extend)
            KeyEvent.VK_RIGHT -> move(pos + 1, extend)
            KeyEvent.VK_UP -> move(pos - BYTES_PER_ROW, extend)
            KeyEvent.VK_DOWN -> move(pos + BYTES_PER_ROW, extend)
            KeyEvent.VK_HOME -> move(pos - pos % BYTES_PER_ROW, extend)
            KeyEvent.VK_END -> move(pos - pos % BYTES_PER_ROW + BYTES_PER_ROW - 1, extend)
            KeyEvent.VK_PAGE_UP -> move(pos - page, extend)
            KeyEvent.VK_PAGE_DOWN -> move(pos + page, extend)
            KeyEvent.VK_TAB -> { inText = !inText; nibble = 0; repaint(); changed() }
            KeyEvent.VK_INSERT -> { insertMode = !insertMode; repaint(); changed() }
            KeyEvent.VK_DELETE -> if (selection() != null) deleteSelection() else if (pos < length) { remove(pos, pos + 1); afterEdit() }
            KeyEvent.VK_BACK_SPACE -> if (selection() != null) deleteSelection() else if (pos > 0) { pos--; nibble = 0; remove(pos, pos + 1); afterEdit() }
            else -> return
        }
        e.consume()
    }

    private fun onTyped(e: KeyEvent) {
        if (e.isControlDown || e.isMetaDown || e.isAltDown) return
        val ch = e.keyChar
        if (inText) {
            if (ch.code !in 32..126) return
            anchor = -1
            putByte(pos, ch.code, whole = true)
            pos++
        } else {
            val digit = Character.digit(ch, 16)
            if (digit < 0) return
            anchor = -1
            enterNibble(digit)
        }
        afterEdit()
        e.consume()
    }

    /** Вводит шестнадцатеричную цифру в текущую позицию. */
    private fun enterNibble(digit: Int) {
        if (nibble == 0) {
            if (insertMode || pos >= length) insert(pos, byteArrayOf((digit shl 4).toByte()))
            else data[pos] = ((data[pos].toInt() and 0x0F) or (digit shl 4)).toByte()
            nibble = 1
        } else {
            data[pos] = ((data[pos].toInt() and 0xF0) or digit).toByte()
            pos++; nibble = 0
        }
    }

    /** Записывает байт: в режиме вставки или в конце добавляет, иначе заменяет. */
    private fun putByte(at: Int, value: Int, whole: Boolean) {
        if (insertMode || at >= length) insert(at, byteArrayOf(value.toByte())) else data[at] = value.toByte()
        if (whole) nibble = 0
    }

    private fun insert(at: Int, bytes: ByteArray) {
        ensure(length + bytes.size)
        System.arraycopy(data, at, data, at + bytes.size, length - at)
        System.arraycopy(bytes, 0, data, at, bytes.size)
        length += bytes.size
    }

    private fun remove(from: Int, to: Int) {
        System.arraycopy(data, to, data, from, length - to)
        length -= to - from
    }

    private fun ensure(capacity: Int) {
        if (capacity > data.size) data = data.copyOf(maxOf(capacity, data.size * 2, 64))
    }

    private fun deleteSelection() {
        val sel = selection() ?: return
        remove(sel.first, sel.last + 1)
        pos = sel.first; nibble = 0; anchor = -1
        afterEdit()
    }

    private fun afterEdit() {
        revalidate(); scrollToCaret(); repaint(); changed()
    }

    private fun copy() {
        val sel = selection() ?: if (pos < length) pos..pos else return
        val text = sel.joinToString(" ") { "%02X".format(data[it]) }
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
    }

    private fun paste() {
        val text = runCatching {
            Toolkit.getDefaultToolkit().systemClipboard.getData(DataFlavor.stringFlavor) as String
        }.getOrNull() ?: return
        val digits = text.filter { !it.isWhitespace() }.removePrefix("0x").removePrefix("0X")
        if (digits.isEmpty() || digits.length % 2 != 0 || digits.any { Character.digit(it, 16) < 0 }) {
            Toolkit.getDefaultToolkit().beep()
            return
        }
        val bytes = ByteArray(digits.length / 2) { ((Character.digit(digits[it * 2], 16) shl 4) or Character.digit(digits[it * 2 + 1], 16)).toByte() }
        selection()?.let { remove(it.first, it.last + 1); pos = it.first }
        anchor = -1; nibble = 0
        if (insertMode || pos >= length) insert(pos, bytes)
        else {
            val over = minOf(bytes.size, length - pos)
            System.arraycopy(bytes, 0, data, pos, over)
            if (over < bytes.size) insert(length, bytes.copyOfRange(over, bytes.size))
        }
        pos += bytes.size
        afterEdit()
    }

    private fun scrollToCaret() {
        val row = pos / BYTES_PER_ROW
        scrollRectToVisible(Rectangle(0, row * lineH, 10, lineH))
    }

    private fun rows() = length / BYTES_PER_ROW + 1

    override fun getPreferredSize() = Dimension(textX(BYTES_PER_ROW) + charW * 2, rows() * lineH + 4)

    override fun paintComponent(g0: Graphics) {
        val g = g0 as Graphics2D
        g.color = background
        g.fillRect(0, 0, width, height)
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.font = font
        val fm = g.fontMetrics
        val clip = g.clipBounds
        val first = (clip.y / lineH).coerceAtLeast(0)
        val last = ((clip.y + clip.height) / lineH).coerceAtMost(rows() - 1)
        val fg = UIManager.getColor("TextArea.foreground") ?: Color.BLACK
        val dim = Color.GRAY
        val selBg = UIManager.getColor("TextArea.selectionBackground") ?: Color(0xB5D5FF)
        val sel = selection()
        val caretColor = UIManager.getColor("TextArea.caretForeground") ?: fg
        for (row in first..last) {
            val y = row * lineH
            val base = y + fm.ascent + 1
            g.color = dim
            g.drawString("%08X".format(row * BYTES_PER_ROW), 0, base)
            for (col in 0 until BYTES_PER_ROW) {
                val index = row * BYTES_PER_ROW + col
                val inSel = sel != null && index in sel
                if (index < length) {
                    val v = data[index].toInt() and 0xFF
                    if (inSel) {
                        g.color = selBg
                        g.fillRect(hexX(col) - charW / 2, y, 3 * charW, lineH)
                        g.fillRect(textX(col), y, charW, lineH)
                    }
                    g.color = fg
                    g.drawString("%02X".format(v), hexX(col), base)
                    g.drawString(if (v in 32..126) v.toChar().toString() else "·", textX(col), base)
                }
                if (index == pos) {
                    g.color = caretColor
                    if (inText) {
                        g.fillRect(textX(col), y + lineH - 3, charW, 2)
                        g.drawRect(hexX(col) - 1, y, 2 * charW + 1, lineH - 1)
                    } else {
                        g.drawRect(textX(col), y, charW, lineH - 1)
                        val x = hexX(col) + nibble * charW
                        g.fillRect(x, y + lineH - 3, charW, 2)
                    }
                }
            }
        }
    }

    override fun getPreferredScrollableViewportSize() = Dimension(textX(BYTES_PER_ROW) + charW * 2, lineH * 20)
    override fun getScrollableUnitIncrement(r: Rectangle, orientation: Int, direction: Int) = if (orientation == SwingConstants.VERTICAL) lineH else charW
    override fun getScrollableBlockIncrement(r: Rectangle, orientation: Int, direction: Int) = if (orientation == SwingConstants.VERTICAL) r.height - lineH else r.width
    override fun getScrollableTracksViewportWidth() = false
    override fun getScrollableTracksViewportHeight() = false

    companion object {
        const val BYTES_PER_ROW = 16
    }
}
