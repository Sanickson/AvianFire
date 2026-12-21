package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ScriptCompareTest {
    private fun objects(script: String) = ScriptObjects.extract(ScriptParser.parse(script))

    @Test
    fun findsProceduresFunctionsAndTriggersAndSkipsEverythingElse() {
        val list = objects(
            """
            -- первая
            CREATE OR ALTER PROCEDURE P1 (A INTEGER) AS BEGIN END;
            create function "MixedCase" (x integer) returns integer as begin return x; end;
            recreate trigger t1 for tab active before insert position 0 as begin end;
            CREATE TABLE T (ID INTEGER);
            DROP EXTERNAL FUNCTION OLD_UDF;
            COMMIT;
            """.trimIndent(),
        )
        assertEquals(listOf(Kind.PROCEDURES to "P1", Kind.INTERNAL_FUNCTIONS to "MixedCase", Kind.TRIGGERS to "T1"), list.map { it.key })
    }

    @Test
    fun lastStatementForAnObjectDefinesItsFinalVersion() {
        val script = "SET TERM ^ ;\nCREATE OR ALTER PROCEDURE P AS BEGIN /* stub */ END^\nCREATE OR ALTER PROCEDURE P AS BEGIN x = 1; END^\nSET TERM ; ^"
        val p = objects(script).single()
        assertEquals("CREATE OR ALTER PROCEDURE P AS\nBEGIN x = 1; END", p.text)
        assertEquals(script.lastIndexOf("CREATE"), p.offset)
    }

    @Test
    fun createAndAlterAreComparedAsCreateOrAlter() {
        assertEquals("CREATE OR ALTER PROCEDURE P as\nbegin end", objects("create procedure P as begin end;").single().text)
        assertEquals("CREATE OR ALTER PROCEDURE P AS\nBEGIN END", objects("ALTER PROCEDURE P AS BEGIN END;").single().text)
        assertEquals("CREATE OR ALTER TRIGGER T for x", objects("recreate trigger T for x;").single().text)
    }

    @Test
    fun dropMakesTheObjectDropped() {
        val p = objects("CREATE OR ALTER PROCEDURE P AS BEGIN END;\nDROP PROCEDURE P;").single()
        assertTrue(p.dropped)
        assertEquals(CompareState.DROPPED, CompareItem(p, "whatever").state)
    }

    @Test
    fun worksWithSetTermAndLeadingComments() {
        val list = objects("SET TERM ^ ;\n-- комментарий\nCREATE OR ALTER PROCEDURE P AS\nBEGIN\n  x = 1;\nEND^\nSET TERM ; ^\n")
        assertEquals(listOf("P"), list.map { it.name })
        assertTrue(list.single().text.startsWith("CREATE OR ALTER PROCEDURE P"))
    }

    @Test
    fun statesFollowTheTextInTheDatabase() {
        val p = objects("SET TERM ^ ;\nCREATE OR ALTER PROCEDURE P AS\nBEGIN\n  x = 1;\nEND^\nSET TERM ; ^").single()
        assertEquals(CompareState.NEW, CompareItem(p, null).state)
        assertEquals(CompareState.SAME, CompareItem(p, "CREATE OR ALTER PROCEDURE P AS\r\nBEGIN  \r\n  x = 1;\r\nEND\n\n").state)
        assertEquals(CompareState.CHANGED, CompareItem(p, "CREATE OR ALTER PROCEDURE P AS\nBEGIN\n  x = 2;\nEND").state)
    }

    @Test
    fun treeGroupsByStateThenKindAndSkipsEmpty() {
        fun item(kind: Kind, name: String, state: CompareState): CompareItem {
            val obj = ScriptObject(kind, name, state == CompareState.DROPPED, "x", 0)
            return CompareItem(obj, when (state) { CompareState.NEW -> null; CompareState.SAME -> "x"; else -> "other" })
        }
        val items = listOf(
            item(Kind.TRIGGERS, "T2", CompareState.CHANGED), item(Kind.PROCEDURES, "P2", CompareState.CHANGED), item(Kind.PROCEDURES, "P1", CompareState.CHANGED),
            item(Kind.INTERNAL_FUNCTIONS, "F1", CompareState.NEW), item(Kind.PROCEDURES, "P9", CompareState.SAME),
        )
        val tree = CompareTree.build(items)
        // порядок групп: новые, изменяются, (удаляются: пусто), без изменений
        assertEquals(listOf(CompareState.NEW, CompareState.CHANGED, CompareState.SAME), tree.map { it.state })
        assertEquals(listOf(1, 3, 1), tree.map { it.count })
        val changed = tree[1]
        assertEquals(listOf(Kind.PROCEDURES, Kind.TRIGGERS), changed.kinds.map { it.kind })
        assertEquals(listOf("P1", "P2"), changed.kinds[0].items.map { it.obj.name })
        assertTrue(CompareTree.build(emptyList()).isEmpty())
    }
}

