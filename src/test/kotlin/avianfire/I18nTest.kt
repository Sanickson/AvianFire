package avianfire

import java.util.Properties
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class I18nTest {
    private fun keys(resource: String): Set<String> {
        val p = Properties()
        javaClass.getResourceAsStream(resource)!!.reader(Charsets.UTF_8).use { p.load(it) }
        return p.keys.map { it.toString() }.toSet()
    }

    @AfterTest
    fun restore() = I18n.init("ru")

    @Test
    fun bundlesHaveSameKeys() {
        assertEquals(keys("/i18n/messages.properties"), keys("/i18n/messages_en.properties"))
    }

    @Test
    fun languageSwitch() {
        I18n.init("ru")
        val ru = t("menu.file")
        I18n.init("en")
        val en = t("menu.file")
        assertNotEquals(ru, en)
        assertEquals("File", en)
        assertEquals("Delete folder \"x\" with everything inside (databases: 2)?", t("explorer.delete.folder", "x", 2))
    }
}
