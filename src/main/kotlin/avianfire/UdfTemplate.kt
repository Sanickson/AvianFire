package avianfire

/**
 * Замена внешней функции выражением, которое пользователь написал сам. В шаблоне `:p1`, `:p2` … это аргументы исходного вызова по порядку:
 * их можно переставлять, пропускать и повторять (`rfunc_add_user(:p4, :p5, :p1)`). Правила NULL, типов и версии для такой замены не проверяются.
 *
 * Аргументы исходного вызова это входные `:i1`, `:i2` …; в общем выражении `:p1`, `:p2` … это подготовленные аргументы. По умолчанию `:pN` равен `:iN`,
 * а правило подготовки ([ParamRule]) может сделать из него другое выражение по виду входного аргумента: «если `:i1` литерал, то `:i1`, иначе
 * `coalesce(:i1, 0)`». Общее выражение при этом пишется один раз (`bin_and(:p1, :p2)`), а условия вариантов ([Variant]) смотрят на входные аргументы.
 */
object UdfTemplate {
    private val PLACEHOLDER = Regex(":p(\\d+)\\b")
    /** `:iN` внутри правила подготовки аргумента: входной аргумент вызова (в общем выражении `:pN` это подготовленный аргумент). */
    private val INPUT = Regex(":i(\\d+)\\b")
    /** `:lenN` в правиле подготовки: число символов строкового литерала во входном аргументе N (не меньше 1), чтобы привести литерал к `varchar(:len1)`. */
    private val LENGTH = Regex(":len(\\d+)\\b")

    /** Каким должен быть аргумент вызова в тексте (по виду, без обращения к базе), чтобы сработал вариант замены. */
    enum class ArgKind(val key: String) {
        ANY("any"), LITERAL("literal"), NUMBER("number"), STRING("string"), STRING_FILLED("stringFilled"), STRING_CHAR("stringChar"), STRING_EMPTY("stringEmpty"), NULL("null"), NOT_LITERAL("notLiteral");

        private fun isNull(a: CallArg) = a.text.equals("null", ignoreCase = true)

        fun matches(a: CallArg): Boolean = when (this) {
            ANY -> true
            NUMBER -> a.numberLiteral
            STRING -> a.stringLiteral
            STRING_FILLED -> a.stringLiteral && a.text != "''"
            STRING_CHAR -> a.stringLiteral && a.text.length == 3
            STRING_EMPTY -> a.text == "''"
            NULL -> isNull(a)
            LITERAL -> a.numberLiteral || a.stringLiteral || isNull(a)
            NOT_LITERAL -> !(a.numberLiteral || a.stringLiteral || isNull(a))
        }

        /** Название с примерами для списка выбора. */
        override fun toString() = t("udf.kind.$key")

        /** Название без примеров: для фраз вроде «:p1 — число (литерал)». */
        val shortTitle: String get() = toString().substringBefore(": ")
    }

    /** Правило подстановки одного аргумента: [index] номер, [kind] вид аргумента в вызове ([ArgKind.ANY]: в остальных случаях), [expression] чем становится подготовленный `:pN` (в нём `:iN` это входные аргументы вызова). */
    class ParamRule(val index: Int, val kind: ArgKind, val expression: String)

    private val PARAM_HEADER = Regex("@p(\\d+)(?:=([A-Za-z]+))?")
    private val RENAME_HEADER = Regex("@rename(?:\\s+(.*))?")
    /** Имя функции или процедуры без кавычек (Firebird до 63 символов). */
    private val OBJECT_NAME = Regex("[A-Za-z_][A-Za-z_0-9$]{0,62}")

    /** Шаблон замены 1-в-1: одна строка `@rename ИМЯ`, вызов получает другое имя, а аргументы те же и в том же порядке. */
    fun renameTemplate(name: String) = "@rename $name"

