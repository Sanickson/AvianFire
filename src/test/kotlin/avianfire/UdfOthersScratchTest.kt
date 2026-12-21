package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Скрипт отказа от UDF меняет на месте ограничения CHECK, вычисляемые поля, представления и индексы по выражению (живая база Firebird 3+):
 * нужна пустая временная база, её путь на сервере в `AVF_OTHERS_PATH`, порт `AVF_OTHERS_PORT` (по умолчанию 3050). Скрипт выполняется целиком.
 */
class UdfOthersScratchTest {
    @Test
    fun alterOtherObjectsInPlaceAndDropTheUdf() {
        val path = System.getenv("AVF_OTHERS_PATH") ?: return println("UdfOthersScratchTest skipped")
        val db = Db(ConnectionProfile(port = (System.getenv("AVF_OTHERS_PORT") ?: "3050").toInt(), path = path, password = "masterkey", charset = "WIN1251"))
        try {
            val c = db.connection
            fun run(sql: String) = c.createStatement().use { it.execute(sql) }
            // на сервере нет библиотеки rfunc, поэтому вместо внешней функции STRLEN обычная хранимая с тем же именем: зависимости в RDB$DEPENDENCIES те же
            run("CREATE FUNCTION STRLEN (A VARCHAR(255)) RETURNS INTEGER AS BEGIN RETURN CHAR_LENGTH(A); END")
            RfuncHelpers.names.forEach { run(RfuncHelpers.source(it)) }
            run("CREATE TABLE T (BARCODE VARCHAR(30), CL COMPUTED BY (STRLEN(BARCODE)), CONSTRAINT CK CHECK (STRLEN(BARCODE) > 0))")
            run("CREATE INDEX IX ON T COMPUTED BY (STRLEN(BARCODE))")
            run("CREATE VIEW V (BARCODE, L) AS SELECT BARCODE, STRLEN(BARCODE) FROM T")
            run("CREATE VIEW V2 (BARCODE, L2) AS SELECT BARCODE, L * 2 FROM V")
            run("CREATE PROCEDURE P RETURNS (B VARCHAR(30)) AS BEGIN FOR SELECT BARCODE FROM T WHERE STRLEN(BARCODE) = 1 PLAN (T INDEX (IX)) INTO :B DO SUSPEND; END")
            val md = db.engine.metadata(db.connection)
            val version = UdfRetirement.planningVersion(db.version)
            val udf = UdfInfo("STRLEN", "rfunc", "fn_strlen", listOf("CSTRING(255)"), "INTEGER", 0, false, null)
            val row = UdfAnalyzer.assemble(listOf(udf), md.routineSources().filter { !it.name.startsWith("RFUNC_") }, md.udfDependents(listOf("STRLEN")), version).rows.single()
            println("others: " + row.others.joinToString { it.typeName + " " + it.name + (row.others.firstOrNull()?.field?.let { f -> "" } ?: "") })
            assertTrue(row.others.any { it.typeCode == 4 }, "CHECK")
            assertTrue(row.others.any { it.typeCode == 3 }, "вычисляемое поле")
            assertTrue(row.others.any { it.typeCode == 1 }, "представление")
            assertTrue(row.others.any { it.typeCode == 6 }, "индекс")
            val plan = UdfRetirement.planMany(md, listOf(row), version)
            java.io.File("build/udf-retire").apply { mkdirs() }.resolve("others.sql").writeText(plan.script)
            assertEquals(listOf("STRLEN"), plan.dropped, plan.script)
            assertEquals(4, plan.alters.size, plan.script)
            assertTrue(plan.script.contains("DROP EXTERNAL FUNCTION STRLEN;"))
           // процедура P вызывает функцию и называет индекс в PLAN: отключается и возвращается
            for (st in ScriptParser.parse(plan.script)) {
                val text = st.text.trim()
                if (text.isEmpty() || text.lowercase().startsWith("commit")) continue
                // вместо внешней функции удаляется её заменитель
                run(if (text.startsWith("DROP EXTERNAL FUNCTION")) text.replace("DROP EXTERNAL FUNCTION", "DROP FUNCTION") else text)
            }
            val left = c.createStatement().use { st -> st.executeQuery("select count(*) from rdb\$functions where rdb\$function_name = 'STRLEN'").use { rs -> rs.next(); rs.getInt(1) } }
            assertEquals(0, left)
            val viewSrc = md.viewSource("V")!!
            assertTrue(viewSrc.contains("RFUNC_STRLEN", ignoreCase = true), viewSrc)
            val p = md.procedure("P")!!
            assertTrue(p.source.contains("PLAN", ignoreCase = true) && !p.source.contains("AVIANFIRE-DISABLED"), p.source)
            assertTrue(p.source.contains("RFUNC_STRLEN", ignoreCase = true), p.source)
        } finally {
            db.close()
        }
    }
}
