package avianfire

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import java.awt.Color
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import javax.swing.AbstractAction
import javax.swing.JLabel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.text.BadLocationException
import javax.swing.text.DefaultHighlighter

/** Всё, что шаблон может подставить из окружения. */
class TemplateContext(
    val clipboard: String,
    val author: String,
    val date: String,
    val time: String,
    val fieldsOf: (String) -> List<String>,
)

class Expansion(val text: String, val cursor: Int, val needsTable: Boolean)

/**
 * Синтаксис шаблона:
 * `|` позиция курсора; `#` содержимое буфера обмена; `~{ ... }` повтор по полям таблицы из буфера,
 * внутри `#` это имя поля; `^` удаляет предыдущий символ; `#author`, `#date`, `#time` подставляют автора, дату, время.
 * Чтобы вставить сами символы, перед ними ставится обратная косая черта: `\|`, `\#`, `\^`, `\~`, `\\`.
 */
object TemplateEngine {
    fun expand(template: Template, ctx: TemplateContext): Expansion {
        val r = Renderer(template.caseMode, ctx)
        r.render(template.expansion, null)
        return Expansion(r.sb.toString(), if (r.cursor < 0) r.sb.length else r.cursor, r.needsTable)
    }

    /** Добавляет [indent] после каждого перевода строки, сдвигая курсор. */
    fun indent(e: Expansion, indent: String): Expansion {
        if (indent.isEmpty()) return e
        val newlinesBeforeCursor = e.text.take(e.cursor).count { it == '\n' }
        return Expansion(e.text.replace("\n", "\n$indent"), e.cursor + newlinesBeforeCursor * indent.length, e.needsTable)
    }

    private class Renderer(val mode: CaseMode, val ctx: TemplateContext) {
        val sb = StringBuilder()
        var cursor = -1
        var needsTable = false
        private var firstDone = false

        fun render(src: String, field: String?) {
            var i = 0
            while (i < src.length) {
                val c = src[i]
                when {
                    c == '\\' && i + 1 < src.length -> { literal(src[i + 1]); i += 2 }
                    c == '~' && src.startsWith("~{", i) -> {
                        val end = src.indexOf('}', i + 2)
                        if (end < 0) { literal(c); i++ } else {
                            val before = sb.length
                            loop(src.substring(i + 2, end))
                            i = end + 1
                            // `^` сразу после повтора стирает его последний разделитель; у пустого повтора стирать нечего, иначе он съел бы
                            // букву перед ним (`select~{ #,}^` без таблицы в буфере давал «selec»)
                            if (sb.length == before && i < src.length && src[i] == '^') i++
                        }
                    }
                    c == '#' -> {
                        val rest = src.substring(i + 1)
                        when {
                            field == null && rest.startsWith("author", true) -> { raw(ctx.author); i += 7 }
                            field == null && rest.startsWith("date", true) -> { raw(ctx.date); i += 5 }
                            field == null && rest.startsWith("time", true) -> { raw(ctx.time); i += 5 }
                            else -> { raw(field ?: ctx.clipboard); i++ }
                        }
                    }
                    c == '^' -> {
                        if (sb.isNotEmpty()) sb.setLength(sb.length - 1)
                        if (cursor > sb.length) cursor = sb.length
                        i++
                    }
                    c == '|' -> { cursor = sb.length; i++ }
                    else -> { literal(c); i++ }
                }
            }
        }

        private fun loop(body: String) {
            val table = ctx.clipboard.trim()
            val fields = if (table.isEmpty()) emptyList() else ctx.fieldsOf(table)
            if (fields.isEmpty()) needsTable = true
            fields.forEach { render(body, it) }
        }

        private fun raw(s: String) { sb.append(s); if (s.isNotEmpty()) firstDone = true }

        private fun literal(c: Char) {
            val prevIsWord = sb.isNotEmpty() && sb.last().let { it.isLetterOrDigit() || it == '_' }
            sb.append(
                when (mode) {
                    CaseMode.AS_IS -> c
                    CaseMode.UPPER -> c.uppercaseChar()
                    CaseMode.LOWER -> c.lowercaseChar()
                    CaseMode.FIRST_UPPER -> if (!firstDone && c.isLetter()) c.uppercaseChar() else c
                    CaseMode.NAME_CASE -> if (c.isLetter()) (if (prevIsWord) c.lowercaseChar() else c.uppercaseChar()) else c
                },
            )
            if (!c.isWhitespace()) firstDone = true
        }
    }
}

