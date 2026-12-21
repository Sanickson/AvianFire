package avianfire

import javax.swing.SwingUtilities
import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import javax.swing.JLabel

/**
 * Откуда редактору кода брать сведения о базе: объекты (подсветка имён, автодополнение), чем открыть объект по двойному щелчку,
 * версия сервера, соединение, строка состояния для шаблонов. Без базы (редакторы в диалогах) годится частичный набор.
 */
class EditorContext(
    val objects: () -> List<CategoryData>? = { null },
    val open: (Kind, String) -> Unit = { _, _ -> },
    val version: () -> FbVersion = { FbVersion.LATEST },
    /** null: соединения нет (редактор в диалоге), автодополнение по умолчанию выключено. */
    val db: (() -> Db?)? = null,
    /** Короткое сообщение пользователю (нет шаблона и т. п.): временная плашка. */
    val hint: (String) -> Unit = {},
) {
    companion object {
        fun of(host: EditorHost) = EditorContext(host.objectsProvider, host.openObject, host.version, host.dbProvider, host.hint)
        fun of(links: EditorLinks?) = links?.let { EditorContext(it.objects, it.open, it.version, it.db) }
    }
}

/**
 * Единый редактор кода: подсветка Firebird с цветами из настроек, имена объектов базы, поиск и замена, подсветка пар блоков,
 * клавиатурные шаблоны и автодополнение. Всё, что у редакторов разное, задаётся параметрами и свойствами, а не отдельным кодом
 * в каждой вкладке, поэтому новая возможность появляется сразу везде.
 *
 * - [context]: сведения о базе; null: редактор без базы (имена объектов не подсвечиваются, автодополнение выключено).
 * - [editable] false: только чтение, шаблоны и автодополнение выключены.
 * - [plain]: простой текст (сообщения): ключевые слова не окрашиваются, подсвечиваются только имена объектов, в том числе в кавычках.
 * - [templates], [completion]: включить явно или выключить; по умолчанию включены у редактируемого, а автодополнение ещё и при наличии базы.
 * - [normalizeEol]: внутри редактора переносы строк всегда `\n` (текст из базы с `\r\n`, вставка из буфера, перетаскивание); в базу и в лог
 *   текст записывается с переносом этой базы ([LineEnding]). false там, где текст важен как есть: файлы скриптов (при сохранении
 *   переносы файла не меняются).
 *
 * Подписки на настройки и документ ставятся при создании и снимаются, когда редактор убран из окна (закрыта вкладка или диалог),
 * при новом показе возвращаются.
 */
