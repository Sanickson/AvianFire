package avianfire

import java.awt.Component
import java.io.File
import javax.swing.DefaultComboBoxModel
import javax.swing.JComboBox
import javax.swing.JList
import javax.swing.SwingUtilities
import javax.swing.event.PopupMenuEvent
import javax.swing.event.PopupMenuListener

/**
 * Выбор программы для открытия файлов выпадающим списком: «Встроенный редактор», «Программа ОС по умолчанию», затем выбранная
 * вручную программа (если есть) и «Выбрать вручную…». Последний пункт сразу открывает окно выбора; отказ возвращает прежнее значение.
 * Выбранная вручную программа помнится, пока не выбрана другая (она заменяет пункт), даже если сейчас выбран другой пункт; у неё в
 * списке есть крестик, который убирает её из списка. [choose] показывает окно выбора и отдаёт путь или `null`; [changed] получает
 * значение (пусто: встроенный редактор, `system`: программа ОС, иначе путь) и запомненную программу.
 */
class ProgramPicker(
    initial: String,
    remembered: String,
    private val choose: () -> String?,
    private val changed: (value: String, remembered: String) -> Unit,
) : JComboBox<ProgramPicker.Item>() {
    enum class Kind { BUILTIN, SYSTEM, CUSTOM, MANUAL }

    class Item(val kind: Kind, val text: String, val path: String = "") {
        override fun toString() = text
    }

    /** Текущее значение настройки. */
    var value: String = initial
        private set

    /** Запомненная вручную выбранная программа (пусто: нет). */
    var custom: String = remembered
        private set

    private var updating = false
    private var crossPressed = false

    init {
        // программа, выбранная до появления запоминания, становится запомненной
        if (value.isNotEmpty() && value != SYSTEM && value != custom) custom = value
        renderer = CrossRenderer()
        rebuild()
        addActionListener { picked(selectedItem as? Item) }
        addPopupMenuListener(object : PopupMenuListener {
            override fun popupMenuWillBecomeVisible(e: PopupMenuEvent) { crossPressed = false; watchPopup() }
            override fun popupMenuCanceled(e: PopupMenuEvent) { crossPressed = false }
            override fun popupMenuWillBecomeInvisible(e: PopupMenuEvent) {
                if (crossPressed) { crossPressed = false; SwingUtilities.invokeLater { removeCustom() } }
            }
        })
    }

    /** Строка списка; у выбранной вручную программы справа рисуется крестик (одна метка, без вложенных панелей). */
    private class CrossRenderer : javax.swing.DefaultListCellRenderer() {
        private var cross = false
        private var chosen = false

        override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, selected: Boolean, focused: Boolean): Component {
            super.getListCellRendererComponent(list, value, index, selected, focused)
            val item = value as? Item
            cross = item?.kind == Kind.CUSTOM && index >= 0
            chosen = selected
            toolTipText = if (cross) item?.path else null
            return this
        }

        override fun paintComponent(g: java.awt.Graphics) {
            super.paintComponent(g)
            if (!cross) return
            val g2 = g.create() as java.awt.Graphics2D
            try {
                g2.setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING, java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                g2.font = font
                g2.color = if (chosen) foreground else java.awt.Color.GRAY
                val fm = g2.fontMetrics
                val w = fm.stringWidth("✕")
                g2.drawString("✕", width - CROSS_WIDTH / 2 - w / 2, (height + fm.ascent - fm.descent) / 2)
            } finally { g2.dispose() }
        }
    }

    private fun watchPopup() {
        // getAccessibleContext(): поле accessibleContext до первого вызова пусто, а исключение здесь срывает показ списка
        val list = runCatching { (getAccessibleContext().getAccessibleChild(0) as? javax.swing.plaf.basic.ComboPopup)?.list }.getOrNull() ?: return
        if (list.getClientProperty(WATCHED) != null) return
        list.putClientProperty(WATCHED, true)
        list.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mousePressed(e: java.awt.event.MouseEvent) {
                val i = list.locationToIndex(e.point)
                val item = if (i >= 0) model.getElementAt(i) else null
                crossPressed = item?.kind == Kind.CUSTOM && e.x >= list.width - CROSS_WIDTH
            }
        })
    }

    private fun items(): List<Item> = buildList {
        add(Item(Kind.BUILTIN, t("settings.sftp.builtin")))
        add(Item(Kind.SYSTEM, t("settings.sftp.os")))
        if (custom.isNotEmpty()) add(Item(Kind.CUSTOM, displayName(custom), custom))
        add(Item(Kind.MANUAL, t("settings.sftp.manual")))
    }

    /** Название программы в списке: имя файла или приложения, полный путь в подсказке. */
    private fun displayName(path: String): String = path.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\').ifEmpty { path }

    private fun rebuild() {
        updating = true
        try {
            val list = items()
            setModel(DefaultComboBoxModel(list.toTypedArray()))
            val current = when {
                value.isEmpty() -> Kind.BUILTIN
                value == SYSTEM -> Kind.SYSTEM
                else -> Kind.CUSTOM
            }
            selectedItem = list.firstOrNull { it.kind == current } ?: list.first()
            toolTipText = if (value.isNotEmpty() && value != SYSTEM) value else null
        } finally { updating = false }
    }

    /** Выбран пункт списка (вызывается и тестами). */
    internal fun picked(item: Item?) {
        if (updating || item == null || crossPressed) return
        when (item.kind) {
            Kind.BUILTIN -> set("")
            Kind.SYSTEM -> set(SYSTEM)
            Kind.CUSTOM -> set(custom)
            // окно выбора открывается, когда список уже закрылся
            Kind.MANUAL -> SwingUtilities.invokeLater { manual() }
        }
    }

    /** «Выбрать вручную…»: окно выбора, при отказе возвращается прежнее значение. */
    internal fun manual() {
        val path = choose()?.trim().orEmpty()
        if (path.isEmpty()) { rebuild(); return }
        custom = path
        set(path)
    }

    /** Крестик у выбранной вручную программы: убирает её из списка (если она была выбрана, остаётся встроенный редактор). */
    internal fun removeCustom() {
        if (custom.isEmpty()) return
        if (value == custom) value = ""
        custom = ""
        rebuild()
        changed(value, custom)
    }

    private fun set(v: String) {
        value = v
        rebuild()
        changed(value, custom)
    }

    companion object {
        const val SYSTEM = "system"
        private const val WATCHED = "avianfire.programPicker.watched"
        private const val CROSS_WIDTH = 30
    }
}
