package avianfire

import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals

class ScriptOutlineActionsTest {
    @Test fun statementKnowsItsTerminator() {
        val script = "SET TERM ^ ;\ncreate or alter procedure p1 as begin end^\nSET TERM ; ^\ndrop procedure p2;\nselect 1 from rdb\$database"
        val statements = ScriptParser.parse(script)
        assertEquals("create or alter procedure p1 as begin end^", script.substring(statements[0].offset, statements[0].end))
        assertEquals("drop procedure p2;", script.substring(statements[1].offset, statements[1].end))
        // последний оператор без терминатора: до конца текста
        assertEquals("select 1 from rdb\$database", script.substring(statements[2].offset, statements[2].end))
    }

    @Test fun executeBlockEndedByEndKeepsOptionalSemicolon() {
        val script = "execute block as begin end;\nselect 1 from rdb\$database;"
        val statements = ScriptParser.parse(script)
        assertEquals("execute block as begin end;", script.substring(statements[0].offset, statements[0].end))
    }

    @Test fun dropOfExternalFunctionBelongsToItsFunction() {
        val script = "drop external function STRPOS;\ndeclare external function STRPOS cstring(255) returns integer by value entry_point 'x' module_name 'y';\ndrop function F2;"
        val outline = ScriptOutline.build(ScriptParser.parse(script), script)
        assertEquals(listOf(Kind.INTERNAL_FUNCTIONS, Kind.FUNCTIONS), outline.map { it.kind })
        val udf = outline.first { it.kind == Kind.FUNCTIONS }
        assertEquals(listOf("STRPOS"), udf.objects.map { it.name })
        assertEquals(2, udf.objects[0].statements.size)
    }

    @Test fun outlineStatementCoversLeadingCommentAndTerminator() {
        val script = "select 1 from rdb\$database;\n--127\ndrop procedure p1;\n"
        val st = ScriptOutline.build(ScriptParser.parse(script), script).first { it.kind == Kind.PROCEDURES }.objects[0].statements[0]
        assertEquals("--127\ndrop procedure p1;", script.substring(st.start, st.end))
        assertEquals("--127\ndrop procedure p1", script.substring(st.start, st.textEnd))
        assertEquals("drop procedure p1", script.substring(st.offset, st.offset + 17))
    }

