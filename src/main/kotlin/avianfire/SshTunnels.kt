package avianfire

import org.apache.sshd.agent.SshAgent
import org.apache.sshd.agent.SshAgentFactory
import org.apache.sshd.agent.SshAgentServer
import org.apache.sshd.agent.common.AbstractAgentProxy
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.keyverifier.ServerKeyVerifier
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.client.session.ClientSession.ClientSessionEvent
import org.apache.sshd.common.NamedResource
import org.apache.sshd.common.config.keys.FilePasswordProvider
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.session.Session
import org.apache.sshd.common.session.SessionListener
import org.apache.sshd.common.util.buffer.Buffer
import org.apache.sshd.common.util.buffer.ByteArrayBuffer
import org.apache.sshd.common.util.net.SshdSocketAddress
import org.apache.sshd.common.util.security.SecurityUtils
import org.apache.sshd.common.util.threads.ThreadUtils
import org.apache.sshd.core.CoreModuleProperties
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.security.KeyPair
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/*
 * SSH-туннели до Firebird (модель и решения: docs/ssh/servers-tunnels.md; проба библиотеки: SshTunnelSpikeTest).
 * Один туннель на ключ (сервер БД или база со своим маршрутом), им пользуются все открытые базы (счётчик ссылок).
 * Звенья цепочки поднимаются по порядку: следующее звено достижимо через локальный порт предыдущего. Каждому звену свой SshClient
 * (свой отпечаток хоста, свой агент). Обрыв любой сессии помечает туннель потерянным; поднимает его заново только вызов [Tunnel.ensure].
 */

/** Диалоги туннелей; в окне их показывает интерфейс, в тестах подставляется своя реализация. Вызываются не из потока интерфейса. */
interface TunnelUi {
    /** Доверять ли отпечатку хоста: [previous] `null` при первом подключении, иначе отпечаток изменился. */
    fun confirmHost(host: String, port: Int, type: String, fingerprint: String, previous: String?): Boolean

    /** Секрет входа, которого нет в хранилище (пароль или passphrase ключа); `null`: пользователь отказался. */
    fun askSecret(what: String): String?
}

/** Ошибка туннеля с понятным текстом (его показывают как есть). */
class TunnelException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Что нужно поднять: маршрут [route] и цель. [key] общий у всех, кто делит туннель. [directHost] настоящий хост Firebird, если звеньев
 * нет (остаётся только прокси); при звеньях цель это [RouteSpec.gatewayHost] или `127.0.0.1` на последнем звене. [onAutoPort] получает
 * порт, который удалось занять при `auto` (его запоминают для следующего раза).
 */
class TunnelRequest(
    val key: String,
    val route: RouteSpec,
    val directHost: String,
    val title: String,
    val onAutoPort: (Int) -> Unit = {},
    /** Поставщик секретов по id (по умолчанию хранилище приложения; форма проверки подставляет ещё не сохранённые значения). */
    val secrets: (String) -> String? = { SecretStore.app.get(it) },
    /** Только войти по цепочке: без проброса порта на последнем звене (проверка самого SSH-сервера: от него не требуется пересылка портов). */
    val probeOnly: Boolean = false,
) {
    val targetHost: String get() = if (route.hops.isEmpty()) directHost else route.gatewayHost.ifBlank { "127.0.0.1" }
    val targetPort: Int get() = route.fbPort
}

/** Ссылка на туннель; [close] освобождает её, последняя закрытая закрывает сам туннель. */
class TunnelLease internal constructor(val tunnel: Tunnel) : AutoCloseable {
    @Volatile private var open = true
    val host: String get() = "127.0.0.1"
    val port: Int get() = tunnel.port
    override fun close() {
        if (open) { open = false; Tunnels.release(tunnel) }
    }
}

/** Состояние туннеля в списке: работает или оборван (ждёт «Переподключиться» или повторного открытия). */
enum class TunnelState { OPEN, BROKEN }