    /** Имя из шаблона замены 1-в-1 (пустая строка, если имя не введено); null: шаблон обычный. */
    fun renameTarget(template: String): String? =
        template.lines().firstNotNullOfOrNull { RENAME_HEADER.matchEntire(it.trim())?.groupValues?.get(1) }

    fun isValidObjectName(name: String) = OBJECT_NAME.matches(name)

    /**
     * Шаблон делится на правила аргументов и общее выражение. Правило занимает две строки: `@p1=number` (или `@p1` для «в остальных случаях») и под ней
     * выражение в одну строку. Всё остальное это общее выражение с вариантами ([parse]).
     */
    fun split(template: String): Pair<List<ParamRule>, String> {
        val rules = ArrayList<ParamRule>()
        val main = ArrayList<String>()
        val lines = template.trim().lines()
        var i = 0
        while (i < lines.size) {
            if (RENAME_HEADER.matches(lines[i].trim())) { i++; continue }
            val m = PARAM_HEADER.matchEntire(lines[i].trim())
            if (m != null) {
                val kind = m.groupValues[2].takeIf { it.isNotEmpty() }?.let { key -> ArgKind.values().firstOrNull { it.key == key } } ?: ArgKind.ANY
                val expr = lines.getOrNull(i + 1)?.trim().orEmpty()
                if (expr.isNotEmpty()) rules += ParamRule(m.groupValues[1].toInt(), kind, expr)
                i += 2
            } else { main += lines[i]; i++ }
        }
        return rules to main.joinToString("\n").trim()
    }

    fun paramRules(template: String): List<ParamRule> = split(template).first

    /** Шаблон одной строкой из правил аргументов и вариантов общего выражения. */
    fun compose(params: List<ParamRule>, variants: List<Variant>): String {
        val head = params.joinToString("\n") { r -> "@p${r.index}" + (if (r.kind == ArgKind.ANY) "" else "=" + r.kind.key) + "\n" + r.expression.trim() }
        val main = encode(variants)
        return if (head.isEmpty()) main else head + "\n" + main
    }

    private val COALESCE_NUM = Regex("coalesce\\(:p(\\d+), 0\\)")
    private val COALESCE_STR = Regex("coalesce\\(:p(\\d+), " + Regex.escape(CallArg.EMPTY_VARCHAR) + "\\)")

    /**
     * Шаблон в виде «правила подготовки аргументов + общее выражение»: `coalesce(:pN, 0)` и `coalesce(:pN, '')` внутри выражений выносятся в правила
     * («число или строка в вызове как есть, остальное в coalesce»), в выражении остаётся `:pN`. Аргумент выносится, только если смысл не меняется: во всех вариантах
     * он стоит внутри такого `coalesce` (или в варианте условие на этот аргумент: литерал). Шаблон, у которого правила уже есть, возвращается как есть.
     */
    fun withPreparation(template: String, literalRules: Map<Int, String> = emptyMap()): String {
        if (paramRules(template).isNotEmpty()) return template
        val variants = parse(template)
        val kinds = java.util.TreeMap<Int, Boolean>() // номер → число (true) или строка (false)
        for (v in variants) {
            COALESCE_STR.findAll(v.expression).forEach { kinds.putIfAbsent(it.groupValues[1].toInt(), false) }
            COALESCE_NUM.findAll(v.expression).forEach { kinds[it.groupValues[1].toInt()] = true }
        }
        fun safe(n: Int) = variants.all { v ->
            val rest = COALESCE_STR.replace(COALESCE_NUM.replace(v.expression, ""), "")
            n in v.conditions || !Regex(":p$n\\b").containsMatchIn(rest)
        }
        val prepared = kinds.filterKeys { safe(it) }
        if (prepared.isEmpty()) return template
        val converted = variants.map { v ->
            var e = v.expression
            for ((n, number) in prepared) e = Regex("coalesce\\(:p$n, " + (if (number) "0" else Regex.escape(CallArg.EMPTY_VARCHAR)) + "\\)").replace(e, ":p$n")
            Variant(v.conditions, e)
        }
        val rules = prepared.flatMap { (n, number) ->
            listOf(
                ParamRule(n, if (number) ArgKind.NUMBER else ArgKind.STRING, literalRules[n] ?: ":i$n"),
                ParamRule(n, ArgKind.ANY, if (number) "coalesce(:i$n, 0)" else "coalesce(:i$n, ${CallArg.EMPTY_VARCHAR})"),
            )
        }
        return compose(rules, converted)
    }

