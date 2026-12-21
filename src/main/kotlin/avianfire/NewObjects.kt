package avianfire

/** Заготовки скриптов для новых объектов и разбор имени созданного объекта. */
object Templates {
    private val creates = mapOf(
        Kind.TABLES to Regex("create\\s+(?:global\\s+temporary\\s+)?table\\s+(\"[^\"]+\"|[\\w$]+)", RegexOption.IGNORE_CASE),
        Kind.VIEWS to Regex("create\\s+(?:or\\s+alter\\s+)?view\\s+(\"[^\"]+\"|[\\w$]+)", RegexOption.IGNORE_CASE),
        Kind.PROCEDURES to Regex("create\\s+(?:or\\s+alter\\s+)?procedure\\s+(\"[^\"]+\"|[\\w$]+)", RegexOption.IGNORE_CASE),
        Kind.INTERNAL_FUNCTIONS to Regex("create\\s+(?:or\\s+alter\\s+)?function\\s+(\"[^\"]+\"|[\\w$]+)", RegexOption.IGNORE_CASE),
        Kind.TRIGGERS to Regex("create\\s+(?:or\\s+alter\\s+)?trigger\\s+(\"[^\"]+\"|[\\w$]+)", RegexOption.IGNORE_CASE),
        Kind.DOMAINS to Regex("create\\s+domain\\s+(\"[^\"]+\"|[\\w$]+)", RegexOption.IGNORE_CASE),
        Kind.GENERATORS to Regex("create\\s+(?:generator|sequence)\\s+(\"[^\"]+\"|[\\w$]+)", RegexOption.IGNORE_CASE),
        Kind.FUNCTIONS to Regex("declare\\s+external\\s+function\\s+(\"[^\"]+\"|[\\w$]+)", RegexOption.IGNORE_CASE),
        Kind.EXCEPTIONS to Regex("create\\s+(?:or\\s+alter\\s+)?exception\\s+(\"[^\"]+\"|[\\w$]+)", RegexOption.IGNORE_CASE),
        Kind.INDEXES to Regex("create\\s+(?:unique\\s+)?(?:asc(?:ending)?\\s+|desc(?:ending)?\\s+)?index\\s+(\"[^\"]+\"|[\\w$]+)", RegexOption.IGNORE_CASE),
        Kind.PACKAGES to Regex("create\\s+(?:or\\s+alter\\s+)?package\\s+(\"[^\"]+\"|[\\w$]+)", RegexOption.IGNORE_CASE),
    )

    fun newObject(kind: Kind, table: String?): String? = when (kind) {
        Kind.TABLES -> "CREATE TABLE NEW_TABLE (\n    ID INTEGER NOT NULL,\n    NAME VARCHAR(100),\n    CONSTRAINT PK_NEW_TABLE PRIMARY KEY (ID)\n);\n"
        Kind.VIEWS -> "CREATE OR ALTER VIEW NEW_VIEW (ID, NAME) AS\nselect ID, NAME from TABLE_NAME;\n"
        Kind.DOMAINS -> "CREATE DOMAIN NEW_DOMAIN AS VARCHAR(100);\n"
        Kind.GENERATORS -> "CREATE GENERATOR GEN_NEW_ID;\n"
        Kind.EXCEPTIONS -> "CREATE EXCEPTION EXC_NEW 'Error text';\n"
        Kind.INDEXES -> "CREATE ASCENDING INDEX IDX_NEW ON TABLE_NAME (COLUMN_NAME);\n"
        Kind.PACKAGES -> Ddl.wrapTerm(
            "CREATE OR ALTER PACKAGE NEW_PACKAGE\nAS\nbegin\n  procedure Example returns (Result integer);\nend",
        ) + Ddl.wrapTerm(
            "RECREATE PACKAGE BODY NEW_PACKAGE\nAS\nbegin\n  procedure Example returns (Result integer)\n  as\n  begin\n    Result = 1;\n    suspend;\n  end\nend",
        )
        Kind.PROCEDURES -> Ddl.wrapTerm("CREATE OR ALTER PROCEDURE NEW_PROCEDURE\nAS\nbegin\nend")
        Kind.INTERNAL_FUNCTIONS -> Ddl.wrapTerm("CREATE OR ALTER FUNCTION NEW_FUNCTION ()\nRETURNS INTEGER\nAS\nbegin\n  return 0;\nend")
        Kind.TRIGGERS -> Ddl.wrapTerm(
            "CREATE OR ALTER TRIGGER NEW_TRIGGER FOR ${table?.let { quoteIdentifier(it) } ?: "TABLE_NAME"}\nACTIVE BEFORE INSERT POSITION 0\nAS\nbegin\nend",
        )
        else -> null
    }

    /** Текст новой процедуры, функции или триггера для редактора (без SET TERM: оператор выполняется целиком). */
    fun routineTemplate(kind: Kind, table: String?): String = when (kind) {
        Kind.PROCEDURES -> "CREATE OR ALTER PROCEDURE NEW_PROCEDURE\nAS\nbegin\nend"
        Kind.INTERNAL_FUNCTIONS -> "CREATE OR ALTER FUNCTION NEW_FUNCTION ()\nRETURNS INTEGER\nAS\nbegin\n  return 0;\nend"
        else -> "CREATE OR ALTER TRIGGER NEW_TRIGGER FOR ${table?.let { quoteIdentifier(it) } ?: "TABLE_NAME"}\nACTIVE BEFORE INSERT POSITION 0\nAS\nbegin\nend"
    }

    /** Имя созданного объекта по первому подходящему оператору; имя в кавычках возвращается без кавычек. */
    fun createdName(kind: Kind, statements: List<String>): String? {
        val regex = creates[kind] ?: return null
        for (st in statements) {
            val m = regex.find(st) ?: continue
            val raw = m.groupValues[1]
            return if (raw.startsWith("\"")) raw.trim('"') else raw.uppercase()
        }
        return null
    }
}
