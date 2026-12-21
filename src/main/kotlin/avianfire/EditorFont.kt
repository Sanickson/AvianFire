package avianfire

import java.awt.Font
import java.awt.GraphicsEnvironment

/**
 * Шрифт редакторов кода: встроенный AvianFire Mono (производная от Hack: шаг знака 8 px при размере 14 и утолщённые контуры, как у Menlo; сборка: tools/make-avianfire-mono.py); остальные шрифты системные;
 * семейство и размер задаются в настройках.
 */
object EditorFont {
    const val BUNDLED = "AvianFire Mono"

    /** Шрифт номеров строк: тот же, но мельче текста (около 70 %, не меньше 6), чтобы не спорили с кодом. */
    fun gutter(font: java.awt.Font): java.awt.Font = font.deriveFont(maxOf(6f, Math.round(font.size2D * 0.7f).toFloat()))

    const val MIN_SIZE = 8
    const val MAX_SIZE = 40

    /** Регистрирует встроенный шрифт; вызывается один раз при запуске. */
    fun install() = EmbeddedFonts.register("avianfire-mono", "AvianFireMono")

    /** Шрифт по настройкам; если семейства нет в системе (например, настройки с другого компьютера), встроенный. */
    fun create(
        familyName: String = SettingsStore.current.editorFontFamily,
        fontSize: Int = SettingsStore.current.editorFontSize,
    ): Font {
        val size = fontSize.coerceIn(MIN_SIZE, MAX_SIZE)
        for (family in listOf(familyName, BUNDLED)) {
            val font = Font(family, Font.PLAIN, size)
            if (font.family.equals(family, ignoreCase = true)) return font
        }
        return Font(Font.MONOSPACED, Font.PLAIN, size)
    }

    /** Символьные шрифты и эмодзи: ширина у них одинаковая, но кода в них не прочитать. */
    private val symbolic = Regex("dings|symbol|emoji|icons?\\b|awesome|marlett|math|music|braille|wingding|webding|ornament|cursive|script|barcode|\\bocr", RegexOption.IGNORE_CASE)

    /** Текст, который должен читаться: латиница, цифры, кириллица (без неё скрипты и комментарии у команды превращаются в квадраты). */
    private const val SAMPLE = "AaZz09ЖжЯя_(){}[];:,.<>=+-*/\\'\""

    /**
     * Моноширинные семейства системы, пригодные для кода: у всех знаков образца одна ширина, есть латиница, цифры и кириллица, имя не
     * символьное. Встроенные первыми.
     */
    fun monospacedFamilies(): List<String> {
        val names = GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames
        val g = java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_RGB).createGraphics()
        val mono = try {
            names.filter { name ->
                !symbolic.containsMatchIn(name) && runCatching {
                    val font = Font(name, Font.PLAIN, 12)
                    val metrics = g.getFontMetrics(font)
                    val width = metrics.charWidth('i')
                    width > 0 && font.family.equals(name, ignoreCase = true) &&
                        SAMPLE.all { font.canDisplay(it) } &&
                        "iWmlI0.,; ".all { metrics.charWidth(it) == width } && SAMPLE.all { metrics.charWidth(it) == width }
                }.getOrDefault(false)
            }
        } finally { g.dispose() }
        return (listOf(BUNDLED) + mono).distinct()
    }
}
