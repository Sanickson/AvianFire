package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SubRoutineSplitTest {
    private val body = """
        declare
            function ai_compare(
                mid type of column markers.id,
                iid type of column IMP_MARKERS.ID
            )
            returns boolean
            as
            begin
                return not exists(select 1 from markers where id = :mid);
            end
        -- вторая
        declare procedure p2 as begin end
        begin
            execute procedure markers_doadd(:docid);
        end
    """.trimIndent()

    @Test fun splitsSubroutinesFromMain() {
        val r = SubRoutineSplit.split(body)
        assertEquals(2, r.subs.size)
        assertEquals("ai_compare", SubRoutineSplit.name(r.subs[0]))
        assertTrue(SubRoutineSplit.isFunction(r.subs[0]))
        assertEquals("p2", SubRoutineSplit.name(r.subs[1]))
        assertTrue(r.subs[1].startsWith("-- вторая"))
        assertTrue(r.main.startsWith("begin"))
    }

    @Test fun roundTripKeepsTokens() {
        val r = SubRoutineSplit.split(body)
        val again = SubRoutineSplit.join(r.subs, r.main)
        assertEquals(body.split(Regex("\\s+")), again.split(Regex("\\s+")))
    }

    @Test fun unparsableBodyStaysMain() {
        val r = SubRoutineSplit.split("begin select")
        assertTrue(r.subs.isEmpty())
        assertEquals("begin select", r.main)
    }

    @Test fun loneSubroutineParsesWithStubMain() {
        val sub = "declare function f(mid integer) returns integer as declare variable x integer; begin return :mid; end"
        val root = avianfire.debug.PsqlParser.parse(sub + "\nbegin end")
        val d = root.decls.single() as avianfire.debug.SubRoutineDecl
        assertEquals("mid", d.inputs.single().name)
        assertEquals("x", d.body.decls.filterIsInstance<avianfire.debug.VarDecl>().single().name)
    }
}
