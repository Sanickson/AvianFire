package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals

class SqlFormatterTest {
    private fun f(s: String) = SqlFormatter.format(s.trimIndent() + "\n")

    @Test fun procedureBodyInTsdStyle() {
        val src = """
            DECLARE VARIABLE a integer;
            BEGIN
              IF (:a IS NULL) THEN BEGIN
                SELECT p.id FROM pallet p WHERE p.palletid = :palletid and p.x = 1 INTO :a;
              END ELSE
                a = 5;
              FOR SELECT o.id, o.name FROM object o
                  LEFT JOIN t2 ON t2.id = o.id
                  WHERE o.x = 1
                    AND o.y = 2
                  ORDER BY o.name
                  INTO :x, :y
              DO SUSPEND;
            END
        """
        assertEquals(
            """
            declare variable a integer;
            begin
                if (:a is NULL) then
                begin
                    select p.id
                      from pallet p
                     where p.palletid = :palletid and p.x = 1
                      into :a;
                end
                else
                    a = 5;
                for
                    select o.id, o.name
                      from object o
                           left join t2 on t2.id = o.id
                     where o.x = 1
                       and o.y = 2
                     order by o.name
                      into :x, :y
                do
                    suspend;
            end
            """.trimIndent() + "\n",
            f(src),
        )
    }

    @Test fun idempotent() {
        val once = f("begin if (a) then x = 1; else if (b) then begin y = 2; end else z = 3; suspend; end")
        assertEquals(once, SqlFormatter.format(once))
    }

    @Test fun commentsAndStringsSurvive() {
        val out = f("begin\n-- первый\n  x = 'a   b';  -- хвост\n  /* блок */ y = 2;\nend")
        assertEquals("begin\n    -- первый\n    x = 'a   b'; -- хвост\n    /* блок */ y = 2;\nend\n", out)
    }

    @Test fun scriptWithTerminators() {
        val src = "set term ^ ;\ncreate or alter procedure p (a integer) returns (b integer) as\nbegin\nb = a;\nsuspend;\nend^\nset term ; ^\nselect * from t where a = 1;\n"
        val out = SqlFormatter.format(src)
        assertEquals(
            "set term ^ ;\ncreate or alter procedure p (a integer) returns (b integer) as\nbegin\n    b = a;\n    suspend;\nend^\nset term ; ^\nselect *\n  from t\n where a = 1;\n",
            out,
        )
    }

    @Test fun caseOptions() {
        val src = "SELECT coalesce(a.x, 0), cast(y as Integer) FROM Pallet a WHERE a.z IS NOT null AND \"MixedName\" = 'select'\n"
        fun with(o: FormatOptions) = SqlFormatter.format(src, o)
        assertEquals(
            "Select coalesce(a.x, 0), cast(y As Integer)\n  From Pallet a\n Where a.z Is NOT NULL And \"MixedName\" = 'select'\n",
            with(FormatOptions(keywords = TextCase.CAPITALIZE, dataTypes = TextCase.KEEP)),
        )
        val out = with(FormatOptions(functions = TextCase.UPPER, dataTypes = TextCase.UPPER, objects = TextCase.UPPER, objectNames = setOf("pallet"), constants = TextCase.LOWER))
        assertEquals("select COALESCE(a.x, 0), CAST(y as INTEGER)\n  from PALLET a\n where a.z is not null and \"MixedName\" = 'select'\n", out)
    }

    @Test fun objectEditorTextWithHeaderAndTerm() {
        val src = "SET TERM ^ ;\nCREATE OR ALTER TRIGGER \"T_BI\" FOR \"T\"\nACTIVE BEFORE INSERT POSITION 0\nAS\nDECLARE VARIABLE X INTEGER;\nBEGIN\n  IF (NEW.ID IS NULL) THEN NEW.ID = GEN_ID(G, 1);\nEND^\nSET TERM ; ^\n"
        assertEquals(
            "set term ^ ;\ncreate or alter trigger \"T_BI\" for \"T\"\nactive before insert position 0\nas\ndeclare variable X integer;\nbegin\n    if (new.ID is NULL) then\n        new.ID = GEN_ID(G, 1);\nend^\nset term ; ^\n",
            SqlFormatter.format(src),
        )
    }
}
