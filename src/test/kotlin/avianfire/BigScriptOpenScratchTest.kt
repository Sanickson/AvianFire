package avianfire

import javax.swing.SwingUtilities
import kotlin.test.Test

class BigScriptOpenScratchTest {
    @Test fun measure() {
        if (System.getenv("AVF_BIG") == null) return
        I18n.init("ru")
        val sb = StringBuilder()
        for (i in 1..489096) sb.append("INSERT INTO Q_EXTERNAL_TEMP (ID, TABLEID, EXCHANGETASKID, INTERNALCODE, INTERNALID, EXTERNALCODE, EXTERNALID, EXTERNALLASTDATE, DELETED, QUEUEID, EXTERNALTYPE) VALUES (").append(i).append(", 25, 1, NULL, '11542', NULL, '1199f007-6425-4a67-bd82-242d4ae52b77', '2024-08-25 01:12:00', '0', 11542, 'ORDER');\n")
        val text = sb.toString()
        println("TEXT ${text.length / 1_000_000} MB")
        var tab: SqlTab? = null
        SwingUtilities.invokeAndWait { tab = ScriptTab(DbEntry("x"), { null }, { null }, { _, _ -> }, { }) }
        fun time(name: String, f: () -> Unit) { val t0 = System.nanoTime(); f(); println("$name ${(System.nanoTime() - t0) / 1_000_000} ms") }
        time("ending.apply") { DbEntry("x").ending.apply(text) }
        time("unify") { LineEnding.unify(text) }
        time("plain RSyntaxDocument.insertString (background)") {
            val d = org.fife.ui.rsyntaxtextarea.RSyntaxDocument(org.fife.ui.rsyntaxtextarea.SyntaxConstants.SYNTAX_STYLE_SQL)
            d.insertString(0, text, null)
        }
        time("plain RSyntaxTextArea.text= (EDT)") { SwingUtilities.invokeAndWait { org.fife.ui.rsyntaxtextarea.RSyntaxTextArea().also { it.syntaxEditingStyle = "text/sql" }.text = text } }
        println("editor class " + tab!!.editor.javaClass + " doc " + tab!!.editor.document.javaClass)
        val edt = java.util.concurrent.atomic.AtomicReference<Thread>()
        SwingUtilities.invokeAndWait { edt.set(Thread.currentThread()) }
        val counts = java.util.concurrent.ConcurrentHashMap<String, Int>()
        val deep = java.util.concurrent.ConcurrentHashMap<String, Int>()
        val sampler = Thread {
            while (!Thread.currentThread().isInterrupted) {
                try { Thread.sleep(50) } catch (e: InterruptedException) { break }
                val st = edt.get().stackTrace
                if (st.isEmpty()) continue
                counts.merge(st[0].toString(), 1, Int::plus)
                st.firstOrNull { it.className.startsWith("avianfire") }?.let { deep.merge(it.toString(), 1, Int::plus) }
                st.firstOrNull { it.className.contains("Listener") || it.className.contains("View") || it.className.contains("Fold") }?.let { deep.merge("L:" + it, 1, Int::plus) }
            }
        }.apply { isDaemon = true; start() }
        time("editor.text=") { SwingUtilities.invokeAndWait { tab!!.editor.text = text } }
        sampler.interrupt()
        println("TOP"); counts.entries.sortedByDescending { it.value }.take(8).forEach { println("  ${it.value} ${it.key}") }
        println("DEEP"); deep.entries.sortedByDescending { it.value }.take(10).forEach { println("  ${it.value} ${it.key}") }
        time("discard+caret") { SwingUtilities.invokeAndWait { tab!!.editor.discardAllEdits(); tab!!.editor.caretPosition = 0 } }
        time("idle flush") { Thread.sleep(500); SwingUtilities.invokeAndWait { } }
        time("idle flush 2") { SwingUtilities.invokeAndWait { } }
    }
}
