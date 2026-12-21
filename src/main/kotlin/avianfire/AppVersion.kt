package avianfire

/** Версия приложения: задаётся в `build.gradle.kts` (`version`), туда же её берёт jpackage; там же при сборке записывается её дата и время. */
object AppVersion {
    const val NAME = "AvianFire"

    /** Адрес для писем пользователей проекта (окно «О программе», `README`, поле Maintainer пакета `.deb` в `build.gradle.kts`). */
    const val CONTACT = "avianfire@mail.ru"

    private val properties: java.util.Properties = try {
        java.util.Properties().apply { AppVersion::class.java.getResourceAsStream("/avianfire-version.properties")?.use { load(it) } }
    } catch (e: Exception) {
        java.util.Properties()
    }

    val VERSION: String = properties.getProperty("version") ?: "dev"

    /** Дата, время и часовой пояс сборки (`2026-10-18 21:40 +03:00`, местное время машины, где собрано); «?» если неизвестно. */
    val BUILT: String = properties.getProperty("built") ?: "?"
}
