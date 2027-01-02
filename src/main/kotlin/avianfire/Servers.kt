package avianfire

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

/*
 * Серверы, серверы БД, связка ключей и SSH-туннели (модель и решения: docs/ssh/servers-tunnels.md).
 * Здесь данные и их хранение; сам туннель в SshTunnels.kt. Секреты (пароли, passphrase) лежат в SecretStore, в файлах только их id.
 */

/** Как входить: пароль, файл приватного ключа (с passphrase или без) или ssh-agent. У Firebird-входа значение не используется (всегда пароль). */
@Serializable
enum class Auth { PASSWORD, KEY, AGENT }

@Serializable
enum class ProxyKind { SOCKS5, HTTP }

/** Прокси в готовом виде для туннеля: как дойти до узла от предыдущего звена. Пароль в SecretStore под [secretId]. Хранится как [ProxyEntry]. */
@Serializable
class ProxySpec(
    var kind: ProxyKind = ProxyKind.SOCKS5,
    var host: String = "",
    var port: Int = 1080,
    var user: String = "",
    var secretId: String = "",
    /** Не прокси из списка, а VPN ([VpnEntry]): адрес и порт SOCKS5 появляются, когда туннель поднимет VPN; [host] тогда его название. */
    var vpnId: String = "",
) {
    val secretKey: String get() = secretId.ifEmpty { UUID.randomUUID().toString().also { secretId = it } }
    fun copyOf() = ProxySpec(kind, host, port, user, secretId, vpnId)
}

/**
 * VPN L2TP/IPsec из приложения `vpn2port`: здесь только название и [appId], на [id] ссылаются серверы и туннели. Остальные поля это
 * настройки из прежних версий, пока их не перенесли или не удалили ([legacy]); пароль и общий ключ в SecretStore.
 */
@Serializable
class VpnEntry(
    var id: String = UUID.randomUUID().toString(),
    var name: String = "",
    var host: String = "",
    var user: String = "",
    var secretId: String = UUID.randomUUID().toString(),
    var pskSecretId: String = UUID.randomUUID().toString(),
    var port: Int = 0,
    /** Запись связки со входом; пусто: собственные [user] и [secretId]. */
    var keychainId: String = "",
    /** Этот VPN в приложении vpn2port; пусто: не перенесён. */
    var appId: String = "",
) {
    override fun toString() = name
    val legacy: Boolean get() = host.isNotEmpty()
    /** Пользователь и id секрета пароля с учётом связки. */
    val loginUser: String get() = Servers.keychainEntry(keychainId)?.credential?.user ?: user
    val loginSecretId: String get() = Servers.keychainEntry(keychainId)?.credential?.secretId ?: secretId
}

/** Запись списка прокси: серверы и серверы БД выбирают её по [id]. Пароль в SecretStore под [secretId]. */
@Serializable
class ProxyEntry(
    var id: String = UUID.randomUUID().toString(),
    var name: String = "",
    var kind: ProxyKind = ProxyKind.SOCKS5,
    var host: String = "",
    var port: Int = 1080,
    var user: String = "",
    var secretId: String = "",
    /** Запись связки со входом (пароль); пусто: собственные [user] и [secretId]. */
    var keychainId: String = "",
) {
    override fun toString() = name
    /** Прокси для туннеля: вход из связки, если выбран, иначе собственный. */
    fun toSpec(): ProxySpec {
        val c = Servers.keychainEntry(keychainId)?.credential
        return if (c != null) ProxySpec(kind, host, port, c.user, c.secretId) else ProxySpec(kind, host, port, user, secretId)
    }
}

/**
 * Вход: либо запись связки ([keychainId]), либо собственные данные. Секрет (пароль или passphrase ключа) в SecretStore под [secretId];
 * для ключа [keyPath] это путь к файлу приватного ключа (сам ключ не копируется).
 */
@Serializable
class Credential(
    var keychainId: String = "",
    var user: String = "",
    var auth: Auth = Auth.PASSWORD,
    var keyPath: String = "",
    var secretId: String = "",
) {
    val secretKey: String get() = secretId.ifEmpty { UUID.randomUUID().toString().also { secretId = it } }
    val fromKeychain: Boolean get() = keychainId.isNotEmpty()
    fun copyOf() = Credential(keychainId, user, auth, keyPath, secretId)
}

/** Запись связки ключей: вход (пользователь, способ, секрет), который выбирают серверы, серверы БД и базы. Для Firebird подходят записи со способом «Пароль». */
@Serializable
class KeychainEntry(
    var id: String = UUID.randomUUID().toString(),
    var name: String = "",
    var credential: Credential = Credential(),
) {
    override fun toString() = name
}

