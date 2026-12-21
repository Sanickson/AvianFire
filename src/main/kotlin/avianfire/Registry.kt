package avianfire

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

@Serializable
enum class EditMode { NORMAL, LAZY }

@Serializable
sealed interface Entry

@Serializable
@SerialName("folder")
class FolderEntry(
    var name: String,
    val children: MutableList<Entry> = mutableListOf(),
    /** Раскрыта ли папка в окне «Базы данных» (запоминается между запусками). */
    var expanded: Boolean = true,
) : Entry {
    override fun toString() = name
}

/** Зарегистрированная БД. Сравнивается по ссылке: по ней же хранятся открытые соединения. */
@Serializable
@SerialName("db")
class DbEntry(
    var name: String,
    var host: String = "localhost",
    var port: Int = 3050,
    var path: String = "",
    var user: String = "SYSDBA",
    var charset: String = "UTF8",
    /** Только для переноса старых реестров: пароль открытым текстом; теперь пароли в [SecretStore], сюда не пишутся. */
    var savedPassword: String? = null,
    /** Ключ пароля в [SecretStore]; создаётся при первом обращении. */
    var id: String = "",
    /** Предпочтительный режим правки процедур, функций и триггеров. */
    var editMode: EditMode = EditMode.NORMAL,
    /** Только чтение: DDL из редакторов объектов запрещён, SQL-вкладки открываются в транзакции только для чтения. */
    var readOnly: Boolean = false,
    /** Цвет пометки базы (`#RRGGBB`), например красный для боевой. */
    var color: String? = null,
    /** Файл лога изменений объектов (воспроизводимый SQL-скрипт); пусто, если лог не ведётся. */
    var logPath: String? = null,
    var logCharset: String = "UTF-8",
    /** Перенос строк базы ([LineEnding.name] или [LineEnding.AUTO]): им формируется DDL, объекты пишутся в базу и в лог; авто: по кодировке подключения. */
    var lineEnding: String = LineEnding.AUTO,
    /** `COMMIT;` после каждой записи лога; по умолчанию нет (файлы миграций обычно идут без него). */
    var logCommit: Boolean = false,
    /** Что писать в заголовок каждой записи лога: дата и время, пользователь и база, сервер с версией Firebird, пользователь ОС и компьютер; строка о кодировке в начале файла. */
    var logStamp: Boolean = true,
    var logUserDb: Boolean = true,
    var logServer: Boolean = false,
    var logOs: Boolean = false,
    var logFileHeader: Boolean = true,
    /** Идентификатор движка (драйвер и версия сервера), см. [Engines]; пусто: встроенный. */
    var engine: String = Engines.DEFAULT_ID,
    /** Шаблон полей новой таблицы этой базы (домены у каждой базы свои); пусто: одно поле ID. */
    var tableTemplate: List<FieldRow> = emptyList(),
    /** Свои замены внешних функций этой базы (имя UDF → шаблон с `:p1`, `:p2`…), заданные в мастере отказа от UDF; нашу замену здесь не хранят. */
    var udfTemplates: Map<String, String> = emptyMap(),
    /** Шаблоны имён новых индексов и ограничений этой базы. */
    var nameTemplates: NameTemplates = NameTemplates(),
    /** Когда базу подключали в последний раз (миллисекунды); 0: ещё не подключали. Показывается в карточке базы. */
    var lastConnected: Long = 0,
    /** Параметры транзакций: запросы и данные; скрипты и изменение объектов. Умолчание для баз, добавленных до появления настройки: ждать без ограничения. */
    var txData: TxMode = TxMode(),
    var txScript: TxMode = TxMode(),
    /** Сервер БД из списка серверов БД ([Servers]); пусто: хост и порт этой базы (режим «Нет»). При выборе хост, порт, драйвер и проброс берутся оттуда. */
    var dbServerId: String = "",
    /** Запись связки с Firebird-входом (логин и пароль); пусто: вход по умолчанию сервера БД ([useServerLogin]) либо собственный. */
    var keychainId: String = "",
    /** Вход по умолчанию от выбранного сервера БД (логин и пароль берутся оттуда, собственные не используются). */
    var useServerLogin: Boolean = false,
    /** Проброс порта (туннель) из списка [Servers.forwards] для базы без сервера БД; пусто: подключение прямое. */
    var forwardId: String = "",
) : Entry {
    override fun toString() = name

    val secretId: String get() = id.ifEmpty { java.util.UUID.randomUUID().toString().also { id = it } }

    /**
     * Профиль подключения. Если выбран сервер БД (или проброс), хост, порт, драйвер и туннель берутся оттуда, вход по связке или серверу БД
     * ([Servers.loginUser]); [tunnel] описывает туннель (адрес `host:port` остаётся настоящим, подмена на локальный порт делает [Db]).
     * Ошибка в данных серверов (нет записи, цикл цепочки) это [IllegalStateException] с понятным текстом.
     */
    fun profile(password: String): ConnectionProfile = ConnectionProfile(
        Servers.hostOf(this), Servers.portOf(this), path, Servers.loginUser(this), password, charset, Servers.engineIdOf(this), txData, txScript,
        Servers.requestOf(this),
    )
}

/** Сервер и порт базы с учётом выбранного сервера БД: для подписей и ключей истории (`host:port`). */
val DbEntry.address: String get() = "${Servers.hostOf(this)}:${Servers.portOf(this)}"

/** Подпись сервера в списках баз: название сервера СУБД (адрес остался бы только запасным, если записи сервера нет). */
val DbEntry.serverLabel: String get() = Servers.dbServer(dbServerId)?.name?.takeIf { it.isNotBlank() } ?: address

@Serializable
class Registry(val items: MutableList<Entry> = mutableListOf())

object RegistryStore {
    private val json = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }
    private val file: Path = AppDirs.file("databases.json")

    /** Все базы реестра, включая вложенные в папки. */
    fun entries(items: List<Entry>): List<DbEntry> = items.flatMap { if (it is FolderEntry) entries(it.children) else listOf(it as DbEntry) }

    /**
     * Переносит пароли открытым текстом из реестра в [secrets] и стирает их из реестра. Если пароль не удалось
     * сохранить, он остаётся как был; возвращает число перенесённых и причину неудачи (если была).
     */
    fun migratePasswords(registry: Registry, secrets: SecretStore): Pair<Int, String?> {
        var moved = 0
        var failure: String? = null
        for (e in entries(registry.items)) {
            val pw = e.savedPassword ?: continue
            if (secrets.put(e.secretId, pw)) { e.savedPassword = null; moved++ } else { failure = secrets.lastError; break }
        }
        if (moved > 0 || entries(registry.items).any { it.id.isNotEmpty() }) save(registry)
        return moved to failure
    }

    fun load(): Registry {
        if (!Files.exists(file)) return seed().also { save(it) }
        return try {
            json.decodeFromString<Registry>(Files.readString(file))
        } catch (e: Exception) {
            // Не затираем нечитаемый файл: откладываем его в сторону.
            Files.move(file, file.resolveSibling("databases.json.bad"), StandardCopyOption.REPLACE_EXISTING)
            seed().also { save(it) }
        }
    }

    fun save(registry: Registry) {
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling("databases.json.tmp")
        Files.writeString(tmp, json.encodeToString(registry))
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun seed() = Registry()
}
