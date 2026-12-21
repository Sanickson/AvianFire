package avianfire

import javax.swing.JLabel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DbTabsTest {
    @Test fun tabsAreGroupedByDatabase() {
        I18n.init("ru")
        val tabs = DbTabs { _, _ -> }
        val a = DbEntry("A")
        val b = DbEntry("B")
        assertNull(tabs.activeEntry)
        val pa = tabs.paneFor(a)
        pa.addTab("one", JLabel("1")); pa.addTab("two", JLabel("2"))
        tabs.activate(a)
        val pb = tabs.paneFor(b)
        pb.addTab("three", JLabel("3"))
        tabs.activate(b)
        assertSame(pb, tabs.active)
        assertEquals(3, tabs.allTabs().size)
        tabs.activate(a)
        assertSame(pa, tabs.active)
        // закрыли последнюю вкладку базы A: она исчезает из переключателя, показывается B
        pa.removeAll()
        tabs.removeProject(a)
        assertSame(b, tabs.activeEntry)
        pb.removeAll()
        tabs.removeProject(b)
        assertNull(tabs.activeEntry)
        assertTrue(tabs.allTabs().isEmpty())
    }
}

/** Вкладки с заголовками отдельно от содержимого: выбор, удаление выбранной и порядок. */
class ProxyTabsTest {
    private fun shown(host: ContentHost) = host.components.firstOrNull { it.isVisible }

    @Test fun contentFollowsSelectionAndRemoval() {
        val host = ContentHost()
        val tabs = ProxyTabs(host)
        val a = JLabel("a"); val b = JLabel("b"); val c = JLabel("c")
        tabs.addTab("A", a); tabs.addTab("B", b); tabs.addTab("C", c)
        assertEquals(3, tabs.tabCount)
        assertSame(a, tabs.selectedComponent)
        assertSame(a, shown(host))
        tabs.selectedComponent = c
        assertSame(c, shown(host))
        // удалили выбранную последнюю: выбирается соседняя и показывается её содержимое
        tabs.removeTabAt(2)
        assertSame(b, tabs.selectedComponent)
        assertSame(b, shown(host))
        // удалили выбранную в середине
        tabs.selectedComponent = a
        tabs.removeTabAt(0)
        assertSame(b, tabs.selectedComponent)
        assertSame(b, shown(host))
        assertEquals(listOf<Any?>(b), (0 until tabs.tabCount).map { tabs.getComponentAt(it) })
        tabs.removeAll()
        assertEquals(0, tabs.tabCount)
    }
}

/** Строка заголовков вкладок снизу не должна быть выше, чем сверху (раньше при вкладках снизу она занимала около 120 px). */
class ProxyTabsHeightTest {
    private fun height(placement: Int): Int {
        com.formdev.flatlaf.FlatLightLaf.setup()
        val tabs = ProxyTabs(ContentHost())
        tabs.addTab("A", JLabel("a"))
        tabs.tabPlacement = placement
        tabs.fitHeightToTabs()
        return tabs.strip.preferredSize.height
    }

    @Test fun bottomStripIsAsLowAsTopStrip() {
        val top = height(javax.swing.JTabbedPane.TOP)
        val bottom = height(javax.swing.JTabbedPane.BOTTOM)
        assertTrue(bottom in (top - 3)..(top + 3), "top=$top bottom=$bottom")
    }
}