/** Сервер: машина (хост, порт SSH, SSH-вход). Про Firebird не знает. [viaId] другой сервер, через который идёт SSH (цепочка). */
@Serializable
class Server(
    var id: String = UUID.randomUUID().toString(),
    var name: String = "",
    var host: String = "",
    var sshPort: Int = 22,
    var login: Credential = Credential(),
    var proxyId: String = "",
    var viaId: String = "",
    /** Цвет метки в верхней строке окна (`#RRGGBB`); `null`: без метки. */
    var color: String? = null,
    /** Пароль `sudo` в [SecretStore] под этим id (пусто: не задан); терминал предлагает его пунктом меню «Вставить пароль sudo». */
    var sudoSecretId: String = "",
    /** Ходить через VPN ([VpnEntry]) вместо прокси; как и прокси, только у первого звена. */
    var vpnId: String = "",
    /** Прежнее поле (прокси внутри сервера): только для переноса старых файлов ([Servers.migrate]). */
    var proxy: ProxySpec? = null,
) {
    override fun toString() = name
}

/** Максимум звеньев цепочки (защита от ошибок в данных: циклы запрещены при сохранении, этот предел страхует чтение). */
const val MAX_CHAIN = 8

/** Значение порта «выбрать свободный». */
const val AUTO_PORT = "auto"

/**
 * Проброс порта через SSH: локальный порт [localPort] (число или `auto`) на этом компьютере → [remoteHost]:[remotePort] с точки зрения
 * сервера [serverId] (пусто: `127.0.0.1` на самом сервере). Самостоятельная запись: годится для чего угодно, не только для Firebird,
 * а фиксированный порт можно использовать и из других программ. [lastAutoPort] последний занятый порт при `auto` (проверяется первым).
 */
@Serializable
class PortForward(
    var id: String = UUID.randomUUID().toString(),
    var name: String = "",
    var serverId: String = "",
    var localPort: String = AUTO_PORT,
    var remoteHost: String = "",
    var remotePort: Int = 3050,
    var lastAutoPort: Int = 0,
    /** Проброс через VPN ([VpnEntry]) вместо сервера SSH: тогда [serverId] пуст, а [remoteHost] это адрес за VPN. */
    var vpnId: String = "",
) {
    override fun toString() = name
    val auto: Boolean get() = localPort.isBlank() || localPort.trim().equals(AUTO_PORT, ignoreCase = true)
    /** Фиксированный локальный порт; `null` при `auto`; `-1`, если записано что-то непонятное. */
    val fixedPort: Int? get() = if (auto) null else localPort.trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: -1
}

/**
 * Сервер БД: Firebird, к которому подключаются базы: либо прямо ([host], [fbPort], при необходимости прокси [proxyId]), либо через проброс
 * [forwardId] (тогда адрес и порт берутся из него). Драйвер и вход по умолчанию. Поля [serverId], [tunnelPort], [gatewayHost], [lastAutoPort]
 * остались от прежней модели (туннель внутри сервера БД) и нужны только для переноса старых файлов ([Servers.migrate]).
 */
@Serializable
class DbServer(
    var id: String = UUID.randomUUID().toString(),
    var name: String = "",
    var host: String = "",
    var fbPort: Int = 3050,
    var forwardId: String = "",
    var engine: String = Engines.DEFAULT_ID,
    var login: Credential = Credential(),
    var proxyId: String = "",
    /** Ходить через VPN ([VpnEntry]) при прямом подключении, вместо прокси. */
    var vpnId: String = "",
    /** Прежнее поле (прокси внутри сервера БД): только для переноса старых файлов ([Servers.migrate]). */
    var proxy: ProxySpec? = null,
    var serverId: String = "",
    var tunnelPort: String = "",
    var gatewayHost: String = "",
    var lastAutoPort: Int = 0,
) {
    override fun toString() = name

    companion object { const val AUTO_PORT = avianfire.AUTO_PORT }
}

/** Одно звено маршрута: SSH-сервер, как к нему дойти и под кем войти (в записи базы и в маршруте сервера БД). */
@Serializable
class HopSpec(
    var host: String = "",
    var port: Int = 22,
    var login: Credential = Credential(),
    var proxy: ProxySpec? = null,
) {
    fun copyOf() = HopSpec(host, port, login.copyOf(), proxy?.copyOf())
}

/**
 * Маршрут до Firebird через SSH: звенья по порядку от компьютера, порт на этом компьютере ([tunnelPort]: число или `auto`), хост Firebird
 * с точки зрения последнего звена ([gatewayHost], пусто: `127.0.0.1`), порт Firebird и прокси до него. Свой маршрут может быть у базы без
 * сервера БД (режим «Нет»); маршрут сервера БД собирает [Servers.routeOf].
 */
