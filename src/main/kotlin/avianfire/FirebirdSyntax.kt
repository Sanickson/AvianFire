package avianfire

import org.fife.ui.rsyntaxtextarea.AbstractTokenMaker
import org.fife.ui.rsyntaxtextarea.AbstractTokenMakerFactory
import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import org.fife.ui.rsyntaxtextarea.Style
import org.fife.ui.rsyntaxtextarea.SyntaxScheme
import org.fife.ui.rsyntaxtextarea.Token
import org.fife.ui.rsyntaxtextarea.TokenMap
import org.fife.ui.rsyntaxtextarea.TokenMakerFactory
import java.awt.Color
import java.awt.Font
import java.awt.Toolkit
import java.awt.event.KeyEvent
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.text.Segment

/** Подсветка SQL и PSQL Firebird: ключевые слова, типы данных, встроенные функции, комментарии, строки, `:переменные`. */
object FirebirdSyntax {
    const val STYLE = "text/firebird-sql"

    private var registered = false

    @Synchronized
    fun register() {
        if (registered) return
        (TokenMakerFactory.getDefaultInstance() as AbstractTokenMakerFactory).putMapping(STYLE, FirebirdTokenMaker::class.java.name)
        org.fife.ui.rsyntaxtextarea.folding.FoldParserManager.get().addFoldParserMapping(STYLE, FirebirdFolds)
        registered = true
    }

    private val editors: MutableSet<RSyntaxTextArea> = java.util.Collections.newSetFromMap(java.util.WeakHashMap())
    private var listening = false

    /** Только разбор Firebird без цветов из настроек (для окна предпросмотра). */
    fun plain(area: RSyntaxTextArea) {
        register()
        area.syntaxEditingStyle = STYLE
    }

    /** Включает подсветку Firebird с цветами из настроек; при их изменении редактор перекрашивается сразу. */
    fun install(area: RSyntaxTextArea) {
        plain(area)
        area.font = EditorFont.create()
        // Cmd/Ctrl+Enter в редакторе по умолчанию «дополнить слово» и съедает нажатие: до пункта меню «Выполнить / Компилировать» оно не доходит
        area.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx), "avianfire.passToMenu")
        // Cmd/Ctrl+K и +Shift+K в редакторе по умолчанию «следующее/предыдущее вхождение выделенного слова»: съедают «Коммит» и «Откат»
        val mask = Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx
        area.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_K, mask), "avianfire.passToMenu")
        area.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_K, mask or java.awt.event.InputEvent.SHIFT_DOWN_MASK), "avianfire.passToMenu")
        SyntaxColors.apply(area)
        area.addPropertyChangeListener("font") { SyntaxColors.apply(area) }
        editors += area
        if (!listening) {
            listening = true
            SettingsStore.addListener { SwingUtilities.invokeLater { editors.toList().forEach { applyFont(it); SyntaxColors.apply(it) } } }
        }
    }

    /** Шрифт из настроек (и у номеров строк рядом с редактором). */
    private fun applyFont(area: RSyntaxTextArea) {
        val font = EditorFont.create()
        if (area.font != font) area.font = font
        (SwingUtilities.getAncestorOfClass(org.fife.ui.rtextarea.RTextScrollPane::class.java, area) as? org.fife.ui.rtextarea.RTextScrollPane)
            ?.gutter?.lineNumberFont = EditorFont.gutter(font)
    }

    /** Слова последней известной версии: для кода без привязки к базе (форматтер, редакторы без подключения). */
    val keywords: Set<String> get() = FirebirdReference.keywords()
    val dataTypes: Set<String> get() = FirebirdReference.types()
    val functions: Set<String> get() = FirebirdReference.functions()

    private val tokenMaps = java.util.concurrent.ConcurrentHashMap<FbVersion, TokenMap>()

    /** Слова подсветки для версии сервера. Карту общую для всех редакторов нельзя менять после сборки. */
    fun tokenMap(version: FbVersion): TokenMap = tokenMaps.getOrPut(version) {
        val map = TokenMap(true)
        // неключевые слова Firebird (NAME, LEVEL, DATA…) своим цветом: они часто бывают именами полей, форматтер их не трогает
        FirebirdReference.words(WordKind.WORD, version).forEach { map.put(it, Token.RESERVED_WORD_2) }
        FirebirdReference.keywords(version).forEach { map.put(it, Token.RESERVED_WORD) }
        FirebirdReference.types(version).forEach { map.put(it, Token.DATA_TYPE) }
        FirebirdReference.functions(version).forEach { map.put(it, Token.FUNCTION) }
        map
    }
}

