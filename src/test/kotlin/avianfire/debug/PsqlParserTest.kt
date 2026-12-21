package avianfire.debug

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PsqlParserTest {
    private fun parse(s: String) = PsqlParser.parse(s)

    @Test
    fun declarationsAndSimpleStatements() {
        val b = parse(
            """
            declare variable a integer = 5;
            declare b varchar(10) character set win1251 not null default 'x';
            declare c cursor for (select id from t where x = :a);
            begin
              a = a + 1;
              :b = 'x;y';
              suspend;
            end
            """.trimIndent(),
        )
        assertEquals(listOf("a", "b", "c"), b.decls.map { (it as? VarDecl)?.name ?: (it as CursorDecl).name })
        val a = b.decls[0] as VarDecl
        assertEquals("integer", a.type)
        assertEquals("5", a.default)
        val bb = b.decls[1] as VarDecl
        assertEquals("varchar(10) character set win1251 not null", bb.type)
        assertEquals("'x'", bb.default)
        assertEquals("select id from t where x = :a", (b.decls[2] as CursorDecl).query)
        assertEquals(3, b.body.size)
        assertEquals("a + 1", (b.body[0] as Assign).expr)
        assertEquals("b", (b.body[1] as Assign).target)
        assertEquals("'x;y'", (b.body[1] as Assign).expr)
        assertIs<Suspend>(b.body[2])
    }

    @Test
    fun ifElseWithSemicolonBeforeElse() {
        val b = parse("begin if (a > 1) then x = 1; else x = 2; end")
        val i = b.body.single() as If
        assertEquals("a > 1", i.cond)
        assertIs<Assign>(i.then)
        assertEquals("2", (i.otherwise as Assign).expr)
    }

    @Test
    fun elseIfChainAndBlocks() {
        val b = parse("begin if (a = 1) then begin x = 1; end else if (a = 2) then begin x = 2; end else x = 3; end")
        val i = b.body.single() as If
        assertIs<Block>(i.then)
        val second = i.otherwise as If
        assertIs<Block>(second.then)
        assertIs<Assign>(second.otherwise)
    }

    @Test
    fun caseExpressionDoesNotEndTheBlock() {
        val b = parse("begin x = case when a = 1 then 1 else 2 end; update t set v = case when :x > 0 then 1 end where id = :id; end")
        assertEquals(2, b.body.size)
        assertEquals("case when a = 1 then 1 else 2 end", (b.body[0] as Assign).expr)
        assertEquals("UPDATE", (b.body[1] as Sql).verb)
    }

    @Test
    fun forSelectWithIntoAndLabel() {
        val b = parse(
            """
            begin
              lbl: for select id, name from t where k = :k into :i, :n do begin
                if (i = 0) then continue lbl;
                leave lbl;
              end
            end
            """.trimIndent(),
        )
        val f = b.body.single() as ForSelect
        assertEquals("lbl", f.label)
        assertEquals(listOf("i", "n"), f.into)
        assertEquals("select id, name from t where k = :k", f.query)
        val inner = f.body as Block
        assertEquals("lbl", ((inner.body[0] as If).then as Continue).label)
        assertIs<Leave>(inner.body[1])
    }

    @Test
    fun forSelectAsCursorAndIntoBeforeFrom() {
        val f = parse("begin for select a into :x from t as cursor cr do begin end end").body.single() as ForSelect
        assertEquals("cr", f.cursor)
        assertEquals(listOf("x"), f.into)
        assertEquals("select a from t", f.query)
    }

    @Test
    fun whileLoop() {
        val w = parse("begin while (i < 10) do i = i + 1; end").body.single() as While
        assertEquals("i < 10", w.cond)
        assertIs<Assign>(w.body)
    }

    @Test
    fun selectIntoInsertReturningExecuteProcedure() {
        val b = parse(
            """
            begin
              select a, b from t where id = :id into :x, :y;
              insert into t (a) values (:x) returning id into :nid;
              execute procedure p(:x, 1) returning_values :r1, :r2;
              execute procedure q;
            end
            """.trimIndent(),
        )
        val s1 = b.body[0] as Sql
        assertEquals(listOf("x", "y"), s1.into)
        assertEquals("select a, b from t where id = :id", s1.text)
        val s2 = b.body[1] as Sql
        assertEquals("INSERT", s2.verb)
        assertEquals(listOf("nid"), s2.into)
        assertEquals("insert into t (a) values (:x) returning id", s2.text)
        val e = b.body[2] as ExecProcedure
        assertEquals("p", e.name)
        assertEquals("(:x, 1)".removeSurrounding("(", ")"), e.args)
        assertEquals(listOf("r1", "r2"), e.returning)
        assertEquals("", (b.body[3] as ExecProcedure).args)
    }

    @Test
    fun exceptionsAndHandlers() {
        val b = parse(
            """
            begin
              exception my_error 'msg';
              when any do begin exception; end
              when gdscode 335544665, sqlcode -803 do x = 1;
            end
            """.trimIndent(),
        )
        assertEquals("my_error", (b.body.single() as Raise).name)
        assertEquals(2, b.handlers.size)
        assertEquals("any", b.handlers[0].conditions)
        assertNull(((b.handlers[0].body as Block).body.single() as Raise).name)
        assertEquals("gdscode 335544665, sqlcode -803", b.handlers[1].conditions)
    }

    @Test
    fun mergeWithWhenIsNotAHandler() {
        val b = parse("begin merge into t using s on t.id = s.id when matched then update set a = 1 when not matched then insert (id) values (s.id); end")
        assertEquals("MERGE", (b.body.single() as Sql).verb)
        assertTrue(b.handlers.isEmpty())
    }

    @Test
    fun cursorsAutonomousAndDynamic() {
        val b = parse(
            """
            declare c cursor for (select 1 from rdb${'$'}database);
            begin
              open c;
              fetch c into :x;
              close c;
              in autonomous transaction do insert into log values (1);
              execute statement ('select 1 from rdb${'$'}database') into :z;
              for execute statement 'select id from t' into :i do x = i;
            end
            """.trimIndent(),
        )
        assertEquals(listOf(true, true, true), listOf(b.body[0] is OpenCursor, b.body[1] is FetchCursor, b.body[2] is CloseCursor))
        assertEquals(listOf("x"), (b.body[1] as FetchCursor).into)
        assertIs<Sql>((b.body[3] as Autonomous).body)
        assertEquals(listOf("z"), (b.body[4] as ExecStatement).into)
        assertTrue((b.body[5] as ForSelect).dynamic)
    }

    @Test
    fun lastStatementWithoutSemicolonAndNestedBlocks() {
        val b = parse("begin begin x = 1 end suspend end")
        assertEquals(2, b.body.size)
        assertEquals("1", ((b.body[0] as Block).body.single() as Assign).expr)
    }

    @Test
    fun localRoutineIsKept() {
        val b = parse("declare procedure inner (a integer) as begin a = a + 1; end begin execute procedure inner(1); end")
        assertIs<SubRoutineDecl>(b.decls.single())
        assertIs<ExecProcedure>(b.body.single())
    }

    @Test
    fun localProcedureAndFunctionAreParsed() {
        val src = """
            declare function twice(x integer not null, y varchar(10) character set win1251 = 'a') returns integer deterministic as
            begin
              return x * 2;
            end
            declare procedure gen(lim integer = 3) returns (v integer, w type of column t.name) as
              declare variable k integer = 0;
              declare procedure nested as begin k = k + 1; end
            begin
              v = lim;
              suspend;
            end
            begin
              execute procedure gen(1);
            end
        """.trimIndent()
        val b = parse(src)
        val f = b.decls[0] as SubRoutineDecl
        assertEquals(true, f.isFunction)
        assertEquals("twice", f.name)
        assertEquals(listOf("x" to "integer", "y" to "varchar(10) character set win1251"), f.inputs.map { it.name to it.type })
        assertEquals("'a'", f.inputs[1].default)
        assertEquals("integer", f.returnType)
        assertIs<Return>(f.body.body.single())
        val g = b.decls[1] as SubRoutineDecl
        assertEquals(false, g.isFunction)
        assertEquals("3", g.inputs.single().default)
        assertEquals(listOf("v" to "integer", "w" to "type of column t.name"), g.outputs.map { it.name to it.type })
        // вложенная подпрограмма лежит в объявлениях тела; номера строк от начала всего текста
        assertIs<SubRoutineDecl>(g.body.decls.last())
        assertEquals(3, (f.body.body.single() as Return).span.line)
        // на строках операторов подпрограмм, в том числе вложенной, можно ставить точки останова
        assertEquals(setOf(3, 7, 9, 10, 13), statementLines(b))
    }

    @Test
    fun commentsAndAlternativeQuotes() {
        val b = parse("begin -- one; two\n  /* x; */ x = q'{it's; ok}'; y = 'a''b'; end")
        assertEquals(2, b.body.size)
        assertEquals("q'{it's; ok}'", (b.body[0] as Assign).expr)
    }

    @Test
    fun linesAreOneBased() {
        val b = parse("begin\n  a = 1;\n\n  b = 2;\nend")
        assertEquals(listOf(2, 4), b.body.map { it.span.line })
    }

    @Test
    fun brokenTextIsReported() {
        assertFailsWith<PsqlParseException> { parse("begin x = 1;") }
        assertFailsWith<PsqlParseException> { parse("begin if a then x = 1; end") }
        assertFailsWith<PsqlParseException> { parse("x = 1") }
    }

    @Test
    fun breakIsLeaveAndFunctionCallIsStatement() {
        val b = parse("begin while (1 = 1) do begin break; end rdb${'$'}set_context('USER_TRANSACTION', 'A', :a); end")
        assertIs<Leave>(((b.body[0] as While).body as Block).body.single())
        val call = b.body[1] as Sql
        assertEquals("CALL", call.verb)
        assertEquals("rdb${'$'}set_context('USER_TRANSACTION', 'A', :a)", call.text)
    }

    @Test
    fun unknownStatementIsKept() {
        val u = parse("begin foo bar baz; end").body.single()
        assertIs<Unknown>(u)
        assertEquals("foo bar baz", u.text)
    }
}