/** Скрипт отказа от UDF по всей базе весит несколько мегабайт: панель сравнения не должна отказываться его разбирать. */
class ScriptCompareBigScriptTest {
    private fun bigScript(procedures: Int): String {
        val body = (1..120).joinToString("\n") { "    x$it = coalesce(abs(a), 0) + $it; /* комментарий $it */" }
        val sb = StringBuilder("SET TERM ^ ;\n")
        for (i in 1..procedures) sb.append("CREATE OR ALTER PROCEDURE P_$i (A INTEGER)\nRETURNS (R INTEGER)\nAS\n    DECLARE VARIABLE X INTEGER;\nBEGIN\n$body\nEND^\n\n")
        return sb.append("SET TERM ; ^\n").toString()
    }

    @Test
    fun panelHandlesAFiveMegabyteScriptObjects() {
        val text = bigScript(700)
        assertTrue(text.length > 4_000_000)
        lateinit var panel: ScriptComparePanel
        val fetched = java.util.concurrent.atomic.AtomicInteger()
        javax.swing.SwingUtilities.invokeAndWait {
            panel = ScriptComparePanel(RunStripe(4, 0), { keys, _, _, done -> fetched.addAndGet(keys.size); done(Result.success(keys.associateWith { null })) }, {})
            panel.update(ScriptObjects.extract(ScriptParser.parse(text)))
        }
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline && panel.items.size < 700) Thread.sleep(50)
        assertEquals(700, panel.items.size)
        assertEquals(700, fetched.get())
        assertTrue(panel.items.all { it.state == CompareState.NEW })
    }
}

/** Скрипт больше предела автоматического разбора: вместо дерева сообщение и кнопка, «Сравнение» недоступно, пока скрипт не разобран. */
class SqlTabBigScriptTest {
    private fun <T : java.awt.Component> find(c: java.awt.Component, type: Class<T>, match: (T) -> Boolean = { true }): T? {
        if (type.isInstance(c) && match(type.cast(c))) return type.cast(c)
        if (c is java.awt.Container) for (ch in c.components) find(ch, type, match)?.let { return it }
        return null
    }

    private fun script(procedures: Int): String {
        val body = (1..120).joinToString("\n") { "    x$it = coalesce(abs(a), 0) + $it; /* комментарий $it */" }
        val sb = StringBuilder("SET TERM ^ ;\n")
        for (i in 1..procedures) sb.append("CREATE OR ALTER PROCEDURE P_$i (A INTEGER)\nRETURNS (R INTEGER)\nAS\n    DECLARE VARIABLE X INTEGER;\nBEGIN\n$body\nEND^\n\n")
        return sb.append("SET TERM ; ^\n").toString()
    }

    private fun onEdt(block: () -> Unit) = javax.swing.SwingUtilities.invokeAndWait(block)

    private fun waitFor(what: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 60_000
        var ok = false
        while (System.currentTimeMillis() < deadline) {
            onEdt { ok = what() }
            if (ok) return
            Thread.sleep(100)
        }
        kotlin.test.fail("не дождались")
    }

    private fun open(text: String): Pair<SqlTab, javax.swing.JTabbedPane> {
        lateinit var tab: SqlTab
        onEdt {
            tab = ScriptTab(DbEntry("T"), { null }, { null }, { _, _ -> }, {})
            tab.editor.text = text
        }
        lateinit var pages: javax.swing.JTabbedPane
        onEdt { pages = find(tab, javax.swing.JTabbedPane::class.java) { it.tabCount >= 3 }!! }
        return tab to pages
    }