open class CodeEditor(
    rows: Int,
    columns: Int,
    context: EditorContext? = null,
    editable: Boolean = true,
    plain: Boolean = false,
    folding: Boolean = false,
    templates: Boolean = editable,
    completion: Boolean = editable && context?.db != null,
    normalizeEol: Boolean = true,
) : RSyntaxTextArea(rows, columns) {
    /** Таблица триггера и переменные кадра, которые знает только владелец редактора (редактор триггера, отладка): для автодополнения. */
    var triggerTable: () -> String? = { null }
    var variables: () -> List<Pair<String, String>> = { emptyList() }
    /** Локальные подпрограммы (`DECLARE FUNCTION/PROCEDURE`), видимые в позиции курсора: имя и подпись. */
    var localRoutines: () -> List<Pair<String, String>> = { emptyList() }
    /** Двойной щелчок по имени локальной подпрограммы: владелец, у которого объявления лежат не в тексте этого редактора, переходит к ним сам и возвращает true. */
    var openLocalRoutine: ((String) -> Boolean)? = null

    /** Справка по переменной или параметру (F1): роль, как объявлен тип. Задаёт владелец редактора (редактор процедуры); null: имя не переменная. */
    var variableInfo: (String) -> VariableHelp? = { name ->
        // по умолчанию из списка переменных для автодополнения: «Роль : тип»
        variables().firstOrNull { it.first.equals(name, ignoreCase = true) }?.takeIf { " : " in it.second }?.let { (n, label) ->
            VariableHelp(label.substringBefore(" : "), n, label.substringAfter(" : "))
        }
    }
    /** Переход к описанию переменной или параметра (в заголовке или `DECLARE VARIABLE`), по стрелке в справке. */
    var goToDeclaration: ((String) -> Unit)? = null

    class VariableHelp(val role: String, val name: String, val declared: String)

    /** Ставит курсор в [offset] и прокручивает так, чтобы строка оказалась у верхнего края окна (три строки контекста выше). */
    fun showNearTop(offset: Int) {
        caretPosition = offset.coerceIn(0, document.length)
        requestFocusInWindow()
        SwingUtilities.invokeLater {
            val viewport = SwingUtilities.getAncestorOfClass(javax.swing.JViewport::class.java, this) as? javax.swing.JViewport ?: return@invokeLater
            val rect = runCatching { modelToView2D(offset) }.getOrNull()?.bounds ?: return@invokeLater
            viewport.viewPosition = java.awt.Point(0, (rect.y - 3 * rect.height).coerceIn(0, (height - viewport.height).coerceAtLeast(0)))
        }
    }

    private val templateSupport = if (templates) TemplateSupport(this, context?.db ?: { null }, context?.hint ?: {}, context?.objects ?: { null }) else null
    private val completionSupport = if (completion && context != null)
        CompletionSupport(this, context.objects, context.db ?: { null }, { triggerTable() }, { variables() }, { localRoutines() }) else null
    private var attached = false

    /** Подсказка о параметрах функции при вводе «(»; только у редактируемых редакторов. */
    var paramHint: ParamHint? = null
        private set

    /**
     * Подсказка с описанием встроенной функции под мышью. Скобка после имени не нужна, но слово не считается функцией, если это поле
     * после точки (`t.position`) или соединение (`left join`, `right outer join`).
     */
    /** Встроенная функция под точкой [point] (имя со скобкой или без; не поле после точки и не `left join`) и смещение её имени; null, если там другое. */
    fun functionDocAt(point: java.awt.Point): Pair<FunctionDoc, Int>? {
        val token = viewToToken(point) ?: return null
        if (!token.isWord()) return null
        val doc = FunctionDocs.find(token.lexeme) ?: return null
        val text = this.text
        if (token.offset > 0 && text[token.offset - 1] == '.') return null
        if (doc.name == "LEFT" || doc.name == "RIGHT") {
            var i = token.endOffset
            while (i < text.length && text[i].isWhitespace()) i++
            val next = text.substring(i).takeWhile { it.isLetter() }.lowercase()
            if (next == "join" || next == "outer") return null
        }
        return doc to token.offset
    }

    private fun org.fife.ui.rsyntaxtextarea.Token.isWord() =
        type == org.fife.ui.rsyntaxtextarea.Token.FUNCTION || type == org.fife.ui.rsyntaxtextarea.Token.RESERVED_WORD ||
            type == org.fife.ui.rsyntaxtextarea.Token.RESERVED_WORD_2 || type == org.fife.ui.rsyntaxtextarea.Token.IDENTIFIER

    init {
        FirebirdSyntax.install(this)
        // описание встроенной функции при наведении на её имя перед скобкой
        val versionOf = context?.version ?: { FbVersion.LATEST }
        // описание встроенной функции при наведении показывает ParamHint (то же жёлтое окно, что и по F1)
        // и подсказка о параметрах, когда после имени функции введена «(»
        if (editable) paramHint = ParamHint(this, versionOf, context?.db ?: { null }, context?.objects ?: { null }, { localRoutines() }, { functionDocAt(it) }, { variableInfo(it) }, { goToDeclaration?.invoke(it) })
        EditorEnhancements.install(this, context?.objects ?: { null }, context?.open ?: { _, _ -> }, plain, context?.version ?: { FbVersion.LATEST })
        if (normalizeEol) (document as? javax.swing.text.AbstractDocument)?.documentFilter = EolFilter
        isEditable = editable
        isCodeFoldingEnabled = folding
        applyTabSettings()
        // слева от текста нет зазора: разделитель номеров строк служит нулевой линией сетки отступов
        margin = margin.let { java.awt.Insets(it.top, LEFT_MARGIN, it.bottom, it.right) }
        attach()
    }

    private companion object { const val LEFT_MARGIN = 1 }

    /** Вызывается при показе: подписки шаблонов и автодополнения (при повторном показе после скрытия ставятся заново). */
    private fun attach() {
        if (attached) return
        attached = true
        templateSupport?.install()
        completionSupport?.install()
    }

    private fun detach() {
        if (!attached) return
        attached = false
        templateSupport?.uninstall()
        completionSupport?.uninstall()
    }

    override fun addNotify() {
        super.addNotify()
        applyTabSettings()
        attach()
        if (isCodeFoldingEnabled) javax.swing.SwingUtilities.invokeLater { FoldTooltip.install(this) }
    }

    override fun removeNotify() {
        detach()
        super.removeNotify()
    }

    /** Сетка отступов (параметры в настройках) и линия от `begin` до `end` пары под курсором; false: редактор без них. */
    var indentGuides = !plain

    /** Пара блока под курсором: смещения начала слов и цвет подсветки; задаёт подсветка пар, null: линии нет. */
    class BlockLink(val open: Int, val close: Int, val openLen: Int, val closeLen: Int)
    var blockLink: BlockLink? = null
        set(v) { field = v; repaint() }

    init {
        EditorEnhancements.onSettings(this) { applyTabSettings(); repaint() }
    }

    /** Tab вставляет пробелы или символ табуляции, ширина табуляции: из настроек приложения. */
    private fun applyTabSettings() {
        val s = SettingsStore.current
        tabSize = s.tabWidth.coerceIn(1, 16)
        tabsEmulated = s.tabAsSpaces
    }

    override fun paintComponent(g: java.awt.Graphics) {
        super.paintComponent(g)
        try {
            val g2 = g.create() as java.awt.Graphics2D
            try {
                val s = SettingsStore.current
                if (s.showTabs) paintTabMarks(g2)
                if (!indentGuides) return
                if (s.indentGrid) paintIndentGrid(g2, s)
                blockLink?.let { paintBlockLink(g2, it) }
            } finally { g2.dispose() }
        } catch (_: Exception) { }
    }

    /** Автодополнение по запросу (Ctrl+Пробел); без автодополнения ничего не делает. */
    fun complete() = completionSupport?.complete()

}

