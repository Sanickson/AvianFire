package avianfire

import org.fife.ui.rtextarea.RTextScrollPane
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Point
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JSplitPane
import javax.swing.SwingUtilities
import javax.swing.text.DefaultHighlighter

/**
 * Сравнение двух текстов в две колонки: слева «было», справа «станет». Строки выровнены ([TextDiff.align]): на месте добавленной
 * или удалённой строки в другой колонке серая пустая строка, поэтому колонки прокручиваются вместе. Изменённые строки подсвечены,
 * внутри них темнее выделены изменившиеся слова; кнопки «Назад» и «Вперёд» ходят по местам с различиями.
 */
class DiffView(leftTitle: String = t("diff.before"), rightTitle: String = t("diff.after")) : JPanel(BorderLayout()) {
    private val left = editor()
    private val right = editor()
    private val leftScroll = RTextScrollPane(left).apply { lineNumbersEnabled = false; border = null }
    private val rightScroll = RTextScrollPane(right).apply { lineNumbersEnabled = false; border = null }
    private val info = JLabel(" ").apply { border = BorderFactory.createEmptyBorder(0, 6, 0, 0) }
    private val prev = Ui.iconButton("up", t("diff.prev"), null) { go(-1) }
    private val next = Ui.iconButton("down", t("diff.next"), null) { go(1) }

    private var rows: List<TextDiff.Row> = emptyList()
    private var hunks: List<TextDiff.Hunk> = emptyList()
    /** Смещение начала каждой строки выравнивания в тексте левой и правой колонки (пустые строки-заглушки разной длины, поэтому отдельно). */
    private var leftStarts: IntArray = IntArray(0)
    private var rightStarts: IntArray = IntArray(0)
    private var current = -1
    private val toolbar = javax.swing.JToolBar().apply { isFloatable = false }
    private var trailing = false
    private var leftLines: List<String> = emptyList()
    private var rightLines: List<String> = emptyList()

    /** Метки подсветки строк (чтобы перекрасить только строки текущего изменения, не пересчитывая всё). */
    private var leftTags: Array<Any?> = emptyArray()
    private var rightTags: Array<Any?> = emptyArray()
    private var summaryText = ""

