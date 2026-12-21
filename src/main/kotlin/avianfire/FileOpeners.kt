package avianfire

import java.awt.Desktop
import java.io.File

/** Где лежит файл, который открывают: на сервере SSH или на этом компьютере. */
interface ByteStore {
    val path: String
    fun read(): ByteArray
    fun write(bytes: ByteArray)
}

class LocalStore(private val file: File) : ByteStore {
    override val path: String get() = file.path
    override fun read(): ByteArray = file.readBytes()
    override fun write(bytes: ByteArray) = file.writeBytes(bytes)
}

class RemoteStore(private val connection: SshConnection, override val path: String) : ByteStore {
    override fun read(): ByteArray = try { connection.files().read(path).use { it.readBytes() } } catch (e: Exception) { connection.resetFiles(); throw e }
    override fun write(bytes: ByteArray) { try { connection.files().write(path).use { it.write(bytes) } } catch (e: Exception) { connection.resetFiles(); throw e } }
}

/** Запуск внешних программ для файлов SFTP и слежение за правками файла, скачанного с сервера. */
object FileOpeners {
    /** Не больше этого размера открывается во встроенном редакторе. */
    const val MAX_EDIT = 20L * 1024 * 1024

    /** Файл с нулевыми байтами в начале считается двоичным: во встроенном редакторе его не открывают. */
    fun looksBinary(head: ByteArray): Boolean = head.take(8000).any { it == 0.toByte() }

    /** Запускает [program] (`system`: программа системы по умолчанию, иначе путь, команда или приложение macOS) с файлом [file]. */
    fun launch(program: String, file: File) {
        val os = System.getProperty("os.name").lowercase()
        if (program == "system" || program.isBlank()) {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) { Desktop.getDesktop().open(file); return }
            val cmd = when { "mac" in os -> listOf("open", file.path); "win" in os -> listOf("cmd", "/c", "start", "", file.path); else -> listOf("xdg-open", file.path) }
            ProcessBuilder(cmd).start()
            return
        }
        val isApp = program.endsWith(".app") || (!program.contains('/') && !program.contains('\\') && "mac" in os)
        val cmd = if ("mac" in os && isApp) listOf("open", "-a", program, file.path) else listOf(program, file.path)
        ProcessBuilder(cmd).start()
    }

    /**
     * Следит за скачанным на время правки файлом: когда программа его сохранила, вызывает [upload] (запись на сервер) и сообщает
     * результат через [notify]. Работает, пока [alive] истинно, но не дольше восьми часов; опрос раз в секунду.
     */
    fun watch(file: File, alive: () -> Boolean, upload: (ByteArray) -> Unit, notify: (String) -> Unit) {
        val thread = Thread({
            var last = file.lastModified()
            var size = file.length()
            val end = System.currentTimeMillis() + 8L * 3600 * 1000
            while (alive() && System.currentTimeMillis() < end) {
                Thread.sleep(1000)
                val m = file.lastModified(); val sz = file.length()
                if (m != last || sz != size) {
                    // программа могла ещё писать: ждём, пока размер и время перестанут меняться
                    Thread.sleep(500)
                    if (file.lastModified() != m || file.length() != sz) continue
                    last = m; size = sz
                    try { upload(file.readBytes()); notify(t("sftp.uploadedBack", file.name)) } catch (e: Exception) { notify(t("sftp.uploadBackFailed", file.name, e.message ?: e.toString())) }
                }
            }
        }, "sftp-watch-${file.name}")
        thread.isDaemon = true
        thread.start()
    }
}
