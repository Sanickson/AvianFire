package avianfire

import org.fife.ui.rsyntaxtextarea.RSyntaxDocument
import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import java.awt.Color
import java.awt.Graphics
import java.awt.Shape
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.event.CaretListener
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.text.BadLocationException
import javax.swing.text.DefaultHighlighter
import javax.swing.text.Highlighter
import javax.swing.text.JTextComponent

/** Что умеют текстовые редакторы кода: подчёркивание объектов БД с открытием по двойному клику и подсветка выделенного слова. */
object EditorEnhancements {

    /**
     * Дублирует выделенный фрагмент сразу после него (копия выделяется), без выделения строку с курсором ниже, как Ctrl+D в IntelliJ.
     * Одно изменение текста, то есть один шаг отмены. Работает, если фокус в редакторе кода.
     */
    fun duplicate(focus: java.awt.Component?) {
        val area = focus as? RSyntaxTextArea ?: return
        if (!area.isEditable) return
        val start = area.selectionStart
        val end = area.selectionEnd
        if (start != end) {
            val text = area.selectedText
            area.document.insertString(end, text, null)
            area.select(end, end + text.length)
        } else {
            val line = area.getLineOfOffset(start)
            val lineStart = area.getLineStartOffset(line)
            val lineEnd = area.getLineEndOffset(line)
            val text = area.getText(lineStart, lineEnd - lineStart)
            val offsetInLine = start - lineStart
            if (text.endsWith("\n")) {
                area.document.insertString(lineEnd, text, null)
            } else {
                // последняя строка без перевода строки
                area.document.insertString(lineEnd, "\n" + text, null)
                area.caretPosition = lineEnd + 1 + offsetInLine
                return
            }
            area.caretPosition = lineEnd + offsetInLine
        }
    }
    /** [version]: версия сервера базы, по ней выбираются подсвечиваемые слова (без привязки к базе берётся последняя). */
    fun install(editor: RSyntaxTextArea, objects: () -> List<CategoryData>?, open: (Kind, String) -> Unit, plain: Boolean = false, version: () -> FbVersion = { FbVersion.LATEST }) {
        FindReplace.attach(editor)
        // у RSyntaxTextArea на это сочетание (Cmd+D / Ctrl+D) стоит «удалить строку», привязка редактора сильнее пункта меню
        editor.inputMap.put(Hotkeys.stroke(HotkeyAction.DUPLICATE), "avianfire.duplicate")
        editor.actionMap.put("avianfire.duplicate", object : javax.swing.AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent) = duplicate(editor)
        })
        ObjectLinks(editor, objects, open, plain, version).install()
        OccurrenceMarker(editor).install()
        BlockMarker(editor).install()
        CrlfNavigation.install(editor)
    }

    /** Подписывает [action] на изменение настроек, пока редактор показан; на закрытых вкладках подписка снимается. */
    fun onSettings(editor: RSyntaxTextArea, action: () -> Unit) {
        val listener = { SwingUtilities.invokeLater(action) }
        editor.addHierarchyListener { e ->
            if (e.changeFlags and java.awt.event.HierarchyEvent.DISPLAYABILITY_CHANGED.toLong() != 0L) {
                if (editor.isDisplayable) SettingsStore.addListener(listener) else SettingsStore.removeListener(listener)
            }
        }
    }

    private const val MAKER = "avianfire.tokenMaker"

    /** Заново разбирает весь текст: после смены базы редактора (другая версия сервера, другой набор имён). */
    fun rehighlight(editor: RSyntaxTextArea) {
        val maker = editor.getClientProperty(MAKER) as? FirebirdTokenMaker ?: return
        (editor.document as? RSyntaxDocument)?.setSyntaxStyle(maker)
    }

    internal fun remember(editor: RSyntaxTextArea, maker: FirebirdTokenMaker) = editor.putClientProperty(MAKER, maker)

    private val identifier = "[\\p{L}_][\\p{L}\\p{N}_$]*"
    val identifierChar: (Char) -> Boolean = { it.isLetterOrDigit() || it == '_' || it == '$' }

    /** Слова текста вне комментариев и строк: диапазон и само слово (для идентификатора в кавычках без кавычек). */
    val scanner = Regex("--[^\\n]*|/\\*.*?\\*/|'(?:[^']|'')*'|\"([^\"]+)\"|:?($identifier)", RegexOption.DOT_MATCHES_ALL)
}

