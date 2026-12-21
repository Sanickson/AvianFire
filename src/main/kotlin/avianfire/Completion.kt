package avianfire

import org.fife.ui.autocomplete.AutoCompletion
import org.fife.ui.autocomplete.AutoCompletionEvent
import org.fife.ui.autocomplete.BasicCompletion
import org.fife.ui.autocomplete.Completion
import org.fife.ui.autocomplete.CompletionCellRenderer
import org.fife.ui.autocomplete.CompletionProvider
import org.fife.ui.autocomplete.CompletionProviderBase
import org.fife.ui.autocomplete.ParameterizedCompletion
import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import java.awt.Point
import javax.swing.JList
import javax.swing.text.JTextComponent

private const val CTE_PREFIX = "CTE:"
private const val MAX_ITEMS = 300
private const val CHOICES_WIDTH = 760
private const val CHOICES_HEIGHT = 320

private val aliasStoppers = (
    "where left right inner outer join on set order group having union full cross natural returning rows plan with " +
        "using values select from into as and or when then else end window"
    ).split(' ').toSet()

internal const val IDENT = "(?:\"[^\"]+\"|[\\p{L}\\p{N}_$]+)"
private val tableRef = Regex("\\b(?:from|join|update|into)\\s+($IDENT)(?:\\s+(?:as\\s+)?($IDENT))?", RegexOption.IGNORE_CASE)
private val procRef = Regex("\\b(?:from|join)\\s+($IDENT)\\s*\\(", RegexOption.IGNORE_CASE)
private val aliasAfter = Regex("^\\s*(?:as\\s+)?($IDENT)", RegexOption.IGNORE_CASE)
private val commaRef = Regex(",\\s*($IDENT)\\s+(?:as\\s+)?($IDENT)", RegexOption.IGNORE_CASE)
private val dotContext = Regex("($IDENT)\\.([\\p{L}\\p{N}_$]*)$")
private val colonContext = Regex(":[\\p{L}\\p{N}_$]*$")
private val enteredWord = Regex("[\\p{L}\\p{N}_$]*$")

/** Порядок в списке: переменные (100), ключевые слова (95), поля (90) и объекты (80 и ниже), системные таблицы всегда в конце. */
private const val VARIABLE_RELEVANCE = 100
private const val KEYWORD_RELEVANCE = 95
private const val SYSTEM_RELEVANCE = 5
private const val LOADING_RELEVANCE = 1000
private const val TABLE_ORDER_RELEVANCE = 900

internal fun unquote(id: String) = if (id.length > 1 && id.startsWith("\"") && id.endsWith("\"")) id.substring(1, id.length - 1) else id.uppercase()

/** Поле таблицы в списке подсказок: имя, тип, домен и описание. */
class FieldCompletion(provider: CompletionProvider, val field: FieldHint, val tables: List<String>) :
    BasicCompletion(provider, field.name, tables.joinToString(", ")) {
    override fun getSummary() = "<html><b>${esc(tables.joinToString(", "))}.${esc(field.name)}</b><br>${esc(field.type)}" +
        (field.domain?.let { " : ${esc(it)}" } ?: "") + (field.description?.let { "<br>${esc(it)}" } ?: "")

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}

