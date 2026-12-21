package avianfire

import java.awt.Color
import java.awt.Point
import java.util.concurrent.Executors
import javax.swing.BorderFactory
import javax.swing.JLabel
import javax.swing.Popup
import javax.swing.PopupFactory
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.text.JTextComponent
import javax.swing.text.Position

/**
 * Подсказка над строкой, которая всплывает при вводе `(`:
 * - встроенные функции: подсказки при вводе нет (параметры у них идут не через запятые: `FROM`, `FOR`, `PLACING`); справка по F1 или Cmd+J (Ctrl+J)
 *   закрепляется окном с описанием ([FunctionDocs]) и остаётся, пока курсор в имени или скобках функции;
 * - после имени хранимой процедуры или функции базы и локальной подпрограммы: входные параметры с типами, текущий (по числу запятых) выделен цветом;
 * - в `VALUES (…)` оператора `INSERT INTO таблица (поля) VALUES`: список полей, текущее выделено цветом, под ним его тип и описание.
 * Подсказка показывается не только при вводе `(`, но и всякий раз, когда курсор оказывается внутри скобок такого вызова (щелчок, стрелки); во вложенном
 * вызове это внутренний, после выхода из него снова внешний. После Esc подсказка для этого вызова не возвращается, пока курсор не выйдет из его скобок.
 * Закрывается по Esc, когда курсор выходит за скобки (до `(` или после закрывающей `)`), при потере фокуса и если вызов исчез из текста.
 */