    /** Вариант замены: [conditions] (номер аргумента → вид; пусто: подходит всегда) и выражение. Последний вариант шаблона без условий («в остальных случаях»). */
    class Variant(val conditions: Map<Int, ArgKind>, val expression: String)

    /**
     * Шаблон хранится одной строкой. Одно выражение без условий записывается как есть. Несколько вариантов: перед каждым строка `?p1=number,p2=stringFilled`
     * (условия по аргументам, `?` без условий это «в остальных случаях», последний вариант), под ней выражение.
     */
    fun parse(template: String): List<Variant> {
        val text = split(template).second
        val lines = text.lines()
        if (lines.none { it.trimStart().startsWith("?") }) return listOf(Variant(emptyMap(), text))
        val result = ArrayList<Variant>()
        var cond: Map<Int, ArgKind>? = null
        val expr = StringBuilder()
        fun flush() { if (cond != null || expr.isNotBlank()) result += Variant(cond ?: emptyMap(), expr.toString().trim()); expr.clear() }
        for (line in lines) {
            val l = line.trim()
            if (l.startsWith("?")) { flush(); cond = parseConditions(l.drop(1)) } else { if (expr.isNotEmpty()) expr.append('\n'); expr.append(line) }
        }
        flush()
        return result
    }

    private fun parseConditions(text: String): Map<Int, ArgKind> {
        val map = LinkedHashMap<Int, ArgKind>()
        for (part in text.split(',')) {
            val (name, kind) = part.split('=', limit = 2).takeIf { it.size == 2 } ?: continue
            val n = name.trim().removePrefix("p").toIntOrNull() ?: continue
            val k = ArgKind.values().firstOrNull { it.key == kind.trim() } ?: continue
            if (k != ArgKind.ANY) map[n] = k
        }
        return map
    }

    fun encode(variants: List<Variant>): String {
        if (variants.size == 1 && variants[0].conditions.isEmpty()) return variants[0].expression.trim()
        return variants.joinToString("\n") { v -> "?" + v.conditions.entries.joinToString(",") { (n, k) -> "p$n=${k.key}" } + "\n" + v.expression.trim() }
    }

    /** Проверяет шаблон для функции с [arity] аргументами; бросает [IllegalArgumentException] с понятным сообщением. */
    fun validate(template: String, arity: Int) {
        require(template.isNotBlank()) { t("udf.template.empty") }
        renameTarget(template)?.let { name ->
            require(name.isNotEmpty()) { t("udf.rename.empty") }
            require(isValidObjectName(name)) { t("udf.rename.badName", name) }
            return
        }
        for (r in paramRules(template)) {
            require(r.index in 1..arity) { t("udf.template.badIndex", r.index, arity) }
            for (m in INPUT.findAll(r.expression)) require(m.groupValues[1].toInt() in 1..arity) { t("udf.template.badIndex", m.groupValues[1], arity) }
            for (m in LENGTH.findAll(r.expression)) require(m.groupValues[1].toInt() in 1..arity) { t("udf.template.badIndex", m.groupValues[1], arity) }
        }
        val variants = parse(template)
        require(variants.last().conditions.isEmpty()) { t("udf.template.noElse") }
        for (v in variants) {
            require(v.expression.isNotBlank()) { t("udf.template.empty") }
            for (n in v.conditions.keys) require(n in 1..arity) { t("udf.template.badIndex", n, arity) }
            for (m in PLACEHOLDER.findAll(v.expression)) {
                val n = m.groupValues[1].toInt()
                require(n in 1..maxOf(arity, 1) && n <= arity) { t("udf.template.badIndex", n, arity) }
            }
        }
    }

