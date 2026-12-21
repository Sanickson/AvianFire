package avianfire

import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertTrue

class TabNoticesLayerTest {
    /** Пока плашка на экране, слой окна должен рисовать перекрывающиеся компоненты по порядку слоёв: иначе перерисовка кнопки под плашкой затирает её. */
    @Test fun layeredPaneKnowsAboutTheOverlappingNotice() {
        if (java.awt.GraphicsEnvironment.isHeadless()) return println("TabNoticesLayerTest skipped: headless")
        I18n.init("ru")
        SettingsStore.load()
        val frame = javax.swing.JFrame()
        lateinit var panel: javax.swing.JPanel
        lateinit var notices: TabNotices
        SwingUtilities.invokeAndWait {
            panel = javax.swing.JPanel().apply { preferredSize = java.awt.Dimension(400, 200) }
            frame.contentPane.add(panel)
            frame.pack(); frame.isVisible = true
            notices = TabNotices(panel)
        }
        try {
            SwingUtilities.invokeAndWait { notices.success("Скомпилировано", always = true) }
            SwingUtilities.invokeAndWait { }
            var optimized = true
            SwingUtilities.invokeAndWait { optimized = frame.rootPane.layeredPane.isOptimizedDrawingEnabled  }
            assertTrue(!optimized, "слой окна с плашкой не должен считать, что перекрытий нет")
        } finally {
            SwingUtilities.invokeAndWait { frame.dispose() }
        }
    }
}
