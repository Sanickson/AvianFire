package avianfire

import java.sql.Connection

data class ConnectionProfile(
    val host: String = "localhost",
    val port: Int = 3050,
    val path: String = "",
    val user: String = "SYSDBA",
    val password: String = "",
    val charset: String = "UTF8",
    val engine: String = Engines.DEFAULT_ID,
    /** Параметры транзакций: запросы и данные; скрипты и изменение объектов (см. [TxKind]). */
    val txData: TxMode = TxMode(),
    val txScript: TxMode = TxMode(),
    /** Туннель до сервера, если база достигается через SSH или прокси; хост и порт выше настоящие, [Db] подменяет их локальным портом туннеля. */
    val tunnel: TunnelRequest? = null,
)

enum class Kind(private val key: String) {
    DOMAINS("domains"),
    TABLES("tables"),
    VIEWS("views"),
    PROCEDURES("procedures"),
    INTERNAL_FUNCTIONS("internalFunctions"),
    PACKAGES("packages"),
    TRIGGERS("triggers"),
    GENERATORS("generators"),
    EXCEPTIONS("exceptions"),
    FUNCTIONS("functions"),
    ROLES("roles"),
    USERS("users"),
    INDEXES("indexes"),
    SYSTEM_TABLES("systemTables");

    val title: String get() = t("kind.$key")

    /** Название типа в единственном числе для заголовков редакторов. */
    val single: String get() = t("kind1.$key")
}

class CategoryData(val kind: Kind, val names: List<String>)

private val plainIdentifier = Regex("[A-Z][A-Z0-9_$]*")

/** Имя в кавычках, если оно не обычный идентификатор Firebird (заглавные латинские буквы, цифры, `_`, `$`). */
fun quoteIdentifier(name: String) = if (plainIdentifier.matches(name) && name !in FirebirdReference.reservedAnyVersion) name else "\"$name\""


/** Поле для подсказки автодополнения. */
class FieldHint(val name: String, val type: String, val domain: String?, val description: String?)

/** Начало ключа «полей» процедуры в [Db.fieldInfo] (после него имя процедуры). */
const val PROCEDURE_PREFIX = "PROC:"

/** Сколько всего ждать закрытия соединений базы (баз), мс: дольше нет смысла, сервер сам уберёт оборванные соединения. */
const val CLOSE_WAIT_MS = 5_000L

/** Ждёт потоки закрытия не дольше [CLOSE_WAIT_MS] всего. */
fun awaitClosed(workers: List<Thread>) {
    val deadline = System.nanoTime() + CLOSE_WAIT_MS * 1_000_000
    for (w in workers) {
        val left = (deadline - System.nanoTime()) / 1_000_000
        if (left > 0) w.join(left)
    }
}

class Db(private val profile: ConnectionProfile, private val label: String? = null) : AutoCloseable {
    val engine: Engine = Engines.byId(profile.engine)

    /** Ссылка на туннель, пока база открыта (общий туннель сервера БД закрывается, когда закрыта последняя база). */
    @Volatile private var lease: TunnelLease? = profile.tunnel?.let { Tunnels.acquire(it) }

    /** Профиль для подключения: через туннель адрес `127.0.0.1:порт туннеля` (порт меняется только при пересборке с `auto`). */
    fun effectiveProfile(): ConnectionProfile = lease?.let { profile.copy(host = it.host, port = it.port, tunnel = null) } ?: profile

    private fun open(): Connection {
        // этап для сообщения, если время подключения выйдет: через туннель или прокси (канал уже открыт) или напрямую
        val tunnel = profile.tunnel
        ConnectGuard.step { s ->
            when {
                tunnel == null -> t("explorer.connectTimeout.direct", profile.host, profile.port, s)
                tunnel.route.hops.isEmpty() -> t("explorer.connectTimeout.firebirdProxy", s)
                else -> t("explorer.connectTimeout.firebirdTunnel", s)
            }
        }
        return engine.connect(effectiveProfile())
    }

    /** Служебное соединение для метаданных. SQL-вкладки берут свои через [openConnection]. */
    @Volatile var connection: Connection = try { open() } catch (e: Throwable) { lease?.close(); throw e }
        private set

    /** Версия сервера (ближайшая известная справочнику; если определить не удалось, последняя). Читается сразу: из подсветки её нельзя ждать под блокировкой соединения. */
    val version: FbVersion = runCatching { connection.metaData.let { FbVersion.of(it.databaseMajorVersion, it.databaseMinorVersion) } }.getOrDefault(FbVersion.LATEST)

