package avianfire

/** Результат перевода одного вызова UDF в выражение на встроенных функциях. */
sealed class Translation {
    /**
     * [text] это выражение в виде вызова функции (можно подставлять в любое место без скобок), [nonNull] говорит, что результат
     * не бывает NULL (внешние функции rfunc его почти не возвращают), [double] что UDF возвращала DOUBLE PRECISION
     * (встроенная функция может вернуть точное число, и деление поменяет смысл), [note] ключ пояснения для отчёта.
     */
    class Ok(
        val text: String, val nonNull: Boolean = true, val double: Boolean = false, val note: String? = null,
        /** Хранимые функции `RFUNC_*`, нужные только этому вызову (правило само выбирает форму замены по аргументам). */
        val helpers: Set<String> = emptySet(),
        /** Замена 1-в-1: только другое имя, аргументы те же и в том же порядке (`NAME(:p1, :p2)`); такой вызов переписывается с исходными переносами строк и отступами. */
        val oneToOne: Boolean = false,
    ) : Translation()

    /** Вызов не переводится автоматически; [reason] ключ сообщения, [detail] подставляется в него. */
    class No(val reason: String, val detail: String? = null) : Translation()

    /** Вызов оставлен как есть, потому что скрипт строится только для одного варианта замены ([VariantChoice]), а этот вызов подходит под другой. */
    object Skip : Translation()
}

/** Условия, от которых зависит текст замены. */
class RuleContext(val version: FbVersion)

/**
 * Аргумент вызова UDF. Вложенные вызовы к этому моменту уже переведены. NULL во внешних функциях rfunc превращается в 0 или
 * пустую строку, встроенные функции возвращают NULL, поэтому [str] и [num] оборачивают аргумент в `coalesce`, если нельзя доказать,
 * что значение не NULL (литерал, уже обёрнутое, результат перевода, вызов функции rfunc, которая NULL не возвращает).
 */
class CallArg(raw: String, translatedWhole: Boolean = false) {
    /**
     * Текст аргумента как в исходнике, вместе с комментариями. Если он кончается строчным комментарием, после него стоит перенос строки,
     * иначе комментарий съел бы всё, что подставляется следом (запятую, скобку).
     */
    val text: String = raw.trim().let { if (UdfText.endsInLineComment(it)) it + "\n" else it }

    /** Тот же аргумент без комментариев: по нему решается, литерал это, простое ли выражение и может ли оно быть NULL. */
    private val core: String = UdfText.stripComments(text).first.trim()

    val intLiteral: Int? = if (NUMBER_INT.matches(core)) core.toIntOrNull() else null
    val numberLiteral: Boolean = NUMBER.matches(core)
    val stringLiteral: Boolean = core.length >= 2 && core[0] == '\'' && UdfText.stringEnd(core, 0) == core.length

    /** Выражение из одного идентификатора, числа, строки или вызова функции: его можно подставлять без скобок. */
    val simple: Boolean = numberLiteral || stringLiteral || IDENT_PATH.matches(core) || UdfText.wholeCall(core) != null

    val nonNull: Boolean = numberLiteral || stringLiteral || translatedWhole || UdfText.wholeCall(core)?.let {
        it.equals("COALESCE", true) || it.uppercase() in RfuncRules.neverNull
    } == true

    /** Текст для подстановки в операцию: сложное выражение в скобках. */
    fun operand(): String = if (simple) text else "($text)"

    /**
     * Строковый аргумент: NULL превращается в пустую строку, как в UDF. Пустая строка по умолчанию приведена к VARCHAR ([EMPTY_VARCHAR]): у
     * `coalesce(x, '')` для аргумента типа CHAR(n) тип результата CHAR(n), и NULL дал бы n пробелов, а UDF возвращала пустую строку.
     * Достаточно одной ветки VARCHAR: тип результата определяется по всем веткам сразу, а обычные значения аргумента не меняются.
     */
    fun str(): String = if (nonNull) operand() else "coalesce($text, $EMPTY_VARCHAR)"

    /** Числовой аргумент: NULL превращается в 0, как в UDF. */
    fun num(): String = if (nonNull) operand() else "coalesce($text, 0)"

