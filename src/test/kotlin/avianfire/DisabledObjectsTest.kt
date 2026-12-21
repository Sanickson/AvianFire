package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DisabledObjectsTest {
    private val source = "AS\ndeclare variable x integer;\nbegin\n  /* note */ x = 1; -- tail\n\n  new.status = x;\nend"

    @Test
    fun stubKeepsMarkerAndEmptyBody() {
        val stub = DisabledObjects.stubBody(source)
        assertTrue(DisabledObjects.isDisabled(stub))
        assertTrue(stub.trimEnd().endsWith("begin\nend"))
        assertFalse(stub.lines().any { it.contains("new.status") && !it.startsWith("--|") })
    }

    @Test
    fun restoreReturnsOriginalText() {
        assertEquals(source, DisabledObjects.restore(DisabledObjects.stubBody(source)))
    }

    @Test
    fun restoreHandlesWindowsLineEndings() {
        val crlf = source.replace("\n", "\r\n")
        assertEquals(source, DisabledObjects.restore(DisabledObjects.stubBody(crlf)))
    }

    @Test
    fun objectDisabledByOldVersionIsStillRecognized() {
        val old = DisabledObjects.stubBody(source).replace("AVIANFIRE-DISABLED", "FBX-DISABLED")
        assertTrue(DisabledObjects.isDisabled(old))
        assertEquals(source, DisabledObjects.restore(old))
    }

    private val ibe = " /*\$\$IBE\$\$ declare variable palletid type of r_id; \$\$IBE\$\$*/ \nbegin /*\$\$IBE\$\$ \n    select 1 from t into :palletid;\n  \$\$IBE\$\$*/ /* note */ /*\$\$IBE\$\$\n    for select 1 from t into :x\n    do\n        suspend;\n \$\$IBE\$\$*/ SUSPEND;\nend"

    @Test
    fun objectDisabledByIbExpertIsRestored() {
        assertTrue(DisabledObjects.isDisabled(ibe))
        val r = DisabledObjects.restore(ibe)!!
        assertFalse(r.contains("IBE"), r)
        assertEquals(1, Regex("suspend", RegexOption.IGNORE_CASE).findAll(r).count(), r)
        assertTrue(r.contains("declare variable palletid") && r.contains("/* note */") && r.trimEnd().endsWith("suspend;\nend"), r)
        assertTrue(r.contains("begin\n    select 1 from t"), r)
    }

    @Test
    fun ibExpertExitIsDropped() {
        val r = DisabledObjects.restore("begin /*\$\$IBE\$\$\n  x = 1;\n \$\$IBE\$\$*/ EXIT;\nend")!!
        assertEquals("begin\n  x = 1;\nend", r)
    }

    @Test
    fun ibExpertObjectCannotBeDisabledAgain() {
        val trigger = TriggerInfo("T_BI", "DOC", 1, 0, false, ibe, null)
        assertNull(DisabledObjects.disableTrigger(trigger))
    }

    @Test
    fun plainObjectIsNotDisabled() {
        assertFalse(DisabledObjects.isDisabled(source))
        assertNull(DisabledObjects.restore(source))
    }

    @Test
    fun disablingTwiceIsRefused() {
        val trigger = TriggerInfo("T_BI", "DOC", 1, 0, false, source, null)
        val script = DisabledObjects.disableTrigger(trigger)!!
        assertTrue(script.contains("CREATE OR ALTER TRIGGER"))
        assertTrue(script.contains("\nAS\n-- AVIANFIRE-DISABLED"))
        val again = TriggerInfo("T_BI", "DOC", 1, 0, false, DisabledObjects.stubBody(source), null)
        assertNull(DisabledObjects.disableTrigger(again))
    }

    @Test
    fun textRoundTripKeepsHeaderAndBody() {
        val proc = "CREATE OR ALTER PROCEDURE P (\n    A INTEGER\n)\nRETURNS (\n    B INTEGER\n)\nAS\ndeclare variable x integer;\nbegin\n  x = :a; -- tail\n  b = x;\n  suspend;\nend"
        val off = DisabledObjects.disableText(proc)!!
        assertTrue(DisabledObjects.isDisabled(off))
        assertTrue(off.startsWith("CREATE OR ALTER PROCEDURE P (\n    A INTEGER\n)\nRETURNS (\n    B INTEGER\n)\nAS\n"))
        assertTrue(off.trimEnd().endsWith("begin\n    suspend;\nend"))
        assertNull(DisabledObjects.disableText(off))
        assertEquals(proc.trim(), DisabledObjects.enableText(off)!!.trim())
        assertNull(DisabledObjects.enableText(proc))
    }

    @Test
    fun textRoundTripForTrigger() {
        val trg = "CREATE OR ALTER TRIGGER T FOR TBL\nACTIVE BEFORE INSERT POSITION 0\nAS\nbegin\n  new.x = 1;\nend"
        val off = DisabledObjects.disableText(trg)!!
        assertTrue(off.contains("--| begin"))
        assertEquals(trg, DisabledObjects.enableText(off)!!.trim())
    }

    @Test
    fun procedureWithOutputsGetsSuspendInStub() {
        val proc = "CREATE OR ALTER PROCEDURE P (A INTEGER)\nRETURNS (R INTEGER)\nAS\nbegin\n  r = a;\n  suspend;\nend"
        val off = DisabledObjects.disableText(proc)!!
        assertTrue(off.trimEnd().endsWith("begin\n    suspend;\nend"), off)
        assertEquals(proc.substringAfter("AS\n"), DisabledObjects.restore(off)!!.substringAfter("AS\n"))
        val plain = DisabledObjects.disableText("CREATE OR ALTER PROCEDURE P2 AS\nbegin\n  exit;\nend")!!
        assertFalse("suspend" in plain.lines().filter { !it.startsWith("--") }.joinToString(" "), plain)
    }

    @Test
    fun helperScriptsNeverEndWithCommentBeforeTerminator() {
        for (n in RfuncHelpers.names) {
            val ddl = Ddl.wrapTerm(RfuncHelpers.source(n))
            val last = ddl.lines().filter { it.isNotBlank() }.dropLast(1).last()
            assertFalse("--" in last, "$n: $last")
        }
    }
}
