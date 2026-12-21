package avianfire.debug

import avianfire.FbVersion
import avianfire.Kind
import avianfire.ScriptParser
import avianfire.UdfRetirement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Замена вызова процедуры и функции на живой базе (форма «Заменить вызов»): читаются зависимости, вызовы переписываются, готовый скрипт выполняется,
 * объекты после него работают с новым вызовом. Нужна пустая временная база в `AVF_SCRATCH_URL`.
 */
class CallReplacementScratchTest {
    @Test
    fun procedureAndFunctionCallsAreReplacedAndTheScriptRuns() {
        if (System.getenv("AVF_SCRATCH_URL") == null) return println("CallReplacementScratchTest skipped: no AVF_SCRATCH_URL")
        val setup = ScratchDb.connect()!!
        setup.autoCommit = true
        fun exec(sql: String) = setup.createStatement().use { it.execute(sql) }
        fun quiet(sql: String) { runCatching { exec(sql) } }
        fun one(sql: String): String? = setup.createStatement().use { st -> st.executeQuery(sql).use { rs -> if (rs.next()) rs.getString(1) else null } }
        for (n in listOf("CR_CALLER", "CR_CALLER2", "CR_P", "CR_Q")) quiet("drop procedure $n")
        for (n in listOf("CR_FCALL", "CR_F")) quiet("drop function $n")
        exec("create procedure CR_P (a integer, b integer) returns (r integer) as begin r = a + b; suspend; end")
        exec("create procedure CR_Q (x integer, y integer) returns (r integer) as begin r = x * 10 + y; suspend; end")
        exec("create procedure CR_CALLER returns (o integer) as begin for select r from CR_P(3, 4) into :o do suspend; end")
        exec("create procedure CR_CALLER2 returns (o integer) as begin execute procedure CR_P(1, 2) returning_values :o; suspend; end")
        exec("create function CR_F (a integer) returns integer as begin return a * 2; end")
        exec("create function CR_FCALL returns integer as begin return CR_F(5) + CR_F(1); end")
        assertEquals("7", one("select o from CR_CALLER"))
        assertEquals("3", one("select o from CR_CALLER2"))
        assertEquals("12", one("select CR_FCALL() from rdb\$database"))

        val db = ScratchDb.db()!!
        try {
            // процедура: CR_P(a, b) -> CR_Q(b, a): оба вида вызова (FROM и EXECUTE PROCEDURE) в двух объектах
            val plan = db.pooled(false) { m, _ -> UdfRetirement.planCallReplacement(m, Kind.PROCEDURES, "CR_P", "CR_Q(:p2, :p1)", FbVersion.V5_0) }
            assertEquals(setOf("CR_CALLER", "CR_CALLER2"), plan.objects.map { it.name }.toSet(), plan.script)
            assertEquals(2, plan.calls)
            assertTrue("CR_Q(4, 3)" in plan.script && "CR_Q(2, 1)" in plan.script, plan.script)
            for (s in ScriptParser.parse(plan.script)) { val text = s.text.trim(); if (text.isNotEmpty() && !text.startsWith("commit", true) && !text.startsWith("set term", true)) exec(text) }
            assertEquals("43", one("select o from CR_CALLER"))
            assertEquals("21", one("select o from CR_CALLER2"))

            // функция: CR_F(a) -> выражение case в несколько строк, подготовка аргумента
            val template = "case\n    when :p1 > 3 then :p1 * 100\n    else 0\nend"
            val fplan = db.pooled(false) { m, _ -> UdfRetirement.planCallReplacement(m, Kind.INTERNAL_FUNCTIONS, "CR_F", template, FbVersion.V5_0) }
            assertEquals(listOf("CR_FCALL"), fplan.objects.map { it.name }, fplan.script)
            assertEquals(2, fplan.calls)
            for (s in ScriptParser.parse(fplan.script)) { val text = s.text.trim(); if (text.isNotEmpty() && !text.startsWith("commit", true) && !text.startsWith("set term", true)) exec(text) }
            assertEquals("500", one("select CR_FCALL() from rdb\$database"))
        } finally {
            db.close()
        }
        println("CallReplacementScratchTest ok")
    }
}