/** Группы лексем, для которых в настройках выбирается цвет. */
enum class SyntaxCategory(val tokenTypes: List<Int>) {
    KEYWORD(listOf(Token.RESERVED_WORD)),

    /** Неключевые слова Firebird (NAME, LEVEL, DATA…): могут быть и именами полей, поэтому цвет отдельный. */
    SOFT_KEYWORD(listOf(Token.RESERVED_WORD_2)),
    DATA_TYPE(listOf(Token.DATA_TYPE)),
    FUNCTION(listOf(Token.FUNCTION)),
    VARIABLE(listOf(Token.VARIABLE)),
    COMMENT(listOf(Token.COMMENT_EOL, Token.COMMENT_MULTILINE, Token.COMMENT_DOCUMENTATION, Token.COMMENT_KEYWORD, Token.COMMENT_MARKUP)),
    STRING(listOf(Token.LITERAL_STRING_DOUBLE_QUOTE, Token.LITERAL_CHAR, Token.LITERAL_BACKQUOTE)),
    NUMBER(listOf(Token.LITERAL_NUMBER_DECIMAL_INT, Token.LITERAL_NUMBER_FLOAT, Token.LITERAL_NUMBER_HEXADECIMAL)),
    IDENTIFIER(listOf(Token.IDENTIFIER)),
    OPERATOR(listOf(Token.OPERATOR)),
    SEPARATOR(listOf(Token.SEPARATOR)),

    /** Имя объекта базы (таблица, процедура и т. д.); токен задаётся только в редакторах, подключённых к базе. */
    OBJECT(listOf(Token.ANNOTATION));

    val title: String get() = t("syntax.${name.lowercase()}")
}

/**
 * Цвет и начертание группы лексем. В файле настроек хранится как `RRGGBB`, затем при необходимости `,b`, `,i`, `,u` и `,off`.
 * [enabled] false: группа рисуется обычным текстом; у объектов базы это ещё и «не выделять, двойной щелчок не открывает».
 */
data class SyntaxStyleSpec(val color: Color, val bold: Boolean = false, val italic: Boolean = false, val underline: Boolean = false, val enabled: Boolean = true) {
    fun encode() = String.format("%02X%02X%02X", color.red, color.green, color.blue) +
        (if (bold) ",b" else "") + (if (italic) ",i" else "") + (if (underline) ",u" else "") + (if (!enabled) ",off" else "")

    companion object {
        fun decode(text: String): SyntaxStyleSpec? {
            val parts = text.split(',')
            val rgb = parts.firstOrNull()?.takeIf { it.length == 6 }?.toIntOrNull(16) ?: return null
            return SyntaxStyleSpec(Color(rgb), "b" in parts, "i" in parts, "u" in parts, "off" !in parts)
        }
    }
}

object SyntaxColors {
    /** Свои значения по умолчанию, остальные группы берутся из стандартной схемы редактора. */
    private val own = mapOf(
        SyntaxCategory.KEYWORD to SyntaxStyleSpec(Color(0x0000FF)),
        SyntaxCategory.SOFT_KEYWORD to SyntaxStyleSpec(Color(0x7B5FC4)),
        SyntaxCategory.VARIABLE to SyntaxStyleSpec(Color(0x999900)),
        SyntaxCategory.OBJECT to SyntaxStyleSpec(Color(0x2E7D32), bold = true, underline = true),
    )

    fun default(category: SyntaxCategory): SyntaxStyleSpec {
        own[category]?.let { return it }
        val style = SyntaxScheme(true).getStyle(category.tokenTypes.first())
        val font = style?.font
        return SyntaxStyleSpec(style?.foreground ?: Color.BLACK, font?.isBold == true, font?.isItalic == true)
    }

    fun spec(category: SyntaxCategory, overrides: Map<String, String> = SettingsStore.current.syntaxColors): SyntaxStyleSpec =
        overrides[category.name]?.let { SyntaxStyleSpec.decode(it) } ?: default(category)

