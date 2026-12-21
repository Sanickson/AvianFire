package avianfire

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.FlowLayout
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane

/**
 * Текст только для чтения с подсветкой имён объектов базы (как в редакторах кода, цвет в настройках подсветки): двойной щелчок по
 * имени открывает объект. Для сообщений об ошибках и подробностей истории; ключевые слова не окрашиваются, имена в кавычках
 * (`At procedure 'NAME'`, `"FK_NAME"`) тоже находятся.
 */
class ObjectTextArea private constructor(private val ref: Ref) :
    CodeEditor(5, 60, EditorContext({ ref.categories() }, { kind, name -> ref.go(kind, name) }), editable = false, plain = true) {
    /**
     * [openAt] (если задан): объект, у которого в тексте есть место ошибки (`At procedure 'NAME' line: 4, col: 2`), открывается сразу
     * на этой строке; имя подпрограммы (`At sub function 'NAME' line: …`) тоже ссылка: открывается процедура, в которую она входит, на
     * строке ошибки внутри подпрограммы. Для остальных объектов вызывается [open].
     */
    constructor(objects: () -> List<CategoryData>?, open: (Kind, String) -> Unit, openAt: ((Kind, String, Int, Int) -> Unit)? = null) : this(Ref(objects, open, openAt))

    init { ref.area = this }

    class Ref(private val objects: () -> List<CategoryData>?, val open: (Kind, String) -> Unit, val openAt: ((Kind, String, Int, Int) -> Unit)?) {
        var area: ObjectTextArea? = null
        private var subs: List<Pair<Kind, String>> = emptyList()
        private var base: List<CategoryData>? = null
        private var merged: List<CategoryData>? = null

        /** Новый текст: имена подпрограмм из него добавляются к спискам процедур и функций, чтобы подсвечиваться и открываться. */
        fun textChanged(text: String) {
            subs = if (openAt == null) emptyList() else subRoutines(text)
            merged = null
        }

        /** Объекты базы и имена подпрограмм из текста; список один и тот же, пока не сменился текст или список базы (подсветка сверяет его по ссылке). */
        fun categories(): List<CategoryData>? {
            val real = objects() ?: return null
            if (subs.isEmpty()) return real
            if (real !== base || merged == null) {
                base = real
                merged = real.map { c -> val extra = subs.filter { it.first == c.kind }.map { it.second }; if (extra.isEmpty()) c else CategoryData(c.kind, c.names + extra) }
            }
            return merged
        }

        fun go(kind: Kind, name: String) {
            val at = openAt
            val text = area?.text
            if (at == null || text == null) { open(kind, name); return }
            subTarget(text, name)?.let { (k, parent, line, col) -> at(k, parent, line, col); return }
            val where = position(text, name)
            if (where != null) at(kind, name, where.first, where.second) else open(kind, name)
        }

        data class Target(val kind: Kind, val routine: String, val line: Int, val col: Int)

        companion object {
            private const val PLACE = """line:\s*(\d+),\s*col:\s*(\d+)"""
            private val subEntry = Regex("""At sub (procedure|function)\s+'([^']+)'\s+$PLACE""", RegexOption.IGNORE_CASE)
            private val topEntry = Regex("""At (?!sub )(procedure|function|trigger)\s+'([^']+)'\s+$PLACE""", RegexOption.IGNORE_CASE)

            private fun kindOf(word: String) = when (word.lowercase()) { "procedure" -> Kind.PROCEDURES; "function" -> Kind.INTERNAL_FUNCTIONS; else -> Kind.TRIGGERS }

            /** Первое (самое внутреннее) место в тексте ошибки: `At [sub] procedure|function|trigger 'NAME' line: …`; null, если мест нет. */
            fun firstPlace(text: String): Pair<Kind, String>? {
                val sub = subEntry.find(text); val top = topEntry.find(text)
                val m = listOfNotNull(sub, top).minByOrNull { it.range.first } ?: return null
                return kindOf(m.groupValues[1]) to m.groupValues[2]
            }

            /** Подпрограммы, названные в тексте ошибки. */
            fun subRoutines(text: String): List<Pair<Kind, String>> =
                subEntry.findAll(text).map { kindOf(it.groupValues[1]) to it.groupValues[2] }.distinct().toList()

            /** Строка и колонка в `At procedure|function|trigger 'NAME' line: L, col: C`; null, если для имени места нет. */
            fun position(text: String, name: String): Pair<Int, Int>? {
                val m = topEntry.findAll(text).firstOrNull { it.groupValues[2].equals(name, ignoreCase = true) } ?: return null
                return m.groupValues[3].toInt() to m.groupValues[4].toInt()
            }

            /**
             * Подпрограмма [name] из записи `At sub …`: куда её открывать. Родитель это первая следующая за ней запись объекта базы
             * (подпрограммы в подпрограммах пропускаются); номера строк у всех записей от начала оператора `CREATE` родителя.
             */
            fun subTarget(text: String, name: String): Target? {
                val sub = subEntry.findAll(text).firstOrNull { it.groupValues[2].equals(name, ignoreCase = true) } ?: return null
                val parent = topEntry.find(text, sub.range.last + 1) ?: return null
                return Target(kindOf(parent.groupValues[1]), parent.groupValues[2], sub.groupValues[3].toInt(), sub.groupValues[4].toInt())
            }
        }
    }

    init {
        lineWrap = true
        wrapStyleWord = true
        highlightCurrentLine = false
    }

    /** Первое место ошибки в тексте (объект и подпрограмма), к которому можно перейти; null, если мест нет или переход не задан. */
    fun firstPlace(): Pair<Kind, String>? = if (ref.openAt == null) null else Ref.firstPlace(text)

    /** Открывает объект на месте ошибки из текста (как двойной щелчок по его имени). */
    fun goTo(kind: Kind, name: String) = ref.go(kind, name)

    fun setContent(text: String) {
        ref.textChanged(text)
        this.text = text
        discardAllEdits()
        caretPosition = 0
    }
}

