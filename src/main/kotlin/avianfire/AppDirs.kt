package avianfire

import java.nio.file.Files
import java.nio.file.Path

/**
 * Папка настроек и данных приложения (настройки, реестр баз, рабочий стол, пароли, история запусков, дополнительные драйверы) в
 * принятом для ОС месте: macOS `~/Library/Application Support/AvianFire`, Windows `%APPDATA%\AvianFire`, Linux
 * `$XDG_CONFIG_HOME/avianfire` (по умолчанию `~/.config/avianfire`). Свойство `avianfire.dir` задаёт папку явно: так тесты не трогают
 * настоящие настройки. Приложение раньше называлось FBExpert: если папки с новым именем ещё нет, а со старым есть, она переносится целиком.
 */
object AppDirs {
    val dir: Path by lazy { locate() }

    fun file(name: String): Path = dir.resolve(name)

    private fun locate(): Path {
        System.getProperty("avianfire.dir")?.takeIf { it.isNotBlank() }?.let { return Path.of(it) }
        val home = System.getProperty("user.home")
        val os = System.getProperty("os.name", "").lowercase()
        val base = when {
            "mac" in os -> Path.of(home, "Library", "Application Support")
            "win" in os -> Path.of(System.getenv("APPDATA")?.takeIf { it.isNotBlank() } ?: Path.of(home, "AppData", "Roaming").toString())
            else -> Path.of(System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() } ?: Path.of(home, ".config").toString())
        }
        val unix = "mac" !in os && "win" !in os
        val current = base.resolve(if (unix) "avianfire" else "AvianFire")
        val old = base.resolve(if (unix) "fbexpert" else "FBExpert")
        if (!Files.exists(current) && Files.isDirectory(old)) {
            try {
                Files.move(old, current)
            } catch (e: Exception) {
                return old // не удалось перенести: работаем со старой папкой, ничего не теряем
            }
        }
        return current
    }
}
