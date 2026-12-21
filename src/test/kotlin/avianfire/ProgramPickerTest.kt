package avianfire

import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ProgramPickerTest {
    @BeforeTest fun init() { I18n.init("ru") }

    private val log = ArrayList<Pair<String, String>>()
    private var chosen: String? = null

    private fun picker(value: String = "", custom: String = "") = ProgramPicker(value, custom, { chosen }) { v, c -> log += v to c }

    private fun ProgramPicker.titles() = (0 until model.size).map { model.getElementAt(it).text }
    private fun ProgramPicker.item(kind: ProgramPicker.Kind) = (0 until model.size).map { model.getElementAt(it) }.first { it.kind == kind }
    private fun ProgramPicker.selectedKind() = (selectedItem as ProgramPicker.Item).kind

    @Test fun threeItemsWithoutRememberedProgram() {
        val p = picker()
        assertEquals(listOf("Встроенный редактор", "Программа ОС по умолчанию", "Выбрать вручную…"), p.titles())
        assertEquals(ProgramPicker.Kind.BUILTIN, p.selectedKind())
    }

    @Test fun manualChoiceBecomesThirdItemAndManualMovesToFourth() {
        val p = picker()
        chosen = "/Applications/Visual Studio Code.app"
        p.manual()
        assertEquals(listOf("Встроенный редактор", "Программа ОС по умолчанию", "Visual Studio Code.app", "Выбрать вручную…"), p.titles())
        assertEquals(ProgramPicker.Kind.CUSTOM, p.selectedKind())
        assertEquals("/Applications/Visual Studio Code.app", p.value)
        assertEquals(listOf("/Applications/Visual Studio Code.app" to "/Applications/Visual Studio Code.app"), log)
    }

    @Test fun cancelledDialogRestoresPreviousValue() {
        val p = picker("system")
        chosen = null
        p.manual()
        assertEquals("system", p.value)
        assertEquals(ProgramPicker.Kind.SYSTEM, p.selectedKind())
        assertEquals(3, p.model.size)
        assertEquals(emptyList(), log)
    }

    @Test fun rememberedProgramSurvivesOtherSelections() {
        val p = picker("/usr/bin/code", "/usr/bin/code")
        p.picked(p.item(ProgramPicker.Kind.BUILTIN))
        assertEquals("", p.value)
        assertEquals("/usr/bin/code", p.custom)
        assertEquals(4, p.model.size)
        p.picked(p.item(ProgramPicker.Kind.SYSTEM))
        assertEquals("system", p.value)
        assertEquals("/usr/bin/code", log.last().second)
        p.picked(p.item(ProgramPicker.Kind.CUSTOM))
        assertEquals("/usr/bin/code", p.value)
    }

    @Test fun newManualChoiceReplacesTheThirdItem() {
        val p = picker("/usr/bin/code", "/usr/bin/code")
        chosen = "/usr/bin/vim"
        p.manual()
        assertEquals(4, p.model.size)
        assertEquals("vim", p.item(ProgramPicker.Kind.CUSTOM).text)
        assertEquals("/usr/bin/vim", p.custom)
        assertEquals("/usr/bin/vim", p.value)
    }

    @Test fun crossRemovesRememberedProgram() {
        val p = picker("/usr/bin/code", "/usr/bin/code")
        p.removeCustom()
        assertEquals("", p.value)
        assertEquals("", p.custom)
        assertEquals(3, p.model.size)
        assertEquals("" to "", log.last())
        // убрана невыбранная: текущее значение не меняется
        val q = picker("system", "/usr/bin/code")
        q.removeCustom()
        assertEquals("system", q.value)
        assertEquals(3, q.model.size)
    }

    @Test fun programSavedBeforeRememberingIsAdopted() {
        val p = picker("C:\\Program Files\\Notepad++\\notepad++.exe", "")
        assertEquals("C:\\Program Files\\Notepad++\\notepad++.exe", p.custom)
        assertEquals("notepad++.exe", p.item(ProgramPicker.Kind.CUSTOM).text)
        assertEquals(ProgramPicker.Kind.CUSTOM, p.selectedKind())
    }

    /** Список открывается в окне с настоящей темой, а нажатие на ✕ у выбранной вручную программы убирает её. */
    @Test fun popupOpensAndCrossClickRemovesProgram() {
        if (java.awt.GraphicsEnvironment.isHeadless()) return
        UiFont.install()
        com.formdev.flatlaf.FlatLightLaf.setup()
        val p = picker("system", "/usr/bin/code")
        val frame = javax.swing.JFrame().apply { contentPane.add(p); setSize(400, 200); setLocation(-4000, 0); isVisible = true }
        try {
            javax.swing.SwingUtilities.invokeAndWait { p.isPopupVisible = true }
            assertEquals(true, p.isPopupVisible, "список должен открыться")
            val list = (p.accessibleContext.getAccessibleChild(0) as javax.swing.plaf.basic.ComboPopup).list
            val index = (0 until p.model.size).first { p.model.getElementAt(it).kind == ProgramPicker.Kind.CUSTOM }
            val y = list.getCellBounds(index, index).let { it.y + it.height / 2 }
            // нажатие у правого края строки (на ✕), затем закрытие списка, как при отпускании кнопки мыши
            javax.swing.SwingUtilities.invokeAndWait {
                val e = java.awt.event.MouseEvent(list, java.awt.event.MouseEvent.MOUSE_PRESSED, System.currentTimeMillis(), 0, list.width - 8, y, 1, false)
                list.mouseListeners.forEach { it.mousePressed(e) }
                p.isPopupVisible = false
            }
            Thread.sleep(300)
            javax.swing.SwingUtilities.invokeAndWait { }
            assertEquals("", p.custom, "программа убрана из списка")
            assertEquals("system", p.value, "текущее значение не изменилось")
            assertEquals(3, p.model.size)
        } finally { frame.dispose() }
    }
}