/** Строка списка открытых туннелей: [users] число баз приложения, идущих через него; [manual] открыт вручную (не закрывается сам). */
class TunnelInfo(val key: String, val title: String, val port: Int, val users: Int, val manual: Boolean, val state: TunnelState, val reason: String?)

object Tunnels {
    /** Диалоги; по умолчанию без интерфейса: новый хост не доверяется, секрет не спрашивается. */
    @Volatile var ui: TunnelUi = object : TunnelUi {
        override fun confirmHost(host: String, port: Int, type: String, fingerprint: String, previous: String?) = false
        override fun askSecret(what: String): String? = null
    }

    /** Период keepalive SSH-сессии и число пропусков, после которых сессия считается мёртвой (обрыв «молча» виден за период * (пропуски + 1)). */
    @Volatile var heartbeat: Duration = Duration.ofSeconds(10)
    @Volatile var heartbeatMisses: Int = 2

    // Список читается без блокировок (его опрашивает поток интерфейса), а подъём туннеля, который может ждать диалог в том же потоке
    // интерфейса, блокирует только свой ключ: общей блокировки нет, иначе окно, опрашивающее список, и подъём ждали бы друг друга.
    private val tunnels = java.util.concurrent.ConcurrentHashMap<String, Tunnel>()
    private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private fun lockOf(key: String): Any = locks.computeIfAbsent(key) { Any() }

    /** Получает ссылку на туннель [req]: поднимает его, если ещё нет, или чинит оборванный. Не из потока интерфейса (может ждать сеть и диалоги). */
    fun acquire(req: TunnelRequest): TunnelLease = synchronized(lockOf(req.key)) {
        val existing = tunnels[req.key]
        if (existing != null) {
            existing.ensure()
            existing.refs++
            return TunnelLease(existing)
        }
        val t = Tunnel(req)
        t.ensure()
        t.refs = 1
        tunnels[req.key] = t
        TunnelLease(t)
    }

    /**
     * Открывает туннель вручную: он остаётся, пока его не закроют вручную ([closeManual]), в том числе когда все базы отключились.
     * Если туннель уже открыт базами, он помечается ручным; оборванный чинится. Не из потока интерфейса.
     */
    fun openManual(req: TunnelRequest): Tunnel = synchronized(lockOf(req.key)) {
        val existing = tunnels[req.key]
        if (existing != null) {
            existing.ensure()
            existing.manual = true
            return existing
        }
        val t = Tunnel(req)
        t.ensure()
        t.manual = true
        tunnels[req.key] = t
        t
    }

    /**
     * Закрывает туннель по просьбе пользователя, даже если через него работают базы (они узнают об обрыве и станут «потеряна»,
     * как при отключении сети). Возвращает `false`, если такого туннеля нет.
     */
    fun closeManual(key: String): Boolean = synchronized(lockOf(key)) {
        val t = tunnels.remove(key) ?: return false
        t.shutdown(t("tunnel.closedByUser"))
        true
    }

    /**
     * Снимает ручной режим: туннель, который держат базы, остаётся и закроется вместе с последней из них; без баз закрывается сразу.
     * Возвращает `false`, если такого туннеля нет или он не был открыт вручную.
     */
    fun releaseManual(key: String): Boolean = synchronized(lockOf(key)) {
        val t = tunnels[key] ?: return false
        if (!t.manual) return false
        t.manual = false
        if (t.refs <= 0) { tunnels.remove(key, t); t.close() }
        true
    }

    /** Освобождает ссылку; без ссылок и не открытый вручную туннель закрывается. */
    internal fun release(t: Tunnel) = synchronized(lockOf(t.req.key)) {
        if (--t.refs <= 0 && !t.manual) {
            tunnels.remove(t.req.key, t)
            t.close()
        }
    }