/** Подключает шаблоны к редактору: раскрытие по выбранной в настройках клавише и подсветка слов-шаблонов. */
class TemplateSupport(
    private val editor: RSyntaxTextArea,
    private val dbProvider: () -> Db?,
    /** Короткое сообщение пользователю (нет шаблона, нужна таблица в буфере): временная плашка. */
    private val hint: (String) -> Unit,
    private val objectsProvider: () -> List<CategoryData>? = { null },
) {
    private fun formatter(pattern: String, fallback: String) =
        runCatching { DateTimeFormatter.ofPattern(pattern) }.getOrElse { DateTimeFormatter.ofPattern(fallback) }
    private val tabKey = KeyStroke.getKeyStroke(KeyEvent.VK_TAB, 0)
    // Событие набора символа (KEY_TYPED), а не нажатия: иначе после действия по нажатию пробел вставляется ещё раз самим редактором.
    private val spaceKey = KeyStroke.getKeyStroke(' ')
    private val shortcutJ = KeyStroke.getKeyStroke(KeyEvent.VK_J, Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx)
    private val bound = mutableListOf<KeyStroke>()
    private val tags = mutableListOf<Any>()
    private val painter = DefaultHighlighter.DefaultHighlightPainter(Color(0xD6EFD6))
    private val refreshTimer = Timer(300) { refreshHighlights() }.apply { isRepeats = false }
    private val settingsListener = { SwingUtilities.invokeLater { applySettings() } }
    private val documentListener = object : DocumentListener {
        override fun insertUpdate(e: DocumentEvent) = refreshTimer.restart()
        override fun removeUpdate(e: DocumentEvent) = refreshTimer.restart()
        override fun changedUpdate(e: DocumentEvent) = Unit
    }

    // Ctrl+Пробел (автодополнение) и другие сочетания с пробелом порождают ещё и событие набора пробела: оно не должно ни раскрывать
    // шаблон, ни вставлять пробел (иначе список автодополнения сразу закрывается).
    @Volatile private var chordSpace = false
    private val chordListener = object : java.awt.event.KeyAdapter() {
        override fun keyPressed(e: KeyEvent) {
            if (e.keyCode == KeyEvent.VK_SPACE) chordSpace = e.isControlDown || e.isMetaDown || e.isAltDown
        }
        override fun keyReleased(e: KeyEvent) { if (e.keyCode == KeyEvent.VK_SPACE) chordSpace = false }
    }

    fun install() {
        editor.addKeyListener(chordListener)
        editor.document.addDocumentListener(documentListener)
        SettingsStore.addListener(settingsListener)
        applySettings()
    }

    fun uninstall() {
        refreshTimer.stop()
        editor.removeKeyListener(chordListener)
        editor.document.removeDocumentListener(documentListener)
        SettingsStore.removeListener(settingsListener)
        unbind()
    }

    private fun unbind() {
        bound.forEach { editor.inputMap.remove(it) }
        bound.clear()
    }

    private fun applySettings() {
        unbind()
        val key = when (SettingsStore.current.templateKey) {
            TemplateKey.TAB -> tabKey
            TemplateKey.SHORTCUT_J -> shortcutJ
            TemplateKey.SPACE -> spaceKey
        }
        val inputMap = editor.inputMap
        val original = inputMap.get(key)?.let { editor.actionMap.get(it) }
        val actionName = "avianfire.expandTemplate"
        editor.actionMap.put(actionName, object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) {
                if (key == spaceKey && chordSpace) return
                if (expand()) return
                when {
                    key == spaceKey -> editor.replaceSelection(" ")
                    original != null -> original.actionPerformed(e)
                    key == tabKey -> editor.replaceSelection("\t")
                    else -> hint(t("tpl.none"))
                }
            }
        })
        inputMap.put(key, actionName)
        bound += key
        refreshHighlights()
    }

    /** Раскрывает шаблон, имя которого стоит перед кареткой. Возвращает false, если подходящего нет. */
    fun expand(): Boolean {
        val caret = editor.caretPosition
        val before = try {
            val lineStart = editor.getLineStartOffset(editor.getLineOfOffset(caret))
            editor.getText(lineStart, caret - lineStart)
        } catch (_: BadLocationException) {
            return false
        }
        val word = Regex("[\\p{L}\\p{N}_]+$").find(before)?.value ?: return false
        val template = SettingsStore.current.templates.firstOrNull { it.enabled && it.name.equals(word, true) } ?: return false
        val indent = before.takeWhile { it == ' ' || it == '\t' }
        val start = caret - word.length

        // Поля таблицы читаются с сервера: в первый раз это обращения по сети, и ждать их в потоке окна нельзя (текст не вставлялся бы
        // всё это время, а окно не отвечало). Читаем в фоне и вставляем, если за это время каретка и слово не сдвинулись.
        val table = context().clipboard
        val db = dbProvider()
        val source = sourceOf(table)
        if (db != null && "~{" in template.expansion && source != null && !cached(db, table, source)) {
            Thread({
                runCatching { BackgroundTasks.track(BackgroundTasks.Kind.AUTOCOMPLETE, t("bg.fields", table.uppercase()), db.displayName) { columnsOf(db, table, source) } }
                SwingUtilities.invokeLater {
                    val same = caret <= editor.document.length && editor.caretPosition == caret &&
                        runCatching { editor.getText(start, word.length) }.getOrNull() == word
                    if (same) insert(template, indent, start, caret)
                }
            }, "template-fields").apply { isDaemon = true }.start()
            return true
        }
        insert(template, indent, start, caret)
        return true
    }

    private fun insert(template: Template, indent: String, start: Int, end: Int) {
        val result = TemplateEngine.indent(TemplateEngine.expand(template, context()), indent)
        editor.replaceRange(result.text, start, end)
        editor.caretPosition = start + result.cursor
        if (result.needsTable) hint(t("tpl.needTable"))
    }

    private enum class Source { TABLE, PROCEDURE }

    /**
     * Чем является имя из буфера: таблицей или представлением (поля), процедурой (выходные параметры) или ничем. Определяется по списку
     * объектов дерева, без обращения к серверу. Пока список не загружен, сверять не с чем, и имя только проверяется на сходство
     * с идентификатором (считается таблицей).
     */
    private fun sourceOf(s: String): Source? {
        if (s.isEmpty()) return null
        val quoted = s.length > 1 && s.startsWith("\"") && s.endsWith("\"")
        val name = if (quoted) s.substring(1, s.length - 1) else s.uppercase()
        val objects = objectsProvider()
            ?: return if (quoted || Regex("[\\p{L}\\p{N}_$]+").matches(s)) Source.TABLE else null
        return when {
            objects.any { it.kind in tableKinds && name in it.names } -> Source.TABLE
            objects.any { it.kind == Kind.PROCEDURES && name in it.names } -> Source.PROCEDURE
            else -> null
        }
    }

    private val tableKinds = setOf(Kind.TABLES, Kind.VIEWS, Kind.SYSTEM_TABLES)

    private fun cached(db: Db, name: String, source: Source) =
        if (source == Source.TABLE) db.cachedFieldInfo(name) != null else db.cachedProcedureOutputs(name) != null

    private fun columnsOf(db: Db, name: String, source: Source): List<String> =
        if (source == Source.TABLE) db.fields(name) else db.procedureOutputs(name)

    private fun context(): TemplateContext {
        val s = SettingsStore.current
        val clipboard = try {
            Toolkit.getDefaultToolkit().systemClipboard.getData(DataFlavor.stringFlavor) as? String ?: ""
        } catch (_: Exception) {
            ""
        }
        val db = dbProvider()
        return TemplateContext(
            clipboard = clipboard.trim().lineSequence().firstOrNull()?.trim() ?: "",
            author = s.author,
            date = LocalDate.now().format(formatter(s.templateDateFormat, "dd.MM.yyyy")),
            time = LocalTime.now().format(formatter(s.templateTimeFormat, "HH:mm:ss")),
            fieldsOf = { name -> sourceOf(name)?.let { src -> db?.let { runCatching { columnsOf(it, name, src) }.getOrNull() } } ?: emptyList() },
        )
    }

    private fun refreshHighlights() {
        val highlighter = editor.highlighter ?: return
        tags.forEach { highlighter.removeHighlight(it) }
        tags.clear()
        val names = SettingsStore.current.templates.filter { it.enabled && it.name.isNotEmpty() }.map { Regex.escape(it.name) }
        val text = editor.text
        if (names.isEmpty() || text.length > 300_000) return
        val regex = Regex("(?<![\\p{L}\\p{N}_$])(${names.joinToString("|")})(?![\\p{L}\\p{N}_$])", RegexOption.IGNORE_CASE)
        try {
            regex.findAll(text).forEach { m -> tags += highlighter.addHighlight(m.range.first, m.range.last + 1, painter) }
        } catch (_: BadLocationException) {
        }
    }
}

/** Проверка форматов `#date` и `#time`: шаблон Java, пример подставляется по текущему моменту. */
object TemplateFormats {
    /** Пример по шаблону [pattern] или null, если шаблон пустой или не подходит (для даты нельзя часы, для времени дату). */
    fun preview(pattern: String, date: Boolean): String? = runCatching {
        require(pattern.isNotBlank())
        val f = DateTimeFormatter.ofPattern(pattern)
        if (date) LocalDate.now().format(f) else LocalTime.now().format(f)
    }.getOrNull()
}
