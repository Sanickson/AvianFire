package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class UdfRetireBatchTest {
    private fun udf(name: String, module: String = "rfunc", inputs: List<String> = listOf("INTEGER")) =
        UdfInfo(name, module, name, inputs, "INTEGER", 1, false, null)

    private fun src(code: Int, name: String, text: String) = Metadata.SourceRow(code, name, text)

    private fun scan(text: String, vararg names: String) = UdfRewriter(emptyMap(), FbVersion.V5_0).scan(text, names.toSet())

    // ---------- UdfRewriter.scan

    @Test
    fun scanCountsCallsAndNestedCallsOutsideStringsAndComments() {
        val r = scan(
            """
            -- ABS(1) in comment
            /* ABS(2) too */
            x = ABS(ABS(a)) + BITNOT(1);
            y = 'ABS(3)';
            z = :ABS(4);
            """.trimIndent(),
            "ABS", "BITNOT",
        )
        assertEquals(mapOf("ABS" to 2, "BITNOT" to 1), r.calls)
        assertEquals(mapOf("ABS" to 1), r.inStrings)
    }

    @Test
    fun scanSkipsQualifiedNamesAndProcedureContexts() {
        val r = scan("select * from ABS(1); execute procedure ABS(2); select t.ABS(3) from t; q = abs (7);", "ABS")
        assertEquals(mapOf("ABS" to 1), r.calls) // только «abs (7)»: пробел перед скобкой допустим
    }

    @Test
    fun callAfterFromInsideBuiltinFunctionIsACall() {
        // `FROM` внутри скобок TRIM, SUBSTRING, EXTRACT это не запрос: вызов UDF после него считается вызовом
        val text = "a = trim(TRAILING ' ' from NumInWords(x, 1)); b = substring(NumInWords(y, 2) from 1 for 3); c = extract(year from DateFn(d));"
        assertEquals(mapOf("NUMINWORDS" to 2, "DATEFN" to 1), scan(text, "NUMINWORDS", "DATEFN").calls)
        // а после `FROM` запроса имя по-прежнему процедура
        assertTrue(scan("for select a from NumInWords(1) into :b do suspend;", "NUMINWORDS").isEmpty)
        assertTrue(scan("select (select 1 from NumInWords(1)) from rdb\$database;", "NUMINWORDS").isEmpty)
        // и переписывание видит тот же вызов
        val r = UdfRewriter(RfuncRules.rules, FbVersion.V5_0).rewrite("x = trim(TRAILING ' ' from BITNOT(a));", setOf("BITNOT"))
        assertEquals("x = trim(TRAILING ' ' from RFUNC_BITNOT(a));", r.text)
    }

    @Test
    fun scanIgnoresBuiltinTrimForm() {
        val r = scan("a = TRIM(BOTH ' ' FROM x); b = TRIM(y);", "TRIM")
        assertEquals(mapOf("TRIM" to 1), r.calls)
    }

    @Test
    fun scanFindsNothingForOtherNames() {
        assertTrue(scan("x = ABS(1);", "BITNOT").isEmpty)
        assertTrue(scan("x = ABS(1);").isEmpty)
    }

    @Test
    fun scanAgreesWithRewriteOnWhatItWouldReplace() {
        val text = "x = BITNOT(1); y = 'BITNOT(2)'; /* BITNOT(3) */ z = BITNOT(BITNOT(4));"
        val scanned = scan(text, "BITNOT")
        val rewritten = UdfRewriter(RfuncRules.rules, FbVersion.V5_0).rewrite(text, setOf("BITNOT"))
        assertEquals(rewritten.replaced["BITNOT"], scanned.calls["BITNOT"])
    }

    // ---------- UdfAnalyzer.assemble

    @Test
    fun unusedFunctionIsDroppable() {
        val a = UdfAnalyzer.assemble(listOf(udf("BITNOT")), listOf(src(5, "P", "begin end")), emptyMap(), FbVersion.V5_0)
        val row = a.rows.single()
        assertEquals(UdfStatus.UNUSED, row.status)
        assertTrue(row.selectable)
        assertFalse(row.blocksDrop)
    }

    @Test
    fun usedFunctionWithRuleIsAuto() {
        val a = UdfAnalyzer.assemble(
            listOf(udf("BITNOT")),
            listOf(src(5, "P1", "begin x = BITNOT(1); end"), src(2, "T1", "begin y = BITNOT(2) + BITNOT(3); end"), src(5, "P2", "begin end")),
            emptyMap(), FbVersion.V5_0,
        )
        val row = a.rows.single()
        assertEquals(UdfStatus.AUTO, row.status)
        assertEquals(listOf("T1", "P1"), row.usages.map { it.name }) // триггеры (2) раньше процедур (5)
        assertEquals(3, row.calls)
        assertEquals(2, row.objectCount)
        assertEquals(3, a.objectsScanned)
    }

    @Test
    fun functionWithoutRuleNeedsReplacementUntilTemplateIsGiven() {
        val f = udf("FOREIGN_FN", module = "other.dll", inputs = listOf("INTEGER", "INTEGER"))
        val sources = listOf(src(5, "P", "begin x = FOREIGN_FN(1, 2); end"))
        val bare = UdfAnalyzer.assemble(listOf(f), sources, emptyMap(), FbVersion.V5_0).rows.single()
        assertEquals(UdfStatus.NEEDS_REPLACEMENT, bare.status)
        assertFalse(bare.selectable)

        val custom = UdfAnalyzer.assemble(listOf(f), sources, emptyMap(), FbVersion.V5_0, mapOf("FOREIGN_FN" to "greatest(:p1, :p2)")).rows.single()
        assertEquals(UdfStatus.CUSTOM, custom.status)
        assertTrue(custom.selectable)
        assertEquals("greatest(:p1, :p2)", custom.decision.custom)
    }

    @Test
    fun invalidStoredTemplateIsReportedAndNotApplied() {
        val f = udf("FOREIGN_FN", module = "other.dll")
        val row = UdfAnalyzer.assemble(listOf(f), listOf(src(5, "P", "x = FOREIGN_FN(1);")), emptyMap(), FbVersion.V5_0, mapOf("FOREIGN_FN" to "f(:p3)")).rows.single()
        assertNotNull(row.templateError)
        assertEquals(UdfStatus.NEEDS_REPLACEMENT, row.status)
    }

    @Test
    fun templateEqualToOursIsNotCustom() {
        val ours = RfuncRules.example("BITNOT", FbVersion.V5_0)!!.second
        val row = UdfAnalyzer.assemble(listOf(udf("BITNOT")), listOf(src(5, "P", "x = BITNOT(1);")), emptyMap(), FbVersion.V5_0, mapOf("BITNOT" to ours)).rows.single()
        assertEquals(UdfStatus.AUTO, row.status)
    }

    @Test
    fun callsInsideStringsAndOtherObjectsBlockDrop() {
        val deps = mapOf("BITNOT" to listOf(DependencyInfo("V_X", 1, null), DependencyInfo("P", 5, null)))
        val sources = listOf(src(5, "P", "begin x = BITNOT(1); end"), src(5, "DYN", "begin execute statement 'select BITNOT(1) from rdb\$database'; end"))
        val row = UdfAnalyzer.assemble(listOf(udf("BITNOT")), sources, deps, FbVersion.V5_0).rows.single()
        assertEquals(listOf("P", "DYN").sorted(), row.usages.map { it.name }.sorted())
        assertEquals(1, row.callsInStrings)
        assertEquals(listOf("V_X"), row.others.map { it.name })
        assertTrue(row.blocksDrop)
        assertEquals(UdfStatus.AUTO, row.status)
    }

    @Test
    fun functionWithCallsInStringsCannotBeCheckedUntilConfirmed() {
        val sources = listOf(src(5, "P", "begin x = BITNOT(1); end"), src(5, "DYN", "begin execute statement 'select BITNOT(1) from rdb\$database'; end"))
        val row = UdfAnalyzer.assemble(listOf(udf("BITNOT")), sources, emptyMap(), FbVersion.V5_0).rows.single()
        assertEquals(listOf("DYN"), row.esUsages.map { it.name })
        assertTrue(row.replacementReady)
        assertFalse(row.selectable)
        row.esConfirmed = true
        assertTrue(row.selectable)
    }

    @Test
    fun confirmedCallsInStringsStayAsIsAndFunctionIsDropped() {
        val sources = listOf(src(5, "P", "begin x = BITNOT(1); end"), src(5, "DYN", "begin execute statement 'select BITNOT(1) from rdb\$database'; end"))
        val r = rows(listOf(udf("BITNOT")), sources)
        r.single().esConfirmed = true
        val byName = sources.associateBy { it.name }
        // объект с одними подтверждёнными вызовами в строках читается, но не меняется (поэтому без общей проверки числа чтений из plan())
        val plan = UdfRetirement.planMany(r, FbVersion.V5_0, DoubleCasts.NEAR_DIVISION, {}) { dep ->
            byName[dep.name]?.let { src -> UdfRetirement.Loaded(Kind.PROCEDURES, src.text, { "-- disable ${src.name}\n" }, 0) { text -> "-- restore ${src.name}\n$text\n" } }
        }
        assertEquals(listOf("P"), plan.objects.map { it.name })
        assertTrue(plan.blocked.isEmpty())
        assertEquals(listOf("BITNOT"), plan.dropped)
        assertTrue(Regex("^DROP EXTERNAL FUNCTION BITNOT;", RegexOption.MULTILINE).containsMatchIn(plan.script))
    }

    @Test
    fun needsDroppedFirstListsTheShadowedUdfsOfALateHelper() {
        val dbl = listOf("DOUBLE PRECISION", "INTEGER")
        val sources = listOf(src(5, "P", "begin x = ROUND(a, 2); y = SOFTROUND(b, 1); z = BITNOT(1); end"))
        val a = UdfAnalyzer.assemble(listOf(udf("ROUND", inputs = dbl), udf("SOFTROUND", inputs = dbl), udf("BITNOT")), sources, emptyMap(), FbVersion.V5_0)
        val byName = a.rows.associateBy { it.name }
        assertEquals(setOf("ROUND", "POWER"), byName.getValue("SOFTROUND").needsDroppedFirst)
        assertTrue(byName.getValue("ROUND").needsDroppedFirst.isEmpty())
        assertTrue(byName.getValue("BITNOT").needsDroppedFirst.isEmpty())
        // порядок в таблице: по состоянию (жёлтые пересекающиеся раньше серых), внутри по имени
        assertEquals(listOf("ROUND", "BITNOT", "SOFTROUND"), a.sortedRows().map { it.name })
    }

    @Test
    fun lightFollowsTheStateOfTheFunction() {
        val dbl = listOf("DOUBLE PRECISION", "INTEGER")
        val sources = listOf(
            src(5, "P", "begin x = ROUND(a, 2); z = BITNOT(1); q = ABS(1); end"),
            src(5, "DYN", "begin sql = 'select ROUND(1, 1) from rdb\$database'; execute statement :sql; end"),
        )
        val abs = UdfInfo("ABS", "other", "abs", listOf("DOUBLE PRECISION"), "DOUBLE PRECISION", 0, false, null)
        val rows = UdfAnalyzer.assemble(listOf(udf("ROUND", inputs = dbl), udf("BITNOT"), udf("STRLEN"), abs), sources, emptyMap(), FbVersion.V5_0).rows.associateBy { it.name }
        assertEquals(UdfLight.UNUSED, rows.getValue("STRLEN").light)
        assertEquals(UdfLight.NO_REPLACEMENT, rows.getValue("ABS").light)
        assertEquals(UdfLight.CHECK, rows.getValue("ROUND").light)
        assertEquals(UdfLight.REST, rows.getValue("BITNOT").light)
        // подтвердили: имя совпадает со встроенной функцией, поэтому жёлтая
        rows.getValue("ROUND").esConfirmed = true
        assertEquals(UdfLight.SHADOW, rows.getValue("ROUND").light)
        // своя замена функции без правила: красная становится жёлтой (ABS это и встроенное имя)
        val custom = UdfAnalyzer.assemble(listOf(abs), sources, emptyMap(), FbVersion.V5_0, mapOf("ABS" to "abs(:p1)")).rows.single()
        assertEquals(UdfLight.SHADOW, custom.light)
    }

    @Test
    fun functionOnlyInStringsIsCheckedThenJustDropped() {
        val sources = listOf(
            src(5, "DYN", "begin sql = 'select MYFN(1) from rdb\$database'; execute statement :sql; end"),
            src(5, "OTHER", "begin x = 1; end"),
        )
        // не из rfunc, без правила замены, прямых вызовов нет
        val myfn = UdfInfo("MYFN", "other", "myfn", listOf("INTEGER"), "INTEGER", 0, false, null)
        val row = UdfAnalyzer.assemble(listOf(myfn), sources, emptyMap(), FbVersion.V5_0).rows.single()
        assertTrue(row.onlyInStrings)
        assertEquals(UdfLight.CHECK, row.light)
        assertFalse(row.selectable)
        row.esConfirmed = true
        assertEquals(UdfLight.UNUSED, row.light)
        assertTrue(row.selectable)
        val plan = UdfRetirement.planMany(listOf(row), FbVersion.V5_0, DoubleCasts.NEVER, {}) { error("объекты не читаются") }
        assertEquals(listOf("MYFN"), plan.dropped)
        assertTrue(plan.objects.isEmpty())
        assertTrue(Regex("^DROP EXTERNAL FUNCTION MYFN;", RegexOption.MULTILINE).containsMatchIn(plan.script))
    }

    @Test
    fun otherObjectsAreAlteredInPlaceBeforeTheDropAndIndexPlansAreGuarded() {
        val deps = mapOf("BITNOT" to listOf(
            DependencyInfo("CK", 4, "T"), DependencyInfo("IX", 6, null), DependencyInfo("PKG", 18, null),
        ))
        val sources = listOf(
            src(5, "P", "begin x = BITNOT(1); end"),
            // не вызывает UDF, но называет индекс в PLAN: отключается на время пересоздания индекса
            src(5, "PLANNED", "begin for select a from t plan (t index (IX)) into :a do suspend; end"),
            src(5, "PLAIN", "begin x = 1; end"),
        )
        val row = UdfAnalyzer.assemble(listOf(udf("BITNOT")), sources, deps, FbVersion.V5_0).rows.single()
        val others = mapOf(
            4 to UdfRetirement.OtherLoaded(Kind.TABLES, "CHECK(BITNOT(a) > 0)") { text -> "ALTER TABLE T DROP CONSTRAINT CK;\nALTER TABLE T ADD CONSTRAINT CK $text;\n" },
            6 to UdfRetirement.OtherLoaded(Kind.INDEXES, "(BITNOT(a))") { text -> "DROP INDEX IX;\nCREATE INDEX IX ON T COMPUTED BY $text;\n" },
        )
        val plan = UdfRetirement.planMany(
            listOf(row), FbVersion.V5_0, DoubleCasts.NEVER, {}, { dep -> others[dep.typeCode] }, { sources },
        ) { dep -> sources.firstOrNull { it.name == dep.name }?.let { s -> UdfRetirement.Loaded(Kind.PROCEDURES, s.text, { "-- disable ${s.name}\n" }, 0) { t -> "-- restore ${s.name}\n$t\n" } } }
        assertEquals(2, plan.alters.size)
        assertTrue(plan.script.contains("ADD CONSTRAINT CK CHECK(RFUNC_BITNOT(a) > 0)") || plan.script.contains("ADD CONSTRAINT CK CHECK(RFUNC_BITNOT(a)"), plan.script)
        assertTrue(plan.script.contains("CREATE INDEX IX ON T COMPUTED BY (RFUNC_BITNOT(a))"), plan.script)
        // порядок: отключение, изменение других объектов, удаление функции, возврат
        val disableAt = plan.script.indexOf("-- disable P")
        val alterAt = plan.script.indexOf("ALTER TABLE T DROP CONSTRAINT CK")
        val dropAt = plan.script.indexOf("DROP EXTERNAL FUNCTION BITNOT;")
        val restoreAt = plan.script.indexOf("-- restore P")
        assertTrue(disableAt in 0 until alterAt && alterAt < dropAt && dropAt < restoreAt, plan.script)
        // процедура с PLAN отключается и возвращается, обычная нет
        assertTrue(plan.script.contains("-- disable PLANNED") && plan.script.contains("-- restore PLANNED"))
        assertFalse(plan.script.contains("-- disable PLAIN"))
        // пакет остаётся ручной правкой и не даёт удалить функцию
        assertTrue(plan.dropped.isEmpty() && plan.kept == listOf("BITNOT"), plan.script)
    }

    @Test
    fun udfStateMovesTemplatesOutOfTheDatabaseEntryAndKeepsConfirmations() {
        val entry = DbEntry("t", path = "/x/t.fdb")
        entry.udfTemplates = mapOf("ABS" to "abs(:p1)")
        var migrated = false
        val state = UdfStateStore.load(entry) { migrated = true }
        assertTrue(migrated)
        assertEquals(mapOf("ABS" to "abs(:p1)"), state.templates)
        assertTrue(entry.udfTemplates.isEmpty())
        state.esConfirmed["ROUND"] = listOf("5:DYN")
        UdfStateStore.save(entry, state)
        val again = UdfStateStore.load(entry)
        assertEquals(mapOf("ABS" to "abs(:p1)"), again.templates)
        assertEquals(listOf("5:DYN"), again.esConfirmed["ROUND"])
    }

    @Test
    fun dependencyWithoutCallInTextIsUnconfirmed() {
        val deps = mapOf("BITNOT" to listOf(DependencyInfo("GHOST", 5, null)))
        val row = UdfAnalyzer.assemble(listOf(udf("BITNOT")), listOf(src(5, "GHOST", "begin end")), deps, FbVersion.V5_0).rows.single()
        assertEquals(listOf("GHOST"), row.unconfirmed.map { it.name })
        assertNotEquals(UdfStatus.UNUSED, row.status)
        assertTrue(row.blocksDrop)
    }

    @Test
    fun alreadyDisabledObjectsAreIgnored() {
        val disabled = "begin end\n--| ${DisabledObjects.MARKER}\n--| x = BITNOT(1);"
        assertTrue(DisabledObjects.isDisabled(disabled))
        val deps = mapOf("BITNOT" to listOf(DependencyInfo("OLD", 5, null)))
        val row = UdfAnalyzer.assemble(listOf(udf("BITNOT")), listOf(src(5, "OLD", disabled)), deps, FbVersion.V5_0).rows.single()
        assertEquals(UdfStatus.UNUSED, row.status)
    }

    @Test
    fun packageBodyCallsGoToOthers() {
        val row = UdfAnalyzer.assemble(listOf(udf("BITNOT")), listOf(src(19, "PKG", "x = BITNOT(1);")), emptyMap(), FbVersion.V5_0).rows.single()
        assertEquals(listOf("PKG"), row.others.map { it.name })
        assertTrue(row.usages.isEmpty())
    }

    @Test
    fun builtinIifCallsAreNotUdfUsage() {
        // синтаксис встроенной IIF перекрывает UDF: вызовы в тексте относятся ко встроенной функции, UDF достаточно удалить
        val sources = List(5) { src(5, "P$it", "begin x = iif(a > 1, 1, 0); end") }
        val row = UdfAnalyzer.assemble(listOf(udf("IIF", inputs = listOf("INTEGER", "INTEGER", "INTEGER"))), sources, emptyMap(), FbVersion.V5_0).rows.single()
        assertEquals(UdfStatus.UNUSED, row.status)
        assertTrue(row.shadowed && row.selectable && !row.blocksDrop)
    }

    @Test
    fun cancelCheckIsCalled() {
        var calls = 0
        UdfAnalyzer.assemble(listOf(udf("BITNOT")), List(200) { src(5, "P$it", "begin end") }, emptyMap(), FbVersion.V5_0) { calls++ }
        assertTrue(calls >= 3)
    }

    private fun assertNotEquals(a: Any?, b: Any?) = assertTrue(a != b)

    // ---------- UdfRetirement.planMany (без базы: объекты отдаёт загрузчик)

    private fun rows(udfs: List<UdfInfo>, sources: List<Metadata.SourceRow>, deps: Map<String, List<DependencyInfo>> = emptyMap(), templates: Map<String, String> = emptyMap()) =
        UdfAnalyzer.assemble(udfs, sources, deps, FbVersion.V5_0, templates).rows

    private fun plan(rows: List<UdfRow>, sources: List<Metadata.SourceRow>, selected: Set<String> = rows.map { it.name }.toSet()): UdfRetirement.BatchPlan {
        val byKey = sources.associateBy { it.typeCode to it.name }
        var reads = 0
        val result = UdfRetirement.planMany(rows.filter { it.name in selected }, FbVersion.V5_0, DoubleCasts.NEAR_DIVISION, {}) { dep ->
            reads++
            byKey[dep.typeCode to dep.name]?.let { src ->
                UdfRetirement.Loaded(Kind.PROCEDURES, src.text, { "-- disable ${src.name}\n" }, 0) { text -> "-- restore ${src.name}\n$text\n" }
            }
        }
        // каждый объект читается один раз, сколько бы выбранных функций в нём ни было
        assertEquals(result.objects.size + result.blocked.size + result.skipped.size, reads)
        return result
    }

    @Test
    fun objectWithSeveralSelectedFunctionsIsRewrittenOnceInOnePass() {
        val sources = listOf(
            src(5, "P1", "begin x = BITNOT(a) + BITAND(b, c); end"),
            src(5, "P2", "begin y = BITNOT(d); end"),
            src(5, "P3", "begin z = BITAND(e, f); end"),
        )
        val r = rows(listOf(udf("BITNOT"), udf("BITAND", inputs = listOf("INTEGER", "INTEGER"))), sources)
        val plan = plan(r, sources)
        assertEquals(listOf("P1", "P2", "P3"), plan.objects.map { it.name })
        assertEquals(4, plan.callsReplaced)
        val p1 = plan.objects.first { it.name == "P1" }
        assertEquals("begin x = RFUNC_BITNOT(a) + RFUNC_BITAND(b, c); end", p1.rewrite.text)
        assertEquals(sources[0].text, p1.source)
        assertEquals(listOf("BITAND", "BITNOT"), plan.dropped)
        // порядок скрипта: сначала отключение всех, потом удаление функций, потом возврат
        val s = plan.script
        assertTrue(s.indexOf("-- disable P3") < s.indexOf("DROP EXTERNAL FUNCTION BITAND;"))
        assertTrue(s.indexOf("DROP EXTERNAL FUNCTION BITNOT;") < s.indexOf("-- restore P1"))
        assertEquals(1, Regex("-- disable P1").findAll(s).count())
        assertEquals(1, Regex("-- restore P1").findAll(s).count())
    }

    @Test
    fun unselectedFunctionStaysInTheObjectAndIsNotDropped() {
        val sources = listOf(src(5, "P1", "begin x = BITNOT(a) + BITAND(b, c); end"))
        val r = rows(listOf(udf("BITNOT"), udf("BITAND", inputs = listOf("INTEGER", "INTEGER"))), sources)
        val plan = plan(r, sources, selected = setOf("BITNOT"))
        assertEquals("begin x = RFUNC_BITNOT(a) + BITAND(b, c); end", plan.objects.single().rewrite.text)
        assertTrue("DROP EXTERNAL FUNCTION BITNOT;" in plan.script)
        assertFalse("DROP EXTERNAL FUNCTION BITAND" in plan.script)
    }

    @Test
    fun blockedObjectKeepsEverySelectedFunctionItCalls() {
        // в P1 вызов TRIM внутри EXECUTE STATEMENT не переводится: объект не трогается целиком, поэтому BITNOT из него тоже остаётся
        val sources = listOf(
            src(5, "P1", "begin x = BITNOT(a); execute statement 'select BITAND(1, 2) from rdb\$database'; end"),
            src(5, "P2", "begin y = BITNOT(d); end"),
        )
        val r = rows(listOf(udf("BITNOT"), udf("BITAND", inputs = listOf("INTEGER", "INTEGER"))), sources)
        val plan = plan(r, sources)
        assertEquals(listOf("P2"), plan.objects.map { it.name })
        assertEquals(listOf("P1"), plan.blocked.map { it.name })
        assertTrue(plan.dropped.isEmpty())
        assertEquals(listOf("BITAND", "BITNOT"), plan.kept)
        assertTrue("-- DROP EXTERNAL FUNCTION BITNOT;" in plan.script && "-- DROP EXTERNAL FUNCTION BITAND;" in plan.script)
        assertFalse(Regex("^DROP EXTERNAL", RegexOption.MULTILINE).containsMatchIn(plan.script))
    }

    @Test
    fun otherDependentObjectsKeepTheirFunctionButNotTheOthers() {
        val sources = listOf(src(5, "P1", "begin x = BITNOT(a); y = BITAND(b, c); end"))
        val deps = mapOf("BITNOT" to listOf(DependencyInfo("V_X", 1, null)))
        val r = rows(listOf(udf("BITNOT"), udf("BITAND", inputs = listOf("INTEGER", "INTEGER"))), sources, deps)
        val plan = plan(r, sources)
        assertEquals(listOf("BITAND"), plan.dropped)
        assertEquals(listOf("BITNOT"), plan.kept)
        assertTrue("BITNOT: " in plan.script && "V_X" in plan.script)
        assertTrue(Regex("^DROP EXTERNAL FUNCTION BITAND;", RegexOption.MULTILINE).containsMatchIn(plan.script))
    }

    @Test
    fun unusedFunctionsAreJustDroppedAlongWithReplacedOnes() {
        val sources = listOf(src(5, "P1", "begin x = BITNOT(a); end"))
        val r = rows(listOf(udf("BITNOT"), udf("BITAND", inputs = listOf("INTEGER", "INTEGER"))), sources)
        val plan = plan(r, sources)
        assertEquals(listOf("BITNOT"), plan.replaced)
        assertEquals(listOf("BITAND"), plan.unused)
        assertEquals(listOf("BITAND", "BITNOT"), plan.dropped)
    }

    @Test
    fun onlyUnusedSelectionMakesAScriptOfDropsWithoutObjects() {
        val sources = listOf(src(5, "P1", "begin end"))
        val r = rows(listOf(udf("BITNOT")), sources)
        val plan = plan(r, sources)
        assertTrue(plan.objects.isEmpty())
        assertEquals(listOf("BITNOT"), plan.dropped)
        assertTrue("DROP EXTERNAL FUNCTION BITNOT;" in plan.script)
    }

    @Test
    fun customTemplateAppliesToItsFunctionOnly() {
        val sources = listOf(src(5, "P1", "begin x = FOREIGN_FN(a, b) + BITNOT(c); end"))
        val r = rows(listOf(udf("FOREIGN_FN", module = "other.dll", inputs = listOf("INTEGER", "INTEGER")), udf("BITNOT")), sources, templates = mapOf("FOREIGN_FN" to "greatest(:p2, :p1)"))
        val plan = plan(r, sources)
        assertEquals("begin x = greatest(b, a) /* замена UDF: FOREIGN_FN(a, b) */ + RFUNC_BITNOT(c); end", plan.objects.single().rewrite.text)
        assertTrue(plan.notes.containsKey("udf.note.custom"))
        assertEquals(listOf("BITNOT", "FOREIGN_FN"), plan.dropped)
    }

    @Test
    fun helpersOfAllReplacedFunctionsAreCreatedOnceBeforeObjects() {
        val withHelper = RfuncRules.rules.values.first { it.helpers.isNotEmpty() && it.minVersion <= FbVersion.V5_0 && it.arity == 1 }
        val other = RfuncRules.rules.values.first { it.helpers.isNotEmpty() && it.minVersion <= FbVersion.V5_0 && it.arity == 1 && it.name != withHelper.name }
        val sources = listOf(src(5, "P1", "begin x = ${withHelper.name}(a); y = ${other.name}(b); z = ${withHelper.name}(c); end"))
        val r = rows(listOf(udf(withHelper.name), udf(other.name)), sources)
        val plan = plan(r, sources)
        assertTrue(plan.helpers.containsAll(withHelper.helpers + other.helpers))
        val helperName = withHelper.helpers.first()
        assertTrue(plan.script.indexOf(helperName, ignoreCase = true) < plan.script.indexOf("-- disable P1"))
    }

    @Test
    fun objectsThatDisappearedOrAreDisabledAreSkipped() {
        val sources = listOf(src(5, "P1", "begin x = BITNOT(a); end"), src(5, "GONE", "begin x = BITNOT(a); end"))
        val r = rows(listOf(udf("BITNOT")), sources)
        val plan = plan(r, sources.take(1)) // GONE есть в анализе, но загрузчик его уже не находит
        assertEquals(listOf("P1"), plan.objects.map { it.name })
        assertEquals(listOf("GONE"), plan.skipped)
        // объект, который не удалось прочитать, оставляет функцию: удалять её нельзя
        assertTrue(plan.dropped.isEmpty())
    }

    @Test
    fun singleFunctionTitleMatchesSinglePlan() {
        val sources = listOf(src(5, "P1", "begin x = BITNOT(a); end"))
        val r = rows(listOf(udf("BITNOT")), sources)
        assertTrue(plan(r, sources).script.startsWith("-- " + t("udf.script.title", "BITNOT", "rfunc")))
    }

    @Test
    fun computedSubstrStartOnLegacyServerNeedsNewerServer() {
        val substr = udf("SUBSTR", inputs = listOf("CSTRING(16383)", "INTEGER", "INTEGER"))
        val text = "begin\n  x = substr(a, b + 1, 2);\n  y = substr(a, 1, 2);\nend"
        val row = UdfAnalyzer.assemble(listOf(substr), listOf(src(5, "P", text)), emptyMap(), FbVersion.V2_5).rows.single()
        assertEquals(UdfStatus.NEEDS_SERVER, row.status)
        assertFalse(row.selectable)
        assertEquals(1, row.attention["udf.note.computedStart"])
        // только положительные начала: на 2.5 всё равно нужен сервер новее, но списка мест нет
        val plain = UdfAnalyzer.assemble(listOf(substr), listOf(src(5, "P", "begin y = substr(a, 1, 2); end")), emptyMap(), FbVersion.V2_5).rows.single()
        assertEquals(UdfStatus.NEEDS_SERVER, plain.status)
        assertTrue(plain.attention.isEmpty())
        // на 3.0+ вычисляемое начало идёт через RFUNC_SUBSTR
        val modern = UdfAnalyzer.assemble(listOf(substr), listOf(src(5, "P", text)), emptyMap(), FbVersion.V5_0).rows.single()
        assertEquals(UdfStatus.AUTO, modern.status)
        assertFalse(modern.needsAttention)
    }

    @Test
    fun legacyComputedStartBlocksTheObjectInThePlan() {
        val substr = udf("SUBSTR", inputs = listOf("CSTRING(16383)", "INTEGER", "INTEGER"))
        val row = UdfRow(UdfRetirement.decide(substr, FbVersion.V2_5), listOf(UdfUsage(Kind.PROCEDURES, 5, "P", 2, 0)), emptyList(), emptyList())
        val loaded = UdfRetirement.Loaded(Kind.PROCEDURES, "begin\n  x = substr(a, b + 1, 2);\nend", { "" }, 0) { it }
        val plan = UdfRetirement.planMany(listOf(row), FbVersion.V2_5, DoubleCasts.ALWAYS, {}) { loaded }
        assertTrue(plan.objects.isEmpty())
        assertEquals("udf.problem.computedStartLegacy", plan.blocked.single().problems.single().reason)
        // непереведённые вызовы остаются в счёте пояснений и в списке мест (по ним окно показывает ссылку)
        assertEquals(1, plan.notes["udf.note.computedStart"])
        val places = UdfRetireDialog.notePlaces(RetirePlan("x", "m", RetireVerdict.READY, FbVersion.V2_5, blocked = plan.blocked), "udf.note.computedStart")
        assertEquals(listOf(2), places.map { it.line })
    }

    @Test
    fun noteLinesAreCountedFromTheCreateStatement() {
        val days = udf("MOD", inputs = listOf("INTEGER", "INTEGER"))
        val row = UdfRow(UdfRetirement.decide(days, FbVersion.V5_0), listOf(UdfUsage(Kind.PROCEDURES, 5, "P", 1, 0)), emptyList(), emptyList())
        val text = "\nbegin\n  x = mod(a, b);\nend"
        val loaded = UdfRetirement.Loaded(Kind.PROCEDURES, text, { "" }, 3) { it }
        val plan = UdfRetirement.planMany(listOf(row), FbVersion.V5_0, DoubleCasts.ALWAYS, {}) { loaded }
        val place = UdfRetireDialog.notePlaces(RetirePlan("x", "m", RetireVerdict.READY, FbVersion.V5_0, objects = plan.objects), plan.notes.keys.first()).single()
        assertEquals(6, place.line) // строка 3 текста источника + сдвиг 3
    }

    @Test
    fun helperThatCallsAShadowedBuiltinIsCreatedAfterTheUdfIsDropped() {
        // тело RFUNC_ROUND вызывает встроенный round: пока UDF ROUND объявлена, имя привязалось бы к ней и не дало бы её удалить
        val round = udf("ROUND", inputs = listOf("DOUBLE PRECISION", "INTEGER"))
        val bitnot = udf("BITNOT", inputs = listOf("INTEGER"))
        val rows = listOf(round, bitnot).map { UdfRow(UdfRetirement.decide(it, FbVersion.V5_0), listOf(UdfUsage(Kind.PROCEDURES, 5, "P", 1, 0)), emptyList(), emptyList()) }
        val loaded = UdfRetirement.Loaded(Kind.PROCEDURES, "\nbegin\n  x = round(a, 2) + bitnot(b);\nend", { "" }, 3) { it }
        val script = UdfRetirement.planMany(rows, FbVersion.V5_0, DoubleCasts.NEVER, {}) { loaded }.script
        val drop = script.indexOf("DROP EXTERNAL FUNCTION")
        assertTrue(drop > 0, script)
        assertTrue(script.indexOf("CREATE OR ALTER FUNCTION RFUNC_BITNOT") in 0 until drop, "обычная хранимая функция создаётся до удаления UDF")
        assertTrue(script.indexOf("CREATE OR ALTER FUNCTION RFUNC_ROUND") > script.lastIndexOf("DROP EXTERNAL FUNCTION"), "RFUNC_ROUND создаётся после DROP UDF")
        assertEquals(1, Regex("CREATE OR ALTER FUNCTION RFUNC_ROUND").findAll(script).count())
        assertTrue("RFUNC_ROUND(a, 2)" in script && "RFUNC_BITNOT(b)" in script, script)
        // отдельный скрипт хранимых функций не создаёт «позднюю»: она требует удалённой UDF
        val standalone = RfuncHelpers.ddlAll(listOf("RFUNC_ROUND", "RFUNC_BITNOT"))
        assertTrue("RFUNC_BITNOT" in standalone && "FUNCTION RFUNC_ROUND" !in standalone)
        assertEquals(setOf("RFUNC_ROUND", "RFUNC_POWER", "RFUNC_SOFTROUND"), RfuncHelpers.late(RfuncHelpers.names))
    }

    @Test
    fun legacyBaseGetsRecommendationBuiltForNewServerAndAWarning() {
        // на базе 2.5 рекомендацию можно подтвердить и получить скрипт: он рассчитан на 3+, об этом предупреждают окно и заголовок скрипта
        assertEquals(FbVersion.V5_0, UdfRetirement.planningVersion(FbVersion.V2_5))
        assertEquals(FbVersion.V4_0, UdfRetirement.planningVersion(FbVersion.V4_0))
        assertTrue(UdfRetirement.isLegacy(FbVersion.V2_5) && !UdfRetirement.isLegacy(FbVersion.V3_0))
        val abs = udf("ABS", inputs = listOf("DOUBLE PRECISION"))
        assertEquals(RetireVerdict.NEEDS_NEWER_SERVER, UdfRetirement.decide(abs, FbVersion.V2_5).verdict)
        assertEquals(RetireVerdict.READY, UdfRetirement.decide(abs, UdfRetirement.planningVersion(FbVersion.V2_5)).verdict)
        assertTrue(UdfRetirement.legacyScript("SELECT 1;").startsWith("-- ") && UdfRetirement.legacyScript("SELECT 1;").endsWith("SELECT 1;"))
        val plan = UdfRetirement.describe(abs, UdfRetirement.planningVersion(FbVersion.V2_5)).also { it.legacyBase = true }
        assertTrue(UdfRetireDialog.warningLines(plan).any { it.text.contains("2.5") })
    }

    @Test
    fun confirmedAlternativeIsShownAsAlternativeNotAsOwnReplacement() {
        val abs = udf("ABS", inputs = listOf("DOUBLE PRECISION"))
        val alt = RfuncRules.alternativeTemplate("ABS")!!
        val src = listOf(src(5, "P", "begin x = abs(a); end"))
        for (template in listOf(alt, UdfTemplate.withPreparation(alt))) {
            val row = UdfAnalyzer.assemble(listOf(abs), src, emptyMap(), FbVersion.V5_0, mapOf("ABS" to template)).rows.single()
            assertEquals(UdfStatus.ALTERNATIVE, row.status, template)
            assertTrue(row.selectable)
        }
        val own = UdfAnalyzer.assemble(listOf(abs), src, emptyMap(), FbVersion.V5_0, mapOf("ABS" to "abs(:p1) + 0")).rows.single()
        assertEquals(UdfStatus.CUSTOM, own.status)
    }

    @Test
    fun minorNotesGiveNuancesNotAttention() {
        val days = udf("MOD", inputs = listOf("INTEGER", "INTEGER"))
        val row = UdfAnalyzer.assemble(listOf(days), listOf(src(5, "P", "begin x = mod(a, b); end")), emptyMap(), FbVersion.V5_0).rows.single()
        assertTrue(row.hasNuances, row.attention.toString())
        assertFalse(row.needsAttention)
        assertTrue(row.serious.isEmpty())
    }
}