    /** Выполняет [block] с профилем, адрес которого уже подменён локальным портом туннеля (если он нужен); туннель держится, пока блок работает. */
    fun <T> with(profile: ConnectionProfile, block: (ConnectionProfile) -> T): T {
        val req = profile.tunnel ?: return block(profile)
        return acquire(req).use { block(profile.copy(host = it.host, port = it.port, tunnel = null)) }
    }

    fun find(key: String): Tunnel? = tunnels[key]

    /** Открытые сейчас туннели (и оборванные, ждущие восстановления) для окна «Туннели». */
    fun list(): List<TunnelInfo> = tunnels.values.filter { !it.req.probeOnly }.map {
        TunnelInfo(it.req.key, it.req.title, it.port, it.refs.coerceAtLeast(0), it.manual, if (it.broken == null && !it.closed) TunnelState.OPEN else TunnelState.BROKEN, it.broken)
    }

    /** Закрывает все туннели (выход из приложения). */
    fun closeAll() {
        tunnels.values.toList().forEach { runCatching { it.close() } }
        tunnels.clear()
    }
}

/** Туннель: цепочка SSH-сессий и локальный порт [port] на `127.0.0.1`. */
class Tunnel internal constructor(val req: TunnelRequest) {
    /** Сколько баз приложения идёт через туннель (ручное открытие сюда не входит). */
    @Volatile internal var refs = 0

    /** Открыт вручную: не закрывается, когда отключилась последняя база. */
    @Volatile var manual = false

    /** Локальный порт, на котором слушает туннель. Меняется только при пересборке с `auto`, если прежний порт занят. */
    @Volatile var port: Int = 0
        private set

    @Volatile var closed = false
        private set

    /** Причина, по которой туннель оборвался; `null`, пока всё в порядке. */
    @Volatile var broken: String? = null
        private set

    /** Звено: клиент и сессия, [inbound] то, что ведёт к этому звену (ретранслятор прокси или проброс на предыдущей сессии), [forward] проброс на Firebird (у последнего). */
    private class Hop(val client: SshClient, val session: ClientSession, val inbound: AutoCloseable?, val forward: AutoCloseable?)

    private val hops = ArrayList<Hop>()
    private var relay: ProxyRelay? = null
    /** VPN, поднятый для этого туннеля (прокси до первого звена или до Firebird); освобождается вместе с ним. */
    private var vpn: VpnLease? = null
    private var tracker: AutoCloseable? = null

    /** Слушатели обрыва; вызываются из потока SSH. */
    val onBroken = CopyOnWriteArrayList<(String) -> Unit>()

    /**
     * Сессия последнего звена цепочки: по ней открываются каналы терминала и SFTP (после [ensure]); `null`, если цепочка не поднята.
     * Каналы живут, пока жива сессия: обрыв цепочки закрывает их все.
     */
    @Synchronized
    fun lastSession(): ClientSession? = hops.lastOrNull()?.session?.takeIf { it.isOpen && !closed && broken == null }

    /** Живы ли все сессии цепочки (без обращений по сети). */
    fun alive(): Boolean = !closed && broken == null && hops.size == req.route.hops.size && hops.all { it.session.isOpen } && (req.route.hops.isNotEmpty() || relay != null)

    /**
     * Проверка до самого Firebird: канал на порт Firebird через последнюю сессию (не входя в базу). Без звеньев (только прокси)
     * открывается соединение с портом ретранслятора.
     */
    fun check(timeoutSeconds: Int = 5): Boolean {
        checkFailure = null
        if (!alive()) { checkFailure = broken ?: t("tunnel.notAlive"); return false }
        if (req.probeOnly) return true
        return try {
            val last = hops.lastOrNull()
            if (last == null) {
                // ретранслятор: если прокси отказал (или не дошёл до цели), он сразу закрывает соединение; Firebird первым ничего не шлёт
                Socket().use { sock ->
                    sock.connect(InetSocketAddress("127.0.0.1", port), timeoutSeconds * 1000)
                    sock.soTimeout = 1500
                    try { if (sock.getInputStream().read() < 0) throw java.io.IOException("connection closed by the proxy or the target") } catch (e: java.net.SocketTimeoutException) {}
                    true
                }
            } else {
                val ch = last.session.createDirectTcpipChannel(SshdSocketAddress("127.0.0.1", 0), SshdSocketAddress(req.targetHost, req.targetPort))
                try { ch.open().verify(timeoutSeconds.toLong(), TimeUnit.SECONDS); true } finally { ch.close(false) }
            }
        } catch (e: Exception) {
            // какой именно сервер отказал и куда: последнее звено цепочки не смогло открыть канал до цели
            checkFailure = req.route.hops.lastOrNull()?.let { t("tunnel.channelRefused", it.host, req.targetHost, req.targetPort, reason(e)) }
                ?: t("tunnel.proxyRefused", req.route.fbProxy?.host.orEmpty(), req.targetHost, req.targetPort, reason(e))
            false
        }
    }