/** Отступ строки в колонках (табуляция до следующей кратной `tabSize`), -1 для пустой строки. */
internal fun RSyntaxTextArea.indentColumns(i: Int): Int {
    val el = document.defaultRootElement.getElement(i)
    val text = document.getText(el.startOffset, maxOf(0, el.endOffset - el.startOffset - 1))
    var cols = 0
    for (c in text) when (c) {
        ' ' -> cols++
        '\t' -> cols += tabSize - cols % tabSize
        '\r' -> {}
        else -> return cols
    }
    return -1
}

/** Символы табуляции в видимой области рисуются бледной двойной стрелкой на всю ширину символа (чтобы отличать от пробелов). */
internal fun RSyntaxTextArea.paintTabMarks(g: java.awt.Graphics2D) {
    val clip = g.clipBounds ?: return
    val root = document.defaultRootElement
    val first = root.getElementIndex(viewToModel2D(java.awt.Point(0, clip.y)))
    val end = root.getElementIndex(viewToModel2D(java.awt.Point(0, clip.y + clip.height)))
    val fg = foreground ?: return
    g.color = java.awt.Color(fg.red, fg.green, fg.blue, 110)
    g.stroke = java.awt.BasicStroke(1f)
    val folding = isCodeFoldingEnabled
    for (i in first..end) {
        if (folding && foldManager.isLineHidden(i)) continue
        val el = root.getElement(i)
        val len = el.endOffset - el.startOffset
        if (len <= 0) continue
        val text = document.getText(el.startOffset, len)
        var k = text.indexOf('\t')
        while (k >= 0) {
            val a = modelToView2D(el.startOffset + k)
            val b = modelToView2D(el.startOffset + k + 1)
            if (a != null && b != null && b.x > a.x + 6 && Math.abs(b.y - a.y) < 1.0) {
                val y = (a.y + a.height / 2).toInt()
                val x1 = a.x.toInt() + 2
                val x2 = b.x.toInt() - 3
                g.drawLine(x1, y, x2, y)
                g.drawLine(x1, y, x1 + 3, y - 3); g.drawLine(x1, y, x1 + 3, y + 3)
                g.drawLine(x2, y, x2 - 3, y - 3); g.drawLine(x2, y, x2 - 3, y + 3)
            }
            k = text.indexOf('\t', k + 1)
        }
    }
}

