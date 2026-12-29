package avianfire

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

enum class VpnState { OFF, CONNECTING, ON, BROKEN, DISCONNECTING }

/** [port] порт SOCKS5 на 127.0.0.1, когда VPN подключён. */
class VpnStatus(val state: VpnState, val port: Int = 0)

/** Ссылка туннеля на поднятый VPN; [close] освобождает её. */
class VpnLease internal constructor(val id: String, val port: Int, internal val generation: Int) : AutoCloseable {
    private val open = java.util.concurrent.atomic.AtomicBoolean(true)
    override fun close() { if (open.getAndSet(false)) Vpns.release(this) }
}

/**
 * VPN L2TP/IPsec: снаружи это порт SOCKS5 на 127.0.0.1 для записи [VpnEntry]. Поднимает его `vpn2port` (процесс на VPN, [Vpn2portProcess])
 * или контейнер Docker (образ из ресурсов `vpn/`), что выбрано в настройках раздела ([VpnTools]); docs/ssh/vpn.md. Выбор действует при
 * подключении, поднятый VPN обслуживает тот, кто его поднял. Пароль и общий ключ передаются в stdin, а не аргументами. Все функции, кроме
 * [connecting], запускают процессы: не вызывать из потока интерфейса.
 */
object Vpns {
    private const val LABEL = "avianfire.vpn"
    private val FILES = listOf("Dockerfile", "up.sh", "down.sh", "wait.sh", "watch.sh", "link.sh")