    /** Причина последней неудачной [check] с названием сервера, который отказал; `null`, если проверка прошла. */
    @Volatile var checkFailure: String? = null
        private set

    /**
     * Приводит туннель в рабочее состояние: живые звенья от первого оставляет, первое мёртвое и всё после него поднимает заново.
     * Несколько вызовов подряд ждут один другого.
     */
    @Synchronized
    fun ensure() {
        check(!closed) { "tunnel is closed" }
        val vpnLost = vpn?.let { !Vpns.isValid(it) } == true
        if (alive() && !vpnLost) return
        if (vpnLost) { dropFrom(0); relay?.close(); relay = null; releaseVpn() }
        broken = null
        // первое мёртвое звено
        var good = 0
        while (good < hops.size && good < req.route.hops.size && hops[good].session.isOpen) good++
        dropFrom(good)
        try {
            val total = req.route.hops.size
            if (total == 0) {
                startRelay()
            } else {
                for (i in good until total) openHop(i, last = i == total - 1)
            }
        } catch (e: Exception) {
            dropFrom(0)
            relay?.close(); relay = null
            releaseVpn()
            throw if (e is TunnelException) e else TunnelException(e.message ?: e.toString(), e)
        }
    }

    // ---------- сборка ----------

    private fun startRelay() {
        val proxy = req.route.fbProxy ?: throw TunnelException(t("tunnel.noRoute"))
        ConnectGuard.step { s -> t("explorer.connectTimeout.proxy", proxy.host, proxy.port, s) }
        val oldPort = port
        relay?.close()
        val access = accessOf(proxy)
        val r = ProxyRelay(access, secretOf(access), req.targetHost, req.targetPort, localPortFor(oldPort))
        val fixed = req.route.fixedPort
        // постоянный порт: занятый это ошибка, а не повод молча взять другой
        if (fixed != null && r.port != fixed) { r.close(); throw TunnelException(t("tunnel.portBusy", fixed)) }
        relay = r
        port = r.port
        remember(r.port)
    }

    private fun localPortFor(previous: Int): Int {
        val fixed = req.route.fixedPort
        return when {
            fixed == -1 -> throw TunnelException(t("tunnel.badPort", req.route.tunnelPort))
            fixed != null -> fixed
            previous > 0 -> previous
            req.route.lastAutoPort > 0 -> req.route.lastAutoPort
            else -> 0
        }
    }

    private fun remember(p: Int) {
        if (req.route.fixedPort == null && p != req.route.lastAutoPort) req.onAutoPort(p)
    }

