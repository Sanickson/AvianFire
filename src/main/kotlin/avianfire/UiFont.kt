package avianfire

import java.awt.Font
import java.awt.GraphicsEnvironment
import javax.swing.UIManager

/**
 * Шрифт интерфейса (всё, кроме редакторов кода). По умолчанию встроенный AvianFire Sans (переименованный Roboto, Apache-2.0; tools/make-avianfire-sans.py): на всех ОС одинаков, поэтому вид окон можно проверять
 * один раз. Системный шрифт ОС или любое другое семейство выбирается в настройках и действует после перезапуска.
 */
object UiFont {
    const val BUNDLED = "AvianFire Sans"

    /** Значение настройки «системный шрифт ОС». */
    const val SYSTEM = ""
    const val MIN_SIZE = 10
    const val MAX_SIZE = 20

    /** Задаёт шрифт по умолчанию внешнего вида; вызывается один раз при запуске, до `FlatLightLaf.setup()`. */
    fun install() {
        EmbeddedFonts.register("avianfire-sans", "AvianFireSans")
        val settings = SettingsStore.current
        if (settings.uiFontFamily == SYSTEM) return
        UIManager.put("defaultFont", create(settings.uiFontFamily, settings.uiFontSize))
    }

    /** Шрифт по настройкам; если семейства нет в системе (например, настройки с другого компьютера), встроенный. */
    fun create(familyName: String, fontSize: Int): Font {
        val size = fontSize.coerceIn(MIN_SIZE, MAX_SIZE)
        for (family in listOf(familyName, BUNDLED)) {
            val font = Font(family, Font.PLAIN, size)
            if (font.family.equals(family, ignoreCase = true)) return font
        }
        return Font(Font.SANS_SERIF, Font.PLAIN, size)
    }

    /** Семейство, которое действительно будет использовано: сохранённого в системе нет (прежний Roboto, настройки с другого компьютера), тогда встроенное. */
    fun effectiveFamily(familyName: String): String =
        if (familyName == SYSTEM || Font(familyName, Font.PLAIN, 12).family.equals(familyName, ignoreCase = true)) familyName else BUNDLED

    /** Все семейства системы, кроме встроенного (он в списке первым). */
    fun systemFamilies(): List<String> =
        GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.filter { !it.equals(BUNDLED, ignoreCase = true) && !it.startsWith(".") }
}
