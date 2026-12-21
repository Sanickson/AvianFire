package avianfire

import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.Driver
import java.sql.PreparedStatement
import java.util.Properties

/**
 * Связка под семейство версий Firebird: JDBC-драйвер, чтение метаданных и генерация DDL.
 * Встроенный движок ([Engines.default]) это Jaybird 6 для Firebird 3-5. Для другой версии (например 2.5 с Jaybird 5)
 * добавляется свой движок: jar драйвера в `<папка настроек>/drivers/<имя>/` и, при отличиях в `RDB$`, наследники [Metadata] и [Ddl].
 */
open class Engine(val id: String, val title: String, private val loader: ClassLoader? = null, private val driver: () -> Driver) {
    private val loaded: Driver by lazy { withDriverLoader(driver) }

    /**
     * Jaybird ищет расширения (`ServiceLoader`, версии протокола) через загрузчик потока. У драйвера из `drivers/<имя>/` это должен быть
     * загрузчик самого драйвера: иначе подхватываются классы встроенного Jaybird 6 и сервер отвечает «not a subtype».
     */
    private fun <T> withDriverLoader(block: () -> T): T {
        if (loader == null) return block()
        val thread = Thread.currentThread()
        val saved = thread.contextClassLoader
        thread.contextClassLoader = loader
        try {
            return block()
        } finally {
            thread.contextClassLoader = saved
        }
    }

    fun connect(profile: ConnectionProfile, create: Boolean = false, pageSize: Int? = null, dbCharset: String? = null): Connection {
        // профиль с туннелем подключается через Db (он подменяет адрес) или Tunnels.with
        check(profile.tunnel == null) { "profile with a tunnel must be resolved first (Db.effectiveProfile or Tunnels.with)" }
        val props = Properties().apply {
            setProperty("user", profile.user)
            setProperty("password", profile.password)
            setProperty("encoding", profile.charset)
            setProperty("connectTimeout", ConnectGuard.seconds.toString())
            if (create) setProperty("createDatabaseIfNotExist", "true")
            if (!dbCharset.isNullOrBlank()) setProperty("set_db_charset", dbCharset)
            if (pageSize != null) setProperty("page_size", pageSize.toString())
        }
        return withDriverLoader { loaded.connect("jdbc:firebird://${profile.host}:${profile.port}/${profile.path}", props) }
            ?: error("Драйвер $title не принял адрес подключения")
    }

    open fun metadata(c: Connection): Metadata = Metadata(c)

    open val ddl: Ddl get() = Ddl

    /**
     * Ставит соединению параметры транзакции [mode] (изоляция, ожидание блокировок): они действуют на следующие транзакции. Через
     * рефлексию, как [plan]: классы драйвера в разных загрузчиках разные, а интерфейс `FirebirdConnection` и коды TPB одинаковы у Jaybird 5 и 6.
     */
    fun applyTransaction(c: Connection, mode: TxMode) {
        val cl = c.javaClass.classLoader
        val connType = Class.forName("org.firebirdsql.jdbc.FirebirdConnection", true, cl)
        val tpbType = Class.forName("org.firebirdsql.gds.TransactionParameterBuffer", true, cl)
        val fc = c.unwrap(connType)
        val tpb = connType.getMethod("createTransactionParameterBuffer").invoke(fc)
        val flag = tpbType.getMethod("addArgument", Int::class.javaPrimitiveType)
        val valued = tpbType.getMethod("addArgument", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        for ((code, value) in mode.tpbItems()) if (value == null) flag.invoke(tpb, code) else valued.invoke(tpb, code, value)
        connType.getMethod("setTransactionParameters", Int::class.javaPrimitiveType, tpbType).invoke(fc, mode.jdbcIsolation, tpb)
        c.transactionIsolation = mode.jdbcIsolation
    }

    /**
     * План запроса (обычный, расширенный) средствами драйвера. Через рефлексию: классы драйвера в разных загрузчиках разные, а у Jaybird 5
     * методы плана в `FirebirdPreparedStatement`, у Jaybird 6 в `FirebirdStatement`. Расширенный план есть с Firebird 3: у 2.5 он пуст.
     */
    fun plan(ps: PreparedStatement): Pair<String, String> {
        val cl = loader ?: loaded.javaClass.classLoader
        val type = listOf("org.firebirdsql.jdbc.FirebirdStatement", "org.firebirdsql.jdbc.FirebirdPreparedStatement")
            .map { Class.forName(it, true, cl) }.first { c -> c.methods.any { it.name == "getExecutionPlan" } }
        val fs = ps.unwrap(type)
        val classic = type.getMethod("getExecutionPlan").invoke(fs) as String
        val explained = try { type.getMethod("getExplainedExecutionPlan").invoke(fs) as String } catch (_: Exception) { "" }
        return classic to explained
    }

    override fun toString() = title
}

object Engines {
    const val DEFAULT_ID = "default"

    val default = Engine(DEFAULT_ID, "Jaybird 6 (Firebird 3-5)") { org.firebirdsql.jdbc.FBDriver() }

    private val driversDir: Path = AppDirs.file("drivers")
    @Volatile private var loadedExternal: Map<String, Engine>? = null
    private val external: Map<String, Engine> get() = loadedExternal ?: synchronized(this) { loadedExternal ?: scan(emptyMap()).also { loadedExternal = it } }

    /** Заново просматривает папку драйверов (после скачивания); уже загруженные драйверы остаются теми же объектами. */
    @Synchronized
    fun reload() {
        loadedExternal = scan(loadedExternal.orEmpty())
    }

    /** Дополнительные драйверы: каждая папка в `<папка настроек>/drivers` с jar-файлами Jaybird даёт движок с именем папки. */
    private fun scan(existing: Map<String, Engine>): Map<String, Engine> {
        if (!Files.isDirectory(driversDir)) return emptyMap()
        return Files.list(driversDir).use { dirs ->
            dirs.filter { Files.isDirectory(it) }.toList().mapNotNull { dir ->
                val jars = Files.list(dir).use { f -> f.filter { it.toString().endsWith(".jar") }.toList() }
                if (jars.isEmpty()) return@mapNotNull null
                val id = dir.fileName.toString()
                existing[id]?.let { return@mapNotNull id to it }
                // Родитель: платформа, а не приложение, иначе подхватился бы встроенный Jaybird.
                val cl = URLClassLoader(jars.map { it.toUri().toURL() }.toTypedArray(), ClassLoader.getPlatformClassLoader())
                id to Engine(id, DriverDownloads.all.firstOrNull { it.id == id }?.title ?: "Jaybird: $id", cl) { cl.loadClass("org.firebirdsql.jdbc.FBDriver").getDeclaredConstructor().newInstance() as Driver }
            }.toMap()
        }
    }

    fun all(): List<Engine> = listOf(default) + external.values

    /** Движок по идентификатору из реестра; неизвестный или пустой даёт встроенный. */
    fun byId(id: String?): Engine = external[id] ?: default
}
