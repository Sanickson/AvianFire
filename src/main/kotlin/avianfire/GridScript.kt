package avianfire

import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter

enum class ScriptKind(val key: String) {
    INSERT("script.kind.insert"), UPDATE("script.kind.update"), UPDATE_OR_INSERT("script.kind.updateOrInsert"), EXECUTE_PROCEDURE("script.kind.execute"),
}

/**
 * Поле выгрузки в скрипт. [include]: INSERT и EXECUTE PROCEDURE (I), UPDATE (U, что менять), UPDATE OR INSERT (I).
 * [key]: UPDATE (W, по каким полям искать), UPDATE OR INSERT (M, MATCHING).
 */
class ScriptField(val column: GridColumn, val index: Int, var include: Boolean = true, var key: Boolean = false)

class ScriptOptions(
    var kind: ScriptKind = ScriptKind.INSERT,
    /** Имя таблицы или процедуры как оно должно стоять в скрипте (кавычки, если нужны, пользователь ставит сам). */
    var name: String = "",
    var plainControl: Boolean = false,
    var trimStrings: Boolean = false,
    var dateFormat: String = "yyyy-MM-dd",
    var dateTimeFormat: String = "yyyy-MM-dd HH:mm:ss",
    var timeFormat: String = "HH:mm:ss",
    var ansiPrefix: Boolean = false,
    var executeBlock: Boolean = false,
    /** `COMMIT` после каждых стольких записей и в конце (0: без `COMMIT`). */
    var commitEvery: Int = 500,
    /** Строка `SET NAMES …` в начале скрипта (пусто: не писать). */
    var setNames: String = "",
    /** Сколько записей кладётся в один `EXECUTE BLOCK`. */
    var blockRows: Int = GridScript.BLOCK_ROWS,
)

/** Генерация скрипта из данных таблицы результата: INSERT, UPDATE, UPDATE OR INSERT и EXECUTE PROCEDURE. */
object GridScript {
    /** Записей в одном `EXECUTE BLOCK` по умолчанию. */
    const val BLOCK_ROWS = 50

    private val simpleName = Regex("[A-Z_][A-Z0-9_$]*")
    /** Имя столбца в скрипте: в кавычках, если оно не простой идентификатор или совпадает с зарезервированным словом. */
    fun identifier(name: String) = if (simpleName.matches(name) && name !in FirebirdReference.reservedAnyVersion) name else "\"" + name.replace("\"", "\"\"") + "\""

    private fun pattern(p: String, fallback: DateTimeFormatter) = try { DateTimeFormatter.ofPattern(p) } catch (_: Exception) { fallback }

    /** Проверка перед выгрузкой: текст ошибки или null. */
    fun validate(o: ScriptOptions, fields: List<ScriptField>): String? {
        if (o.name.isBlank()) return t("script.err.name")
        return when (o.kind) {
            ScriptKind.UPDATE -> when {
                fields.none { it.include } -> t("script.err.noSet")
                fields.none { it.key } -> t("script.err.noWhere")
                else -> null
            }
            else -> if (fields.none { it.include }) t("script.err.noFields") else null
        }
    }

    class Literals(private val o: ScriptOptions) {
        private val df = pattern(o.dateFormat, DateTimeFormatter.ISO_LOCAL_DATE)
        private val dtf = pattern(o.dateTimeFormat, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
        private val tf = pattern(o.timeFormat, DateTimeFormatter.ISO_LOCAL_TIME)

        private fun text(v: String, col: GridColumn): String {
            var s = v
            if (o.plainControl) s = s.map { if (it.isISOControl()) ' ' else it }.joinToString("")
            if (o.trimStrings) s = s.trimEnd { it == ' ' || it.isISOControl() }
            if (col.kind == ColType.BINARY && s.startsWith("0x")) return "x'${s.substring(2)}'"
            return "'" + s.replace("'", "''") + "'"
        }

        private fun prefixed(prefix: String, s: String) = if (o.ansiPrefix) "$prefix '$s'" else "'$s'"

        /** Доли секунды (у Firebird до 1/10000), если шаблон их не пишет сам: иначе значения вроде 13:35:07.123 терялись бы. */
        private fun fraction(nanos: Int, pattern: String): String {
            if (nanos == 0 || pattern.contains('S')) return ""
            val digits = "%04d".format(nanos / 100_000).trimEnd('0')
            return if (digits.isEmpty()) "" else ".$digits"
        }

        /** Литерал значения для скрипта; значения, которые не прочитаны ([Placeholder]), пишутся как NULL. */
        fun of(col: GridColumn, v: Any?): String = when (v) {
            null, is Placeholder -> "NULL"
            is Boolean -> if (v) "TRUE" else "FALSE"
            is BigDecimal -> v.toPlainString()
            is Double -> if (v.isFinite()) BigDecimal.valueOf(v).toPlainString() else "NULL"
            is Float -> if (v.isFinite()) BigDecimal.valueOf(v.toDouble()).toPlainString() else "NULL"
            is Number -> v.toString()
            is java.sql.Timestamp -> prefixed("TIMESTAMP", dtf.format(v.toLocalDateTime()) + fraction(v.toLocalDateTime().nano, o.dateTimeFormat))
            is LocalDateTime -> prefixed("TIMESTAMP", dtf.format(v) + fraction(v.nano, o.dateTimeFormat))
            is java.sql.Date -> prefixed("DATE", df.format(v.toLocalDate()))
            is LocalDate -> prefixed("DATE", df.format(v))
            is java.sql.Time -> prefixed("TIME", tf.format(v.toLocalTime()) + fraction(v.toLocalTime().nano, o.timeFormat))
            is LocalTime -> prefixed("TIME", tf.format(v) + fraction(v.nano, o.timeFormat))
            else -> text(v.toString(), col)
        }
    }