/** Окрашивает имена объектов базы в тексте (токеном разбора, цвет в настройках подсветки); двойной клик по имени открывает объект. */
private class ObjectLinks(
    private val editor: RSyntaxTextArea,
    private val objects: () -> List<CategoryData>?,
    private val open: (Kind, String) -> Unit,
    private val plain: Boolean = false,
    private val version: () -> FbVersion = { FbVersion.LATEST },
) {
    private val singleQuoted = Regex("'([\\p{L}_][\\p{L}\\p{N}_\$.]*)'")
    private var indexedFrom: List<CategoryData>? = null
    private val declaration = Regex("(?i)\\bdeclare\\s+(?:procedure|function)\\s+([\\p{L}_][\\p{L}\\p{N}_\\$]*)")
    private var locals: Set<String>? = null

    /** Локальные подпрограммы (`DECLARE PROCEDURE|FUNCTION`) текста и известные владельцу редактора; пересчитывается после правки. */
    private fun locals(): Set<String> = locals ?: run {
        val set = HashSet<String>()
        val owner = editor as? CodeEditor
        if (owner != null && !plain) {
            val text = editor.text
            if (text.length <= 500_000) declaration.findAll(text).forEach { set += it.groupValues[1].uppercase() }
            runCatching { owner.localRoutines() }.getOrDefault(emptyList()).forEach { set += it.first.uppercase() }
        }
        set.also { locals = it }
    }

    private class Link(val kind: Kind?, val name: String)

    /** Переход к объявлению локальной подпрограммы: у владельца (ленивый режим) или в тексте этого редактора, строка у верхнего края. */
    private fun goToLocal(name: String) {
        if ((editor as? CodeEditor)?.openLocalRoutine?.invoke(name) == true) return
        val m = declaration.findAll(editor.text).firstOrNull { it.groupValues[1].equals(name, ignoreCase = true) } ?: return
        (editor as? CodeEditor)?.showNearTop(m.range.first) ?: run { editor.caretPosition = m.range.first; editor.requestFocusInWindow() }
    }
    private var indexed: Map<String, Kind> = emptyMap()

    /** Имя в верхнем регистре → категория; при совпадении имён выигрывает более «крупный» объект. Индекс пересобирается при смене списка. */
    private fun index(): Map<String, Kind> {
        val categories = objects() ?: return emptyMap()
        if (categories === indexedFrom) return indexed
        val result = HashMap<String, Kind>()
        val priority = listOf(
            Kind.TABLES, Kind.VIEWS, Kind.PROCEDURES, Kind.INTERNAL_FUNCTIONS, Kind.PACKAGES, Kind.EXCEPTIONS,
            Kind.GENERATORS, Kind.DOMAINS, Kind.TRIGGERS, Kind.INDEXES, Kind.SYSTEM_TABLES,
        )
        for (kind in priority) categories.firstOrNull { it.kind == kind }?.names?.forEach { result.putIfAbsent(it.uppercase(), kind) }
        indexed = result
        indexedFrom = categories
        return result
    }

    fun install() {
        val doc = editor.document as? RSyntaxDocument
        if (doc != null) {
            val maker = FirebirdTokenMaker()
            maker.plain = plain
            maker.version = version
            EditorEnhancements.remember(editor, maker)
            maker.isObject = { name -> SyntaxColors.spec(SyntaxCategory.OBJECT).enabled && (index().containsKey(name) || name in locals()) }
            if (!plain) {
                // имена переменных пересобираются лениво после правки; перекраска остальных строк после неё
                var analysis: VariableNames.Result? = null
                var extra: Set<String> = emptySet() // переменные, известные владельцу редактора (тело процедуры без заголовка)
                fun current(): VariableNames.Result = analysis ?: run {
                    extra = (editor as? CodeEditor)?.variables?.invoke()?.map { it.first.uppercase() }?.toSet().orEmpty()
                    val r = runCatching { VariableNames.analyze(doc.getText(0, doc.length)) }.getOrDefault(VariableNames.Result(emptySet(), false))
                    VariableNames.Result(r.names + extra, r.routine || extra.isNotEmpty()).also { analysis = it }
                }
                doc.addDocumentListener(object : javax.swing.event.DocumentListener {
                    private fun changed() { analysis = null; locals = null; SwingUtilities.invokeLater { editor.repaint() } }
                    override fun insertUpdate(e: javax.swing.event.DocumentEvent) = changed()
                    override fun removeUpdate(e: javax.swing.event.DocumentEvent) = changed()
                    override fun changedUpdate(e: javax.swing.event.DocumentEvent) {}
                })
                maker.isVariable = { name -> SyntaxColors.spec(SyntaxCategory.VARIABLE).enabled && name in current().names }
                // в запросе `:параметр` ничем не объявлен; проверка включается, когда в тексте есть заголовок процедуры или известны переменные
                maker.isDeclared = { name -> val r = current(); !r.routine || name in r.names || name == "NEW" || name == "OLD" }
            }
            doc.setSyntaxStyle(maker)
            // включение и выключение группы «Объект БД» в настройках перекрашивает текст
            EditorEnhancements.onSettings(editor) { EditorEnhancements.rehighlight(editor) }
        }
        editor.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2 || !SwingUtilities.isLeftMouseButton(e) || !SyntaxColors.spec(SyntaxCategory.OBJECT).enabled) return
                linkAt(editor.viewToModel2D(e.point))?.let { link -> link.kind?.let { open(it, link.name) } ?: goToLocal(link.name) }
            }
        })
        EditorEnhancements.onSettings(editor) { editor.repaint() }
    }

    private fun linkAt(offset: Int): Link? {
        val text = editor.text
        if (offset < 0 || offset > text.length) return null
        val index = index()
        if (plain) {
            // имя в одинарных кавычках из сообщения об ошибке
            for (m in singleQuoted.findAll(text)) {
                if (offset < m.range.first || offset > m.range.last + 1) continue
                val name = m.groupValues[1].uppercase()
                return index[name]?.let { Link(it, name) }
            }
        }
        for (m in EditorEnhancements.scanner.findAll(text)) {
            if (offset < m.range.first || offset > m.range.last + 1) continue
            val word = m.groups[1]?.value ?: m.groups[2]?.value ?: return null
            if (m.value.startsWith(":") || (m.range.first > 0 && text[m.range.first - 1] == '.')) return null
            val key = if (m.groups[1] != null) word else word.uppercase()
            if (key in locals()) return Link(null, key)
            return Link(index[key] ?: return null, key)
        }
        return null
    }
}

