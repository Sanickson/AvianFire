package avianfire

import java.sql.Connection
import java.sql.ResultSet

/** SQL в этом файле пишется с `@` вместо `$`, чтобы не экранировать RDB$-имена в строках Kotlin. */
private fun s(sql: String) = sql.replace('@', '$')

private fun ResultSet.str(i: Int): String? = getString(i)?.trim()

private fun ResultSet.text(i: Int): String? = getString(i)?.trimEnd()

private fun ResultSet.int(i: Int): Int? = getInt(i).takeUnless { wasNull() }

private fun ResultSet.longOrNull(i: Int): Long? = getLong(i).takeUnless { wasNull() }

class ColumnInfo(
    val name: String,
    val position: Int,
    /** Тип в SQL (для доменной колонки это тип самого домена). */
    val typeText: String,
    /** Имя пользовательского домена или null, если у поля собственный (системный) домен. */
    val domain: String?,
    val notNull: Boolean,
    /** NOT NULL, который надо писать в определении колонки (без унаследованного от домена). */
    val ddlNotNull: Boolean,
    val defaultSource: String?,
    val computedSource: String?,
    val identity: String?,
    val description: String?,
    val charset: String?,
    val collation: String?,
    /** Составные части типа для таблицы полей. */
    val baseType: String = "",
    val length: Int? = null,
    val precision: Int? = null,
    val scale: Int? = null,
    val subType: Int? = null,
    /** Сортировка, действующая для столбца (в том числе унаследованная от домена). */
    val effectiveCollation: String? = null,
) {
    /** Границы массива, например `[1:12]`; пусто, если поле не массив. */
    var arrayBounds: String = ""

    /** Тип так, как он пишется в определении колонки: домен или тип. */
    val declaredType: String get() = domain ?: typeText
}

enum class ConstraintType(val sql: String) { PRIMARY("PRIMARY KEY"), UNIQUE("UNIQUE"), FOREIGN("FOREIGN KEY"), CHECK("CHECK") }

class ConstraintInfo(
    val name: String,
    val type: ConstraintType,
    val columns: List<String>,
    val indexName: String?,
    val refTable: String?,
    val refColumns: List<String>,
    val updateRule: String?,
    val deleteRule: String?,
    val checkSource: String?,
)

class IndexInfo(
    val name: String,
    val relation: String,
    val unique: Boolean,
    val descending: Boolean,
    val inactive: Boolean,
    val columns: List<String>,
    val expression: String?,
    val selectivity: Double?,
    /** Индекс создан под ограничение (его нельзя удалить отдельно). */
    val constraintName: String?,
)

/** Расшифровка индекса из плана, в том числе системного (`RDB$FOREIGN273`): таблица, поля, ограничение, на какую таблицу ссылается. */
class IndexDescription(
    val name: String,
    val relation: String,
    val columns: List<String>,
    val expression: String?,
    val unique: Boolean,
    val descending: Boolean,
    val inactive: Boolean,
    val selectivity: Double?,
    val constraintName: String?,
    /** `PRIMARY KEY`, `UNIQUE`, `FOREIGN KEY` или null, если индекс создан отдельно. */
    val constraintType: String?,
    val refTable: String?,
    val refColumns: List<String>,
)

class TriggerInfo(
    val name: String,
    val relation: String?,
    val typeCode: Int,
    val sequence: Int,
    val inactive: Boolean,
    val source: String,
    val description: String?,
) {
    val isDdl: Boolean get() = typeCode and 0x4000 != 0
    val isDatabase: Boolean get() = !isDdl && typeCode in 8192..8196

    val after: Boolean get() = ((typeCode + 1) and 1) == 1

    /** События DML-триггера: INSERT / UPDATE / DELETE в порядке следования. */
    val events: List<String>
        get() {
            if (isDdl || isDatabase) return emptyList()
            val list = ArrayList<String>()
            var v = (typeCode + 1) shr 1
            while (v != 0) {
                when (v and 3) { 1 -> list += "INSERT"; 2 -> list += "UPDATE"; 3 -> list += "DELETE" }
                v = v shr 2
            }
            return list
        }

    /** Например `BEFORE INSERT OR UPDATE` или `ON CONNECT`. */
    val typeText: String
        get() = when {
            isDatabase -> "ON " + databaseEvents[typeCode - 8192]
            isDdl -> "ON DDL"
            else -> (if (after) "AFTER " else "BEFORE ") + events.joinToString(" OR ")
        }

    companion object {
        val databaseEvents = listOf("CONNECT", "DISCONNECT", "TRANSACTION START", "TRANSACTION COMMIT", "TRANSACTION ROLLBACK")

        /** Код типа триггера по фазе и событиям (в порядке записи). */
        fun code(after: Boolean, events: List<String>): Int {
            var v = 0
            events.forEachIndexed { i, e -> v = v or (when (e) { "INSERT" -> 1; "UPDATE" -> 2; else -> 3 } shl (2 * i)) }
            return (v shl 1) - 1 + if (after) 1 else 0
        }
    }
}

class DependencyInfo(val name: String, val typeCode: Int, val field: String?, /** Найдено разбором EXECUTE STATEMENT, в RDB$DEPENDENCIES такой связи нет. */ val dynamic: Boolean = false) {
    val typeName: String get() = dependencyTypes[typeCode] ?: "?"

    companion object {
        val dependencyTypes = mapOf(
            0 to "TABLE", 1 to "VIEW", 2 to "TRIGGER", 3 to "COMPUTED COLUMN", 4 to "CHECK", 5 to "PROCEDURE",
            6 to "INDEX EXPRESSION", 7 to "EXCEPTION", 8 to "USER", 9 to "COLUMN", 10 to "INDEX", 14 to "GENERATOR",
            15 to "FUNCTION", 17 to "COLLATION", 18 to "PACKAGE", 19 to "PACKAGE BODY",
        )
    }
}

class ParamInfo(
    val name: String,
    val typeText: String,
    val notNull: Boolean,
    /** Значение по умолчанию вместе с ключевым словом (`= 0` или `DEFAULT 0`), как хранит сервер. */
    val defaultSource: String?,
    val description: String?,
    /** Имя взято из текста SQL как есть (в том числе в кавычках) и выводится без преобразований. */
    val rawName: Boolean = false,
    /** Как вводить значение при запуске; определяется по реальному типу поля (домен, колонка таблицы). */
    val input: InputSpec? = null,
    /** Реальный тип данных без `TYPE OF …` и без набора символов (например `DOUBLE PRECISION`, `NUMERIC(18, 2)`). */
    val realType: String? = null,
)

enum class RoutineKind { PROCEDURE, FUNCTION }

class RoutineInfo(
    val kind: RoutineKind,
    val name: String,
    val inputs: List<ParamInfo>,
    val outputs: List<ParamInfo>,
    /** Для функции: возвращаемое значение. */
    val returns: ParamInfo?,
    val source: String,
    val description: String?,
    val deterministic: Boolean = false,
)

class PrivilegeInfo(val user: String, val userType: Int, val privilege: String, val grantOption: Boolean, val field: String?, val grantor: String?)

class DomainInfo(
    val name: String,
    val typeText: String,
    val notNull: Boolean,
    val defaultSource: String?,
    val checkSource: String?,
    val charset: String?,
    val collation: String?,
    val description: String?,
    val baseType: String = "",
    val length: Int? = null,
    val precision: Int? = null,
    val scale: Int? = null,
    val subType: Int? = null,
)

class ExceptionInfo(val name: String, val number: Int, val message: String, val description: String?)

class UserInfo(val name: String, val first: String, val middle: String, val last: String, val active: Boolean, val admin: Boolean, val plugin: String?)

class RoleInfo(val name: String, val owner: String?, val description: String?, val system: Boolean)

/**
 * Выданное право из `RDB$USER_PRIVILEGES`: [objectType] (0 таблица или представление, 5 процедура, 7 исключение, 9 домен,
 * 14 генератор, 15 функция, 18 пакет), [privilege] (S, I, U, D, R, X, G для USAGE), [grantOption] 0 или 1 (с правом передачи; у членства в роли 2 значит право администратора),
 * [field] для прав на поле.
 */
class PrivRow(val objectType: Int, val objectName: String, val privilege: String, val grantOption: Int, val field: String?, val grantor: String?)

/** Участник роли или роль, выданная принципалу: [type] 8 пользователь, 13 роль. */
class MemberRow(val name: String, val type: Int, val adminOption: Boolean, val grantor: String?)

class GeneratorInfo(val name: String, val value: Long, val initial: Long?, val increment: Int?, val description: String?)

class UdfArg(val position: Int, val type: String, val mechanism: Int, val freeIt: Boolean)

/**
 * Внешняя функция. [inputs] это типы входных аргументов, [returns] тип результата, [returnMechanism]: 0 по значению,
 * 1 по ссылке, 2 или 3 по дескриптору.
 */
class UdfInfo(
    val name: String, val module: String, val entry: String, val inputs: List<String>, val returns: String,
    val returnMechanism: Int, val freeIt: Boolean, val description: String?,
)

class PackageInfo(val name: String, val header: String, val body: String?, val description: String?)

