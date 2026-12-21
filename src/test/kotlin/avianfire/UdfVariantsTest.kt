package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UdfVariantsTest {
    private val e = "cast('' as varchar(1))"
    private val template = RfuncRules.alternativeTemplate("STRPOS")!!
    private val conditions = UdfVariants.of(template).map { it.conditions }

    private fun rewrite(choice: VariantChoice?, src: String): RewriteResult {
        val base = UdfTemplate.rule("STRPOS", 2, template)
        val rules = RfuncRules.rules + ("STRPOS" to (choice?.restrict(base) ?: base))
        return UdfRewriter(rules, FbVersion.V5_0).rewrite(src, setOf("STRPOS"))
    }

    @Test
    fun templateVariantsAreListed() {
        assertEquals(2, conditions.size)
        assertEquals(listOf(UdfTemplate.ArgKind.STRING_FILLED), conditions[0].values.toList())
        assertTrue(conditions[1].isEmpty())
        assertEquals(emptyList(), UdfVariants.of("rfunc_strpos(:p1, :p2)"))
    }

    @Test
    fun firstVariantReplacesOnlyLiteralCalls() {
        val r = rewrite(VariantChoice(0, conditions), "a = StrPos('b', S); c = StrPos(P, S);")
        assertEquals("a = position('b', coalesce(S, $e)) /* замена UDF: StrPos('b', S) */; c = StrPos(P, S);".replace(" /* замена UDF: StrPos('b', S) */", ""), r.text.replace(Regex(" /\\*.*?\\*/"), ""))
        assertEquals(1, r.replacedCount)
        assertEquals(1, r.skipped)
    }

    @Test
    fun lastVariantTakesWhatNoEarlierVariantTook() {
        val r = rewrite(VariantChoice(1, conditions), "a = StrPos('b', S); c = StrPos(P, S);")
        assertTrue("StrPos('b', S)" in r.text, r.text)
        assertTrue("iif(char_length(coalesce(P, $e)) = 0" in r.text, r.text)
        assertEquals(1, r.replacedCount)
        assertEquals(1, r.skipped)
    }

    @Test
    fun skippedCallKeepsNestedReplacements() {
        // внешний вызов не подходит варианту, вложенный в его аргумент подходит: он переписывается, внешний остаётся
        val r = rewrite(VariantChoice(0, conditions), "x = StrPos(P, StrPos('b', S));")
        assertTrue(r.text.startsWith("x = StrPos(P, position('b', coalesce(S, $e))"), r.text)
        assertEquals(1, r.replacedCount)
        assertEquals(1, r.skipped)
    }

    @Test
    fun withoutChoiceEverythingIsReplaced() {
        val r = rewrite(null, "a = StrPos('b', S); c = StrPos(P, S);")
        assertEquals(2, r.replacedCount)
        assertEquals(0, r.skipped)
    }

    @Test
    fun storedFunctionRecommendationsHaveNoVariants() {
        // рекомендация это вызов хранимой функции, NULL она обрабатывает сама: частных случаев по литералам нет
        for (name in listOf("C", "ABS", "STRPOS", "TRIM", "BITAND")) assertEquals(emptyList(), UdfVariants.of(RfuncRules.rules[name]!!), name)
    }

    @Test
    fun oneCharConditionMatchesASingleCharacterLiteral() {
        val k = UdfTemplate.ArgKind.STRING_CHAR
        assertTrue(k.matches(CallArg("'-'")))
        assertTrue(!k.matches(CallArg("'ab'")) && !k.matches(CallArg("''")) && !k.matches(CallArg("X")))
    }
}

class VariantScriptTest {
    private fun obj() = RetireObject(Kind.PROCEDURES, "P1", RewriteResult("x", mapOf("STRPOS" to 1), emptyList(), emptyMap()), "-- disable P1\n", "-- restore P1\n", "old", 0)

    private fun script(udf: String, skipped: Int, canDrop: Boolean) =
        UdfRetirement.writeScript("t", listOf(obj()), 1, emptyMap(), emptyList(), emptyList(), emptyList(), listOf(udf to canDrop), skipped)

    @Test
    fun conditionScriptDoesNotDisableObjectsWhenTheFunctionStays() {
        val s = script("STRPOS", skipped = 2, canDrop = false)
        assertTrue("-- restore P1" in s, s)
        assertTrue("-- disable P1" !in s, s)
        assertTrue("-- DROP EXTERNAL FUNCTION STRPOS;" in s, s)
        assertTrue(Regex("(?m)^DROP EXTERNAL").find(s) == null, s)
    }

    @Test
    fun fullScriptKeepsAllThreeSteps() {
        val s = script("STRPOS", skipped = 0, canDrop = true)
        assertTrue("-- disable P1" in s && "-- restore P1" in s && "\nDROP EXTERNAL FUNCTION STRPOS;" in s, s)
    }

    @Test
    fun functionNamedLikeABuiltinKeepsTheFullOrderEvenForACondition() {
        // пока UDF ABS объявлена, она перекрывает встроенную abs: объекты нужно вернуть после удаления, а не поверх
        val s = script("ABS", skipped = 1, canDrop = false)
        assertTrue("-- disable P1" in s, s)
    }
}
