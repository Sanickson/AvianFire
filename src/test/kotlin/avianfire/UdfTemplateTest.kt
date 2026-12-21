package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class UdfTemplateTest {
    private fun rewrite(template: String, call: String, arity: Int) =
        UdfRewriter(mapOf("ADD_USER" to UdfTemplate.rule("ADD_USER", arity, template)), FbVersion.V5_0).rewrite(call, setOf("ADD_USER"))

    @Test
    fun argumentsAreReorderedSkippedAndRepeated() {
        assertEquals("x = rfunc_add_user(a, c);", rewrite("rfunc_add_user(:p1, :p3)", "x = ADD_USER(a, b, c, d);", 4).text)
        assertEquals("rfunc_add_user(d, 'x y', a)", rewrite("rfunc_add_user(:p4, :p5, :p1)", "ADD_USER(a, b, c, d, 'x y')", 5).text)
        assertEquals("f(a, a)", rewrite("f(:p1, :p1)", "ADD_USER(a, b)", 2).text)
    }

    @Test
    fun complexArgumentsAndNonCallTemplatesAreParenthesized() {
        assertEquals("f((a + 1), b)", rewrite("f(:p1, :p2)", "ADD_USER(a + 1, b)", 2).text)
        assertEquals("(a || b)", rewrite(":p1 || :p2", "ADD_USER(a, b)", 2).text)
        assertEquals("a", rewrite(":p1", "ADD_USER(a, b)", 2).text)
        assertEquals("rfunc_const()", rewrite("rfunc_const()", "ADD_USER(a, b)", 2).text)
    }

    @Test
    fun parameterRulesRepeatTheAutomaticReplacement() {
        // то же, что делает автозамена BITAND: число в вызове идёт как есть, остальное оборачивается в coalesce
        val template = UdfTemplate.compose(
            listOf(
                UdfTemplate.ParamRule(1, UdfTemplate.ArgKind.NUMBER, ":i1"), UdfTemplate.ParamRule(1, UdfTemplate.ArgKind.ANY, "coalesce(:i1, 0)"),
                UdfTemplate.ParamRule(2, UdfTemplate.ArgKind.NUMBER, ":i2"), UdfTemplate.ParamRule(2, UdfTemplate.ArgKind.ANY, "coalesce(:i2, 0)"),
            ),
            listOf(UdfTemplate.Variant(emptyMap(), "bin_and(:p1, :p2)")),
        )
        UdfTemplate.validate(template, 2)
        // это же правила подготовки, в которые раскладывается выражение-альтернатива BITAND (рекомендация теперь вызов RFUNC_BITAND)
        assertEquals(template, UdfTemplate.withPreparation(RfuncRules.alternativeTemplate("BITAND")!!))
        assertEquals("bin_and(coalesce(flags, 0), 4)", rewrite(template, "ADD_USER(flags, 4)", 2).text)
        // сложный аргумент берётся в скобки, как и в общем выражении
        assertEquals("bin_and(coalesce((a + 1), 0), coalesce(b, 0))", rewrite(template, "ADD_USER(a + 1, b)", 2).text)
        // правила хранятся в шаблоне и не мешают вариантам общего выражения
        assertEquals(4, UdfTemplate.paramRules(template).size)
        assertEquals(1, UdfTemplate.parse(template).size)
        assertEquals("bin_and(:p1, :p2)", UdfTemplate.summary(template))
        assertEquals(template, UdfTemplate.compose(UdfTemplate.paramRules(template), UdfTemplate.parse(template)))
        // без правил аргумент идёт как есть, а правило с лишним номером не проходит проверку
        assertEquals("f(a)", rewrite("f(:p1)", "ADD_USER(a, b)", 2).text)
        assertFailsWith<IllegalArgumentException> { UdfTemplate.validate("@p3\nx\nf(:p1)", 2) }
        assertFailsWith<IllegalArgumentException> { UdfTemplate.validate("@p1\ng(:i5)\nf(:p1)", 2) }
    }

    @Test
    fun copyFromAutomaticReplacementGivesTheSameResult() {
        // «Скопировать из рекомендации»: шаблон с правилами подготовки аргументов даёт то же, что сама автозамена (кроме внешнего cast до double precision, которого нет
        // и в образце). Исключения, где автозамена хитрее шаблона: CHR (литерал остаётся ascii_char), STRREPEAT (литерал из одного символа без char_length)
        // и CIF (к varchar приводится только первый литерал, шаблон приводит каждый: тип результата тот же)
        // и PAD*: неотрицательный числовой литерал длины автозамена пишет как есть, шаблон оборачивает в maxvalue(…, 0) (результат тот же)
        val skip = setOf("CHR", "STRREPEAT", "LONGSTRREPEAT", "CIF", "LONGCIF", "PADLEFT", "PADRIGHT", "LONGPADLEFT", "LONGPADRIGHT")
        var compared = 0
        for (rule in RfuncRules.rules.values) {
            val template = RfuncRules.templateFromAutomatic(rule.name, FbVersion.V5_0) ?: continue
            UdfTemplate.validate(template, rule.arity)
            val kinds = UdfTemplate.paramRules(template).filter { it.kind != UdfTemplate.ArgKind.ANY }.associate { it.index to it.kind }
            fun literal(i: Int) = when (kinds[i]) { UdfTemplate.ArgKind.NUMBER -> "5"; UdfTemplate.ArgKind.STRING -> "'s'"; else -> "a" }
            val calls = listOf(List(rule.arity) { "a" }, List(rule.arity) { literal(it + 1) }) +
                (0 until rule.arity).filter { it + 1 in kinds }.map { i -> List(rule.arity) { if (it == i) literal(it + 1) else "a" } }
            for (args in calls.distinct()) {
                val call = "${rule.name}(${args.joinToString(", ")})"
                val ours = UdfRewriter(mapOf(rule.name to rule), FbVersion.V5_0).rewrite(call, setOf(rule.name)).text.let { Regex("^cast\\((.*) as double precision\\)$").matchEntire(it)?.groupValues?.get(1) ?: it }
                val copy = UdfRewriter(mapOf(rule.name to UdfTemplate.rule(rule.name, rule.arity, template)), FbVersion.V5_0).rewrite(call, setOf(rule.name)).text
                if (rule.name !in skip) assertEquals(ours, copy, call)
                compared++
            }
        }
        assertTrue(compared > 60, "сравнено $compared")
        // рекомендация это вызов хранимой функции, «Скопировать из рекомендации» даёт его же, без правил подготовки
        assertEquals("@rename RFUNC_BITAND", RfuncRules.templateFromAutomatic("BITAND", FbVersion.V5_0))
        assertEquals("@rename RFUNC_C", RfuncRules.templateFromAutomatic("C", FbVersion.V5_0))
        assertEquals("RFUNC_C('abc')", rewrite(RfuncRules.templateFromAutomatic("C", FbVersion.V5_0)!!, "ADD_USER('abc')", 1).text)
        // альтернатива раскладывается в правила подготовки: BITAND, ровно четыре строки правил и общее выражение
        assertEquals("@p1=number\n:i1\n@p1\ncoalesce(:i1, 0)\n@p2=number\n:i2\n@p2\ncoalesce(:i2, 0)\nbin_and(:p1, :p2)", UdfTemplate.withPreparation(RfuncRules.alternativeTemplate("BITAND")!!))
        // у автозамены без coalesce правил подготовки нет
        assertEquals("@rename RFUNC_STRPOS", RfuncRules.templateFromAutomatic("STRPOS", FbVersion.V5_0))
        assertEquals(null, RfuncRules.templateFromAutomatic("MSGBOX", FbVersion.V5_0))
        assertFailsWith<IllegalArgumentException> { UdfTemplate.validate("@p1=string\ncast(:i1 as varchar(:len3))\n:p1", 2) }
    }

    @Test
    fun multilineExpressionWithCaseSurvivesTheTemplateFormat() {
        val expr = "case\n    when :p1 > 0 then :p1\n    else -:p1\nend"
        val template = UdfTemplate.compose(listOf(UdfTemplate.ParamRule(1, UdfTemplate.ArgKind.ANY, "coalesce(:i1, 0)")), listOf(UdfTemplate.Variant(emptyMap(), expr)))
        UdfTemplate.validate(template, 1)
        assertEquals(expr, UdfTemplate.parse(template).single().expression)
        assertEquals("case when :p1 > 0 then :p1 else -:p1 end", UdfTemplate.summary(template))
        assertEquals("(case\n    when coalesce(x, 0) > 0 then coalesce(x, 0)\n    else -coalesce(x, 0)\nend)", UdfTemplate.substitute(template, listOf(CallArg("x"))))
        // редактор отдаёт то же самое и принимает обратно
        val editor = UdfTemplateEditor(1, java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, 13), template)
        assertEquals(template, editor.text)
    }

    @Test
    fun customReplacementIsMarked() {
        val r = rewrite("g(:p1)", "ADD_USER(a, b)", 2)
        assertEquals(mapOf("udf.note.custom" to 1), r.notes)
    }

    @Test
    fun invalidTemplates() {
        assertFailsWith<IllegalArgumentException> { UdfTemplate.validate("  ", 2) }
        assertFailsWith<IllegalArgumentException> { UdfTemplate.validate("f(:p3)", 2) }
        assertFailsWith<IllegalArgumentException> { UdfTemplate.validate("f(:p1)", 0) }
        UdfTemplate.validate("f(:p2, :p1)", 2)
        UdfTemplate.validate("now_const()", 0)
    }

    @Test
    fun formValuesGoIntoTheCallExactlyAsEntered() {
        // ровно то, что введено (только крайние пробелы убираются); единственное исключение: пустое поле это NULL
        assertEquals("NULL", UdfRetireDialog.argument(""))
        assertEquals("NULL", UdfRetireDialog.argument("   "))
        assertEquals("null", UdfRetireDialog.argument(" null "))
        assertEquals("NULL", UdfRetireDialog.argument("NULL"))
        assertEquals("'abc'", UdfRetireDialog.argument(" 'abc' "))
        assertEquals("abc", UdfRetireDialog.argument("abc"))
        assertEquals("cast('01.01.2026' as TIMESTAMP)", UdfRetireDialog.argument("cast('01.01.2026' as TIMESTAMP)"))
        assertEquals("cast(NULL as varchar(5))", UdfRetireDialog.argument("cast(NULL as varchar(5))"))
        assertEquals("'текст'", UdfRetireDialog.argumentExample("CSTRING(32767)"))
        assertEquals("cast('2026-01-01 10:20:30' as timestamp)", UdfRetireDialog.argumentExample("TIMESTAMP"))
        assertEquals("7", UdfRetireDialog.argumentExample("INTEGER BY DESCRIPTOR"))
    }

    @Test
    fun sameValueComparison() {
        assertTrue(UdfRetireDialog.sameValue("3.0", "3"))
        assertTrue(UdfRetireDialog.sameValue("2024-03-15 10:20:30.0", "2024-03-15 10:20:30"))
        assertTrue(!UdfRetireDialog.sameValue("abc", "abc "))
        assertTrue(!UdfRetireDialog.sameValue("1", "2"))
    }

    @Test
    fun zeroOrEmptyDivisorOfModAndDivIsNotRun() {
        assertTrue(UdfRetireDialog.unsafeCall("MOD", listOf("7", "0")))
        assertTrue(UdfRetireDialog.unsafeCall("div", listOf("7", "")))
        assertTrue(UdfRetireDialog.unsafeCall("DIV", listOf("7", " NULL ")))
        assertTrue(UdfRetireDialog.unsafeCall("MOD", listOf("7", "0.0")))
        assertTrue(!UdfRetireDialog.unsafeCall("MOD", listOf("7", "3")))
        assertTrue(!UdfRetireDialog.unsafeCall("ABS", listOf("0")))
    }

    @Test
    fun cequalLiteralStaysLiteralInRecommendationAlternativeAndCustom() {
        val call = "CEQUAL(:UpDown, '1')"
        val meta = RfuncRules.rules.getValue("CEQUAL")
        val ours = UdfRewriter(RfuncRules.rules, FbVersion.V5_0).rewrite(call, setOf("CEQUAL")).text
        val alt = UdfTemplate.withPreparation(meta.alternative!!.template)
        val altText = rewrite(alt, call.replace("CEQUAL", "ADD_USER"), 2).text
        val custom = rewrite(RfuncRules.templateFromAutomatic("CEQUAL", FbVersion.V5_0)!!, call.replace("CEQUAL", "ADD_USER"), 2).text
        println("OURS: $ours\nALT: $altText\nCUSTOM: $custom")
        for (t in listOf(ours, altText, custom)) assertTrue("coalesce('1'" !in t, t)
    }

    @Test
    fun oneToOneTemplateRenamesAndKeepsLayout() {
        val rule = UdfTemplate.rule("SUBSTR", 3, UdfTemplate.renameTemplate("my_sub"))
        val r = UdfRewriter(mapOf("SUBSTR" to rule), FbVersion.V5_0).rewrite("v = SubStr(\n   a,\n   1,   -- c\n   2\n);", setOf("SUBSTR"))
        assertEquals("v = my_sub(\n   a,\n   1,   -- c\n   2\n);", r.text)
        assertEquals("my_sub", UdfTemplate.renameTarget(UdfTemplate.renameTemplate("my_sub")))
        assertEquals(null, UdfTemplate.renameTarget(":p1 + 1"))
        UdfTemplate.validate(UdfTemplate.renameTemplate("my_sub"), 3)
        for (bad in listOf("", "1abc", "a b", "a-b")) {
            val e = runCatching { UdfTemplate.validate(UdfTemplate.renameTemplate(bad), 3) }.exceptionOrNull()
            assertTrue(e is IllegalArgumentException, bad)
        }
    }

    @Test
    fun recommendationWithStoredFunctionIsOneToOne() {
        assertEquals("@rename RFUNC_NUMINWORDS", RfuncRules.templateFromAutomatic("NUMINWORDS", FbVersion.V5_0))
    }

    @Test
    fun notOneToOneStillRebuildsFromArgumentsEvenWithComments() {
        // перестановка аргументов: собирается одной строкой, комментарий в конце аргумента не съедает остаток выражения
        val rule = UdfTemplate.rule("SUBSTR", 3, ":p1 + :p3 * :p2")
        val r = UdfRewriter(mapOf("SUBSTR" to rule), FbVersion.V5_0).rewrite("v = SubStr(\n a,\n 1, -- c\n 2\n) + 1;", setOf("SUBSTR"))
        assertEquals("v = (a + -- c\n 2 * 1) + 1;", r.text)
    }
}