/** Строка поля: `Field  ИМЯ : ТИП : ДОМЕН  описание`, имя жирным. */
class FieldCellRenderer : CompletionCellRenderer() {
    override fun prepareForOtherCompletion(list: JList<*>, c: Completion, index: Int, selected: Boolean, hasFocus: Boolean) {
        if (c !is FieldCompletion) return super.prepareForOtherCompletion(list, c, index, selected, hasFocus)
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val f = c.field
        // ширина колонки по самому слову и шрифту строки (с запасом), без переноса: фиксированные 48 px на выбранной строке переносили «Поле»
        val label = t("completion.field")
        val labelWidth = getFontMetrics(font.deriveFont(java.awt.Font.BOLD)).stringWidth(label) + 14
        val sb = StringBuilder("<html><table cellspacing=0 cellpadding=0><tr><td nowrap width=").append(labelWidth).append('>').append(label)
            .append("</td><td><b>").append(esc(f.name)).append("</b> : ").append(esc(f.type))
        f.domain?.let { sb.append(" : ").append(esc(it)) }
        sb.append("&nbsp;&nbsp;<font color='gray'>[").append(esc(c.tables.joinToString(", "))).append("]</font>")
        f.description?.let { sb.append("&nbsp;&nbsp;<font color='gray'>").append(esc(it.lineSequence().first())).append("</font>") }
        sb.append("</td></tr></table>")
        text = sb.toString()
        setIconWithDefault(c)
        if (!selected) background = if (index % 2 == 0) background else getAlternateBackground()
    }
}