    fun apply(area: RSyntaxTextArea, overrides: Map<String, String> = SettingsStore.current.syntaxColors) {
        area.currentLineHighlightColor = DefaultEditorColors.parse(SettingsStore.current.currentLineColor, DefaultEditorColors.CURRENT_LINE)
        val scheme = area.syntaxScheme.clone() as SyntaxScheme
        for (category in SyntaxCategory.values()) {
            val spec = spec(category, overrides)
            // выключенная группа: обычный текст, без цвета и начертания
            val flags = if (!spec.enabled) 0 else (if (spec.bold) Font.BOLD else 0) or (if (spec.italic) Font.ITALIC else 0)
            val color = if (spec.enabled) spec.color else area.foreground
            for (type in category.tokenTypes) {
                val base = scheme.getStyle(type) ?: Style()
                scheme.setStyle(type, Style(color, base.background, if (flags != 0) area.font.deriveFont(flags) else null, spec.enabled && spec.underline))
            }
        }
        area.syntaxScheme = scheme
    }
}

/** Разбор строки для подсветки (по образцу пользовательских TokenMaker RSyntaxTextArea). */
class FirebirdTokenMaker : AbstractTokenMaker() {
    // Вызывается из конструктора базового класса, поэтому полей этого класса ещё нет.
    override fun getWordsToHighlight(): TokenMap = FirebirdSyntax.tokenMap(FbVersion.LATEST)

    /** Версия сервера базы, к которой привязан редактор; слова новее неё не подсвечиваются. Вычисляется при разборе каждой строки. */
    @Volatile
    var version: () -> FbVersion = { FbVersion.LATEST }

    override fun getMarkOccurrencesOfTokenType(type: Int) = type == Token.IDENTIFIER

    /** Признак «это имя объекта базы» для слова (в верхнем регистре, для имён в кавычках как есть); по умолчанию нет. */
    @Volatile
    var isObject: (String) -> Boolean = { false }

    /** Признак «это переменная или параметр, объявленные в тексте» для слова без двоеточия (в верхнем регистре); по умолчанию нет. */
    @Volatile
    var isVariable: (String) -> Boolean = { false }

    /**
     * Объявлена ли переменная, на которую ссылаются как `:имя` (в верхнем регистре). Если объявления неизвестны (запрос в SQL-редакторе:
     * `:параметр`), должно возвращать true. Необъявленное `:имя` красится как обычное слово.
     */
    @Volatile
    var isDeclared: (String) -> Boolean = { true }

    /** Простой текст (сообщение об ошибке): без цвета ключевых слов, подсвечиваются только имена объектов, в том числе в одинарных кавычках. */
    @Volatile
    var plain = false

    override fun getLineCommentStartAndEnd(languageIndex: Int): Array<String> = arrayOf("--", "")

