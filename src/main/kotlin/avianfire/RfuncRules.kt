package avianfire

/**
 * Правила замены функций библиотеки rfunc (rfunc.sourceforge.net) на встроенные функции Firebird. Сняты с описания библиотеки и
 * проверены на сервере 2.5 с подключённой rfunc сравнением результатов на одних и тех же значениях (тест `RfuncDifferentialTest`):
 * - NULL в аргументе у rfunc это 0 или пустая строка, результат NULL не бывает (исключения: `TRIM`, у дат NULL это 1858-11-17);
 *   встроенные функции возвращают NULL, поэтому аргументы оборачиваются в `coalesce` ([CallArg.str], [CallArg.num]);
 * - `DOW` нумерует дни с понедельника (1) по воскресенье (7), `WEEK_DAY` с воскресенья (0);
 * - `DZERO(a, b, c)` это `a / b`, при `b = 0` результат `c`; `MD5SUM` отдаёт заглавные шестнадцатеричные цифры;
 * - `EXTRACTSECOND` отбрасывает дробную часть секунд; `CEQUAL` учитывает хвостовые пробелы;
 * - `STRPOS` с пустой искомой строкой возвращает 0, а не 1.
 *
 * Пока внешняя функция объявлена в базе, она перекрывает встроенную с тем же именем (`floor(30.5)` на 2.5 с rfunc даёт `30.0`, это UDF).
 * Поэтому выражения замен не должны вызывать функции, чьи имена совпадают с именами других функций rfunc (`mod`, `floor`, `abs`, `sign`,
 * `round`, `trim(x)`): исключение это замена самой этой функции, её скрипт возвращает объект после удаления UDF.
 */
object RfuncRules {
    const val MODULE = "rfunc"

    fun isRfuncModule(module: String?) = module != null && module.trim().lowercase().removeSuffix(".dll").removeSuffix(".so") == MODULE

    private fun ok(text: String, nonNull: Boolean = true, double: Boolean = false, note: String? = null) = Translation.Ok(text, nonNull, double, note)

    private val all = ArrayList<UdfRule>()

    private fun rule(vararg names: String, arity: Int, minVersion: FbVersion = FbVersion.V2_5, helpers: Set<String> = emptySet(), optionalHelpers: Set<String> = emptySet(), note: String? = null, variants: List<RuleVariant> = emptyList(), alternative: UdfAlternative? = null, f: (RuleContext, List<CallArg>) -> Translation) {
        for (n in names) all += UdfRule(n, arity, minVersion, helpers, optionalHelpers, note, variants, alternative, f)
    }

    private fun simple(vararg names: String, arity: Int, minVersion: FbVersion = FbVersion.V2_5, note: String? = null, variants: List<RuleVariant> = emptyList(), f: (List<CallArg>) -> Translation) =
        rule(*names, arity = arity, minVersion = minVersion, note = note, variants = variants) { _, a -> f(a) }

    val rules: Map<String, UdfRule> by lazy {
        all.map { toHelper(it) }.map { withAutoVariants(it) }.map { r -> edgeNotes[r.name]?.takeIf { r.proposalNote == null }?.let { withProposalNote(r, it) } ?: r }.associateBy { it.name }
    }

    /**
     * Функции, у которых рекомендация это хранимая функция `RFUNC_<имя>` (ресурс rfunc-helpers.sql) с теми же типами параметров и результата, что у UDF;
     * выражение на встроенных функциях (образец прежней автозамены) остаётся альтернативой. Решение 2026-12-02: так перевод на Firebird 3.0+ не ждёт
     * выражений, поведение то же, что у UDF, а в коде видно, откуда вызов.
     */
    private val helperOf: Map<String, String> = buildMap {
        for (n in listOf("ABS", "Z", "FLOOR", "CEIL", "ROUND", "SIGN", "MAXNUM", "MINNUM", "MOD", "DIV", "DZERO", "BITAND", "BITOR", "BITXOR", "BITNOT", "IEQUAL", "POWER",
            "RIIF", "DIF", "STRLEN", "ORD", "TRIM", "LONGTRIM", "CREATEGUID", "MD5SUM", "B_PUT_SEGMENT", "B_TOTAL_LENGTH")) put(n, "RFUNC_$n")
        for (n in listOf("CIF", "LONGCIF")) put(n, "RFUNC_CIF")
        for (n in listOf("C", "LONGC")) put(n, "RFUNC_C")
        for (n in listOf("LTRIM", "LONGLTRIM")) put(n, "RFUNC_LTRIM")
        for (n in listOf("RTRIM", "LONGRTRIM")) put(n, "RFUNC_RTRIM")
        for (n in listOf("RUPPER", "LONGRUPPER")) put(n, "RFUNC_RUPPER")
        for (n in listOf("RLOWER", "LONGRLOWER")) put(n, "RFUNC_RLOWER")
        for (n in listOf("STRREPLACE", "LONGSTRREPLACE")) put(n, "RFUNC_STRREPLACE")
        for (n in listOf("PADLEFT", "LONGPADLEFT")) put(n, "RFUNC_PADLEFT")
        for (n in listOf("PADRIGHT", "LONGPADRIGHT")) put(n, "RFUNC_PADRIGHT")
    }