    /** Подходящий вариант (первый, чьи условия выполнены; иначе последний) с подставленными аргументами; сложный аргумент берётся в скобки, результат, не похожий на вызов функции, тоже. */
    fun substitute(template: String, args: List<CallArg>): String {
        val variants = parse(template)
        val chosen = variants.firstOrNull { v -> v.conditions.all { (n, k) -> args.getOrNull(n - 1)?.let { k.matches(it) } == true } } ?: variants.last()
        val prepared = prepare(paramRules(template), args)
        val body = PLACEHOLDER.replace(chosen.expression.trim()) { m -> prepared[m.groupValues[1].toInt() - 1].operand() }
        val atom = UdfText.wholeCall(body) != null || Regex("[A-Za-z_0-9$.:']+").matches(body) || wholeParenthesized(body)
        return if (atom) body else "($body)"
    }

    /** Выражение целиком в одной паре скобок: `(a + b)`, но не `(a) + (b)`; строки в кавычках пропускаются. */
    private fun wholeParenthesized(text: String): Boolean {
        if (text.length < 2 || text[0] != '(' || text.last() != ')') return false
        var depth = 0
        var i = 0
        while (i < text.length) {
            when (text[i]) {
                '\'' -> { i = UdfText.stringEnd(text, i).takeIf { it > i } ?: return false; continue }
                '(' -> depth++
                ')' -> { depth--; if (depth == 0 && i != text.lastIndex) return false }
            }
            i++
        }
        return depth == 0
    }

    /** Число символов строкового литерала (кавычки внутри удвоены), не меньше 1; для остального 1. */
    private fun literalLength(arg: CallArg?): Int =
        if (arg == null || !arg.stringLiteral) 1 else maxOf(1, arg.text.substring(1, arg.text.length - 1).replace("''", "'").length)

    /** Аргументы после правил подстановки: у каждого первое подходящее правило (по виду аргумента в вызове), иначе «в остальных случаях», иначе как есть. */
    private fun prepare(rules: List<ParamRule>, args: List<CallArg>): List<CallArg> = args.mapIndexed { i, arg ->
        val mine = rules.filter { it.index == i + 1 }
        val rule = mine.firstOrNull { it.kind != ArgKind.ANY && it.kind.matches(arg) } ?: mine.firstOrNull { it.kind == ArgKind.ANY }
        if (rule == null) arg
        else CallArg(INPUT.replace(LENGTH.replace(rule.expression.trim()) { m -> literalLength(args.getOrNull(m.groupValues[1].toInt() - 1)).toString() }) { m -> args.getOrNull(m.groupValues[1].toInt() - 1)?.operand() ?: m.value })
    }

    /** Коротко для таблицы: выражение «в остальных случаях», а если вариантов несколько, с числом остальных. */
    fun summary(template: String): String {
        renameTarget(template)?.let { return t("udf.rename.summary", it) }
        val variants = parse(template)
        // выражение может быть в несколько строк: в ячейке таблицы оно одной строкой
        val last = variants.last().expression.replace(Regex("\\s+"), " ").trim()
        return if (variants.size == 1) last else last + " (+" + (variants.size - 1) + ")"
    }

    fun rule(name: String, arity: Int, template: String): UdfRule {
        val target = renameTarget(template)
        if (target != null) return UdfRule(name, arity) { _, a ->
            Translation.Ok("$target(${a.joinToString(", ") { it.text }})", nonNull = false, note = "udf.note.custom", oneToOne = true)
        }
        return ruleOf(name, arity, template)
    }

    private fun ruleOf(name: String, arity: Int, template: String): UdfRule =
        UdfRule(name, arity) { _, a -> Translation.Ok(substitute(template, a), nonNull = false, note = "udf.note.custom") }
}