    private fun onEdt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)

    private fun withTab(text: String, block: (ScriptTab, (String) -> OutlineStatement) -> Unit) {
        I18n.init("ru")
        onEdt {
            val tab = ScriptTab(DbEntry("T"), { null }, { null }, { _, _ -> }, {})
            tab.editor.text = text
            tab.editor.discardAllEdits()
            // дерево строится через долю секунды после правки; для проверки разбор делается сразу
            ScriptTab::class.java.getDeclaredMethod("rebuildOutline").apply { isAccessible = true }.invoke(tab)
            val outline = ScriptOutline.build(ScriptParser.parse(text), text)
            val find = { name: String -> outline.flatMap { it.objects }.first { it.name == name }.statements.first() }
            block(tab, find)
        }
    }

    private fun call(tab: ScriptTab, name: String, vararg st: OutlineStatement) =
        ScriptTab::class.java.getDeclaredMethod(name, List::class.java).apply { isAccessible = true }.invoke(tab, st.toList())

    @Test fun deleteRemovesWholeLinesOfTheStatement() {
        val text = "--127\ndrop procedure P1;\ncreate or alter procedure P2 as begin end;\n"
        withTab(text) { tab, find ->
            call(tab, "deleteStatements", find("P1"))
            assertEquals("create or alter procedure P2 as begin end;\n", tab.editor.text)
            tab.editor.undoLastAction()
            assertEquals(text, tab.editor.text)
        }
    }

    @Test fun deleteKeepsOtherStatementsOnTheSameLine() {
        val text = "drop procedure P3; drop procedure P4;\n"
        withTab(text) { tab, find ->
            call(tab, "deleteStatements", find("P3"))
            assertEquals(" drop procedure P4;\n", tab.editor.text)
        }
    }

    @Test fun commentPrefixesEveryNonBlankLine() {
        val text = "SET TERM ^ ;\ncreate or alter procedure P2 as\nbegin\n\n  suspend;\nend^\nSET TERM ; ^\nselect 1 from rdb\$database;\n"
        withTab(text) { tab, find ->
            call(tab, "commentStatements", find("P2"))
            assertEquals("-- SET TERM ^ ;\n-- create or alter procedure P2 as\n-- begin\n\n--   suspend;\n-- end^\n-- SET TERM ; ^\nselect 1 from rdb\$database;\n", tab.editor.text)
            tab.editor.undoLastAction()
            assertEquals(text, tab.editor.text)
        }
    }

    @Test fun commentTouchesASharedLineOnce() {
        val text = "grant select on t to a; grant select on t to b;\n"
        withTab(text) { tab, _ ->
            val outline = ScriptOutline.build(ScriptParser.parse(text), text)
            val all = outline.flatMap { it.objects }.flatMap { it.statements }
            call(tab, "commentStatements", *all.toTypedArray())
            assertEquals("-- grant select on t to a; grant select on t to b;\n", tab.editor.text)
        }
    }

    @Test fun loneStatementTakesItsSetTermCommandsAlong() {
        val text = "select 1 from rdb\$database;\nSET TERM ^ ;\ncreate or alter procedure P2 as\nbegin\n  suspend;\nend^\nSET TERM ; ^\nselect 2 from rdb\$database;\n"
        withTab(text) { tab, find ->
            call(tab, "commentStatements", find("P2"))
            assertEquals("select 1 from rdb\$database;\n-- SET TERM ^ ;\n-- create or alter procedure P2 as\n-- begin\n--   suspend;\n-- end^\n-- SET TERM ; ^\nselect 2 from rdb\$database;\n", tab.editor.text)
        }
        withTab(text) { tab, find ->
            call(tab, "deleteStatements", find("P2"))
            assertEquals("select 1 from rdb\$database;\nselect 2 from rdb\$database;\n", tab.editor.text)
            tab.editor.undoLastAction()
            assertEquals(text, tab.editor.text)
        }
    }

    @Test fun setTermCommandsStayWhenTheBlockHasOtherStatements() {
        val text = "SET TERM ^ ;\ncreate or alter procedure P1 as begin end^\ncreate or alter procedure P2 as begin end^\nSET TERM ; ^\n"
        withTab(text) { tab, find ->
            call(tab, "deleteStatements", find("P1"))
            assertEquals("SET TERM ^ ;\ncreate or alter procedure P2 as begin end^\nSET TERM ; ^\n", tab.editor.text)
        }
    }

    @Test fun errorPlaceIsSelectedInTheStructureWithoutMovingTheCaret() {
        val text = "SET TERM ^ ;\ncreate or alter procedure P1 as begin end^\ncreate or alter procedure P2 as\nbegin\n  suspend;\nend^\nSET TERM ; ^\n"
        withTab(text) { tab, find ->
            val tree = ScriptTab::class.java.getDeclaredField("outlineTree").apply { isAccessible = true }.get(tab) as javax.swing.JTree
            tab.editor.caretPosition = 0
            val p2 = find("P2")
            // смещение внутри тела второй процедуры, как у ошибки «line 5»
            tab.revealInStructure(p2.start + 40)
            val selected = (tree.lastSelectedPathComponent as javax.swing.tree.DefaultMutableTreeNode).userObject as OutlineStatement
            assertEquals(p2.start, selected.start)
            assertEquals(0, tab.editor.caretPosition)
        }
    }

    @Test fun staleOutlineIsRefused() {
        val text = "drop procedure P1;\ndrop procedure P2;\n"
        withTab(text) { tab, find ->
            val p2 = find("P2")
            tab.editor.insert("-- new\n", 0) // текст изменился после разбора: смещения устарели
            call(tab, "deleteStatements", p2)
            assertEquals("-- new\n" + text, tab.editor.text)
        }
    }
}

class ScriptCommentedTermTest {
    @Test fun commentedStatementDoesNotBreakTheFollowingOnesInASetTermBlock() {
        val script = "SET TERM ^ ;\n-- create or alter procedure A as\n-- begin\n-- end^\ncreate or alter procedure B as\nbegin\n  suspend;\nend^\nSET TERM ; ^\nselect 1 from rdb\$database;\n"
        val st = ScriptParser.parse(script)
        assertEquals(2, st.size)
        assertEquals(true, st[0].text.endsWith("end"))
        assertEquals("select 1 from rdb\$database", st[1].text)
    }
}