internal fun RSyntaxTextArea.paintIndentGrid(g: java.awt.Graphics2D, s: Settings) {
    val step = s.gridStep.coerceIn(0, 32)
    if (step == 0) return
    val clip = g.clipBounds ?: return
    val root = document.defaultRootElement
    val last = root.elementCount - 1
    val first = root.getElementIndex(viewToModel2D(java.awt.Point(0, clip.y)))
    val end = root.getElementIndex(viewToModel2D(java.awt.Point(0, clip.y + clip.height)))
    val charW = getFontMetrics(font).charWidth(' ').toDouble()
    if (charW <= 0.0) return
    val fg = foreground ?: return
    g.color = java.awt.Color(fg.red, fg.green, fg.blue, (s.gridAlpha.coerceIn(0, 100) * 255 / 100))
    val pattern = when (runCatching { GridStyle.valueOf(s.gridStyle) }.getOrDefault(GridStyle.SOLID)) {
        GridStyle.SOLID -> null
        GridStyle.DOTTED -> floatArrayOf(1f, 2f)
        GridStyle.DASHED -> floatArrayOf(4f, 3f)
    }
    // строки внутри свёрнутого блока скрыты: у них нет своего места на экране, их линии легли бы на строку сворачивания
    val folding = isCodeFoldingEnabled
    fun hidden(i: Int) = folding && foldManager.isLineHidden(i)
    fun indent(i: Int) = if (hidden(i)) -1 else indentColumns(i)
    for (i in first..end) {
        if (hidden(i)) continue
        var cols = indentColumns(i)
        if (cols < 0) {
            // пустая строка: линии не рвутся, берём меньший отступ из ближайших видимых непустых соседей
            var up = i - 1; var upC = -1
            while (up >= 0 && i - up <= 200 && upC < 0) { upC = indent(up); up-- }
            var dn = i + 1; var dnC = -1
            while (dn <= last && dn - i <= 200 && dnC < 0) { dnC = indent(dn); dn++ }
            cols = if (upC < 0 || dnC < 0) 0 else minOf(upC, dnC)
        }
        if (cols <= step) continue
        val el = root.getElement(i)
        val top = modelToView2D(el.startOffset) ?: continue
        val bottom = modelToView2D(maxOf(el.startOffset, el.endOffset - 1)) ?: continue
        val y1 = top.y.toInt()
        val y2 = (bottom.y + bottom.height).toInt()
        g.stroke = if (pattern == null) java.awt.BasicStroke(1f)
        else java.awt.BasicStroke(1f, java.awt.BasicStroke.CAP_BUTT, java.awt.BasicStroke.JOIN_MITER, 10f, pattern, (y1 % pattern.sum().toInt()).toFloat())
        var col = step
        while (col < cols) { // линия нулевой колонки не нужна; в колонке, где начинается текст, тоже
            val x = (top.x + col * charW).toInt()
            g.drawLine(x, y1, x, y2 - 1)
            col += step
        }
    }
}

/**
 * Ломаная (цвета слова открытия: `begin` или скобки) от слова открытия вниз до слова закрытия: вниз по колонке `begin` или скобки до низа строки закрытия и вдоль низа под
 * закрывающим словом (`end`, `)`); на одной строке остаётся подчёркивание снизу. Если закрывающее слово стоит в той же колонке,
 * линия заканчивается над его строкой, чтобы не перекрывать слово. Если оно левее открывающего, линия идёт по верху строки
 * открытия влево до колонки закрытия, потом вниз до низа строки закрытия: две линии, без подчёркивания под словом.
 */
