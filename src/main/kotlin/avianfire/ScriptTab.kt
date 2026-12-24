package avianfire

import java.awt.Color
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JToolBar
import javax.swing.SwingUtilities
import java.awt.BorderLayout

/**
 * Скрипт до такой длины (в символах) разбирается сам; больший только по кнопке «Всё равно разобрать»: скорость зависит от компьютера, а разбор
 * занимает память. Предел условный: 10 миллионов символов с большим запасом покрывают скрипт отказа от UDF по всей базе (4–5 миллионов).
 */
internal const val AUTO_PARSE_LIMIT = 10_000_000

/**
 * Сколько байт кучи нужно на разбор скрипта в расчёте на один символ текста (замер на скрипте 142 млн символов: около 1,8 ГБ, то есть
 * ~13 байт на символ: текст в UTF-16, тексты операторов, копии при очистке, структура).
 */
internal const val PARSE_BYTES_PER_CHAR = 14L

/** Хватит ли свободной кучи на разбор текста из [length] символов; зависит от памяти, выданной JVM этому компьютеру. */
internal fun parseFitsInMemory(length: Int, rt: Runtime = Runtime.getRuntime()): Boolean {
    fun free() = rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())
    val need = length * PARSE_BYTES_PER_CHAR
    if (need <= free()) return true
    if (need > rt.maxMemory()) return false
    System.gc() // занято может быть мусором, который ещё не собран
    return need <= free()
}

/** Сколько самых долгих операторов остаётся в ходе выполнения длинного скрипта (скрипт короче виден целиком). */
internal const val PROGRESS_TOP = 100

/** Сколько объектов одного вида читается из базы за одно обращение при сравнении скрипта. */
internal const val COMPARE_BATCH = 128

/** Короткий скрипт разбирается сразу, длиннее в фоновом потоке (окно не замирает). */
private const val SYNC_PARSE_LIMIT = 500_000

/**
 * Редактор скриптов: массовая работа с метаданными. Выполняется весь текст (или выделенное) оператор за оператором с остановкой на
 * первой ошибке, результат читается весь, транзакция ручная без неявных коммитов (в конце спрашивается «Коммит/Откат/Оставить»).
 * Структура скрипта слева, сравнение с базой, продолжение с места ошибки, выполненные операторы помечены, ход выполнения вместо истории.
 */
