package avianfire

import java.util.concurrent.ConcurrentHashMap

/** Что Vpns спрашивает у интерфейса, пока vpn2port ждёт решения пользователя. */
interface VpnUi {
    fun waiting(code: String?, cancel: () -> Unit): AutoCloseable
}

/** Ссылка туннеля на подключённый VPN; [close] освобождает её. */
class VpnLease internal constructor(internal val appId: String, val socks: VpnSocks) : AutoCloseable {
    val port: Int get() = socks.port
    private val open = java.util.concurrent.atomic.AtomicBoolean(true)
    override fun close() { if (open.getAndSet(false)) Vpns.release(this) }
}

/**
 * VPN L2TP/IPsec. Настраивает, хранит и держит его приложение `vpn2port` ([Vpn2portApp]); здесь от VPN есть только название и его id в
 * приложении ([VpnEntry]), а снаружи это SOCKS5 на 127.0.0.1 со входом, своим на каждое подключение (docs/ssh/vpn.md). Все функции,
 * кроме [connecting], ждут ответа приложения: не вызывать из потока интерфейса.
 */
object Vpns {
    private const val APP_KEY = "vpn2port-app-key"

    /** Окно ожидания решения; подставляется приложением. */
    @Volatile var ui: VpnUi? = null

    /** Сокет и запуск подменяются в тестах. */
    @Volatile internal var app: Vpn2portApp = Vpn2portApp(
        VpnTools.appSocket(), { VpnTools.launchApp() },
        { SecretStore.app.get(APP_KEY) },
        { check(SecretStore.app.put(APP_KEY, it)) { t("secret.saveFailed", SecretStore.app.lastError ?: "") } },
        { code, cancel -> ui?.waiting(code, cancel) ?: AutoCloseable {} },
    )

    /** Получал ли AvianFire доступ: тогда список можно спросить, не вызывая окно разрешения. */
    val paired: Boolean get() = SecretStore.app.has(APP_KEY)

    /** Идущие подключения: id в приложении и время начала. */
    private val pending = ConcurrentHashMap<String, Long>()
    /** Подъём и отключение одного VPN идут по очереди. */
    private val locks = ConcurrentHashMap<String, Any>()
    private fun lockOf(appId: String): Any = locks.computeIfAbsent(appId) { Any() }
    /** Сколько туннелей идёт через VPN. */
    private val refs = ConcurrentHashMap<String, Int>()

    /** Подключает VPN записи [id] для туннеля (или берёт уже подключённый). Долго: идёт установка связи. */
    fun acquire(id: String): VpnLease {
        val v = Servers.vpn(id) ?: throw IllegalStateException(t("vpn.err.missing"))
        check(v.appId.isNotEmpty()) { t("vpn.app.err.notTransferred", v.name) }
        return synchronized(lockOf(v.appId)) {
            val socks = app.socks(v.appId) ?: try {
                pending[v.appId] = System.currentTimeMillis()
                app.acquire(v.appId)
            } finally {
                pending.remove(v.appId)
            }
            refs.merge(v.appId, 1, Int::plus)
            VpnLease(v.appId, socks)
        }
    }

    /** Жива ли ссылка: VPN подключён и слушает тот же порт. */
    fun isValid(lease: VpnLease): Boolean = app.socks(lease.appId)?.port == lease.port

    /** После последнего туннеля VPN отпускается сразу: приложение само держит его ещё около минуты. */
    internal fun release(lease: VpnLease) = synchronized(lockOf(lease.appId)) {
        if ((refs.merge(lease.appId, -1, Int::plus) ?: 0) <= 0) { refs.remove(lease.appId); app.release(lease.appId) }
    }

    /** Сколько секунд идёт самое долгое из идущих подключений; `null`, если ни одно не идёт. */
    fun connectingSeconds(): Long? = pending.values.minOrNull()?.let { (System.currentTimeMillis() - it) / 1000 }

    /**
     * Переносит настройки в приложение и оставляет здесь от перенесённых только название и связь: пароли и общие ключи удаляются.
     * Возвращает пары «запись, её id в приложении»; ничего не меняет, это делает [Servers.linkVpns] в потоке интерфейса.
     */
    fun transfer(entries: List<VpnEntry>, secrets: (String) -> String?): Map<VpnEntry, String> {
        // без пароля и ключа новую запись приложение не примет и отклонит весь список
        val offers = entries.map { v ->
            VpnOffer(v.id, v.name, v.host, v.loginUser, secrets(v.loginSecretId).orEmpty(), secrets(v.pskSecretId).orEmpty(), v.port)
        }.filter { it.password.isNotEmpty() && it.psk.isNotEmpty() }
        check(offers.isNotEmpty()) { t("vpn.err.secret") }
        val ids = app.transfer(offers)
        return entries.mapNotNull { v -> ids[v.id]?.let { v to it } }.toMap()
    }

    /** Выход из приложения: закрытие соединения отпускает все VPN. */
    fun closeAll() = app.close()
}