    /** Имена UDF, совпадающие со встроенными функциями: выражение-альтернатива с таким именем применяется только после удаления UDF (пока она объявлена, имя привязано к ней). */
    private val SHADOWING = setOf("ABS", "FLOOR", "CEIL", "ROUND", "SIGN", "MOD", "POWER", "TRIM")

    private fun toHelper(r: UdfRule): UdfRule {
        val fn = helperOf[r.name] ?: return r
        if (r.helpers.isNotEmpty()) return r
        val expression = (r.translate(RuleContext(FbVersion.V5_0), (1..r.arity).map { CallArg(":p$it") }) as? Translation.Ok)?.text
        val noteKey = "udf.alt.expr" + (if (r.name in SHADOWING) " udf.alt.expr.shadow" else "") +
            (if (r.name in setOf("ABS", "Z", "FLOOR", "CEIL", "MAXNUM", "MINNUM", "DIF", "DZERO")) " udf.alt.expr.double" else "") +
            (if (r.name.endsWith("PADLEFT") || r.name.endsWith("PADRIGHT")) " udf.alt.expr.pad" else "")
        val minVersion = if (r.minVersion > FbVersion.V3_0) r.minVersion else FbVersion.V3_0
        return UdfRule(r.name, r.arity, minVersion, setOf(fn), emptySet(), null, emptyList(), expression?.let { UdfAlternative(noteKey, it) }) { ctx, a ->
            // MOD и DIV с нулевым литералом в делителе не переводятся (UDF с нулём роняла сервер 2.5), с неизвестным делителем вызов получает пояснение
            val problem = if (r.name == "MOD" || r.name == "DIV") divisor(a[1]) else null
            problem ?: Translation.Ok(
                "$fn(${a.joinToString(", ") { it.text }})",
                note = when {
                    (r.name == "MOD" || r.name == "DIV") && a[1].intLiteral == null -> "udf.note.divisor"
                    r.name == "CREATEGUID" -> "udf.note.guid"
                    else -> null
                },
                oneToOne = true,
            )
        }
    }

    /**
     * Редкие расхождения рекомендации с UDF, которые не стоят пометки у каждого вызова: описываются один раз в «Что учесть» под образцом замены.
     * Принято 2026-12-02: рекомендация совпадает с UDF почти всегда (на крайних значениях бывает отличие), а где нет, это описано.
     */
    private val edgeNotes: Map<String, String> = mapOf(
        "ROUND" to "udf.proposal.note.round",
        "PADLEFT" to "udf.proposal.note.pad", "PADRIGHT" to "udf.proposal.note.pad", "LONGPADLEFT" to "udf.proposal.note.pad", "LONGPADRIGHT" to "udf.proposal.note.pad",
        "STRREPEAT" to "udf.proposal.note.strrepeat", "LONGSTRREPEAT" to "udf.proposal.note.strrepeat",
        "INTTOSTR" to "udf.proposal.note.inttostr",
        "NUMINWORDS" to "udf.proposal.note.numinwords",
    )

    private fun withProposalNote(r: UdfRule, key: String) = UdfRule(r.name, r.arity, r.minVersion, r.helpers, r.optionalHelpers, key, r.variants, r.alternative, r.translate)

    /** Функции rfunc, результат которых не бывает NULL (по проверке на сервере): их вызов не нужно оборачивать в `coalesce`. */
    val neverNull: Set<String> by lazy { rules.keys - setOf("TRIM") }

    /** Функции без автоматической замены и пояснение (ключ `udf.manual.*`). */
    val manual: Map<String, String> = listOf("ADD_USER", "MODIFY_USER", "DELETE_USER").associateWith { "udf.manual.users" } +
        mapOf(
            "IIF" to "udf.manual.iif",
            "LIBVERSION" to "udf.manual.libversion", "B_MAX_SEGMENT" to "udf.manual.segments",
            "B_NUMBER_SEGMENTS" to "udf.manual.segments", "MD5INIT" to "udf.manual.md5ctx", "MD5UPDATE" to "udf.manual.md5ctx", "MD5FINAL" to "udf.manual.md5ctx",
        ) +
        listOf("MSGBOX", "FCREATE", "FOPEN", "FREAD", "LONGFREAD", "FWRITE", "FSEEK", "FCLOSE", "FREMOVE", "FSIZE").associateWith { "udf.manual.system" } +
        listOf("CALCEXPR", "EXPRISVALID").associateWith { "udf.manual.expr" }

