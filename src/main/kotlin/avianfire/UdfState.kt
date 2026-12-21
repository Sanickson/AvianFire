package avianfire

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Состояние мастера отказа от UDF по одной базе: свои замены и подтверждение мест в `EXECUTE STATEMENT`.
 * Хранится отдельным файлом на базу (`udf-state/<id записи>.json` в папке настроек), чтобы не смешивать его с настройками самой базы.
 */
@Serializable
class UdfState(
    /** Свои замены: имя UDF → шаблон с `:p1`, `:p2`…; нашу замену здесь не хранят. */
    val templates: MutableMap<String, String> = mutableMapOf(),
    /** Подтверждённые места в строках: имя UDF → объекты (`тип:ИМЯ`), на которые дано подтверждение. Новый объект с вызовом подтверждение снимает. */
    val esConfirmed: MutableMap<String, List<String>> = mutableMapOf(),
)

object UdfStateStore {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    private fun file(entry: DbEntry): Path = AppDirs.file("udf-state").resolve(entry.secretId + ".json")

    /**
     * Читает состояние базы. Если файла ещё нет, а свои замены лежат в записи базы (до появления файла они хранились там, [DbEntry.udfTemplates]),
     * они переносятся в файл и из записи убираются. [onMigrated] сообщает, что запись базы изменилась и её нужно сохранить.
     */
    fun load(entry: DbEntry, onMigrated: () -> Unit = {}): UdfState {
        val f = file(entry)
        if (Files.exists(f)) {
            return try { json.decodeFromString<UdfState>(Files.readString(f)) } catch (_: Exception) { UdfState() }
        }
        val state = UdfState()
        if (entry.udfTemplates.isNotEmpty()) {
            state.templates.putAll(entry.udfTemplates)
            save(entry, state)
            entry.udfTemplates = emptyMap()
            onMigrated()
        }
        return state
    }

    fun save(entry: DbEntry, state: UdfState) {
        try {
            val f = file(entry)
            Files.createDirectories(f.parent)
            val tmp = f.resolveSibling(f.fileName.toString() + ".tmp")
            Files.writeString(tmp, json.encodeToString(state))
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            // не удалось записать: подтверждения и замены останутся только до закрытия вкладки
        }
    }
}
