package avianfire

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Один VPN как процесс `vpn2port engine` (протокол: readme/ENGINE.md проекта vpn2port). Параметры и пароли уходят строкой JSON в stdin,
 * события приходят строками в stdout, журнал в stderr. Пока stdin открыт, движок работает и сам переподключается; закрытие stdin или
 * смерть приложения отключают VPN, поэтому оставшихся от прошлого запуска не бывает.
 */
class Vpn2portProcess private constructor(private val process: Process) {
    @Volatile var state: VpnState = VpnState.CONNECTING
        private set
    /** Порт SOCKS5 на 127.0.0.1: не меняется при переподключениях. */
    @Volatile var port: Int = 0
        private set
    @Volatile private var error: String? = null
    private val journal = ArrayDeque<String>()
    /** Открывается при первом подключении или окончательной неудаче. */
    private val settled = CountDownLatch(1)
    private val readers = ArrayList<Thread>()

    fun log(): String = synchronized(journal) { journal.joinToString("\n") }

    private fun note(line: String) = synchronized(journal) {
        journal.addLast(line)
        while (journal.size > JOURNAL) journal.removeFirst()
    }

    private fun read() {
        readers += thread(isDaemon = true, name = "vpn2port-log") {
            runCatching { process.errorStream.bufferedReader().forEachLine { note(it) } }
        }
        readers += thread(isDaemon = true, name = "vpn2port-events") {
            runCatching { process.inputStream.bufferedReader().forEachLine { event(it) } }
            // поток событий кончился: процесс завершился
            state = VpnState.BROKEN
            settled.countDown()
        }
    }

    private fun event(line: String) {
        val o = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return note(line)
        fun text(key: String) = o[key]?.jsonPrimitive?.content.orEmpty()
        when (text("event")) {
            "listening" -> port = text("socks").substringAfterLast(':').toIntOrNull() ?: 0
            "connecting" -> if (state != VpnState.BROKEN) state = VpnState.CONNECTING
            "connected" -> { state = VpnState.ON; error = null; settled.countDown() }
            // связи нет, движок повторяет сам: для туннелей VPN сейчас не работает
            "lost" -> { state = VpnState.BROKEN; error = text("error") }
            "failed" -> { state = VpnState.BROKEN; error = text("error"); note("failed: ${text("error")}"); settled.countDown() }
        }
    }

    /** Ждёт первого подключения; порт SOCKS5 или исключение с причиной. */
    fun awaitConnected(seconds: Long): Int {
        val done = settled.await(seconds, TimeUnit.SECONDS)
        if (done && state == VpnState.ON && port > 0) return port
        // процесс мог умереть сразу: дочитываем, что он успел сказать
        if (done) readers.forEach { it.join(1000) }
        throw IllegalStateException(t("vpn.err.failed", error ?: if (done) log().takeLast(600) else t("vpn.err.noAnswer", seconds)))
    }

    /** Отключает: движок прощается с сервером и выходит; не вышел за [seconds] секунд: завершается силой. */
    fun stop(seconds: Long = 10) {
        runCatching { process.outputStream.close() }
        if (!process.waitFor(seconds, TimeUnit.SECONDS)) process.destroyForcibly()
    }

    companion object {
        private const val JOURNAL = 400

        /** Запускает [executable] и передаёт ему параметры; [socks] постоянный порт (0: любой). */
        fun start(executable: String, server: String, user: String, password: String, psk: String, socks: Int): Vpn2portProcess {
            val request = buildJsonObject {
                put("server", server); put("user", user); put("password", password); put("psk", psk)
                put("socks", "127.0.0.1:$socks")
            }.toString() + "\n"
            val vpn = Vpn2portProcess(ProcessBuilder(executable, "engine").start())
            vpn.read()
            try {
                vpn.process.outputStream.apply { write(request.toByteArray()); flush() }
            } catch (_: IOException) {
                // программа уже вышла: причину скажет awaitConnected по журналу
            }
            return vpn
        }
    }
}