class ScriptTab(
    entryRef: DbEntry,
    dbProvider: () -> Db?,
    objectsProvider: () -> List<CategoryData>?,
    openObject: (Kind, String) -> Unit,
    ddlCommitted: (List<String>) -> Unit,
    databases: () -> List<DbEntry> = { emptyList() },
    onMove: (DbEntry) -> Unit = {},
    openScript: (String) -> Unit = {},
    /** Кнопка «Открыть»: выбрать файл и открыть его в этой вкладке (выбор и вопрос о замене текста у окна). */
    private val openFileHere: () -> Unit = {},
    /** Кнопка сообщения после DDL-скрипта: закрыть соединения вкладок базы и общее, чтобы они не держали старых версий объектов. */
    private val reopenConnections: () -> Unit = {},
    openObjectAt: (Kind, String, Int, Int) -> Unit = { kind, name, _, _ -> openObject(kind, name) },
) : SqlTab(entryRef, dbProvider, objectsProvider, openObject, ddlCommitted, databases, onMove, openScript, openObjectAt) {
    override val scriptMode: Boolean get() = true
    override val txKind: TxKind get() = TxKind.SCRIPT

    /** Вкладка «Сравнение» между текстом и результатом показывает объекты скрипта в сравнении с тем, что сейчас в базе. */
    private val comparePanel = ScriptComparePanel(RunStripe(4, 0) { RunStripe.accentFor(this.entryRef) }, ::fetchDbObjects) { showStatement(it) }
        .also { it.onWork = { busy, failed -> compareWork(busy, failed) } }

    /** Скрипт или объекты в базе изменились с тех пор, как сравнение строилось: пересчёт только в этом случае, а не при каждом возврате на вкладку. */
    private var compareDirty = true

    /** Сообщение после DDL-скрипта: другие соединения базы могут держать устаревший кэш метаданных; кнопка переоткрывает соединения. */
    private val ddlBanner = javax.swing.JPanel(BorderLayout(8, 0)).apply {
        background = Color(0xFFF4CE)
        border = javax.swing.BorderFactory.createEmptyBorder(4, 10, 4, 6)
        isVisible = false
        add(JLabel(t("sql.ddlBanner")), BorderLayout.CENTER)
    }

    // структура скрипта: что он создаёт и меняет, по видам объектов; щелчок переводит курсор к оператору
    private val outlineTree = javax.swing.JTree(javax.swing.tree.DefaultTreeModel(javax.swing.tree.DefaultMutableTreeNode())).apply {
        isRootVisible = false
        showsRootHandles = true
        rowHeight = 22
    }
    /** Слева от редактора: дерево структуры либо сообщение, почему его нет (скрипт слишком велик, идёт разбор, ошибка), с кнопкой и анимацией. */
    private val outlineText = javax.swing.JTextArea().apply {
        isEditable = false; lineWrap = true; wrapStyleWord = true; isOpaque = false; isFocusable = false
        border = javax.swing.BorderFactory.createEmptyBorder(12, 12, 8, 12)
    }
    private val outlineAnyway = javax.swing.JButton(t("outline.parseAnyway")).apply { isFocusable = false; addActionListener { parseAnyway() } }
    private val outlineProgress = javax.swing.JProgressBar().apply { isIndeterminate = true; isVisible = false; border = javax.swing.BorderFactory.createEmptyBorder(4, 12, 4, 12) }
    private val outlineCards = JPanel(java.awt.CardLayout()).apply {
        add(JScrollPane(outlineTree), "tree")
        add(JPanel(BorderLayout()).apply {
            add(JPanel().apply {
                layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
                add(outlineText)
                add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 12, 0)).apply { add(outlineAnyway) })
                add(outlineProgress)
            }, BorderLayout.NORTH)
        }, "message")
    }
    private val outlineSplit = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, outlineCards, JPanel()).apply { dividerLocation = 280 }
    private val outlineTimer = javax.swing.Timer(600) { rebuildOutline() }.apply { isRepeats = false }
    /** Начало оператора, на котором скрипт остановился с ошибкой; от него можно продолжить после правки. */
    private var failedPos: javax.swing.text.Position? = null
    /** Позиция в документе двигается вместе с правками текста выше, поэтому продолжение идёт с того же оператора. */
    private var failedOffset: Int?
        get() = failedPos?.offset
        set(value) { failedPos = value?.let { runCatching { editor.document.createPosition(it) }.getOrNull() } }
    private val openFileButton = Ui.toolButton("open", t("file.open.here"), HotkeyAction.OPEN_FILE, t("file.open.here.tip")) { openFileHere() }
    private val saveFileButton = Ui.toolButton("save", t("file.save"), HotkeyAction.SAVE, t("file.save.tip")) { saveFile(false) }
    private val resumeButton = Ui.toolButton("resume", t("sql.resume"), null, t("sql.resume.tip")) { run(failedOffset) }

    /** Слева от текста структура скрипта: дерево объектов, которые скрипт создаёт и меняет. */
    private fun showOutline() {
        editorHolder.removeAll()
        outlineSplit.rightComponent = editorScroll
        editorHolder.add(outlineSplit, BorderLayout.CENTER)
        rebuildOutline()
        editorHolder.revalidate(); editorHolder.repaint()
    }

    private val compareSelected: Boolean get() = pages.selectedComponent?.let { SwingUtilities.isDescendingFrom(comparePanel, it) } == true

    private fun refreshCompare() {
        compareDirty = false
        parsed?.let { comparePanel.update(it.objects) }
    }

    /**
     * Скрипт разобран (или разбора нет): вкладка «Сравнение» доступна только с разбором, потому что объекты для сравнения берутся из него.
     * Новый разбор значит, что скрипт изменился: открытая вкладка пересчитывается, закрытая при открытии.
     */
    private fun parsedChanged() {
        val tab = 1
        val ready = parsed != null
        pages.setEnabledAt(tab, ready)
        pages.setToolTipTextAt(tab, if (ready) TabTips.text("sql.compare") else t("compare.disabled.tip"))
        if (!ready) {
            if (compareSelected) pages.selectedIndex = TAB_TEXT
            return
        }
        compareDirty = true
        if (compareSelected) refreshCompare()
    }

    /**
     * Версии процедур, функций и триггеров в базе для панели сравнения: читаются в фоне пачками по [COMPARE_BATCH] объектов одного вида
     * (на удалённой базе время уходит на обращения, а не на объём), каждая пачка отдельным взятием общего соединения, чтобы другие вкладки
     * не ждали всё чтение; транзакция вкладки не затрагивается. [progress] получает «пачка N из M»; устаревшее чтение прерывается между пачками.
     */
    private fun fetchDbObjects(
        keys: List<Pair<Kind, String>>,
        progress: (Int, Int) -> Unit,
        cancelled: () -> Boolean,
        done: (Result<Map<Pair<Kind, String>, String?>>) -> Unit,
    ) {
        val db = dbProvider() ?: return done(Result.failure(IllegalStateException(t("sql.notConnected", entry.name))))
        val batches = keys.groupBy({ it.first }, { it.second }).flatMap { (kind, names) -> names.chunked(COMPARE_BATCH).map { kind to it } }
        Thread({
            val result = runCatching {
                val all = HashMap<Pair<Kind, String>, String?>()
                batches.forEachIndexed { i, (kind, names) ->
                    if (cancelled()) return@runCatching all
                    SwingUtilities.invokeLater { progress(i + 1, batches.size) }
                    val part = db.pooled(entry.readOnly) { m, _ -> ScriptObjects.fromDbBatch(m, kind, names) }
                    part.forEach { (name, text) -> all[kind to name] = text }
                }
                all
            }
            SwingUtilities.invokeLater { done(result) }
        }, "avianfire-script-compare").apply { isDaemon = true }.start()
    }

    /** Разобранный скрипт: операторы, объекты для сравнения и структура. Общий для дерева слева и вкладки «Сравнение». */
    private class Parsed(val text: String, val objects: List<ScriptObject>, val categories: List<OutlineCategory>)

    private var parsed: Parsed? = null
    private var parseGeneration = 0

    /** Пользователь согласился разбирать скрипт больше [AUTO_PARSE_LIMIT] (кнопка «Всё равно разобрать»); действует, пока вкладка открыта. */
    private var parseBigAllowed = false

    private fun parse(text: String): Parsed {
        val statements = ScriptParser.parse(text)
        return Parsed(text, ScriptObjects.extract(statements), ScriptOutline.build(statements, text))
    }

    private fun showOutlineCard(name: String) = (outlineCards.layout as java.awt.CardLayout).show(outlineCards, name)

    private fun showOutlineMessage(text: String, button: Boolean, busy: Boolean) {
        outlineText.text = text
        outlineAnyway.isVisible = button
        outlineProgress.isVisible = busy
        showOutlineCard("message")
    }

    private fun parseAnyway() {
        if (!parseFitsInMemory(editor.text.length)) return rebuildOutline()
        parseBigAllowed = true
        rebuildOutline()
    }

    /**
     * Структура скрипта и разбор для сравнения. Скрипт до [AUTO_PARSE_LIMIT] символов разбирается сам (длиннее [SYNC_PARSE_LIMIT] в фоновом потоке,
     * устаревший результат отбрасывается); больший не разбирается, пока пользователь не нажмёт «Всё равно разобрать»: скорость зависит от
     * компьютера, а разбор занимает память. Без разбора нет дерева и вкладка «Сравнение» недоступна.
     */
    private fun rebuildOutline() {
        val text = editor.text
        val gen = ++parseGeneration
        if (!parseFitsInMemory(text.length)) {
            // на этом компьютере памяти не хватит: разбор не предлагается (без дерева скрипт всё равно выполняется)
            parsed = null
            outlineTree.model = javax.swing.tree.DefaultTreeModel(javax.swing.tree.DefaultMutableTreeNode())
            val maxMb = Runtime.getRuntime().maxMemory() / (1 shl 20)
            showOutlineMessage(t("outline.noMemory", "%.1f".format(text.length / 1_000_000.0), "$maxMb"), button = false, busy = false)
            return parsedChanged()
        }
        if (text.length > AUTO_PARSE_LIMIT && !parseBigAllowed) {
            parsed = null
            outlineTree.model = javax.swing.tree.DefaultTreeModel(javax.swing.tree.DefaultMutableTreeNode())
            showOutlineMessage(t("outline.tooBig", "%.1f".format(text.length / 1_000_000.0), "%.1f".format(AUTO_PARSE_LIMIT / 1_000_000.0)), button = true, busy = false)
            return parsedChanged()
        }
        if (text.length <= SYNC_PARSE_LIMIT) {
            val result = runCatching { parse(text) }
            return finishParse(text, result)
        }
        // дерева ещё нет: вместо пустого места сообщение с анимацией; прежнее дерево остаётся, пока строится новое
        if (parsed == null) showOutlineMessage(t("outline.parsing"), button = false, busy = true)
        Thread({
            val result = runCatching { parse(text) }
            SwingUtilities.invokeLater { if (gen == parseGeneration) finishParse(text, result) }
        }, "avianfire-script-parse").apply { isDaemon = true }.start()
    }

    private fun finishParse(text: String, result: Result<Parsed>) {
        val p = result.getOrNull()
        parsed = p
        if (p == null) {
            outlineTree.model = javax.swing.tree.DefaultTreeModel(javax.swing.tree.DefaultMutableTreeNode())
            showOutlineMessage(t("outline.failed", result.exceptionOrNull()?.message ?: result.exceptionOrNull()?.javaClass?.simpleName.orEmpty()), button = true, busy = false)
        } else {
            applyOutline(text, p.categories)
            showOutlineCard("tree")
        }
        parsedChanged()
    }

    private fun applyOutline(text: String, categories: List<OutlineCategory>) {
        val lines = LineIndex(text)
        val root = javax.swing.tree.DefaultMutableTreeNode()
        for (c in categories) {
            val cat = javax.swing.tree.DefaultMutableTreeNode(c)
            if (c.kind == null) c.otherGroups.forEach { g ->
                if (g.statements.size == 1) {
                    cat.add(javax.swing.tree.DefaultMutableTreeNode(g.statements[0]))
                } else {
                    val group = javax.swing.tree.DefaultMutableTreeNode(g)
                    g.statements.forEach { s -> group.add(javax.swing.tree.DefaultMutableTreeNode(OutlineStatement(t("outline.line", lines.lineOf(s.offset)), s.offset, s.start, s.end, s.textEnd))) }
                    cat.add(group)
                }
            }
            else c.objects.forEach { o ->
                val obj = javax.swing.tree.DefaultMutableTreeNode(o)
                o.statements.forEach { obj.add(javax.swing.tree.DefaultMutableTreeNode(it)) }
                cat.add(obj)
            }
            root.add(cat)
        }
        outlineTree.model = javax.swing.tree.DefaultTreeModel(root)
        // Категории раскрыты, объекты свёрнуты: видно, что скрипт делает, без длинных списков операторов
        for (i in 0 until root.childCount) outlineTree.expandPath(javax.swing.tree.TreePath((root.getChildAt(i) as javax.swing.tree.DefaultMutableTreeNode).path))
    }

    private fun isOtherGroup(node: Any?) = ((node as? javax.swing.tree.DefaultMutableTreeNode)?.parent as? javax.swing.tree.DefaultMutableTreeNode)?.let { (it.userObject as? OutlineCategory)?.kind == null } == true

    /** Дерево выбирает оператор само (место ошибки): щелчком это не считается, курсор в тексте не двигается. */
    private var syncingOutline = false

    /** В дереве структуры выбирается оператор, в котором лежит [offset] (место ошибки); если текст менялся после разбора, дерево не трогается. */
    override fun revealInStructure(offset: Int) {
        if (parsed?.text != editor.text) return
        val root = outlineTree.model.root as? javax.swing.tree.DefaultMutableTreeNode ?: return
        val nodes = root.depthFirstEnumeration()
        while (nodes.hasMoreElements()) {
            val node = nodes.nextElement() as javax.swing.tree.DefaultMutableTreeNode
            val st = node.userObject as? OutlineStatement ?: continue
            if (offset < st.start || offset > st.end) continue
            val path = javax.swing.tree.TreePath(node.path)
            syncingOutline = true
            try {
                outlineTree.selectionPath = path
                outlineTree.scrollPathToVisible(path)
            } finally {
                syncingOutline = false
            }
            return
        }
    }

    // ---------- операции над операторами из дерева структуры (правый щелчок) ----------

    /** Операторы, к которым относится узел дерева: сам оператор или все операторы объекта (у категории меню нет). */
    private fun nodeStatements(node: Any?): List<OutlineStatement> = when (val data = (node as? javax.swing.tree.DefaultMutableTreeNode)?.userObject) {
        is OutlineStatement -> listOf(data)
        is OutlineObject -> data.statements
        else -> emptyList()
    }

    /** Границы операторов в дереве верны, пока текст не менялся после разбора (после правки дерево строится заново через долю секунды). */
    private fun outlineIsFresh(): Boolean {
        if (parsed?.text == editor.text) return true
        notices.warning(t("outline.stale"), always = true)
        return false
    }

    /** Текст оператора с предшествующими комментариями, без терминатора (`;`, `^`): в буфер он идёт для вставки в другое место. */
    private fun slice(st: OutlineStatement): String {
        val len = editor.document.length
        val from = st.start.coerceIn(0, len)
        return editor.document.getText(from, st.textEnd.coerceIn(from, len) - from)
    }

    private val termOpen = Regex("(SET[ \\t]+TERM[ \\t]+[^\\s;]+[ \\t]*;?)[ \\t]*$", RegexOption.IGNORE_CASE)
    private val termClose = Regex("^\\s*(SET[ \\t]+TERM[ \\t]+;[ \\t]*[^\\s;]+)", RegexOption.IGNORE_CASE)

    /**
     * Команды `SET TERM ^ ;` до оператора и `SET TERM ; ^` после него, если он единственный между ними: без оператора они ничего
     * не оформляют, поэтому комментируются и удаляются вместе с ним. Если между ними несколько операторов, команды остаются.
     */
    private fun termCommands(list: List<OutlineStatement>): List<OutlineStatement> {
        val text = editor.text
        val found = ArrayList<OutlineStatement>()
        for (st in list) {
            val before = text.substring(0, st.start.coerceIn(0, text.length)).trimEnd()
            val open = termOpen.find(before)?.groups?.get(1)?.range ?: continue
            val closeFrom = st.end.coerceIn(0, text.length)
            val close = termClose.find(text.substring(closeFrom))?.groups?.get(1)?.range ?: continue
            found += OutlineStatement("", open.first, open.first, open.last + 1)
            found += OutlineStatement("", closeFrom + close.first, closeFrom + close.first, closeFrom + close.last + 1)
        }
        return found
    }

    /** «Скопировать»: текст всего оператора с предшествующими комментариями, без терминатора. */
    private fun copyStatements(list: List<OutlineStatement>) {
        if (!outlineIsFresh()) return
        Ui.copyToClipboard(list.joinToString("\n\n") { slice(it) })
    }

    /**
     * «Закомментировать»: каждая строка оператора (с терминатором) получает `-- `, пустые строки остаются как есть; одним шагом отмены.
     * Если на одной строке несколько операторов, комментируется вся строка.
     */
    private fun commentStatements(selected: List<OutlineStatement>) {
        if (!outlineIsFresh()) return
        val list = selected + termCommands(selected)
        val doc = editor.document
        editor.beginAtomicEdit()
        try {
            // номера строк собираются до вставок: если на одной строке несколько операторов, она комментируется один раз
            val lines = sortedSetOf<Int>()
            for (st in list) {
                val from = st.start.coerceIn(0, doc.length)
                val first = editor.getLineOfOffset(from)
                val last = editor.getLineOfOffset((st.end - 1).coerceIn(from, doc.length))
                for (line in first..last) lines += line
            }
            for (line in lines.descendingSet()) {
                val ls = editor.getLineStartOffset(line)
                if (doc.getText(ls, editor.getLineEndOffset(line) - ls).isBlank()) continue
                doc.insertString(ls, "-- ", null)
            }
        } finally {
            editor.endAtomicEdit()
        }
    }

    /** «Удалить»: весь текст оператора вместе с терминатором; если на его строках больше ничего нет, убирается и сама строка. Одним шагом отмены. */
    private fun deleteStatements(selected: List<OutlineStatement>) {
        if (!outlineIsFresh()) return
        val list = selected + termCommands(selected)
        val doc = editor.document
        editor.beginAtomicEdit()
        try {
            for (st in list.sortedByDescending { it.start }) {
                var from = st.start.coerceIn(0, doc.length)
                var to = st.end.coerceIn(from, doc.length)
                val lineStart = editor.getLineStartOffset(editor.getLineOfOffset(from))
                val lineEnd = editor.getLineEndOffset(editor.getLineOfOffset((to - 1).coerceAtLeast(from)))
                if (doc.getText(lineStart, from - lineStart).isBlank() && doc.getText(to, lineEnd - to).isBlank()) { from = lineStart; to = lineEnd }
                doc.remove(from, to - from)
            }
        } finally {
            editor.endAtomicEdit()
        }
    }

    /** Конец скрипта с открытой транзакцией: зафиксировать, откатить или оставить (тогда кнопки «Коммит» и «Откат» остаются доступны). */
    private fun askFinishScript() {
        if (running || !dirty) return
        val commit = t("sql.commit")
        val answer = JOptionPane.showOptionDialog(
            this, t("sql.script.endTx"), t("sql.script.endTx.title"), JOptionPane.YES_NO_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE,
            null, arrayOf(commit, t("sql.rollback"), t("sql.script.keepOpen")), commit,
        )
        when (answer) {
            0 -> finishTransaction(true)
            1 -> finishTransaction(false)
        }
    }

    /** Запись хода выполнения; [keep]: ошибка или событие, такие записи не вытесняются. */
    private class ProgressRow(val ms: Long, val keep: Boolean, val time: String, val result: String, val sql: String, val detail: String)

    private val progressRows = ArrayList<ProgressRow>()
    private var progressTop = 0
    private var progressEvents = 0
    private var progressTotal = 0
    /** Время выполнения запусков, вошедших в ход (настоящее, от начала запуска до его конца; у отдельных операторов миллисекунды обрезаются до целых и быстрые дают 0). */
    private var progressWallMs = 0L
    private var runStartedAt = 0L
    private val progressSummary = JLabel().apply { border = javax.swing.BorderFactory.createEmptyBorder(5, 8, 5, 8); isVisible = false }

    /**
     * Ход выполнения скрипта, только в этой вкладке и в памяти (в `sql-history.json` скрипты не пишутся: длинный скрипт вытеснил бы из неё
     * запросы, а его текст и так лежит в файле). Показаны операторы по порядку выполнения; если их больше [PROGRESS_TOP], остаются [PROGRESS_TOP]
     * самых долгих (самый быстрый вытесняется, как только приходит более долгий) и все ошибки, а над таблицей итог по всем операторам.
     * Скрипт короче [PROGRESS_TOP] операторов виден целиком. Пока скрипт выполняется, вкладка закрыта накладкой, поэтому записи только
     * копятся в памяти, а таблица и итог строятся один раз, когда накладка убрана ([runningChanged]): интерфейс во время выполнения
     * журналом не занят совсем. Перед новым запуском ход очищается ([clearProgress]).
     */
    private fun addProgress(time: String, ms: Long, result: String, sql: String, detail: String, failed: Boolean, event: Boolean) {
        val keep = failed || event
        var text = detail
        if (event) progressEvents++ else {
            progressTotal++
            text = t("sql.progress.statement", progressTotal.toString()) + "\n" + detail
            if (!keep && progressTop >= PROGRESS_TOP) {
                var slowestOut = -1
                var min = Long.MAX_VALUE
                for (i in progressRows.indices) progressRows[i].let { if (!it.keep && it.ms < min) { min = it.ms; slowestOut = i } }
                if (ms <= min) { if (!running) showProgress(); return }
                progressRows.removeAt(slowestOut)
                progressTop--
            }
        }
        progressRows += ProgressRow(ms, keep, time, result, sql, text)
        if (!keep) progressTop++
        if (!running) showProgress()
    }

    override fun runningChanged(running: Boolean) {
        if (!running) {
            if (runStartedAt != 0L) progressWallMs += System.currentTimeMillis() - runStartedAt
            runStartedAt = 0L
            showProgress()
        }
    }

    /** Переносит накопленный ход выполнения в таблицу и пишет итог над ней. */
    private fun showProgress() {
        clearHistoryRows()
        for ((i, r) in progressRows.withIndex()) pushHistoryRow(i, r.time, r.ms, r.result, r.sql, r.detail)
        refreshHistory()
        // ход виден целиком: выбрана последняя запись (на длинном скрипте выбор не ставится, список состоит из самых долгих)
        if (progressTotal <= PROGRESS_TOP && progressRows.isNotEmpty()) {
            val last = progressRows.size - 1
            selectHistoryRow(last)
        }
        progressSummary.isVisible = progressTotal > 0
        if (progressTotal == 0) return
        val wall = progressWallMs
        // как время в накладке выполнения: м:сс или ч:мм:сс; короче секунды в миллисекундах
        val sec = wall / 1000
        val time = if (wall < 1000) "$wall ${t("sql.col.ms")}" else if (sec >= 3600) "%d:%02d:%02d".format(sec / 3600, sec / 60 % 60, sec % 60) else "%d:%02d".format(sec / 60, sec % 60)
        val shown = progressRows.size - progressEvents
        progressSummary.text = "<html>" + (if (shown < progressTotal) t("sql.progress.summary.top", progressTotal.toString(), time, progressTop.toString())
            else t("sql.progress.summary", progressTotal.toString(), time)) + "</html>"
    }

    private fun clearProgress() {
        clearHistoryRows()
        progressRows.clear()
        progressTop = 0
        progressEvents = 0
        progressTotal = 0
        progressWallMs = 0
        progressSummary.isVisible = false
        refreshHistory()
    }

    // ---------- точки расширения ----------

    override fun toolbarItems(): List<java.awt.Component> = listOf(
        openFileButton, saveFileButton, JToolBar.Separator(),
        runButton, JToolBar.Separator(),
        resumeButton, formatButton, JToolBar.Separator(),
        stopButton, JToolBar.Separator(),
        commitButton, rollbackButton,
    )

    override fun statementsToRun(selected: String?): List<SqlStatement>? =
        ScriptParser.parse(selected ?: editor.text, if (selected != null) editor.selectionStart else 0)

    override fun addHistory(time: String, ms: Long, result: String, sql: String, detail: String, failed: Boolean, event: Boolean) = addProgress(time, ms, result, sql, detail, failed, event)

    override val readsAll: Boolean get() = true
    override fun banner() = ddlBanner
    override val metadataBannerShown: Boolean get() = ddlBanner.isVisible

    /** Прошлый запуск остановился на ошибке: при запуске с начала спрашиваем, не продолжить ли с места ошибки (выделенный фрагмент не спрашивает). */
    override fun restartChoice(): Int? {
        val at = failedOffset ?: return null
        if (editor.selectedText?.isNotBlank() == true) return null
        val resume = t("sql.restart.resume")
        val again = t("sql.restart.again")
        val answer = JOptionPane.showOptionDialog(
            this, t("sql.restart.text"), t("sql.restart.title"), JOptionPane.YES_NO_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE,
            null, arrayOf(resume, again, t("common.cancel")), resume,
        )
        return when (answer) {
            0 -> at
            1 -> null
            else -> RESTART_CANCELLED
        }
    }

    override fun refreshExtraControls() {
        resumeButton.isEnabled = !running && failedOffset != null
    }

    override fun pageChanged() {
        if (compareSelected && compareDirty) refreshCompare()
    }

    override fun onTextReplaced() {
        // прежние ошибка, место остановки и ход выполнения относились к другому тексту
        failedOffset = null
        clearProgress()
    }

    override fun onMoved() {
        failedOffset = null
        // версии объектов, сообщение о метаданных и отложенный пересчёт относились к прежней базе
        comparePanel.reset()
        compareDirty = true
        ddlAfterRun = false
        ddlBanner.isVisible = false
        if (compareSelected) refreshCompare()
    }

    override val blocksWhileRunning: Boolean get() = true
    override val showsResult: Boolean get() = false

    override fun runStarting(resume: Boolean) {
        runStartedAt = System.currentTimeMillis()
        failedOffset = null
        if (!resume) clearProgress()
    }

    /** У скрипта на вкладке «Текст» не видно ничего, поэтому итог сообщается всегда (если нет открытой транзакции: о ней спросит окно). */
    override fun reportSuccess() {
        if (!dirty) notices.success(t("notice.done"), always = true)
    }

    override fun runFinished(failed: Failed?) {
        failedOffset = failed?.stmt?.offset
        if (ddlAfterRun) showDdlOutcome()
    }

    /** Скрипт выполнен, а транзакция осталась открытой с изменениями: фиксирует только сам пользователь. */
    override fun afterRun(failed: Failed?, readRest: Boolean) {
        if (failed == null && dirty) SwingUtilities.invokeLater { askFinishScript() }
    }

    override fun statementFailed(stmt: SqlStatement) {
        failedOffset = stmt.offset
    }

    /** DDL зафиксирован во время запуска: сообщение о метаданных и пересчёт сравнения ждут конца запуска (переоткрывать соединения посреди скрипта нельзя). */
    private var ddlAfterRun = false

    override fun ddlFlushed() {
        comparePanel.forgetDb()
        compareDirty = true
        if (running) { ddlAfterRun = true; return }
        showDdlOutcome()
    }

    private fun showDdlOutcome() {
        ddlAfterRun = false
        ddlBanner.isVisible = true
        if (compareSelected) refreshCompare()
    }

    // последним: вкладки и кнопки собираются из полей выше
    init {
        stopButton.tipName = t("sql.stop.script")
        stopButton.tipDetail = t("sql.stop.script.tip")
        val bannerReopen = javax.swing.JButton(t("menu.reopenConnections")).apply { isFocusable = false }
        val bannerClose = javax.swing.JButton("×").apply { isFocusable = false }
        bannerReopen.addActionListener { ddlBanner.isVisible = false; reopenConnections() }
        bannerClose.addActionListener { ddlBanner.isVisible = false }
        val bannerButtons = javax.swing.JPanel(java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 6, 0))
        bannerButtons.isOpaque = false
        bannerButtons.add(bannerReopen)
        bannerButtons.add(bannerClose)
        ddlBanner.add(bannerButtons, BorderLayout.EAST)
        outlineTree.cellRenderer = object : javax.swing.tree.DefaultTreeCellRenderer() {
            override fun getTreeCellRendererComponent(tree: javax.swing.JTree, value: Any?, sel: Boolean, exp: Boolean, leaf: Boolean, row: Int, focus: Boolean): java.awt.Component {
                super.getTreeCellRendererComponent(tree, value, sel, exp, leaf, row, focus)
                val node = value as? javax.swing.tree.DefaultMutableTreeNode
                val data = node?.userObject
                val blue = if (sel) "inherit" else "#1a4fd6"
                if (node != null && data is OutlineCategory) {
                    icon = data.kind?.let { Icons.of(it) }
                    val title = data.kind?.title ?: t("outline.other")
                    text = "<html><b>${title.replace("<", "&lt;")}</b> <font color='$blue'>(${data.count})</font></html>"
                } else if (node != null && data is OutlineObject) {
                    icon = ((node.parent as? javax.swing.tree.DefaultMutableTreeNode)?.userObject as? OutlineCategory)?.kind?.let { Icons.of(it) } ?: Icons.action("run")
                    text = "<html>${data.name.replace("<", "&lt;")} <font color='$blue'>(${data.statements.size})</font></html>"
                } else if (data is OutlineStatement) {
                    icon = Icons.action("run")
                    text = data.label
                }
                return this
            }
        }
        outlineTree.addTreeSelectionListener {
            if (syncingOutline) return@addTreeSelectionListener
            val data = (outlineTree.lastSelectedPathComponent as? javax.swing.tree.DefaultMutableTreeNode)?.userObject
            val offset = (data as? OutlineStatement)?.offset ?: (data as? OutlineObject)?.takeIf { it.statements.size > 1 && isOtherGroup(outlineTree.lastSelectedPathComponent) }?.statements?.first()?.offset
            if (offset != null) showStatement(offset)
        }
        outlineTree.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mousePressed(e: java.awt.event.MouseEvent) = popup(e)
            override fun mouseReleased(e: java.awt.event.MouseEvent) = popup(e)

            private fun popup(e: java.awt.event.MouseEvent) {
                if (!e.isPopupTrigger) return
                val path = outlineTree.getPathForLocation(e.x, e.y) ?: return
                outlineTree.selectionPath = path
                val list = nodeStatements(path.lastPathComponent)
                if (list.isEmpty()) return
                javax.swing.JPopupMenu().apply {
                    add(Ui.item(t("outline.copy")) { copyStatements(list) }.apply { icon = Icons.action("copy") })
                    add(Ui.item(t("outline.comment")) { commentStatements(list) }.apply { icon = Icons.action("comment") })
                    add(Ui.item(t("outline.delete")) { deleteStatements(list) }.apply { icon = Icons.action("delete") })
                }.show(outlineTree, e.x, e.y)
            }
        })
        editor.document.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent) { outlineTimer.restart() }
            override fun removeUpdate(e: javax.swing.event.DocumentEvent) { outlineTimer.restart() }
            override fun changedUpdate(e: javax.swing.event.DocumentEvent) = Unit
        })
        addTextTab()
        pages.addTab(t("sql.tab.compare"), null, JPanel(BorderLayout()).apply { add(comparePanel) }, TabTips.text("sql.compare"))
        // вместо общей истории ход выполнения: что сделал каждый оператор последнего запуска (только в этой вкладке)
        addHistoryTab("sql.tab.progress", "sql.progress")
        historyHolder.add(progressSummary, BorderLayout.NORTH)
        showOutline()
        finishInit()
    }
}
