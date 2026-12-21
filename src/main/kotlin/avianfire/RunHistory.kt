package avianfire

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Один запуск процедуры или функции: значения параметров (null это NULL) в нейтральном формате (даты ISO, числа с точкой). */
@Serializable
class RunEntry(val time: String, val values: List<String?>) {
    /** Короткая подпись для списка: время и значения через запятую. */
    fun label(): String {
        val stamp = runCatching { LocalDateTime.parse(time).format(DateTimeFormatter.ofPattern("dd.MM HH:mm")) }.getOrDefault(time)
        val text = values.joinToString(", ") { it ?: "NULL" }
        return "$stamp   ${if (text.length > 90) text.take(90) + "…" else text}"
    }
}

@Serializable
class RunHistoryData(val items: MutableMap<String, MutableList<RunEntry>> = mutableMapOf())

/** История запусков процедур и функций, по объекту каждой базы; хранится в `run-history.json` в папке настроек (`AppDirs`). */
object RunHistory {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }
    private val file: Path = AppDirs.file("run-history.json")
    private var data: RunHistoryData? = null

    private fun load(): RunHistoryData = data ?: (try {
        if (Files.exists(file)) json.decodeFromString<RunHistoryData>(Files.readString(file)) else RunHistoryData()
    } catch (_: Exception) {
        RunHistoryData()
    }).also { data = it }

    fun key(entry: DbEntry, kind: Kind, name: String) = "${entry.address}/${entry.path}|${kind.name}|$name"

    fun list(key: String, limit: Int = SettingsStore.current.runHistorySize): List<RunEntry> = load().items[key].orEmpty().take(limit.coerceAtLeast(0))

    /** Запоминает запуск (сверху списка); повтор подряд не дублируется, хранится не больше заданного настройкой числа. */
    fun add(key: String, values: List<String?>, limit: Int = SettingsStore.current.runHistorySize) {
        if (limit <= 0) return
        val list = load().items.getOrPut(key) { mutableListOf() }
        if (list.firstOrNull()?.values == values) list.removeAt(0)
        list.add(0, RunEntry(LocalDateTime.now().withNano(0).toString(), values))
        while (list.size > limit) list.removeAt(list.size - 1)
        save()
    }

    private fun save() {
        try {
            Files.createDirectories(file.parent)
            val tmp = file.resolveSibling("run-history.json.tmp")
            Files.writeString(tmp, json.encodeToString(load()))
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            // история не критична: ошибка записи не должна мешать запуску
        }
    }
}