/**
 * Панель ошибки внизу вкладки вместо модального окна: текст с подсветкой объектов базы (двойной щелчок открывает объект),
 * кнопки «Копировать» и «Закрыть». Скрыта, пока ошибки нет; новая ошибка заменяет прежнюю.
 */
class ErrorPanel(
    objects: () -> List<CategoryData>?, open: (Kind, String) -> Unit,
    titleKey: String = "error.title", titleColor: Color = Color(0xC62828), copyTip: String = "copy.error",
    openAt: ((Kind, String, Int, Int) -> Unit)? = null,
) : JPanel(BorderLayout()) {
    private val area = ObjectTextArea(objects, open, openAt)
    private val scroll = JScrollPane(area)
    private var structured = true
    private var partsText = ""
    private var fullText: String? = null
    private val viewToggle = javax.swing.JToggleButton(Icons.action("lazy"), true).apply {
        toolTipText = t("error.structured.tip"); isFocusable = false; isVisible = false
        putClientProperty(com.formdev.flatlaf.FlatClientProperties.BUTTON_TYPE, com.formdev.flatlaf.FlatClientProperties.BUTTON_TYPE_TOOLBAR_BUTTON)
        addActionListener { structured = isSelected; render() }
    }
    private val title = JLabel(t(titleKey)).apply { foreground = titleColor; font = font.deriveFont(Font.BOLD) }
    /** goTo выведен самой панелью из текста ошибки (`At procedure 'X' line: …`), а не задан владельцем: при новой ошибке пересчитывается. */
    private var autoGo = false
    private val plainTitleFont = title.font
    private val linkTitleFont = plainTitleFont.deriveFont(mapOf(java.awt.font.TextAttribute.UNDERLINE to java.awt.font.TextAttribute.UNDERLINE_ON))
    /**
     * Переход к месту ошибки: пока действие задано, заголовок («Ошибка») выглядит ссылкой (подчёркнут, рука) и по щелчку выполняет его.
     * Сбрасывается вместе с текстом ошибки.
     */
    var goTo: (() -> Unit)? = null
        set(value) {
            field = value
            autoGo = false
            title.font = if (value != null) linkTitleFont else plainTitleFont
            title.cursor = if (value != null) java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR) else java.awt.Cursor.getDefaultCursor()
            title.toolTipText = if (value != null) t("error.goto") else null
        }


    /** Высота, которую пользователь задал, потянув верхнюю границу; пока null, высота считается по тексту. */
    private var userHeight: Int? = null

    init {
        isVisible = false
        // небольшой зазор сверху (за него панель тянется мышью), рамка рисуется вокруг самого текста, как у поля ввода
        border = BorderFactory.createEmptyBorder(1, 0, 0, 0)
        // Верхняя граница панели тянется мышью вверх и вниз (как разделитель).
        val grip = object : java.awt.event.MouseAdapter() {
            private var startY = 0
            private var startHeight = 0
            private fun onEdge(e: java.awt.event.MouseEvent) = e.y <= 5
            override fun mouseMoved(e: java.awt.event.MouseEvent) {
                cursor = if (onEdge(e)) java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.N_RESIZE_CURSOR) else java.awt.Cursor.getDefaultCursor()
            }
            override fun mousePressed(e: java.awt.event.MouseEvent) { startY = e.yOnScreen; startHeight = height }
            override fun mouseDragged(e: java.awt.event.MouseEvent) {
                if (cursor.type != java.awt.Cursor.N_RESIZE_CURSOR) return
                val limit = (javax.swing.SwingUtilities.getWindowAncestor(this@ErrorPanel)?.height ?: 800) - 250
                val h = (startHeight + startY - e.yOnScreen).coerceIn(60, limit.coerceAtLeast(60))
                userHeight = h
                preferredSize = Dimension(10, h)
                parent?.revalidate()
            }
        }
        addMouseListener(grip)
        addMouseMotionListener(grip)
        title.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) { if (javax.swing.SwingUtilities.isLeftMouseButton(e)) goTo?.invoke() }
        })
        val buttons = JPanel(FlowLayout(FlowLayout.RIGHT, 4, 0)).apply {
            isOpaque = false
            add(viewToggle)
            add(Ui.iconButton("copy", t(copyTip), null) { Ui.copyToClipboard(area.text) })
            add(javax.swing.JSeparator(javax.swing.SwingConstants.VERTICAL).apply { preferredSize = Dimension(2, 20) })
            add(Ui.iconButton("close", t("common.close"), null) { clear() })
        }
        add(JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(1, 8, 3, 4)
            // слово «Ошибка» по центру высоты строки с кнопками
            add(JPanel(BorderLayout()).apply { isOpaque = false; add(title, BorderLayout.CENTER) }, BorderLayout.WEST)
            add(buttons, BorderLayout.EAST)
        }, BorderLayout.NORTH)
        scroll.border = BorderFactory.createLineBorder(javax.swing.UIManager.getColor("Component.borderColor") ?: Color.LIGHT_GRAY)
        area.margin = java.awt.Insets(2, 8, 2, 8)
        add(scroll, BorderLayout.CENTER)
    }

    /** Текст показанной ошибки (пусто, если панель скрыта). */
    val shown: String get() = if (isVisible) area.text else ""

    /** [text] по частям; [full] (если есть) то же целиком, переключается кнопкой в шапке панели. */
    fun show(text: String, full: String? = null) {
        partsText = text
        fullText = full?.takeIf { it != text }
        viewToggle.isVisible = fullText != null
        render()
        // место ошибки в самом тексте (ошибка выполнения: `At procedure 'X' line: 17, col: 2`): «Ошибка» ведёт туда, если владелец
        // не задал своего перехода
        if (goTo == null || autoGo) {
            val place = area.firstPlace()
            goTo = place?.let { (kind, name) -> { area.goTo(kind, name) } }
            autoGo = place != null
        }
        // высота по числу строк (по большему из двух видов, чтобы при переключении не менялась), но не меньше и не больше разумного
        val lines = maxOf(text.lineSequence().count(), (fullText ?: "").lineSequence().count()).coerceAtLeast(1)
        preferredSize = Dimension(10, userHeight ?: (40 + lines * 18).coerceIn(100, 244))
        isVisible = true
        revalidate()
        repaint()
    }

    private fun render() {
        val text = if (structured || fullText == null) partsText else fullText!!
        area.setContent(text)
        revalidate()
    }

    /** Началось действие: показанный текст ошибки стирается (панель остаётся, пока действие не закончится). */
    fun reset() {
        goTo = null
        if (isVisible) area.setContent("")
    }

    /** Действие выполнено без ошибки: панель закрывается, текст стёрт. */
    fun clear() {
        goTo = null
        area.setContent("")
        if (!isVisible) return
        isVisible = false
        revalidate()
        repaint()
    }
}
