package avianfire

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Чем поднимать VPN L2TP: [AUTO] берёт vpn2port, если он есть, иначе Docker. */
enum class VpnEngine { AUTO, VPN2PORT, DOCKER }

/**
 * Поиск программ для VPN L2TP на этом компьютере: `vpn2port` (своя утилита, docs/ssh/vpn.md) и `docker`. Путь, указанный пользователем,
 * важнее поиска. Все функции, кроме [engine] и [compareVersions], могут запускать процессы: не вызывать из потока интерфейса.
 */
object VpnTools {
    /** Страница, где скачать vpn2port. */
    const val DOWNLOAD = "https://github.com/Sanickson/vpn2port/releases"
    /** Старее не годится: в 0.1 на macOS консольной программы внутри `.app` не было. */
    const val MIN_VERSION = "0.1.3"

    /** [version] `null`: файл есть, но на `-version` не ответил как vpn2port. */
    class Vpn2port(val path: String, val version: String?) {
        val usable: Boolean get() = version != null && compareVersions(version, MIN_VERSION) >= 0
    }

    enum class DockerState { NOT_FOUND, STOPPED, RUNNING }

    class Docker(val path: String?, val state: DockerState)

    private val os = System.getProperty("os.name", "").lowercase()
    private val windows = os.startsWith("windows")

    val engine: VpnEngine get() = runCatching { VpnEngine.valueOf(SettingsStore.current.vpnEngine) }.getOrDefault(VpnEngine.AUTO)

    /** Приложение, запущенное не из терминала, не видит в PATH каталогов Homebrew: они добавлены. */
    private fun dirs(): List<String> =
        System.getenv("PATH").orEmpty().split(File.pathSeparator) + listOf("/opt/homebrew/bin", "/usr/local/bin", "/usr/bin")

    private fun search(name: String): String? {
        val file = if (windows) "$name.exe" else name
        return dirs().asSequence().map { File(it, file) }.firstOrNull { it.isFile && it.canExecute() }?.absolutePath
    }

    /** Выбранный на macOS пакет `.app` это папка: программа лежит внутри. */
    fun resolve(chosen: File): File =
        if (chosen.isDirectory && chosen.name.endsWith(".app")) File(chosen, "Contents/MacOS/vpn2port") else chosen

    fun dockerPath(): String? = SettingsStore.current.dockerPath.ifBlank { null } ?: search("docker")

    fun vpn2portPath(): String? {
        SettingsStore.current.vpn2portPath.ifBlank { null }?.let { return it }
        val bundled = if ("mac" in os) {
            listOf("/Applications", System.getProperty("user.home") + "/Applications")
                .map { File("$it/vpn2port.app/Contents/MacOS/vpn2port") }.firstOrNull { it.isFile && it.canExecute() }?.absolutePath
        } else null
        return bundled ?: search("vpn2port")
    }

    fun vpn2port(): Vpn2port? {
        val path = vpn2portPath() ?: return null
        val answer = output(listOf(path, "-version"), 5)?.takeIf { it.first == 0 }?.second?.trim()
        return Vpn2port(path, answer?.takeIf { it.startsWith("vpn2port ") }?.removePrefix("vpn2port ")?.trim())
    }

    fun docker(): Docker {
        val path = dockerPath()?.takeIf { File(it).canExecute() } ?: return Docker(dockerPath(), DockerState.NOT_FOUND)
        val running = output(listOf(path, "info"), 15)?.first == 0
        return Docker(path, if (running) DockerState.RUNNING else DockerState.STOPPED)
    }

    /** Числа по частям; пометка `-dev` не учитывается, непонятная часть считается нулём. */
    fun compareVersions(a: String, b: String): Int {
        fun parts(v: String) = v.removeSuffix("-dev").split('.').map { it.toIntOrNull() ?: 0 }
        val x = parts(a); val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 }.compareTo(y.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return 0
    }

    /** Код возврата и вывод; `null`, если не запустилась или не уложилась в [seconds]. */
    private fun output(command: List<String>, seconds: Long): Pair<Int, String>? = runCatching {
        val p = ProcessBuilder(command).redirectErrorStream(true).start()
        val out = StringBuffer()
        val reader = thread(isDaemon = true) { runCatching { p.inputStream.bufferedReader().forEachLine { out.append(it).append('\n') } } }
        runCatching { p.outputStream.close() }
        if (!p.waitFor(seconds, TimeUnit.SECONDS)) { p.destroyForcibly(); return null }
        reader.join(1000)
        p.exitValue() to out.toString()
    }.getOrNull()
}