    @Test
    fun comparisonWaitsForTheParseButton() {
        val text = script(AUTO_PARSE_LIMIT / 7_000 + 20)
        assertTrue(text.length > AUTO_PARSE_LIMIT, "скрипт должен быть больше предела: ${text.length}")
        val (tab, pages) = open(text)
        // разбора нет: на месте дерева сообщение с кнопкой, сравнение недоступно
        waitFor { !pages.isEnabledAt(1) }
        var enabled = true
        var button: javax.swing.JButton? = null
        onEdt { enabled = pages.isEnabledAt(1); button = find(tab, javax.swing.JButton::class.java) { it.text == t("outline.parseAnyway") } }
        assertEquals(false, enabled)
        // по кнопке скрипт разбирается и сравнение становится доступным, но вкладка сама не открывается
        onEdt { button!!.doClick() }
        waitFor { pages.isEnabledAt(1) }
        var selected = -1
        onEdt { selected = pages.selectedIndex }
        assertEquals(0, selected)
    }

    @Test
    fun shortScriptIsParsedByItselfAndComparisonIsEnabled() {
        val (_, pages) = open(script(3))
        waitFor { pages.isEnabledAt(1) }
        var selected = -1
        onEdt { selected = pages.selectedIndex }
        assertEquals(0, selected)
    }
}

class ScriptBodyStartTest {
    @Test fun leadingWhitespaceAfterAsIsDropped() {
        val script = ScriptObjects.extract(ScriptParser.parse("SET TERM ^ ;\nCREATE PROCEDURE P (A INTEGER)\nAS\n  DECLARE VARIABLE X INTEGER;\nbegin\n  X = 1;\nend^")).single().text
        val db = "CREATE OR ALTER PROCEDURE P (\n    A INTEGER\n)\nAS\nDECLARE VARIABLE X INTEGER;\nbegin\n  X = 1;\nend"
        assertEquals(true, script.contains("AS\nDECLARE VARIABLE X INTEGER;"))
        assertEquals(true, script.contains("begin\n  X = 1;"), "отступы дальше не трогаются")
        // «as» внутри строки, комментария и скобок заголовком не считается
        val tricky = ScriptObjects.extract(ScriptParser.parse("CREATE PROCEDURE P (A VARCHAR(5) DEFAULT 'as x')\n-- as\nAS   begin end")).single().text
        assertEquals(true, tricky.endsWith("AS\nbegin end"), tricky)
        assertEquals(false, db.isEmpty())
    }
}

class ScriptHeaderAlignTest {
    private fun script(text: String) = ScriptObjects.extract(ScriptParser.parse(text)).single()

    @Test fun headerFormattingIsNotAChange() {
        val obj = script("SET TERM ^ ;\nCREATE FUNCTION RFUNC_ABS (X DOUBLE PRECISION)\nRETURNS DOUBLE PRECISION\nAS\nBEGIN\n  RETURN X;\nEND^")
        val db = "CREATE OR ALTER FUNCTION RFUNC_ABS (\n    X DOUBLE PRECISION\n)\nRETURNS DOUBLE PRECISION\nAS\nBEGIN\n  RETURN X;\nEND"
        assertEquals(CompareState.SAME, CompareItem(obj, db).state)
        // тело изменилось: заголовок в базе показывается как в скрипте, различие только в теле
        val changed = CompareItem(obj, db.replace("RETURN X", "RETURN 0"))
        assertEquals(CompareState.CHANGED, changed.state)
        assertEquals(true, changed.db!!.startsWith("CREATE OR ALTER FUNCTION RFUNC_ABS (X DOUBLE PRECISION)"))
        // другой параметр: заголовок по сути другой, остаётся как в базе
        val other = CompareItem(obj, db.replace("X DOUBLE", "Y DOUBLE"))
        assertEquals(true, other.db!!.contains("Y DOUBLE PRECISION\n)"))
    }

