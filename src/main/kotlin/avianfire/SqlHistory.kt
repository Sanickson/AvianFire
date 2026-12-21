package avianfire

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** Одна запись истории SQL-редактора: время (как в таблице), мс, результат, текст запроса и подробности (ошибка целиком или результат). */
@Serializable
class SqlHistoryEntry(val time: String, val ms: Long, val result: String, val sql: String, val detail: String)

@Serializable
class SqlHistoryData(val items: MutableMap<String, MutableList<SqlHistoryEntry>> = mutableMapOf())

/** История запросов и скриптов SQL-редактора по базам; хранится в `sql-history.json` в папке настроек (`AppDirs`), общая для вкладок одной базы. */
object SqlHistory {
    private const val MAX_FIELD = 50_000
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }
    private val file: Path = AppDirs.file("sql-history.json")
    private var data: SqlHistoryData? = null

    private fun load(): SqlHistoryData = data ?: (try {
        if (Files.exists(file)) json.decodeFromString<SqlHistoryData>(Files.readString(file)) else SqlHistoryData()
    } catch (_: Exception) {
        SqlHistoryData()
    }).also { data = it }

    fun key(entry: DbEntry) = "${entry.address}/${entry.path}"

    /** Записи базы, новые сверху. */
    @Synchronized
    fun list(key: String, limit: Int = SettingsStore.current.sqlHistorySize): List<SqlHistoryEntry> =
        load().items[key].orEmpty().take(limit.coerceAtLeast(0))

    @Synchronized
    fun add(key: String, e: SqlHistoryEntry, limit: Int = SettingsStore.current.sqlHistorySize) {
        if (limit <= 0) return
        val list = load().items.getOrPut(key) { mutableListOf() }
        list.add(0, SqlHistoryEntry(e.time, e.ms, e.result.take(MAX_FIELD), e.sql.take(MAX_FIELD), e.detail.take(MAX_FIELD)))
        while (list.size > limit) list.removeAt(list.size - 1)
        save()
    }

    private fun save() {
        try {
            Files.createDirectories(file.parent)
            val tmp = file.resolveSibling("sql-history.json.tmp")
            Files.writeString(tmp, json.encodeToString(load()))
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            // история не критична: ошибка записи не должна мешать выполнению запроса
        }
    }
}
