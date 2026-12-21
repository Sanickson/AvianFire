package avianfire

import java.awt.event.KeyEvent
import javax.swing.JFrame
import javax.swing.JMenu
import javax.swing.JMenuBar
import javax.swing.JMenuItem
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTable
import javax.swing.JTextArea
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertTrue

class FunctionKeysTest {
    /** F6 («Пропустить оператор») не должна перехватываться стандартными привязками SplitPane и Table. */
    @Test
    fun f6IsFreedFromSplitPaneAndTable() {
        freeDebuggerKeys()
        val f6 = KeyStroke.getKeyStroke(KeyEvent.VK_F6, 0)
        for (name in listOf("SplitPane.ancestorInputMap", "Table.ancestorInputMap")) {
            val map = javax.swing.UIManager.get(name) as? javax.swing.InputMap ?: continue
            assertTrue(map.get(f6) == null, "$name still binds F6")
        }
    }

    /** F8 («Шаг через») должна доходить до пункта меню, даже когда фокус внутри разделителя панелей или таблицы. */
    @Test
    fun f8ReachesMenuThroughSplitPaneAndTable() {
        if (java.awt.GraphicsEnvironment.isHeadless()) return println("FunctionKeysTest skipped: headless")
        freeDebuggerKeys()
        var hits = 0
        var text: JTextArea? = null
        var table: JTable? = null
        var frame: JFrame? = null
        SwingUtilities.invokeAndWait {
            text = JTextArea()
            table = JTable(2, 2)
            val inner = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, JScrollPane(text), JScrollPane(table))
            frame = JFrame().apply {
                jMenuBar = JMenuBar().apply { add(JMenu("m").apply { add(JMenuItem("over").apply { accelerator = KeyStroke.getKeyStroke(KeyEvent.VK_F8, 0); addActionListener { hits++ } }) }) }
                contentPane.add(JSplitPane(JSplitPane.VERTICAL_SPLIT, inner, JTextArea()))
                setSize(600, 400); setLocation(-3000, 0); isVisible = true
            }
        }
        try {
            for (c in listOf(text!!, table!!)) {
                val before = hits
                SwingUtilities.invokeAndWait { c.dispatchEvent(KeyEvent(c, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), 0, KeyEvent.VK_F8, KeyEvent.CHAR_UNDEFINED)) }
                assertTrue(hits > before, "F8 did not reach the menu from ${c.javaClass.simpleName}")
            }
        } finally {
            SwingUtilities.invokeAndWait { frame!!.dispose() }
        }
    }
}
