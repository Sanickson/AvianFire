package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals

class ScriptParserTest {
    private fun texts(s: String) = ScriptParser.parse(s).map { it.text }

    @Test
    fun splitsBySemicolon() {
        assertEquals(listOf("select 1 from rdb\$database", "select 2 from rdb\$database"), texts("select 1 from rdb\$database;\nselect 2 from rdb\$database;"))
    }

    @Test
    fun lastStatementWithoutTerminator() {
        assertEquals(listOf("select 1", "select 2"), texts("select 1; select 2"))
    }

    @Test
    fun ignoresSemicolonsInStringsAndComments() {
        val src = "select 'a;b''c;' from t; -- note; here\n/* block; */ select \"x;y\" from t;"
        assertEquals(
            listOf("select 'a;b''c;' from t", "-- note; here\n/* block; */ select \"x;y\" from t"),
            texts(src),
        )
    }

    @Test
    fun setTermForProcedures() {
        val src = """
            SET TERM ^ ;
            create or alter procedure p as
            begin
              a = 1;
              b = 2;
            end^
            SET TERM ; ^
            commit;
        """.trimIndent()
        val r = texts(src)
        assertEquals(2, r.size)
        assertEquals("create or alter procedure p as\nbegin\n  a = 1;\n  b = 2;\nend", r[0])
        assertEquals("commit", r[1])
    }

    @Test
    fun setTermWithoutSpaceBeforeSemicolon() {
        assertEquals(listOf("x; y", "select 1"), texts("set term ^;\nx; y^\nset term ;^\nselect 1;"))
    }

    @Test
    fun onlyCommentsAreDropped() {
        assertEquals(emptyList(), texts("-- nothing\n/* here */ ;"))
    }

    @Test
    fun offsetsPointAtStatementStart() {
        val src = "  select 1;\n\n  select 2;"
        val r = ScriptParser.parse(src, 100)
        assertEquals(102, r[0].offset)
        assertEquals(100 + src.indexOf("select 2"), r[1].offset)
    }
}

class ExecuteBlockParserTest {
    @Test
    fun executeBlockIsOneStatement() {
        val script = """
            update t set a = 1;
            execute block
            as
            declare variable x integer;
            begin
              x = case when 1 = 1 then 1 else 2 end;
              update or insert into t (id) values (:x) matching (id);
              if (x = 1) then
              begin
                insert into t2 values (1);
              end
            end;
            select 1 from rdb${'$'}database;
        """.trimIndent()
        val parts = ScriptParser.parse(script).map { it.text }
        kotlin.test.assertEquals(3, parts.size)
        kotlin.test.assertTrue(parts[1].startsWith("execute block"))
        kotlin.test.assertTrue(parts[1].trimEnd().endsWith("end"))
        kotlin.test.assertEquals("select 1 from rdb\$database", parts[2])
    }

    @Test
    fun executeBlockWithCustomTerminatorStillWorks() {
        val script = "SET TERM ^ ;\nexecute block as begin x = 1; end^\nSET TERM ; ^\nselect 1 from rdb\$database;"
        kotlin.test.assertEquals(2, ScriptParser.parse(script).size)
    }
}

class ExecuteBlockWithoutTerminatorTest {
    @Test
    fun blockEndsAtMatchingEnd() {
        val script = "execute block as begin x = 1; end\n\nexecute block as begin\n  if (1=1) then begin y = 2; end\nend\nselect 1 from rdb\$database;"
        val parts = ScriptParser.parse(script).map { it.text }
        kotlin.test.assertEquals(3, parts.size)
        kotlin.test.assertTrue(parts[1].endsWith("end\nend"))
    }
}