    private fun openHop(i: Int, last: Boolean) {
        val spec = req.route.hops[i]
        ConnectGuard.step { s -> t("explorer.connectTimeout.ssh", spec.host, spec.port, s) }
        val login = Servers.effective(spec.login)
        val proxy = if (i == 0) spec.proxy?.takeIf { it.host.isNotBlank() } else null
        // куда подключаться: первое звено напрямую (или через ретранслятор прокси), следующие через локальный порт предыдущего
        var inbound: AutoCloseable? = null
        val host: String
        val portNo: Int
        when {
            i > 0 -> {
                val (p, f) = forwardPort(hops[i - 1].session, spec.host, spec.port, 0, last = false)
                inbound = f; host = "127.0.0.1"; portNo = p
            }
            proxy != null -> {
                val access = accessOf(proxy)
                val r = ProxyRelay(access, secretOf(access), spec.host, spec.port, 0)
                inbound = r; host = "127.0.0.1"; portNo = r.port
            }
            else -> { host = spec.host; portNo = spec.port }
        }
        hostFailure = null
        var client: SshClient? = null
        var session: ClientSession? = null
        try {
            client = newClient(spec.host, spec.port, login)
            session = try {
                client.connect(login.user, host, portNo).verify(ConnectGuard.seconds.toLong(), TimeUnit.SECONDS).session
            } catch (e: Exception) {
                throw hostFailure ?: TunnelException(t("tunnel.connectFailed", spec.host, spec.port, reason(e)), e)
            }
            // сначала обмен ключами (в нём проверяется отпечаток хоста), потом секреты: пароль не спрашивается у сервера, которому не доверяют
            val events = session.waitFor(java.util.EnumSet.of(ClientSessionEvent.WAIT_AUTH, ClientSessionEvent.CLOSED), TimeUnit.SECONDS.toMillis(ConnectGuard.seconds.toLong()))
            if (events.contains(ClientSessionEvent.CLOSED) || !session.isOpen) {
                throw hostFailure ?: TunnelException(t("tunnel.connectFailed", spec.host, spec.port, ""))
            }
            authenticate(session, spec, login)
            session.addSessionListener(object : SessionListener {
                override fun sessionClosed(s: Session) {
                    if (!closed && broken == null && hops.any { it.session === s }) {
                        broken = t("tunnel.sessionClosed", spec.host)
                        onBroken.forEach { runCatching { it(broken!!) } }
                    }
                }
            })
            val forward: AutoCloseable? = if (last && !req.probeOnly) {
                val (p, f) = forwardPort(session, req.targetHost, req.targetPort, localPortFor(port), last = true)
                port = p
                remember(p)
                f
            } else null
            hops += Hop(client, session, inbound, forward)
        } catch (e: Exception) {
            runCatching { session?.close(true) }
            runCatching { client?.stop() }
            runCatching { inbound?.close() }
            throw e
        }
    }

    /** Проброс локального порта на `host:port` через [session]; возвращает занятый порт и объект закрытия. */
    private fun forwardPort(session: ClientSession, host: String, port: Int, wantedPort: Int, last: Boolean): Pair<Int, AutoCloseable> {
        fun bind(p: Int) = session.createLocalPortForwardingTracker(SshdSocketAddress("127.0.0.1", p), SshdSocketAddress(host, port))
        val tr = try {
            bind(wantedPort)
        } catch (e: Exception) {
            val fixed = last && req.route.fixedPort != null
            if (fixed) throw TunnelException(t("tunnel.portBusy", wantedPort), e)
            if (wantedPort != 0) bind(0) else throw TunnelException(t("tunnel.forwardFailed", host, port, reason(e)), e)
        }
        return tr.boundAddress.port to AutoCloseable { runCatching { tr.close() } }
    }

    private fun dropFrom(n: Int) {
        while (hops.size > n) {
            val h = hops.removeAt(hops.lastIndex)
            runCatching { h.forward?.close() }
            runCatching { h.session.close(true) }
            runCatching { h.client.stop() }
            runCatching { h.inbound?.close() }
        }
    }

    /** Прокси в рабочем виде: для VPN поднимает его и даёт адрес его SOCKS5. Время подъёма VPN в ожидание подключения не входит. */
    private fun accessOf(p: ProxySpec): ProxySpec {
        if (p.vpnId.isEmpty()) return p
        ConnectGuard.step { s -> t("vpn.connectTimeout", p.host, s) }
        val lease = vpn ?: ConnectGuard.preparing(p.host) { Vpns.acquire(p.vpnId) }.also { vpn = it }
        return ProxySpec(ProxyKind.SOCKS5, "127.0.0.1", lease.port, lease.socks.user, vpnId = p.vpnId)
    }