/** Провайдер подсказок: ключевые слова, объекты базы и столбцы (после `таблица.` или `алиас.`). */
class SqlCompletionProvider(
    private val objects: () -> List<CategoryData>?,
    private val db: () -> Db?,
    /** Таблица редактируемого триггера (для `new.` и `old.`); null, если это не редактор триггера. */
    private val triggerTable: () -> String? = { null },
    /** Переменные, которые можно подставлять в текст (имя и подпись): в запросе вкладки отладки это переменные выбранного кадра, в редакторе процедуры её параметры и переменные. */
    private val variables: () -> List<Pair<String, String>> = { emptyList() },
    /** Локальные подпрограммы процедуры, видимые в позиции курсора (имя и подпись). */
    private val localRoutines: () -> List<Pair<String, String>> = { emptyList() },
) : CompletionProviderBase() {
    /** Вызывается в потоке интерфейса, когда фоновое чтение полей таблицы закончилось. */
    @Volatile var onLoaded: () -> Unit = {}
    private val loader = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "avianfire-field-loader").apply { isDaemon = true } }
    private val loading = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val failed = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Ошибки чтения полей для текущего списка: без них при сбое список молча закрывался бы. Используется только в потоке интерфейса. */
    private val errors = LinkedHashSet<String>()

    /** Поля из кэша; если их там нет, чтение уходит в фон (удалённая база: не держим поток интерфейса), а пока возвращается null. */
    private fun fieldsOrLoad(table: String, pending: MutableSet<String>? = null): List<FieldHint>? {
        val d = db() ?: return emptyList()
        d.cachedFieldInfo(table)?.let { return it }
        val key = "${System.identityHashCode(d)}:${d.epoch}:${table.uppercase()}"
        failed[key]?.let { reason -> errors += "${table.uppercase()}: $reason"; return emptyList() }
        pending?.add(table)
        if (loading.add(key)) {
            loader.execute {
                // ошибка запоминается до смены состояния связи (ключ содержит d.epoch): иначе провайдер повторял бы чтение по кругу, а список
                // вечно показывал «Загрузка…»
                runCatching { BackgroundTasks.track(BackgroundTasks.Kind.AUTOCOMPLETE, t("bg.fields", table.uppercase()), d.displayName) { d.fieldInfo(table) } }.onFailure { failed[key] = it.message?.lineSequence()?.firstOrNull() ?: it.toString() }
                loading -= key
                javax.swing.SwingUtilities.invokeLater { onLoaded() }
            }
        }
        return null
    }

    /** Выражения `WITH` текущего оператора по имени в верхнем регистре (обновляются при каждом вызове подсказки; только поток интерфейса). */
    private var ctes: Map<String, Cte> = emptyMap()

    /** Поля таблицы, процедуры или CTE (ключ `CTE:ИМЯ`); null, пока читаются в фоне. */
    private fun fieldsOf(table: String, pending: MutableSet<String>?, visiting: Set<String> = emptySet()): List<FieldHint>? {
        if (!table.startsWith(CTE_PREFIX)) return fieldsOrLoad(table, pending)
        val key = table.removePrefix(CTE_PREFIX)
        val cte = ctes[key] ?: return emptyList()
        if (key in visiting) return emptyList()
        val seen = visiting + key
        val categories = objects().orEmpty()
        val sources = tablesIn(cte.body, categories).filter { it != table }
        fun resolved(qualifier: String) = listOfNotNull(resolveTable(qualifier, cte.body, categories)).filter { it != table }
        val out = ArrayList<FieldHint>()
        for (item in cte.items) {
            if (item.star != null) {
                (if (item.star.isEmpty()) sources else resolved(item.star)).forEach { out += fieldsOf(it, pending, seen).orEmpty() }
            } else if (item.name != null) {
                val from = if (item.qualifier != null) resolved(item.qualifier) else sources
                val src = item.col?.let { col -> from.firstNotNullOfOrNull { tb -> fieldsOf(tb, pending, seen)?.firstOrNull { it.name.equals(col, true) } } }
                out += FieldHint(item.name, src?.type ?: "", src?.domain, src?.description)
            }
        }
        val declared = cte.declared
        val named = if (declared == null) out else out.mapIndexed { i, f -> declared.getOrNull(i)?.let { FieldHint(unquote(it), f.type, f.domain, f.description) } ?: f }
        return named.distinctBy { it.name }
    }

    /** Заранее читает в фоне поля таблиц, упомянутых в операторе. */
    fun prefetch(statement: String) {
        tablesIn(statement, objects().orEmpty()).take(5).forEach { fieldsOrLoad(it) }
    }

    init {
        setAutoActivationRules(false, ".")
    }

    /** До этого момента подсказки сами не открываются: список только что закрылся (выбор или Esc), и набранное слово не должно открывать его снова. */
    @Volatile var quietUntil = 0L

    /** После точки всегда; иначе, если включено в настройках, когда набрано не меньше N символов слова (не в строке и не в комментарии). */
    override fun isAutoActivateOkay(tc: JTextComponent, offset: Int): Boolean {
        if (SettingsStore.current.autoCompleteDelay <= 0) return false
        val text = tc.text
        val end = (offset + 1).coerceIn(0, text.length)   // offset это позиция только что набранного символа
        if (end == 0) return false
        val before = text.substring(statementBounds(text, end).first, end)
        val last = before.last()
        // Точка открывает список всегда, в том числе сразу после закрытия прежнего: при наборе `new` список открыт, точка закрывает
        // его (событие закрытия включает паузу), и с паузой подсказка по полям не появлялась.
        if (last == '.') return !insideStringOrComment(before)
        if (System.currentTimeMillis() < quietUntil) return false
        if (last != '.') {
            val s = SettingsStore.current
            if (!(last.isLetterOrDigit() || last == '_')) return false
            if ((enteredWord.find(before)?.value?.length ?: 0) < s.autoCompleteChars.coerceAtLeast(1)) return false
            if (insideStringOrComment(before)) return false
            // слово ничему не соответствует (или поля ещё читаются и показать нечего, кроме «Загрузка…»): список не открывать, иначе он мигнёт и закроется
            return completionsAt(text, end).any { it.relevance < LOADING_RELEVANCE }
        }
        return !insideStringOrComment(before)
    }

    override fun getAlreadyEnteredText(comp: JTextComponent): String {
        val caret = comp.caretPosition
        val start = maxOf(0, caret - 200)
        val before = comp.getText(start, caret - start)
        return enteredWord.find(before)?.value ?: ""
    }

    override fun getCompletionsAt(comp: JTextComponent, p: Point): List<Completion> = emptyList()

    override fun getParameterizedCompletions(tc: JTextComponent): List<ParameterizedCompletion>? = null

    override fun getCompletionsImpl(comp: JTextComponent): List<Completion> = completionsAt(comp.text, comp.caretPosition)

    private fun completionsAt(text: String, caret: Int): List<Completion> {
        val (segStart, segEnd) = statementBounds(text, caret)
        val statement = text.substring(segStart, segEnd)
        val before = text.substring(segStart, caret)
        if (insideStringOrComment(before)) return emptyList()

        errors.clear()
        val prefix = enteredWord.find(before)?.value ?: ""
        val categories = objects().orEmpty()
        ctes = CteParser.parse(statement).associateBy { unquote(it.name) }
        val result = ArrayList<Completion>()
        fun add(name: String, desc: String, icon: javax.swing.Icon?, relevance: Int) {
            if (!matches(name, prefix)) return
            result += BasicCompletion(this, name, desc.ifEmpty { null }).also { it.icon = icon; it.relevance = relevance }
        }
        val pending = LinkedHashSet<String>()
        fun addFields(table: String, relevance: Int) {
            val infos = fieldsOf(table, pending).orEmpty()
            infos.forEach { f ->
                if (matches(f.name, prefix)) result += FieldCompletion(this, f, listOf(table.removePrefix(PROCEDURE_PREFIX).removePrefix(CTE_PREFIX))).also { it.icon = Icons.column(); it.relevance = relevance }
            }
        }
        /** Поля нескольких таблиц: одинаковые по имени, типу и домену сливаются в одну строку со списком таблиц. */
        fun addMergedFields(tables: List<String>, relevance: Int) {
            val merged = LinkedHashMap<List<String?>, Pair<FieldHint, MutableList<String>>>()
            tables.forEach { table ->
                fieldsOf(table, pending).orEmpty().filter { matches(it.name, prefix) }.forEach { f ->
                    merged.getOrPut(listOf(f.name, f.type, f.domain)) { f to ArrayList() }.second += table.removePrefix(CTE_PREFIX)
                }
            }
            merged.values.forEach { (f, list) ->
                val hint = if (f.description != null) f else list.firstNotNullOfOrNull { tb ->
                    if (ctes.containsKey(tb)) null else db()?.cachedFieldInfo(tb)?.firstOrNull { it.name == f.name && it.description != null }
                } ?: f
                result += FieldCompletion(this, hint, list).also { it.icon = Icons.column(); it.relevance = relevance }
            }
        }

        val dot = dotContext.find(before)
        if (dot != null) {
            val qualifier = dot.groupValues[1]
            val isNewOld = qualifier.equals("new", true) || qualifier.equals("old", true)
            val table = (if (isNewOld) triggerTable()?.takeIf { it.isNotBlank() } else null) ?: resolveTable(qualifier, statement, categories)
            table?.let { addFields(it, 100) }
            if (pending.isNotEmpty()) result += loadingItem(prefix)
            errors.forEach { result += errorItem(prefix, it) }
            // «как в таблице»: библиотека сама сортирует список по важности и имени, поэтому порядок задаётся убывающей важностью
            if (SettingsStore.current.fieldOrder == FieldOrder.TABLE.name) {
                result.filter { it.relevance == 100 }.forEachIndexed { i, c -> (c as org.fife.ui.autocomplete.AbstractCompletion).relevance = TABLE_ORDER_RELEVANCE - i.coerceAtMost(TABLE_ORDER_RELEVANCE - 200) }
                return result.sortedByDescending { it.relevance }.take(MAX_ITEMS)
            }
            return sorted(result)
        }

        // после двоеточия нужны только параметры и переменные
        if (colonContext.containsMatchIn(before)) {
            variables().forEach { (name, desc) -> add(name, desc, Icons.column(), VARIABLE_RELEVANCE) }
            if (result.isNotEmpty()) return sorted(result)
        }

        variables().forEach { (name, desc) -> add(name, desc, Icons.column(), VARIABLE_RELEVANCE) }
        localRoutines().forEach { (name, desc) -> add(name, desc, Icons.of(Kind.PROCEDURES), VARIABLE_RELEVANCE) }
        ctes.values.forEach { add(it.name, "WITH", Icons.of(Kind.VIEWS), 85) }
        // поля не предлагаются, пока набирается первое слово оператора (`select` перед запросом без `;` подтянул бы поля его таблиц);
        // началом оператора считается и слово после пустой строки: скрипты часто пишут без `;`
        val head = before.dropLast(prefix.length).replace(Regex("--[^\\n]*|/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        val firstWord = head.isBlank() || Regex("\\n[ \\t\\r]*\\n[ \\t]*$").containsMatchIn(head)
        if (!firstWord) addMergedFields(tablesIn(statement, categories).take(5), 90)
        for ((rank, kind) in defaultOrder.withIndex()) {
            categories.firstOrNull { it.kind == kind }?.names?.forEach { add(quoteIdentifier(it), kind.title, Icons.of(kind), if (kind == Kind.SYSTEM_TABLES) SYSTEM_RELEVANCE else 80 - rank) }
            if (result.size >= MAX_ITEMS * 2) break
        }
        if (prefix.isNotEmpty()) {
            val upper = prefix == prefix.uppercase() && prefix.any { it.isLetter() }
            val version = runCatching { db()?.version }.getOrNull() ?: FbVersion.LATEST
            FirebirdReference.highlighted(version).forEach { k ->
                val shown = if (upper) k.uppercase() else k
                val doc = FunctionDocs.find(k)
                if (doc == null || !matches(shown, prefix)) add(shown, "", null, KEYWORD_RELEVANCE)
                else result += BasicCompletion(this, shown, doc.signature, FunctionDocs.html(doc, version)).also { it.relevance = KEYWORD_RELEVANCE }
            }
        }
        if (pending.isNotEmpty()) result += loadingItem(prefix)
        errors.forEach { result += errorItem(prefix, it) }
        return sorted(result)
    }

    /** Строка с причиной, по которой поля не прочитаны; при выборе оставляет введённое слово как есть. */
    private fun errorItem(prefix: String, reason: String): Completion =
        BasicCompletion(this, prefix, t("completion.failed", reason)).also { it.relevance = LOADING_RELEVANCE }

    /** Строка «Загрузка…»: при выборе оставляет введённое слово как есть. */
    private fun loadingItem(prefix: String): Completion =
        BasicCompletion(this, prefix, t("completion.loading")).also { it.relevance = LOADING_RELEVANCE }

    private fun sorted(items: List<Completion>) = items.sortedWith(compareByDescending<Completion> { it.relevance }.thenBy { it.replacementText.lowercase() }).take(MAX_ITEMS)

    private fun matches(name: String, prefix: String) = prefix.isEmpty() || name.removePrefix("\"").startsWith(prefix, ignoreCase = true)

    private val defaultOrder = listOf(
        Kind.TABLES, Kind.VIEWS, Kind.PROCEDURES, Kind.INTERNAL_FUNCTIONS, Kind.PACKAGES,
        Kind.GENERATORS, Kind.EXCEPTIONS, Kind.DOMAINS, Kind.SYSTEM_TABLES,
    )

    /** Таблицы и представления, упомянутые в операторе (в порядке появления). */
    private fun tablesIn(statement: String, categories: List<CategoryData>): List<String> {
        val relations = relationNames(categories)
        val found = LinkedHashSet<String>()
        tableRef.findAll(statement).forEach { m -> relations[unquote(m.groupValues[1])]?.let { found += it } }
        commaRef.findAll(statement).forEach { m -> relations[unquote(m.groupValues[1])]?.let { found += it } }
        return found.toList()
    }

    private fun relationNames(categories: List<CategoryData>): Map<String, String> {
        val map = HashMap<String, String>()
        categories.filter { it.kind == Kind.TABLES || it.kind == Kind.VIEWS || it.kind == Kind.SYSTEM_TABLES }
            .forEach { c -> c.names.forEach { map[it.uppercase()] = it } }
        ctes.keys.forEach { map[it] = CTE_PREFIX + it }
        return map
    }

    /** Хранимые процедуры базы по имени в верхнем регистре. */
    private fun procedureNames(categories: List<CategoryData>): Map<String, String> =
        categories.filter { it.kind == Kind.PROCEDURES }.flatMap { it.names }.associateBy { it.uppercase() }

    /**
     * Процедуры, к которым обращаются в `FROM`/`JOIN` (`процедура(аргументы) алиас`, скобки с вложенными вызовами), по алиасу
     * (без алиаса по имени процедуры): значение это имя процедуры.
     */
    private fun procedureAliases(statement: String, categories: List<CategoryData>): Map<String, String> {
        val procedures = procedureNames(categories)
        val result = HashMap<String, String>()
        for (m in procRef.findAll(statement)) {
            val name = procedures[unquote(m.groupValues[1])] ?: continue
            var depth = 1
            var i = m.range.last + 1
            var quote = false
            while (i < statement.length && depth > 0) {
                val c = statement[i]
                if (c == '\'') quote = !quote
                else if (!quote) { if (c == '(') depth++ else if (c == ')') depth-- }
                i++
            }
            val alias = aliasAfter.find(statement.substring(i))?.groupValues?.get(1)?.takeIf { it.lowercase() !in aliasStoppers }
            result[unquote(alias ?: m.groupValues[1])] = name
        }
        return result
    }

    /** По имени или алиасу слева от точки находит таблицу; процедуру возвращает как `PROC:ИМЯ`. */
    private fun resolveTable(qualifier: String, statement: String, categories: List<CategoryData>): String? {
        val relations = relationNames(categories)
        val key = unquote(qualifier)
        relations[key]?.let { return it }
        procedureAliases(statement, categories)[key]?.let { return PROCEDURE_PREFIX + it }
        for (m in tableRef.findAll(statement)) {
            val alias = m.groupValues[2]
            if (alias.isNotEmpty() && alias.lowercase() !in aliasStoppers && unquote(alias) == key) {
                relations[unquote(m.groupValues[1])]?.let { return it }
            }
        }
        for (m in commaRef.findAll(statement)) {
            val alias = m.groupValues[2]
            if (alias.lowercase() !in aliasStoppers && unquote(alias) == key) {
                relations[unquote(m.groupValues[1])]?.let { return it }
            }
        }
        return null
    }

    /** Курсор внутри строки `'...'` или комментария. [before] текст оператора до курсора. */
    private fun insideStringOrComment(before: String): Boolean {
        var i = 0
        val n = before.length
        while (i < n) {
            when {
                before.startsWith("--", i) -> { val e = before.indexOf('\n', i); if (e < 0) return true else i = e + 1 }
                before.startsWith("/*", i) -> { val e = before.indexOf("*/", i + 2); if (e < 0) return true else i = e + 2 }
                before[i] == '\'' -> {
                    var j = i + 1
                    while (j < n) { if (before[j] == '\'') { if (j + 1 < n && before[j + 1] == '\'') j += 2 else break } else j++ }
                    if (j >= n) return true
                    i = j + 1
                }
                else -> i++
            }
        }
        return false
    }
}

/** Подключает к редактору автодополнение: Ctrl+Пробел, после точки и (по настройке) по мере набора слова. */
class CompletionSupport(
    private val editor: RSyntaxTextArea,
    objects: () -> List<CategoryData>?,
    db: () -> Db?,
    triggerTable: () -> String? = { null },
    variables: () -> List<Pair<String, String>> = { emptyList() },
    localRoutines: () -> List<Pair<String, String>> = { emptyList() },
) {
    private val provider = SqlCompletionProvider(objects, db, triggerTable, variables, localRoutines)
    /**
     * По умолчанию список с пустым словом перед кареткой не закрывается, а перерисовывается при каждом движении курсора стрелками
     * (после слова с пробелами он мигал). Закрывать его нужно, но не при дочитывании полей: там слово может быть пустым намеренно.
     */
    private class QuietAutoCompletion(private val source: CompletionProvider) : AutoCompletion(source) {
        private var closedAt = 0L
        private var keepEmpty = false

        init { setHideOnNoText(true) }

        /**
         * Стрелка влево или вправо обновляет список дважды подряд (слушатель каретки и действие самой стрелки): первый раз он закрывается
         * из-за пустого слова, второй раз открывается снова. Сразу после закрытия по пустому слову заново не открываем.
         */
        override fun refreshPopupWindow(): Int {
            val empty = source.getAlreadyEnteredText(textComponent).isEmpty()
            if (empty && isPopupVisible && !keepEmpty) closedAt = System.nanoTime()
            else if (empty && System.nanoTime() - closedAt < 200_000_000L) return textComponent.document.defaultRootElement.getElementIndex(textComponent.caretPosition)
            val wasVisible = isPopupVisible
            val result = super.refreshPopupWindow()
            if (!wasVisible && isPopupVisible) enforceSize()
            return result
        }

        /**
         * Новое окно подсказки библиотека сначала упаковывает по содержимому (около 270x145), затем задаёт нужный размер, и если окно
         * показывается сразу, нативное окно macOS успевает подтвердить прежние границы: размер откатывается внутри `Window.show`
         * (гонка, воспроизведена вне приложения на голой библиотеке: размер бывает то нужным, то упакованным). Окно создаётся заново
         * после каждого `install` (вкладка ушла из окна и вернулась). Поэтому первые доли секунды после показа размер проверяется
         * и при расхождении задаётся ещё раз; окно над строкой при этом остаётся прижатым к ней, у края экрана сдвигается влево.
         */
        private fun enforceSize() {
            var ticks = 0
            javax.swing.Timer(30) { e ->
                val w = java.awt.Window.getWindows().firstOrNull { it.isShowing && it.javaClass.simpleName == "AutoCompletePopupWindow" }
                if (w == null || ++ticks > 8) { (e.source as javax.swing.Timer).stop(); return@Timer }
                if (w.width == CHOICES_WIDTH && w.height == CHOICES_HEIGHT) return@Timer
                val above = textComponent?.let { tc ->
                    runCatching { w.y < tc.locationOnScreen.y + tc.modelToView2D(tc.caretPosition).bounds.y }.getOrDefault(false)
                } ?: false
                val oldBottom = w.y + w.height
                setChoicesWindowSize(CHOICES_WIDTH, CHOICES_HEIGHT)
                val screen = w.graphicsConfiguration?.bounds
                val x = if (screen != null) w.x.coerceAtMost(screen.x + screen.width - w.width).coerceAtLeast(screen.x) else w.x
                w.setLocation(x, if (above) oldBottom - w.height else w.y)
            }.apply { isRepeats = true; start() }
        }

        fun refreshKeepingEmpty() {
            keepEmpty = true
            setHideOnNoText(false)
            try { doCompletion() } finally { setHideOnNoText(true); keepEmpty = false }
        }
    }

    private val completion = QuietAutoCompletion(provider).apply {
        listCellRenderer = FieldCellRenderer()
        addAutoCompletionListener { if (it.eventType == AutoCompletionEvent.Type.POPUP_HIDDEN) provider.quietUntil = System.currentTimeMillis() + 300 }
        isAutoActivationEnabled = true
        autoActivationDelay = SettingsStore.current.autoCompleteDelay.coerceAtLeast(50)
        autoCompleteSingleChoices = false
        // окно с описанием функции справа от списка включается клавишей переключения (у остальных подсказок описания нет)
        descWindowVisibility = org.fife.ui.autocomplete.DescWindowVisibility.ON_DEMAND
        setChoicesWindowSize(CHOICES_WIDTH, CHOICES_HEIGHT)
    }

    private val prefetchTimer = javax.swing.Timer(400) {
        val text = editor.text
        val caret = editor.caretPosition.coerceIn(0, text.length)
        val (start, end) = statementBounds(text, caret)
        provider.prefetch(text.substring(start, end))
    }.apply { isRepeats = false }

    private val prefetchListener = object : javax.swing.event.DocumentListener {
        override fun insertUpdate(e: javax.swing.event.DocumentEvent) = prefetchTimer.restart()
        override fun removeUpdate(e: javax.swing.event.DocumentEvent) = prefetchTimer.restart()
        override fun changedUpdate(e: javax.swing.event.DocumentEvent) {}
    }

    fun install() {
        completion.install(editor)
        // настройка меняется в диалоге, пока редактор открыт: задержка применяется, когда в него возвращается фокус
        editor.addFocusListener(object : java.awt.event.FocusAdapter() {
            override fun focusGained(e: java.awt.event.FocusEvent) {
                completion.autoActivationDelay = SettingsStore.current.autoCompleteDelay.coerceAtLeast(50)
            }
        })
        provider.onLoaded = { if (completion.isPopupVisible) completion.refreshKeepingEmpty() }
        editor.document.addDocumentListener(prefetchListener)
    }

    fun uninstall() {
        prefetchTimer.stop()
        editor.document.removeDocumentListener(prefetchListener)
        completion.uninstall()
    }

    fun complete() = completion.doCompletion()
}

/**
 * Границы оператора вокруг [caret]: начало после ближайшей `;` слева и позиция `;` справа. `;` внутри строкового литерала,
 * имени в кавычках и комментария границей не считается (иначе `'a;b'` выше по тексту ломало разбор и подсказки пропадали).
 */
/**
 * Начало оператора для курсора [caret], без разбора всего текста от начала: читается не больше [back] знаков назад (от начала строки).
 * В скрипте на миллионы знаков полный разбор на каждое движение курсора заметно тормозил подсказки; цена: если окно начинается внутри
 * литерала или комментария, место найдено неточно (подсказки это не ломает: дальше проверяется только свой оператор).
 */
internal fun statementStart(text: String, caret: Int, back: Int = 60_000): Int {
    val c = caret.coerceIn(0, text.length)
    if (c <= back) return statementBounds(text, c).first
    var from = c - back
    val nl = text.indexOf('\n', from)
    if (nl in 0 until c) from = nl + 1
    var start = from
    var i = from
    while (i < c) {
        val ch = text[i]
        when {
            ch == ';' -> { start = i + 1; i++ }
            text.startsWith("--", i) -> { val e = text.indexOf('\n', i); i = if (e < 0) c else e + 1 }
            text.startsWith("/*", i) -> { val e = text.indexOf("*/", i + 2); i = if (e < 0) c else e + 2 }
            ch == '\'' || ch == '"' -> {
                var j = i + 1
                while (j < text.length) { if (text[j] == ch) { if (j + 1 < text.length && text[j + 1] == ch) j += 2 else break } else j++ }
                i = j + 1
            }
            else -> i++
        }
    }
    return start
}

internal fun statementBounds(text: String, caret: Int): Pair<Int, Int> {
    val n = text.length
    val c = caret.coerceIn(0, n)
    var start = 0
    var i = 0
    while (i < n) {
        val ch = text[i]
        when {
            ch == ';' -> { if (i >= c) return start to i; start = i + 1; i++ }
            text.startsWith("--", i) -> { val e = text.indexOf('\n', i); i = if (e < 0) n else e + 1 }
            text.startsWith("/*", i) -> { val e = text.indexOf("*/", i + 2); i = if (e < 0) n else e + 2 }
            ch == '\'' || ch == '"' -> {
                var j = i + 1
                while (j < n) { if (text[j] == ch) { if (j + 1 < n && text[j + 1] == ch) j += 2 else break } else j++ }
                i = j + 1
            }
            else -> i++
        }
    }
    return start to n
}
