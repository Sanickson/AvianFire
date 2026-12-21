package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Контрольный пример: процедура `R_XMLPARSE` рабочей базы (тело, 24 вызова `LongSubStr`: 7 с нулевым литералом в начале, 15 с началом из
 * переменной, один с `-2`). Встроенный `substring` на Firebird 2.5 падает с ошибкой на нулевом и отрицательном начале (проверено на сервере 2.5.9),
 * поэтому на 2.5 процедура переписываться не должна, а на 3.0+ переписывается целиком, и вычисляемое начало идёт через `RFUNC_SUBSTR`.
 */
class RfuncXmlParseTest {
    // файл не входит в публичный репозиторий; без него тесты пропускаются
    private val sourceOrNull = RfuncXmlParseTest::class.java.getResourceAsStream("/rfunc/R_XMLPARSE.sql")?.readBytes()?.toString(Charsets.UTF_8)
    private val names = setOf("LONGSUBSTR", "SUBSTR")

    @Test
    fun legacyServerFlagsEveryUnsafeStart() {
        val source = sourceOrNull ?: return
        val r = UdfRewriter(RfuncRules.rules, FbVersion.V2_5).rewrite(source, names)
        assertTrue(r.problems.isEmpty(), r.problems.joinToString { it.snippet })
        assertEquals(24, r.noteHits.count { it.key in RfuncRules.LEGACY_BLOCKING }) // автозамена одна, на 2.5 блокируются все вызовы
        assertEquals(23, r.noteHits.count { it.key == "udf.note.computedStart" }) // в списке только небезопасные начала: 7 нулевых, 15 из переменных, один -2
        assertEquals(7, r.noteHits.count { it.key in RfuncRules.LEGACY_BLOCKING && Regex("(?i)substr\\([^,]+,\\s*0\\s*,").containsMatchIn(it.snippet) })
        assertFalse(UdfRetirement.riskyProblems(r).isEmpty())
    }

    @Test
    fun legacyServerLeavesTheProcedureUntouchedInThePlan() {
        val source = sourceOrNull ?: return
        val udf = UdfInfo("LONGSUBSTR", "rfunc", "LONGSUBSTR", listOf("CSTRING(16383)", "INTEGER", "INTEGER"), "CSTRING(16383)", 1, false, null)
        val row = UdfRow(UdfRetirement.decide(udf, FbVersion.V2_5), listOf(UdfUsage(Kind.PROCEDURES, 5, "R_XMLPARSE", 24, 0)), emptyList(), emptyList())
        val loaded = UdfRetirement.Loaded(Kind.PROCEDURES, source, { "" }, 0) { it }
        val plan = UdfRetirement.planMany(listOf(row), FbVersion.V2_5, DoubleCasts.ALWAYS, {}) { loaded }
        assertTrue(plan.objects.isEmpty())
        assertEquals("R_XMLPARSE", plan.blocked.single().name)
        assertEquals(23, plan.notes["udf.note.computedStart"]) // безопасных в списке нет
        assertNull(plan.notes["udf.note.substrSafe"])
        val single = RetirePlan("LONGSUBSTR", "rfunc", RetireVerdict.READY, FbVersion.V2_5, blocked = plan.blocked)
        assertTrue(single.waitsForServer)
        assertFalse(single.needsManual)
        assertTrue(UdfRetireDialog.warnings(single).any { it == t("udf.retire.dropSkipped.server") })
    }

    @Test
    fun modernServerRewritesTheWholeProcedure() {
        val source = sourceOrNull ?: return
        val r = UdfRewriter(RfuncRules.rules, FbVersion.V5_0).rewrite(source, names)
        assertTrue(r.problems.isEmpty())
        assertEquals(24, r.replacedCount)
        assertEquals(setOf("RFUNC_SUBSTR"), r.helpers)
        assertTrue(r.noteHits.none { it.key in RfuncRules.LEGACY_BLOCKING })
        assertEquals(24, Regex("(?i)rfunc_substr\\(").findAll(r.text).count())
    }
}
