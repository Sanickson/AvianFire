package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals

class ScriptOutlineTest {
    @Test fun groupsStatementsByObject() {
        val script = """
            SET TERM ^ ;
            CREATE OR ALTER procedure p1 (a integer) as begin end^
            CREATE OR ALTER procedure P1 (a integer) as begin suspend; end^
            create or alter trigger tr1 for t1 active before insert as begin end^
            SET TERM ; ^
            alter table t1 add x integer;
            -- комментарий
            drop procedure old_one;
            insert into t1 values (1);
            create package body "Pk" as begin end
        """.trimIndent()
        val outline = ScriptOutline.build(ScriptParser.parse(script))
        assertEquals(listOf(Kind.TABLES, Kind.PROCEDURES, Kind.PACKAGES, Kind.TRIGGERS, null), outline.map { it.kind })
        val procs = outline.first { it.kind == Kind.PROCEDURES }
        assertEquals(listOf("OLD_ONE", "P1"), procs.objects.map { it.name })
        assertEquals(2, procs.objects.first { it.name == "P1" }.statements.size)
        assertEquals("Create or alter P1", procs.objects.first { it.name == "P1" }.statements[0].label)
        assertEquals("drop procedure old_one", procs.objects.first { it.name == "OLD_ONE" }.statements[0].label)
        assertEquals("Create package body Pk", outline.first { it.kind == Kind.PACKAGES }.objects[0].statements[0].label)
        assertEquals(1, outline.last().other.size)
    }
}

class ScriptOutlineOffsetTest {
    @Test fun skipsLeadingComments() {
        val script = "select 1 from rdb\$database;\n\n--127\n/* x */\nupdate t set a = 1;"
        val outline = ScriptOutline.build(ScriptParser.parse(script), script)
        val update = outline.last().other.last()
        assertEquals("update", script.substring(update.offset, update.offset + 6))
    }
}

class ScriptOutlineAttachedTest {
    @Test fun commentsAndGrantsBelongToTheirObjects() {
        val script = """
            create table t1 (id integer);
            COMMENT ON COLUMN T1.ID IS
            'Идентификатор; с точкой';
            comment on procedure p1 is 'x';
            grant select, update on t1 to user1;
            GRANT EXECUTE ON PROCEDURE p1 TO user1;
            grant role1 to user2;
            set generator gen_x to 5;
            alter table t1 add constraint pk primary key (id);
        """.trimIndent()
        val o = ScriptOutline.build(ScriptParser.parse(script), script)
        val t1 = o.first { it.kind == Kind.TABLES }.objects.single { it.name == "T1" }
        assertEquals(4, t1.statements.size) // create, comment on column, grant, alter
        assertEquals("COMMENT ON COLUMN T1.ID IS 'Идентификатор; с точкой'", t1.statements[1].label)
        assertEquals(2, o.first { it.kind == Kind.PROCEDURES }.objects.single().statements.size)
        assertEquals(1, o.first { it.kind == Kind.GENERATORS }.objects.size)
        assertEquals(1, o.last().other.size) // grant role1 to user2
    }
}
