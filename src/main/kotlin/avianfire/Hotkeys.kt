package avianfire

import java.awt.Component
import java.awt.Dimension
import java.awt.Toolkit
import java.awt.event.InputEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextField
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.ToolTipManager
import java.awt.BorderLayout
import java.awt.FlowLayout

/**
 * Действия с горячими клавишами. Сочетания по умолчанию (Mod = Cmd на macOS, Ctrl на остальных ОС) можно
 * переопределить в настройках; список для пользователя в `readme/HOTKEYS.md`.
 */
enum class HotkeyAction(val key: Int, val shift: Boolean = false, val useMod: Boolean = true, val alt: Boolean = false) {
    RUN_COMPILE(KeyEvent.VK_ENTER),
    RUN_ROUTINE(KeyEvent.VK_F9, useMod = false),
    RUN_FETCH(KeyEvent.VK_F9, shift = true, useMod = false),
    RUN_ALL(KeyEvent.VK_F9, shift = true),
    STOP(KeyEvent.VK_PERIOD),
    DEBUG_INTO(KeyEvent.VK_F7, useMod = false),
    DEBUG_OVER(KeyEvent.VK_F8, useMod = false),
    DEBUG_TO_CURSOR(KeyEvent.VK_F4, useMod = false),
    DEBUG_SKIP(KeyEvent.VK_F6, useMod = false),
    DEBUG_BREAKPOINT(KeyEvent.VK_F8),
    REFRESH(KeyEvent.VK_F5, useMod = false),
    TAB_TEXT(KeyEvent.VK_E, alt = true),
    TAB_RESULTS(KeyEvent.VK_R, alt = true),
    TAB_HISTORY(KeyEvent.VK_S, alt = true),
    TAB_ANALYSIS(KeyEvent.VK_N, alt = true),
    TAB_DETAILS(KeyEvent.VK_T, alt = true),
    TAB_PLAN(KeyEvent.VK_P, alt = true),
    TAB_DEPENDENCIES(KeyEvent.VK_Z, alt = true),
    TAB_DESCRIPTION(KeyEvent.VK_I, alt = true),
    TAB_GRANTS(KeyEvent.VK_G, alt = true),
    INNER_NEXT(KeyEvent.VK_RIGHT, alt = true),
    INNER_PREV(KeyEvent.VK_LEFT, alt = true),
    GOTO_LINE(KeyEvent.VK_L),
    FORMAT(KeyEvent.VK_L, alt = true),
    DUPLICATE(KeyEvent.VK_D),
    COMPLETE(KeyEvent.VK_SPACE, shift = true),
    COMMIT(KeyEvent.VK_K),
    ROLLBACK(KeyEvent.VK_K, shift = true),
    NEW_EDITOR(KeyEvent.VK_T),
    NEW_SCRIPT(KeyEvent.VK_T, shift = true),
    CLOSE_TAB(KeyEvent.VK_W),
    NEXT_TAB(KeyEvent.VK_CLOSE_BRACKET, shift = true),
    PREV_TAB(KeyEvent.VK_OPEN_BRACKET, shift = true),
    SHOW_DATABASES(KeyEvent.VK_D, shift = true),
    CLOSE_DATABASE(KeyEvent.VK_W, shift = true),
    PREV_PROJECT(KeyEvent.VK_B, alt = true),
    OPEN_FILE(KeyEvent.VK_O),
    SAVE(KeyEvent.VK_S),
    SAVE_AS(KeyEvent.VK_S, shift = true),
    FOCUS_TREE(KeyEvent.VK_1),
    FOCUS_FILTER(KeyEvent.VK_F, shift = true),
    FIND(KeyEvent.VK_F),
    FIND_NEXT(KeyEvent.VK_G),
    FIND_PREV(KeyEvent.VK_G, shift = true),
    REPLACE(KeyEvent.VK_R),

    // действия в таблицах (работают, когда фокус в таблице)
    ITEM_ADD(KeyEvent.VK_A, alt = true),
    ITEM_EDIT(KeyEvent.VK_E),
    ITEM_DELETE(KeyEvent.VK_DELETE, useMod = false),
    SET_NULL(KeyEvent.VK_N, shift = true),
    ITEM_UP(KeyEvent.VK_UP, alt = true),
    ITEM_DOWN(KeyEvent.VK_DOWN, alt = true),
    FIT_COLUMNS(KeyEvent.VK_0);