    /** Версия сервера как её называет сам сервер (например `WI-V5.0.1.1469 Firebird 5.0`); пусто, если узнать не удалось. */
    val serverVersionText: String by lazy { runCatching { connection.metaData.databaseProductVersion.orEmpty() }.getOrDefault("") }

    private val extra = mutableListOf<Connection>()

    /** Параметры транзакций этой базы; меняются при правке свойств, действуют на соединения, открытые после этого. */
    @Volatile var txData: TxMode = profile.txData
    @Volatile var txScript: TxMode = profile.txScript

    /**
     * Отдельное соединение (своя транзакция) для вкладки редактора. Закрывается вместе с базой. [kind] выбирает параметры транзакции
     * ([TxKind.NONE]: служебное соединение, без них).
     */
    fun openConnection(kind: TxKind = TxKind.DATA): Connection {
        failIfLost()
        return try {
            open().also { it.autoCommit = true; applyTx(it, kind); synchronized(extra) { extra += it } }
        } catch (e: Exception) {
            noteFailure(e)
            throw e
        }
    }

    // ---------- потеря связи ----------

    /** Причина, по которой связь с базой считается потерянной; null, пока всё в порядке. Пока задана, новые операции не начинаются. */
    @Volatile var lost: String? = null
        private set

    /** Слушатель смены состояния связи (вызывается из любого потока, null: связь восстановилась). */
    @Volatile var onLossChanged: ((String?) -> Unit)? = null

    /** Растёт при каждой смене состояния связи (потеряна, восстановилась, переподключение): ошибки, запомненные до неё, больше не действуют (см. подсказки полей в `Completion`). */
    @Volatile var epoch = 0
        private set

    /**
     * Работа на служебном соединении (по одной, оно общее). Пока база потеряна, отказывает сразу; сетевая ошибка переводит базу в «потеряна»,
     * чтобы чтение полей и описаний для подсказок не висело на мёртвом соединении и сообщало причину.
     */
    private inline fun <T> onService(block: () -> T): T {
        failIfLost()
        try {
            return synchronized(connection) { block() }
        } catch (e: Exception) {
            noteFailure(e)
            throw e
        }
    }

    private fun failIfLost() { lost?.let { throw ConnectionLostException(it) } }

    /** Базу считают потерянной: операции отказывают сразу, интерфейс предлагает переподключиться. */
    fun markLost(reason: String) {
        if (closed || lost != null) return
        epoch++
        lost = reason
        onLossChanged?.invoke(reason)
    }

    private fun markAlive() {
        if (lost == null) return
        epoch++
        lost = null
        onLossChanged?.invoke(null)
    }

    /** Если [e] это обрыв связи, переводит базу в состояние «потеряна». Вызывается там, где обрыв можно обнаружить при работе. */
    fun noteFailure(e: Throwable) {
        if (!closed && lost == null && NetworkLoss.isLoss(e)) markLost((e.cause ?: e).message ?: e.toString())
    }

    @Volatile private var reconnecting = false
    private val probing = java.util.concurrent.atomic.AtomicBoolean(false)

    private val pinger: java.util.Timer by lazy {
        java.util.Timer("avianfire-ping", true).also { it.schedule(object : java.util.TimerTask() { override fun run() = probe() }, PING_MS, PING_MS) }
    }

    /**
     * Фоновая проверка связи на служебном соединении. Если она не уложилась в [PING_LIMIT] секунд, это может быть и долгая работа на том же
     * соединении, поэтому решает пробное подключение к порту сервера: порт недоступен значит связь потеряна. Пока база потеряна, проверка
     * идёт по одной (зависшие на мёртвом сокете проверки не копятся) и, если соединение вдруг отвечает, состояние снимается.
     */
    private fun probe() {
        if (closed || reconnecting || !probing.compareAndSet(false, true)) return
        try {
            lease?.tunnel?.broken?.let { markLost(it); return }
            val result = try {
                ConnectGuard.limit(PING_LIMIT) { connection.isValid(PING_LIMIT) }
            } catch (e: LoadTimeoutException) {
                null
            } catch (e: Exception) {
                false
            }
            when {
                result == true -> markAlive()
                result == false -> markLost(t("loss.noAnswer"))
                !portReachable() -> markLost(t("loss.noPort", profile.host, profile.port))
            }
        } finally {
            probing.set(false)
        }
    }