    init {
        // ---- числа
        simple("ABS", arity = 1) { a -> ok("abs(${a[0].num()})", double = true) }
        simple("Z", arity = 1) { a -> if (a[0].nonNull) ok(a[0].operand(), double = true) else ok("coalesce(${a[0].text}, 0)", double = true) }
        simple("FLOOR", arity = 1) { a -> ok("floor(${a[0].num()})", double = true) }
        simple("CEIL", arity = 1) { a -> ok("ceiling(${a[0].num()})", double = true) }
        simple("ROUND", arity = 2) { a -> ok("round(${a[0].num()}, ${a[1].num()})", double = true) }
        simple("SIGN", arity = 1) { a -> ok("sign(${a[0].num()})") }
        simple("MAXNUM", arity = 2) { a -> ok("maxvalue(${a[0].num()}, ${a[1].num()})", double = true) }
        simple("MINNUM", arity = 2) { a -> ok("minvalue(${a[0].num()}, ${a[1].num()})", double = true) }
        simple("MOD", arity = 2) { a -> divisor(a[1])?.let { return@simple it }; ok("mod(${a[0].num()}, ${a[1].operand()})", note = if (a[1].intLiteral == null) "udf.note.divisor" else null) }
        simple("DIV", arity = 2) { a -> divisor(a[1])?.let { return@simple it }; ok("cast(${a[0].num()} / ${a[1].operand()} as integer)", note = if (a[1].intLiteral == null) "udf.note.divisor" else null) }
        simple("DZERO", arity = 3) { a -> ok("iif(${a[1].num()} = 0, ${a[2].num()}, cast(${a[0].num()} as double precision) / ${a[1].num()})", double = true) }
        // у BIT* и других правил, где аргумент оборачивается в coalesce, частные случаи «аргумент — литерал» строятся сами (autoVariants)
        simple("BITAND", arity = 2) { a -> ok("bin_and(${a[0].num()}, ${a[1].num()})") }
        simple("BITOR", arity = 2) { a -> ok("bin_or(${a[0].num()}, ${a[1].num()})") }
        simple("BITXOR", arity = 2) { a -> ok("bin_xor(${a[0].num()}, ${a[1].num()})") }
        simple("BITNOT", arity = 1) { a -> ok("bin_not(${a[0].num()})") }
        simple("IEQUAL", arity = 2) { a -> ok("iif(${a[0].num()} = ${a[1].num()}, 1, 0)") }

        // ---- условные
        simple("CIF", "LONGCIF", arity = 3, note = "udf.proposal.note.stringBranch") { a -> val (no, yes) = branches(a[2], a[1]); ok("iif(${a[0].num()} = 0, $no, $yes)") }
        simple("RIIF", arity = 3) { a -> ok("iif(${a[0].num()} = 0, ${a[2].num()}, ${a[1].num()})") }
        simple("DIF", arity = 3) { a -> ok("iif(${a[0].num()} = 0, ${a[2].num()}, ${a[1].num()})", double = true) }
        simple("DTIF", arity = 3) { a -> ok("iif(${a[0].num()} = 0, ${a[2].text}, ${a[1].text})") }

        // ---- строки
        // строковый литерал: VARCHAR, а не CHAR (результат UDF CSTRING это VARCHAR, у CHAR пустая ветка соседнего iif дополнялась бы пробелами)
        simple("C", "LONGC", arity = 1, variants = listOf(RuleVariant(listOf("'…'"), mapOf(1 to UdfTemplate.ArgKind.STRING)))) { a -> if (a[0].stringLiteral) ok(varcharLiteral(a[0])) else if (a[0].nonNull) ok(a[0].operand()) else ok("coalesce(${a[0].text}, ${CallArg.EMPTY_VARCHAR})") }
        simple("STRLEN", arity = 1) { a -> ok("char_length(${a[0].str()})") }
        rule("SUBSTR", "LONGSUBSTR", arity = 3, optionalHelpers = setOf("RFUNC_SUBSTR"), note = "udf.proposal.note.substr") { ctx, a -> substr(ctx, a) }
        // CHR: код по модулю 256, а 0 и NULL у UDF дают пустую строку (C-строка обрывается на нуле). Литерал 1..255 это просто ascii_char; в остальных случаях
        // рекомендуется хранимая RFUNC_CHR (на 2.5 «сначала переведите базу»), развёрнутое выражение это альтернатива для любой версии
        rule("CHR", arity = 1, minVersion = FbVersion.V3_0, optionalHelpers = setOf("RFUNC_CHR"), alternative = alt(CHR_EXPRESSION, "udf.alt.chr")) { ctx, a ->
            val t = a[0].text.trim()
            when {
                t.matches(Regex("[1-9]\\d{0,2}")) && t.toInt() <= 255 -> ok("cast(ascii_char($t) as varchar(1))")
                else -> Translation.Ok("RFUNC_CHR($t)", helpers = setOf("RFUNC_CHR"), oneToOne = true)
            }
        }
        simple("ORD", arity = 1) { a -> ok("ascii_val(${a[0].str()})") }
        // у TRIM своё имя безопасно (скрипт возвращает объекты после удаления UDF); у LONGTRIM нужна форма `both from`, иначе вызов
        // привязался бы к ещё объявленной UDF TRIM
        simple("TRIM", arity = 1) { a -> ok("trim(${a[0].text})", nonNull = false) }
        // у LONGTRIM, в отличие от TRIM, NULL даёт пустую строку (проверено на 2.5.9, аудит 2026-12-01)
        simple("LONGTRIM", arity = 1) { a -> ok("coalesce(trim(both from ${a[0].text}), ${CallArg.EMPTY_VARCHAR})") }
        simple("LTRIM", "LONGLTRIM", arity = 1) { a -> ok("trim(leading from ${a[0].str()})") }
        simple("RTRIM", "LONGRTRIM", arity = 1) { a -> ok("trim(trailing from ${a[0].str()})") }
        simple("RUPPER", "LONGRUPPER", arity = 1) { a -> ok("upper(${varcharArg(a[0])})", note = "udf.note.charset") }
        simple("RLOWER", "LONGRLOWER", arity = 1) { a -> ok("lower(${varcharArg(a[0])})", note = "udf.note.charset") }
        simple("STRREPLACE", "LONGSTRREPLACE", arity = 3) { a -> ok("replace(${a[0].str()}, ${a[1].str()}, ${a[2].str()})") }

        // ---- даты: у UDF NULL-дата это 1858-11-17 00:00:00 и результат не бывает NULL. Рекомендация это хранимая функция RFUNC_* (повторяет это точно,
        // Firebird 3.0+), выражение на встроенных функциях (NULL даёт NULL) это альтернатива для любой версии, с пояснением о NULL-дате (см. ниже, блок «даты»)
        // ---- остальное: числа, строки, даты
        // Firebird не принимает отрицательное основание, если показатель не целого типа, даже при целом значении (power(-2e0, 2e0) это ошибка), а UDF считает: знак по чётности показателя (abs и mod не вызываются: их перекрывают UDF)
        simple("POWER", arity = 2) { a ->
            val x = a[0].num(); val y = a[1].num()
            ok("iif($x < 0 and $y = trunc($y), power(-$x, $y) * iif($y / 2 = trunc($y / 2), 1, -1), power($x, $y))", double = true)
        }
        // отрицательная длина у UDF это пустая строка, а lpad/rpad отвечают ошибкой: длина не меньше нуля (у числового литерала так и есть)
        simple("PADLEFT", "LONGPADLEFT", arity = 3) { a -> ok("lpad(${a[0].str()}, ${padLength(a[1])}, ${a[2].str()})") }
        simple("PADRIGHT", "LONGPADRIGHT", arity = 3) { a -> ok("rpad(${a[0].str()}, ${padLength(a[1])}, ${a[2].str()})") }
        simple("CREATEGUID", arity = 0) { _ -> ok("lower(uuid_to_char(gen_uuid()))", note = "udf.note.guid") }
        helper("RFUNC_BCCHECKDIGIT", 1, "BCCHECKDIGIT", "EAN13CS", note = "udf.note.bccheck")
        helper("RFUNC_NUMINWORDS", 2, "NUMINWORDS")
        helper("RFUNC_ISLEAPYEAR", 1, "ISLEAPYEAR")
        helper("RFUNC_SOFTROUND", 2, "SOFTROUND")
        // основная замена одна и без условий: вызов хранимой функции (Firebird 3.0+); выражение на встроенных функциях это альтернатива, она годится и для 2.5
        val e = "cast('' as varchar(1))"
        fun str(n: Int) = "coalesce(:p$n, $e)"
        fun num(n: Int) = "coalesce(:p$n, 0)"
        // ---- даты с NULL-датой (у UDF это 17.11.1858): рекомендация RFUNC_*, альтернатива простым выражением
        val nullDate = "udf.alt.nullDate"
        for ((fn, part) in listOf("EXTRACTYEAR" to "year", "EXTRACTMONTH" to "month", "EXTRACTDAY" to "day", "EXTRACTHOUR" to "hour", "EXTRACTMINUTE" to "minute")) {
            // у UDF результат INTEGER, а extract даёт SMALLINT: в арифметике это безвредно (результат расширяется до INT64), меняется только тип самого значения (пояснение udf.alt.smallint)
            helper("RFUNC_$fn", 1, fn, alternative = alt("extract($part from :p1)", "$nullDate udf.alt.smallint"))
        }
        helper("RFUNC_EXTRACTSECOND", 1, "EXTRACTSECOND", alternative = alt("trunc(extract(second from :p1))", nullDate))
        helper("RFUNC_EXTRACTDATE", 1, "EXTRACTDATE", alternative = alt("cast(cast(:p1 as date) as timestamp)", nullDate))
        helper(
            "RFUNC_ENCODEDATE", 3, "ENCODEDATE",
            alternative = alt("dateadd(day, ${num(1)} - 1, dateadd(month, ${num(2)} - 1, dateadd(year, ${num(3)} - 1900, cast('1900-01-01' as timestamp))))", "udf.alt.encodedate"),
        )
        helper("RFUNC_DOW", 1, "DOW", alternative = alt("iif(extract(weekday from :p1) = 0, 7, extract(weekday from :p1))", "$nullDate udf.alt.repeat"))
        helper("RFUNC_WEEK_DAY", 1, "WEEK_DAY", alternative = alt("extract(weekday from :p1)", "$nullDate udf.alt.smallint"))
        helper("RFUNC_DAYSBETWEEN", 2, "DAYSBETWEEN", alternative = alt("datediff(day, :p1, :p2)", nullDate))
        helper("RFUNC_MINDATE", 2, "MINDATE", alternative = alt("minvalue(:p1, :p2)", nullDate))
        helper("RFUNC_MAXDATE", 2, "MAXDATE", alternative = alt("maxvalue(:p1, :p2)", nullDate))
        helper("RFUNC_DTEQUAL", 2, "DTEQUAL", alternative = alt("iif(:p1 is not distinct from :p2, 1, 0)", "udf.alt.nullDate.equal"))
        helper("RFUNC_DTIF", 3, "DTIF", alternative = alt("iif(${num(1)} = 0, :p3, :p2)", nullDate))
        helper("RFUNC_STRPOS", 2, "STRPOS", alternative = UdfAlternative("udf.alt.strpos", UdfTemplate.encode(listOf(
            UdfTemplate.Variant(mapOf(1 to UdfTemplate.ArgKind.STRING_FILLED), "position(:p1, ${str(2)})"),
            UdfTemplate.Variant(emptyMap(), "iif(char_length(${str(1)}) = 0, 0, position(${str(1)}, ${str(2)}))"),
        ))))
        helper(
            "RFUNC_ENCODEDATETIME", 6, "ENCODEDATETIME",
            alternative = alt(
                "dateadd(second, ${num(6)}, dateadd(minute, ${num(5)}, dateadd(hour, ${num(4)}, dateadd(day, ${num(1)} - 1, dateadd(month, ${num(2)} - 1, " +
                    "dateadd(year, ${num(3)} - 1900, cast('1900-01-01' as timestamp)))))))",
                "udf.alt.encodedatetime",
            ),
        )
        helper(
            "RFUNC_STRSTUFF", 4, "STRSTUFF", "LONGSTRSTUFF",
            alternative = alt("left(${str(1)}, maxvalue(${num(2)} - 1, 0)) || ${str(4)} || substring(${str(1)} from maxvalue(${num(2)} - 1, 0) + maxvalue(${num(3)}, 0) + 1)", "udf.alt.strstuff"),
        )
        helper(
            "RFUNC_DAYPERMONTH", 2, "DAYPERMONTH",
            alternative = alt(
                "case when ${num(1)} not between 1 and 12 then 0 when ${num(1)} = 2 then iif(${num(2)} / 4 * 4 = ${num(2)} and (${num(2)} / 100 * 100 <> ${num(2)} or ${num(2)} / 400 * 400 = ${num(2)}), 29, 28) " +
                    "when ${num(1)} in (4, 6, 9, 11) then 30 else 31 end",
            ),
        )
        // год, месяц, день как у UDF; у выражения нет её «последнего дня месяца» и ошибки при времени ниже полуночи (пояснение udf.alt.incdate)
        helper(
            "RFUNC_INCDATE", 4, "INCDATE",
            alternative = alt("dateadd(day, ${num(2)}, dateadd(month, ${num(3)}, dateadd(year, ${num(4)}, :p1)))", "udf.alt.incdate $nullDate"),
        )
        helper(
            "RFUNC_INCDATETIME", 7, "INCDATETIME",
            alternative = alt(
                "dateadd(second, ${num(7)}, dateadd(minute, ${num(6)}, dateadd(hour, ${num(5)}, dateadd(day, ${num(2)}, dateadd(month, ${num(3)}, dateadd(year, ${num(4)}, :p1))))))",
                "udf.alt.incdatetime $nullDate",
            ),
        )
        helper("RFUNC_STRCOUNT", 2, "STRCOUNT", alternative = alt("iif(char_length(${str(1)}) = 0, 0, (char_length(${str(2)}) - char_length(replace(${str(2)}, ${str(1)}, ''))) / char_length(${str(1)}))"))
        helper("RFUNC_CEQUAL", 2, "CEQUAL", alternative = alt("iif(${str(1)} = ${str(2)} and char_length(${str(1)}) = char_length(${str(2)}), 1, 0)"))
        // выражения с повторяющимся аргументом: рекомендуется вызов хранимой функции (аргумент вычисляется один раз), выражение остаётся альтернативой
        // (годится и для 2.5). POWER так не переведён: хранимая функция не может вызвать POWER, пока объявлена одноимённая UDF.
        helper("RFUNC_GETBIT", 2, "GETBIT", alternative = alt("iif(${num(2)} between 0 and 31, bin_and(bin_shr(${num(1)}, ${num(2)}), 1), -1)"))
        helper(
            "RFUNC_FIRSTDAYMONTH", 1, "FIRSTDAYMONTH",
            alternative = alt("dateadd(day, 1 - extract(day from :p1), cast(cast(:p1 as date) as timestamp))", "$nullDate udf.alt.repeat"),
        )
        helper(
            "RFUNC_LASTDAYMONTH", 1, "LASTDAYMONTH",
            alternative = alt("dateadd(day, -1, dateadd(month, 1, dateadd(day, 1 - extract(day from :p1), cast(cast(:p1 as date) as timestamp))))", "$nullDate udf.alt.lastday udf.alt.repeat"),
        )
        helper(
            "RFUNC_EXTRACTTIME", 1, "EXTRACTTIME",
            alternative = alt("(cast('1858-11-17' as timestamp) + (:p1 - cast(cast(:p1 as date) as timestamp)))", "$nullDate udf.alt.repeat"),
        )
        helper(
            "RFUNC_TIMETODOUBLE", 1, "TIMETODOUBLE", double = true,
            alternative = alt("(((extract(hour from :p1) * 3600 + extract(minute from :p1) * 60) * 10000 + extract(second from :p1) * 10000) / 864000000.0e0)", "$nullDate udf.alt.repeat"),
        )
        helper("RFUNC_STRREPEAT", 2, "STRREPEAT", "LONGSTRREPEAT", alternative = alt("rpad('', char_length(${str(1)}) * maxvalue(${num(2)}, 0), ${str(1)})"))
        helper(
            "RFUNC_STRCMP", 2, "STRCMP",
            alternative = alt("iif(${str(1)} < ${str(2)}, -1, iif(${str(1)} > ${str(2)}, 1, iif(char_length(${str(1)}) < char_length(${str(2)}), -1, iif(char_length(${str(1)}) > char_length(${str(2)}), 1, 0))))"),
        )
        helper("RFUNC_B_STRPOS", 2, "B_STRPOS", alternative = alt("iif(char_length(${str(1)}) = 0, 0, coalesce(position(${str(1)}, :p2), 0))"))
        helper("RFUNC_B_TEXTPOS", 2, "B_TEXTPOS", alternative = alt("iif(char_length(${str(1)}) = 0, 0, coalesce(position(upper(${str(1)}), upper(:p2)), 0))"))
        helper(
            "RFUNC_SETBIT", 3, "SETBIT",
            alternative = alt("iif(${num(2)} between 0 and 30, iif(${num(3)} = 1, bin_or(${num(1)}, bin_shl(1, ${num(2)})), iif(${num(3)} = 0, bin_and(${num(1)}, bin_not(bin_shl(1, ${num(2)}))), ${num(1)})), ${num(1)})"),
        )
        helper("RFUNC_REPEATTRIM", 2, "REPEATTRIM", "LONGREPEATTRIM")
        helper("RFUNC_RLATIN", 1, "RLATIN", "LONGRLATIN")
        helper("RFUNC_RTRANSLIT", 1, "RTRANSLIT", "LONGRTRANSLIT")

        // ---- нужен Firebird 4.0
        simple("MD5SUM", arity = 1, minVersion = FbVersion.V4_0) { a -> ok("hex_encode(crypt_hash(${a[0].str()} using md5))") }

        // ---- BLOB
        simple("B_PUT_SEGMENT", arity = 1) { a -> ok("cast(${a[0].str()} as blob sub_type text)") }
        // BLOB уходит в RFUNC_SUBSTR как есть (параметр VARCHAR(16383)), результат VARCHAR(16383): приводить тип не нужно
        rule("B_LONGSUBSTR", arity = 3) { ctx, a -> substr(ctx, a) }
        rule("B_SUBSTR", arity = 3) { ctx, a -> substr(ctx, a) }
        simple("B_TOTAL_LENGTH", arity = 1) { a -> ok("coalesce(char_length(${a[0].text}), 0)") }
        helper("RFUNC_B_STRCMP", 2, "B_STRCMP")
        helper("RFUNC_B_LINE", 2, "B_LINE", "B_LONGLINE")
        helper("RFUNC_B_LINE_COUNT", 1, "B_LINE_COUNT")

        // ---- хранимые функции Firebird 3.0+ (resources/firebird/rfunc-helpers.sql)
        helper("RFUNC_FLOATTOSTR", 2, "FLOATTOSTR", note = "udf.note.floatRounding")
        helper("RFUNC_FLOATTOSTR", 2, "INTTOSTR")
        helper("RFUNC_DATETOSTR", 2, "DATETOSTR")
        helper("RFUNC_WORDNUM", 4, "WORDNUM", "LONGWORDNUM")
        helper("RFUNC_WORDCOUNT", 3, "WORDCOUNT")
        helper("RFUNC_CONVERTSYMBOLS", 3, "CONVERTSYMBOLS", "LONGCONVERTSYMBOLS")
        helper("RFUNC_DATETODOUBLE", 1, "DATETODOUBLE", double = true)
        helper("RFUNC_DOUBLETODATE", 1, "DOUBLETODATE")
        helper("RFUNC_DOUBLETOTIME", 1, "DOUBLETOTIME")

    }