/** Выделили слово или строковое значение целиком: остальные такие же места в тексте подсвечиваются. */
private class OccurrenceMarker(private val editor: RSyntaxTextArea) {
    private val tags = ArrayList<Any>()
    private val word = Regex("[\\p{L}_][\\p{L}\\p{N}_$]*")

    fun install() {
        editor.addCaretListener(CaretListener { SwingUtilities.invokeLater { update() } })
        EditorEnhancements.onSettings(editor) { update() }
    }

    private fun clear(highlighter: Highlighter) {
        tags.forEach { highlighter.removeHighlight(it) }
        tags.clear()
    }

    private fun update() {
        val highlighter = editor.highlighter ?: return
        clear(highlighter)
        if (!SettingsStore.current.editorOccurrences) return
        val wordPainter = DefaultHighlighter.DefaultHighlightPainter(DefaultEditorColors.parse(SettingsStore.current.occurrenceColor, DefaultEditorColors.WORD))
        val literalPainter = DefaultHighlighter.DefaultHighlightPainter(DefaultEditorColors.parse(SettingsStore.current.literalColor, DefaultEditorColors.LITERAL))
        val start = editor.selectionStart
        val end = editor.selectionEnd
        if (end <= start) return
        val text = editor.text
        if (text.length > 500_000 || end > text.length) return
        var selected = text.substring(start, end)
        var from = start
        // Переменная выделена вместе с двоеточием: ищем само имя.
        if (selected.startsWith(":") && selected.length > 1) { selected = selected.substring(1); from++ }
        val isLiteral = selected.length >= 2 && selected.startsWith("'") && selected.endsWith("'") && !selected.substring(1, selected.length - 1).contains("'")
        val isWord = word.matches(selected) &&
            (from == 0 || !EditorEnhancements.identifierChar(text[from - 1])) &&
            (from + selected.length >= text.length || !EditorEnhancements.identifierChar(text[from + selected.length]))
        if (!isWord && !isLiteral) return
        val pattern = if (isWord) {
            Regex("(?<![\\p{L}\\p{N}_$])${Regex.escape(selected)}(?![\\p{L}\\p{N}_$])", RegexOption.IGNORE_CASE)
        } else {
            Regex(Regex.escape(selected))
        }
        var count = 0
        try {
            for (m in pattern.findAll(text)) {
                if (m.range.first == from) continue
                tags += highlighter.addHighlight(m.range.first, m.range.last + 1, if (isWord) wordPainter else literalPainter)
                if (++count >= 2000) break
            }
        } catch (_: BadLocationException) {
        }
    }
}

/** Курсор на `begin`, `case`, `end` или скобке: от элемента к его паре рисуется линия (цвета слова открытия); у элемента без пары ничего. */
private class BlockMarker(private val editor: RSyntaxTextArea) {
    fun install() {
        // свою подсветку скобок RSyntaxTextArea отключаем: она не знает про цвета из настроек
        editor.isBracketMatchingEnabled = false
        editor.addCaretListener(CaretListener { SwingUtilities.invokeLater { update() } })
        EditorEnhancements.onSettings(editor) { update() }
    }

    private fun update() {
        val target = editor as? CodeEditor ?: return
        target.blockLink = null
        val s = SettingsStore.current
        if (!s.editorBlocks || editor.selectionEnd > editor.selectionStart) return
        val text = editor.text
        if (text.length > 500_000) return
        val m = BlockMatcher.find(text, editor.caretPosition) ?: return
        val p = m.partner ?: return
        val (first, second) = if (m.word.first < p.first) m.word to p else p to m.word
        target.blockLink = CodeEditor.BlockLink(first.first, second.first, first.last - first.first + 1, second.last - second.first + 1)
    }
}
