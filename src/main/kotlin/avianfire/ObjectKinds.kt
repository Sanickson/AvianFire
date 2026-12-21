package avianfire

/** Соответствие кодов зависимостей и категорий объектов. */
object ObjectKinds {
    /** Категория объекта по коду из RDB$DEPENDENCIES; для таблиц и представлений уточняется по списку объектов. */
    fun fromDependency(typeCode: Int, name: String, categories: List<CategoryData>?): Kind? = when (typeCode) {
        0, 1 -> relationKind(name, categories)
        2 -> Kind.TRIGGERS
        5 -> Kind.PROCEDURES
        7 -> Kind.EXCEPTIONS
        9 -> Kind.DOMAINS
        10 -> Kind.INDEXES
        14 -> Kind.GENERATORS
        15 -> if (categories?.firstOrNull { it.kind == Kind.FUNCTIONS }?.names?.contains(name) == true) Kind.FUNCTIONS else Kind.INTERNAL_FUNCTIONS
        18, 19 -> Kind.PACKAGES
        else -> null
    }

    fun relationKind(name: String, categories: List<CategoryData>?): Kind {
        val views = categories?.firstOrNull { it.kind == Kind.VIEWS }?.names
        val system = categories?.firstOrNull { it.kind == Kind.SYSTEM_TABLES }?.names
        return when {
            views != null && name in views -> Kind.VIEWS
            system != null && name in system -> Kind.SYSTEM_TABLES
            else -> Kind.TABLES
        }
    }

    /** Кинд, который умеет открывать редактор. */
    val editable = setOf(
        Kind.TABLES, Kind.VIEWS, Kind.SYSTEM_TABLES, Kind.PROCEDURES, Kind.INTERNAL_FUNCTIONS, Kind.TRIGGERS,
        Kind.DOMAINS, Kind.GENERATORS, Kind.EXCEPTIONS, Kind.INDEXES, Kind.PACKAGES, Kind.FUNCTIONS, Kind.USERS, Kind.ROLES,
    )

    /** Виды объектов, у которых одна вкладка-список на базу (`ObjectListTab`) вместо вкладки на каждый объект. */
    val listed = setOf(Kind.GENERATORS, Kind.EXCEPTIONS, Kind.FUNCTIONS)
}

/**
 * Системные таблицы. Основной признак: список «Системные таблицы» базы (в нём таблицы с `RDB$SYSTEM_FLAG` не 0, его ставит сам
 * сервер); запасной, когда список ещё не загружен или таблица в него не попала (системные представления вроде `SEC$USERS`):
 * префиксы `RDB$`, `MON$`, `SEC$`, `PLG$`. Одного символа `$` в имени мало: он допустим и в обычных именах.
 */
object SystemObjects {
    private val prefixes = listOf("RDB\$", "MON\$", "SEC\$", "PLG\$")

    fun isSystem(name: String, categories: List<CategoryData>? = null): Boolean {
        val upper = name.uppercase()
        return prefixes.any { upper.startsWith(it) } ||
            categories?.firstOrNull { it.kind == Kind.SYSTEM_TABLES }?.names?.any { it.uppercase() == upper } == true
    }

    /**
     * Данные системной таблицы нельзя править таблицей результата: `RDB$` и `SEC$` меняются только через DDL и `CREATE USER`, а
     * строки `MON$` нужны для отключения соединений и отмены запросов, это делает «Монитор» с подтверждением, и случайный
     * `DELETE` строки в таблице оборвал бы чужую сессию. Запрос вручную (`delete from mon$attachments …`) по-прежнему работает.
     */
    fun readOnlyData(name: String, categories: List<CategoryData>? = null): Boolean = isSystem(name, categories)
}