    init {
        val titles = JPanel(java.awt.GridLayout(1, 2)).apply {
            add(title(leftTitle))
            add(title(rightTitle))
        }
        val split = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, leftScroll, rightScroll).apply { resizeWeight = 0.5; Ui.quietDivider(this) }
        // строка инструментов как у таблиц: плоские кнопки со значками, пояснение рядом
        toolbar.apply { add(prev); add(next); add(info) }
        add(JPanel(BorderLayout()).apply {
            add(toolbar, BorderLayout.NORTH)
            add(titles, BorderLayout.SOUTH)
        }, BorderLayout.NORTH)
        add(split, BorderLayout.CENTER)
        // обе колонки прокручиваются вместе: строки выровнены, высота у них одна
        var syncing = false
        fun link(from: RTextScrollPane, to: RTextScrollPane) = from.verticalScrollBar.addAdjustmentListener { e ->
            if (syncing) return@addAdjustmentListener
            syncing = true
            try { to.verticalScrollBar.value = e.value } finally { syncing = false }
        }
        link(leftScroll, rightScroll)
        link(rightScroll, leftScroll)
        updateButtons()
    }

    private fun title(text: String) = JLabel(text).apply {
        font = font.deriveFont(java.awt.Font.BOLD)
        border = BorderFactory.createEmptyBorder(2, 8, 2, 8)
    }

    private fun editor() = CodeEditor(10, 50, editable = false).apply {
        highlightCurrentLine = false
        isCodeFoldingEnabled = false
        lineWrap = false
    }

    /** Показывает сравнение [oldText] и [newText]; при [jumpToFirst] сразу прокручивает к первому различию. */
    fun show(oldText: String, newText: String, jumpToFirst: Boolean = true) {
        rows = TextDiff.align(oldText.trimEnd(), newText.trimEnd())
        hunks = TextDiff.hunks(rows)
        current = -1
        leftLines = rows.map { it.left ?: "" }
        rightLines = rows.map { it.right ?: "" }
        fun offsets(lines: List<String>): IntArray {
            var offset = 0
            return IntArray(lines.size) { i -> offset.also { offset += lines[i].length + 1 } }
        }
        leftStarts = offsets(leftLines)
        rightStarts = offsets(rightLines)
        left.text = leftLines.joinToString("\n")
        right.text = rightLines.joinToString("\n")
        left.discardAllEdits()
        right.discardAllEdits()
        highlight()
        val counts = rows.groupingBy { it.kind }.eachCount()
        summaryText = if (hunks.isEmpty()) t("diff.same")
        else t("diff.summary", hunks.size, counts[TextDiff.Kind.CHANGED] ?: 0, counts[TextDiff.Kind.ADDED] ?: 0, counts[TextDiff.Kind.REMOVED] ?: 0)
        // подробности (сколько строк изменено, добавлено, убрано) в подсказке, на виду короткая подпись
        info.text = if (hunks.isEmpty()) t("diff.same") else t("diff.places", hunks.size)
        info.toolTipText = summaryText
        left.caretPosition = 0
        right.caretPosition = 0
        leftScroll.verticalScrollBar.value = 0
        updateButtons()
        if (jumpToFirst && hunks.isNotEmpty()) SwingUtilities.invokeLater { go(1) }
    }

    private fun highlight() {
        left.removeAllLineHighlights()
        right.removeAllLineHighlights()
        left.highlighter.removeAllHighlights()
        right.highlighter.removeAllHighlights()
        leftTags = arrayOfNulls(rows.size)
        rightTags = arrayOfNulls(rows.size)
        val leftWord = DefaultHighlighter.DefaultHighlightPainter(WORD_REMOVED)
        val rightWord = DefaultHighlighter.DefaultHighlightPainter(WORD_ADDED)
        rows.forEachIndexed { i, r ->
            paintRow(i, false)
            if (r.kind == TextDiff.Kind.CHANGED) {
                val (l, rr) = TextDiff.words(leftLines[i], rightLines[i])
                l.forEach { runCatching { left.highlighter.addHighlight(leftStarts[i] + it.first, leftStarts[i] + it.last + 1, leftWord) } }
                rr.forEach { runCatching { right.highlighter.addHighlight(rightStarts[i] + it.first, rightStarts[i] + it.last + 1, rightWord) } }
            }
        }
    }

    /** Цвет фона строки обеих колонок; у текущего изменения (на нём стоят стрелки) он насыщеннее, чтобы переход было видно. */
    private fun paintRow(i: Int, isCurrent: Boolean) {
        leftTags[i]?.let { left.removeLineHighlight(it) }
        rightTags[i]?.let { right.removeLineHighlight(it) }
        leftTags[i] = null
        rightTags[i] = null
        val removed = if (isCurrent) LINE_REMOVED_CURRENT else LINE_REMOVED
        val added = if (isCurrent) LINE_ADDED_CURRENT else LINE_ADDED
        val placeholder = if (isCurrent) PLACEHOLDER_CURRENT else PLACEHOLDER
        when (rows[i].kind) {
            TextDiff.Kind.EQUAL -> {}
            TextDiff.Kind.CHANGED -> { leftTags[i] = left.addLineHighlight(i, removed); rightTags[i] = right.addLineHighlight(i, added) }
            TextDiff.Kind.REMOVED -> { leftTags[i] = left.addLineHighlight(i, removed); rightTags[i] = right.addLineHighlight(i, placeholder) }
            TextDiff.Kind.ADDED -> { leftTags[i] = left.addLineHighlight(i, placeholder); rightTags[i] = right.addLineHighlight(i, added) }
        }
    }

    /** Текущим становится изменение [index]: его строки подсвечиваются сильнее, прежнего возвращаются к обычному цвету. */
    private fun markCurrent(index: Int) {
        val old = hunks.getOrNull(current)
        if (old != null) for (r in old.first..old.last) paintRow(r, false)
        current = index
        val now = hunks.getOrNull(current)
        if (now != null) for (r in now.first..now.last) paintRow(r, true)
    }

    /** Добавляет кнопку в правый край строки инструментов (например, «Обновить» у владельца). */
    fun addTrailing(component: java.awt.Component) {
        if (!trailing) { toolbar.add(javax.swing.Box.createHorizontalGlue()); trailing = true }
        toolbar.add(component)
    }

    private fun go(delta: Int) {
        if (hunks.isEmpty()) return
        markCurrent(if (current < 0) (if (delta > 0) 0 else hunks.size - 1) else (current + delta).coerceIn(0, hunks.size - 1))
        scrollToRow(hunks[current].first)
        info.text = t("diff.position", current + 1, hunks.size)
        updateButtons()
    }

    private fun scrollToRow(row: Int, retries: Int = 15) {
        val viewport = leftScroll.viewport
        // панель только что показана: раскладка ещё не готова, повторяем чуть позже
        if (viewport.height == 0 || left.height == 0) {
            if (retries > 0) javax.swing.Timer(80) { if (row < rows.size && hunks.isNotEmpty() && hunks[current.coerceAtLeast(0)].first == row) scrollToRow(row, retries - 1) }.apply { isRepeats = false; start() }
            return
        }
        val rect = runCatching { left.modelToView2D(leftStarts[row]) }.getOrNull()?.bounds ?: return
        val y = (rect.y - 3 * rect.height).coerceIn(0, (left.height - viewport.height).coerceAtLeast(0))
        viewport.viewPosition = Point(viewport.viewPosition.x, y)
    }

    private fun updateButtons() {
        prev.isEnabled = hunks.isNotEmpty() && current != 0
        next.isEnabled = hunks.isNotEmpty() && current != hunks.size - 1
    }

    /** Число мест с различиями (для подписей и проверок). */
    val changeCount: Int get() = hunks.size

    private companion object {
        val LINE_REMOVED = Color(0xFFECEC)
        val LINE_ADDED = Color(0xE8F6E8)
        val WORD_REMOVED = Color(0xFFB8B8)
        val WORD_ADDED = Color(0xA8E6A8)
        val PLACEHOLDER = Color(0xEEEEEE)
        val LINE_REMOVED_CURRENT = Color(0xFFD3D3)
        val LINE_ADDED_CURRENT = Color(0xC9EDC9)
        val PLACEHOLDER_CURRENT = Color(0xDDDDDD)
    }
}