    override fun getTokenList(text: Segment, initialTokenType: Int, startOffset: Int): Token {
        resetTokenList()
        val array = text.array
        val offset = text.offset
        val end = offset + text.count
        val shift = startOffset - offset
        var i = offset

        fun add(from: Int, to: Int, type: Int) = addToken(text, from, to, type, shift + from)

        // продолжение многострочного комментария или строки с предыдущей строки
        if (initialTokenType == Token.COMMENT_MULTILINE) {
            var j = i
            while (j < end - 1 && !(array[j] == '*' && array[j + 1] == '/')) j++
            if (j >= end - 1) { add(i, end - 1, Token.COMMENT_MULTILINE); return firstToken }
            add(i, j + 1, Token.COMMENT_MULTILINE)
            i = j + 2
        } else if (initialTokenType == Token.LITERAL_STRING_DOUBLE_QUOTE) {
            var j = i
            var closed = false
            while (j < end) {
                if (array[j] == '\'') { if (j + 1 < end && array[j + 1] == '\'') j += 2 else { closed = true; break } } else j++
            }
            if (!closed) { add(i, end - 1, Token.LITERAL_STRING_DOUBLE_QUOTE); return firstToken }
            add(i, j, Token.LITERAL_STRING_DOUBLE_QUOTE)
            i = j + 1
        }

        while (i < end) {
            val c = array[i]
            when {
                c == ' ' || c == '\t' -> {
                    var j = i
                    while (j < end && (array[j] == ' ' || array[j] == '\t')) j++
                    add(i, j - 1, Token.WHITESPACE)
                    i = j
                }
                c == '-' && i + 1 < end && array[i + 1] == '-' -> {
                    add(i, end - 1, Token.COMMENT_EOL)
                    i = end
                }
                c == '/' && i + 1 < end && array[i + 1] == '*' -> {
                    var j = i + 2
                    while (j < end - 1 && !(array[j] == '*' && array[j + 1] == '/')) j++
                    if (j >= end - 1) { add(i, end - 1, Token.COMMENT_MULTILINE); return firstToken }
                    add(i, j + 1, Token.COMMENT_MULTILINE)
                    i = j + 2
                }
                c == '\'' -> {
                    var j = i + 1
                    var closed = false
                    while (j < end) {
                        if (array[j] == '\'') { if (j + 1 < end && array[j + 1] == '\'') j += 2 else { closed = true; break } } else j++
                    }
                    if (!closed) { add(i, end - 1, Token.LITERAL_STRING_DOUBLE_QUOTE); return firstToken }
                    // в сообщении об ошибке имя объекта часто стоит в одинарных кавычках: `At procedure 'NAME'`
                    val quoted = if (plain) String(array, i + 1, (j - i - 1).coerceAtLeast(0)) else ""
                    add(i, j, if (plain && quoted.isNotEmpty() && isObject(quoted.uppercase())) Token.ANNOTATION else Token.LITERAL_STRING_DOUBLE_QUOTE)
                    i = j + 1
                }
                c == '"' -> {
                    var j = i + 1
                    while (j < end && array[j] != '"') j++
                    val last = if (j < end) j else end - 1
                    val quotedName = String(array, i + 1, (last - i - (if (j < end) 1 else 0)).coerceAtLeast(0))
                    add(i, last, if (j < end && isObject(quotedName)) Token.ANNOTATION else Token.IDENTIFIER)
                    i = last + 1
                }
                c.isDigit() -> {
                    var j = i
                    while (j < end && (array[j].isDigit() || array[j] == '.')) j++
                    add(i, j - 1, if (array.copyOfRange(i, j).contains('.')) Token.LITERAL_NUMBER_FLOAT else Token.LITERAL_NUMBER_DECIMAL_INT)
                    i = j
                }
                c == ':' && i + 1 < end && (array[i + 1].isLetter() || array[i + 1] == '_') -> {
                    var j = i + 1
                    while (j < end && (array[j].isLetterOrDigit() || array[j] == '_' || array[j] == '$')) j++
                    add(i, j - 1, if (plain || isDeclared(String(array, i + 1, j - i - 1).uppercase())) Token.VARIABLE else Token.IDENTIFIER)
                    i = j
                }
                c.isLetter() || c == '_' || c == '$' -> {
                    var j = i
                    while (j < end && (array[j].isLetterOrDigit() || array[j] == '_' || array[j] == '$')) j++
                    val v = version()
                    var type = if (plain) -1 else FirebirdSyntax.tokenMap(v).get(text, i, j - 1)
                    // LEFT, RIGHT и подобные: и ключевое слово (LEFT JOIN), и функция (LEFT(s, n)); функция только перед скобкой
                    if (type == Token.FUNCTION && String(array, i, j - i).lowercase() in FirebirdReference.keywords(v)) {
                        var k = j
                        while (k < end && (array[k] == ' ' || array[k] == '\t')) k++
                        if (!(k < end && array[k] == '(')) type = Token.RESERVED_WORD
                    }
                    val isLinked = type <= -1 && !(i > offset && array[i - 1] == '.') && isObject(String(array, i, j - i).uppercase())
                    // слово без другой подсветки и без точки перед ним: может быть объявленной переменной или параметром
                    val isVar = type <= -1 && !isLinked && !(i > offset && array[i - 1] == '.') && isVariable(String(array, i, j - i).uppercase())
                    add(i, j - 1, if (type > -1) type else if (isLinked) Token.ANNOTATION else if (isVar) Token.VARIABLE else Token.IDENTIFIER)
                    i = j
                }
                c in "(),;." -> { add(i, i, Token.SEPARATOR); i++ }
                c in "=<>+-*/|%!^&~?" -> { add(i, i, Token.OPERATOR); i++ }
                else -> { add(i, i, Token.IDENTIFIER); i++ }
            }
        }
        addNullToken()
        return firstToken
    }
}
