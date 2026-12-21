package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RfuncRewriterTest {
    private fun rw(src: String, vararg only: String, version: FbVersion = FbVersion.V5_0, doubles: DoubleCasts = DoubleCasts.NEAR_DIVISION) =
        UdfRewriter(RfuncRules.rules, version, doubles).rewrite(src, only.toSet())

    private fun one(src: String, vararg only: String) = rw(src, *only).text

    @Test
    fun simpleCallsAreStoredFunctions() {
        // рекомендация: хранимая функция с теми же типами, что у UDF; NULL она превращает в 0 или пустую строку сама
        assertEquals("x = RFUNC_STRLEN(NAME);", one("x = StrLen(NAME);", "STRLEN"))
        assertEquals("x = RFUNC_Z(A);", one("x = z(A);", "Z"))
        assertEquals("x = RFUNC_C(A);", one("x = C(A);", "C"))
        assertEquals("x = RFUNC_ABS(A);", one("x = abs(A);", "ABS"))
        // выражение на встроенных функциях это альтернатива
        assertEquals("char_length(coalesce(:p1, cast('' as varchar(1))))", RfuncRules.alternativeTemplate("STRLEN"))
        assertEquals("abs(coalesce(:p1, 0))", RfuncRules.alternativeTemplate("ABS"))
        }

    @Test
    fun literalsAndTranslatedCallsAreNotWrappedAgain() {
        assertEquals("RFUNC_STRLEN('abc')", one("StrLen('abc')", "STRLEN"))
        assertEquals("RFUNC_ABS(RFUNC_Z(A))", one("abs(z(A))", "ABS", "Z"))
        assertEquals("RFUNC_STRLEN(RFUNC_C(A))", one("StrLen(C(A))", "STRLEN", "C"))
        // z(...) ещё не переведена, но rfunc-функция NULL не возвращает
        assertEquals("RFUNC_ABS(z(A))", one("abs(z(A))", "ABS"))
        }

    @Test
    fun bitFunctionsArePassedAsTheyAre() {
        assertEquals("RFUNC_BITAND(flags, 4)", one("BITAND(flags, 4)", "BITAND"))
        assertEquals("RFUNC_BITOR(1, f)", one("BITOR(1, f)", "BITOR"))
        assertEquals("RFUNC_BITXOR(3, 5)", one("BITXOR(3, 5)", "BITXOR"))
        assertEquals("RFUNC_BITNOT(5)", one("BITNOT(5)", "BITNOT"))
        assertEquals("RFUNC_BITNOT(x)", one("BITNOT(x)", "BITNOT"))
        assertEquals("RFUNC_BITAND(a, b + 1)", one("BITAND(a, b + 1)", "BITAND"))
        }

    @Test
    fun storedFunctionRecommendationHasNoVariants() {
        // у рекомендации (вызов хранимой функции) частных случаев нет: NULL функция обрабатывает сама
        assertEquals(emptyList(), RfuncRules.variantExamples("BITAND", FbVersion.V5_0))
        assertEquals(emptyList(), RfuncRules.variantExamples("ABS", FbVersion.V5_0))
        }

    @Test
    fun nestedCallsOfTheSameFunction() {
        assertEquals("RFUNC_LONGTRIM(RFUNC_TRIM(A))", one("LongTrim(trim(A))", "TRIM", "LONGTRIM"))
        assertEquals("RFUNC_LTRIM(RFUNC_LTRIM(A))", one("ltrim(ltrim(A))", "LTRIM"))
        }

    @Test
    fun spaceBeforeParenthesisAndMultilineArguments() {
        assertEquals("RFUNC_STRLEN(X)", one("STRLEN (X)", "STRLEN"))
        assertEquals("RFUNC_SUBSTR(A,\n 1,\n 5)", one("SubStr(A,\n 1,\n 5)", "SUBSTR"))
        }

    @Test
    fun skipsStringsCommentsVariablesAndFields() {
        val src = "-- strlen(x)\n/* strlen(y) */ a = ':strlen(z)'; b = :STRLEN; c = T.STRLEN(1); \"STRLEN\"(2);"
        val r = rw(src, "STRLEN")
        assertEquals(src, r.text)
        assertTrue(r.problems.isNotEmpty() || !r.changed)
    }

    @Test
    fun callInsideStringIsReported() {
        val r = rw("execute statement 'select strlen(a) from t';", "STRLEN")
        assertEquals("execute statement 'select strlen(a) from t';", r.text)
        assertEquals(listOf("udf.problem.inString"), r.problems.map { it.reason })
        assertEquals(1, r.problems.single().line)
    }

    @Test
    fun procedureWithTheSameNameIsNotACall() {
        val src = "execute procedure C(1); select * from Z(2);"
        assertEquals(src, one(src, "C", "Z"))
    }

    @Test
    fun commentsInsideCallStayWhereTheyWere() {
        val r = rw("x = CIF(a, 'b', --c\n 'd');\ny = 1;", "CIF")
        assertTrue(r.problems.isEmpty(), r.problems.toString())
        // комментарий остаётся у своего аргумента, после него перенос строки (закрывающая скобка не должна попасть в комментарий)
        assertTrue(r.text.contains("--c\n"), r.text)
        val n = rw("v = SubStr(SubStr(d, 1, 255  -- fix\n), 1, 5);", "SUBSTR")
        assertTrue(n.problems.isEmpty(), n.problems.toString())
        assertTrue(n.text.contains("255  -- fix\n"), n.text)
    }

    @Test
    fun layoutOfARenamedCallIsKept() {
        val src = "v = SubStr(\n    SubStr(\n      d,\n      1,\n      255      -- fix\n    ),\n    1,\n    5\n  );"
        val r = rw(src, "SUBSTR")
        assertEquals(src.replace("SubStr", "RFUNC_SUBSTR"), r.text)
    }

    @Test
    fun wrongArityIsReported() {
        val r = rw("x = SUBSTR(a, 1);", "SUBSTR")
        assertEquals("x = SUBSTR(a, 1);", r.text)
        assertEquals("udf.problem.arity", r.problems.single().reason)
    }

    @Test
    fun substringStartVariants() {
        // автозамена одна, RFUNC_SUBSTR, при любом начале (встроенный substring только в описании для своей замены)
        for (call in listOf("substr(A, 2, 3)", "substr(A, P, L)", "substr(A, 0, 3)", "substr(A, -2, 1)")) {
            val r = rw(call, "SUBSTR")
            assertEquals("RFUNC_SUBSTR" + call.removePrefix("substr"), r.text)
            assertEquals(setOf("RFUNC_SUBSTR"), r.helpers)
            assertTrue(r.notes.isEmpty())
            val r25 = rw(call, "SUBSTR", version = FbVersion.V2_5)
            assertEquals("RFUNC_SUBSTR" + call.removePrefix("substr"), r25.text) // на 2.5 вызов не применяется: udf.note.computedStart блокирует объект
            assertTrue(r25.problems.isEmpty())
            assertEquals(if (call.startsWith("substr(A, 2")) null else 1, r25.notes["udf.note.computedStart"])
            assertTrue(r25.noteHits.isNotEmpty())
        }
    }

    @Test
    fun strposRecommendationHasNoConditions() {
        for (src in listOf("strpos('b', S)", "strpos(P, S)")) {
            val r = rw(src, "STRPOS")
            assertEquals(src.replace("strpos", "RFUNC_STRPOS"), r.text)
        }
        assertEquals(setOf("RFUNC_STRPOS"), RfuncRules.rules["STRPOS"]!!.helpers)
        assertEquals(FbVersion.V3_0, RfuncRules.rules["STRPOS"]!!.minVersion)
    }

    @Test
    fun strposAlternativeHasConditionsAndWorksOnEveryVersion() {
        val template = RfuncRules.alternativeTemplate("STRPOS")!!
        UdfTemplate.validate(template, 2)
        val e = "cast('' as varchar(1))"
        assertEquals("position('b', coalesce(S, $e))", UdfTemplate.substitute(template, listOf(CallArg("'b'"), CallArg("S"))))
        assertEquals("iif(char_length(coalesce(P, $e)) = 0, 0, position(coalesce(P, $e), coalesce(S, $e)))", UdfTemplate.substitute(template, listOf(CallArg("P"), CallArg("S"))))
        assertEquals("abs(coalesce(:p1, 0))", RfuncRules.alternativeTemplate("ABS"))
    }

    @Test
    fun conditionals() {
        // хранимая функция принимает ветки как VARCHAR: приводить литералы к varchar не нужно
        assertEquals("RFUNC_CIF(F, 'yes', 'no')", one("cif(F, 'yes', 'no')", "CIF"))
        assertEquals("RFUNC_CIF(F, 'it''s', '')", one("cif(F, 'it''s', '')", "CIF"))
        assertEquals("RFUNC_CIF(F, 'yes', Y)", one("cif(F, 'yes', Y)", "CIF"))
        assertEquals("RFUNC_CIF(F, X, Y)", one("cif(F, X, Y)", "CIF"))
        assertEquals("RFUNC_RIIF(F, A, B)", one("riif(F, A, B)", "RIIF"))
        assertEquals("RFUNC_DZERO(6, B, 99)", one("dzero(6, B, 99)", "DZERO"))
        // альтернатива: iif; к VARCHAR приводится один литерал (первый), остальное как есть: тип результата определяет любая ветка VARCHAR
        assertTrue(RfuncRules.alternativeTemplate("CIF")!!.startsWith("iif(coalesce(:p1, 0) = 0, "))
        }

    @Test
    fun weekdayNumberingAndSeconds() {
        // рекомендация это хранимая функция (NULL-дата у UDF 17.11.1858, результат не NULL); выражение остаётся альтернативой
        assertEquals("RFUNC_DOW(D)", one("dow(D)", "DOW"))
        assertEquals("RFUNC_WEEK_DAY(D)", one("week_day(D)", "WEEK_DAY"))
        assertEquals("RFUNC_EXTRACTSECOND(D)", one("extractsecond(D)", "EXTRACTSECOND"))
        assertEquals("iif(extract(weekday from :p1) = 0, 7, extract(weekday from :p1))", RfuncRules.alternativeTemplate("DOW"))
        assertEquals("trunc(extract(second from :p1))", RfuncRules.alternativeTemplate("EXTRACTSECOND"))
        // на 2.5 хранимых функций нет: «сначала переведите базу»
        assertEquals(FbVersion.V3_0, RfuncRules.rules["DOW"]!!.minVersion)
    }

    @Test
    fun dateArithmeticIsAStoredFunctionWithAChainAsAlternative() {
        assertEquals("RFUNC_INCDATE(D, -6, 0, 0)", one("incdate(D, -6, 0, 0)", "INCDATE"))
        assertEquals("RFUNC_INCDATETIME(D, 0, M, 1, 0, 0, 0)", one("incdatetime(D, 0, M, 1, 0, 0, 0)", "INCDATETIME"))
        // альтернатива складывает годы, месяцы и дни в порядке UDF (год, месяц, день), а не наоборот
        assertEquals("dateadd(day, coalesce(:p2, 0), dateadd(month, coalesce(:p3, 0), dateadd(year, coalesce(:p4, 0), :p1)))", RfuncRules.alternativeTemplate("INCDATE"))
    }

    @Test
    fun doubleResultsAreStoredFunctionsWithoutCasts() {
        // хранимая функция возвращает DOUBLE PRECISION, как UDF: приведений в скрипте нет и деление вещественное
        assertEquals("RFUNC_ABS(A) / B", one("abs(A) / B", "ABS"))
        assertEquals("A / RFUNC_Z(B)", one("A / z(B)", "Z"))
        assertEquals("x = RFUNC_ABS(A) * 2", one("x = abs(A) * 2", "ABS"))
        assertEquals("/* a */ RFUNC_ABS(A)", one("/* a */ abs(A)", "ABS"))
        assertEquals("RFUNC_ABS(A) + 1", rw("abs(A) + 1", "ABS", doubles = DoubleCasts.ALWAYS).text)
        }

    @Test
    fun trimIsAStoredFunction() {
        assertEquals("RFUNC_TRIM(A)", one("trim(A)", "TRIM"))
        assertEquals("RFUNC_LONGTRIM(A)", one("longtrim(A)", "LONGTRIM"))
        assertEquals("RFUNC_STRLEN(RFUNC_TRIM(A))", one("strlen(trim(A))", "STRLEN", "TRIM"))
        }

    @Test
    fun builtinTrimSyntaxIsNotAUdfCall() {
        val src = "a = trim(both from x); b = TRIM(' ' FROM y); c = trim(z); d = trim(leading '0' from w);"
        assertEquals("a = trim(both from x); b = TRIM(' ' FROM y); c = RFUNC_TRIM(z); d = trim(leading '0' from w);", one(src, "TRIM"))
        assertEquals("RFUNC_LTRIM(A)", one("ltrim(A)", "LTRIM"))
        }

    @Test
    fun lineNumbersAndNotes() {
        val r = rw("a;\nb;\nx = mod(A, B);", "MOD")
        assertEquals("a;\nb;\nx = RFUNC_MOD(A, B);", r.text)
        assertEquals(mapOf("udf.note.divisor" to 1), r.notes)
        assertEquals(mapOf("MOD" to 1), r.replaced)
        assertEquals("udf.problem.zeroDivisor", rw("mod(A, 0)", "MOD").problems.single().reason)
    }

    @Test
    fun translationsDoNotCallFunctionsShadowedByOtherUdfs() {
        val args = listOf("A", "B", "C", "D", "E", "F", "G").map { CallArg(it) }
        // trim(both|leading|trailing from ...) это синтаксис самого языка, UDF его не перекрывает
        val call = Regex("(?<![A-Za-z_0-9$])([A-Za-z_][A-Za-z_0-9$]*)\\s*\\((?!\\s*(both|leading|trailing)\\b)")
        for (rule in RfuncRules.rules.values) {
            val text = (rule.translate(RuleContext(FbVersion.V5_0), args.take(rule.arity)) as? Translation.Ok)?.text ?: continue
            for (m in call.findAll(text)) {
                val name = m.groupValues[1].uppercase()
                if (name in RfuncRules.rules && name != rule.name) throw AssertionError("${rule.name} -> $text вызывает $name, которую перекроет UDF")
            }
        }
    }

    @Test
    fun rfuncModuleNames() {
        assertTrue(RfuncRules.isRfuncModule("rfunc"))
        assertTrue(RfuncRules.isRfuncModule("RFUNC.dll"))
        assertTrue(!RfuncRules.isRfuncModule("ib_udf"))
    }

    // ---------- пометки «замена UDF» в скриптах отказа

    private fun annotated(source: String, vararg only: String) = UdfRewriter(RfuncRules.rules, FbVersion.V5_0, annotate = true).rewrite(source, only.toSet())

    // замена выражением (не вызовом RFUNC_*): только такие вызовы помечаются комментарием
    private val exprRules = RfuncRules.rules + ("MYFN" to UdfTemplate.rule("MYFN", 2, "greatest(:p1, :p2)")) + ("MYONE" to UdfTemplate.rule("MYONE", 1, "abs(:p1)"))
    private fun annotatedExpr(source: String, vararg only: String) = UdfRewriter(exprRules, FbVersion.V5_0, annotate = true).rewrite(source, only.toSet())

    @Test
    fun annotatedRewriteMarksOnlyTheOutermostCallWithItsOriginalText() {
        val r = annotatedExpr("fl = MyFn(MyFn(a, b), c);", "MYFN")
        // вложенный вызов входит в текст внешнего, поэтому отдельной пометки у него нет
        assertEquals(1, Regex("/\\* замена UDF:").findAll(r.text).count())
        assertTrue(r.text.endsWith(" /* замена UDF: MyFn(MyFn(a, b), c) */;"), r.text)
        assertTrue(r.text.startsWith("fl = greatest("), r.text)
    }

    @Test
    fun annotationIsOffByDefaultAndForCheckingExpressions() {
        assertEquals("x = greatest(a, b);", UdfRewriter(exprRules, FbVersion.V5_0).rewrite("x = MYFN(a, b);", setOf("MYFN")).text)
        assertEquals("x = greatest(a, b) /* замена UDF: MYFN(a, b) */;", annotatedExpr("x = MYFN(a, b);", "MYFN").text)
        // замена вызовом хранимой функции RFUNC_* один в один (был BITNOT, стал RFUNC_BITNOT): комментария нет
        assertEquals("x = RFUNC_BITNOT(a);", annotated("x = BITNOT(a);", "BITNOT").text)
        // а своя замена или альтернатива, даже вызовом rfunc_*, помечается: аргументы там могут быть переставлены
        val own = UdfRewriter(RfuncRules.rules + ("MYFN" to UdfTemplate.rule("MYFN", 2, "RFUNC_F(:p2, :p1)")), FbVersion.V5_0, annotate = true)
        assertEquals("x = RFUNC_F(b, a) /* замена UDF: MYFN(a, b) */;", own.rewrite("x = MYFN(a, b);", setOf("MYFN")).text)
    }

    @Test
    fun annotationKeepsTheCommentValid() {
        // `*/` в литерале исходного вызова не должен закрыть комментарий раньше времени, переносы строк сжимаются
        val r = annotatedExpr("x = MYONE('a*/b');", "MYONE")
        assertTrue(r.text.contains("/* замена UDF: MYONE('a* /b') */"), r.text)
        assertTrue(annotatedExpr("x = MYONE(\n    c\n);", "MYONE").text.contains("/* замена UDF: MYONE( c ) */"))
        // очень длинный исходный вызов обрезается
        val long = "x = MYONE('" + "a".repeat(400) + "');"
        val t = annotatedExpr(long, "MYONE").text
        val comment = t.substringAfter("/* ").substringBefore(" */")
        assertTrue(comment.length <= 12 + 160 && comment.endsWith("…"), comment)
    }

    @Test
    fun everyCommentedCallIsMarkedAndOnlyReplacedOnes() {
        val r = annotatedExpr("a = MYONE(x); b = OTHER(y); c = MYONE(MYONE(z));", "MYONE")
        assertEquals(2, Regex("/\\* замена UDF:").findAll(r.text).count())
        assertTrue("/* замена UDF: OTHER" !in r.text)
        assertTrue(r.text.contains("/* замена UDF: MYONE(MYONE(z)) */"), r.text)
    }

    @Test
    fun stringArgumentIsPassedToTheStoredFunctionAsIs() {
        // NULL строкового аргумента (в том числе CHAR(n)) превращает в пустую строку сама хранимая функция (параметр VARCHAR), дополнения пробелами нет
        assertEquals("x = RFUNC_STRLEN(NAME);", UdfRewriter(RfuncRules.rules, FbVersion.V5_0).rewrite("x = STRLEN(NAME);", setOf("STRLEN")).text)
        }

    // ---------- результат как у UDF: типы

    private fun prod(src: String, vararg only: String) = UdfRewriter(RfuncRules.rules, FbVersion.V5_0).rewrite(src, only.toSet()).text

    @Test
    fun noDoubleCastByDefaultTheScriptIsTheSample() {
        // в скрипте ровно то, что показано в образце замены: вызов хранимой функции без приведений
        assertEquals("x = (RFUNC_ABS(a)) / 2;", prod("x = (ABS(a)) / 2;", "ABS"))
        assertEquals("x = RFUNC_ABS(a) * 3 / 2;", prod("x = ABS(a) * 3 / 2;", "ABS"))
        assertEquals("x = (RFUNC_MAXNUM(a, b) + 1) / 2;", prod("x = (MAXNUM(a, b) + 1) / 2;", "MAXNUM"))
        }

    @Test
    fun stringResultOfAUdfIsVarcharEvenForLiteralArguments() {
        // результат хранимой функции VARCHAR, как у UDF (CSTRING): литерал в аргументе не требует приведений
        assertEquals("x = RFUNC_RUPPER('abc');", prod("x = LONGRUPPER('abc');", "LONGRUPPER"))
        assertEquals("x = RFUNC_RLOWER('abc');", prod("x = RLOWER('abc');", "RLOWER"))
        assertEquals("x = RFUNC_RUPPER(a);", prod("x = RUPPER(a);", "RUPPER"))
        assertEquals("x = cast(ascii_char(65) as varchar(1));", prod("x = CHR(65);", "CHR"))
        assertEquals("x = RFUNC_C('abc');", prod("x = C('abc');", "C"))
        }

    @Test
    fun scriptIsExactlyTheSample() {
        // в скрипте ровно то, что показано в образце замены
        assertEquals("mu = coalesce(RFUNC_ROUND(mu, 0), 0);", rw("mu = coalesce(Round(mu, 0), 0);", "ROUND").text)
        assertEquals("x = RFUNC_ABS(a) * 3 / 2;", rw("x = abs(a) * 3 / 2;", "ABS").text)
        }

    @Test
    fun procedureCallsAreReplacedInTheirOwnContextOnly() {
        // замена вызова процедуры (форма «Заменить вызов»): после EXECUTE PROCEDURE, FROM и JOIN; в выражении вызов процедуры не бывает
        val rules = mapOf("P" to UdfTemplate.rule("P", 2, "Q(:p2, :p1)"))
        val src = "execute procedure P(a, b); for select x from P(1, 2) do y = 1; select * from t join P(3, 4) on 1 = 1; z = P(5, 6);"
        val r = UdfRewriter(rules, FbVersion.V5_0, annotate = true, procedures = true, annotationLabel = "call replaced").rewrite(src, setOf("P"))
        assertEquals("execute procedure Q(b, a) /* call replaced: P(a, b) */; for select x from Q(2, 1) /* call replaced: P(1, 2) */ do y = 1; select * from t join Q(4, 3) /* call replaced: P(3, 4) */ on 1 = 1; z = P(5, 6);", r.text)
        // функция наоборот: только в выражении
        val f = UdfRewriter(rules, FbVersion.V5_0).rewrite(src, setOf("P"))
        assertEquals("execute procedure P(a, b); for select x from P(1, 2) do y = 1; select * from t join P(3, 4) on 1 = 1; z = Q(6, 5);", f.text)
    }

    @Test
    fun narrowIntegerResultsAreIntegerLikeTheUdf() {
        assertEquals("x = RFUNC_EXTRACTYEAR(d);", prod("x = EXTRACTYEAR(d);", "EXTRACTYEAR"))
        assertEquals("x = RFUNC_WEEK_DAY(d);", prod("x = WEEK_DAY(d);", "WEEK_DAY"))
        // альтернатива без приведения: extract даёт SMALLINT вместо INTEGER у UDF, в арифметике это безвредно (пояснение udf.alt.smallint)
        assertEquals("extract(year from :p1)", RfuncRules.alternativeTemplate("EXTRACTYEAR"))
        assertEquals("extract(weekday from :p1)", RfuncRules.alternativeTemplate("WEEK_DAY"))
    }
}