    /** Замена вызовом хранимой функции [fn] (ресурс rfunc-helpers.sql): аргументы передаются как есть, NULL функция превращает в 0 или пустую строку сама. */
    private const val CHR_EXPRESSION = "coalesce(nullif(ascii_char(bin_and(:p1, 255)), ascii_char(0)), ${CallArg.EMPTY_VARCHAR})"

    private fun helper(fn: String, arity: Int, vararg names: String, note: String? = null, nonNull: Boolean = true, double: Boolean = false, alternative: UdfAlternative? = null) {
        rule(*names, arity = arity, minVersion = FbVersion.V3_0, helpers = setOf(fn), alternative = alternative) { _, a ->
            Translation.Ok("$fn(${a.joinToString(", ") { it.text }})", nonNull = nonNull, double = double, note = note, oneToOne = true)
        }
    }

    /** Альтернатива одним выражением (без условий): выражение на встроенных функциях вместо вызова хранимой функции, с общим пояснением, чем оно хуже. */
    private fun alt(expression: String, noteKey: String = "udf.alt.repeat") = UdfAlternative(noteKey, expression)

    /**
     * Две строковые ветки условного выражения. У `iif(.., 'да', '')` из одних литералов тип CHAR(2), и пустая строка превращается в пробелы
     * (UDF возвращала строку без дополнения). Тип результата определяется по всем веткам сразу: стоит одной из них быть VARCHAR, и результат
     * VARCHAR (длина наибольшая), ничего не дополняется. Поэтому к VARCHAR приводится один литерал (первый, если оба), а не каждый.
     */
    private fun branches(first: CallArg, second: CallArg): Pair<String, String> = when {
        first.stringLiteral -> varcharLiteral(first) to second.str()
        second.stringLiteral -> first.str() to varcharLiteral(second)
        else -> first.str() to second.str()
    }