@Serializable
class RouteSpec(
    val hops: MutableList<HopSpec> = mutableListOf(),
    var tunnelPort: String = DbServer.AUTO_PORT,
    var gatewayHost: String = "",
    var fbPort: Int = 3050,
    var fbProxy: ProxySpec? = null,
    var lastAutoPort: Int = 0,
) {
    fun copyOf() = RouteSpec(hops.map { it.copyOf() }.toMutableList(), tunnelPort, gatewayHost, fbPort, fbProxy?.copyOf(), lastAutoPort)
    val auto: Boolean get() = tunnelPort.trim().equals(DbServer.AUTO_PORT, ignoreCase = true) || tunnelPort.isBlank()
    val fixedPort: Int? get() = if (auto) null else tunnelPort.trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: -1
}

@Serializable
class KnownHost(var host: String = "", var port: Int = 22, var fingerprint: String = "", var type: String = "", var added: Long = 0) {
    val key: String get() = "$host:$port"
}

@Serializable
class ServerBook(
    val servers: MutableList<Server> = mutableListOf(),
    val proxies: MutableList<ProxyEntry> = mutableListOf(),
    val vpns: MutableList<VpnEntry> = mutableListOf(),
    val forwards: MutableList<PortForward> = mutableListOf(),
    val dbServers: MutableList<DbServer> = mutableListOf(),
    val keychain: MutableList<KeychainEntry> = mutableListOf(),
    val knownHosts: MutableList<KnownHost> = mutableListOf(),
    /** Начальные записи (связка «Firebird по умолчанию») уже создавались: удалённые пользователем не возвращаются. */
    var seeded: Boolean = false,
)

/**
 * Серверы, серверы БД, связка ключей и известные хосты одним файлом `servers.json` папки настроек (по смыслу четыре списка, меняются
 * вместе: удаление записи правит ссылки на неё). Секреты не здесь, а в [SecretStore].
 */
