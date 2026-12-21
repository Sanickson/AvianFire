package avianfire

import java.nio.file.Files
import java.nio.file.StandardCopyOption

/*
 * Переход на модель «у каждой базы выбран сервер БД»: раньше хост, порт, драйвер и туннель хранились в самой базе (режим «Нет»),
 * теперь они только у сервера БД. Базы без сервера привязываются к подходящему серверу (или для них создаётся новый), копии
 * файлов настроек сохраняются рядом.
 */
object ServerMigration {
    private val localHosts = setOf("localhost", "127.0.0.1", "::1")

    /** Что будет сделано: сколько баз привязывается и какие серверы БД создаются (имена). */
    class Plan(val databases: Int, val newServers: List<String>)

    /** Базы, у которых сервер БД не выбран (или запись удалена руками). */
    fun pending(entries: List<DbEntry>): List<DbEntry> = entries.filter { Servers.dbServer(it.dbServerId) == null }

    private fun matches(d: DbServer, e: DbEntry): Boolean =
        d.engine == e.engine && d.proxyId.isEmpty() && d.forwardId == e.forwardId && (e.forwardId.isNotEmpty() || (d.host.equals(e.host, true) && d.fbPort == e.port))

    private fun isDefaultLocal(e: DbEntry) =
        e.forwardId.isEmpty() && e.host.lowercase() in localHosts && e.port == 3050 && e.engine == Engines.DEFAULT_ID

    private fun nameFor(e: DbEntry, taken: Set<String>): String {
        val base = when {
            isDefaultLocal(e) -> t("srv.local.name")
            e.forwardId.isNotEmpty() -> Servers.forward(e.forwardId)?.name ?: "${e.host}:${e.port}"
            else -> "${e.host}:${e.port}"
        }.let { n -> if (e.engine == Engines.DEFAULT_ID) n else n + " (" + Engines.byId(e.engine).toString().substringAfter('(').substringBefore(')') + ")" }
        var name = base; var i = 2
        while (name.lowercase() in taken) name = "$base $i".also { i++ }
        return name
    }

    private fun serverFor(e: DbEntry, taken: MutableList<DbServer>, created: MutableList<DbServer>): DbServer =
        taken.firstOrNull { matches(it, e) } ?: DbServer(
            name = nameFor(e, taken.map { it.name.lowercase() }.toSet()), host = if (e.forwardId.isEmpty()) e.host else "", fbPort = if (e.forwardId.isEmpty()) e.port else 3050,
            forwardId = e.forwardId, engine = e.engine, login = Credential(user = "SYSDBA"),
        ).also { taken += it; created += it }

    fun plan(entries: List<DbEntry>): Plan {
        val todo = pending(entries)
        val created = ArrayList<DbServer>()
        val pool = Servers.dbServers.toMutableList()
        todo.forEach { serverFor(it, pool, created) }
        return Plan(todo.size, created.map { it.name })
    }

    /** Привязывает базы без сервера: подходящий по адресу, порту, драйверу и туннелю, иначе новый. Возвращает созданные серверы. */
    fun assign(entries: List<DbEntry>): List<DbServer> {
        val todo = pending(entries)
        if (todo.isEmpty()) return emptyList()
        val created = ArrayList<DbServer>()
        val pool = Servers.dbServers.toMutableList()
        for (e in todo) {
            val d = serverFor(e, pool, created)
            e.dbServerId = d.id
            // адрес, порт, драйвер и туннель теперь у сервера
            e.host = "localhost"; e.port = 3050; e.engine = Engines.DEFAULT_ID; e.forwardId = ""
        }
        Servers.book().dbServers += created
        Servers.save()
        return created
    }

    /** Список серверов БД не бывает пустым в новой установке: «Локальный» с настройками Firebird по умолчанию. */
    fun ensureLocal(): DbServer? {
        if (Servers.dbServers.isNotEmpty()) return null
        val d = DbServer(name = t("srv.local.name"), host = "localhost", fbPort = 3050, login = Credential(user = "SYSDBA"))
        Servers.book().dbServers += d
        Servers.save()
        return d
    }

    /**
     * Один раз за жизнь настроек создаёт запись связки «Firebird по умолчанию» (SYSDBA, masterkey), если связка пуста; [localServer]
     * (только что созданный «Локальный Firebird») получает её как вход по умолчанию. Пароль пишется в хранилище секретов; в тестах
     * (папка настроек задана свойством `avianfire.dir`) хранилище не трогается.
     */
    fun seedDefaultKeychain(localServer: DbServer?) {
        val b = Servers.book()
        if (b.seeded) return
        b.seeded = true
        if (b.keychain.isEmpty()) {
            val entry = KeychainEntry(name = t("srv.keychain.default.name"), credential = Credential(user = "SYSDBA"))
            if (System.getProperty("avianfire.dir") == null && !SecretStore.app.put(entry.credential.secretKey, "masterkey")) entry.credential.secretId = ""
            b.keychain += entry
            localServer?.login = Credential(keychainId = entry.id)
        }
        Servers.save()
    }

    /** Копии файлов настроек перед преобразованием (не затирают уже сделанную копию). */
    fun backup() {
        for (name in listOf("databases.json", "servers.json")) {
            val f = AppDirs.file(name)
            if (!Files.exists(f)) continue
            val copy = f.resolveSibling("$name.before-dbservers.bak")
            if (!Files.exists(copy)) runCatching { Files.copy(f, copy, StandardCopyOption.COPY_ATTRIBUTES) }
        }
    }
}