    /** Строковый аргумент, у которого тип точно VARCHAR: литерал приводится, остальное как [CallArg.str]. Нужен функциям, результат которых наследует тип аргумента (`upper`, `lower`). */
    private fun varcharArg(a: CallArg): String = if (a.stringLiteral) varcharLiteral(a) else a.str()

    private fun varcharLiteral(a: CallArg): String {
        val length = a.text.substring(1, a.text.length - 1).replace("''", "'").length
        return "cast(${a.text} as varchar(${maxOf(1, length)}))"
    }

    /**
     * Пояснения, при которых расхождение с UDF маловероятно или безобидно: NULL-дата (UDF возвращала 1858-11-17), делитель не литерал (UDF
     * с нулём или NULL ронял сервер), счёт с конца у литерального отрицательного начала (повторяет правило rfunc), округление printf на
     * «почти ничьих». Мастер показывает такую автозамену как обычную, с пометкой «есть нюансы»; остальные пояснения это «проверить».
     */
    val MINOR_NOTES = setOf("udf.note.nullDate", "udf.note.divisor", "udf.note.negativeStart", "udf.note.floatRounding")

    /**
     * Пояснения, при которых автозамена на этой версии сервера небезопасна и автоматически не применяется: объект с таким вызовом остаётся
     * как есть (как объект с непереводимым вызовом), UDF не удаляется. Сейчас это вычисляемое начало `SUBSTR` на Firebird 2.5: встроенный
     * `substring` там падает с ошибкой на нулевом, отрицательном начале и отрицательной длине, а UDF возвращала строку.
     */
    val LEGACY_BLOCKING = setOf("udf.note.computedStart", "udf.note.substrSafe")