    @Test fun defaultBlobSegmentSizeIsNotAChange() {
        val obj = script("SET TERM ^ ;\nCREATE FUNCTION F (B BLOB SUB_TYPE TEXT, N INTEGER)\nRETURNS INTEGER\nAS\nBEGIN\n  RETURN N;\nEND^")
        val db = "CREATE OR ALTER FUNCTION F (\n    B BLOB SUB_TYPE TEXT SEGMENT SIZE 80,\n    N INTEGER\n)\nRETURNS INTEGER\nAS\nBEGIN\n  RETURN N;\nEND"
        assertEquals(CompareState.SAME, CompareItem(obj, db).state)
        // другой размер сегмента это уже правка
        assertEquals(CompareState.CHANGED, CompareItem(obj, db.replace("SIZE 80", "SIZE 800")).state)
    }

    @Test fun triggerSourceStartingWithAsHasNoIndentAfterIt() {
        val obj = script("SET TERM ^ ;\nCREATE TRIGGER T FOR TB ACTIVE BEFORE INSERT POSITION 0\nas\n declare variable f integer;\nbegin\nend^")
        val db = normalizedTrigger("CREATE OR ALTER TRIGGER T FOR TB\nACTIVE BEFORE INSERT POSITION 0", "as\n declare variable f integer;\nbegin\nend")
        assertEquals(CompareState.SAME, CompareItem(obj, db).state)
    }

    private fun normalizedTrigger(header: String, source: String) = ScriptObjects.normalizeBodyStart(header + "\n" + source)
}

class LineEndingUnifyTest {
    @Test fun doubledCarriageReturnIsOneBreak() {
        assertEquals("a\nb\nc\nd", LineEnding.unify("a\r\nb\r\r\nc\rd"))
        assertEquals("a\nb\n", LineEnding.CRLF.apply("a\r\r\nb\r\r\n").replace("\r\n", "\n"))
        assertEquals("a\r\nb", LineEnding.CRLF.apply("a\r\r\nb"))
    }
}

class ScriptCompareResetTest {
    @Test fun resetMakesTheNextUpdateReadTheDatabaseAgain() {
        val reads = java.util.concurrent.atomic.AtomicInteger()
        lateinit var panel: ScriptComparePanel
        val objects = ScriptObjects.extract(ScriptParser.parse("CREATE PROCEDURE P1 AS BEGIN END;"))
        javax.swing.SwingUtilities.invokeAndWait {
            panel = ScriptComparePanel(RunStripe(4, 0), { keys, _, _, done -> reads.incrementAndGet(); done(Result.success(keys.associateWith { null })) }, {})
            panel.update(objects)
            panel.update(objects) // версии запомнены: второго чтения нет
        }
        assertEquals(1, reads.get())
        javax.swing.SwingUtilities.invokeAndWait { panel.reset(); panel.update(objects) }
        assertEquals(2, reads.get())
    }
}

class ScriptCompareClearTest {
    @Test fun oldResultsDisappearWhileTheDatabaseIsBeingRead() {
        val objects = ScriptObjects.extract(ScriptParser.parse("CREATE PROCEDURE P1 AS BEGIN END;"))
        var release: (() -> Unit)? = null
        lateinit var panel: ScriptComparePanel
        var first = true
        javax.swing.SwingUtilities.invokeAndWait {
            panel = ScriptComparePanel(RunStripe(4, 0), { keys, _, _, done ->
                if (first) { first = false; done(Result.success(keys.associateWith { null })) } else release = { done(Result.success(keys.associateWith { null })) }
            }, {})
            panel.update(objects)
        }
        assertEquals(1, panel.items.size)
        // новое чтение (другая база или «Обновить»): пока оно идёт, результатов прежнего нет
        javax.swing.SwingUtilities.invokeAndWait { panel.refreshFromDb() }
        assertEquals(0, panel.items.size)
        javax.swing.SwingUtilities.invokeAndWait { release!!() }
        assertEquals(1, panel.items.size)
        javax.swing.SwingUtilities.invokeAndWait { panel.reset() }
        assertEquals(0, panel.items.size)
    }
}