    private val brokenListener: ((String) -> Unit) = { reason -> markLost(reason) }

    /** Чинит туннель перед переподключением; если его закрыли вручную, открывает заново (база держит новую ссылку). */
    private fun rebindTunnel() {
        val l = lease ?: return
        if (l.tunnel.closed) {
            l.close()
            val fresh = Tunnels.acquire(profile.tunnel ?: return)
            fresh.tunnel.onBroken.add(brokenListener)
            lease = fresh
        } else l.tunnel.ensure()
    }

    init {
        lease?.tunnel?.onBroken?.add(brokenListener) // обрыв туннеля помечает потерянными все базы на нём
        pinger // запускает фоновую проверку связи
    }

    private fun portReachable(): Boolean = lease?.let { it.tunnel.check(PING_LIMIT) } ?: try {
        java.net.Socket().use { it.connect(java.net.InetSocketAddress(profile.host, profile.port), PING_LIMIT * 1000); true }
    } catch (e: Exception) {
        false
    }

    /**
     * Переподключение после потери связи: закрывает все соединения базы (служебное, пула и вкладок: их незафиксированные транзакции сервер уже
     * откатил) и открывает служебное заново. Закрытие идёт в отдельном потоке, оно же освобождает потоки, зависшие на мёртвом сокете.
     * Ошибка открытия оставляет базу потерянной.
     */
    fun reconnect() {
        check(!closed) { "database is closed" }
        reconnecting = true
        try {
            val old = listOf(connection) + synchronized(extra) { extra.toList().also { extra.clear() } }
            poolGeneration++
            synchronized(idle) { idle.clear() }
            closeAsync(old, graceful = false)
            rebindTunnel() // туннель чинится снизу вверх: живые звенья остаются (ждёт сеть и диалоги, поэтому не под ConnectGuard)
            connection = ConnectGuard.run { open() }
            fieldCache.clear(); outputCache.clear(); routineCache.clear(); indexCache.clear(); typeData = null; tableDescriptions = null
            epoch++
            markAlive()
        } finally {
            reconnecting = false
        }
    }

    /** Ставит соединению параметры транзакции для [kind]; ошибка (драйвер не умеет) не мешает работе, соединение остаётся с умолчаниями драйвера. */
    fun applyTx(c: Connection, kind: TxKind) {
        val mode = when (kind) { TxKind.DATA -> txData; TxKind.SCRIPT -> txScript; TxKind.NONE -> return }
        try {
            engine.applyTransaction(c, mode)
        } catch (e: Exception) {
            System.err.println("Параметры транзакции не применены: ${e.message}")
        }
    }

    fun release(c: Connection) {
        synchronized(extra) { extra -= c }
        runCatching { c.close() }
    }

    val title: String get() = "${profile.host}:${profile.port}/${profile.path}"

    /** Имя базы в реестре (его показывают окно фоновых задач и т. п.); у базы без записи в реестре адрес [title]. */
    val displayName: String get() = label?.takeIf { it.isNotBlank() } ?: title