    /** Пояснения, которые только блокируют объект на этой версии сервера и в списке пояснений и мест не показываются. */
    val SILENT_NOTES = setOf("udf.note.substrSafe")

    /** Пояснения, у которых после ссылки на места идёт продолжение (ключ с суффиксом `.tail`). */
    val NOTE_TAILS = setOf("udf.note.computedStart")

    /** Образец замены для показа пользователю: вызов с условными аргументами x, y, z... и выражение, которым он будет заменён. */
    fun example(name: String, version: FbVersion): Pair<String, String>? {
        val rule = rules[name] ?: return null
        val args = (1..rule.arity).map { ":p$it" }
        val ok = rule.translate(RuleContext(version), args.map { CallArg(it) }) as? Translation.Ok ?: return null
        return "$name(${args.joinToString(", ")})" to ok.text
    }

    /** Образец частного случая: пробные аргументы подставлены в правило, а числа и строки-пробники в тексте заменены обратно на `:pN` (в код попадёт сам литерал вызова). */
    private fun variantText(rule: UdfRule, v: RuleVariant, version: FbVersion): String? {
        val ok = rule.translate(RuleContext(version), v.sample.map { CallArg(it) }) as? Translation.Ok ?: return null
        // в образце вместо пробного литерала стоит аргумент :p1 (у приведения длина зависит от литерала: varchar(n))
        var text = Regex("cast\\('…(\\d*)' as varchar\\(\\d+\\)\\)").replace(ok.text) { "cast(:p${it.groupValues[1].ifEmpty { "1" }} as varchar(n))" }.replace("'…'", ":p1")
        v.sample.forEachIndexed { i, a -> if (SAMPLE_LITERAL.matches(a)) text = text.replace(a, ":p${i + 1}") }
        return text
    }