    val title: String get() = t("hotkey.${name.lowercase()}")
}

object Hotkeys {
    val isMac: Boolean = System.getProperty("os.name").lowercase().contains("mac")

    private val modMask: Int = try {
        Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx
    } catch (_: Exception) {
        if (isMac) InputEvent.META_DOWN_MASK else InputEvent.CTRL_DOWN_MASK
    }

    fun default(a: HotkeyAction): KeyStroke =
        KeyStroke.getKeyStroke(a.key, (if (a.useMod) modMask else 0) or (if (a.shift) InputEvent.SHIFT_DOWN_MASK else 0) or (if (a.alt) InputEvent.ALT_DOWN_MASK else 0))

    fun stroke(a: HotkeyAction, overrides: Map<String, String> = SettingsStore.current.hotkeys): KeyStroke =
        overrides[a.name]?.let { decode(it) } ?: default(a)

    /** `mod+shift+75`: модификаторы словами и код клавиши; не зависит от ОС. */
    fun encode(s: KeyStroke): String {
        val m = s.modifiers
        val parts = ArrayList<String>()
        if (m and modMask != 0) parts += "mod"
        if (isMac && modMask != InputEvent.CTRL_DOWN_MASK && m and InputEvent.CTRL_DOWN_MASK != 0) parts += "ctrl"
        if (m and InputEvent.ALT_DOWN_MASK != 0) parts += "alt"
        if (m and InputEvent.SHIFT_DOWN_MASK != 0) parts += "shift"
        parts += s.keyCode.toString()
        return parts.joinToString("+")
    }

    fun decode(text: String): KeyStroke? {
        val parts = text.split('+')
        val code = parts.lastOrNull()?.toIntOrNull() ?: return null
        var mask = 0
        parts.dropLast(1).forEach {
            when (it) {
                "mod" -> mask = mask or modMask
                "ctrl" -> mask = mask or InputEvent.CTRL_DOWN_MASK
                "alt" -> mask = mask or InputEvent.ALT_DOWN_MASK
                "shift" -> mask = mask or InputEvent.SHIFT_DOWN_MASK
            }
        }
        return KeyStroke.getKeyStroke(code, mask)
    }

    private fun keyName(code: Int): String = when (code) {
        KeyEvent.VK_ENTER -> if (isMac) "↵" else "Enter"
        KeyEvent.VK_SPACE -> t("key.space")
        KeyEvent.VK_PERIOD -> "."
        KeyEvent.VK_COMMA -> ","
        KeyEvent.VK_CLOSE_BRACKET -> "]"
        KeyEvent.VK_OPEN_BRACKET -> "["
        KeyEvent.VK_ESCAPE -> "Esc"
        // Java на macOS отдаёт ⇞ и ⇟, их нет ни в шрифте интерфейса, ни в открытых шрифтах, из которых он дополнен
        KeyEvent.VK_PAGE_UP -> "PgUp"
        KeyEvent.VK_PAGE_DOWN -> "PgDn"
        else -> KeyEvent.getKeyText(code)
    }

    /** Для показа: на macOS символы ⌃⌥⇧⌘, иначе `Ctrl+Alt+Shift+Клавиша`. */
    fun display(s: KeyStroke): String {
        val m = s.modifiers
        val mod = m and modMask != 0
        val ctrl = m and InputEvent.CTRL_DOWN_MASK != 0 && !(mod && modMask == InputEvent.CTRL_DOWN_MASK)
        val alt = m and InputEvent.ALT_DOWN_MASK != 0
        val shift = m and InputEvent.SHIFT_DOWN_MASK != 0
        return if (isMac) {
            (if (ctrl) "⌃" else "") + (if (alt) "⌥" else "") + (if (shift) "⇧" else "") + (if (mod) "⌘" else "") + keyName(s.keyCode)
        } else {
            listOfNotNull(if (mod || ctrl) "Ctrl" else null, if (alt) "Alt" else null, if (shift) "Shift" else null, keyName(s.keyCode)).joinToString("+")
        }
    }

    fun display(a: HotkeyAction): String = display(stroke(a))

