package avianfire

import java.awt.Font
import java.awt.GraphicsEnvironment

/** Шрифты, лежащие в ресурсах программы (`/fonts/<папка>/<имя>-<начертание>.ttf`). */
object EmbeddedFonts {
    private val styles = listOf("Regular", "Bold", "Italic", "BoldItalic")

    /** Регистрирует четыре начертания семейства; недостающие файлы пропускаются. */
    fun register(dir: String, baseName: String) {
        val env = GraphicsEnvironment.getLocalGraphicsEnvironment()
        styles.forEach { style ->
            runCatching {
                EmbeddedFonts::class.java.getResourceAsStream("/fonts/$dir/$baseName-$style.ttf")?.use { env.registerFont(Font.createFont(Font.TRUETYPE_FONT, it)) }
            }
        }
    }
}