    companion object {
        /** Пустая строка типа VARCHAR: подставляется вместо `''` в `coalesce` и ветках, чтобы NULL не превращался в пробелы у аргументов CHAR. */
        const val EMPTY_VARCHAR = "cast('' as varchar(1))"

        private val NUMBER_INT = Regex("-?\\d+")
        private val NUMBER = Regex("-?\\d+(\\.\\d+)?")
        private val IDENT_PATH = Regex(":?[A-Za-z_][A-Za-z_0-9$]*(\\.[A-Za-z_][A-Za-z_0-9$]*)?")
    }
}

/** Правило замены внешней функции [name] из [arity] аргументов. [minVersion] нужная версия сервера, [helpers] хранимые функции, которые должен создать скрипт. */
class UdfRule(
    val name: String,
    val arity: Int,
    val minVersion: FbVersion = FbVersion.V2_5,
    val helpers: Set<String> = emptySet(),
    /** Хранимые функции, которые нужны только при некоторых аргументах: скрипт создаёт их, если такой вызов встретился ([Translation.Ok.helpers]). */
    val optionalHelpers: Set<String> = emptySet(),
    /** Ключ пояснения под образцом замены в окне (чего образец не показывает), например про приведение литералов; null: пояснения нет. */
    val proposalNote: String? = null,
    /** Частные случаи замены по литералам: ключ условия и пробные аргументы (`:p2` остаётся как есть); в образце они идут перед общим видом. */
    val variants: List<RuleVariant> = emptyList(),
    /** Запасной вариант замены, если он есть: вкладка «Альтернатива» окна показывает его и чем он хуже рекомендованного; годится для любой версии сервера. */
    val alternative: UdfAlternative? = null,
    val translate: (RuleContext, List<CallArg>) -> Translation,
)

/**
 * Частный случай нашей замены по виду аргументов: [sample] пробные аргументы для образца (`'…'` вместо литерала,
 * `:p2` остаётся), [conditions] условия, при которых правило даёт именно этот вид (те же, что проверяет само правило: по ним строится скрипт под условие).
 */
class RuleVariant(val sample: List<String>, val conditions: Map<Int, UdfTemplate.ArgKind>)

/**
 * Не рекомендованный, но допустимый вариант замены: шаблон в формате [UdfTemplate] (с условиями по литералам, если нужны) и ключ пояснения
 * [noteKey], чем он хуже рекомендованного (`udf.alt.*`). Рекомендация всегда одна и без условий, разбираться с условиями предлагает вкладка «Альтернатива».
 */
class UdfAlternative(val noteKey: String, val template: String)

/** Место в тексте, которое не удалось перевести. [reason] ключ сообщения (`udf.problem.*`). */
/** Вызов, у которого замена ведёт себя иначе, чем UDF ([key] ключ пояснения `udf.note.*`). */
class NoteHit(val key: String, val line: Int, val snippet: String, val function: String = "")

class RewriteProblem(val line: Int, val function: String, val reason: String, val detail: String?, val snippet: String)

/** Итог поиска вызовов без перевода: сколько раз каждая функция вызвана в тексте и сколько раз встретилась внутри текстовых литералов (`EXECUTE STATEMENT`). */
class ScanResult(val calls: Map<String, Int>, val inStrings: Map<String, Int>, val snippets: Map<String, List<String>> = emptyMap()) {
    val isEmpty: Boolean get() = calls.isEmpty() && inStrings.isEmpty()
}

class RewriteResult(
    val text: String,
    /** Сколько вызовов каждой функции заменено. */
    val replaced: Map<String, Int>,
    val problems: List<RewriteProblem>,
    /** Ключи пояснений (`udf.note.*`) и сколько раз они сработали. */
    val notes: Map<String, Int>,
    /** Места, где сработали пояснения: строка текста объекта и фрагмент вызова. */
    val noteHits: List<NoteHit> = emptyList(),
    /** Хранимые функции, которые понадобились переписанным вызовам ([Translation.Ok.helpers]). */
    val helpers: Set<String> = emptySet(),
    /** Вызовы, оставленные как есть, потому что подходят под другой вариант замены ([Translation.Skip]). */
    val skipped: Int = 0,
) {
    val replacedCount: Int get() = replaced.values.sum()
    val changed: Boolean get() = replaced.isNotEmpty()
}