    // Служебное соединение общее: параллельные запросы (обновление дерева, автодополнение) закрывали друг другу результаты.
    private fun names(sql: String): List<String> = onService {
        connection.createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                buildList { while (rs.next()) add(rs.getString(1).trim()) }
            }
        }
    }

    private fun sys(table: String, nameCol: String, extra: String = "") = names(
        "select $nameCol from $table where coalesce(rdb\$system_flag, 0) = 0 $extra order by 1",
    )

    private val fieldCache = java.util.concurrent.ConcurrentHashMap<String, List<FieldHint>>()

    /** Поля таблицы или представления в порядке определения; имена при необходимости в кавычках. */
    fun fields(relation: String): List<String> = fieldInfo(relation).map { it.name }

    /** Поля из кэша без обращения к серверу; null, если таблицу ещё не читали. */
    fun cachedFieldInfo(relation: String): List<FieldHint>? = fieldCache[relation.uppercase()]

    /** Поля с типом, доменом и описанием для подсказок. */
    fun fieldInfo(relation: String): List<FieldHint> = fieldCache.getOrPut(relation.uppercase()) {
        // «PROC:ИМЯ»: выходные параметры процедуры в `select … from процедура(…) алиас` ведут себя как поля
        if (relation.startsWith(PROCEDURE_PREFIX)) routineInfo(Kind.PROCEDURES, relation.removePrefix(PROCEDURE_PREFIX))?.outputs.orEmpty().map { FieldHint(it.name, it.typeText, null, it.description) }
        else loadFields(relation)
    }

    private fun plainName(relation: String) =
        if (relation.length > 1 && relation.startsWith("\"") && relation.endsWith("\"")) relation.substring(1, relation.length - 1) else relation.uppercase()

    private val outputCache = java.util.concurrent.ConcurrentHashMap<String, List<String>>()
    private val routineCache = java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<RoutineInfo>>()
    private val indexCache = java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<IndexDescription>>()

    /** Расшифровка индекса для плана запроса (кэш до обновления дерева объектов); читает на служебном соединении, вызывать из фонового потока. */
    fun indexDescription(name: String): IndexDescription? = indexCache.getOrPut(name.uppercase()) {
        java.util.Optional.ofNullable(onService { engine.metadata(connection).indexDescription(name) })
    }.orElse(null)

    /** Хранимая процедура или функция с параметрами (для подсказки при вводе вызова); кэшируется до обновления дерева объектов, null если объекта нет. */
    fun routineInfo(kind: Kind, name: String): RoutineInfo? = routineCache.getOrPut("${kind.name}:${plainName(name)}") {
        java.util.Optional.ofNullable(onService {
            val m = engine.metadata(connection)
            if (kind == Kind.INTERNAL_FUNCTIONS) m.function(plainName(name)) else m.procedure(plainName(name))
        })
    }.orElse(null)

    /** Процедура или функция из кэша без обращения к серверу; null, если её ещё не читали (или объекта нет). */
    fun cachedRoutineInfo(kind: Kind, name: String): RoutineInfo? = routineCache["${kind.name}:${plainName(name)}"]?.orElse(null)

    /** Выходные параметры процедуры в порядке объявления (имена при необходимости в кавычках): её «поля» в `select … from процедура`. */
    fun procedureOutputs(procedure: String): List<String> = outputCache.getOrPut(procedure.uppercase()) {
        val noPackage = if (version >= FbVersion.V3_0) "and rdb\$package_name is null" else ""
        onService {
            connection.prepareStatement(
                "select rdb\$parameter_name from rdb\$procedure_parameters where rdb\$procedure_name = ? and rdb\$parameter_type = 1 $noPackage order by rdb\$parameter_number",
            ).use { ps ->
                ps.setString(1, plainName(procedure))
                ps.executeQuery().use { rs -> buildList { while (rs.next()) add(quoteIdentifier(rs.getString(1).trim())) } }
            }
        }
    }

    /** Выходные параметры из кэша без обращения к серверу; null, если процедуру ещё не читали. */
    fun cachedProcedureOutputs(procedure: String): List<String>? = outputCache[procedure.uppercase()]

    private fun loadFields(relation: String): List<FieldHint> {
        val name = plainName(relation)
        return onService {
            engine.metadata(connection).columns(name).map {
                FieldHint(quoteIdentifier(it.name), it.typeText, it.domain, it.description?.trim()?.ifEmpty { null })
            }
        }
    }

    /** Объекты по категориям, в порядке показа. Пустые категории тоже возвращаются. */
    fun objects(): List<CategoryData> {
        failIfLost()
        fieldCache.clear()
        outputCache.clear()
        routineCache.clear()
        typeData = null
        tableDescriptions = null
        val generation = ++typeGeneration
        return loadObjects().also { prefetchTypeData(generation) }
    }

    @Volatile private var typeGeneration = 0

    /** Описания таблиц для выбора таблицы и столбца в ленивом редакторе процедур; читаются вместе с [typeData], сбрасываются так же. */
    @Volatile
    var tableDescriptions: Map<String, String>? = null

    /**
     * Читает [typeData] и [tableDescriptions] в фоне на отдельном соединении (не на общем из пула и не на соединении дерева): вкладки
     * и дерево не ждут, а формы и редакторы не ходят за этими данными на сервер сами. Соединение открывается на время чтения.
     * Вызывается после построения дерева ([objects]); при необходимости обновить данные это вызов [refreshTypeData].
     */
    fun refreshTypeData() = prefetchTypeData(++typeGeneration)

    private fun prefetchTypeData(generation: Int) {
        if (lost != null) return // связи нет: чтение только добавило бы в «Фоновые задачи» ошибку; после переподключения дерево перечитается
        BackgroundTasks.run(t("bg.typeData"), displayName, {
            val c = openConnection(TxKind.NONE)
            try {
                val m = engine.metadata(c)
                val data = FieldDialogData(m.allDomains(), m.charsetNames(), m.collationsByCharset(), m.serverVersion)
                val descriptions = m.relationDescriptions()
                // за время чтения список мог обновиться: тогда этот результат устарел
                if (generation == typeGeneration) { typeData = data; tableDescriptions = descriptions }
            } finally {
                release(c)
            }
        })
    }

    /**
     * Домены, кодировки и сортировки для форм создания и правки полей. Читаются один раз и хранятся до обновления списка объектов
     * ([objects], после любого DDL из приложения и кнопки «Обновить»): запрос тяжёлый, особенно по медленному каналу.
     */
    @Volatile
    var typeData: FieldDialogData? = null

    private fun loadObjects(): List<CategoryData> {
        val packages = version >= FbVersion.V3_0
        val noPackage = if (packages) "and rdb\$package_name is null" else ""
        return listOf(
        CategoryData(Kind.DOMAINS, sys("rdb\$fields", "rdb\$field_name", "and rdb\$field_name not starting with 'RDB\$'")),
        CategoryData(Kind.TABLES, sys("rdb\$relations", "rdb\$relation_name", "and rdb\$view_blr is null")),
        CategoryData(Kind.VIEWS, sys("rdb\$relations", "rdb\$relation_name", "and rdb\$view_blr is not null")),
        CategoryData(Kind.PROCEDURES, sys("rdb\$procedures", "rdb\$procedure_name", noPackage)),
        CategoryData(
            Kind.INTERNAL_FUNCTIONS,
            sys("rdb\$functions", "rdb\$function_name", "and rdb\$module_name is null $noPackage"),
        ),
        CategoryData(Kind.PACKAGES, if (packages) names("select rdb\$package_name from rdb\$packages order by 1") else emptyList()),
        CategoryData(
            Kind.TRIGGERS,
            sys("rdb\$triggers", "rdb\$trigger_name", "and rdb\$trigger_name not in (select rdb\$trigger_name from rdb\$check_constraints)"),
        ),
        CategoryData(Kind.GENERATORS, sys("rdb\$generators", "rdb\$generator_name")),
        CategoryData(Kind.EXCEPTIONS, sys("rdb\$exceptions", "rdb\$exception_name")),
        CategoryData(Kind.FUNCTIONS, sys("rdb\$functions", "rdb\$function_name", "and rdb\$module_name is not null")),
        CategoryData(Kind.ROLES, names("select rdb\$role_name from rdb\$roles order by 1")),
        CategoryData(Kind.USERS, if (packages) runCatching { names("select sec\$user_name from sec\$users order by 1") }.getOrDefault(emptyList()) else emptyList()),
        CategoryData(Kind.INDEXES, sys("rdb\$indices", "rdb\$index_name")),
        CategoryData(
            Kind.SYSTEM_TABLES,
            names("select rdb\$relation_name from rdb\$relations where coalesce(rdb\$system_flag, 0) <> 0 and rdb\$view_blr is null order by 1"),
        ),
        )
    }

    /**
     * Соединения для `EXECUTE STATEMENT` в отладчике: независимая транзакция в той же базе и внешние базы. Общие внешние соединения
     * кэшируются по источнику и учётным данным, как на сервере; новый провайдер создаётся на каждый запуск отладки.
     */
    fun connectionProvider(): avianfire.debug.ConnectionProvider = object : avianfire.debug.ConnectionProvider {
        private val shared = LinkedHashMap<List<String>, Connection>()

        override fun autonomous(): Connection = engine.connect(effectiveProfile())

        private fun open(source: String, user: String?, password: String?): Connection {
            val base = effectiveProfile()
            val target = avianfire.debug.ExternalSource.parse(source, base.host, base.port)
            val login = user ?: base.user
            val pass = password ?: if (user == null || user == base.user) base.password else ""
            val p = if (target == null) base.copy(user = login, password = pass) else base.copy(host = target.host, port = target.port, path = target.path, user = login, password = pass)
            return engine.connect(p)
        }

        override fun external(source: String, user: String?, password: String?, role: String?, autonomous: Boolean): Connection {
            if (autonomous) return open(source, user, password)
            val key = listOf(source.trim(), user.orEmpty(), password.orEmpty(), role.orEmpty())
            return synchronized(shared) {
                shared.getOrPut(key) { open(source, user, password).also { it.autoCommit = false } }
            }
        }

        override fun commit() = synchronized(shared) { shared.values.forEach { runCatching { it.commit() } } }
        override fun rollback() = synchronized(shared) { shared.values.forEach { runCatching { it.rollback() } } }
        override fun close() = synchronized(shared) { shared.values.forEach { runCatching { it.close() } }; shared.clear() }
    }

    // ---------- общие соединения для короткой работы ----------

    private class Pooled(val connection: Connection, val metadata: Metadata, val generation: Int) { @Volatile var idleSince = 0L }

    /** Растёт при [resetPool]: соединение прежнего поколения закрывается, когда возвращается в пул. */
    @Volatile private var poolGeneration = 0

    private val idle = ArrayDeque<Pooled>()
    private val permits = java.util.concurrent.Semaphore(MAX_POOLED)
    @Volatile private var closed = false
    private val reaper: java.util.Timer by lazy {
        java.util.Timer("avianfire-pool", true).also { it.schedule(object : java.util.TimerTask() { override fun run() = reapIdle() }, IDLE_MS, IDLE_MS / 2) }
    }

    /**
     * Выполняет [work] на общем соединении (автокоммит) вместо отдельного соединения на каждую вкладку: открытых вкладок может
     * быть много, а каждому соединению сервер выделяет память. Одновременно работают не больше [MAX_POOLED] соединений, остальные
     * запросы ждут очереди; соединение, простоявшее минуту, закрывается. Вызывать только из фонового потока.
     */
    fun <T> pooled(readOnly: Boolean, kind: TxKind = TxKind.DATA, work: (Metadata, Connection) -> T): T {
        check(!closed) { "database is closed" }
        failIfLost()
        permits.acquire()
        try {
            val p = synchronized(idle) { idle.removeLastOrNull() } ?: openConnection(TxKind.NONE).let { Pooled(it, engine.metadata(it), poolGeneration) }
            var ok = false
            try {
                applyTx(p.connection, kind)
                if (p.connection.isReadOnly != readOnly) p.connection.isReadOnly = readOnly
                return work(p.metadata, p.connection).also { ok = true }
            } catch (e: Throwable) {
                noteFailure(e)
                throw e
            } finally {
                giveBack(p, ok || runCatching { !p.connection.isClosed && p.connection.isValid(3) }.getOrDefault(false))
            }
        } finally {
            permits.release()
        }
    }

    private fun giveBack(p: Pooled, healthy: Boolean) {
        if (!healthy || closed || p.generation != poolGeneration) return release(p.connection)
        runCatching { if (!p.connection.autoCommit) { p.connection.rollback(); p.connection.autoCommit = true } }.onFailure { return release(p.connection) }
        p.idleSince = System.currentTimeMillis()
        synchronized(idle) { idle.addLast(p) }
        reaper // запускает таймер закрытия простаивающих соединений
    }

    /**
     * Закрывает общие соединения: свободные сразу, занятое, когда вернётся. Следующая работа откроет новое соединение, оно не помнит
     * прежнего кэша метаданных сервера.
     */
    fun resetPool() {
        poolGeneration++
        val free = synchronized(idle) { idle.toList().also { idle.clear() } }
        free.forEach { release(it.connection) }
    }

    private fun reapIdle() {
        val limit = System.currentTimeMillis() - IDLE_MS
        val stale = synchronized(idle) { idle.filter { it.idleSince < limit }.also { idle.removeAll(it.toSet()) } }
        stale.forEach { release(it.connection) }
    }

    override fun close() = awaitClosed(startClose())

    /**
     * Начинает закрытие: соединения закрываются каждое в своём потоке (закрытие на мёртвом сокете может висеть минутами, драйвер просит сервер
     * отсоединиться и ждёт ответа). Возвращает потоки, которых стоит дождаться; у потерянной базы список пуст: сервер сам уберёт её соединения.
     */
    fun startClose(): List<Thread> {
        closed = true
        runCatching { reaper.cancel() }
        runCatching { pinger.cancel() }
        synchronized(idle) { idle.clear() }
        val all = synchronized(extra) { extra.toList().also { extra.clear() } } + connection
        val workers = closeAsync(all, graceful = lost == null)
        // туннель живёт, пока соединения закрываются (закрытие просит сервер отсоединиться через него)
        lease?.let { l ->
            l.tunnel.onBroken.remove(brokenListener)
            Thread { runCatching { awaitClosed(workers) }; l.close() }.apply { isDaemon = true; name = "avianfire-tunnel-release" }.start()
        }
        return if (lost != null) emptyList() else workers
    }

    /**
     * Закрывает соединения, не давая зависшему остановить остальные. `close()` драйвера берёт блокировку соединения, а её держит чтение, повисшее
     * на мёртвом сокете (например, фоновая загрузка доменов), поэтому обычное закрытие встаёт в очередь за ним на минуты. Поэтому каждое
     * соединение закрывается в своём потоке, и если за [ABORT_AFTER_MS] оно не закрылось, его сокет рвётся принудительно (`abort`, у Jaybird это
     * `forceClose`): зависшие чтение и закрытие тут же падают. [graceful] = false (связь потеряна): сразу рвём, вежливо отсоединяться не с кем.
     */
    /** Внутренний дескриптор соединения драйвера (`FirebirdConnection.getFbDatabase`) через рефлексию: код не зависит от `org.firebirdsql` напрямую. */
    private fun fbDatabase(c: Connection): Any? = runCatching { c.javaClass.getMethod("getFbDatabase").invoke(c) }.getOrNull()

    /**
     * Рвёт сокет соединения, не дожидаясь блокировок. JDBC `abort` у Jaybird сначала делает синхронные шаги (закрытие менеджера соединения,
     * отмена операции), которые могут встать за тем же зависшим чтением, поэтому вызывается `FbDatabase.forceClose()` (по имени, у дополнительного
     * драйвера свой загрузчик классов). Дескриптор [database] берётся заранее: после начала `close()` соединение его уже не отдаёт. Если не вышло,
     * обычный `abort`.
     */
    private fun forceClose(c: Connection, database: Any?) {
        val done = database != null && runCatching {
            Class.forName("org.firebirdsql.gds.ng.FbDatabase", false, c.javaClass.classLoader).getMethod("forceClose").invoke(database)
        }.isSuccess
        if (!done) runCatching { c.abort { it.run() } }
    }

    /**
     * Закрывает соединения, не давая зависшему остановить остальные. `close()` драйвера берёт блокировку соединения, а её держит чтение, повисшее
     * на мёртвом сокете (например, фоновая загрузка доменов), поэтому обычное закрытие встаёт в очередь за ним на минуты. Поэтому каждое
     * соединение закрывается в своём потоке, и если за [ABORT_AFTER_MS] оно не закрылось, его сокет рвётся принудительно ([forceClose]): зависшие
     * чтение и закрытие тут же падают. [graceful] = false (связь потеряна): сразу рвём, вежливо отсоединяться не с кем.
     */
    private fun closeAsync(conns: List<Connection>, graceful: Boolean): List<Thread> {
        val handles = java.util.concurrent.atomic.AtomicReferenceArray<Any?>(conns.size)
        val workers = conns.mapIndexed { i, c ->
            Thread({
                handles.set(i, fbDatabase(c))
                if (!graceful) forceClose(c, handles.get(i))
                runCatching { c.close() }
            }, "close-connection").apply { isDaemon = true; start() }
        }
        if (graceful && workers.any { it.isAlive }) {
            Thread({
                Thread.sleep(ABORT_AFTER_MS)
                workers.forEachIndexed { i, w -> if (w.isAlive) forceClose(conns[i], handles.get(i)) }
            }, "close-abort").apply { isDaemon = true; start() }
        }
        return workers
    }

    private companion object {
        /** Одно общее соединение: вкладки объектов работают по очереди (второй экземпляр приложения запускать нельзя: `SingleInstance`). */
        const val MAX_POOLED = 1
        const val IDLE_MS = 60_000L
        /** Период проверки связи, мс (свойство нужно тестам). */
        val PING_MS: Long = java.lang.Long.getLong("avianfire.pingMs", 15_000L)
        const val PING_LIMIT = 5

        /** Через сколько после начала закрытия соединение, ещё не закрывшееся, обрывается принудительно, мс. */
        const val ABORT_AFTER_MS = 2_000L

    }
}
