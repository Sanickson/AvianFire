package avianfire

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Вкладка рабочего стола базы. [type]: `object` (редактор объекта, [kind] и [name]), `debug` (отладка процедуры [name]),
 * `sql` (запрос или скрипт: [text] или [file], [caret] положение курсора).
 */
@Serializable
data class WorkspaceTab(
    val type: String,
    val kind: String? = null,
    val name: String? = null,
    val script: Boolean = false,
    val text: String? = null,
    val file: String? = null,
    val caret: Int = 0,
    /** Точки останова вкладки отладки в виде `ПРОЦЕДУРА:строка`. */
    val breakpoints: List<String> = emptyList(),
    /** Объекты вкладки-списка (генераторы, исключения, UDF), показанные в ней. */
    val items: List<String> = emptyList(),
    /** Кодировка файла скрипта: при восстановлении вкладки она не спрашивается заново. */
    val encoding: String? = null,
)

/** Открытые вкладки одной базы по порядку и номер выбранной (-1, если нет). */
@Serializable
data class WorkspaceDb(val tabs: List<WorkspaceTab> = emptyList(), val selected: Int = -1)

@Serializable
class WorkspaceData(val dbs: MutableMap<String, WorkspaceDb> = mutableMapOf())

/**
 * Рабочий стол баз: какие вкладки были открыты в прошлый раз. Хранится в `workspace.json` в папке настроек (`AppDirs`), по базе на запись
 * (ключ из сервера, порта и пути). Ошибка чтения или записи не мешает работе.
 */
class WorkspaceStore(private val file: Path = AppDirs.file("workspace.json")) {
    private val json = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }
    private var data: WorkspaceData? = null

    private fun load(): WorkspaceData = data ?: (try {
        if (Files.exists(file)) json.decodeFromString<WorkspaceData>(Files.readString(file)) else WorkspaceData()
    } catch (_: Exception) {
        WorkspaceData()
    }).also { data = it }

    fun get(key: String): WorkspaceDb? = load().dbs[key]

    /** Запоминает вкладки базы [key]; пустой набор тоже запоминается (закрыли всё сами, значит, и открывать нечего). */
    fun put(key: String, db: WorkspaceDb) {
        val all = load()
        if (all.dbs[key] == db) return
        all.dbs[key] = db
        try {
            Files.createDirectories(file.parent)
            val tmp = file.resolveSibling("workspace.json.tmp")
            Files.writeString(tmp, json.encodeToString(all))
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            // рабочий стол не критичен: ошибка записи не должна мешать работе
        }
    }

    companion object {
        /** Текст вкладки длиннее этого не сохраняется: огромный скрипт лучше открыть из файла. */
        const val MAX_TEXT = 2_000_000

        val default = WorkspaceStore()

        fun key(entry: DbEntry) = "${entry.address}/${entry.path}"
    }
}