    private fun releaseVpn() { vpn?.close(); vpn = null }

    fun close() {
        closed = true
        dropFrom(0)
        relay?.close(); relay = null
        releaseVpn()
    }

    /** Закрывает по просьбе пользователя: все, кто на нём сидит (базы), узнают об обрыве с причиной [reason]. */
    fun shutdown(reason: String) {
        if (broken == null) broken = reason
        onBroken.forEach { runCatching { it(reason) } }
        close()
    }

    // ---------- клиент, вход, отпечаток ----------

    private fun newClient(host: String, sshPort: Int, login: Credential): SshClient {
        val c = SshClient.setUpDefaultClient()
        c.serverKeyVerifier = ServerKeyVerifier { _, _, key -> verifyHost(host, sshPort, key) }
        CoreModuleProperties.HEARTBEAT_INTERVAL.set(c, Tunnels.heartbeat)
        CoreModuleProperties.HEARTBEAT_NO_REPLY_MAX.set(c, Tunnels.heartbeatMisses)
        if (login.auth == Auth.AGENT) {
            val sock = System.getenv("SSH_AUTH_SOCK")?.takeIf { it.isNotBlank() }
            when {
                sock == null -> throw TunnelException(t("tunnel.noAgent"))
                !Files.exists(java.nio.file.Path.of(sock)) -> throw TunnelException(t("tunnel.agentSocketMissing", sock))
                else -> c.agentFactory = UnixAgentFactory(sock)
            }
        }
        c.start()
        return c
    }

    /** Причина отказа доверять хосту: MINA прячет исключение проверки за общей ошибкой, поэтому она запоминается здесь. */
    @Volatile private var hostFailure: TunnelException? = null

    private fun verifyHost(host: String, sshPort: Int, key: java.security.PublicKey): Boolean {
        val fp = KeyUtils.getFingerPrint(key)
        val type = KeyUtils.getKeyType(key) ?: ""
        val known = Servers.knownHost(host, sshPort)
        if (known != null && known.fingerprint == fp) return true
        val ok = Tunnels.ui.confirmHost(host, sshPort, type, fp, known?.fingerprint)
        if (ok) Servers.trustHost(host, sshPort, fp, type)
        else hostFailure = TunnelException(t(if (known == null) "tunnel.hostNotTrusted" else "tunnel.hostChanged", host, sshPort))
        return ok
    }

    private fun authenticate(session: ClientSession, spec: HopSpec, login: Credential) {
        when (login.auth) {
            Auth.PASSWORD -> session.addPasswordIdentity(
                Servers.secretOf(login, req.secrets) ?: Tunnels.ui.askSecret(t("tunnel.askPassword", login.user, spec.host))
                    ?: throw TunnelException(t("tunnel.noSecret", spec.host)),
            )
            Auth.KEY -> loadKeys(login, spec).forEach { session.addPublicKeyIdentity(it) }
            Auth.AGENT -> {} // ключи даёт агент (agentFactory у клиента)
        }
        try {
            session.auth().verify(ConnectGuard.seconds.toLong(), TimeUnit.SECONDS)
        } catch (e: Exception) {
            throw hostFailure ?: TunnelException(t("tunnel.authFailed", spec.host, login.user, reason(e)), e)
        }
    }

