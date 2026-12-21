package avianfire

import java.util.Locale
import java.util.ResourceBundle

/** Строки интерфейса из `i18n/messages*.properties`. Базовый файл русский, `_en` английский. */
object I18n {
    val languages = listOf("ru" to "Русский", "en" to "English")

    private var bundle: ResourceBundle = load("ru")

    /** Язык интерфейса (`ru` или `en`); задаётся при запуске. */
    var lang: String = "ru"
        private set

    private fun load(lang: String): ResourceBundle = ResourceBundle.getBundle(
        "i18n.messages",
        Locale.forLanguageTag(lang),
        ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_PROPERTIES),
    )

    /** Вызывать до создания окон: язык меняется только после перезапуска. */
    fun init(lang: String) {
        Locale.setDefault(Locale.forLanguageTag(lang)) // стандартные кнопки диалогов Swing
        bundle = load(lang)
        this.lang = lang
    }

    fun has(key: String): Boolean = bundle.containsKey(key)

    fun t(key: String, vararg args: Any?): String {
        var s = if (bundle.containsKey(key)) bundle.getString(key) else "!$key!"
        args.forEachIndexed { i, a -> s = s.replace("{$i}", a.toString()) }
        return s
    }
}

fun t(key: String, vararg args: Any?): String = I18n.t(key, *args)