/** Чтение метаданных Firebird 3.0+ по системным таблицам. Соединение принадлежит вызывающему. */
open class Metadata(private val c: Connection) {
    /** Версия сервера: в Firebird 2.5 нет пакетов, PSQL-функций, `RDB$IDENTITY_TYPE` и таблицы `SEC$USERS`. */
    val serverVersion: FbVersion =
        runCatching { c.metaData.let { FbVersion.of(it.databaseMajorVersion, it.databaseMinorVersion) } }.getOrDefault(FbVersion.LATEST)

    private val hasPackages = serverVersion >= FbVersion.V3_0

    /** Условие «не объект пакета» для `RDB$PROCEDURES`, `RDB$FUNCTIONS` и других: у 2.5 колонки `RDB$PACKAGE_NAME` нет. */
    private val noPackage = noPackageIn("")

    private fun noPackageIn(alias: String) = if (hasPackages) "${alias}rdb@package_name is null" else "1 = 1"

    /**
     * Параметры `TYPE OF COLUMN` хранят ссылку на столбец в колонках `RDB$RELATION_NAME`, `RDB$FIELD_NAME` у `RDB$PROCEDURE_PARAMETERS`:
     * они есть уже в Firebird 2.5 (проверено на 2.5.9; «с 3.0» было ошибкой: на 2.5 ссылка терялась и показывалось `TYPE OF ДОМЕН`).
     * Наша минимальная версия 2.5, поэтому колонки читаются всегда. PSQL-функции (`RDB$FUNCTIONS`, `RDB$FUNCTION_ARGUMENTS`) появились в 3.0.
     */
    private val hasParamColumns = true
    private val hasTypeOfColumn = serverVersion >= FbVersion.V3_0
    private val relationNull = if (hasParamColumns) "and rdb@relation_name is null" else ""

    private val charsets: Map<Int, String> by lazy {
        query("select rdb@character_set_id, rdb@character_set_name from rdb@character_sets") { rs -> rs.getInt(1) to rs.str(2)!! }.toMap()
    }

    private val collations: Map<Pair<Int, Int>, String> by lazy {
        query("select rdb@character_set_id, rdb@collation_id, rdb@collation_name from rdb@collations") { rs -> (rs.getInt(1) to rs.getInt(2)) to rs.str(3)!! }.toMap()
    }

    val defaultCharset: String? by lazy {
        query("select rdb@character_set_name from rdb@database") { it.str(1) }.firstOrNull()
    }

    init {
        // Справочники читаем заранее: вложенный запрос при открытом наборе строк закрыл бы его (автокоммит).
        defaultCharset; charsets; collations
    }