    private fun loadKeys(login: Credential, spec: HopSpec): List<KeyPair> {
        val file = File(login.keyPath)
        if (login.keyPath.isBlank() || !file.isFile) throw TunnelException(t("tunnel.keyMissing", login.keyPath))
        val stored = Servers.secretOf(login, req.secrets)
        var asked = false
        val provider = FilePasswordProvider { _, _, retry ->
            when {
                retry == 0 && stored != null -> stored
                asked -> null
                else -> { asked = true; Tunnels.ui.askSecret(t("tunnel.askPassphrase", file.name)) }
            }
        }
        val pairs = try {
            Files.newInputStream(file.toPath()).use { SecurityUtils.loadKeyPairIdentities(null, NamedResource.ofName(file.name), it, provider).toList() }
        } catch (e: Exception) {
            throw TunnelException(t("tunnel.keyUnreadable", file.name, reason(e)), e)
        }
        return pairs.ifEmpty { throw TunnelException(t("tunnel.keyUnreadable", file.name, "")) }
    }

    private fun secretOf(p: ProxySpec): String? =
        if (p.vpnId.isNotEmpty()) vpn?.socks?.password else p.secretId.takeIf { it.isNotEmpty() }?.let { req.secrets(it) }

    /** Первая строка причины без служебных префиксов. */
    private fun reason(e: Throwable): String = generateSequence(e) { it.cause }.last().let { it.message ?: it.javaClass.simpleName }
        .lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
}

// ------------------------------------------------------------------------------------------------ ssh-agent

/** Агент поверх unix-сокета (JDK 17): встроенный клиент MINA требует нативную Tomcat APR. На Windows (именованный канал) не работает. */
private class UnixSocketAgent(private val path: String) : AbstractAgentProxy(ThreadUtils.newFixedThreadPool("avianfire-agent", 1)) {
    override fun request(buffer: Buffer): Buffer {
        SocketChannel.open(UnixDomainSocketAddress.of(path)).use { ch ->
            val out = ByteBuffer.wrap(buffer.array(), buffer.rpos(), buffer.available())
            while (out.hasRemaining()) ch.write(out)
            val head = ByteBuffer.allocate(4); readFully(ch, head)
            val body = ByteBuffer.allocate(head.getInt(0)); readFully(ch, body)
            return ByteArrayBuffer(body.array())
        }
    }

    private fun readFully(ch: SocketChannel, b: ByteBuffer) {
        while (b.hasRemaining()) if (ch.read(b) < 0) throw java.io.IOException("agent closed the socket")
    }

    override fun isOpen() = true
}

private class UnixAgentFactory(val path: String) : SshAgentFactory {
    override fun getChannelForwardingFactories(manager: org.apache.sshd.common.FactoryManager) = emptyList<org.apache.sshd.common.channel.ChannelFactory>()
    override fun createClient(session: Session, manager: org.apache.sshd.common.FactoryManager): SshAgent = UnixSocketAgent(path)
    override fun createServer(service: org.apache.sshd.common.session.ConnectionService): SshAgentServer = throw UnsupportedOperationException()
}

// ------------------------------------------------------------------------------------------------ прокси

/**
 * Локальный порт `127.0.0.1:[port]`, соединения с которым идут через SOCKS5 или HTTP CONNECT прокси на `targetHost:targetPort`.
 * Нужен потому, что SSH-клиент и драйвер открывают сокет сами и прокси не знают. [wantedPort] 0: любой свободный.
 */