    /** Идущие подключения: id записи и время начала. */
    private val pending = ConcurrentHashMap<String, Long>()
    /** Подключённые этим запуском приложения: их контейнеры убираются при выходе. */
    private val mine = ConcurrentHashMap.newKeySet<String>()
    private val logs = ConcurrentHashMap<String, String>()
    /** VPN, поднятые через vpn2port; остаются здесь и после обрыва, пока не отключат. */
    private val engines = ConcurrentHashMap<String, Vpn2portProcess>()
    /** Подъём и отключение одного VPN идут по очереди. */
    private val locks = ConcurrentHashMap<String, Any>()
    private fun lockOf(id: String): Any = locks.computeIfAbsent(id) { Any() }
    /** Сколько туннелей приложения идёт через VPN. */
    private val refs = ConcurrentHashMap<String, Int>()
    /** Назначенные отключения по простою: задача и время, когда она сработает. */
    private val idle = ConcurrentHashMap<String, Pair<java.util.concurrent.ScheduledFuture<*>, Long>>()
    private fun cancelIdle(id: String) { idle.remove(id)?.first?.cancel(false) }
    /** Сколько секунд осталось до отключения по простою (0: отключается сейчас); `null`, если оно не назначено. */
    fun idleLeft(id: String): Long? = idle[id]?.let { ((it.second - System.currentTimeMillis() + 999) / 1000).coerceAtLeast(0) }
    /** Растёт при отключении пользователем: выданные до этого ссылки больше не считаются. */
    private val generations = ConcurrentHashMap<String, Int>()
    private fun generation(id: String) = generations[id] ?: 0
    /** Включённые пользователем в разделе «VPN»: сами не отключаются. */
    private val manual = ConcurrentHashMap.newKeySet<String>()
    /** Через сколько секунд без пользователей отключается поднятый туннелями VPN: быстрое переподключение не поднимает его заново. */
    private const val IDLE_SECONDS = 60L
    private val scheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "avianfire-vpn-idle").apply { isDaemon = true } }

    /**
     * Поднимает VPN для туннеля (или берёт уже поднятый) и считает пользователя. Долго: подъём, а в первый раз и сборка образа.
     * [secrets] даёт пароль и общий ключ по id.
     */
    fun acquire(id: String, secrets: (String) -> String?): VpnLease = synchronized(lockOf(id)) {
        val v = Servers.vpn(id) ?: throw IllegalStateException(t("vpn.err.missing"))
        val port = runningPort(id) ?: run {
            val password = secrets(v.loginSecretId)
            val psk = secrets(v.pskSecretId)
            check(password != null && psk != null) { t("vpn.err.secret") }
            start(v, password, psk)
        }
        cancelIdle(id)
        refs.merge(id, 1, Int::plus)
        VpnLease(id, port, generation(id))
    }

    /** Жива ли ссылка: VPN не отключали после её выдачи, он работает и слушает тот же порт. */
    fun isValid(lease: VpnLease): Boolean =
        lease.generation == generation(lease.id) && runCatching { runningPort(lease.id) == lease.port }.getOrDefault(false)

    internal fun release(lease: VpnLease) {
        val id = lease.id
        if (lease.generation != generation(id)) return
        val left = refs.merge(id, -1, Int::plus) ?: 0
        if (left > 0) return
        synchronized(lockOf(id)) {
            // прежнее назначение снимается: иначе оно отключило бы раньше срока
            cancelIdle(id)
            if (id in manual || id !in mine) return
            val task = scheduler.schedule({
                synchronized(lockOf(id)) { if ((refs[id] ?: 0) <= 0 && id !in manual && id in mine) runCatching { stop(id) } }
            }, IDLE_SECONDS, TimeUnit.SECONDS)
            idle[id] = task to System.currentTimeMillis() + IDLE_SECONDS * 1000
        }
    }

    /** Порт SOCKS5 уже работающего VPN (в том числе оставшегося от прошлого запуска) или `null`. */
    private fun runningPort(id: String): Int? {
        engines[id]?.let { return it.port.takeIf { _ -> it.state == VpnState.ON } }
        if (VpnTools.dockerPath() == null) return null
        val name = container(id)
        if (!run("exec", name, "ip", "-4", "addr", "show", "ppp0", seconds = 8).out.contains("inet ")) return null
        return port(name)
    }

    /** Держится, пока не отключат: включён вручную или остался от прошлого запуска (сам не отключится). */
    fun isManual(id: String): Boolean = id in manual || id !in mine

    /** Ручной режим для уже поднятого VPN. */
    fun keep(id: String) { cancelIdle(id); manual += id }

    /** Снимает ручной режим: VPN, которым пользуются подключения, остаётся и отключится после последнего из них. */
    fun unkeep(id: String) { manual -= id; mine += id }

    /** Метка плитки, как у туннелей: M включён вручную (держится, пока не отключат), A поднят подключениями, MA и то и другое. */
    fun badge(id: String): String {
        val kept = isManual(id)
        return if (users(id) == 0) { if (kept) "M" else "A" } else if (kept) "MA" else "A"
    }

    /** Сколько туннелей сейчас идёт через VPN (для подтверждения отключения). */
    fun users(id: String): Int = (refs[id] ?: 0).coerceAtLeast(0)

    fun connecting(id: String): Long? = pending[id]?.let { (System.currentTimeMillis() - it) / 1000 }

    /** Сколько секунд идёт самое долгое из идущих подключений; `null`, если ни одно не идёт. */
    fun connectingSeconds(): Long? = pending.values.minOrNull()?.let { (System.currentTimeMillis() - it) / 1000 }

    /** Что делал сторож контейнера (обрывы и переподключения); пусто, если контейнера нет или обрывов не было. */
    fun watchLog(id: String): String = if (engines.containsKey(id)) "" else runCatching {
        run("exec", container(id), "tail", "-n", "40", "/run/watch.log", seconds = 8).takeIf { it.code == 0 }?.out.orEmpty()
    }.getOrDefault("")

    /** Чем поднят работающий (или оборванный) VPN: название программы для плитки. */
    fun via(id: String): String = if (engines.containsKey(id)) "vpn2port" else "Docker"

    fun log(id: String): String = engines[id]?.log() ?: logs[id].orEmpty()

    private fun container(id: String) = "avianfire-vpn-$id"

    /** Окончание ключа справки: у каждой системы свой способ поставить и запустить Docker. */
    private val os: String = System.getProperty("os.name", "").lowercase().let { if ("mac" in it) "mac" else if ("win" in it) "win" else "linux" }

    /** Текст справки раздела: что такое VPN в приложении и что поставить на этой системе. */
    fun help(): String = t("vpn.empty") + "<br><br>" + t("vpn.help.$os")

    private class Result(val code: Int, val out: String)

    private fun run(vararg args: String, input: String? = null, seconds: Long = 20): Result {
        val exe = VpnTools.dockerPath() ?: throw IllegalStateException(t("vpn.err.noDocker"))
        val p = ProcessBuilder(listOf(exe) + args).redirectErrorStream(true).start()
        val out = StringBuffer()
        val reader = thread(isDaemon = true) { runCatching { p.inputStream.bufferedReader().forEachLine { out.append(it).append('\n') } } }
        runCatching { p.outputStream.use { s -> input?.let { s.write(it.toByteArray()) } } }
        if (!p.waitFor(seconds, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            throw IllegalStateException(t("vpn.err.timeout", seconds))
        }
        reader.join(1000)
        return Result(p.exitValue(), out.toString())
    }

    /** Имя образа с отпечатком его файлов: после обновления приложения образ пересобирается сам. */
    private val files: Map<String, ByteArray> by lazy { FILES.associateWith { Vpns::class.java.getResourceAsStream("/vpn/$it")!!.use { s -> s.readBytes() } } }
    private val image: String by lazy {
        val hash = MessageDigest.getInstance("SHA-256").apply { files.values.forEach { update(it) } }.digest()
        "avianfire-vpn:" + hash.take(6).joinToString("") { "%02x".format(it) }
    }

    private fun ensureImage(id: String) {
        if (run("image", "inspect", image).code == 0) return
        logs[id] = t("vpn.step.image")
        val dir = Files.createTempDirectory("avianfire-vpn").toFile()
        try {
            files.forEach { (name, bytes) -> File(dir, name).writeBytes(bytes) }
            val r = run("build", "-t", image, dir.absolutePath, seconds = 600)
            logs[id] = r.out
            check(r.code == 0) { t("vpn.err.failed", tail(r.out)) }
        } finally {
            dir.deleteRecursively() // временный каталог, только что созданный здесь: в нём лишь три записанных файла
        }
    }

    private fun tail(text: String) = text.trim().lines().takeLast(6).joinToString("\n")

    /** Подключение пользователем: VPN остаётся, пока его не отключат. Возвращает порт SOCKS5 на 127.0.0.1. */
    fun connect(v: VpnEntry, password: String, psk: String): Int = synchronized(lockOf(v.id)) {
        cancelIdle(v.id)
        (runningPort(v.id) ?: start(v, password, psk)).also { manual += v.id }
    }

    /** Что не получилось, по строке `ERROR:` скрипта подъёма: технический журнал остаётся в «Журнале подключения». */
    private fun failure(out: String): String {
        val error = out.lineSequence().firstOrNull { it.startsWith("ERROR: ") }?.removePrefix("ERROR: ")?.trim()
        val reason = when {
            error == null -> null
            error == "IPsec" -> t("vpn.err.ipsec")
            error == "PPP" -> t("vpn.err.ppp")
            error.startsWith("cannot resolve") -> t("vpn.err.resolve")
            error == "no /dev/ppp" -> t("vpn.err.devppp")
            else -> error
        }
        return t("vpn.err.failed", reason ?: tail(out))
    }

    private fun start(v: VpnEntry, password: String, psk: String): Int {
        val engine = VpnTools.engine
        val own = if (engine == VpnEngine.DOCKER) null else VpnTools.vpn2port()
        return when {
            own != null && own.usable -> startVpn2port(own.path, v, password, psk)
            // в «Авто» без Docker говорим про vpn2port: он стоит, но не годится, а не «docker не найден»
            engine == VpnEngine.VPN2PORT || own != null && VpnTools.dockerPath() == null -> throw IllegalStateException(t("vpn.err.noVpn2port", VpnTools.MIN_VERSION))
            else -> startDocker(v, password, psk)
        }
    }

    private fun startVpn2port(executable: String, v: VpnEntry, password: String, psk: String): Int {
        pending[v.id] = System.currentTimeMillis()
        try {
            stop(v.id) // прежний процесс или контейнер с оборванной связью
            logs.remove(v.id)
            val vpn = Vpn2portProcess.start(executable, v.host, v.loginUser, password, psk, v.port)
            try {
                val port = vpn.awaitConnected(200)
                engines[v.id] = vpn
                mine += v.id
                save(v.id, vpn.log())
                return port
            } catch (e: Exception) {
                logs[v.id] = vpn.log().ifBlank { e.message.orEmpty() }
                save(v.id, logs[v.id].orEmpty())
                vpn.stop()
                throw e
            }
        } finally {
            pending.remove(v.id)
        }
    }

    private fun startDocker(v: VpnEntry, password: String, psk: String): Int {
        pending[v.id] = System.currentTimeMillis()
        val name = container(v.id)
        try {
            engines.remove(v.id)?.stop()
            logs.remove(v.id)
            check(run("info").code == 0) { t("vpn.err.dockerDown") }
            ensureImage(v.id)
            run("rm", "-f", name)
            val started = run(
                "run", "-d", "--name", name, "--label", "$LABEL=${v.id}",
                "--cap-add", "NET_ADMIN", "--cap-add", "SYS_MODULE", "--device", "/dev/ppp",
                "-v", "/lib/modules:/lib/modules:ro", "--tmpfs", "/run", "-p", "127.0.0.1:${v.port.takeIf { it > 0 } ?: ""}:1080", image,
                seconds = 60,
            )
            check(started.code == 0) { t("vpn.err.failed", tail(started.out)) }
            mine += v.id
            val up = run("exec", "-i", name, "vpn-up", input = "${v.host}\n${v.loginUser}\n$password\n$psk\n${v.ping}\n", seconds = 200)
            logs[v.id] = up.out
            save(v.id, "exit=${up.code}\n${up.out}")
            check(up.code == 0 && up.out.lines().any { it.startsWith("OK ") }) { failure(up.out) }
            return port(name) ?: throw IllegalStateException(t("vpn.err.failed", tail(up.out)))
        } catch (e: Exception) {
            if (logs[v.id].isNullOrBlank()) logs[v.id] = e.message.orEmpty().also { save(v.id, it) }
            runCatching { stop(v.id) }
            throw e
        } finally {
            pending.remove(v.id)
        }
    }

    /** Журнал последней попытки также в файле папки настроек (`vpn-<id>.log`): паролей и ключа в нём нет. */
    private fun save(id: String, text: String) {
        runCatching { Files.writeString(AppDirs.file("vpn-$id.log"), text) }
    }

    private fun port(name: String): Int? =
        run("port", name, "1080").takeIf { it.code == 0 }?.out?.lineSequence()?.firstOrNull { it.startsWith("127.0.0.1:") }?.substringAfter(':')?.trim()?.toIntOrNull()

    fun disconnect(id: String) = synchronized(lockOf(id)) {
        cancelIdle(id)
        manual -= id
        refs.remove(id)
        generations.merge(id, 1, Int::plus)
        stop(id)
    }

    private fun stop(id: String) {
        engines.remove(id)?.let {
            logs[id] = it.log()
            it.stop()
            mine -= id
            return
        }
        if (VpnTools.dockerPath() == null) return
        val name = container(id)
        runCatching { run("exec", name, "vpn-down", seconds = 10) }
        run("rm", "-f", name, seconds = 30)
        mine -= id
    }

    /**
     * Состояние поднятых VPN: процессы vpn2port и контейнеры (в том числе оставшиеся от прошлого запуска); остальные записи в ответ не
     * входят. Если Docker не найден или не отвечает, о контейнерах ответ пустой.
     */
    fun statuses(): Map<String, VpnStatus> {
        val own = engines.entries.filter { !pending.containsKey(it.key) }.associate { (id, vpn) ->
            id to if (vpn.state == VpnState.ON) VpnStatus(VpnState.ON, vpn.port) else VpnStatus(VpnState.BROKEN)
        }
        val docker = if (VpnTools.dockerPath() == null) emptyMap() else dockerStatuses()
        idle.keys.filter { it !in own && it !in docker && idleLeft(it) == 0L }.forEach { idle.remove(it) }
        return docker + own
    }

    private fun dockerStatuses(): Map<String, VpnStatus> = runCatching {
        val list = run("ps", "--filter", "label=$LABEL", "--format", "{{.Label \"$LABEL\"}}", seconds = 8)
        if (list.code != 0) return emptyMap()
        val running = list.out.lines().filter { it.isNotBlank() }.toSet()
        running.filter { !pending.containsKey(it) && !engines.containsKey(it) }.associateWith { id ->
            val name = container(id)
            val up = run("exec", name, "ip", "-4", "addr", "show", "ppp0", seconds = 8).out.contains("inet ")
            if (up) VpnStatus(VpnState.ON, port(name) ?: 0) else VpnStatus(VpnState.BROKEN)
        }
    }.getOrDefault(emptyMap())

    /** Выход из приложения: отключает VPN, поднятые этим запуском. */
    fun closeAll() {
        mine.toList().forEach { runCatching { disconnect(it) } }
    }
}
