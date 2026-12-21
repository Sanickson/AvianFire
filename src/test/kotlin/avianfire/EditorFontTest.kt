package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EditorFontTest {
    @Test
    fun bundledFontIsAvailableAndUsedByDefault() {
        System.setProperty("java.awt.headless", "true")
        EditorFont.install()
        val font = EditorFont.create()
        assertEquals(EditorFont.BUNDLED, font.family)
        assertEquals(Settings().editorFontSize, font.size)
        assertTrue(EditorFont.monospacedFamilies().first() == EditorFont.BUNDLED)
    }

    @Test
    fun unknownFamilyFallsBackToBundled() {
        EditorFont.install()
        val saved = SettingsStore.current
        try {
            SettingsStore.apply(Settings(editorFontFamily = "No Such Font 123"))
            assertEquals(EditorFont.BUNDLED, EditorFont.create().family)
        } finally {
            SettingsStore.apply(saved)
        }
    }
}