    /** Сочетание для HTML-подсказки (символы клавиш macOS есть в самом шрифте AvianFire Sans). */
    fun html(text: String): String = text.replace("&", "&amp;").replace("<", "&lt;")

    /** Запасное сочетание удаления на macOS: Cmd+Backspace (клавиши Delete там нет). */
    fun isDeleteAlias(s: KeyStroke) = s.keyCode == KeyEvent.VK_BACK_SPACE && s.modifiers == modMask

    /** Другое действие с таким же сочетанием (с учётом переопределений). */
    fun conflict(a: HotkeyAction, s: KeyStroke, overrides: Map<String, String>): HotkeyAction? =
        HotkeyAction.values().firstOrNull { it != a && stroke(it, overrides) == s }

    /** Окно «нажмите сочетание»; возвращает нажатое сочетание или null при отмене. */
    fun capture(owner: Component?, title: String, current: KeyStroke): KeyStroke? {
        var result: KeyStroke? = null
        val window = owner?.let { SwingUtilities.getWindowAncestor(it) ?: it as? java.awt.Window }
        val dialog = JDialog(Ui.modalOwner(window), title, java.awt.Dialog.ModalityType.APPLICATION_MODAL)
        val field = JTextField(display(current), 18).apply {
            isEditable = false
            horizontalAlignment = JTextField.CENTER
            focusTraversalKeysEnabled = false
            font = font.deriveFont(16f)
        }
        var pending: KeyStroke? = null
        field.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                val code = e.keyCode
                if (code in setOf(KeyEvent.VK_SHIFT, KeyEvent.VK_CONTROL, KeyEvent.VK_ALT, KeyEvent.VK_META, KeyEvent.VK_ALT_GRAPH, KeyEvent.VK_UNDEFINED)) return
                val stroke = KeyStroke.getKeyStroke(code, e.modifiersEx and (InputEvent.CTRL_DOWN_MASK or InputEvent.ALT_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK or InputEvent.META_DOWN_MASK))
                pending = stroke
                field.text = display(stroke)
                e.consume()
            }
        })
        val ok = JButton(t("common.ok")).apply { addActionListener { result = pending; dialog.dispose() } }
        val cancel = JButton(t("common.cancel")).apply { addActionListener { dialog.dispose() } }
        dialog.contentPane.layout = BorderLayout(0, 8)
        dialog.contentPane.add(JLabel(t("hotkey.pressNew")).apply { border = BorderFactory.createEmptyBorder(12, 14, 0, 14) }, BorderLayout.NORTH)
        dialog.contentPane.add(JPanel(FlowLayout()).apply { add(field) }, BorderLayout.CENTER)
        dialog.contentPane.add(JPanel(FlowLayout(FlowLayout.RIGHT)).apply { add(ok); add(cancel) }, BorderLayout.SOUTH)
        dialog.size = Dimension(380, 170)
        dialog.setLocationRelativeTo(owner)
        dialog.isVisible = true
        return result
    }
}

/** Кнопка, у которой в подсказке после названия показаны горячие клавиши действия (в скобках). */
class HotButton(text: String, private val action: HotkeyAction?, var tipName: String? = null) : JButton(text) {
    /** Пояснение под названием в подсказке (чем это действие отличается от соседних). */
    var tipDetail: String? = null

    init {
        ToolTipManager.sharedInstance().registerComponent(this)
        Ui.iconFor(text)?.let { icon = it; iconTextGap = 6 }
    }

    override fun getToolTipText(): String {
        val name = tipName ?: text.replace(Regex("^[^\\p{L}\\p{N}]+"), "").trim()
        return tipHtml(name, action?.let { Hotkeys.html(Hotkeys.display(it)) }, tipDetail)
    }

    companion object {
        /**
         * Подсказка кнопки: жирное название, в скобках клавиши, под ним пояснение (одна форма для всех кнопок панелей инструментов).
         * Без клавиш и пояснения просто название обычным шрифтом, как у остальных подсказок.
         */
        fun tipHtml(name: String, keys: String?, detail: String?): String {
            fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")
            if (keys == null && detail == null) return name
            val title = "<b>${esc(name)}</b>" + (keys?.let { " ($it)" } ?: "")
            val d = detail ?: return "<html>$title</html>"
            return "<html>$title<br><div style='width:280px'>${esc(d)}</div></html>"
        }
    }
}