object Servers {
    private val json = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }
    @Volatile private var path: Path? = null
    private val file: Path get() = path ?: AppDirs.file("servers.json")

    @Volatile private var loaded: ServerBook? = null

    /** Для тестов: другой файл. */
    fun useFile(p: Path?) { path = p; loaded = null }

    @Synchronized
    fun book(): ServerBook {
        loaded?.let { return it }
        val b = if (!Files.exists(file)) ServerBook() else try {
            json.decodeFromString<ServerBook>(Files.readString(file))
        } catch (e: Exception) {
            // Нечитаемый файл не затираем, а откладываем в сторону (как databases.json)
            runCatching { Files.move(file, file.resolveSibling(file.fileName.toString() + ".bad"), StandardCopyOption.REPLACE_EXISTING) }
            ServerBook()
        }
        loaded = b
        if (migrate(b)) save()
        return b
    }

    /**
     * Переносит старые данные: сервер БД с туннелем внутри (сервер, порт проброса, хост для шлюза) становится пробросом и сервером БД, который на
     * него ссылается; сервер БД без туннеля получает хост своего сервера. Возвращает `true`, если что-то изменилось.
     */
    internal fun migrate(b: ServerBook): Boolean {
        var changed = false
        // прокси, заданные внутри сервера или сервера БД, становятся записями списка (одинаковые сливаются)
        fun entryFor(p: ProxySpec): ProxyEntry {
            b.proxies.firstOrNull { it.kind == p.kind && it.host.equals(p.host, true) && it.port == p.port && it.user == p.user && it.secretId == p.secretId }?.let { return it }
            return ProxyEntry(name = "${p.host}:${p.port}", kind = p.kind, host = p.host, port = p.port, user = p.user, secretId = p.secretId).also { b.proxies += it }
        }
        // туннели без фиксированного порта («auto» в старых файлах) получают конкретный порт: следующий свободный после наибольшего используемого
        for (f in b.forwards.filter { it.auto }) { f.localPort = nextTunnelPort(b.forwards).toString(); f.lastAutoPort = 0; changed = true }
        for (srv in b.servers) srv.proxy?.let { p -> if (p.host.isNotBlank()) srv.proxyId = entryFor(p).id; srv.proxy = null; changed = true }
        for (d in b.dbServers) d.proxy?.let { p -> if (p.host.isNotBlank()) d.proxyId = entryFor(p).id; d.proxy = null; changed = true }
        for (d in b.dbServers.filter { it.serverId.isNotEmpty() }) {
            val srv = b.servers.firstOrNull { it.id == d.serverId }
            if (d.tunnelPort.isNotBlank() && srv != null) {
                val f = PortForward(name = d.name, serverId = srv.id, localPort = d.tunnelPort, remoteHost = d.gatewayHost, remotePort = d.fbPort, lastAutoPort = d.lastAutoPort)
                b.forwards += f
                d.forwardId = f.id
            } else {
                d.host = srv?.host.orEmpty()
            }
            d.serverId = ""; d.tunnelPort = ""; d.gatewayHost = ""; d.lastAutoPort = 0
            changed = true
        }
        return changed
    }

    /** Наименьший порт, от которого ведётся подбор локального порта туннеля, если ни один ещё не задан. */
    const val TUNNEL_PORT_BASE = 13050

    /**
     * Следующий свободный локальный порт туннеля: после наибольшего из уже заданных у туннелей (если их нет, от [TUNNEL_PORT_BASE]);
     * занятые другим туннелем или чужой программой на 127.0.0.1 пропускаются.
     */
    fun nextTunnelPort(existing: List<PortForward> = forwards): Int {
        val used = existing.mapNotNull { it.fixedPort?.takeIf { p -> p > 0 } }.toSet()
        // порты VPN заняты, но счёт туннелей не сдвигают: у них свой диапазон
        fun free(p: Int) = p !in used && runCatching { java.net.ServerSocket(p, 0, java.net.InetAddress.getLoopbackAddress()).use { true } }.getOrDefault(false)
        var p = (used.maxOrNull() ?: (TUNNEL_PORT_BASE - 1)) + 1
        while (p <= 65535) { if (free(p)) return p; p++ }
        p = TUNNEL_PORT_BASE
        while (p < 65535) { if (free(p)) return p; p++ }
        error(t("srv.err.noFreePort"))
    }

    @Synchronized
    fun save() {
        val b = book()
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling(file.fileName.toString() + ".tmp")
        Files.writeString(tmp, json.encodeToString(b))
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    val servers: List<Server> get() = book().servers
    val proxies: List<ProxyEntry> get() = book().proxies
    val forwards: List<PortForward> get() = book().forwards
    val vpns: List<VpnEntry> get() = book().vpns

    fun vpn(id: String): VpnEntry? = id.takeIf { it.isNotEmpty() }?.let { book().vpns.firstOrNull { v -> v.id == id } }

    /** Как дойти до первого звена или до Firebird напрямую: через VPN, через прокси или (`null`) без них. */
    fun accessSpec(proxyId: String, vpnId: String): ProxySpec? =
        vpn(vpnId)?.let { ProxySpec(host = it.name, port = 0, vpnId = it.id) } ?: proxy(proxyId)?.toSpec()

    /** Запись для VPN приложения: уже заведённая (со своим прежним названием) или новая с названием из приложения. */
    fun linkVpn(appId: String, name: String): VpnEntry {
        val v = book().vpns.firstOrNull { it.appId == appId && !it.legacy } ?: VpnEntry(name = name, appId = appId).also { book().vpns += it; save() }
        return v
    }

    /** Перенесённые в приложение: остаются название и связь, настройки и свои секреты удаляются (записи связки ключей не трогаются). */
    fun linkVpns(ids: Map<VpnEntry, String>, secrets: SecretStore = SecretStore.app) {
        ids.forEach { (v, appId) ->
            v.appId = appId
            secrets.remove(v.secretId); secrets.remove(v.pskSecretId)
            v.host = ""; v.user = ""; v.port = 0; v.keychainId = ""
        }
        save()
    }

    fun removeVpn(id: String, entries: List<DbEntry> = emptyList(), secrets: SecretStore = SecretStore.app) {
        val v = book().vpns.firstOrNull { it.id == id } ?: return
        // пробросы через него удаляются, как при удалении сервера SSH: их серверы СУБД и базы переходят на прямой адрес
        for (f in forwards.filter { it.vpnId == id }) removeForward(f.id, entries)
        servers.filter { it.vpnId == id }.forEach { it.vpnId = "" }
        dbServers.filter { it.vpnId == id }.forEach { it.vpnId = "" }
        secrets.remove(v.secretId); secrets.remove(v.pskSecretId)
        book().vpns.remove(v)
        save()
    }
    val dbServers: List<DbServer> get() = book().dbServers
    val keychain: List<KeychainEntry> get() = book().keychain

    fun server(id: String): Server? = book().servers.firstOrNull { it.id == id }
    fun proxy(id: String): ProxyEntry? = id.takeIf { it.isNotEmpty() }?.let { book().proxies.firstOrNull { p -> p.id == id } }
    fun forward(id: String): PortForward? = id.takeIf { it.isNotEmpty() }?.let { book().forwards.firstOrNull { f -> f.id == id } }
    fun dbServer(id: String): DbServer? = book().dbServers.firstOrNull { it.id == id }
    fun keychainEntry(id: String): KeychainEntry? = book().keychain.firstOrNull { it.id == id }

    /**
     * Цепочка SSH до [server]: сначала самый внешний сервер, последним сам [server]. Цикл или слишком длинная цепочка это
     * [IllegalStateException] (циклы запрещены при сохранении, но файл могли поправить руками); ссылка на удалённый сервер тоже.
     */
    fun chain(server: Server): List<Server> {
        val result = ArrayList<Server>()
        var cur: Server? = server
        while (cur != null) {
            check(result.none { it.id == cur.id }) { t("servers.cycle", cur.name) }
            check(result.size < MAX_CHAIN) { t("servers.chainTooLong", MAX_CHAIN) }
            result += cur
            cur = if (cur.viaId.isEmpty()) null else (server(cur.viaId) ?: error(t("servers.viaMissing", cur.name)))
        }
        return result.reversed()
    }

    /** Нельзя ли выбрать [via] в «Через сервер» у [server]: цепочка от [via] не должна приводить к самому [server]. */
    fun canVia(server: Server, via: Server): Boolean = runCatching { chain(via).none { it.id == server.id } }.getOrDefault(false)

    /** Где используется запись: число баз, серверов БД, серверов и пробросов (для подтверждения удаления). */
    class Usage(val dbs: Int = 0, val dbServers: Int = 0, val servers: Int = 0, val forwards: Int = 0, val proxies: Int = 0, val vpns: Int = 0) {
        val total: Int get() = dbs + dbServers + servers + forwards + proxies + vpns
    }

    // ---------- ссылки из реестра баз ----------

    /** Базы реестра, использующие проброс [id] (сами или через сервер БД). */
    fun dbsOfForward(id: String, entries: List<DbEntry>): List<DbEntry> =
        entries.filter { e -> e.forwardId == id || dbServer(e.dbServerId)?.forwardId == id }

    fun dbsOf(dbServerId: String, entries: List<DbEntry>): List<DbEntry> = entries.filter { it.dbServerId == dbServerId }

    fun usageOfServer(id: String, entries: List<DbEntry>): Usage {
        val fw = forwards.filter { it.serverId == id }
        return Usage(
            dbs = fw.flatMap { dbsOfForward(it.id, entries) }.distinct().size,
            dbServers = dbServers.count { d -> fw.any { it.id == d.forwardId } },
            servers = servers.count { it.viaId == id }, forwards = fw.size,
        )
    }

    fun usageOfForward(id: String, entries: List<DbEntry>) = Usage(dbs = dbsOfForward(id, entries).size, dbServers = dbServers.count { it.forwardId == id })

    fun usageOfProxy(id: String) = Usage(dbServers = dbServers.count { it.proxyId == id }, servers = servers.count { it.proxyId == id })

    fun usageOfDbServer(id: String, entries: List<DbEntry>) = Usage(dbs = dbsOf(id, entries).size)

    fun usageOfKeychain(id: String, entries: List<DbEntry>) = Usage(
        dbs = entries.count { it.keychainId == id },
        dbServers = dbServers.count { it.login.keychainId == id },
        servers = servers.count { it.login.keychainId == id },
        proxies = proxies.count { it.keychainId == id },
        vpns = vpns.count { it.keychainId == id },
    )

    // ---------- разрешение входа ----------

    /**
     * Вход с учётом связки: данные записи, если выбрана она, иначе собственные. Пользователь, заданный в самом входе поверх записи (у ключа и агента),
     * важнее пользователя записи. Нет записи (удалили руками) это [IllegalStateException].
     */
    fun effective(c: Credential): Credential {
        if (!c.fromKeychain) return c
        val e = keychainEntry(c.keychainId)?.credential ?: error(t("servers.keychainMissing"))
        return if (c.user.isBlank() || c.user == e.user || e.auth == Auth.PASSWORD) e else e.copyOf().also { it.user = c.user }
    }

    /** Секрет входа (пароль или passphrase) из хранилища; `null`, если не сохранён. Для записи связки секрет лежит под её собственным id. */
    fun secretOf(c: Credential, secrets: (String) -> String? = { SecretStore.app.get(it) }): String? =
        secrets(effective(c).secretId.ifEmpty { return null })

    fun hasSecret(c: Credential, secrets: SecretStore = SecretStore.app): Boolean =
        effective(c).secretId.let { it.isNotEmpty() && secrets.has(it) }

    // ---------- что у базы на самом деле (сервер БД и проброс, если выбраны) ----------

    /** Адрес Firebird для показа: хост сервера, если проброс ведёт на сам сервер (`127.0.0.1`), иначе удалённый хост проброса. */
    fun targetHost(f: PortForward): String = f.remoteHost.ifBlank { server(f.serverId)?.host.orEmpty() }

    fun hostOf(d: DbServer): String = forward(d.forwardId)?.let { targetHost(it) } ?: d.host
    fun portOf(d: DbServer): Int = forward(d.forwardId)?.remotePort ?: d.fbPort

    /** Сервер БД на этом компьютере без туннеля: файлы баз можно выбирать в окне открытия файла. */
    fun isLocal(d: DbServer): Boolean = d.forwardId.isEmpty() && hostOf(d).lowercase() in setOf("localhost", "127.0.0.1", "::1")

    /** Маршрут туннеля одной строкой: «локальный порт → сервер:порт» или «локальный порт → сервер → адрес:порт», если проброс идёт не на сам сервер. */
    fun describeForward(f: PortForward, local: String = f.localPort): String {
        if (f.vpnId.isNotEmpty()) return "$local → VPN ${vpn(f.vpnId)?.name ?: "?"} → ${f.remoteHost}:${f.remotePort}"
        val server = server(f.serverId)?.name ?: "?"
        return "$local → " + if (f.remoteHost.isBlank()) "$server:${f.remotePort}" else "$server → ${f.remoteHost}:${f.remotePort}"
    }

    /** Хост, порт и драйвер базы с учётом выбранных сервера БД и проброса. */
    fun hostOf(e: DbEntry): String = dbServer(e.dbServerId)?.let { hostOf(it) } ?: forward(e.forwardId)?.let { targetHost(it) } ?: e.host
    fun portOf(e: DbEntry): Int = dbServer(e.dbServerId)?.let { portOf(it) } ?: forward(e.forwardId)?.remotePort ?: e.port
    fun engineIdOf(e: DbEntry): String = dbServer(e.dbServerId)?.engine ?: e.engine

    /** Описание маршрута: «через a:22 → b:22, порт auto» или «через прокси host:port». */
    fun describe(r: RouteSpec): String {
        val port = if (r.auto) t("srv.port.auto") else r.tunnelPort
        if (r.hops.isEmpty() && r.fbProxy?.vpnId?.isNotEmpty() == true) return t("vpn.route", r.fbProxy?.host.orEmpty())
        return if (r.hops.isEmpty()) t("srv.route.proxyOnly", r.fbProxy?.host.orEmpty(), r.fbProxy?.port ?: 0)
        else t("srv.route.text", r.hops.joinToString(" → ") { "${it.host}:${it.port}" }, port)
    }

    /** Описание маршрута базы для карточки; `null`, если подключение прямое. */
    fun routeText(e: DbEntry): String? {
        // туннель выбран у сервера БД или у самой базы: показывается его маршрут, как в списке «Туннели»
        forward(dbServer(e.dbServerId)?.forwardId ?: e.forwardId)?.let { return describeForward(it) }
        return runCatching { requestOf(e)?.route }.getOrNull()?.let { describe(it) }
    }

    // ---------- вход Firebird у базы ----------

    /** Пользователь, под которым база входит в Firebird: запись связки, вход по умолчанию сервера БД или собственный. */
    fun loginUser(e: DbEntry): String = loginSource(e)?.user ?: e.user

    /** Сохранённый пароль базы из хранилища (собственный, из связки или от сервера БД); `null`, если не сохранён. */
    fun savedPassword(e: DbEntry, secrets: SecretStore = SecretStore.app): String? {
        val src = loginSource(e) ?: return secrets.get(e.secretId)
        return src.secretId.takeIf { it.isNotEmpty() }?.let { secrets.get(it) }
    }

    fun hasSavedPassword(e: DbEntry, secrets: SecretStore = SecretStore.app): Boolean {
        val src = loginSource(e) ?: return secrets.has(e.secretId)
        return src.secretId.isNotEmpty() && secrets.has(src.secretId)
    }

    /** Вход, заданный записью связки или сервером БД; `null`: у базы собственный. Удалённые записи не ломают чтение (тогда собственный). */
    private fun loginSource(e: DbEntry): Credential? = when {
        e.keychainId.isNotEmpty() -> keychainEntry(e.keychainId)?.credential
        e.useServerLogin && e.dbServerId.isNotEmpty() -> dbServer(e.dbServerId)?.let { effective(it.login) }
        else -> null
    }

    // ---------- маршруты ----------

    /** Маршрут проброса: звенья цепочки его сервера, локальный порт и цель. */
    fun routeOf(f: PortForward): RouteSpec {
        val server = server(f.serverId) ?: error(t("servers.serverMissing", f.name))
        val hops = chain(server).mapIndexed { i, srv ->
            // прокси первого звена от компьютера; у следующих «внутренние» прокси в первой версии не поддерживаются (поле заблокировано)
            HopSpec(srv.host, srv.sshPort, srv.login, if (i == 0) accessSpec(srv.proxyId, srv.vpnId) else null)
        }
        return RouteSpec(hops.toMutableList(), f.localPort, f.remoteHost, f.remotePort, null, f.lastAutoPort)
    }

    /** Маршрут до самого сервера SSH (без проброса порта): цепочка звеньев, последнее это [s]. */
    fun routeOf(s: Server): RouteSpec {
        val hops = chain(s).mapIndexed { i, srv -> HopSpec(srv.host, srv.sshPort, srv.login, if (i == 0) accessSpec(srv.proxyId, srv.vpnId) else null) }
        return RouteSpec(hops.toMutableList(), AUTO_PORT, "", 22, null, 0)
    }

    /**
     * Запрос на сессию сервера SSH для терминала и SFTP (ключ `ssh:<id>`: терминалы и файлы одного сервера делят цепочку, как базы делят
     * туннель). Только вход по цепочке: порт не пробрасывается, от сервера пересылка портов не требуется.
     */
    fun requestOf(s: Server): TunnelRequest = TunnelRequest("ssh:${s.id}", routeOf(s), "", s.name, probeOnly = true)

    /** Запрос на туннель проброса (ключ `fwd:<id>`: им пользуются и базы, и ручное открытие в разделе «Туннели»). */
    fun requestOf(f: PortForward): TunnelRequest {
        if (f.vpnId.isEmpty()) return TunnelRequest("fwd:${f.id}", routeOf(f), "", f.name, { p -> f.lastAutoPort = p; save() })
        // без звеньев SSH: локальный порт ретранслятора ведёт через SOCKS5 VPN прямо на адрес за ним
        val spec = accessSpec("", f.vpnId) ?: error(t("vpn.err.missing"))
        return TunnelRequest("fwd:${f.id}", RouteSpec(mutableListOf(), f.localPort, "", f.remotePort, spec, f.lastAutoPort), f.remoteHost, f.name, { p -> f.lastAutoPort = p; save() })
    }

    /**
     * Запрос на туннель сервера БД: его проброса; без проброса, но с прокси до Firebird, ретранслятор прокси (звеньев нет, ключ `srv:<id>`);
     * `null`, если подключение прямое.
     */
    fun requestOf(d: DbServer): TunnelRequest? {
        forward(d.forwardId)?.let { return requestOf(it) }
        val spec = accessSpec(d.proxyId, d.vpnId)?.takeIf { it.host.isNotBlank() } ?: return null
        return TunnelRequest("srv:${d.id}", RouteSpec(mutableListOf(), AUTO_PORT, "", d.fbPort, spec), d.host, d.name)
    }

    /** Сервер SSH, через который идёт туннель базы [e] (проброс её сервера БД или свой); `null`, если туннеля нет. Для «Терминал и файлы сервера». */
    fun sshServerOf(e: DbEntry): Server? {
        val d = dbServer(e.dbServerId)
        val f = if (d != null) forward(d.forwardId) else forward(e.forwardId)
        return f?.let { server(it.serverId) }
    }

    /** Запрос на туннель базы: сервера БД, если он выбран, иначе выбранного у самой базы проброса; `null`, если подключение прямое. */
    fun requestOf(e: DbEntry): TunnelRequest? {
        dbServer(e.dbServerId)?.let { return requestOf(it) }
        return forward(e.forwardId)?.let { requestOf(it) }
    }

    // ---------- удаление: данные записи копируются в связанные места как собственные ----------

    /** Собственный вход с копией данных [c] (с учётом связки); секрет перешифровывается под новый id (AAD). */
    private fun own(c: Credential, secrets: SecretStore): Credential {
        val e = effective(c)
        val n = Credential(user = e.user, auth = e.auth, keyPath = e.keyPath)
        e.secretId.takeIf { it.isNotEmpty() }?.let { id -> secrets.get(id)?.let { secrets.put(n.secretKey, it) } }
        return n
    }

    /**
     * Удаляет запись связки. Каждая ссылка получает собственный вход с копией данных; для Firebird-входа базы это её пользователь и
     * пароль (они меняются у всех баз, выбравших запись).
     */
    fun removeKeychain(id: String, entries: List<DbEntry>, secrets: SecretStore = SecretStore.app) {
        val entry = keychainEntry(id) ?: return
        servers.filter { it.login.keychainId == id }.forEach { it.login = own(it.login, secrets) }
        dbServers.filter { it.login.keychainId == id }.forEach { it.login = own(it.login, secrets) }
        proxies.filter { it.keychainId == id }.forEach { p -> val c = own(Credential(keychainId = id), secrets); p.keychainId = ""; p.user = c.user; p.secretId = c.secretId }
        vpns.filter { it.keychainId == id }.forEach { v -> val c = own(Credential(keychainId = id), secrets); v.keychainId = ""; v.user = c.user; v.secretId = c.secretId.ifEmpty { v.secretId } }
        for (e in entries) {
            if (e.keychainId == id) {
                e.keychainId = ""
                e.user = entry.credential.user
                entry.credential.secretId.takeIf { it.isNotEmpty() }?.let { sid -> secrets.get(sid)?.let { secrets.put(e.secretId, it) } }
            }
        }
        entry.credential.secretId.takeIf { it.isNotEmpty() }?.let { secrets.remove(it) }
        book().keychain.remove(entry)
        save()
    }

    /**
     * Удаляет сервер БД: каждая выбравшая его база получает хост, порт, драйвер как свои и тот же проброс (если он был), а вход по умолчанию
     * (если база использовала его) пользователя и пароль как свои.
     */
    fun removeDbServer(id: String, entries: List<DbEntry>, secrets: SecretStore = SecretStore.app) {
        val d = dbServer(id) ?: return
        val login = effective(d.login)
        val host = hostOf(d); val port = portOf(d)
        for (e in entries.filter { it.dbServerId == id }) {
            e.host = host; e.port = port; e.engine = d.engine; e.forwardId = d.forwardId
            if (e.useServerLogin) {
                e.useServerLogin = false
                e.user = login.user
                login.secretId.takeIf { it.isNotEmpty() }?.let { sid -> secrets.get(sid)?.let { secrets.put(e.secretId, it) } }
            }
            e.dbServerId = ""
        }
        book().dbServers.remove(d)
        save()
    }

    /**
     * Удаляет проброс: серверы БД и базы, которые его использовали, переходят на прямое подключение к его цели (`remoteHost:remotePort`,
     * хост сервера, если удалённый хост не задан).
     */
    fun removeForward(id: String, entries: List<DbEntry>) {
        val f = forward(id) ?: return
        val host = targetHost(f)
        for (d in dbServers.filter { it.forwardId == id }) { d.host = host; d.fbPort = f.remotePort; d.forwardId = "" }
        for (e in entries.filter { it.forwardId == id }) { e.host = host; e.port = f.remotePort; e.forwardId = "" }
        book().forwards.remove(f)
        save()
    }

    /** Удаляет прокси: серверы и серверы БД, которые его выбрали, переходят на подключение без прокси. */
    fun removeProxy(id: String, secrets: SecretStore = SecretStore.app) {
        val p = proxy(id) ?: return
        servers.filter { it.proxyId == id }.forEach { it.proxyId = "" }
        dbServers.filter { it.proxyId == id }.forEach { it.proxyId = "" }
        p.secretId.takeIf { it.isNotEmpty() }?.let { secrets.remove(it) }
        book().proxies.remove(p)
        save()
    }

    /** Удаляет сервер: его проброс(ы) удаляются как выше, цепочки через него разрываются. */
    fun removeServer(id: String, entries: List<DbEntry>) {
        val s = server(id) ?: return
        for (f in forwards.filter { it.serverId == id }) removeForward(f.id, entries)
        servers.filter { it.viaId == id }.forEach { it.viaId = "" }
        s.sudoSecretId.takeIf { it.isNotEmpty() }?.let { SecretStore.app.remove(it) }
        book().servers.remove(s)
        save()
    }

    // ---------- известные хосты ----------

    fun knownHost(host: String, port: Int): KnownHost? = book().knownHosts.firstOrNull { it.host.equals(host, true) && it.port == port }

    @Synchronized
    fun trustHost(host: String, port: Int, fingerprint: String, type: String) {
        val b = book()
        b.knownHosts.removeAll { it.host.equals(host, true) && it.port == port }
        b.knownHosts += KnownHost(host, port, fingerprint, type, System.currentTimeMillis())
        save()
    }

    @Synchronized
    fun forgetHost(host: String, port: Int) {
        if (book().knownHosts.removeAll { it.host.equals(host, true) && it.port == port }) save()
    }
}
