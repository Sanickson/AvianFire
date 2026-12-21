package avianfire

import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileLock
import java.nio.file.Files
import java.security.SecureRandom
import java.util.Base64
import javax.swing.SwingUtilities

/**
 * Один экземпляр приложения на папку настроек: два экземпляра делят туннели (фиксированный локальный порт) и перезаписывают
 * друг другу `databases.json`, `workspace.json` и `settings.json`.
 *
 * Первый экземпляр берёт блокировку файла `instance.lock` в папке настроек (ОС снимает её сама при любом завершении, в том числе
 * при падении) и слушает loopback-сокет; порт и случайный ключ лежат в `instance.port`. Повторный запуск находит блокировку занятой,
 * шлёт первому ключ и команду показать окно и завершается.
 *
 * Для отладки: переменная окружения `AVF_MULTI=1` или свойство `-Davianfire.multi=true` отключают проверку; экземпляр с другой
 * папкой настроек (`-Davianfire.dir=...`) от первого независим сам, у него своя блокировка.
 */
object SingleInstance {
    private var lock: FileLock? = null
    private var channelFile: RandomAccessFile? = null
    @Volatile private var onShow: (() -> Unit)? = null
    @Volatile private var showRequested = false

    private val disabled: Boolean
        get() = System.getenv("AVF_MULTI") == "1" || System.getProperty("avianfire.multi").toBoolean()

    /** `true`: этот экземпляр первый (или проверка отключена), можно продолжать запуск; `false`: уже запущен другой, ему отправлен запрос показать окно. */
    fun acquire(): Boolean {
        if (disabled) return true
        val dir = AppDirs.dir
        try {
            Files.createDirectories(dir)
            val raf = RandomAccessFile(File(dir.toFile(), "instance.lock"), "rw")
            val l = raf.channel.tryLock()
            if (l != null) {
                lock = l; channelFile = raf
                listen(File(dir.toFile(), "instance.port"))
                return true
            }
            raf.close()
        } catch (e: Exception) {
            return true // блокировка недоступна (папка только для чтения и т. п.): не мешаем запуску
        }
        // блокировка занята: первый экземпляр может ещё запускаться и не открыть сокет, ждём недолго
        repeat(20) {
            if (notifyRunning(File(dir.toFile(), "instance.port"))) return false
            Thread.sleep(150)
        }
        System.err.println("AvianFire уже запущен (папка настроек $dir), но не отвечает.")
        return false
    }

    /** Окно главного экземпляра: вызывается, когда оно создано; запрос, пришедший раньше, выполняется сразу. */
    fun onShowRequest(handler: () -> Unit) {
        onShow = handler
        if (showRequested) { showRequested = false; SwingUtilities.invokeLater(handler) }
    }

    private fun listen(portFile: File) {
        val key = ByteArray(24).also { SecureRandom().nextBytes(it) }.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
        val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        portFile.writeText("${server.localPort} $key")
        runCatching { portFile.setReadable(false, false); portFile.setReadable(true, true) }
        val t = Thread({
            while (true) {
                val s = try { server.accept() } catch (e: Exception) { return@Thread }
                try {
                    s.soTimeout = 2000
                    val line = s.getInputStream().bufferedReader().readLine().orEmpty()
                    if (line == "$key show") {
                        val h = onShow
                        if (h != null) SwingUtilities.invokeLater(h) else showRequested = true
                    }
                } catch (e: Exception) {
                } finally { runCatching { s.close() } }
            }
        }, "single-instance")
        t.isDaemon = true
        t.start()
    }

    private fun notifyRunning(portFile: File): Boolean = try {
        val (port, key) = portFile.readText().trim().split(" ", limit = 2)
        Socket(InetAddress.getLoopbackAddress(), port.toInt()).use { s ->
            s.getOutputStream().apply { write("$key show\n".toByteArray()); flush() }
        }
        true
    } catch (e: Exception) { false }
}
