package avianfire

import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.Statement
import java.sql.Types

/** Группа типа столбца: от неё зависят выравнивание, формат показа и сравнение при сортировке. */
enum class ColType(val numeric: Boolean = false) {
    INT(true), DEC(true), DATE, TIME, TIMESTAMP, TEXT, BOOL, BINARY, OTHER,
}

/** Столбец таблицы результата. */
class GridColumn(
    val label: String, val sqlType: Int, val scale: Int, val notNull: Boolean, typeName: String = "", val table: String = "",
    /** Имя поля в таблице (у псевдонима `a AS b` это `A`); нужно, чтобы писать правки обратно в таблицу. */
    val name: String = label,
) {
    /** Тип для показа в списках: `VARCHAR(255)`, `NUMERIC(18,2)`; если драйвер не сообщил, имя по коду JDBC. */
    val typeText: String = typeName.ifBlank { jdbcName(sqlType) }

    val kind: ColType = when (sqlType) {
        Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> ColType.INT
        Types.NUMERIC, Types.DECIMAL, Types.REAL, Types.FLOAT, Types.DOUBLE -> ColType.DEC
        Types.DATE -> ColType.DATE
        Types.TIME -> ColType.TIME
        Types.TIMESTAMP -> ColType.TIMESTAMP
        Types.BOOLEAN, Types.BIT -> ColType.BOOL
        Types.CHAR, Types.VARCHAR, Types.LONGVARCHAR, Types.NCHAR, Types.NVARCHAR, Types.LONGNVARCHAR, Types.CLOB -> ColType.TEXT
        Types.BLOB, Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY -> ColType.BINARY
        else -> ColType.OTHER
    }

    /** Знаков после запятой только у NUMERIC/DECIMAL; у чисел с плавающей точкой масштаба нет. */
    val fixedScale: Boolean get() = sqlType == Types.NUMERIC || sqlType == Types.DECIMAL

    companion object {
        fun of(meta: ResultSetMetaData, i: Int): GridColumn {
            val type = meta.getColumnType(i)
            val scale = runCatching { meta.getScale(i) }.getOrDefault(0)
            val precision = runCatching { meta.getPrecision(i) }.getOrDefault(0)
            val name = runCatching { meta.getColumnTypeName(i) }.getOrDefault("").orEmpty()
            val text = when {
                type == Types.NUMERIC || type == Types.DECIMAL -> "$name($precision,$scale)"
                (type == Types.CHAR || type == Types.VARCHAR) && precision > 0 -> "$name($precision)"
                else -> name
            }
            return GridColumn(
                meta.getColumnLabel(i), type, scale, runCatching { meta.isNullable(i) == ResultSetMetaData.columnNoNulls }.getOrDefault(false), text,
                runCatching { meta.getTableName(i) }.getOrNull().orEmpty(),
                runCatching { meta.getColumnName(i) }.getOrNull().orEmpty().ifBlank { meta.getColumnLabel(i) },
            )
        }

        /** Таблица, из которой взяты столбцы, если она одна (вычисляемые столбцы без таблицы не считаются). */
        fun singleTable(columns: List<GridColumn>): String? = columns.map { it.table }.filter { it.isNotBlank() }.distinct().singleOrNull()

        private fun jdbcName(type: Int) = when (type) {
            Types.SMALLINT -> "SMALLINT"; Types.INTEGER -> "INTEGER"; Types.BIGINT -> "BIGINT"
            Types.NUMERIC -> "NUMERIC"; Types.DECIMAL -> "DECIMAL"; Types.FLOAT, Types.REAL -> "FLOAT"; Types.DOUBLE -> "DOUBLE PRECISION"
            Types.CHAR -> "CHAR"; Types.VARCHAR -> "VARCHAR"; Types.DATE -> "DATE"; Types.TIME -> "TIME"; Types.TIMESTAMP -> "TIMESTAMP"
            Types.BOOLEAN -> "BOOLEAN"; Types.BLOB -> "BLOB"; else -> "OTHER"
        }
    }
}

/** Значения, которые не читаются в таблицу целиком. */
enum class Placeholder(private val text: String) {
    BLOB("[BLOB]"), ARRAY("[ARRAY]");

    override fun toString() = text
}

/** Открытый курсор результата: пока он не закрыт, строки можно дочитывать. */
class ResultCursor(val statement: Statement, val rs: ResultSet, val columnCount: Int, private val skip: Int = 0) {
    /** Счётчики `MON$` до выполнения: итог считается, когда курсор закрыт и сервер сливает статистику оператора. */
    var perfStart: PerfStart? = null
    var fetchMs = 0.0
    @Volatile var closed = false

    fun close() {
        if (closed) return
        closed = true
        runCatching { rs.close() }
        runCatching { statement.close() }
    }

    /**
     * Читает до [count] строк (но не больше [room] строк в таблице); [skip] ведущих столбцов набора в строки не попадают. Память проверяется каждые 1000 строк:
     * если свободной кучи меньше 15 %, чтение прекращается, а уже прочитанное остаётся.
     */
    fun read(count: Int, room: Int, into: MutableList<Array<Any?>>, keys: MutableList<Array<Any?>>? = null): ReadEnd {
        val want = minOf(count, room)
        var n = 0
        while (n < want) {
            if (n % 1000 == 999 && lowMemory()) return ReadEnd.MEMORY
            if (!rs.next()) return ReadEnd.END
            into.add(Array(columnCount) { i -> cell(rs.getObject(i + 1 + skip)) })
            // [skip] = 1: первым столбцом идёт RDB$DB_KEY строки, он не показывается, а складывается в [keys]
            if (skip == 1) keys?.add(arrayOf(rs.getBytes(1)))
            n++
        }
        return if (room <= count) ReadEnd.LIMIT else ReadEnd.MORE
    }

    companion object {
        /** Значение ячейки в таблице: BLOB и массивы не читаются целиком, двоичные данные показываются шестнадцатеричной строкой. */
        fun cell(v: Any?): Any? = when (v) {
            null -> null
            is java.sql.Blob -> Placeholder.BLOB
            is java.sql.Array -> Placeholder.ARRAY
            is java.sql.Clob -> v.getSubString(1, minOf(v.length(), 300L).toInt())
            is ByteArray -> v.joinToString("", "0x") { "%02X".format(it) }
            else -> v
        }

        private fun usedShare(): Double {
            val rt = Runtime.getRuntime()
            return (rt.totalMemory() - rt.freeMemory()).toDouble() / rt.maxMemory()
        }

        /** Занято больше 85 % кучи даже после сборки мусора (в «занято» входит ещё не собранный мусор). */
        fun lowMemory(): Boolean {
            if (usedShare() <= 0.85) return false
            System.gc()
            return usedShare() > 0.85
        }
    }
}

/** Чем закончилось чтение порции. */
enum class ReadEnd { MORE, END, LIMIT, MEMORY, STOPPED }

/** Сводка о прочитанных строках для строки состояния и сведений над таблицей. */
fun rowsInfo(n: Int, end: ReadEnd): String = when (end) {
    ReadEnd.END -> t("sql.rows", n)
    ReadEnd.MORE -> t("sql.rows.more", n)
    ReadEnd.LIMIT -> t("sql.rows.limit", n, SettingsStore.current.maxResultRows)
    ReadEnd.MEMORY -> t("sql.rows.memory", n)
    ReadEnd.STOPPED -> t("sql.rows.stopped", n)
}

/** Снимок счётчиков до выполнения запроса. */
class PerfStart(val before: StatSnapshot, val attachment: Long, val prepareMs: Double, val executeMs: Double)
