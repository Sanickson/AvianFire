package avianfire

import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** SOCKS5 на этом компьютере, выданный приложением vpn2port: свой порт и пароль на каждое подключение. */
class VpnSocks(val port: Int, val user: String, val password: String)

/** VPN приложения, разрешённый AvianFire; [status] как в [Vpn2portApp.status]. */
class VpnRemote(val id: String, val name: String, val status: String)

/** VPN, который предлагается приложению vpn2port; [ref] это id нашей записи. */
class VpnOffer(val ref: String, val name: String, val server: String, val user: String, val password: String, val psk: String, val socks: Int)

/** Пользователь сам отменил ожидание: сообщать об ошибке незачем. */
class VpnCancelled : Exception(t("vpn.app.cancelled"))

/**
 * Клиент приложения `vpn2port` по его сокету (протокол: readme/API.md проекта vpn2port). VPN держится, пока открыто соединение, поэтому
 * одно соединение живёт всё время работы с VPN; запросы доступа и переноса идут отдельными, чтобы их отмена ничего не отключала.
 * Все функции, кроме [status] и [socks], ждут ответа: не вызывать из потока интерфейса.
 */
class Vpn2portApp(
    private val socket: Path,
    /** Запускает программу в фоне, если сокет не отвечает. */
    private val launch: () -> Unit,
    private val loadKey: () -> String?,
    private val saveKey: (String) -> Unit,
    /** Показывает, что ждём решения пользователя в vpn2port ([code] для запроса доступа); возвращённое закрывает это окно. */
    private val waiting: (code: String?, cancel: () -> Unit) -> AutoCloseable,
) {
    private class State(val status: String, val error: String = "")

    private val lock = Object()
    @Volatile private var main: Connection? = null
    private val held = ConcurrentHashMap<String, VpnSocks>()
    /** Состояния отдельно от [held]: событие может прийти раньше, чем [acquire] разберёт ответ. */
    private val states = ConcurrentHashMap<String, State>()
    private inner class Connection(private val channel: SocketChannel) : AutoCloseable {
        private val ids = AtomicInteger()
        private val replies = ConcurrentHashMap<Int, CompletableFuture<JsonObject>>()
        private val pairing = ConcurrentHashMap<Int, (String) -> Unit>()
        @Volatile var open = true
            private set

        init { thread(isDaemon = true, name = "vpn2port-api") { read() } }

        /** Читает из канала напрямую: потоки из `Channels` держат общий замок, и запись ждала бы конца чтения. */
        private fun read() {
            val chunk = ByteBuffer.allocate(8192)
            val line = java.io.ByteArrayOutputStream()
            runCatching {
                while (channel.read(chunk) >= 0) {
                    chunk.flip()
                    while (chunk.hasRemaining()) {
                        val b = chunk.get()
                        if (b == '\n'.code.toByte()) { message(line.toString(Charsets.UTF_8)); line.reset() } else line.write(b.toInt())
                    }
                    chunk.clear()
                }
            }
            close()
        }

        private fun message(text: String) {
            val o = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
            val id = o.text("id").toIntOrNull()
            when (o.text("event")) {
                "state" -> o["vpn"]?.jsonObject?.let { changed(it.text("id"), it.text("status"), it.text("error")) }
                "pairing" -> id?.let { pairing[it]?.invoke(o.text("code")) }
                else -> id?.let { replies.remove(it)?.complete(o) }
            }
        }

        /** Отправляет просьбу и ждёт ответа; отказ и истёкшее время это исключения. */
        fun ask(op: String, seconds: Long = 20, onCode: ((String) -> Unit)? = null, fields: JsonObjectBuilder.() -> Unit = {}): JsonObject {
            val id = ids.incrementAndGet()
            val reply = CompletableFuture<JsonObject>()
            replies[id] = reply
            onCode?.let { pairing[id] = it }
            try {
                send(buildJsonObject { put("id", id); put("op", op); fields() })
                if (!open) throw IOException(t("vpn.app.err.closed"))
                val o = reply.get(seconds, TimeUnit.SECONDS)
                o.text("error").takeIf { it.isNotEmpty() }?.let { throw Refused(it, o) }
                return o
            } catch (e: TimeoutException) {
                throw IOException(t("vpn.app.err.noReply", seconds))
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            } finally {
                replies.remove(id); pairing.remove(id)
            }
        }

        fun send(o: JsonObject) {
            val out = ByteBuffer.wrap((o.toString() + "\n").toByteArray())
            synchronized(this) { while (out.hasRemaining()) channel.write(out) }
        }

        override fun close() {
            open = false
            runCatching { channel.close() }
            replies.values.forEach { it.completeExceptionally(IOException(t("vpn.app.err.closed"))) }
            replies.clear()
            dropped(this)
        }
    }

    /** Отказ приложения; [reply] весь ответ (при переносе с ошибкой в нём есть и то, что добавлено). */
    class Refused(message: String, val reply: JsonObject) : Exception(message)

    private fun JsonObject.text(key: String): String = this[key]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }.orEmpty()

    private fun connectSocket(): SocketChannel? {
        val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
        return try {
            channel.connect(UnixDomainSocketAddress.of(socket)); channel
        } catch (e: IOException) {
            channel.close(); null
        }
    }

    /** Новое соединение; программу при необходимости запускает и ждёт её сокет. */
    private fun open(): Connection {
        val channel = connectSocket() ?: run {
            launch()
            val deadline = System.currentTimeMillis() + LAUNCH_MS
            var c: SocketChannel? = null
            while (c == null && System.currentTimeMillis() < deadline) { Thread.sleep(200); c = connectSocket() }
            c ?: throw IOException(t("vpn.app.err.noSocket"))
        }
        val connection = Connection(channel)
        try {
            val hello = connection.ask("hello")
            val version = hello.text("version")
            appVersion = hello.text("app")
            check(version == PROTOCOL) { t("vpn.app.err.protocol", version) }
        } catch (e: Exception) {
            connection.close(); throw e
        }
        return connection
    }

    /** Входит с сохранённым ключом, а без него просит доступ: пользователь разрешает его в окне vpn2port. */
    private fun authorize(c: Connection) {
        val key = loadKey()
        if (key != null) {
            try {
                c.ask("auth") { put("key", key) }
                return
            } catch (_: Refused) {
                // доступ отозван: просим заново
            }
        }
        var window: AutoCloseable? = null
        var cancelled = false
        try {
            val reply = c.ask("pair", DECISION_SECONDS, onCode = { code ->
                window = waiting(code) { cancelled = true; c.close() }
                c.send(buildJsonObject { put("id", 0); put("op", "show") })
            }) { put("name", "AvianFire") }
            saveKey(reply.text("key"))
        } catch (e: Exception) {
            throw if (cancelled) VpnCancelled() else e
        } finally {
            window?.close()
        }
    }

    /** Соединение, на котором держатся VPN. */
    private fun session(): Connection = synchronized(lock) {
        main?.takeIf { it.open }?.let { return it }
        val c = open()
        try { authorize(c) } catch (e: Exception) { c.close(); throw e }
        main = c
        c
    }

    private fun dropped(c: Any) {
        // соединение закрылось (vpn2port завершён или доступ отозван): его VPN больше не держатся
        if (main !== c) return
        held.keys.forEach { states[it] = State("failed", t("vpn.app.err.closed")) }
        wake()
    }

    private fun wake() = synchronized(states) { (states as Object).notifyAll() }

    private fun changed(id: String, status: String, error: String) {
        states[id] = State(status, error)
        wake()
    }

    /** `off`, `connecting`, `connected`, `waiting`, `failed`; `null`, если мы этот VPN не держим. */
    fun status(id: String): String? = if (held.containsKey(id)) states[id]?.status ?: "connecting" else null

    /** Порт и пароль SOCKS5 подключённого VPN; `null`, если он не подключён. */
    fun socks(id: String): VpnSocks? = held[id]?.takeIf { status(id) == "connected" }

    /** VPN приложения, разрешённые AvianFire. */
    fun list(): List<VpnRemote> = session().ask("list")["vpns"]?.jsonArray
        ?.map { o -> o.jsonObject.let { VpnRemote(it.text("id"), it.text("name"), it.text("status")) } }.orEmpty()

    /** Версия программы, ответившей на открытом соединении. */
    @Volatile var appVersion = ""
        private set

    /** Открыто ли соединение: опрос состояния не должен сам запускать закрытую программу. */
    val connected: Boolean get() = main?.open == true

    /** Просит показать окно приложения. */
    fun show() { session().ask("show") }

    fun close() { main?.close() }

    /** Просит подключить VPN [id] приложения и ждёт связи не дольше [seconds]. */
    fun acquire(id: String, seconds: Long = 120): VpnSocks {
        val c = session()
        // прежнее состояние забывается: после «Отключить» в vpn2port здесь остаётся off; новое приложение пришлёт после ответа
        states.remove(id)
        val reply = try {
            c.ask("acquire") { put("vpn", id) }
        } catch (e: Refused) {
            release(id)
            throw IllegalStateException(t("vpn.app.err.refused", e.message.orEmpty()))
        }
        val socks = VpnSocks(reply.text("socks").substringAfterLast(':').toInt(), reply.text("user"), reply.text("password"))
        held[id] = socks
        val deadline = System.currentTimeMillis() + seconds * 1000
        synchronized(states) {
            while (status(id) !in setOf("connected", "failed", "off") && System.currentTimeMillis() < deadline) (states as Object).wait(500)
        }
        if (status(id) == "connected") return socks
        val state = states[id]
        release(id)
        val reason = when {
            !state?.error.isNullOrEmpty() -> state!!.error
            state?.status == "off" -> t("vpn.app.err.off")
            else -> t("vpn.err.noAnswer", seconds)
        }
        throw IllegalStateException(t("vpn.err.failed", reason))
    }

    fun release(id: String) {
        held.remove(id) ?: return
        states.remove(id)
        val c = main?.takeIf { it.open } ?: return
        runCatching { c.ask("release") { put("vpn", id) } }
    }

    /**
     * Предлагает приложению добавить наши VPN и ждёт решения пользователя. Ответ: id нашей записи -> id в vpn2port; не выбранных в нём нет,
     * а у уже заведённого (тот же сервер и пользователь) возвращается его id без изменений.
     */
    fun transfer(offers: List<VpnOffer>): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        open().use { c ->
            authorize(c)
            offers.chunked(IMPORT_LIMIT).forEach { part ->
                var cancelled = false
                val window = waiting(null) { cancelled = true; c.close() }
                try {
                    c.send(buildJsonObject { put("id", 0); put("op", "show") })
                    val reply = c.ask("import", DECISION_SECONDS) {
                        putJsonArray("vpns") {
                            part.forEach { o ->
                                addJsonObject {
                                    put("ref", o.ref); put("name", o.name); put("server", o.server); put("user", o.user)
                                    put("password", o.password); put("psk", o.psk); put("socks", o.socks); putJsonArray("forwards") {}
                                }
                            }
                        }
                    }
                    reply["imported"]?.jsonArray?.forEach { result[it.jsonObject.text("ref")] = it.jsonObject.text("id") }
                } catch (e: Exception) {
                    throw if (cancelled) VpnCancelled() else e
                } finally {
                    window.close()
                }
            }
        }
        return result
    }

    companion object {
        private const val PROTOCOL = "1"
        private const val LAUNCH_MS = 10_000L
        private const val DECISION_SECONDS = 300L
        private const val IMPORT_LIMIT = 50
    }
}