/** Цвет текста лексемы, на которой стоит смещение [offset] (по схеме подсветки редактора); null, если лексемы нет. */
internal fun RSyntaxTextArea.tokenColor(offset: Int): java.awt.Color? = try {
    var t: org.fife.ui.rsyntaxtextarea.Token? = getTokenListForLine(getLineOfOffset(offset))
    while (t != null && t.isPaintable && !t.containsPosition(offset)) t = t.nextToken
    t?.takeIf { it.isPaintable }?.let { syntaxScheme.getStyle(it.type)?.foreground }
} catch (_: Exception) { null }

/** Ширина текста документа длиной [length] с позиции [offset] шрифтом редактора. */
internal fun RSyntaxTextArea.textWidth(offset: Int, length: Int): Int =
    runCatching { getFontMetrics(font).stringWidth(document.getText(offset, minOf(length, document.length - offset))) }.getOrDefault(0)

internal fun RSyntaxTextArea.paintBlockLink(g: java.awt.Graphics2D, link: CodeEditor.BlockLink) {
    val len = document.length
    if (link.open !in 0..len || link.close !in 0..len) return
    val a = modelToView2D(link.open) ?: return
    val b = modelToView2D(link.close) ?: return
    g.color = tokenColor(link.open) ?: foreground
    g.stroke = java.awt.BasicStroke(1f)
    // Линия толщиной 1 px с центром там же, где центр линии сетки (целая координата колонки, `drawLine`): на экранах с масштабом 2x
    // полупиксельный сдвиг даёт заметное расхождение
    fun cx(x: Double) = x.toInt().toDouble()
    fun line(x1: Double, y1: Double, x2: Double, y2: Double) = g.draw(java.awt.geom.Line2D.Double(x1, y1, x2, y2))
    val xo = cx(a.x)
    // слова в одной колонке: линия по колонке закрыла бы само слово, поэтому она кончается над строкой закрытия
    if (b.y > a.y && kotlin.math.abs(b.x - a.x) < 1.0) {
        line(xo, a.y + a.height, xo, b.y + 1)
        return
    }
    // вниз по колонке слова открытия до низа строки закрытия и вдоль низа под закрывающим словом (`end` или `)`)
    val closeWidth = textWidth(link.close, link.closeLen)
    val xc = (b.x + closeWidth).toInt() - 1.0
    val yEnd = (b.y + b.height).toInt() - 1 + 0.5
    if (b.y > a.y && a.x > b.x) {
        // слово закрытия левее слова открытия: сначала по верху строки открытия влево к колонке закрытия, потом прямо вниз до низа строки закрытия (две линии, без подчёркивания)
        val xe = cx(b.x)
        val yTop = a.y.toInt() + 0.5
        // начинается с правого края слова открытия (конец `(`, `begin`, `case`), а не с его начала
        val xr = (a.x + textWidth(link.open, link.openLen)).toInt() - 1.0
        line(xr, yTop, xe, yTop)
        line(xe, yTop, xe, yEnd)
        return
    }
    if (b.y > a.y) line(xo, a.y + a.height, xo, yEnd)
    line(xo, yEnd, xc, yEnd)
}

/** Приводит переносы вставляемого и загружаемого текста к `\n` (один шаг отмены, как и сама вставка). */
private object EolFilter : javax.swing.text.DocumentFilter() {
    override fun insertString(fb: FilterBypass, offset: Int, string: String?, attr: javax.swing.text.AttributeSet?) =
        super.insertString(fb, offset, string?.let(LineEnding::unify), attr)

    override fun replace(fb: FilterBypass, offset: Int, length: Int, text: String?, attrs: javax.swing.text.AttributeSet?) =
        super.replace(fb, offset, length, text?.let(LineEnding::unify), attrs)
}