class ProxyRelay(
    private val proxy: ProxySpec,
    private val password: String?,
    private val targetHost: String,
    private val targetPort: Int,
    wantedPort: Int,
) : AutoCloseable {
    private val server: ServerSocket = try {
        ServerSocket(wantedPort, 50, InetAddress.getByName("127.0.0.1"))
    } catch (e: java.io.IOException) {
        if (wantedPort != 0) ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")) else throw e
    }
    val port: Int get() = server.localPort
    private val sockets = CopyOnWriteArrayList<Socket>()

    init {
        thread(isDaemon = true, name = "avianfire-proxy-relay") {
            while (!server.isClosed) {
                val client = try { server.accept() } catch (e: Exception) { break }
                thread(isDaemon = true, name = "avianfire-proxy-conn") { serve(client) }
            }
        }
    }

    private fun serve(client: Socket) {
        val upstream = Socket()
        try {
            upstream.connect(InetSocketAddress(proxy.host, proxy.port), ConnectGuard.seconds * 1000)
            upstream.soTimeout = ConnectGuard.seconds * 1000
            handshake(upstream)
            upstream.soTimeout = 0
            sockets += client; sockets += upstream
            thread(isDaemon = true) { pipe(client.getInputStream(), upstream.getOutputStream(), client, upstream) }
            pipe(upstream.getInputStream(), client.getOutputStream(), upstream, client)
        } catch (e: Exception) {
            runCatching { client.close() }; runCatching { upstream.close() }
        }
    }

    private fun pipe(from: InputStream, to: OutputStream, a: Socket, b: Socket) {
        try {
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = from.read(buf)
                if (n < 0) break
                to.write(buf, 0, n); to.flush()
            }
        } catch (e: Exception) {
        } finally {
            runCatching { a.close() }; runCatching { b.close() }
            sockets -= a; sockets -= b
        }
    }

    private fun handshake(s: Socket) = when (proxy.kind) {
        ProxyKind.SOCKS5 -> socks5(s)
        ProxyKind.HTTP -> httpConnect(s)
    }

    private fun socks5(s: Socket) {
        val out = s.getOutputStream(); val inp = s.getInputStream()
        val useAuth = proxy.user.isNotEmpty()
        out.write(if (useAuth) byteArrayOf(5, 2, 0, 2) else byteArrayOf(5, 1, 0)); out.flush()
        val greet = readN(inp, 2)
        if (greet[0].toInt() != 5) throw java.io.IOException("not a SOCKS5 proxy")
        when (greet[1].toInt() and 0xFF) {
            0 -> {}
            2 -> {
                val u = proxy.user.toByteArray(); val p = (password ?: "").toByteArray()
                out.write(byteArrayOf(1, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p); out.flush()
                if (readN(inp, 2)[1].toInt() != 0) throw java.io.IOException("SOCKS5 authentication failed")
            }
            else -> throw java.io.IOException("SOCKS5: no acceptable authentication method")
        }
        val host = targetHost.toByteArray()
        out.write(byteArrayOf(5, 1, 0, 3, host.size.toByte()) + host + byteArrayOf((targetPort shr 8).toByte(), targetPort.toByte())); out.flush()
        val head = readN(inp, 4)
        if (head[1].toInt() != 0) throw java.io.IOException("SOCKS5: connect failed, code ${head[1].toInt() and 0xFF}")
        when (head[3].toInt()) {
            1 -> readN(inp, 4 + 2)
            4 -> readN(inp, 16 + 2)
            3 -> readN(inp, (readN(inp, 1)[0].toInt() and 0xFF) + 2)
        }
    }

    private fun httpConnect(s: Socket) {
        val out = s.getOutputStream(); val inp = s.getInputStream()
        val auth = if (proxy.user.isNotEmpty()) "Proxy-Authorization: Basic " + Base64.getEncoder().encodeToString("${proxy.user}:${password ?: ""}".toByteArray()) + "\r\n" else ""
        out.write("CONNECT $targetHost:$targetPort HTTP/1.1\r\nHost: $targetHost:$targetPort\r\n$auth\r\n".toByteArray()); out.flush()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val b = inp.read()
            if (b < 0) throw java.io.IOException("HTTP proxy closed the connection")
            head.append(b.toChar())
            if (head.length > 16 * 1024) throw java.io.IOException("HTTP proxy: response too long")
        }
        val status = head.lineSequence().first().split(" ").getOrNull(1)?.toIntOrNull()
        if (status != 200) throw java.io.IOException("HTTP proxy: ${head.lineSequence().first()}")
    }

    private fun readN(inp: InputStream, n: Int): ByteArray {
        val b = ByteArray(n); var got = 0
        while (got < n) { val r = inp.read(b, got, n - got); if (r < 0) throw java.io.IOException("proxy closed the connection"); got += r }
        return b
    }

    override fun close() {
        runCatching { server.close() }
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
    }
}