    /** Один оператор для строки данных (с `;` в конце). */
    fun statement(o: ScriptOptions, fields: List<ScriptField>, row: Array<Any?>, lit: Literals): String {
        fun value(f: ScriptField) = lit.of(f.column, row[f.index])
        val included = fields.filter { it.include }
        return when (o.kind) {
            ScriptKind.INSERT -> "INSERT INTO ${o.name} (${included.joinToString(", ") { identifier(it.column.label) }})\nVALUES (${included.joinToString(", ") { value(it) }});"
            ScriptKind.UPDATE_OR_INSERT -> {
                val matching = fields.filter { it.key }
                "UPDATE OR INSERT INTO ${o.name} (${included.joinToString(", ") { identifier(it.column.label) }})\nVALUES (${included.joinToString(", ") { value(it) }})" +
                    (if (matching.isEmpty()) "" else "\nMATCHING (${matching.joinToString(", ") { identifier(it.column.label) }})") + ";"
            }
            ScriptKind.UPDATE -> {
                val set = included.joinToString(", ") { "${identifier(it.column.label)} = ${value(it)}" }
                val where = fields.filter { it.key }.joinToString(" AND ") {
                    val v = value(it)
                    if (v == "NULL") "${identifier(it.column.label)} IS NULL" else "${identifier(it.column.label)} = $v"
                }
                "UPDATE ${o.name}\nSET $set\nWHERE $where;"
            }
            ScriptKind.EXECUTE_PROCEDURE -> "EXECUTE PROCEDURE ${o.name}" + (if (included.isEmpty()) "" else " (${included.joinToString(", ") { value(it) }})") + ";"
        }
    }

    /**
     * Пишет весь скрипт: `SET NAMES`, операторы (по одному или блоками `EXECUTE BLOCK`) и `COMMIT`.
     * Без блоков `COMMIT` идёт после каждых `commitEvery` записей, с блоками: после каждых `commitEvery` блоков (1: после каждого блока); в конце всегда, если не 0.
     */
    fun write(o: ScriptOptions, fields: List<ScriptField>, rows: Iterable<Array<Any?>>, out: Appendable, cancelled: () -> Boolean = { false }, progress: (Int) -> Unit = {}): Int {
        val lit = Literals(o)
        if (o.setNames.isNotBlank()) out.append("SET NAMES ").append(o.setNames.trim()).append(";\n")
        val blocks = o.executeBlock
        val iter = rows.iterator()
        val any = iter.hasNext()
        if (blocks && any) out.append("SET TERM ^ ;\n")
        var inBlock = 0
        var sinceCommit = 0
        val commit = if (blocks) "COMMIT^\n" else "COMMIT;\n"
        fun closeBlock() {
            if (inBlock == 0) return
            out.append("END^\n"); inBlock = 0
            if (o.commitEvery > 0 && ++sinceCommit >= o.commitEvery) { out.append(commit); sinceCommit = 0 }
        }
        var i = 0
        while (iter.hasNext()) {
            val row = iter.next()
            if (i % 1000 == 0) {
                progress(i)
                if (cancelled()) throw java.util.concurrent.CancellationException()
            }
            val st = statement(o, fields, row, lit)
            if (blocks) {
                if (inBlock == 0) out.append("EXECUTE BLOCK AS\nBEGIN\n")
                out.append(st.lines().joinToString("\n") { "  $it" }).append('\n')
                inBlock++
                if (inBlock >= o.blockRows.coerceAtLeast(1)) closeBlock()
            } else {
                out.append(st).append('\n')
                if (o.commitEvery > 0 && ++sinceCommit >= o.commitEvery) { out.append(commit); sinceCommit = 0 }
            }
            i++
        }
        closeBlock()
        if (o.commitEvery > 0 && sinceCommit > 0) out.append(commit)
        if (blocks && any) out.append("SET TERM ; ^\n")
        return i
    }
}
