package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SchemaCompareDiffTest {
    private fun snapshot(generators: Set<String>, exceptions: Map<String, ExceptionInfo> = emptyMap()) =
        SchemaSnapshot(emptyMap(), generators, exceptions, emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap())

    private val master = snapshot(setOf("G_NEW", "G_SAME"), mapOf("E1" to ExceptionInfo("E1", 1, "new text", null), "E2" to ExceptionInfo("E2", 2, "x", null)))
    private val other = snapshot(setOf("G_SAME", "G_OLD"), mapOf("E1" to ExceptionInfo("E1", 1, "old text", null)))

    @Test
    fun changesAreGroupedByActionAndDropsAreDestructive() {
        val items = SchemaCompare.diff(master, other)
        fun of(action: DiffAction) = items.filter { it.group == action }.map { it.kind to it.name }
        assertEquals(listOf(Kind.GENERATORS to "G_NEW", Kind.EXCEPTIONS to "E2"), of(DiffAction.CREATE))
        assertEquals(listOf(Kind.EXCEPTIONS to "E1"), of(DiffAction.ALTER))
        // лишние генераторы сравнение не удаляет, поэтому DROP только у видов, где это поддержано
        assertTrue(items.none { it.kind == Kind.GENERATORS && it.destructive })
    }

    @Test
    fun finalScriptUsesOnlyChosenItemsInDependencyOrder() {
        val items = SchemaCompare.diff(master, other)
        val chosen = items.filter { it.name != "E2" }
        val script = SchemaCompare.assemble(chosen, "DEV", "PROD", commentDestructive = false)
        assertTrue(script.indexOf("CREATE GENERATOR G_NEW") in 0 until script.indexOf("ALTER EXCEPTION E1"), script)
        assertTrue("E2" !in script)
        assertTrue("Reference: DEV. This script updates: PROD." in script)
    }

    @Test
    fun optionsLimitWhatIsCompared() {
        val onlyExceptions = SchemaCompare.diff(master, other, CompareOptions(kinds = setOf(Kind.EXCEPTIONS)))
        assertTrue(onlyExceptions.all { it.kind == Kind.EXCEPTIONS })
        assertEquals(2, onlyExceptions.size)
        assertTrue(SchemaCompare.assemble(emptyList(), "A", "B", false).contains("No differences found"))
    }

    @Test
    fun definitionOfTargetObject() {
        assertTrue(SchemaCompare.definition(other, Kind.EXCEPTIONS, "E1").contains("old text"))
        assertEquals("", SchemaCompare.definition(other, Kind.EXCEPTIONS, "NOPE"))
    }

    private fun grant(obj: String, who: String, priv: String, type: Int = 8, option: Int = 0, field: String? = null, objectType: Int = 0, grantor: String = "SYSDBA") =
        Metadata.GrantFull(objectType, obj, who, type, priv, field, option, grantor)

    private fun full(
        tables: Set<String> = emptySet(), roles: Set<String> = emptySet(), descriptions: Map<String, String> = emptyMap(),
        grants: List<Metadata.GrantFull> = emptyList(), udfs: Map<String, UdfInfo> = emptyMap(),
    ) = SchemaSnapshot(
        emptyMap(), emptySet(), emptyMap(), tables.associateWith { TableDef(emptyList(), emptyList(), emptyList(), 0) }, emptyMap(), emptyMap(), emptyMap(), emptyMap(),
        udfs, emptyMap(), roles.associateWith { RoleInfo(it, "SYSDBA", null, false) }, descriptions, grants,
    )

    @Test
    fun grantsAndRevokesAreGroupedAndExtrasAreDestructive() {
        val m = full(
            tables = setOf("T"), roles = setOf("R"),
            grants = listOf(grant("T", "ANN", "S"), grant("T", "ANN", "I"), grant("T", "R", "U", type = 13, field = "A"), grant("R", "ANN", "M", option = 2), grant("T", "BOB", "S", option = 1)),
        )
        val o = full(
            tables = setOf("T"), roles = setOf("R"),
            grants = listOf(grant("T", "ANN", "S"), grant("T", "OLD", "S", grantor = "BOSS"), grant("T", "BOB", "S")),
        )
        val items = SchemaCompare.diff(m, o)
        val grants = items.filter { it.phase == 105 }.map { it.sql.trim() }
        assertTrue("GRANT INSERT ON T TO USER ANN;" in grants, grants.toString())
        assertTrue("GRANT UPDATE (A) ON T TO ROLE R;" in grants, grants.toString())
        assertTrue("GRANT R TO USER ANN WITH ADMIN OPTION;" in grants, grants.toString())
        assertTrue("GRANT SELECT ON T TO USER BOB WITH GRANT OPTION;" in grants, grants.toString())
        val revokes = items.filter { it.phase == 107 }
        assertTrue(revokes.all { it.destructive }, "revokes must be in the drop group")
        assertEquals(listOf("REVOKE SELECT ON T FROM USER OLD GRANTED BY BOSS;"), revokes.map { it.sql.trim() })
        // права получателей выбираются по областям
        assertTrue(SchemaCompare.diff(m, o, CompareOptions(privileges = setOf(PrivScope.ROLES))).none { it.kind == Kind.USERS })
    }

    @Test
    fun grantsOnObjectsMissingInReferenceAreNotRevoked() {
        val m = full(tables = setOf("T"))
        val o = full(tables = setOf("T", "GONE"), grants = listOf(grant("GONE", "ANN", "S"), grant("T", "ANN", "S", type = 5)))
        // на удаляемую таблицу и у несуществующей в эталоне процедуры права не снимаются отдельно: они исчезнут вместе с объектами
        assertTrue(SchemaCompare.diff(m, o).none { it.phase == 107 })
    }

    @Test
    fun descriptionsRolesAndUdfs() {
        val udf = UdfInfo("U1", "lib", "ep", listOf("INTEGER"), "INTEGER", 0, false, null)
        val m = full(tables = setOf("T"), roles = setOf("R"), descriptions = mapOf("TABLE T" to "new", "COLUMN T.A" to "col", "ROLE R" to "role"), udfs = mapOf("U1" to udf))
        val o = full(tables = setOf("T"), descriptions = mapOf("TABLE T" to "old", "COLUMN T.B" to "gone"))
        val items = SchemaCompare.diff(m, o)
        assertEquals(listOf("CREATE ROLE R;"), items.filter { it.kind == Kind.ROLES && it.phase == 12 }.map { it.sql.trim() })
        assertEquals(DiffAction.CREATE, items.first { it.kind == Kind.FUNCTIONS }.action)
        val comments = items.filter { it.phase == 106 }.map { it.sql.trim() }
        assertTrue("COMMENT ON TABLE T IS 'new';" in comments, comments.toString())
        // описания несуществующих в эталоне полей не трогаем, у созданной роли описание идёт в её создание
        assertTrue(comments.none { "T.B" in it || "COLUMN T.A" in it })
        assertEquals(DiffAction.CREATE, items.first { it.sql.contains("ON ROLE R") }.action)
    }

    private fun routine(name: String, inputs: List<String>, body: String) = RoutineInfo(
        RoutineKind.PROCEDURE, name, inputs.map { ParamInfo(it, "INTEGER", false, null, null) }, emptyList(), null, body, null, false,
    )

    @Test
    fun droppedRoutinesAreStubbedAndDroppedBeforeAnythingIsCreated() {
        fun withProcs(vararg r: RoutineInfo) = SchemaSnapshot(emptyMap(), emptySet(), emptyMap(), emptyMap(), emptyMap(), r.associateBy { it.name }, emptyMap(), emptyMap())
        val m = withProcs(routine("NEW_P", emptyList(), "AS begin end"))
        val o = withProcs(routine("OLD_A", emptyList(), "AS begin execute procedure OLD_B; end"), routine("OLD_B", emptyList(), "AS begin end"))
        val items = SchemaCompare.diff(m, o).sortedWith(compareBy({ it.phase }, { it.seq }))
        assertEquals(listOf("OLD_A" to 1, "OLD_B" to 1, "OLD_A" to 3, "OLD_B" to 3, "NEW_P" to 64, "NEW_P" to 80), items.map { it.name to it.phase })
        assertTrue(items.filter { it.phase < 10 }.all { it.destructive })
    }

    @Test
    fun stubReplacesTypeOfColumnByRealType() {
        fun withProcs(vararg r: RoutineInfo) = SchemaSnapshot(emptyMap(), emptySet(), emptyMap(), emptyMap(), emptyMap(), r.associateBy { it.name }, emptyMap(), emptyMap())
        val p = RoutineInfo(
            RoutineKind.PROCEDURE, "P", listOf(ParamInfo("X", "TYPE OF COLUMN T.F", false, null, null, realType = "VARCHAR(10)")),
            emptyList(), null, "AS begin end", null, false,
        )
        val stub = SchemaCompare.diff(withProcs(p), withProcs()).first { it.phase == 64 }.sql
        assertTrue("VARCHAR(10)" in stub && "TYPE OF" !in stub, stub)
    }

    @Test
    fun changedProcedureStubsHoldNoColumnOrDomain() {
        fun withProcs(vararg r: RoutineInfo) = SchemaSnapshot(emptyMap(), emptySet(), emptyMap(), emptyMap(), emptyMap(), r.associateBy { it.name }, emptyMap(), emptyMap())
        fun proc(param: String, type: String, real: String) = RoutineInfo(
            RoutineKind.PROCEDURE, "P", listOf(ParamInfo(param, type, false, null, null, realType = real)), emptyList(), null, "AS begin end", null, false,
        )
        val items = SchemaCompare.diff(withProcs(proc("NEWF", "TYPE OF COLUMN T.NEWF", "DOUBLE PRECISION")), withProcs(proc("OLDF", "TYPE OF COLUMN T.OLDF", "INTEGER")))
        val stubs = items.filter { it.phase == 2 || it.phase == 65 }
        assertEquals(listOf(2, 65), stubs.sortedBy { it.phase }.map { it.phase })
        assertTrue(stubs.none { "TYPE OF" in it.sql }, stubs.joinToString { it.sql })
        assertTrue("INTEGER" in stubs.first { it.phase == 2 }.sql && "DOUBLE PRECISION" in stubs.first { it.phase == 65 }.sql)
    }

    @Test
    fun newNotNullColumnWithoutDefaultIsAddedThenCheckedThenNotNull() {
        fun col(name: String, notNull: Boolean, default: String?) =
            ColumnInfo(name, 0, "INTEGER", null, notNull, notNull, default, null, null, null, null, null, baseType = "INTEGER")
        fun tables(vararg c: ColumnInfo) = SchemaSnapshot(
            emptyMap(), emptySet(), emptyMap(), mapOf("T" to TableDef(c.toList(), emptyList(), emptyList(), 0)), emptyMap(), emptyMap(), emptyMap(), emptyMap(),
        )
        val items = SchemaCompare.diff(tables(col("A", false, null), col("B", true, null), col("C", true, "DEFAULT 0")), tables(col("A", false, null)))
        val sql = items.filter { it.phase == 60 }.joinToString("\n") { it.sql }
        val order = listOf("ADD B INTEGER;", "COMMIT;", "EXECUTE BLOCK", "WHERE B IS NULL", "ALTER COLUMN B SET NOT NULL").map { sql.indexOf(it) }
        assertTrue(order.all { it >= 0 } && order == order.sorted(), sql)
        assertTrue("ADD C INTEGER DEFAULT 0 NOT NULL;" in sql, sql)
        assertEquals(1, Regex("EXECUTE BLOCK").findAll(sql).count(), sql)
    }

    @Test
    fun foreignKeysToDroppedTablesAreDroppedFirst() {
        fun col(name: String) = ColumnInfo(name, 0, "INTEGER", null, false, false, null, null, null, null, null, null, baseType = "INTEGER")
        fun fk(name: String, ref: String) = ConstraintInfo(name, ConstraintType.FOREIGN, listOf("X"), null, ref, listOf("ID"), null, null, null)
        fun snap(tables: Map<String, TableDef>) = SchemaSnapshot(emptyMap(), emptySet(), emptyMap(), tables, emptyMap(), emptyMap(), emptyMap(), emptyMap())
        val keep = TableDef(listOf(col("ID"), col("X")), emptyList(), emptyList(), 0)
        val other = snap(mapOf(
            "KEEP" to TableDef(keep.columns, listOf(fk("INTEG_5", "OLD_A")), emptyList(), 0),
            "OLD_A" to TableDef(keep.columns, listOf(fk("FK_A_B", "OLD_B")), emptyList(), 0),
            "OLD_B" to TableDef(keep.columns, listOf(fk("FK_B_A", "OLD_A")), emptyList(), 0),
        ))
        val items = SchemaCompare.diff(snap(mapOf("KEEP" to keep)), other).sortedWith(compareBy({ it.phase }, { it.seq }))
        val sql = items.filter { it.phase == 6 }.map { it.name to it.sql.trim() }.toSet()
        assertEquals(setOf(
            "KEEP" to "ALTER TABLE KEEP DROP CONSTRAINT INTEG_5;", "OLD_A" to "ALTER TABLE OLD_A DROP CONSTRAINT FK_A_B;", "OLD_B" to "ALTER TABLE OLD_B DROP CONSTRAINT FK_B_A;",
        ), sql)
        assertTrue(items.filter { it.phase == 6 }.size == 3 && items.indexOfLast { it.phase == 6 } < items.indexOfFirst { it.phase == 9 })
    }

    @Test
    fun triggersAreEmptiedBeforeRoutinesTheyCallAreDropped() {
        fun snap(procs: Map<String, RoutineInfo>, triggers: Map<String, TriggerInfo>) =
            SchemaSnapshot(emptyMap(), emptySet(), emptyMap(), emptyMap(), emptyMap(), procs, emptyMap(), triggers)
        fun trig(name: String, body: String) = TriggerInfo(name, "T", 1, 0, false, body, null)
        val oldProc = routine("OLD_P", emptyList(), "AS begin end")
        val other = snap(mapOf("OLD_P" to oldProc), mapOf("TR_GONE" to trig("TR_GONE", "AS begin execute procedure OLD_P; end"), "TR_CHG" to trig("TR_CHG", "AS begin execute procedure OLD_P; end")))
        val master = snap(emptyMap(), mapOf("TR_CHG" to trig("TR_CHG", "AS begin end")))
        val items = SchemaCompare.diff(master, other).sortedWith(compareBy({ it.phase }, { it.seq }))
        val order = items.map { Triple(it.name, it.phase, it.kind) }
        assertEquals(
            listOf(Triple("OLD_P", 1, Kind.PROCEDURES), Triple("TR_GONE", 1, Kind.TRIGGERS), Triple("TR_CHG", 2, Kind.TRIGGERS), Triple("OLD_P", 3, Kind.PROCEDURES),
                Triple("TR_GONE", 5, Kind.TRIGGERS), Triple("TR_CHG", 100, Kind.TRIGGERS)), order,
        )
        assertTrue(items.filter { it.phase < 3 }.all { "begin\nend" in it.sql }, items.joinToString { it.sql })
    }

    @Test
    fun changedSignatureStubsComeBeforeRealBodies() {
        fun withProcs(vararg r: RoutineInfo) = SchemaSnapshot(emptyMap(), emptySet(), emptyMap(), emptyMap(), emptyMap(), r.associateBy { it.name }, emptyMap(), emptyMap())
        val m = withProcs(routine("P", listOf("X"), "AS begin end"), routine("Q", emptyList(), "AS begin execute procedure P(1); end"))
        val o = withProcs(routine("P", emptyList(), "AS begin end"), routine("Q", emptyList(), "AS begin execute procedure P; end"))
        val phases = SchemaCompare.diff(m, o).filter { it.kind == Kind.PROCEDURES }.map { it.name to it.phase }
        // обе заменяются заглушками прежней сигнатуры, у P заглушка с новой, потом настоящие тела
        assertEquals(listOf("P" to 2, "Q" to 2, "P" to 65, "P" to 80, "Q" to 80), phases.sortedBy { it.second })
        // тело поменялось, сигнатуры те же: заглушек не нужно
        val sameSignature = SchemaCompare.diff(m, withProcs(routine("P", listOf("X"), "AS begin /* old */ end"), routine("Q", emptyList(), "AS begin execute procedure P(1); end")))
        assertEquals(listOf(80), sameSignature.filter { it.kind == Kind.PROCEDURES }.map { it.phase })
    }

    @Test
    fun checkTextIgnoresWhitespaceAndCaseOutsideLiterals() {
        val a = "CHECK(Frailty is NULL or (Frailty<100 and cast(frailty as integer) = frailty))"
        val b = "CHECK (frailty IS NULL\n  OR ( FRAILTY < 100 AND CAST(FRAILTY AS INTEGER)=FRAILTY ) )"
        assertEquals(SchemaCompare.normSql(a), SchemaCompare.normSql(b))
        assertTrue(SchemaCompare.normSql("CHECK (x in ('IN', 'OUT'))") != SchemaCompare.normSql("CHECK (x in ('in', 'OUT'))"))
    }
}