/**
 * Приводить ли к DOUBLE PRECISION результат функций, которые у UDF были вещественными. В скрипт попадает ровно то, что показано в образце замены
 * («Станет»), поэтому по умолчанию [NEVER]: приведения нет. Остальные режимы нужны только тестам: [ALWAYS] приводит всегда (при целых аргументах `abs`,
 * `floor`, `maxvalue` возвращают целое, и `ABS(a) / 2` было бы целочисленным делением), [NEAR_DIVISION] приводит только вплотную к `/`.
 */
enum class DoubleCasts { NEAR_DIVISION, ALWAYS, NEVER }

/**
 * Заменяет вызовы внешних функций на встроенные. Разбор идёт по тексту с учётом строк, комментариев и кавычек:
 * вызов должен стоять вне их, имя не должно быть частью другого слова, переменной (`:Z`) или поля (`T.Z`). Вызов внутри строки
 * (`EXECUTE STATEMENT '... Z(...)'`) не меняется, но попадает в отчёт.
 */
class UdfRewriter(
    private val rules: Map<String, UdfRule>,
    private val version: FbVersion,
    private val doubles: DoubleCasts = DoubleCasts.NEVER,
    /** После каждой заменённой внешней вызова (самого внешнего, вложенные входят в его текст) ставит комментарий `/* замена UDF: исходный вызов */`: через время в коде процедуры не понять, откуда он взялся. */
    private val annotate: Boolean = false,
    /** Вызовы хранимых процедур (`EXECUTE PROCEDURE p(...)`, `FROM p(...)`, `JOIN p(...)`), а не функций: замена вызова процедуры другой. */
    private val procedures: Boolean = false,
    /** Начало текста пометки у заменённого вызова (`замена UDF: исходный вызов`). */
    private val annotationLabel: String = "замена UDF",
) {
    private val ctx = RuleContext(version)

    private class State(val source: String, val only: Set<String>, val scanOnly: Boolean = false, val annotate: Boolean = false) {
        /** Глубина вложенности: аргументы заменяемого вызова обрабатываются на глубине больше нуля, комментарий ставится только у внешнего вызова. */
        var depth = 0
        val hits = LinkedHashMap<String, Int>()
        val stringHits = LinkedHashMap<String, Int>()
        val stringSnippets = LinkedHashMap<String, MutableList<String>>()
        val replaced = LinkedHashMap<String, Int>()
        val problems = ArrayList<RewriteProblem>()
        val notes = LinkedHashMap<String, Int>()
        val noteHits = ArrayList<NoteHit>()
        val helpers = LinkedHashSet<String>()
        var skipped = 0
        fun line(pos: Int) = 1 + source.substring(0, pos.coerceIn(0, source.length)).count { it == '\n' }
    }

    /** Результат обработки куска текста: текст и признак, что он целиком один переведённый вызов с результатом не NULL. */
    private class Piece(val text: String, val wholeNonNull: Boolean, val skipped: Boolean = false, val fromRecommendation: Boolean = false)

    fun rewrite(source: String, only: Set<String>): RewriteResult {
        val st = State(source, only.mapTo(HashSet()) { it.uppercase() }, annotate = annotate)
        val out = process(source, 0, st)
        return RewriteResult(out.text, st.replaced, st.problems, st.notes, st.noteHits, st.helpers, st.skipped)
    }

    /**
     * Находит вызовы функций [names] в [source], ничего не переводя: тот же разбор, что у [rewrite] (строки, комментарии, кавычки,
     * `:перем`, `т.поле`, `FROM`/`JOIN`/`PROCEDURE` перед именем, встроенная форма `TRIM(... FROM ...)`), поэтому найденное совпадает с тем,
     * что [rewrite] попытается заменить. Вызов внутри литерала считается отдельно.
     */
    fun scan(source: String, names: Set<String>): ScanResult {
        val st = State(source, names.mapTo(HashSet()) { it.uppercase() }, scanOnly = true)
        if (st.only.isNotEmpty()) process(source, 0, st)
        return ScanResult(st.hits, st.stringHits, st.stringSnippets)
    }

    private fun process(text: String, base: Int, st: State): Piece {
        val out = StringBuilder()
        var calls = 0
        var soleNonNull = false
        var outside = false // есть что-то кроме одного вызова (и пробелов)
        var prevWord = ""
        // слова перед открытыми скобками: `FROM` внутри `TRIM(... FROM x)`, `SUBSTRING(... FROM x)`, `EXTRACT(... FROM x)` это не `FROM` запроса
        val parens = ArrayList<String>()
        fun tableContext() = prevWord in NOT_UDF_CONTEXT && !(prevWord == "FROM" && parens.lastOrNull() in FROM_IN_FUNCTION)
        // функция вызывается в выражении, процедура после `PROCEDURE`, `FROM` или `JOIN`
        fun callContext() = if (procedures) tableContext() else !tableContext()
        var i = 0
        val n = text.length
        fun copy(s: CharSequence) { out.append(s); if (s.any { !it.isWhitespace() }) outside = true }
        while (i < n) {
            val c = text[i]
            when {
                c == '\'' -> {
                    val j = UdfText.stringEnd(text, i)
                    val lit = text.substring(i, j)
                    scanLiteral(lit, base + i, st)
                    copy(lit); i = j; prevWord = ""
                }
                c == '-' && text.startsWith("--", i) -> { val j = text.indexOf('\n', i).let { if (it < 0) n else it }; copy(text.substring(i, j)); i = j }
                c == '/' && text.startsWith("/*", i) -> { val j = text.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 }; copy(text.substring(i, j)); i = j }
                c == '"' -> { val j = text.indexOf('"', i + 1).let { if (it < 0) n else it + 1 }; copy(text.substring(i, j)); i = j; prevWord = "" }
                UdfText.identStart(c) -> {
                    var j = i
                    while (j < n && UdfText.identPart(text[j])) j++
                    val word = text.substring(i, j)
                    val up = word.uppercase()
                    val qualified = i > 0 && (text[i - 1] == '.' || text[i - 1] == ':')
                    var k = j
                    while (k < n && text[k].isWhitespace()) k++
                    if (st.scanOnly && up in st.only && !qualified && callContext() && k < n && text[k] == '(') {
                        // только счёт: вложенные вызовы в скобках просматриваются дальше тем же проходом
                        val end = UdfText.callEnd(text, k)
                        val builtin = end != null && end.args.size == 1 && up in BUILTIN_SYNTAX_FIRST && UdfText.isBuiltinTrim(text.substring(end.args[0].first, end.args[0].last + 1))
                        if (!builtin) st.hits.merge(up, 1, Int::plus)
                    } else if (up in st.only && !qualified && callContext() && k < n && text[k] == '(') {
                        val end = UdfText.callEnd(text, k)
                        val translated = if (end == null) {
                            st.problems += RewriteProblem(st.line(base + i), up, "udf.problem.unbalanced", null, snippet(text, i, minOf(n, i + 60)))
                            null
                        } else call(text, base, i, k, end, up, st)
                        if (translated != null) {
                            val (res, endPos) = translated
                            if (res.skipped) { copy(res.text); i = endPos; prevWord = ""; continue }
                            out.append(res.text)
                // рекомендация вызовом хранимой функции RFUNC_* это замена один в один (был StrPos, стал RFUNC_STRPOS): пометка ничего не добавила бы;
                            // выражения, альтернатива и своя замена (в том числе вида rfunc_f(:p2, :p1)) помечаются
                            if (st.annotate && st.depth == 0 && !res.fromRecommendation) out.append(" /* ").append(wasComment(text.substring(i, endPos))).append(" */")
                            calls++; soleNonNull = res.wholeNonNull
                            i = endPos; prevWord = ""
                            continue
                        }
                        if (end != null) { copy(text.substring(i, end.close + 1)); i = end.close + 1; prevWord = ""; continue }
                    }
                    copy(word); i = j; prevWord = up
                }
                else -> {
                    if (c == '(') parens += prevWord else if (c == ')' && parens.isNotEmpty()) parens.removeAt(parens.size - 1)
                    out.append(c); if (!c.isWhitespace()) { outside = true; prevWord = "" }; i++
                }
            }
        }
        return Piece(out.toString(), calls == 1 && !outside && soleNonNull)
    }

    /** Переводит вызов, начавшийся на [nameStart]. null: вызов оставлен как есть (проблема уже записана). */
    private fun call(text: String, base: Int, nameStart: Int, paren: Int, end: UdfText.CallEnd, name: String, st: State): Pair<Piece, Int>? {
        if (end.args.size == 1 && name in BUILTIN_SYNTAX_FIRST && UdfText.isBuiltinTrim(text.substring(end.args[0].first, end.args[0].last + 1))) return null
        val line = st.line(base + nameStart)
        val whole = text.substring(nameStart, end.close + 1)
        val rule = rules[name]
        if (rule == null) {
            st.problems += RewriteProblem(line, name, "udf.problem.noRule", null, snippet(whole))
            return null
        }
        if (end.args.size != rule.arity) {
            st.problems += RewriteProblem(line, name, "udf.problem.arity", "${end.args.size} / ${rule.arity}", snippet(whole))
            return null
        }
        val args = end.args.map { range ->
            st.depth++
            try {
                val p = process(text.substring(range.first, range.last + 1), base + range.first, st)
                CallArg(p.text, p.wholeNonNull)
            } finally {
                st.depth--
            }
        }
        when (val r = rule.translate(ctx, args)) {
            Translation.Skip -> {
                // вызов остаётся, но вложенные в аргументы вызовы уже переведены: текст собирается из исходного, где вместо аргументов их переведённый вид
                st.skipped++
                if (end.args.isEmpty()) return Piece(whole, false, skipped = true) to (end.close + 1)
                val sb = StringBuilder(text.substring(nameStart, end.args.first().first))
                end.args.forEachIndexed { idx, range ->
                    val raw = text.substring(range.first, range.last + 1)
                    sb.append(raw.takeWhile { it.isWhitespace() }).append(args[idx].text).append(raw.takeLastWhile { it.isWhitespace() })
                    sb.append(text, range.last + 1, end.args.getOrNull(idx + 1)?.first ?: (end.close + 1))
                }
                return Piece(sb.toString(), false, skipped = true) to (end.close + 1)
            }
            is Translation.No -> {
                st.problems += RewriteProblem(line, name, r.reason, r.detail, snippet(whole))
                return null
            }
            is Translation.Ok -> {
                var res = r.text
                if (r.double && needsDoubleCast(text, nameStart, end.close)) res = "cast($res as double precision)"
                st.replaced.merge(name, 1, Int::plus)
                st.helpers += r.helpers
                r.note?.let { if (it !in RfuncRules.SILENT_NOTES) st.notes.merge(it, 1, Int::plus); st.noteHits += NoteHit(it, line, snippet(whole), name) }
                // замена из рекомендации вызовом хранимой функции RFUNC_* (шаблоны альтернативы и своей замены помечены udf.note.custom)
                val fromRecommendation = r.note != "udf.note.custom" && res.startsWith("RFUNC_", ignoreCase = true)
                // замена 1-в-1 (правило само сказало, что меняется только имя): остальное остаётся как в исходнике, включая переносы строк и отступы
                if (r.oneToOne && end.args.isNotEmpty() && res.contains('(')) {
                    val head = res.substringBefore('(')
                    if (res == head + "(" + args.joinToString(", ") { it.text } + ")") {
                        val sb = StringBuilder(head).append(text, paren, end.args.first().first)
                        end.args.forEachIndexed { idx, range ->
                            val raw = text.substring(range.first, range.last + 1)
                            val arg = args[idx].text
                            // после строчного комментария в конце аргумента перенос уже добавлен: из исходных пробелов он не повторяется
                            val trailing = raw.takeLastWhile { it.isWhitespace() }.let { if (arg.endsWith("\n")) it.substringAfter('\n', "") else it }
                            sb.append(raw.takeWhile { it.isWhitespace() }).append(arg).append(trailing)
                            sb.append(text, range.last + 1, end.args.getOrNull(idx + 1)?.first ?: (end.close + 1))
                        }
                        return Piece(sb.toString(), r.nonNull, fromRecommendation = fromRecommendation) to (end.close + 1)
                    }
                }
                return Piece(res, r.nonNull, fromRecommendation = fromRecommendation) to (end.close + 1)
            }
        }
    }

    private fun needsDoubleCast(text: String, start: Int, close: Int): Boolean = when (doubles) {
        DoubleCasts.ALWAYS -> true
        DoubleCasts.NEVER -> false
        DoubleCasts.NEAR_DIVISION -> {
            var p = start - 1
            while (p >= 0 && text[p].isWhitespace()) p--
            var q = close + 1
            while (q < text.length && text[q].isWhitespace()) q++
            val before = p >= 0 && text[p] == '/' && !(p > 0 && text[p - 1] == '*')
            val after = q < text.length && text[q] == '/' && !(q + 1 < text.length && (text[q + 1] == '*' || text[q + 1] == '/'))
            before || after
        }
    }

    /** Имя из [only] перед скобкой внутри текстового литерала: запрос в `EXECUTE STATEMENT`, автоматически не меняется. */
    private fun scanLiteral(lit: String, base: Int, st: State) {
        if (st.only.isEmpty()) return
        for (m in LITERAL_CALL.findAll(lit)) {
            val word = m.groupValues[1].uppercase()
            if (word in st.only && st.scanOnly) {
                st.stringHits.merge(word, 1, Int::plus)
                val list = st.stringSnippets.getOrPut(word) { ArrayList() }
                if (list.size < 3) list += snippet(lit, m.range.first, minOf(lit.length, m.range.first + 60))
            }
            else if (word in st.only) st.problems += RewriteProblem(st.line(base + m.range.first), word, "udf.problem.inString", null, snippet(lit, m.range.first, minOf(lit.length, m.range.first + 60)))
        }
    }

    /** Текст комментария «замена UDF: …»: исходный вызов в одну строку; последовательность закрытия комментария внутри него (например, в строковом литерале) разрывается пробелом, иначе комментарий закончился бы раньше; длинный вызов обрезается. */
    private fun wasComment(original: String): String {
        val one = original.replace(Regex("\\s+"), " ").trim().replace("*/", "* /")
        return "$annotationLabel: " + if (one.length > MAX_WAS) one.take(MAX_WAS - 1) + "…" else one
    }

    private fun snippet(s: String, from: Int = 0, to: Int = s.length): String =
        s.substring(from, minOf(to, s.length)).replace(Regex("\\s+"), " ").let { if (it.length > 80) it.take(80) + "…" else it }

    private companion object {
        /** Перед этими словами имя это процедура или запрос, а не вызов функции: `EXECUTE PROCEDURE c(...)`, `FROM c(...)`. */
        val NOT_UDF_CONTEXT = setOf("PROCEDURE", "FROM", "JOIN")

        /** Встроенные функции с `FROM` внутри скобок: после него стоит обычное выражение, в том числе вызов UDF. */
        val FROM_IN_FUNCTION = setOf("TRIM", "SUBSTRING", "EXTRACT")

        /** Имена UDF, совпадающие со встроенной функцией, у которой есть своя форма записи (`TRIM(BOTH ' ' FROM x)`). */
        val BUILTIN_SYNTAX_FIRST = setOf("TRIM", "LONGTRIM", "LTRIM", "RTRIM")
        /** Длиннее исходный вызов в комментарии «замена UDF» обрезается. */
        const val MAX_WAS = 160
        val LITERAL_CALL = Regex("(?<![A-Za-z_0-9$.:])([A-Za-z_][A-Za-z_0-9$]*)\\s*\\(")
    }
}

/** Разбор текста PSQL на уровне строк, комментариев и скобок. */
object UdfText {
    fun identStart(c: Char) = c.isLetter() || c == '_'
    fun identPart(c: Char) = c.isLetterOrDigit() || c == '_' || c == '$'

    /** Индекс сразу после строкового литерала, начавшегося на [start] (удвоенная кавычка внутри не закрывает его). */
    fun stringEnd(s: String, start: Int): Int {
        var j = start + 1
        while (j < s.length) {
            if (s[j] == '\'') {
                if (j + 1 < s.length && s[j + 1] == '\'') { j += 2; continue }
                return j + 1
            }
            j++
        }
        return s.length
    }

    /** Конец вызова: индекс закрывающей скобки [close] и диапазоны аргументов (по одному на запятую верхнего уровня). */
    class CallEnd(val close: Int, val args: List<IntRange>, val hasComment: Boolean)

    /** Разбирает вызов с открывающей скобкой на [open]; null, если скобка не закрыта. */
    fun callEnd(s: String, open: Int): CallEnd? {
        var depth = 0
        var argStart = open + 1
        var comment = false
        val args = ArrayList<IntRange>()
        var i = open
        while (i < s.length) {
            val c = s[i]
            when {
                c == '\'' -> { i = stringEnd(s, i); continue }
                c == '"' -> { i = s.indexOf('"', i + 1).let { if (it < 0) return null else it + 1 }; continue }
                c == '-' && s.startsWith("--", i) -> { comment = true; i = s.indexOf('\n', i).let { if (it < 0) s.length else it }; continue }
                c == '/' && s.startsWith("/*", i) -> { comment = true; i = s.indexOf("*/", i + 2).let { if (it < 0) return null else it + 2 }; continue }
                c == '(' -> depth++
                c == ')' -> {
                    depth--
                    if (depth == 0) {
                        val last = argStart..i - 1
                        if (!(args.isEmpty() && s.substring(argStart, i).isBlank())) args += last
                        return CallEnd(i, args, comment)
                    }
                }
                c == ',' && depth == 1 -> { args += argStart..i - 1; argStart = i + 1 }
            }
            i++
        }
        return null
    }

    /** Кончается ли [s] строчным комментарием `--` без переноса строки после него (вне строк и блочных комментариев). */
    fun endsInLineComment(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '\'' -> i = stringEnd(s, i)
                c == '"' -> i = s.indexOf('"', i + 1).let { if (it < 0) s.length else it + 1 }
                c == '-' && s.startsWith("--", i) -> { val j = s.indexOf('\n', i); if (j < 0) return true; i = j }
                c == '/' && s.startsWith("/*", i) -> i = s.indexOf("*/", i + 2).let { if (it < 0) s.length else it + 2 }
                else -> i++
            }
        }
        return false
    }

    /** [s] без комментариев (вне строк) и тексты этих комментариев по порядку; строчный комментарий убирается до конца строки, блочный заменяется пробелом. */
    fun stripComments(s: String): Pair<String, List<String>> {
        val out = StringBuilder()
        val notes = ArrayList<String>()
        fun note(t: String) { t.replace(Regex("\\s+"), " ").trim().replace("*/", "* /").takeIf { it.isNotEmpty() }?.let { notes += it } }
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '\'' -> { val j = stringEnd(s, i); out.append(s, i, j); i = j }
                c == '"' -> { val j = s.indexOf('"', i + 1).let { if (it < 0) s.length else it + 1 }; out.append(s, i, j); i = j }
                c == '-' && s.startsWith("--", i) -> { val j = s.indexOf('\n', i).let { if (it < 0) s.length else it }; note(s.substring(i + 2, j)); i = j }
                c == '/' && s.startsWith("/*", i) -> { val j = s.indexOf("*/", i + 2).let { if (it < 0) s.length else it + 2 }; note(s.substring(i + 2, maxOf(i + 2, j - 2))); out.append(' '); i = j }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString() to notes
    }

    /** Имя функции, если весь [text] это один вызов `имя(...)`; иначе null. */
    fun wholeCall(text: String): String? {
        val m = CALL_HEAD.find(text) ?: return null
        val open = m.range.last
        return if (callEnd(text, open)?.close == text.length - 1) m.groupValues[1] else null
    }

    /** Содержимое скобок это форма встроенной `TRIM`: `BOTH|LEADING|TRAILING [символ] FROM x` или `символ FROM x`. */
    fun isBuiltinTrim(arg: String): Boolean {
        var depth = 0
        var i = 0
        while (i < arg.length) {
            val c = arg[i]
            when {
                c == '\'' -> { i = stringEnd(arg, i); continue }
                c == '(' -> depth++
                c == ')' -> depth--
                depth == 0 && (c == 'f' || c == 'F') && arg.regionMatches(i, "from", 0, 4, ignoreCase = true) &&
                    (i == 0 || !identPart(arg[i - 1])) && (i + 4 >= arg.length || !identPart(arg[i + 4])) -> return true
            }
            i++
        }
        return false
    }

    private val CALL_HEAD = Regex("^([A-Za-z_][A-Za-z_0-9$]*)\\s*\\(")
}