    /** Пробные литералы: число и строка `'…N'` (N номер аргумента); в образце они заменяются обратно на `:pN`. */
    private val SAMPLE_LITERAL = Regex("-?\\d+|'…\\d+'")
    private val COALESCE_NUM = Regex("coalesce\\(:p(\\d+), 0\\)")
    private val COALESCE_STR = Regex("coalesce\\(:p(\\d+), " + Regex.escape(CallArg.EMPTY_VARCHAR) + "\\)")

    /**
     * Частные случаи для правил, где аргумент оборачивается в `coalesce` (NULL это 0 или пустая строка у UDF): литерал NULL не бывает, и тогда обёртки нет.
     * Аргументы, обёрнутые в числовой или строковый `coalesce`, находятся по общему виду замены; варианты: все такие аргументы литералы (если их больше одного),
     * затем по одному. Вариант, где текст не отличается от общего, пропускается. Правила с ручными вариантами не трогаются.
     */
    /** Аргументы, которые общий вид замены оборачивает в `coalesce` (числовой или строковый): номер → вид; null, если таких нет. */
    private fun coalescedKinds(r: UdfRule): Pair<String, java.util.TreeMap<Int, UdfTemplate.ArgKind>>? {
        if (r.arity == 0) return null
        val general = (r.translate(RuleContext(FbVersion.V5_0), (1..r.arity).map { CallArg(":p$it") }) as? Translation.Ok)?.text ?: return null
        val kinds = java.util.TreeMap<Int, UdfTemplate.ArgKind>()
        COALESCE_NUM.findAll(general).forEach { kinds[it.groupValues[1].toInt()] = UdfTemplate.ArgKind.NUMBER }
        COALESCE_STR.findAll(general).forEach { kinds.putIfAbsent(it.groupValues[1].toInt(), UdfTemplate.ArgKind.STRING) }
        return if (kinds.isEmpty()) null else general to kinds
    }

