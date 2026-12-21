package avianfire

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FunctionDocsTest {
    @Test
    fun everyReferenceFunctionHasDescriptionInBothLanguages() {
        val text = FunctionDocs::class.java.getResourceAsStream("/firebird/functions.tsv")!!.bufferedReader(Charsets.UTF_8).readText()
        val ru = FunctionDocs.parse(text, "ru")
        val en = FunctionDocs.parse(text, "en")
        assertEquals(ru.keys, en.keys)
        // LOCALTIME и LOCALTIMESTAMP это переменные контекста без скобок
        val missing = FirebirdReference.functions(FbVersion.LATEST).map { it.uppercase() } - ru.keys - setOf("LOCALTIME", "LOCALTIMESTAMP")
        assertEquals(emptySet(), missing.toSet())
        assertTrue(ru.values.all { it.text.isNotBlank() && it.signature.isNotBlank() })
        assertTrue(en.values.all { it.text.isNotBlank() })
    }

    @Test
    fun everyDocumentedFunctionHasVersionInReference() {
        val text = FunctionDocs::class.java.getResourceAsStream("/firebird/functions.tsv")!!.bufferedReader(Charsets.UTF_8).readText()
        val unknown = FunctionDocs.parse(text, "ru").keys.filter { n -> FirebirdReference.entries.none { it.name.equals(n, true) && it.kind != WordKind.WORD } && n != "POSITION" }
        assertEquals(emptyList(), unknown, "функции из описаний, которых нет в справочнике слов как функций (версия неизвестна)")
    }

    @Test
    fun htmlShowsSignatureParamsAndVersionNote() {
        val doc = FunctionDocs.find("position")!!
        assertTrue(FunctionDocs.html(doc).contains("POSITION(substr IN str)"))
        assertTrue(doc.params.any { it.first == "substr" })
        val blob = FunctionDocs.find("blob_append")!!
        assertTrue(FunctionDocs.html(blob, FbVersion.V3_0).contains("4.0"))
        assertNull(FunctionDocs.since("upper"))
        // версии по справочникам и примечаниям к выпускам Firebird (сверено)
        assertEquals(FbVersion.V4_0, FunctionDocs.since("rdb\$error"))
        assertEquals(FbVersion.V4_0, FunctionDocs.since("first_day"))
        assertEquals(FbVersion.V4_0, FunctionDocs.since("base64_encode"))
        assertEquals(FbVersion.V4_0, FunctionDocs.since("encrypt"))
        assertEquals(FbVersion.V3_0, FunctionDocs.since("lag"))
        assertEquals(FbVersion.V5_0, FunctionDocs.since("unicode_char"))
        assertEquals(FbVersion.V5_0, FunctionDocs.since("rdb\$reset_context"))
        assertNotNull(FunctionDocs.since("blob_append"))
    }

    @Test
    fun hoverGivesDescriptionWithoutParenthesisExceptFieldsAndJoins() {
        if (java.awt.GraphicsEnvironment.isHeadless()) return println("FunctionDocsTest hover skipped: headless")
        SettingsStore.load()
        javax.swing.SwingUtilities.invokeAndWait {
            val editor = CodeEditor(5, 60)
            editor.text = "select position('a' in x), count, t.hash from a left join b on 1=1"
            editor.setSize(800, 100)
            fun tipAt(word: String, from: Int = 0): String? {
                val offset = editor.text.indexOf(word, from) + 1
                val r = editor.modelToView2D(offset).bounds
                // описание показывает ParamHint по этому поиску функции под мышью
                return editor.functionDocAt(java.awt.Point(r.x + 2, r.y + r.height / 2))?.first?.name
            }
            assertTrue(tipAt("position")?.contains("POSITION") == true, "со скобкой")
            assertTrue(tipAt("count")?.contains("COUNT") == true, "без скобки")
            assertNull(tipAt("hash"), "после точки это поле")
            assertNull(tipAt("left"), "left join это соединение")
        }
    }

    @Test
    fun parameterHintAppearsOnOpeningParenthesisAndGoesAway() {
        if (java.awt.GraphicsEnvironment.isHeadless()) return println("FunctionDocsTest hint skipped: headless")
        SettingsStore.load()
        val frame = javax.swing.JFrame()
        lateinit var editor: CodeEditor
        javax.swing.SwingUtilities.invokeAndWait {
            editor = CodeEditor(5, 60)
            frame.contentPane.add(editor)
            frame.pack(); frame.isVisible = true
            editor.text = "select substring"
            editor.caretPosition = editor.text.length
            editor.document.insertString(editor.text.length, "(", null)
        }
        fun flush() = javax.swing.SwingUtilities.invokeAndWait {}
        try {
            flush(); flush()
            assertTrue(!editor.paramHint!!.visible, "у встроенной функции подсказки при вводе нет")
            javax.swing.SwingUtilities.invokeAndWait { editor.document.insertString(editor.text.length, "x from 1)", null); editor.caretPosition = editor.text.length }
            flush()
            assertTrue(!editor.paramHint!!.visible, "после закрывающей скобки подсказки нет")
            javax.swing.SwingUtilities.invokeAndWait { editor.document.insertString(editor.text.length, " foo(", null) }
            flush(); flush()
            assertTrue(!editor.paramHint!!.visible, "foo не функция справочника")
        } finally {
            javax.swing.SwingUtilities.invokeAndWait { editor.paramHint?.hide(); frame.dispose() }
        }
    }

    private fun withEditor(text: String, setup: (CodeEditor) -> Unit = {}, body: (CodeEditor, () -> Unit) -> Unit) {
        if (java.awt.GraphicsEnvironment.isHeadless()) return println("FunctionDocsTest hint skipped: headless")
        SettingsStore.load()
        val frame = javax.swing.JFrame()
        lateinit var editor: CodeEditor
        fun flush() = javax.swing.SwingUtilities.invokeAndWait {}
        javax.swing.SwingUtilities.invokeAndWait {
            editor = CodeEditor(5, 60)
            setup(editor)
            frame.contentPane.add(editor)
            frame.pack(); frame.isVisible = true
            editor.text = text
            editor.caretPosition = text.length
        }
        try { body(editor) { flush(); flush() } } finally { javax.swing.SwingUtilities.invokeAndWait { editor.paramHint?.hide(); frame.dispose() } }
    }

    private fun type(editor: CodeEditor, s: String) = javax.swing.SwingUtilities.invokeAndWait { editor.document.insertString(editor.text.length, s, null); editor.caretPosition = editor.text.length }

    @Test
    fun valuesHintHighlightsCurrentFieldOfInsert() = withEditor("insert into t (a, b, c) values ") { editor, flush ->
        type(editor, "(")
        flush()
        val hint = editor.paramHint!!
        assertTrue(hint.visible)
        assertTrue(hint.shownHtml.contains("<font color='#0B57D0'><b>a</b></font>"), hint.shownHtml)
        type(editor, "1, ")
        flush()
        assertTrue(hint.shownHtml.contains("<font color='#0B57D0'><b>b</b></font>"), hint.shownHtml)
        type(editor, "f(2, 3), ")
        flush()
        assertTrue(hint.shownHtml.contains("<font color='#0B57D0'><b>c</b></font>"), "запятая внутри вложенного вызова не считается: " + hint.shownHtml)
        type(editor, "4)")
        flush()
        assertTrue(!hint.visible)
        // вторая строка значений
        type(editor, ", ")
        type(editor, "(")
        flush()
        assertTrue(hint.visible && hint.shownHtml.contains("<font color='#0B57D0'><b>a</b></font>"), "вторая строка VALUES")
    }

    @Test
    fun noValuesHintWithoutFieldList() = withEditor("insert into t values ") { editor, flush ->
        type(editor, "(")
        flush()
        assertTrue(!editor.paramHint!!.visible)
    }

    @Test
    fun localRoutineHintHighlightsCurrentParameter() = withEditor("select calc", { it.localRoutines = { listOf("CALC" to "Локальная функция (x INTEGER, y NUMERIC(18, 2) = 0) : INTEGER") } }) { editor, flush ->
        type(editor, "(")
        flush()
        type(editor, "1, ")
        flush()
        val hint = editor.paramHint!!
        assertTrue(hint.visible)
        assertTrue(hint.shownHtml.contains("<font color='#0B57D0'><b>y</b></font>"), hint.shownHtml)
        // вторая строка как у хранимых процедур: текущий параметр с типом (запятая внутри NUMERIC(18, 2) не делит параметры) и значением по умолчанию
        assertTrue(hint.shownHtml.contains("y NUMERIC(18, 2) = 0"), hint.shownHtml)
        assertTrue(hint.shownHtml.contains("→ INTEGER"), hint.shownHtml)
    }

    @Test
    fun localSignatureCarriesTypesAndDefaults() {
        I18n.init("ru")
        val src = "declare function f(a integer, b numeric(9, 2) default 5) returns integer as begin return a; end begin end"
        val sig = LocalScopes.at(src, src.length - 3)!!.routines.first { it.first.equals("F", true) }.second
        assertTrue(sig.contains("(a INTEGER, b NUMERIC(9, 2) = 5)") || sig.contains("a integer, b numeric(9, 2) = 5"), sig)
    }

    @Test
    fun hintAppearsWheneverCaretEntersTheCallAndEscSilencesIt() = withEditor("insert into t (a, b) values (1, 2) ; select substring(x from 1) + (2 * f(3, 4)), 5") { editor, flush ->
        val hint = editor.paramHint!!
        hint.requireFocus = false
        fun caretTo(offset: Int) { javax.swing.SwingUtilities.invokeAndWait { editor.caretPosition = offset }; flush() }
        val text = editor.text
        caretTo(text.indexOf("1, 2") + 3)
        assertTrue(hint.visible && hint.shownHtml.contains("<font color='#0B57D0'><b>b</b></font>"), "внутри VALUES: " + hint.shownHtml)
        caretTo(text.indexOf("1, 2"))
        assertTrue(hint.shownHtml.contains("<font color='#0B57D0'><b>a</b></font>"), "перешли к первому полю")
        caretTo(text.indexOf("select"))
        assertTrue(!hint.visible, "курсор вне скобок")
        caretTo(text.indexOf("x from") + 1)
        assertTrue(!hint.visible, "у встроенной функции подсказки при вводе нет")
        // Esc закрывает, и пока курсор в тех же скобках, подсказка не возвращается
        fun esc() { javax.swing.SwingUtilities.invokeAndWait { editor.dispatchEvent(java.awt.event.KeyEvent(editor, java.awt.event.KeyEvent.KEY_PRESSED, 0, 0, java.awt.event.KeyEvent.VK_ESCAPE, java.awt.event.KeyEvent.CHAR_UNDEFINED)) }; flush() }
        caretTo(text.indexOf("1, 2") + 3)
        assertTrue(hint.visible)
        esc()
        assertTrue(!hint.visible)
        caretTo(text.indexOf("1, 2"))
        assertTrue(!hint.visible, "после Esc в тех же скобках")
        caretTo(text.indexOf("select"))
        caretTo(text.indexOf("1, 2") + 3)
        assertTrue(hint.visible, "после выхода и возвращения снова")
    }

    @Test
    fun f1PinsBuiltinDocsUntilCaretLeavesTheCall() = withEditor("select substring(x from 1) + 5, y") { editor, flush ->
        val hint = editor.paramHint!!
        hint.requireFocus = false
        fun caretTo(offset: Int) { javax.swing.SwingUtilities.invokeAndWait { editor.caretPosition = offset }; flush() }
        val text = editor.text
        caretTo(text.indexOf("x from") + 1)
        javax.swing.SwingUtilities.invokeAndWait { hint.showHelp() }
        assertTrue(hint.helpVisible && hint.shownHtml.contains("SUBSTRING"), hint.shownHtml)
        caretTo(text.indexOf("from 1") + 5)
        assertTrue(hint.helpVisible, "пока курсор в скобках")
        caretTo(text.indexOf("+ 5"))
        assertTrue(!hint.helpVisible, "вышли за скобки")
        caretTo(text.indexOf("substring") + 2)
        javax.swing.SwingUtilities.invokeAndWait { hint.showHelp() }
        assertTrue(hint.helpVisible, "на имени функции")
        javax.swing.SwingUtilities.invokeAndWait { editor.dispatchEvent(java.awt.event.KeyEvent(editor, java.awt.event.KeyEvent.KEY_PRESSED, 0, 0, java.awt.event.KeyEvent.VK_ESCAPE, java.awt.event.KeyEvent.CHAR_UNDEFINED)) }
        flush()
        assertTrue(!hint.helpVisible, "Esc закрывает")
    }

    @Test
    fun f1ShowsVariableTypeAndLinkToDeclaration() = withEditor("x = :snlens + 1", { it.variables = { listOf("SNLENS" to "Переменная : VARCHAR(255)") } }) { editor, flush ->
        val hint = editor.paramHint!!
        hint.requireFocus = false
        javax.swing.SwingUtilities.invokeAndWait { editor.caretPosition = editor.text.indexOf("snlens") + 2; hint.showHelp() }
        flush()
        assertTrue(hint.helpVisible, "справка по переменной")
        assertTrue(hint.shownHtml.contains("SNLENS") && hint.shownHtml.contains("VARCHAR(255)"), hint.shownHtml)
    }

    @Test
    fun noHintInRoutineDeclarationHeader() = withEditor("create or alter procedure calc (a integer, b integer) as begin end ; declare function calc (x integer) returns integer as begin end", { it.localRoutines = { listOf("CALC" to "Локальная функция (x, y)") } }) { editor, flush ->
        val hint = editor.paramHint!!
        hint.requireFocus = false
        fun caretTo(offset: Int) { javax.swing.SwingUtilities.invokeAndWait { editor.caretPosition = offset }; flush() }
        caretTo(editor.text.indexOf("a integer") + 2)
        assertTrue(!hint.visible, "заголовок CREATE PROCEDURE")
        caretTo(editor.text.indexOf("x integer") + 2)
        assertTrue(!hint.visible, "заголовок DECLARE FUNCTION")
    }

    @Test
    fun executeProcedureIsACallNotADeclaration() = withEditor("execute procedure calc ", { it.localRoutines = { listOf("CALC" to "Локальная процедура (x, y)") } }) { editor, flush ->
        type(editor, "(")
        flush()
        val hint = editor.paramHint!!
        assertTrue(hint.visible, "EXECUTE PROCEDURE имя (")
        assertTrue(hint.shownHtml.contains("CALC"), hint.shownHtml)
    }
}