    private fun <T> query(sql: String, vararg params: Any?, map: (ResultSet) -> T): List<T> =
        c.prepareStatement(s(sql)).use { ps ->
            params.forEachIndexed { i, p -> ps.setObject(i + 1, p) }
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(map(rs)) } }
        }

    // ---------- типы ----------

    private class FieldRow(
        val fieldType: Int, val subType: Int?, val length: Int, val precision: Int?, val scale: Int?,
        val charLength: Int?, val charsetId: Int?, val collationId: Int?, val segmentLength: Int?,
    )

    private fun isNumeric(f: FieldRow) = f.fieldType in listOf(7, 8, 16, 26) && ((f.scale ?: 0) < 0 || (f.subType ?: 0) in 1..2)

    private fun baseType(f: FieldRow): String = when (f.fieldType) {
        7, 8, 16, 26 -> if (isNumeric(f)) (if (f.subType == 2) "DECIMAL" else "NUMERIC") else when (f.fieldType) { 7 -> "SMALLINT"; 8 -> "INTEGER"; 16 -> "BIGINT"; else -> "INT128" }
        10 -> "FLOAT"; 27 -> "DOUBLE PRECISION"; 12 -> "DATE"; 13 -> "TIME"; 35 -> "TIMESTAMP"; 28 -> "TIME WITH TIME ZONE"
        29 -> "TIMESTAMP WITH TIME ZONE"; 23 -> "BOOLEAN"; 24, 25 -> "DECFLOAT"; 14 -> "CHAR"; 37 -> "VARCHAR"; 261 -> "BLOB"
        else -> "?"
    }

    private fun typeText(f: FieldRow, forColumn: Boolean = true): String {
        val numeric = f.fieldType in listOf(7, 8, 16, 26) && ((f.scale ?: 0) < 0 || (f.subType ?: 0) in 1..2)
        return when (f.fieldType) {
            7, 8, 16, 26 -> {
                if (numeric) {
                    val name = if (f.subType == 2) "DECIMAL" else "NUMERIC"
                    val p = f.precision?.takeIf { it > 0 } ?: when (f.fieldType) { 7 -> 4; 8 -> 9; 16 -> 18; else -> 38 }
                    "$name($p, ${-(f.scale ?: 0)})"
                } else when (f.fieldType) { 7 -> "SMALLINT"; 8 -> "INTEGER"; 16 -> "BIGINT"; else -> "INT128" }
            }
            10 -> "FLOAT"
            27 -> "DOUBLE PRECISION"
            12 -> "DATE"
            13 -> "TIME"
            35 -> "TIMESTAMP"
            28 -> "TIME WITH TIME ZONE"
            29 -> "TIMESTAMP WITH TIME ZONE"
            23 -> "BOOLEAN"
            24 -> "DECFLOAT(16)"
            25 -> "DECFLOAT(34)"
            14, 37 -> {
                val n = f.charLength?.takeIf { it > 0 } ?: f.length
                (if (f.fieldType == 14) "CHAR($n)" else "VARCHAR($n)") + charsetSuffix(f)
            }
            261 -> {
                val sub = f.subType ?: 0
                "BLOB SUB_TYPE ${if (sub == 1) "TEXT" else sub.toString()} SEGMENT SIZE ${f.segmentLength ?: 80}" + (if (sub == 1) charsetSuffix(f) else "")
            }
            else -> "UNKNOWN(${f.fieldType})"
        }
    }

    private fun charsetSuffix(f: FieldRow): String {
        val id = f.charsetId ?: return ""
        val name = charsets[id] ?: return ""
        // Кодировка БД по умолчанию в метаданных не отличить от явно указанной такой же: её не пишем.
        // Любая другая, в том числе NONE в базе с кодировкой, была указана явно.
        if (name == (defaultCharset ?: "NONE")) return ""
        return " CHARACTER SET $name"
    }

    private fun collationOf(f: FieldRow, columnCollationId: Int?): String? {
        val cs = f.charsetId ?: return null
        val id = columnCollationId ?: f.collationId ?: return null
        if (id == 0) return null
        return collations[cs to id]
    }

    private fun fieldRow(rs: ResultSet, first: Int) = FieldRow(
        fieldType = rs.getInt(first), subType = rs.int(first + 1), length = rs.getInt(first + 2), precision = rs.int(first + 3),
        scale = rs.int(first + 4), charLength = rs.int(first + 5), charsetId = rs.int(first + 6), collationId = rs.int(first + 7),
        segmentLength = rs.int(first + 8),
    )

    private val fieldColumns = "f.rdb@field_type, f.rdb@field_sub_type, f.rdb@field_length, f.rdb@field_precision, f.rdb@field_scale, " +
        "f.rdb@character_length, f.rdb@character_set_id, f.rdb@collation_id, f.rdb@segment_length"

    private fun isUserDomain(name: String?) = name != null && !name.startsWith("RDB$")

    // ---------- таблицы ----------

    fun columns(relation: String): List<ColumnInfo> {
        sourceOf.clear()
        val arrays = HashMap<String, Int>()
        val list = queryColumns(relation, arrays)
        // границы массивов читаются отдельно: вложенный запрос закрыл бы набор строк (автокоммит)
        for (c in list) {
            val source = sourceOf[c.name] ?: continue
            if ((arrays[source] ?: 0) > 0) c.arrayBounds = arrayBounds(source)
        }
        return list
    }

    private val sourceOf = HashMap<String, String>()

    private fun arrayBounds(fieldSource: String): String {
        val bounds = query("select rdb@lower_bound, rdb@upper_bound from rdb@field_dimensions where rdb@field_name = ? order by rdb@dimension", fieldSource) { it.getInt(1) to it.getInt(2) }
        return if (bounds.isEmpty()) "" else bounds.joinToString(", ", "[", "]") { "${it.first}:${it.second}" }
    }

    private val identityColumn = if (serverVersion >= FbVersion.V3_0) "rf.rdb@identity_type" else "cast(null as smallint)"

    private fun queryColumns(relation: String, arrays: MutableMap<String, Int>): List<ColumnInfo> = query(
        "select rf.rdb@field_name, rf.rdb@field_position, rf.rdb@field_source, rf.rdb@null_flag, rf.rdb@default_source, " +
            "rf.rdb@description, rf.rdb@collation_id, $identityColumn, f.rdb@computed_source, f.rdb@null_flag, $fieldColumns, f.rdb@dimensions " +
            "from rdb@relation_fields rf join rdb@fields f on f.rdb@field_name = rf.rdb@field_source " +
            "where rf.rdb@relation_name = ? order by rf.rdb@field_position",
        relation,
    ) { rs ->
        val field = fieldRow(rs, 11)
        val source = rs.str(3)
        if (source != null) { sourceOf[rs.str(1)!!] = source; arrays[source] = rs.int(20) ?: 0 }
        val identity = when (rs.int(8)) { 0 -> "GENERATED ALWAYS AS IDENTITY"; 1 -> "GENERATED BY DEFAULT AS IDENTITY"; else -> null }
        ColumnInfo(
            name = rs.str(1)!!, position = rs.getInt(2),
            typeText = typeText(field),
            domain = source?.takeIf { isUserDomain(it) },
            notNull = rs.int(4) == 1 || rs.int(10) == 1,
            ddlNotNull = rs.int(4) == 1 || (!isUserDomain(source) && rs.int(10) == 1),
            defaultSource = rs.text(5)?.trim(), computedSource = rs.text(9)?.trim(), identity = identity,
            description = rs.text(6),
            charset = field.charsetId?.let { charsets[it] },
            collation = if (source != null && isUserDomain(source)) {
                rs.int(7)?.takeIf { it != 0 }?.let { collations[(field.charsetId ?: 0) to it] }
            } else {
                collationOf(field, rs.int(7))
            },
            baseType = baseType(field),
            length = when (field.fieldType) { 14, 37 -> field.charLength?.takeIf { it > 0 } ?: field.length; 261 -> field.segmentLength ?: 80; else -> null },
            precision = if (isNumeric(field)) field.precision?.takeIf { it > 0 } else null,
            scale = if (isNumeric(field)) -(field.scale ?: 0) else null,
            subType = if (field.fieldType == 261) field.subType ?: 0 else null,
            effectiveCollation = collationOf(field, rs.int(7)),
        )
    }

    /** 0 обычная, 1 представление, 2 внешняя, 3 виртуальная, 4 GTT с сохранением строк, 5 GTT с очисткой при commit. */
    /**
     * Есть ли объект [kind] с именем [name] в базе; null для видов, которые проверять не нужно (списки, пользователи, мониторинг).
     * Процедуры и функции пакетов не считаются: у них нет собственных вкладок.
     */
    fun objectExists(kind: Kind, name: String): Boolean? {
        val sql = when (kind) {
            Kind.TABLES, Kind.VIEWS -> "select 1 from rdb@relations where rdb@relation_name = ?"
            Kind.PROCEDURES -> "select 1 from rdb@procedures where rdb@procedure_name = ? and $noPackage"
            Kind.INTERNAL_FUNCTIONS -> if (hasPackages) "select 1 from rdb@functions where rdb@function_name = ? and rdb@package_name is null" else return null
            Kind.TRIGGERS -> "select 1 from rdb@triggers where rdb@trigger_name = ?"
            Kind.DOMAINS -> "select 1 from rdb@fields where rdb@field_name = ?"
            Kind.INDEXES -> "select 1 from rdb@indices where rdb@index_name = ?"
            Kind.PACKAGES -> if (hasPackages) "select 1 from rdb@packages where rdb@package_name = ?" else return null
            else -> return null
        }
        return query(sql, name) { it.getInt(1) }.isNotEmpty()
    }

    fun relationType(name: String): Int =
        query("select coalesce(rdb@relation_type, 0) from rdb@relations where rdb@relation_name = ?", name) { it.getInt(1) }.firstOrNull() ?: 0

    /** Описания всех пользовательских таблиц и представлений одним запросом. */
    fun relationDescriptions(): Map<String, String> = query(
        "select rdb@relation_name, rdb@description from rdb@relations where coalesce(rdb@system_flag, 0) = 0 and rdb@description is not null",
    ) { it.str(1)!! to (it.text(2) ?: "") }.toMap()

    fun relationDescription(name: String): String? =
        query("select rdb@description from rdb@relations where rdb@relation_name = ?", name) { it.text(1) }.firstOrNull()

    /** Таблица индекса или null, если индекса нет. */
    fun indexRelation(index: String): String? =
        query("select rdb@relation_name from rdb@indices where rdb@index_name = ?", index) { it.str(1) }.firstOrNull()

    fun viewSource(name: String): String? =
        query("select rdb@view_source from rdb@relations where rdb@relation_name = ?", name) { it.text(1) }.firstOrNull()

    private fun segments(index: String): List<String> = query(
        "select rdb@field_name from rdb@index_segments where rdb@index_name = ? order by rdb@field_position", index,
    ) { it.str(1)!! }

    fun constraints(relation: String): List<ConstraintInfo> {
        val rows = query(
            "select rc.rdb@constraint_name, rc.rdb@constraint_type, rc.rdb@index_name, refc.rdb@update_rule, refc.rdb@delete_rule, " +
                "refc.rdb@const_name_uq from rdb@relation_constraints rc " +
                "left join rdb@ref_constraints refc on refc.rdb@constraint_name = rc.rdb@constraint_name " +
                "where rc.rdb@relation_name = ? and rc.rdb@constraint_type <> 'NOT NULL' order by rc.rdb@constraint_type, rc.rdb@constraint_name",
            relation,
        ) { rs -> arrayOf(rs.str(1), rs.str(2), rs.str(3), rs.str(4), rs.str(5), rs.str(6)) }
        return rows.map { r ->
            val type = when (r[1]) { "PRIMARY KEY" -> ConstraintType.PRIMARY; "UNIQUE" -> ConstraintType.UNIQUE; "FOREIGN KEY" -> ConstraintType.FOREIGN; else -> ConstraintType.CHECK }
            var refTable: String? = null
            var refColumns = emptyList<String>()
            if (type == ConstraintType.FOREIGN && r[5] != null) {
                val ref = query(
                    "select rc.rdb@relation_name, rc.rdb@index_name from rdb@relation_constraints rc where rc.rdb@constraint_name = ?", r[5],
                ) { rs -> rs.str(1)!! to rs.str(2)!! }.firstOrNull()
                if (ref != null) { refTable = ref.first; refColumns = segments(ref.second) }
            }
            val check = if (type == ConstraintType.CHECK) query(
                "select t.rdb@trigger_source from rdb@check_constraints cc join rdb@triggers t on t.rdb@trigger_name = cc.rdb@trigger_name " +
                    "where cc.rdb@constraint_name = ?", r[0],
            ) { it.text(1) }.firstOrNull() else null
            ConstraintInfo(
                name = r[0]!!, type = type, columns = r[2]?.let { segments(it) } ?: emptyList(), indexName = r[2],
                refTable = refTable, refColumns = refColumns,
                updateRule = r[3]?.takeIf { it != "RESTRICT" && it != "NO ACTION" }, deleteRule = r[4]?.takeIf { it != "RESTRICT" && it != "NO ACTION" },
                checkSource = check,
            )
        }
    }

    fun indices(relation: String): List<IndexInfo> {
        val constraintByIndex = query(
            "select rdb@index_name, rdb@constraint_name from rdb@relation_constraints where rdb@relation_name = ? and rdb@index_name is not null", relation,
        ) { it.str(1)!! to it.str(2)!! }.toMap()
        val rows = query(
            "select rdb@index_name, rdb@relation_name, rdb@unique_flag, rdb@index_type, rdb@index_inactive, rdb@expression_source, rdb@statistics " +
                "from rdb@indices where rdb@relation_name = ? and coalesce(rdb@system_flag, 0) = 0 order by rdb@index_name",
            relation,
        ) { rs -> arrayOf<Any?>(rs.str(1), rs.str(2), rs.int(3), rs.int(4), rs.int(5), rs.text(6), rs.getDouble(7).takeUnless { rs.wasNull() }) }
        return rows.map { r ->
            val name = r[0] as String
            IndexInfo(
                name = name, relation = r[1] as String, unique = r[2] == 1, descending = r[3] == 1, inactive = r[4] == 1,
                columns = segments(name), expression = r[5] as String?, selectivity = r[6] as Double?, constraintName = constraintByIndex[name],
            )
        }
    }

    fun allIndices(): List<IndexInfo> = query(
        "select distinct rdb@relation_name from rdb@indices where coalesce(rdb@system_flag, 0) = 0 order by 1",
    ) { it.str(1)!! }.flatMap { indices(it) }

    fun indexDescription(name: String): IndexDescription? {
        val r = query(
            "select rdb@relation_name, rdb@unique_flag, rdb@index_type, rdb@index_inactive, rdb@expression_source, rdb@statistics " +
                "from rdb@indices where rdb@index_name = ?", name,
        ) { rs -> arrayOf<Any?>(rs.str(1), rs.int(2), rs.int(3), rs.int(4), rs.text(5), rs.getDouble(6).takeUnless { rs.wasNull() }) }.firstOrNull() ?: return null
        val c = query(
            "select rc.rdb@constraint_name, rc.rdb@constraint_type, refc.rdb@const_name_uq from rdb@relation_constraints rc " +
                "left join rdb@ref_constraints refc on refc.rdb@constraint_name = rc.rdb@constraint_name where rc.rdb@index_name = ?", name,
        ) { rs -> arrayOf(rs.str(1), rs.str(2), rs.str(3)) }.firstOrNull()
        var refTable: String? = null
        var refColumns = emptyList<String>()
        if (c?.get(2) != null) {
            val ref = query("select rdb@relation_name, rdb@index_name from rdb@relation_constraints where rdb@constraint_name = ?", c[2]) { rs -> rs.str(1)!! to rs.str(2)!! }.firstOrNull()
            if (ref != null) { refTable = ref.first; refColumns = segments(ref.second) }
        }
        return IndexDescription(
            name, r[0] as String, segments(name), r[4] as String?, r[1] == 1, r[2] == 1, r[3] == 1, r[5] as Double?,
            c?.get(0), c?.get(1), refTable, refColumns,
        )
    }

    fun index(name: String): IndexInfo? {
        val rel = query("select rdb@relation_name from rdb@indices where rdb@index_name = ?", name) { it.str(1) }.firstOrNull() ?: return null
        return indices(rel).firstOrNull { it.name == name }
    }

    // ---------- триггеры ----------

    private val triggerColumns = "rdb@trigger_name, rdb@relation_name, rdb@trigger_type, rdb@trigger_sequence, rdb@trigger_inactive, rdb@trigger_source, rdb@description"

    private fun trigger(rs: ResultSet) = TriggerInfo(
        rs.str(1)!!, rs.str(2), rs.getInt(3), rs.getInt(4), rs.int(5) == 1, rs.text(6) ?: "", rs.text(7),
    )

    fun triggersOf(relation: String): List<TriggerInfo> = query(
        "select $triggerColumns from rdb@triggers where rdb@relation_name = ? and coalesce(rdb@system_flag, 0) = 0 " +
            "and rdb@trigger_name not in (select rdb@trigger_name from rdb@check_constraints) " +
            "order by rdb@trigger_type, rdb@trigger_sequence, rdb@trigger_name",
        relation,
    ) { trigger(it) }

    /** Пользовательские триггеры базы (не триггеры ограничений): имя и признак «неактивен». */
    fun triggerStates(): List<Pair<String, Boolean>> = query(
        "select rdb@trigger_name, coalesce(rdb@trigger_inactive, 0) from rdb@triggers where coalesce(rdb@system_flag, 0) = 0 " +
            "and rdb@trigger_name not in (select rdb@trigger_name from rdb@check_constraints) order by 1",
    ) { it.str(1)!!.trim() to (it.getInt(2) != 0) }

    fun trigger(name: String): TriggerInfo? =
        query("select $triggerColumns from rdb@triggers where rdb@trigger_name = ?", name) { trigger(it) }.firstOrNull()

    /** Триггеры по списку имён одним запросом (для пачек: на удалённой базе число обращений важнее объёма). Нет в базе: нет и в результате. */
    fun triggers(names: List<String>): Map<String, TriggerInfo> {
        if (names.isEmpty()) return emptyMap()
        val marks = names.joinToString(",") { "?" }
        return query("select $triggerColumns from rdb@triggers where rdb@trigger_name in ($marks)", *names.toTypedArray()) { trigger(it) }
            .associateBy { it.name.trim() }
    }

    // ---------- зависимости ----------

    /**
     * Объекты, использующие поле [field] таблицы или представления [relation], по `RDB$DEPENDENCIES`.
     * Процедуры и функции пакета сводятся к самому пакету; вычисляемые поля других таблиц показываются как `ТАБЛИЦА.ПОЛЕ` с кодом 3.
     */
    fun fieldUsage(relation: String, field: String): List<DependencyInfo> {
        val base = query(
            (if (hasPackages) "select distinct coalesce(rdb@package_name, rdb@dependent_name), case when rdb@package_name is not null then 18 else rdb@dependent_type end "
            else "select distinct rdb@dependent_name, rdb@dependent_type ") +
                "from rdb@dependencies where rdb@depended_on_name = ? and rdb@field_name = ? and rdb@depended_on_type in (0, 1) and rdb@dependent_type <> 3",
            relation, field,
        ) { DependencyInfo(it.str(1)!!, it.getInt(2), null) }
        val computed = query(
            "select distinct rf.rdb@relation_name, rf.rdb@field_name from rdb@dependencies d " +
                "join rdb@relation_fields rf on rf.rdb@field_source = d.rdb@dependent_name " +
                "where d.rdb@depended_on_name = ? and d.rdb@field_name = ? and d.rdb@dependent_type = 3 and d.rdb@depended_on_type in (0, 1)",
            relation, field,
        ) { DependencyInfo("${it.str(1)}.${it.str(2)}", 3, null) }
        return (base + computed).sortedWith(compareBy({ it.typeCode }, { it.name }))
    }

    /** Внешние ключи других таблиц, ссылающиеся на поле [field] таблицы [relation]: пары (ограничение, таблица). */
    fun referencingKeys(relation: String, field: String): List<Pair<String, String>> = query(
        "select distinct fk.rdb@constraint_name, fk.rdb@relation_name from rdb@ref_constraints rc " +
            "join rdb@relation_constraints fk on fk.rdb@constraint_name = rc.rdb@constraint_name " +
            "join rdb@relation_constraints pk on pk.rdb@constraint_name = rc.rdb@const_name_uq " +
            "join rdb@index_segments s on s.rdb@index_name = pk.rdb@index_name " +
            "where pk.rdb@relation_name = ? and s.rdb@field_name = ? order by 2, 1",
        relation, field,
    ) { it.str(1)!! to it.str(2)!! }

    /** Внешние ключи (ограничение, таблица), ссылающиеся на первичный ключ таблицы [relation], в том числе её собственные. */
    fun referencingPrimaryKey(relation: String): List<Pair<String, String>> = query(
        "select distinct fk.rdb@constraint_name, fk.rdb@relation_name from rdb@ref_constraints rc " +
            "join rdb@relation_constraints fk on fk.rdb@constraint_name = rc.rdb@constraint_name " +
            "join rdb@relation_constraints pk on pk.rdb@constraint_name = rc.rdb@const_name_uq " +
            "where pk.rdb@relation_name = ? and pk.rdb@constraint_type = 'PRIMARY KEY' order by 2, 1",
        relation,
    ) { it.str(1)!! to it.str(2)!! }

    /** Текст объекта для разбора операций над таблицами; null, если у такого типа объекта текста нет. */
    fun objectSource(typeCode: Int, name: String): String? {
        val sql = when (typeCode) {
            1 -> "select rdb@view_source from rdb@relations where rdb@relation_name = ?"
            2 -> "select rdb@trigger_source from rdb@triggers where rdb@trigger_name = ?"
            5 -> "select rdb@procedure_source from rdb@procedures where rdb@procedure_name = ? and $noPackage"
            15 -> if (hasTypeOfColumn) "select rdb@function_source from rdb@functions where rdb@function_name = ? and $noPackage" else return null
            18, 19 -> "select rdb@package_body_source from rdb@packages where rdb@package_name = ?"
            else -> return null
        }
        return query(sql, name) { it.text(1) }.firstOrNull()
    }

    /** Объекты (код зависимости, имя, текст), в тексте которых есть слово `statement`: кандидаты на EXECUTE STATEMENT. Отбор на стороне сервера. */
    fun executeStatementObjects(): List<Triple<Int, String, String>> {
        val filter = "containing 'statement'"
        val result = ArrayList<Triple<Int, String, String>>()
        fun load(code: Int, sql: String) = query(sql) { Triple(code, it.str(1)!!, it.text(2) ?: "") }.let { result += it }
        load(5, "select rdb@procedure_name, rdb@procedure_source from rdb@procedures where $noPackage and rdb@procedure_source $filter")
        load(2, "select rdb@trigger_name, rdb@trigger_source from rdb@triggers where rdb@trigger_source $filter")
        if (hasTypeOfColumn) load(15, "select rdb@function_name, rdb@function_source from rdb@functions where $noPackage and rdb@function_source $filter")
        if (hasPackages) load(19, "select rdb@package_name, rdb@package_body_source from rdb@packages where rdb@package_body_source $filter")
        return result
    }

    /** Текст объекта с PSQL: [typeCode] как в `RDB$DEPENDENCIES` (2 триггер, 5 процедура, 15 функция, 19 тело пакета). */
    class SourceRow(val typeCode: Int, val name: String, val text: String)

    /**
     * Тексты всех процедур, триггеров, PSQL-функций и тел пакетов базы (кроме системных объектов): один проход по базе вместо чтения по объекту.
     * [onChunk] вызывается после каждого вида, чтобы вызывающий мог проверить отмену (бросив исключение).
     */
    fun routineSources(onChunk: () -> Unit = {}): List<SourceRow> {
        val result = ArrayList<SourceRow>()
        fun load(code: Int, sql: String) { query(sql) { SourceRow(code, it.str(1)!!, it.text(2) ?: "") }.let { result += it }; onChunk() }
        load(5, "select rdb@procedure_name, rdb@procedure_source from rdb@procedures where $noPackage and coalesce(rdb@system_flag, 0) = 0")
        load(2, "select rdb@trigger_name, rdb@trigger_source from rdb@triggers where coalesce(rdb@system_flag, 0) = 0")
        if (hasTypeOfColumn) load(15, "select rdb@function_name, rdb@function_source from rdb@functions where $noPackage and rdb@module_name is null and coalesce(rdb@system_flag, 0) = 0")
        if (hasPackages) load(19, "select rdb@package_name, rdb@package_body_source from rdb@packages where coalesce(rdb@system_flag, 0) = 0")
        return result
    }

    /** Если [trigger] это триггер ограничения CHECK (системный флаг 3, `CHECK_157`): таблица и имя ограничения. */
    fun checkTriggerOwner(trigger: String): Pair<String, String>? = query(
        "select rc.rdb@relation_name, cc.rdb@constraint_name from rdb@triggers t " +
            "join rdb@check_constraints cc on cc.rdb@trigger_name = t.rdb@trigger_name " +
            "join rdb@relation_constraints rc on rc.rdb@constraint_name = cc.rdb@constraint_name " +
            "where t.rdb@trigger_name = ? and t.rdb@system_flag = 3",
        trigger.trim(),
    ) { it.str(1)!!.trim() to it.str(2)!!.trim() }.firstOrNull()

    /**
     * Объекты, зависящие от внешних функций [names] (записи `RDB$DEPENDENCIES` с типом зависимости 15), одним запросом: имя функции → объекты.
     * Только то, что записал сервер; вызовы в `EXECUTE STATEMENT` и тексты процедур в нём не видны.
     */
    fun udfDependents(names: Collection<String>): Map<String, List<DependencyInfo>> {
        val wanted = names.mapTo(HashSet()) { it.trim() }
        val rows = query(
            "select distinct rdb@depended_on_name, rdb@dependent_name, rdb@dependent_type, rdb@field_name from rdb@dependencies where rdb@depended_on_type = 15",
        ) { it.str(1)!!.trim() to DependencyInfo(it.str(2)!!, it.getInt(3), it.str(4)) }
        // триггеры ограничения CHECK (`CHECK_157`, системный флаг 3) это одно ограничение таблицы: показываются как CHECK с именем ограничения, а не как два триггера
        val checks = query(
            "select t.rdb@trigger_name, cc.rdb@constraint_name, rc.rdb@relation_name from rdb@triggers t " +
                "join rdb@check_constraints cc on cc.rdb@trigger_name = t.rdb@trigger_name " +
                "join rdb@relation_constraints rc on rc.rdb@constraint_name = cc.rdb@constraint_name where t.rdb@system_flag = 3",
        ) { it.str(1)!! to (it.str(2)!! to it.str(3)) }.toMap()
        // вычисляемое поле и столбец представления с выражением записаны как «зависимый» с типом 3 и именем системного домена (`RDB$5`): по домену находим таблицу или представление
        val exprFields = query(
            "select rf.rdb@field_source, rf.rdb@relation_name, rf.rdb@field_name, r.rdb@view_source from rdb@relation_fields rf " +
                "join rdb@relations r on r.rdb@relation_name = rf.rdb@relation_name where rf.rdb@field_source starting with 'RDB\$' and coalesce(r.rdb@system_flag, 0) = 0",
        ) { arrayOf(it.str(1)!!, it.str(2)!!, it.str(3)!!, it.text(4)) }.groupBy { it[0] as String }
        return rows.filter { it.first in wanted }.flatMap { (udf, dep) ->
            val check = if (dep.typeCode == 2) checks[dep.name] else null
            when {
                check != null -> listOf(udf to DependencyInfo(check.first, 4, check.second))
                dep.typeCode == 3 -> exprFields[dep.name]?.map { f -> udf to DependencyInfo(f[1] as String, if (f[3] != null) 1 else 3, f[2] as String) } ?: listOf(udf to dep)
                else -> listOf(udf to dep)
            }
        }.distinctBy { (udf, dep) -> Triple(udf, dep.typeCode, dep.name) }.groupBy({ it.first }, { it.second })
    }

    /**
     * Объекты, от которых зависит [name]. К записям RDB$DEPENDENCIES добавляются домены из описания полей таблицы и параметров
     * процедуры или функции. Параметры `TYPE OF COLUMN t.c` пропускаются: их домен приходит от чужой колонки, это опосредованная связь.
     */
    fun dependsOn(name: String): List<DependencyInfo> {
        val base = query(
            "select distinct rdb@depended_on_name, rdb@depended_on_type, rdb@field_name from rdb@dependencies where rdb@dependent_name = ? " +
                "order by 2, 1, 3",
            name,
        ) { DependencyInfo(it.str(1)!!, it.getInt(2), it.str(3)) }
            .filter { it.name.isNotEmpty() } // у UDF в `RDB$DEPENDENCIES` бывает строка с пустым именем домена
        val domains = query(
            "select rdb@field_source from rdb@relation_fields where rdb@relation_name = ? " +
                "union select rdb@field_source from rdb@procedure_parameters where rdb@procedure_name = ? and $noPackage $relationNull" +
                (if (hasTypeOfColumn) " union select rdb@field_source from rdb@function_arguments where rdb@function_name = ? and $noPackage and rdb@relation_name is null" else ""),
            *(if (hasTypeOfColumn) arrayOf(name, name, name) else arrayOf(name, name)),
        ) { it.str(1) }.filterNotNull().filter { isUserDomain(it) }
            .map { DependencyInfo(it, 9, null) }
        return (base + domains).distinctBy { Triple(it.typeCode, it.name, it.field) }
    }

    /** Объекты, которые используют [name]. Для домена добавляются поля таблиц и параметры, объявленные с этим доменом. */
    fun usedBy(name: String): List<DependencyInfo> {
        val base = query(
            "select distinct rdb@dependent_name, rdb@dependent_type, rdb@field_name from rdb@dependencies where rdb@depended_on_name = ? " +
                "order by 2, 1, 3",
            name,
        ) { DependencyInfo(it.str(1)!!, it.getInt(2), it.str(3)) }
            .filter { it.name.isNotEmpty() }
        if (!isUserDomain(name) || query("select 1 from rdb@fields where rdb@field_name = ?", name) { 1 }.isEmpty()) return base
        val users = query(
            "select rdb@relation_name, 0, rdb@field_name from rdb@relation_fields where rdb@field_source = ? " +
                "union select rdb@procedure_name, 5, rdb@parameter_name from rdb@procedure_parameters where rdb@field_source = ? and $noPackage $relationNull" +
                (if (hasTypeOfColumn) " union select rdb@function_name, 15, rdb@argument_name from rdb@function_arguments where rdb@field_source = ? and $noPackage and rdb@relation_name is null" else ""),
            *(if (hasTypeOfColumn) arrayOf(name, name, name) else arrayOf(name, name)),
        ) { DependencyInfo(it.str(1)!!, it.getInt(2), it.str(3)) }
        return (base + users).distinctBy { Triple(it.typeCode, it.name, it.field) }
    }

    // ---------- процедуры и функции ----------

    private val paramRelation = if (hasParamColumns) "p.rdb@relation_name" else "cast(null as varchar(31))"
    private val paramField = if (hasParamColumns) "p.rdb@field_name" else "cast(null as varchar(31))"

    private val procParamSql = "select p.rdb@parameter_name, p.rdb@parameter_type, p.rdb@field_source, p.rdb@parameter_mechanism, $paramRelation, " +
        "$paramField, p.rdb@null_flag, p.rdb@default_source, p.rdb@description, $fieldColumns, f.rdb@null_flag, f.rdb@default_source " +
        "from rdb@procedure_parameters p join rdb@fields f on f.rdb@field_name = p.rdb@field_source " +
        "where p.rdb@procedure_name = ? and ${noPackageIn("p.")} order by p.rdb@parameter_type, p.rdb@parameter_number"

    fun procedure(name: String): RoutineInfo? {
        val head = query(
            "select rdb@procedure_source, rdb@description from rdb@procedures where rdb@procedure_name = ? and $noPackage", name,
        ) { rs -> (rs.text(1) ?: "") to rs.text(2) }.firstOrNull() ?: return null
        val inputs = ArrayList<ParamInfo>()
        val outputs = ArrayList<ParamInfo>()
        c.prepareStatement(s(procParamSql)).use { ps ->
            ps.setString(1, name)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    // порядок колонок: name, type, source, mechanism, relation, field, null_flag, default, description, поля домена
                    val pname = rs.str(1)!!
                    val isOut = rs.getInt(2) == 1
                    val p = paramFromProcRow(rs, pname, !isOut)
                    if (isOut) outputs += p else inputs += p
                }
            }
        }
        return RoutineInfo(RoutineKind.PROCEDURE, name, inputs, outputs, null, head.first, head.second)
    }

    /** Процедуры по списку имён: заголовки одним запросом, параметры вторым (для пачек). Нет в базе: нет и в результате. */
    fun procedures(names: List<String>): Map<String, RoutineInfo> {
        if (names.isEmpty()) return emptyMap()
        val marks = names.joinToString(",") { "?" }
        val heads = query(
            "select rdb@procedure_name, rdb@procedure_source, rdb@description from rdb@procedures where rdb@procedure_name in ($marks) and $noPackage",
            *names.toTypedArray(),
        ) { rs -> Triple(rs.str(1)!!, rs.text(2) ?: "", rs.text(3)) }
        val inputs = HashMap<String, MutableList<ParamInfo>>()
        val outputs = HashMap<String, MutableList<ParamInfo>>()
        val sql = procParamSql.replace("p.rdb@procedure_name = ?", "p.rdb@procedure_name in ($marks)")
            .replace("from rdb@procedure_parameters p", ", p.rdb@procedure_name from rdb@procedure_parameters p")
            .replace("order by p.rdb@parameter_type", "order by p.rdb@procedure_name, p.rdb@parameter_type")
        c.prepareStatement(s(sql)).use { ps ->
            names.forEachIndexed { i, n -> ps.setString(i + 1, n) }
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val owner = rs.str(21)!!
                    val isOut = rs.getInt(2) == 1
                    val p = paramFromProcRow(rs, rs.str(1)!!, !isOut)
                    (if (isOut) outputs else inputs).getOrPut(owner) { ArrayList() } += p
                }
            }
        }
        return heads.associate { (n, src, descr) ->
            n to RoutineInfo(RoutineKind.PROCEDURE, n, inputs[n].orEmpty(), outputs[n].orEmpty(), null, src, descr)
        }
    }

    /** Хранимые функции по списку имён (для пачек); на серверах без PSQL-функций пусто. */
    fun functions(names: List<String>): Map<String, RoutineInfo> {
        if (names.isEmpty() || !hasTypeOfColumn) return emptyMap()
        val marks = names.joinToString(",") { "?" }
        class Head(val name: String, val source: String?, val descr: String?, val returnPos: Int?, val deterministic: Boolean)
        val heads = query(
            "select rdb@function_name, rdb@function_source, rdb@description, rdb@return_argument, rdb@deterministic_flag from rdb@functions " +
                "where rdb@function_name in ($marks) and $noPackage",
            *names.toTypedArray(),
        ) { rs -> Head(rs.str(1)!!, rs.text(2), rs.text(3), rs.int(4), rs.int(5) == 1) }.associateBy { it.name }
        val inputs = HashMap<String, MutableList<ParamInfo>>()
        val returns = HashMap<String, ParamInfo>()
        c.prepareStatement(
            s(
                "select a.rdb@argument_name, a.rdb@argument_position, a.rdb@field_source, a.rdb@argument_mechanism, a.rdb@relation_name, a.rdb@field_name, " +
                    "a.rdb@null_flag, a.rdb@default_source, a.rdb@description, $fieldColumns, f.rdb@null_flag, f.rdb@default_source, a.rdb@function_name " +
                    "from rdb@function_arguments a join rdb@fields f on f.rdb@field_name = a.rdb@field_source " +
                    "where a.rdb@function_name in ($marks) and a.$noPackage order by a.rdb@function_name, a.rdb@argument_position",
            ),
        ).use { ps ->
            names.forEachIndexed { i, n -> ps.setString(i + 1, n) }
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val owner = rs.str(21)!!
                    val position = rs.getInt(2)
                    val isReturn = position == heads[owner]?.returnPos
                    val p = paramFromProcRow(rs, rs.str(1) ?: "", !isReturn)
                    if (isReturn) returns[owner] = p else inputs.getOrPut(owner) { ArrayList() } += p
                }
            }
        }
        return heads.mapValues { (n, h) -> RoutineInfo(RoutineKind.FUNCTION, n, inputs[n].orEmpty(), emptyList(), returns[n], h.source ?: "", h.descr, h.deterministic) }
    }

    private fun paramFromProcRow(rs: ResultSet, name: String, isInput: Boolean): ParamInfo {
        val source = rs.str(3)
        val mechanism = rs.int(4)
        val rel = rs.str(5)
        val field = rs.str(6)
        val f = fieldRow(rs, 10)
        val type = when {
            mechanism == 1 && rel != null && field != null -> "TYPE OF COLUMN ${quoteIdentifier(rel)}.${quoteIdentifier(field)}"
            mechanism == 1 && isUserDomain(source) -> "TYPE OF ${quoteIdentifier(source!!)}"
            isUserDomain(source) -> quoteIdentifier(source!!)
            else -> typeText(f) + (collationOf(f, null)?.let { " COLLATE $it" } ?: "")
        }
        val userDomain = isUserDomain(source)
        // NOT NULL, унаследованный от пользовательского домена, в объявлении параметра не повторяется
        val own = if (userDomain) rs.int(7) == 1 && rs.int(19) != 1 else rs.int(7) == 1 || rs.int(19) == 1
        // у параметра без домена значение по умолчанию может храниться в его собственном системном домене
        val default = rs.text(8)?.trim()
            ?: if (isInput && !userDomain) rs.text(20)?.trim()?.let { if (it.startsWith("=")) it else "= " + it.removePrefix("DEFAULT ").removePrefix("default ") } else null
        return ParamInfo(name, type, own, default, rs.text(9), input = inputSpec(f), realType = typeText(f).replace(Regex(" CHARACTER SET \\S+"), ""))
    }

    private fun inputSpec(f: FieldRow): InputSpec = when (f.fieldType) {
        7, 8, 16, 26 -> {
            val bits = when (f.fieldType) { 7 -> 16; 8 -> 32; 16 -> 64; else -> 128 }
            if (isNumeric(f)) InputSpec(ValueKind.DECIMAL, bits, f.precision?.takeIf { it > 0 } ?: when (bits) { 16 -> 4; 32 -> 9; 64 -> 18; else -> 38 }, -(f.scale ?: 0))
            else InputSpec(ValueKind.INTEGER, bits)
        }
        10, 27, 24, 25 -> InputSpec(ValueKind.FLOAT)
        12 -> InputSpec(ValueKind.DATE)
        13 -> InputSpec(ValueKind.TIME)
        35 -> InputSpec(ValueKind.TIMESTAMP)
        23 -> InputSpec(ValueKind.BOOLEAN)
        14, 37 -> InputSpec(ValueKind.TEXT, maxLength = f.charLength?.takeIf { it > 0 } ?: f.length)
        else -> InputSpec(ValueKind.TEXT)
    }

    /** Имена хранимых функций на PSQL вне пакетов (не внешних UDF): их вызовы отладчик может выполнять сам. */
    fun userFunctionNames(): Set<String> = query(
        "select rdb@function_name from rdb@functions where $noPackage and rdb@module_name is null and coalesce(rdb@system_flag, 0) = 0",
    ) { it.str(1) }.filterNotNull().toSet()

    fun function(name: String): RoutineInfo? {
        if (!hasTypeOfColumn) return null // PSQL-функции появились в 3.0
        val head = query(
            "select rdb@function_source, rdb@description, rdb@return_argument, rdb@deterministic_flag, rdb@module_name from rdb@functions " +
                "where rdb@function_name = ? and $noPackage", name,
        ) { rs -> arrayOf<Any?>(rs.text(1), rs.text(2), rs.int(3), rs.int(4), rs.str(5)) }.firstOrNull() ?: return null
        val returnPosition = head[2] as Int?
        val inputs = ArrayList<ParamInfo>()
        var returns: ParamInfo? = null
        c.prepareStatement(
            s(
                "select a.rdb@argument_name, a.rdb@argument_position, a.rdb@field_source, a.rdb@argument_mechanism, a.rdb@relation_name, a.rdb@field_name, " +
                    "a.rdb@null_flag, a.rdb@default_source, a.rdb@description, $fieldColumns, f.rdb@null_flag, f.rdb@default_source " +
                    "from rdb@function_arguments a join rdb@fields f on f.rdb@field_name = a.rdb@field_source " +
                    "where a.rdb@function_name = ? and a.$noPackage order by a.rdb@argument_position",
            ),
        ).use { ps ->
            ps.setString(1, name)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val position = rs.getInt(2)
                    val p = paramFromProcRow(rs, rs.str(1) ?: "", position != returnPosition)
                    if (position == returnPosition) returns = p else inputs += p
                }
            }
        }
        return RoutineInfo(RoutineKind.FUNCTION, name, inputs, emptyList(), returns, (head[0] as String?) ?: "", head[1] as String?, head[3] == 1)
    }

    // ---------- прочие объекты ----------

    fun domain(name: String): DomainInfo? = query(
        "select f.rdb@validation_source, f.rdb@default_source, f.rdb@null_flag, f.rdb@description, $fieldColumns " +
            "from rdb@fields f where f.rdb@field_name = ?", name,
    ) { rs -> domainRow(rs, name) }.firstOrNull()

    private fun domainRow(rs: java.sql.ResultSet, name: String): DomainInfo {
        val field = fieldRow(rs, 5)
        return DomainInfo(
            name, typeText(field), rs.int(3) == 1, rs.text(2)?.trim(), rs.text(1)?.trim(),
            field.charsetId?.let { charsets[it] }, collationOf(field, null), rs.text(4),
            baseType = baseType(field),
            length = when (field.fieldType) { 14, 37 -> field.charLength?.takeIf { it > 0 } ?: field.length; 261 -> field.segmentLength ?: 80; else -> null },
            precision = if (isNumeric(field)) field.precision?.takeIf { it > 0 } else null,
            scale = if (isNumeric(field)) -(field.scale ?: 0) else null,
            subType = if (field.fieldType == 261) field.subType ?: 0 else null,
        )
    }

    /** Все пользовательские домены одним запросом (для выбора в диалогах). */
    fun allDomains(): List<DomainInfo> = query(
        "select f.rdb@validation_source, f.rdb@default_source, f.rdb@null_flag, f.rdb@description, $fieldColumns, f.rdb@field_name " +
            "from rdb@fields f where coalesce(f.rdb@system_flag, 0) = 0 and f.rdb@field_name not starting with 'RDB@' order by f.rdb@field_name",
    ) { rs -> domainRow(rs, rs.str(14)!!) }

    fun charsetNames(): List<String> = charsets.values.filter { it != "NONE" || true }.sorted()

    /** Сортировки по именам кодировок. */
    fun collationsByCharset(): Map<String, List<String>> {
        val byId = query("select rdb@character_set_id, rdb@collation_name from rdb@collations order by 2") { it.getInt(1) to it.str(2)!! }
        return byId.groupBy({ charsets[it.first] ?: "" }, { it.second })
    }

    fun generatorValue(name: String): Long =
        c.createStatement().use { st -> st.executeQuery("select gen_id(${quoteIdentifier(name)}, 0) from rdb\$database").use { rs -> rs.next(); rs.getLong(1) } }

    fun generatorDescription(name: String): String? =
        query("select rdb@description from rdb@generators where rdb@generator_name = ?", name) { it.text(1) }.firstOrNull()

    fun exception(name: String): ExceptionInfo? = query(
        "select rdb@exception_number, rdb@message, rdb@description from rdb@exceptions where rdb@exception_name = ?", name,
    ) { ExceptionInfo(name, it.getInt(1), it.text(2) ?: "", it.text(3)) }.firstOrNull()

    /**
     * Генераторы с текущим значением. [names] null: все пользовательские по алфавиту; иначе только перечисленные (в этом порядке,
     * несуществующие пропускаются). Начальное значение и шаг есть с Firebird 4, раньше они пусты.
     */
    fun generators(names: List<String>?): List<GeneratorInfo> {
        val head = "select rdb@generator_name, %s, %s, rdb@description from rdb@generators where coalesce(rdb@system_flag, 0) = 0 order by 1"
        val map = LinkedHashMap<String, GeneratorInfo>()
        val rows = try {
            query(String.format(head, "rdb@initial_value", "rdb@generator_increment")) { arrayOf<Any?>(it.str(1)!!, it.longOrNull(2), it.int(3), it.text(4)) }
        } catch (e: java.sql.SQLException) {
            query(String.format(head, "cast(null as bigint)", "cast(null as integer)")) { arrayOf<Any?>(it.str(1)!!, null, null, it.text(4)) }
        }
        val wanted = names?.toSet()
        for (r in rows) {
            val name = r[0] as String
            if (wanted != null && name !in wanted) continue
            map[name] = GeneratorInfo(name, generatorValue(name), r[1] as Long?, r[2] as Int?, r[3] as String?)
        }
        return if (names == null) map.values.toList() else names.mapNotNull { map[it] }
    }

    /** Исключения по номеру. [names] как у [generators]. */
    fun exceptions(names: List<String>?): List<ExceptionInfo> {
        val all = query("select rdb@exception_name, rdb@exception_number, rdb@message, rdb@description from rdb@exceptions where coalesce(rdb@system_flag, 0) = 0 order by 2") {
            ExceptionInfo(it.str(1)!!, it.getInt(2), it.text(3) ?: "", it.text(4))
        }
        if (names == null) return all
        val byName = all.associateBy { it.name }
        return names.mapNotNull { byName[it] }
    }

    /** Внешние функции (UDF), объявленные в базе. [names] как у [generators]. */
    fun udfs(names: List<String>?): List<UdfInfo> {
        val heads = query(
            "select rdb@function_name, rdb@module_name, rdb@entrypoint, rdb@return_argument, rdb@description from rdb@functions " +
                "where rdb@module_name is not null and coalesce(rdb@system_flag, 0) = 0 order by 1",
        ) { arrayOf<Any?>(it.str(1)!!, it.str(2) ?: "", it.str(3) ?: "", it.int(4) ?: 0, it.text(5)) }
        val wanted = names?.toSet()
        val selected = heads.filter { wanted == null || it[0] as String in wanted }
        val args = HashMap<String, ArrayList<UdfArg>>()
        query(
            "select rdb@function_name, rdb@argument_position, rdb@mechanism, rdb@field_type, rdb@field_scale, rdb@field_length, " +
                "rdb@field_sub_type, rdb@field_precision, rdb@character_set_id, rdb@character_length from rdb@function_arguments " +
                "where $noPackage order by rdb@function_name, rdb@argument_position",
        ) { rs ->
            val mechanism = rs.int(3) ?: 0
            val field = FieldRow(rs.getInt(4), rs.int(7), rs.getInt(6), rs.int(8), rs.int(5), rs.int(10), rs.int(9), null, null)
            val type = when (field.fieldType) { 40 -> "CSTRING(${field.length})"; 261 -> "BLOB"; else -> typeText(field) }
            rs.str(1)!! to UdfArg(rs.getInt(2), type, kotlin.math.abs(mechanism), mechanism < 0)
        }.forEach { (n, a) -> args.getOrPut(n) { ArrayList() } += a }
        val infos = selected.map { h ->
            val name = h[0] as String
            val returnPosition = h[3] as Int
            val list = args[name].orEmpty()
            val ret = list.firstOrNull { it.position == returnPosition }
            val inputs = list.filter { it !== ret }.map { it.type + if (it.mechanism == 2) " BY DESCRIPTOR" else "" }
            UdfInfo(name, h[1] as String, h[2] as String, inputs, ret?.type ?: "", ret?.mechanism ?: 1, ret?.freeIt == true, h[4] as String?)
        }
        return if (names == null) infos else names.mapNotNull { n -> infos.firstOrNull { it.name == n } }
    }

    // ---------- безопасность ----------

    /** Пользователи базы безопасности (нужны права администратора, иначе виден только сам пользователь). */
    fun users(): List<UserInfo> = if (serverVersion < FbVersion.V3_0) emptyList() else query(
        "select sec@user_name, sec@first_name, sec@middle_name, sec@last_name, sec@active, sec@admin, sec@plugin from sec@users order by 1",
    ) { UserInfo(it.str(1)!!, it.str(2).orEmpty(), it.str(3).orEmpty(), it.str(4).orEmpty(), it.getBoolean(5), it.getBoolean(6), it.str(7)) }

    fun roles(): List<RoleInfo> = query(
        "select rdb@role_name, rdb@owner_name, rdb@description, rdb@system_flag from rdb@roles order by 1",
    ) { RoleInfo(it.str(1)!!, it.str(2), it.text(3), (it.int(4) ?: 0) != 0) }

    /** Имена, которым выдавались права или роли (пользователи и роли), в том числе пользователи без записи в базе безопасности. */
    fun grantees(): List<Pair<String, Int>> = query(
        "select distinct rdb@user, rdb@user_type from rdb@user_privileges where rdb@user_type in (8, 13) order by 1",
    ) { it.str(1)!! to it.getInt(2) }

    /** Права на объекты (без членства в ролях), выданные пользователю ([userType] 8) или роли (13). */
    fun privilegesOf(user: String, userType: Int): List<PrivRow> = query(
        "select rdb@object_type, rdb@relation_name, rdb@privilege, rdb@grant_option, rdb@field_name, rdb@grantor from rdb@user_privileges " +
            "where rdb@user = ? and rdb@user_type = ? and rdb@privilege <> 'M' order by 2, 3",
        user, userType,
    ) { PrivRow(it.getInt(1), it.str(2)!!, it.str(3)!!, it.int(4) ?: 0, it.str(5), it.str(6)) }

    /** Роли, выданные пользователю или роли. */
    fun rolesOf(user: String, userType: Int): List<MemberRow> = query(
        "select rdb@relation_name, rdb@grant_option, rdb@grantor from rdb@user_privileges where rdb@user = ? and rdb@user_type = ? and rdb@privilege = 'M' order by 1",
        user, userType,
    ) { MemberRow(it.str(1)!!, 13, (it.int(2) ?: 0) == 2, it.str(3)) }

    /** Кому выдана роль. */
    fun membersOf(role: String): List<MemberRow> = query(
        "select rdb@user, rdb@user_type, rdb@grant_option, rdb@grantor from rdb@user_privileges where rdb@relation_name = ? and rdb@privilege = 'M' order by 1",
        role,
    ) { MemberRow(it.str(1)!!, it.getInt(2), (it.int(3) ?: 0) == 2, it.str(4)) }

    fun pkg(name: String): PackageInfo? = if (!hasPackages) null else query(
        "select rdb@package_header_source, rdb@package_body_source, rdb@description from rdb@packages where rdb@package_name = ?", name,
    ) { PackageInfo(name, it.text(1) ?: "", it.text(2), it.text(3)) }.firstOrNull()

    /** Выданные права на объекты: (тип объекта, имя, права). Права владельца и самому себе пропускаются. */
    class GrantRow(val objectType: Int, val objectName: String, val user: String, val userType: Int, val privileges: List<String>, val grantOption: Boolean)

    fun allGrants(): List<GrantRow> {
        val rows = query(
            "select rdb@object_type, rdb@relation_name, rdb@user, rdb@user_type, rdb@privilege, rdb@grant_option, rdb@field_name, rdb@grantor " +
                "from rdb@user_privileges where rdb@user <> rdb@grantor and rdb@field_name is null and rdb@privilege <> 'M' order by 2, 3, 5",
        ) { arrayOf<Any?>(it.getInt(1), it.str(2), it.str(3), it.getInt(4), it.str(5), it.int(6)) }
        return rows.groupBy { Triple(it[0] as Int, it[1] as String, it[2] as String) to (it[3] as Int to ((it[5] as Int?) ?: 0)) }.map { (k, list) ->
            val priv = list.map { when (it[4] as String) { "S" -> "SELECT"; "I" -> "INSERT"; "U" -> "UPDATE"; "D" -> "DELETE"; "R" -> "REFERENCES"; "X" -> "EXECUTE"; else -> "" } }.filter { it.isNotEmpty() }
            GrantRow(k.first.first, k.first.second, k.first.third, k.second.first, priv, k.second.second != 0)
        }.filter { it.privileges.isNotEmpty() }
    }

    /** Все описания объектов в виде готовых операторов COMMENT ON. */
    fun commentStatements(): List<String> = descriptions(udf = false).map { (target, text) -> Ddl.commentOn(target, text.trim()).trimEnd() }

    /**
     * Описания объектов базы: ключ это цель оператора `COMMENT ON` (`TABLE T`, `COLUMN T.C`, `PROCEDURE P`, `SEQUENCE G`, `ROLE R`…),
     * значение текст. Пустые описания пропускаются. [udf]: включать описания внешних функций (для выгрузки не нужны: она их не создаёт).
     */
    fun descriptions(udf: Boolean = true): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        fun add(target: String, text: String?) { if (!text.isNullOrBlank()) out[target] = text.trim() }
        query("select rdb@relation_name, rdb@description, case when rdb@view_blr is null then 0 else 1 end from rdb@relations where coalesce(rdb@system_flag, 0) = 0 and rdb@description is not null order by 1") {
            Triple(it.str(1)!!, it.text(2), it.getInt(3))
        }.forEach { (n, d, v) -> add((if (v == 1) "VIEW " else "TABLE ") + quoteIdentifier(n), d) }
        query("select rf.rdb@relation_name, rf.rdb@field_name, rf.rdb@description from rdb@relation_fields rf join rdb@relations r on r.rdb@relation_name = rf.rdb@relation_name " +
            "where coalesce(r.rdb@system_flag, 0) = 0 and rf.rdb@description is not null order by 1, 2") { Triple(it.str(1)!!, it.str(2)!!, it.text(3)) }
            .forEach { (r, f, d) -> add("COLUMN ${quoteIdentifier(r)}.${quoteIdentifier(f)}", d) }
        query("select rdb@procedure_name, rdb@description from rdb@procedures where coalesce(rdb@system_flag, 0) = 0 and $noPackage and rdb@description is not null order by 1") { it.str(1)!! to it.text(2) }
            .forEach { (n, d) -> add("PROCEDURE ${quoteIdentifier(n)}", d) }
        query("select rdb@function_name, rdb@description from rdb@functions where coalesce(rdb@system_flag, 0) = 0 and $noPackage and rdb@module_name is null and rdb@description is not null order by 1") { it.str(1)!! to it.text(2) }
            .forEach { (n, d) -> add("FUNCTION ${quoteIdentifier(n)}", d) }
        if (udf) {
            query("select rdb@function_name, rdb@description from rdb@functions where coalesce(rdb@system_flag, 0) = 0 and rdb@module_name is not null and rdb@description is not null order by 1") { it.str(1)!! to it.text(2) }
                .forEach { (n, d) -> add("EXTERNAL FUNCTION ${quoteIdentifier(n)}", d) }
        }
        query("select rdb@trigger_name, rdb@description from rdb@triggers where coalesce(rdb@system_flag, 0) = 0 and rdb@description is not null order by 1") { it.str(1)!! to it.text(2) }
            .forEach { (n, d) -> add("TRIGGER ${quoteIdentifier(n)}", d) }
        query("select rdb@generator_name, rdb@description from rdb@generators where coalesce(rdb@system_flag, 0) = 0 and rdb@description is not null order by 1") { it.str(1)!! to it.text(2) }
            .forEach { (n, d) -> add("SEQUENCE ${quoteIdentifier(n)}", d) }
        query("select rdb@exception_name, rdb@description from rdb@exceptions where coalesce(rdb@system_flag, 0) = 0 and rdb@description is not null order by 1") { it.str(1)!! to it.text(2) }
            .forEach { (n, d) -> add("EXCEPTION ${quoteIdentifier(n)}", d) }
        query("select rdb@field_name, rdb@description from rdb@fields where coalesce(rdb@system_flag, 0) = 0 and rdb@field_name not starting with 'RDB@' and rdb@description is not null order by 1") { it.str(1)!! to it.text(2) }
            .forEach { (n, d) -> add("DOMAIN ${quoteIdentifier(n)}", d) }
        query("select rdb@role_name, rdb@description from rdb@roles where coalesce(rdb@system_flag, 0) = 0 and rdb@description is not null order by 1") { it.str(1)!! to it.text(2) }
            .forEach { (n, d) -> add("ROLE ${quoteIdentifier(n)}", d) }
        if (hasPackages) {
            query("select rdb@package_name, rdb@description from rdb@packages where coalesce(rdb@system_flag, 0) = 0 and rdb@description is not null order by 1") { it.str(1)!! to it.text(2) }
                .forEach { (n, d) -> add("PACKAGE ${quoteIdentifier(n)}", d) }
        }
        return out
    }

    /** Право или роль из `RDB$USER_PRIVILEGES` целиком: на кого выдано ([granteeType] как в таблице), на что, привилегия `M` это членство в роли. */
    class GrantFull(val objectType: Int, val objectName: String, val grantee: String, val granteeType: Int, val privilege: String, val field: String?, val option: Int, val grantor: String?)

    /** Все выданные права и роли, кроме неявных прав владельца (выдавший и получивший совпадают). */
    fun grantsFull(): List<GrantFull> = query(
        "select rdb@object_type, rdb@relation_name, rdb@user, rdb@user_type, rdb@privilege, rdb@field_name, rdb@grant_option, rdb@grantor from rdb@user_privileges " +
            "where rdb@user <> rdb@grantor order by 2, 3, 5",
    ) { GrantFull(it.getInt(1), it.str(2)!!, it.str(3)!!, it.getInt(4), it.str(5)!!, it.str(6), it.int(7) ?: 0, it.str(8)) }

    /** Типы объектов в RDB$USER_PRIVILEGES: 0 таблица или представление, 5 процедура, 15 функция, 18 пакет. */
    private fun privilegeObjectType(kind: Kind) = when (kind) { Kind.PROCEDURES -> 5; Kind.INTERNAL_FUNCTIONS -> 15; Kind.PACKAGES -> 18; else -> 0 }

    fun privileges(obj: String, kind: Kind = Kind.TABLES): List<PrivilegeInfo> = query(
        "select rdb@user, rdb@user_type, rdb@privilege, rdb@grant_option, rdb@field_name, rdb@grantor from rdb@user_privileges " +
            "where rdb@relation_name = ? and rdb@object_type = ? order by rdb@user, rdb@privilege",
        obj, privilegeObjectType(kind),
    ) { PrivilegeInfo(it.str(1)!!, it.getInt(2), it.str(3)!!, it.int(4) == 1 || it.int(4) == 2, it.str(5), it.str(6)) }

    fun description(kind: Kind, name: String): String? = when (kind) {
        Kind.TABLES, Kind.VIEWS, Kind.SYSTEM_TABLES -> relationDescription(name)
        Kind.PROCEDURES -> query("select rdb@description from rdb@procedures where rdb@procedure_name = ? and $noPackage", name) { it.text(1) }.firstOrNull()
        Kind.TRIGGERS -> trigger(name)?.description
        Kind.GENERATORS -> generatorDescription(name)
        Kind.ROLES -> query("select rdb@description from rdb@roles where rdb@role_name = ?", name) { it.text(1) }.firstOrNull()
        Kind.FUNCTIONS -> query("select rdb@description from rdb@functions where rdb@function_name = ? and rdb@module_name is not null", name) { it.text(1) }.firstOrNull()
        Kind.EXCEPTIONS -> exception(name)?.description
        Kind.DOMAINS -> domain(name)?.description
        Kind.INTERNAL_FUNCTIONS -> query("select rdb@description from rdb@functions where rdb@function_name = ? and $noPackage", name) { it.text(1) }.firstOrNull()
        Kind.PACKAGES -> pkg(name)?.description
        Kind.INDEXES -> query("select rdb@description from rdb@indices where rdb@index_name = ?", name) { it.text(1) }.firstOrNull()
        else -> null
    }
}