class ParamHint(
    private val editor: JTextComponent,
    private val version: () -> FbVersion,
    private val db: () -> Db? = { null },
    private val objects: () -> List<CategoryData>? = { null },
    private val localRoutines: () -> List<Pair<String, String>> = { emptyList() },
    /** Встроенная функция под точкой редактора и смещение её имени (для описания при наведении). */
    private val docAt: (Point) -> Pair<FunctionDoc, Int>? = { null },
    /** Справка по переменной или параметру с этим именем (задаёт владелец редактора). */
    private val variableInfo: (String) -> CodeEditor.VariableHelp? = { null },
    /** Перейти к описанию переменной или параметра. */
    private val goToDeclaration: (String) -> Unit = {},
) {
    /** Содержимое подсказки: HTML для текущего (по счёту) параметра; у подсказки без списка параметров номер не нужен. */
    /** [caption] с [icon] стоит над текстом подсказки: что это за объект (локальная функция, хранимая процедура). */
    private class Model(val caption: String? = null, val icon: javax.swing.Icon? = null, val html: (Int) -> String)

    private var popup: Popup? = null
    private var open: Position? = null
    private var model: Model? = null
    private var shownActive = -1
    private var generation = 0

    /** Вызов, подсказку которого закрыли по Esc: пока курсор в его скобках, она не открывается снова. */
    private var dismissed: Position? = null

    /** Автоматический показ при входе курсора в скобки только в редакторе с фокусом (иначе подсказка появлялась бы при программной установке курсора, например при восстановлении вкладок); для проверок отключается. */
    internal var requireFocus = true
    private val loader = Executors.newSingleThreadExecutor { r -> Thread(r, "param-hint").apply { isDaemon = true } }

    init {
        editor.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) {
                if (e.length == 1 && runCatching { editor.document.getText(e.offset, 1) }.getOrNull() == "(") {
                    // после вставки курсор ещё не сдвинут: подсказка показывается, когда текст уже изменён
                    SwingUtilities.invokeLater { start(e.offset) }
                } else check()
            }
            override fun removeUpdate(e: DocumentEvent) = check()
            override fun changedUpdate(e: DocumentEvent) {}
        })
        editor.addCaretListener { checkPinned(); onCaret() }
        editor.addMouseMotionListener(object : java.awt.event.MouseMotionAdapter() {
            override fun mouseMoved(e: java.awt.event.MouseEvent) = hover(e.point)
        })
        editor.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseExited(e: java.awt.event.MouseEvent) = hideHover()
            override fun mousePressed(e: java.awt.event.MouseEvent) = hideHover()
        })
        editor.addFocusListener(object : java.awt.event.FocusAdapter() { override fun focusLost(e: java.awt.event.FocusEvent) { hide(); hidePinned(); hideHover() } })
        editor.addKeyListener(object : java.awt.event.KeyAdapter() {
            override fun keyPressed(e: java.awt.event.KeyEvent) {
                hideHover()
                if (e.keyCode == java.awt.event.KeyEvent.VK_ESCAPE) {
                    val shown = open?.offset
                    hide()
                    hidePinned()
                    dismissed = shown?.let { editor.document.createPosition(it) }
                }
                val mask = java.awt.Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx
                if ((e.keyCode == java.awt.event.KeyEvent.VK_F1 && e.modifiersEx == 0) || (e.keyCode == java.awt.event.KeyEvent.VK_J && e.modifiersEx == mask)) {
                    e.consume()
                    showHelp()
                }
            }
        })
        editor.addHierarchyListener {
            attachViewport()
            if (!editor.isShowing) hide()
        }
        attachViewport()
    }

    // --- положение окон при прокрутке ---

    private var viewport: javax.swing.JViewport? = null
    private val viewportListener = javax.swing.event.ChangeListener { followScroll() }

    /** Подсказка стоит у строки текста (экранные координаты), а текст прокручивается позже, чем сдвигается курсор: за прокруткой окно надо переставлять. */
    private fun attachViewport() {
        val vp = SwingUtilities.getAncestorOfClass(javax.swing.JViewport::class.java, editor) as? javax.swing.JViewport
        if (vp === viewport) return
        viewport?.removeChangeListener(viewportListener)
        viewport = vp
        vp?.addChangeListener(viewportListener)
    }

    /** Строка вызова на виду: окно переставляется к ней; строка ушла за край окна редактора: окно прячется, вернётся вместе со строкой. */
    private fun followScroll() {
        hideHover()
        open?.let { p ->
            val r = runCatching { editor.modelToView2D(p.offset).bounds }.getOrNull()
            val visibleLine = r != null && editor.visibleRect.intersects(r)
            if (!visibleLine) { popup?.hide(); popup = null } else if (model != null) render(p.offset)
        }
        repinned()
    }

    /** Показана ли подсказка (для автоматических проверок). */
    val visible: Boolean get() = popup != null

    /** Текст показанной подсказки (для автоматических проверок). */
    var shownHtml: String = ""
        private set

    /** Подпись над подсказкой («Локальная функция»); пусто, если её нет (для автоматических проверок). */
    var shownCaption: String = ""
        private set

    private fun start(parenOffset: Int) {
        if (!editor.isShowing || parenOffset >= editor.document.length) return
        val text = editor.text
        if (text.getOrNull(parenOffset) != '(') return
        hide()
        val gen = ++generation
        val name = identifierBefore(text, parenOffset)
        if (name != null && isDeclaration(text, name)) return

        // 1. локальная подпрограмма, 2. хранимая процедура или функция, 3. встроенная функция, 4. VALUES после INSERT INTO t (поля)
        if (name != null) {
            localRoutines().firstOrNull { it.first.equals(name.plain, ignoreCase = true) }?.let { return begin(parenOffset, localModel(it.first, it.second)) }
            storedKind(name)?.let { kind -> return loadRoutine(gen, parenOffset, kind, name.plain) }
        }
        valuesContext(text, parenOffset)?.let { (table, fields) -> begin(parenOffset, valuesModel(table, fields)) }
    }

    private fun storedKind(name: Ident): Kind? {
        val categories = objects().orEmpty()
        fun has(kind: Kind) = categories.firstOrNull { it.kind == kind }?.names?.any { it == name.plain } == true
        return listOf(Kind.PROCEDURES, Kind.INTERNAL_FUNCTIONS).firstOrNull { has(it) }
    }

    /** Читает параметры в фоне (сервер может быть далеко) и показывает подсказку, если курсор всё ещё в этом вызове. */
    private fun loadRoutine(gen: Int, parenOffset: Int, kind: Kind, name: String) {
        val d = db() ?: return
        val cached = d.cachedRoutineInfo(kind, name)
        if (cached != null) return routineModel(cached)?.let { begin(parenOffset, it) } ?: Unit
        val pos = editor.document.createPosition(parenOffset)
        loader.execute {
            val info = runCatching { BackgroundTasks.track(BackgroundTasks.Kind.AUTOCOMPLETE, t("bg.routine", name.uppercase()), d.displayName) { d.routineInfo(kind, name) } }.getOrNull() ?: return@execute
            SwingUtilities.invokeLater {
                if (gen != generation || popup != null) return@invokeLater
                val offset = pos.offset
                if (editor.text.getOrNull(offset) != '(' || editor.caretPosition <= offset) return@invokeLater
                routineModel(info)?.let { begin(offset, it) }
            }
        }
    }

    private fun begin(parenOffset: Int, m: Model) {
        open = editor.document.createPosition(parenOffset)
        model = m
        shownActive = activeIndex(editor.text, parenOffset, editor.caretPosition)
        render(parenOffset)
    }

    /** Экран, на котором стоит редактор: подсказка с длинным списком (например, выходные параметры) не должна уходить за его правый край. */
    private fun screenRight(): Int = (editor.graphicsConfiguration?.bounds ?: java.awt.Rectangle(0, 0, 1280, 800)).let { it.x + it.width }

    /** Содержимое шире экрана переносится по словам: HTML оборачивается блоком заданной ширины. */
    private fun fitWidth(label: JLabel, x: Int): JLabel {
        val room = screenRight() - x - 24
        val max = room.coerceAtLeast(360).coerceAtMost(900)
        if (label.preferredSize.width + 14 <= max) return label
        val html = label.text
        val wrapped = html.replaceFirst("<html>", "<html><div style='width:${max - 20}px'>").replace("</html>", "</div></html>")
        return label.apply { text = wrapped }
    }

    /** Левый край окна: сдвигается влево, если окно не помещается правее. */
    private fun fitX(x: Int, width: Int): Int = minOf(x, screenRight() - width - 4).coerceAtLeast(0)

    private fun render(parenOffset: Int) {
        val m = model ?: return
        popup?.hide()
        shownHtml = m.html(shownActive.coerceAtLeast(0))
        shownCaption = m.caption.orEmpty()
        val r = runCatching { editor.modelToView2D(parenOffset).bounds }.getOrNull() ?: return
        val at = Point(r.x, r.y)
        SwingUtilities.convertPointToScreen(at, editor)
        val text = fitWidth(JLabel(shownHtml).apply { foreground = Color.BLACK }, at.x)
        val label = javax.swing.JPanel(java.awt.BorderLayout(0, 2)).apply {
            isOpaque = true
            background = Color(0xFFFFE1)
            border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(Color(0x999999)), BorderFactory.createEmptyBorder(4, 6, 4, 6))
            if (m.caption != null) add(JLabel(m.caption, m.icon, javax.swing.SwingConstants.LEADING).apply { foreground = Color(0x555555); iconTextGap = 6 }, java.awt.BorderLayout.NORTH)
            add(text, java.awt.BorderLayout.CENTER)
        }
        val size = label.preferredSize
        // над строкой, чтобы не закрывать список автодополнения под курсором; не хватает места сверху: под строкой
        val y = if (at.y - size.height - 4 >= 0) at.y - size.height - 4 else at.y + r.height + 4
        popup = PopupFactory.getSharedInstance().getPopup(editor, label, fitX(at.x, size.width), y).also { it.show() }
    }

    /** Курсор сдвинулся: подсказка нужна для ближайшего снаружи вызова, к которому она есть (остальное, например скобки арифметики, пропускается). */
    private fun onCaret() {
        // пока открыта закреплённая справка, подсказка параметров не показывается; вернётся, когда справка закроется, а курсор ещё в скобках вызова
        if (pinned != null) return
        if (!editor.isShowing || (requireFocus && !editor.hasFocus())) return check()
        val text = editor.text
        val caret = editor.caretPosition
        val target = enclosingCalls(text, caret).firstOrNull { resolvable(text, it) }
        if (target == null) {
            dismissed = null
            return hide()
        }
        if (dismissed?.offset != target) dismissed = null
        when {
            dismissed != null -> {}
            open?.offset == target -> check()
            else -> start(target)
        }
    }

    /** Открытые скобки, внутри которых стоит курсор, от внутренней к внешней (в пределах оператора, но не дальше 20 000 знаков назад). */
    private fun enclosingCalls(text: String, caret: Int): List<Int> {
        val from = maxOf(statementStart(text, caret), caret - 20_000, 0)
        val stack = ArrayList<Int>()
        var i = from
        val stop = caret.coerceAtMost(text.length)
        while (i < stop) {
            val c = text[i]
            when {
                c == '\'' || c == '"' -> { i = skipQuoted(text, i); continue }
                c == '-' && text.startsWith("--", i) -> { i = skipLine(text, i); continue }
                c == '/' && text.startsWith("/*", i) -> { i = skipBlockComment(text, i); continue }
                c == '(' -> stack.add(i)
                c == ')' -> if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
            }
            i++
        }
        return stack.asReversed()
    }

    /** Есть ли подсказка для вызова, `(` которого в [paren]: известная подпрограмма, встроенная функция или `VALUES` со списком полей. */
    private fun resolvable(text: String, paren: Int): Boolean {
        val name = identifierBefore(text, paren)
        if (name != null && isDeclaration(text, name)) return false
        if (name != null) {
            if (localRoutines().any { it.first.equals(name.plain, ignoreCase = true) } || storedKind(name) != null) return true
        }
        return valuesContext(text, paren) != null
    }

    /** Подсказка остаётся, пока курсор внутри скобок вызова; при переходе к другому параметру выделение переносится. */
    // --- справка по F1 / Cmd+J

    private var pinned: Popup? = null

    /** Показана ли закреплённая справка (для автоматических проверок). */
    val helpVisible: Boolean get() = pinned != null
    private var pinnedStart: Position? = null
    private var pinnedParen: Position? = null

    /**
     * Справка по месту курсора. Подпрограмма (локальная или хранимая): снова открывается подсказка с параметрами, которую закрыли Esc.
     * Встроенная функция: окно с описанием закрепляется и остаётся, пока курсор в её имени или скобках; закрывается крестиком, Esc или
     * когда курсор вышел.
     */
    internal fun showHelp() {
        val text = editor.text
        val caret = editor.caretPosition
        // курсор на имени переменной или параметра: тип и переход к описанию
        wordAt(text, caret)?.let { (s, e) ->
            var after = e
            while (after < text.length && text[after].isWhitespace()) after++
            val word = text.substring(s, e)
            if (text.getOrNull(after) != '(' && variableInfo(word) != null) return showVariable(word, s)
        }
        // ближайший вызов вокруг курсора, для которого есть справка, иначе имя, на котором стоит курсор
        var paren = enclosingCalls(text, caret).firstOrNull { p -> identifierBefore(text, p)?.let { helpable(it) } == true }
        var name = paren?.let { identifierBefore(text, it) }
        if (paren == null) {
            val word = wordAt(text, caret) ?: return
            var after = word.second
            while (after < text.length && text[after].isWhitespace()) after++
            val ident = Ident(text.substring(word.first, word.second).uppercase(), word.first)
            if (!helpable(ident)) return
            name = ident
            paren = if (text.getOrNull(after) == '(') after else null
        }
        val n = name ?: return
        if (localRoutines().any { it.first.equals(n.plain, ignoreCase = true) } || storedKind(n) != null) {
            dismissed = null
            hidePinned()
            val at = paren ?: return
            start(at)
            return
        }
        val doc = FunctionDocs.find(n.plain) ?: return
        showPinned(doc, n.start, paren)
    }

    /** Справка по переменной или параметру: роль, как объявлен тип и какой он на самом деле (домен и `TYPE OF` раскрываются), стрелка к описанию. */
    private fun showVariable(word: String, start: Int) {
        val info = variableInfo(word) ?: return
        val real = realType(info.declared) { SwingUtilities.invokeLater { if (pinned != null && pinnedStart?.offset == start) showVariable(word, start) } }
        val esc = { s: String -> s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;") }
        val html = buildString {
            append("<html><body><b>").append(esc(info.name)).append("</b> — ").append(esc(info.role))
            // как объявлено показывается, только когда настоящий тип другой (домен, TYPE OF); настоящий тип, а без него объявленный, всегда жирным
            if (real != null && !real.equals(info.declared, ignoreCase = true)) append("<br>").append(esc(info.declared))
            append("<br><b>").append(esc(real ?: info.declared)).append("</b>")
            append("</body></html>")
        }
        hide() // подсказка параметров вызова, в котором стоит курсор, не должна лежать под справкой
        hidePinned()
        hideHover()
        val r = runCatching { editor.modelToView2D(start).bounds }.getOrNull() ?: return
        pinnedBuild = { at -> showBox(html, at, closable = true, link = t("help.goDeclaration") to { hidePinned(); goToDeclaration(info.name) }) }
        pinned = pinnedBuild?.invoke(r)
        pinnedStart = editor.document.createPosition(start)
        pinnedParen = null
    }

    /**
     * Фактический тип по тексту объявления: домен (`R_VARCHAR255`, `TYPE OF R_VARCHAR255`) и столбец (`TYPE OF COLUMN T.C`) раскрываются по базе;
     * явный тип остаётся как есть (null, раскрывать нечего). Столбцы читаются в фоне, после чтения вызывается [reload].
     */
    private fun realType(declared: String, reload: () -> Unit): String? {
        val d = db() ?: return null
        val text = declared.trim().replace(Regex("\\s+"), " ")
        Regex("^TYPE OF COLUMN (\\S+)\\.(\\S+)$", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            val table = m.groupValues[1]
            val fields = d.cachedFieldInfo(table)
            if (fields == null) { loader.execute { runCatching { BackgroundTasks.track(BackgroundTasks.Kind.AUTOCOMPLETE, t("bg.fields", table.uppercase()), d.displayName) { d.fieldInfo(table) } }; reload() }; return null }
            return fields.firstOrNull { it.name.equals(m.groupValues[2], ignoreCase = true) }?.type
        }
        val domainName = Regex("^TYPE OF (\\S+)$", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1) ?: text.takeIf { Regex("^[\\p{L}_$][\\p{L}\\p{N}_$]*$").matches(it) && !ParamTypes.isBaseType(it) }
        domainName ?: return null
        val domain = d.typeData?.domains?.firstOrNull { it.name.equals(domainName.trim('"'), ignoreCase = true) } ?: return null
        return domain.typeText + domain.charset?.takeIf { it.isNotBlank() && !domain.typeText.contains("CHARACTER SET", true) }?.let { " CHARACTER SET $it" }.orEmpty()
    }

    private fun helpable(name: Ident) =
        localRoutines().any { it.first.equals(name.plain, ignoreCase = true) } || storedKind(name) != null || FunctionDocs.find(name.plain) != null

    /** Границы слова, на котором (или сразу после которого) стоит курсор. */
    private fun wordAt(text: String, caret: Int): Pair<Int, Int>? {
        var s = caret.coerceIn(0, text.length)
        var e = s
        while (s > 0 && isIdentChar(text[s - 1])) s--
        while (e < text.length && isIdentChar(text[e])) e++
        return if (e > s) s to e else null
    }

    // --- описание при наведении на имя встроенной функции: то же окно без крестика, пропадает, когда мышь ушла или началась работа с клавиатурой

    private var hoverPopup: Popup? = null
    private var hoverStart = -1
    private var hoverTimer: javax.swing.Timer? = null

    private fun hover(point: Point) {
        if (pinned != null) return hideHover()
        val found = docAt(point)
        if (found == null) return hideHover()
        if (found.second == hoverStart) return
        hideHover()
        hoverStart = found.second
        hoverTimer = javax.swing.Timer(400) {
            val r = runCatching { editor.modelToView2D(found.second).bounds }.getOrNull() ?: return@Timer
            hoverPopup = showDoc(found.first, r, closable = false)
        }.apply { isRepeats = false; start() }
    }

    private fun hideHover() {
        hoverTimer?.stop()
        hoverTimer = null
        hoverPopup?.hide()
        hoverPopup = null
        hoverStart = -1
    }

    /** Окно с описанием функции над строкой (если сверху нет места, под ней); [closable] добавляет крестик. */
    private fun showDoc(doc: FunctionDoc, line: java.awt.Rectangle, closable: Boolean): Popup = showBox(FunctionDocs.html(doc, version()), line, closable)

    /** Окно подсказки с HTML; [link] (подпись и действие) стоит стрелкой внизу. */
    private fun showBox(html: String, line: java.awt.Rectangle, closable: Boolean, link: Pair<String, () -> Unit>? = null): Popup {
        val origin = Point(line.x, line.y).also { SwingUtilities.convertPointToScreen(it, editor) }
        val label = fitWidth(JLabel(html).apply { foreground = Color.BLACK }, origin.x)
        val panel = javax.swing.JPanel(java.awt.BorderLayout()).apply {
            isOpaque = true
            background = Color(0xFFFFE1)
            border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(Color(0x999999)), BorderFactory.createEmptyBorder(4, 6, 4, 6))
            add(label, java.awt.BorderLayout.CENTER)
            if (link != null) add(JLabel("→ " + link.first).apply {
                foreground = Color(0x0B57D0)
                border = BorderFactory.createEmptyBorder(4, 0, 0, 0)
                cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
                addMouseListener(object : java.awt.event.MouseAdapter() { override fun mouseClicked(e: java.awt.event.MouseEvent) = link.second() })
            }, java.awt.BorderLayout.SOUTH)
            if (closable) {
                val close = JLabel("✕").apply {
                    foreground = Color(0x777777)
                    toolTipText = t("common.close")
                    border = BorderFactory.createEmptyBorder(0, 8, 0, 0)
                    cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
                    addMouseListener(object : java.awt.event.MouseAdapter() {
                        override fun mouseClicked(e: java.awt.event.MouseEvent) { hidePinned(); editor.requestFocusInWindow() }
                    })
                }
                add(javax.swing.JPanel(java.awt.BorderLayout()).apply { isOpaque = false; add(close, java.awt.BorderLayout.NORTH) }, java.awt.BorderLayout.EAST)
            }
        }
        val at = Point(line.x, line.y)
        SwingUtilities.convertPointToScreen(at, editor)
        val size = panel.preferredSize
        val y = if (at.y - size.height - 4 >= 0) at.y - size.height - 4 else at.y + line.height + 4
        shownHtml = label.text
        shownCaption = ""
        return PopupFactory.getSharedInstance().getPopup(editor, panel, fitX(at.x, size.width), y).also { it.show() }
    }

    private fun showPinned(doc: FunctionDoc, nameStart: Int, paren: Int?) {
        hide()
        hidePinned()
        hideHover()
        val r = runCatching { editor.modelToView2D(nameStart).bounds }.getOrNull() ?: return
        pinnedBuild = { at -> showDoc(doc, at, closable = true) }
        pinned = pinnedBuild?.invoke(r)
        pinnedStart = editor.document.createPosition(nameStart)
        pinnedParen = paren?.let { editor.document.createPosition(it) }
    }

    /** Как заново показать закреплённую справку у строки с заданными координатами (после прокрутки текста). */
    private var pinnedBuild: ((java.awt.Rectangle) -> Popup)? = null

    private fun repinned() {
        val build = pinnedBuild ?: return
        val start = pinnedStart?.offset ?: return
        val r = runCatching { editor.modelToView2D(start).bounds }.getOrNull() ?: return
        // справка закреплена за строкой: ушла строка за край окна, закрывается и справка
        if (!editor.visibleRect.intersects(r)) return hidePinned()
        pinned?.hide()
        pinned = build(r)
    }

    private fun hidePinned() {
        pinned?.hide()
        pinned = null
        pinnedBuild = null
        pinnedStart = null
        pinnedParen = null
    }

    /** Закреплённая справка остаётся, пока курсор в имени функции или в её скобках. */
    private fun checkPinned() {
        if (pinned == null) return
        val start = pinnedStart?.offset ?: return hidePinned()
        val text = editor.text
        val caret = editor.caretPosition
        val paren = pinnedParen?.offset
        val inside = if (paren != null) {
            text.getOrNull(paren) == '(' && (caret in start..paren || enclosingCalls(text, caret).contains(paren))
        } else {
            wordAt(text, caret)?.let { it.first == start } == true
        }
        if (!inside) hidePinned()
    }

    private fun check() {
        val p = open ?: return
        val offset = p.offset
        val text = editor.text
        if (text.getOrNull(offset) != '(') return hide()
        val caret = editor.caretPosition
        if (caret <= offset || isClosed(text, offset, caret)) return hide()
        val active = activeIndex(text, offset, caret)
        if (active != shownActive) {
            shownActive = active
            render(offset)
        }
    }

    fun hide() {
        popup?.hide()
        popup = null
        open = null
        model = null
        shownActive = -1
        generation++
    }

    // --- модели

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    /**
     * Первая строка `ИМЯ(a, b, c)` с выделенным цветом элементом [active] (только имена); вторая строка [second] описывает текущий элемент
     * (имя, тип, описание); необязательная третья [third] серым (что возвращает вызов).
     */
    private fun itemsHtml(head: String, items: List<String>, active: Int, second: String?, third: String? = null): String {
        val sb = StringBuilder("<html><body><b>").append(esc(head)).append("</b>(")
        items.forEachIndexed { i, item ->
            if (i > 0) sb.append(", ")
            sb.append(if (i == active) "<font color='#0B57D0'><b>${esc(item)}</b></font>" else esc(item))
        }
        sb.append(")")
        if (!second.isNullOrBlank()) sb.append("<br><font color='#0B57D0'>").append(esc(second)).append("</font>")
        if (!third.isNullOrBlank()) sb.append("<br><font color='#555555'>").append(esc(third)).append("</font>")
        return sb.append("</body></html>").toString()
    }

    /** Параметр целиком: имя, тип, NOT NULL, значение по умолчанию и через тире описание. */
    private fun paramText(p: ParamInfo): String =
        buildString {
            append(p.name).append(' ').append(p.typeText)
            if (p.notNull) append(" NOT NULL")
            p.defaultSource?.trim()?.takeIf { it.isNotEmpty() }?.let { append(' ').append(if (it.startsWith("=") || it.startsWith("DEFAULT", ignoreCase = true)) it else "= $it") }
            p.description?.trim()?.takeIf { it.isNotEmpty() }?.let { append(" — ").append(it) }
        }

    private fun routineModel(r: RoutineInfo): Model? {
        if (r.inputs.isEmpty()) return null
        val names = r.inputs.map { it.name }
        val returns = when {
            r.returns != null -> "→ " + r.returns.typeText
            r.outputs.isNotEmpty() -> "→ " + r.outputs.joinToString(", ") { it.name + " " + it.typeText }
            else -> null
        }
        val function = r.returns != null
        return Model(t(if (function) "completion.storedFunction" else "completion.storedProcedure"), Icons.of(if (function) Kind.INTERNAL_FUNCTIONS else Kind.PROCEDURES)) { active -> itemsHtml(r.name, names, active, r.inputs.getOrNull(active)?.let { paramText(it) }, returns) }
    }

    /**
     * Локальная подпрограмма: параметры берутся из строки подписи («Локальная функция (a ТИП, b ТИП = 0) : ТИП», см. `LocalScopes.signature`),
     * в первой строке только имена, во второй текущий параметр целиком, как у хранимых процедур.
     */
    private fun localModel(name: String, signature: String): Model {
        val from = signature.indexOf('(')
        val to = signature.lastIndexOf(')')
        val items = if (from >= 0 && to > from) splitTopLevel(signature.substring(from + 1, to)) else emptyList()
        val names = items.map { it.substringBefore(' ') }
        val returns = if (to >= 0) signature.substring(to + 1).trim().removePrefix(":").removePrefix("→").trim().takeIf { it.isNotEmpty() }?.let { "→ $it" } else null
        val caption = signature.substringBefore('(').trim().ifEmpty { t("completion.localProcedure") }
        val function = caption == t("completion.localFunction")
        return Model(caption, Icons.of(if (function) Kind.INTERNAL_FUNCTIONS else Kind.PROCEDURES)) { active -> itemsHtml(name, names, active, items.getOrNull(active)?.takeIf { it != names.getOrNull(active) }, returns) }
    }

    private fun normalized(name: String) = name.trim().let { if (it.length > 1 && it.startsWith("\"") && it.endsWith("\"")) it.substring(1, it.length - 1) else it.uppercase() }

    private fun valuesModel(table: String?, fields: List<String>): Model {
        val d = db()
        if (table != null && d != null && d.cachedFieldInfo(table) == null) {
            // типы полей читаются в фоне и появляются при следующем обновлении подсказки
            loader.execute { runCatching { BackgroundTasks.track(BackgroundTasks.Kind.AUTOCOMPLETE, t("bg.fields", table.uppercase()), d.displayName) { d.fieldInfo(table) } }; SwingUtilities.invokeLater { open?.let { render(it.offset) } } }
        }
        return Model { active ->
            val info = fields.getOrNull(active)?.let { f -> table?.let { d?.cachedFieldInfo(it) }?.firstOrNull { normalized(it.name) == normalized(f) } }
            val field = fields.getOrNull(active)
            // вторая строка повторяет имя поля, затем тип и описание (если таблица уже прочитана)
            val second = field?.let { f -> (listOf(f) + listOfNotNull(info?.type, info?.description)).joinToString(" — ") }
            itemsHtml(table ?: "VALUES", fields, active, second)
        }
    }

    // --- разбор текста

    private class Ident(val plain: String, val start: Int)

    private fun isIdentChar(c: Char) = c.isLetterOrDigit() || c == '_' || c == '$'

    /** Имя перед `(` (необязательные пробелы между ними); у имени в кавычках как есть, иначе в верхнем регистре. Имя после точки (пакет, таблица) не берётся. */
    private fun identifierBefore(text: String, paren: Int): Ident? {
        var end = paren
        while (end > 0 && text[end - 1].isWhitespace()) end--
        if (end == 0) return null
        if (text[end - 1] == '"') {
            val start = text.lastIndexOf('"', end - 2)
            if (start < 0) return null
            return Ident(text.substring(start + 1, end - 1), start).takeIf { start == 0 || text[start - 1] != '.' }
        }
        var start = end
        while (start > 0 && isIdentChar(text[start - 1])) start--
        if (start == end || (start > 0 && text[start - 1] == '.')) return null
        return Ident(text.substring(start, end).uppercase(), start)
    }

    /** Слово, оканчивающееся перед позицией [before] (пробелы между ними пропускаются), в верхнем регистре, и позиция его начала. */
    private fun wordBefore(text: String, before: Int): Pair<String, Int> {
        var end = before
        while (end > 0 && text[end - 1].isWhitespace()) end--
        var start = end
        while (start > 0 && isIdentChar(text[start - 1])) start--
        return text.substring(start, end).uppercase() to start
    }

    /**
     * Заголовок объявления (`CREATE OR ALTER PROCEDURE имя (`, `DECLARE FUNCTION имя (`): это не вызов, подсказка не нужна.
     * `EXECUTE PROCEDURE имя (` это вызов.
     */
    private fun isDeclaration(text: String, name: Ident): Boolean {
        val (word, start) = wordBefore(text, name.start)
        if (word != "PROCEDURE" && word != "FUNCTION") return false
        return wordBefore(text, start).first != "EXECUTE"
    }

    /** Закончился ли вызов, открытый в [open], до позиции [caret] (закрывающая скобка слева от курсора). */
    private fun isClosed(text: String, open: Int, caret: Int): Boolean = scan(text, open, caret).first

    /** Номер текущего параметра: сколько запятых верхнего уровня между `(` и курсором. */
    private fun activeIndex(text: String, open: Int, caret: Int): Int = scan(text, open, caret).second

    /** Проход от `(` в [open] до [end] с учётом строк и комментариев: закрылась ли скобка и сколько запятых на её уровне. */
    private fun scan(text: String, open: Int, end: Int): Pair<Boolean, Int> {
        var depth = 0
        var commas = 0
        var i = open
        val stop = end.coerceAtMost(text.length)
        while (i < stop) {
            val c = text[i]
            when {
                c == '\'' || c == '"' -> { i = skipQuoted(text, i); continue }
                c == '-' && text.startsWith("--", i) -> { i = skipLine(text, i); continue }
                c == '/' && text.startsWith("/*", i) -> { i = skipBlockComment(text, i); continue }
                c == '(' -> depth++
                c == ')' -> if (--depth <= 0) return true to commas
                c == ',' && depth == 1 -> commas++
            }
            i++
        }
        return false to commas
    }

    private fun skipQuoted(text: String, from: Int): Int {
        val q = text[from]
        var i = from + 1
        while (i < text.length) {
            if (text[i] == q) { if (i + 1 < text.length && text[i + 1] == q) i += 2 else return i + 1 } else i++
        }
        return text.length
    }

    private fun skipLine(text: String, from: Int): Int = text.indexOf('\n', from).let { if (it < 0) text.length else it + 1 }

    private fun skipBlockComment(text: String, from: Int): Int = text.indexOf("*/", from + 2).let { if (it < 0) text.length else it + 2 }

    /** Скобки оператора до [paren]: открывающая, закрывающая и уровень вложенности, в порядке закрытия. */
    private class Group(val open: Int, val close: Int)

    private fun groupsBefore(text: String, from: Int, paren: Int): List<Group> {
        val stack = ArrayList<Int>()
        val groups = ArrayList<Group>()
        var i = from
        while (i < paren) {
            val c = text[i]
            when {
                c == '\'' || c == '"' -> { i = skipQuoted(text, i); continue }
                c == '-' && text.startsWith("--", i) -> { i = skipLine(text, i); continue }
                c == '/' && text.startsWith("/*", i) -> { i = skipBlockComment(text, i); continue }
                c == '(' -> stack.add(i)
                c == ')' -> if (stack.isNotEmpty()) groups += Group(stack.removeAt(stack.size - 1), i)
            }
            i++
        }
        return groups
    }

    private val insertHead = Regex("""(?is)\binsert\s+(?:into\s+("[^"]+"|[A-Za-z_][\w$]*)\s*)?$""")

    /**
     * Если `(` в [paren] открывает строку значений `VALUES (…)` или следующую строку `VALUES (…), (…)` оператора `INSERT [INTO таблица] (поля) VALUES`:
     * таблица (null, если не указана: `MERGE … INSERT (поля) VALUES`) и список полей.
     */
    private fun valuesContext(text: String, paren: Int): Pair<String?, List<String>>? {
        val from = statementStart(text, paren)
        val groups = groupsBefore(text, from, paren)
        var at = paren
        var guard = 0
        while (guard++ < 10_000) {
            var j = at
            while (j > from && text[j - 1].isWhitespace()) j--
            if (j > from && text[j - 1] == ',') {
                // предыдущая строка значений
                var k = j - 1
                while (k > from && text[k - 1].isWhitespace()) k--
                at = groups.firstOrNull { it.close == k - 1 }?.open ?: return null
                continue
            }
            if (j - 6 >= from && text.regionMatches(j - 6, "values", 0, 6, ignoreCase = true) && (j - 6 == from || !isIdentChar(text[j - 7]))) {
                var k = j - 6
                while (k > from && text[k - 1].isWhitespace()) k--
                val list = groups.firstOrNull { it.close == k - 1 } ?: return null
                val head = insertHead.find(text.substring(from, list.open).trimEnd()) ?: return null
                val fields = splitTopLevel(text.substring(list.open + 1, list.close))
                return if (fields.isEmpty()) null else head.groupValues[1].ifEmpty { null } to fields
            }
            return null
        }
        return null
    }

    private fun splitTopLevel(body: String): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        var start = 0
        var i = 0
        while (i < body.length) {
            val c = body[i]
            when {
                c == '"' || c == '\'' -> { i = skipQuoted(body, i); continue }
                c == '(' -> depth++
                c == ')' -> depth--
                c == ',' && depth == 0 -> { out += body.substring(start, i).trim(); start = i + 1 }
            }
            i++
        }
        out += body.substring(start).trim()
        return out.filter { it.isNotEmpty() }
    }
}