    private fun withAutoVariants(r: UdfRule): UdfRule {
        if (r.variants.isNotEmpty()) return r
        val (general, kinds) = coalescedKinds(r) ?: return r
        val sets = (if (kinds.size > 1) listOf(kinds.keys.toList()) else emptyList()) + kinds.keys.map { listOf(it) }
        val variants = sets.map { set ->
            val sample = (1..r.arity).map { i -> if (i in set) (if (kinds[i] == UdfTemplate.ArgKind.NUMBER) "${7000000 + i}" else "'…$i'") else ":p$i" }
            RuleVariant(sample, set.associateWith { kinds.getValue(it) })
        }.filter { variantText(r, it, FbVersion.V5_0).let { text -> text != null && text != general } }
        return if (variants.isEmpty()) r else UdfRule(r.name, r.arity, r.minVersion, r.helpers, r.optionalHelpers, r.proposalNote, variants, r.alternative, r.translate)
    }

    /**
     * Автозамена в виде шаблона своей замены ([UdfTemplate]): общее выражение без обёрток `coalesce` и по правилу подготовки на каждый аргумент, который
     * оборачивается (число или строка в вызове идёт как есть, остальное в `coalesce`). Нужна кнопке «Скопировать из автозамены»: результат применяется так же,
     * как сама автозамена (частные случаи с приведением литерала к `varchar(n)` общим выражением не повторяются). null, если автозамены нет.
     */
    fun templateFromAutomatic(name: String, version: FbVersion): String? {
        val rule = rules[name] ?: return null
        // замена 1-в-1: хранимая функция с теми же аргументами в том же порядке и без частных случаев по виду аргумента
        if (rule.variants.isEmpty()) {
            val probe = (rule.translate(RuleContext(version), (1..rule.arity).map { CallArg(":p$it") }) as? Translation.Ok)?.takeIf { it.oneToOne }
            if (probe != null && rule.arity > 0) return UdfTemplate.renameTemplate(probe.text.substringBefore('('))
        }
        val general = example(name, version)?.second ?: return null
        // автозамена приводит строковый литерал к varchar(n) (иначе он CHAR, и '' превращается в пробелы): тогда правило подготовки такое же
        val literalRules = (1..rule.arity).mapNotNull { n ->
            val sample = "'abcd'"
            val args = (1..rule.arity).map { if (it == n) CallArg(sample) else CallArg(":p$it") }
            val text = (rule.translate(RuleContext(version), args) as? Translation.Ok)?.text
            if (text != null && "cast($sample as varchar(4))" in text) n to "cast(:i$n as varchar(:len$n))" else null
        }.toMap()
        return UdfTemplate.withPreparation(general, literalRules)
    }

    /** Частные случаи образца: условия и выражение (общий вид даёт [example]); подпись условия строит [UdfRetireDialog.conditionText], как и у своей замены. */
    fun variantExamples(name: String, version: FbVersion): List<Pair<Map<Int, UdfTemplate.ArgKind>, String>> {
        val rule = rules[name] ?: return emptyList()
        return rule.variants.mapNotNull { v -> variantText(rule, v, version)?.let { v.conditions to it } }
    }

    /** Шаблон альтернативной замены или null, если у правила её нет. */
    fun alternativeTemplate(name: String): String? = rules[name]?.alternative?.template

    private fun padLength(a: CallArg): String = if ((a.intLiteral ?: -1) >= 0) a.text else "maxvalue(${a.num()}, 0)"

    private fun divisor(b: CallArg): Translation? =
        if (b.intLiteral == 0) Translation.No("udf.problem.zeroDivisor") else null

    /**
     * Автозамена одна: хранимая функция `RFUNC_SUBSTR`, она повторяет правила UDF для любого начала и длины (нулевое и отрицательное начало,
     * отрицательная длина). Встроенный `substring` не предлагается автоматически: он описан в пояснении как вариант для своей замены после
     * проверки мест вызова. На 2.5 хранимых функций нет, поэтому каждый вызов получает пояснение [LEGACY_BLOCKING] и не переводится.
     */
    private fun substr(ctx: RuleContext, a: List<CallArg>): Translation = Translation.Ok(
        "RFUNC_SUBSTR(${a[0].text}, ${a[1].text}, ${a[2].text})", helpers = setOf("RFUNC_SUBSTR"), oneToOne = true,
        note = when {
            ctx.version >= FbVersion.V3_0 -> null
            // небезопасное для встроенного substring начало: это место показывается в списке
            (a[1].intLiteral ?: 0) <= 0 -> "udf.note.computedStart"
            // положительное число в начале: вызов тоже не переводится (хранимых функций нет), но в списке его нет
            else -> "udf.note.substrSafe"
        },
    )
}
