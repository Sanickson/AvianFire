package avianfire

import java.io.File

/** Где программа `vpn2port` и её сокет. Путь, указанный пользователем, важнее поиска. */
object VpnTools {
    /** Страница, где скачать vpn2port. Нужна версия 1.0 или новее: с неё есть сокет для других программ. */
    const val DOWNLOAD = "https://github.com/Sanickson/vpn2port/releases"
    /** Описание программы (README репозитория). */
    const val ABOUT = "https://github.com/Sanickson/vpn2port#readme"
    const val MIN_VERSION = "1.0"

    /** Найденная программа; [version] `null`, если узнать её не удалось. */
    class Program(val path: String, val version: String?)

    private val os = System.getProperty("os.name", "").lowercase()
    private val windows = os.startsWith("windows")
    private val mac = "mac" in os
    private val home = System.getProperty("user.home")

    /** Приложение, запущенное не из терминала, не видит в PATH каталогов Homebrew: они добавлены. */
    private fun search(name: String): String? {
        val file = if (windows) "$name.exe" else name
        val dirs = System.getenv("PATH").orEmpty().split(File.pathSeparator) + listOf("/opt/homebrew/bin", "/usr/local/bin", "/usr/bin")
        return dirs.asSequence().map { File(it, file) }.firstOrNull { it.isFile && it.canExecute() }?.absolutePath
    }

    /** Программа с окном: на macOS пакет `.app`, иначе исполняемый файл `vpn2port-app`. */
    fun vpn2portPath(): String? {
        SettingsStore.current.vpn2portPath.ifBlank { null }?.let { return command(it) }
        return defaultPath()
    }

    /** Введённое пользователем: путь или имя команды, которая ищется в PATH. */
    fun command(typed: String): String {
        val text = typed.trim().let { if (it.startsWith("~/")) home + it.drop(1) else it }
        val app = appOf(File(text)).path
        return if ('/' in text || '\\' in text) app else search(app) ?: app
    }

    /** Где программа найдётся сама, когда путь не указан. */
    fun defaultPath(): String? {
        val bundled = if (mac) listOf("/Applications", "$home/Applications").map { File("$it/vpn2port.app") }.firstOrNull { it.isDirectory }?.path else null
        return bundled ?: search("vpn2port-app")
    }

    /** Любой выбранный файл vpn2port приводится к программе с окном: прежняя настройка указывала на консольную внутри `.app`. */
    fun appOf(chosen: File): File {
        generateSequence(chosen) { it.parentFile }.firstOrNull { it.name.endsWith(".app") }?.let { return it }
        val console = chosen.name == "vpn2port" || chosen.name == "vpn2port.exe"
        return if (console) File(chosen.parentFile, chosen.name.replace("vpn2port", "vpn2port-app")) else chosen
    }

    /** Ищет программу и спрашивает версию у консольной, лежащей рядом. Запускает процесс: не из потока интерфейса. */
    fun program(): Program? {
        val path = vpn2portPath()?.takeIf { File(it).exists() } ?: return null
        val app = File(path)
        val console = if (app.isDirectory) File(app, "Contents/MacOS/vpn2port") else File(app.parentFile, app.name.replace("vpn2port-app", "vpn2port"))
        val version = runCatching {
            val p = ProcessBuilder(console.path, "-version").redirectErrorStream(true).start()
            if (!p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) { p.destroyForcibly(); null }
            else p.inputStream.bufferedReader().readText().trim().takeIf { it.startsWith("vpn2port ") }?.removePrefix("vpn2port ")
        }.getOrNull()
        return Program(path, version)
    }

    /** Старее [MIN_VERSION]; пометка `-dev` не учитывается. */
    fun tooOld(version: String): Boolean {
        val parts = version.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val min = MIN_VERSION.split('.').map { it.toInt() }
        for (i in 0 until maxOf(parts.size, min.size)) {
            val d = parts.getOrElse(i) { 0 }.compareTo(min.getOrElse(i) { 0 })
            if (d != 0) return d < 0
        }
        return false
    }

    /** Сокет для программ в папке настроек vpn2port. */
    fun appSocket(): java.nio.file.Path {
        val dir = when {
            mac -> File("$home/Library/Application Support")
            windows -> File(System.getenv("APPDATA") ?: "$home/AppData/Roaming")
            else -> File(System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() } ?: "$home/.config")
        }
        return File(dir, "vpn2port/api.sock").toPath()
    }

    /** Запускает программу без окна: так запущенная, она сама выходит, оставшись без дела. */
    fun launchApp() {
        val path = vpn2portPath() ?: throw IllegalStateException(t("vpn.err.noVpn2port"))
        val command = if (path.endsWith(".app")) listOf("open", "-a", path, "--args", "--for-client") else listOf(path, "--for-client")
        ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    }
}
