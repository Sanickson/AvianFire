package avianfire

import java.io.File
import kotlin.test.Test

/**
 * Проверка работы с Firebird 2.5 через Jaybird 5 (только чтение). Нужны `AVF_FB25_JAR` (jar Jaybird 5) и `AVF_FB25_PATH`
 * (путь базы на сервере 2.5), порт в `AVF_FB25_PORT` (по умолчанию 3050). Без них тест пропускается. `AVF_FB25_JAR=builtin`: тот же прогон
 * встроенным драйвером на базе Firebird 3-5 (чтобы проверить, что запросы по-прежнему работают на новых версиях).
 */
class Fb25ScratchTest {
    @Test
    fun metadataOnFirebird25() {
        val jar = System.getenv("AVF_FB25_JAR") ?: return println("Fb25ScratchTest skipped")
        val path = System.getenv("AVF_FB25_PATH") ?: return
        val builtin = jar == "builtin"
        if (!builtin) {
            val dir = File(AppDirs.file("drivers").toString(), "fb25").apply { mkdirs() }
            File(jar).copyTo(File(dir, File(jar).name), overwrite = true)
        }
        val db = Db(ConnectionProfile(port = (System.getenv("AVF_FB25_PORT") ?: "3050").toInt(), path = path, password = "masterkey", charset = "WIN1251", engine = if (builtin) Engines.DEFAULT_ID else "fb25"))
        val problems = ArrayList<String>()
        fun <T> check(name: String, block: () -> T): T? = try { block() } catch (e: Throwable) { problems += "$name: ${e.message?.lineSequence()?.firstOrNull { it.isNotBlank() }}"; null }
        println("version=${db.version} server=${db.connection.metaData.databaseProductVersion}")
        val cats = check("Db.objects") { db.objects() }
        cats?.forEach { println("  ${it.kind}: ${it.names.size}") }
        fun names(sql: String) = db.connection.createStatement().use { st -> st.executeQuery(sql).use { rs -> buildList { while (rs.next()) add(rs.getString(1).trim()) } } }
        val table = names("select first 1 rdb\$relation_name from rdb\$relations where rdb\$system_flag = 0 and rdb\$view_blr is null order by 1").firstOrNull()
        val view = names("select first 1 rdb\$relation_name from rdb\$relations where rdb\$system_flag = 0 and rdb\$view_blr is not null").firstOrNull()
        val proc = names("select first 1 rdb\$procedure_name from rdb\$procedures where rdb\$system_flag = 0 order by 1").firstOrNull()
        val trig = names("select first 1 rdb\$trigger_name from rdb\$triggers where rdb\$system_flag = 0 order by 1").firstOrNull()
        val dom = names("select first 1 rdb\$field_name from rdb\$fields where rdb\$field_name not starting with 'RDB\$' order by 1").firstOrNull()
        val gen = names("select first 1 rdb\$generator_name from rdb\$generators where rdb\$system_flag = 0 order by 1").firstOrNull()
        val idx = names("select first 1 rdb\$index_name from rdb\$indices where rdb\$system_flag = 0 order by 1").firstOrNull()
        val role = names("select first 1 rdb\$role_name from rdb\$roles").firstOrNull()
        val md = db.engine.metadata(db.connection)
        println("sample table=$table view=$view proc=$proc trigger=$trig domain=$dom generator=$gen index=$idx role=$role")
        if (table != null) {
            val cols = check("columns") { md.columns(table).also { println("  columns($table)=${it.size}: ${it.take(3).map { c -> c.name + " " + c.typeText }}") } }
            check("constraints") { md.constraints(table) }
            check("indices") { md.indices(table) }
            check("triggersOf") { md.triggersOf(table) }
            check("relationDescription") { md.relationDescription(table) }
            check("relationType") { md.relationType(table) }
            check("privileges") { md.privileges(table) }
            val col = cols?.firstOrNull()?.name ?: names("select first 1 rdb\$field_name from rdb\$relation_fields where rdb\$relation_name = '$table'").first()
            if (col != null) { check("fieldUsage") { md.fieldUsage(table, col) }; check("referencingKeys") { md.referencingKeys(table, col) } }
            check("dependsOn(table)") { md.dependsOn(table) }
            check("usedBy(table)") { md.usedBy(table) }
        }
        view?.let { v -> check("viewSource") { md.viewSource(v) }; check("columns(view)") { md.columns(v) } }
        proc?.let { p -> check("procedure") { md.procedure(p) }; check("dependsOn(proc)") { md.dependsOn(p) }; check("usedBy(proc)") { md.usedBy(p) }; check("objectSource") { md.objectSource(5, p) } }
        trig?.let { check("trigger") { md.trigger(it) } }
        dom?.let { check("domain") { md.domain(it) } }
        check("allDomains") { md.allDomains() }
        check("allIndices") { md.allIndices() }
        index@ run { idx?.let { check("index") { md.index(it) } } }
        gen?.let { check("generatorValue") { md.generatorValue(it) }; check("generatorDescription") { md.generatorDescription(it) } }
        check("generators") { md.generators(null) }
        check("exceptions") { md.exceptions(null) }
        check("udfs") { md.udfs(null) }
        check("userFunctionNames") { md.userFunctionNames() }
        check("function(none)") { md.function("NO_SUCH_FUNCTION") }
        check("users") { md.users() }
        check("roles") { md.roles() }
        check("grantees") { md.grantees() }
        role?.let { r -> check("membersOf") { md.membersOf(r) } }
        check("pkg") { md.pkg("NO_SUCH_PACKAGE") }
        check("allGrants") { md.allGrants() }
        check("grantsFull") { md.grantsFull() }
        check("descriptions") { md.descriptions() }
        check("commentStatements") { md.commentStatements() }
        check("executeStatementObjects") { md.executeStatementObjects() }
        check("relationDescriptions") { md.relationDescriptions() }
        check("charsetNames") { md.charsetNames() }
        check("collationsByCharset") { md.collationsByCharset() }
        val planned = check("plan") { db.connection.prepareStatement("select * from rdb\$relations r join rdb\$relation_fields f on f.rdb\$relation_name = r.rdb\$relation_name").use { db.engine.plan(it) } }
        println("plan: ${planned?.first}")
        check("Perf.snapshot") { Perf.snapshot(db.connection, Perf.attachmentId(db.connection)) }
        check("Perf.statementSnapshot") { Perf.statementSnapshot(db.connection, Perf.attachmentId(db.connection)) }
        println("PROBLEMS (${problems.size}):")
        problems.forEach { println("  $it") }
        db.close()
    }

    private fun openDb(): Db? {
        val jar = System.getenv("AVF_FB25_JAR") ?: return null
        val path = System.getenv("AVF_FB25_PATH") ?: return null
        val builtin = jar == "builtin"
        if (!builtin) {
            val dir = File(AppDirs.file("drivers").toString(), "fb25").apply { mkdirs() }
            File(jar).copyTo(File(dir, File(jar).name), overwrite = true)
        }
        return Db(ConnectionProfile(port = (System.getenv("AVF_FB25_PORT") ?: "3050").toInt(), path = path, password = "masterkey", charset = "WIN1251", engine = if (builtin) Engines.DEFAULT_ID else "fb25"))
    }

    /** Разбор всех процедур и триггеров базы разборщиком отладчика (только чтение) и запуск простой процедуры под отладкой с откатом. */
    @Test
    fun debuggerOnFirebird25() {
        val db = openDb() ?: return println("Fb25ScratchTest skipped")
        val md = db.engine.metadata(db.connection)
        val names = db.connection.createStatement().use { st -> st.executeQuery("select rdb\$procedure_name from rdb\$procedures where rdb\$system_flag = 0 order by 1").use { rs -> buildList { while (rs.next()) add(rs.getString(1).trim()) } } }
        var parsed = 0
        val failures = ArrayList<String>()
        for (n in names) {
            val r = md.procedure(n) ?: continue
            try { avianfire.debug.PsqlParser.parse(r.source.orEmpty()); parsed++ } catch (e: Throwable) { failures += "$n: ${e.message?.lineSequence()?.first()?.take(120)}" }
        }
        println("procedures parsed: $parsed of ${names.size}; failures ${failures.size}")
        failures.take(15).forEach { println("  $it") }

        // простая процедура: считает, ничего не пишет
        val name = "BARCODE_CHECKSUM"
        val def = avianfire.debug.ProcDef.from(md.procedure(name)!!)
        println("$name inputs=${def.inputs.map { it.name + ":" + it.type }} outputs=${def.outputs.map { it.name + ":" + it.type }}")
        val types = avianfire.debug.TypeResolver(md)
        val cache = HashMap<String, avianfire.debug.ProcDef?>()
        val loader = { n: String -> cache.getOrPut(n) { md.procedure(n)?.let { avianfire.debug.ProcDef.from(it) } } }
        val done = java.util.concurrent.LinkedBlockingQueue<Any>()
        val listener = object : avianfire.debug.DebugListener {
            override fun paused(info: avianfire.debug.PauseInfo) { done.put(info) }
            override fun row(columns: List<String>, values: List<Any?>) {}
            override fun finished(result: avianfire.debug.DebugResult) { done.put(result) }
            override fun log(message: String) { println("  log: $message") }
        }
        val args = def.inputs.map { if ((it.type?.uppercase() ?: "").contains("CHAR")) "4600051000057" else 1 }
        val session = avianfire.debug.DebugSession(db.openConnection(), def, loader, types::resolve, args, listener, java.util.concurrent.ConcurrentHashMap.newKeySet())
        session.start()
        var event = done.poll(30, java.util.concurrent.TimeUnit.SECONDS)
        var steps = 0
        while (event is avianfire.debug.PauseInfo && steps < 200) { steps++; session.resume(avianfire.debug.StepMode.INTO); event = done.poll(30, java.util.concurrent.TimeUnit.SECONDS) }
        val result = event as? avianfire.debug.DebugResult
        println("debug steps=$steps error=${result?.error} outputs=${result?.outputs?.values}")
        db.close()
    }

    /** Счётчики по таблицам для 2.5 (`isc_database_info`): запрос к таблице должен появиться в снимке разницей чтений. */
    @Test
    fun tableStatsOnFirebird25() {
        val db = openDb() ?: return println("Fb25ScratchTest skipped")
        val table = System.getenv("AVF_FB25_TABLE") ?: "ACCOUNT"
        val measured = db.openConnection()
        val monitor = db.openConnection()
        val id = Perf.attachmentId(measured)
        val before = Perf.snapshot(monitor, id)
        measured.createStatement().use { st -> st.executeQuery("select count(*) from $table").use { it.next() } }
        measured.createStatement().use { st -> st.executeQuery("select first 5 * from $table where 1 = 1").use { while (it.next()) {} } }
        val after = Perf.snapshot(monitor, id)
        val result = Perf.result(before, after, 0.0, 0.0, 0.0, 0)
        println("tables: " + result.tables.joinToString { "${it.name}: seq=${it.seqReads} idx=${it.idxReads}" })
        println("io: reads=${result.reads} fetches=${result.fetches}")
        check(result.tables.any { it.name == table && it.seqReads > 0 }) { "в снимке нет чтений таблицы $table" }
        db.close()
    }

    /**
     * Скрипты правки поля на Firebird 2.5 на временной таблице (создаётся и удаляется самим тестом). ВНИМАНИЕ: пишет в базу
     * `AVF_FB25_PATH`, поэтому запускается только с `AVF_FB25_WRITE=1`.
     */
    @Test
    fun fieldScriptsOnFirebird25() {
        val db = openDb() ?: return println("Fb25ScratchTest skipped")
        if (System.getenv("AVF_FB25_WRITE") != "1") return println("fieldScriptsOnFirebird25 skipped: AVF_FB25_WRITE=1 not set")
        val table = "AVIANFIRE_TMP_NN"
        val version = db.version
        check(version < FbVersion.V3_0) { "тест для 2.5, сервер $version" }
        fun run(c: java.sql.Connection, script: String) {
            for (st in ScriptParser.parse(script).map { it.text }) {
                println("  SQL> ${st.lineSequence().first().take(150)}")
                c.createStatement().use { it.execute(st) }
            }
        }
        fun columns() = db.engine.metadata(db.openConnection().also { }).columns(table).associateBy { it.name }
        val c = db.openConnection()
        try {
            // таблицы быть не должно: тест не должен трогать чужое
            val exists = c.createStatement().use { st -> st.executeQuery("select count(*) from rdb\$relations where rdb\$relation_name = '$table'").use { it.next(); it.getInt(1) } }
            check(exists == 0) { "таблица $table уже есть, её не трогаю" }
            run(c, "CREATE TABLE $table (ID INTEGER NOT NULL, A INTEGER, B VARCHAR(10), CONSTRAINT PK_$table PRIMARY KEY (ID));\n")
            c.createStatement().use { it.executeUpdate("insert into $table (id, a, b) values (1, null, 'x')"); it.executeUpdate("insert into $table (id, a, b) values (2, 5, 'y')") }

            val a = columns().getValue("A")
            check(!a.ddlNotNull)
            check(FieldScript.countNulls(c, table, "A") == 1L) { "должна быть одна пустая строка" }
            c.createStatement().use { it.executeUpdate("update $table set a = 1 where id = 1") }
            check(FieldScript.countNulls(c, table, "A") == 0L)

            // включить NOT NULL
            val spec = FieldSpec("A", null, a.declaredType, true, false, "", "", "", "", "", "", "")
            val on = FieldScript.alter(table, a, spec, version)
            println(on)
            run(c, on)
            val fresh = db.openConnection()
            check(columns().getValue("A").ddlNotNull) { "NOT NULL не включился" }
            val failed = try { fresh.createStatement().use { it.executeUpdate("insert into $table (id, a, b) values (3, null, 'z')") }; false } catch (e: java.sql.SQLException) { println("  ожидаемая ошибка: ${e.message?.lineSequence()?.first()}"); true }
            check(failed) { "NULL в поле с NOT NULL принят: признак не действует на новом соединении" }
            db.release(fresh)

            // выключить NOT NULL
            val off = FieldScript.alter(table, columns().getValue("A"), FieldSpec("A", null, a.declaredType, false, false, "", "", "", "", "", "", ""), version)
            println(off)
            run(c, off)
            val fresh2 = db.openConnection()
            check(!columns().getValue("A").ddlNotNull) { "NOT NULL не выключился" }
            fresh2.createStatement().use { it.executeUpdate("insert into $table (id, a, b) values (4, null, 'w')") }
            db.release(fresh2)

            // остальные скрипты правки поля: тип, значение по умолчанию, переименование, описание, новое поле
            val b = columns().getValue("B")
            val alterB = FieldScript.alter(table, b, FieldSpec("B2", null, "VARCHAR(20)", false, false, "'q'", "", "", "", "Описание B", "", ""), version)
            println(alterB)
            run(c, alterB)
            val addC = FieldScript.add(table, FieldSpec("C", null, "NUMERIC(9, 2)", true, false, "0", "", "", "", "Поле C", "", ""))
            println(addC)
            run(c, addC)
            val cols = columns()
            println("columns: " + cols.values.joinToString { it.name + " " + it.typeText + (if (it.ddlNotNull) " NN" else "") + (it.defaultSource?.let { d -> " $d" } ?: "") })
            check(cols["B2"]?.typeText == "VARCHAR(20)" && cols["B2"]?.description == "Описание B")
            check(cols["C"]?.ddlNotNull == true && cols["C"]?.description == "Поле C")
            val script = Ddl.tableScript(db.engine.metadata(db.openConnection()), table)
            println(script)
            check(script.contains("CREATE TABLE") && script.contains("B2"))
        } finally {
            runCatching { c.createStatement().use { it.execute("DROP TABLE $table") } }.onFailure { println("DROP TABLE: ${it.message}") }
            val left = c.createStatement().use { st -> st.executeQuery("select count(*) from rdb\$relations where rdb\$relation_name = '$table'").use { it.next(); it.getInt(1) } }
            println("temp table left: $left")
            db.close()
        }
    }

    /** Включение и выключение триггера на 2.5 (`ALTER TRIGGER` и правка `RDB$TRIGGERS`) на временной таблице; как это видят уже открытые соединения. */
    @Test
    fun triggerToggleOnFirebird25() {
        val db = openDb() ?: return println("Fb25ScratchTest skipped")
        if (System.getenv("AVF_FB25_WRITE") != "1") return println("triggerToggleOnFirebird25 skipped: AVF_FB25_WRITE=1 not set")
        val table = "AVIANFIRE_TMP_TRG"
        val trigger = "AVIANFIRE_TMP_TRG_BI"
        val c1 = db.openConnection()
        val other = db.openConnection()
        fun exec(c: java.sql.Connection, sql: String): String = try { c.createStatement().use { it.execute(sql) }; "ok" } catch (e: java.sql.SQLException) { "ОШИБКА: " + e.message?.lineSequence()?.first { l -> l.isNotBlank() } }
        var id = 0
        fun insertVia(c: java.sql.Connection, label: String) {
            id++
            val r = exec(c, "insert into $table (id) values ($id)")
            val b = c.createStatement().use { st -> st.executeQuery("select b from $table where id = $id").use { rs -> if (rs.next()) rs.getString(1) else "?" } }
            println("  вставка через $label: $r, B=$b (trg значит триггер сработал)")
        }
        try {
            val exists = c1.createStatement().use { st -> st.executeQuery("select count(*) from rdb\$relations where rdb\$relation_name = '$table'").use { it.next(); it.getInt(1) } }
            check(exists == 0) { "таблица $table уже есть, её не трогаю" }
            println(exec(c1, "CREATE TABLE $table (ID INTEGER NOT NULL, B VARCHAR(10))"))
            println(exec(c1, "CREATE TRIGGER $trigger FOR $table ACTIVE BEFORE INSERT POSITION 0 AS BEGIN NEW.B = 'trg'; END"))
            insertVia(other, "второе соединение (триггер загружается в его кэш)")
            // соединение с открытой транзакцией, которая уже работала с таблицей
            val held = db.openConnection().also { it.autoCommit = false }
            println("  открытая транзакция: " + exec(held, "insert into $table (id) values (100)"))
            println("ALTER TRIGGER INACTIVE (при открытой чужой транзакции): " + exec(c1, "ALTER TRIGGER $trigger INACTIVE"))
            println("  открытая транзакция после выключения: " + exec(held, "insert into $table (id) values (101)") + ", B=" + held.createStatement().use { st -> st.executeQuery("select b from $table where id = 101").use { rs -> if (rs.next()) rs.getString(1) else "?" } })
            held.rollback()
            insertVia(other, "второе соединение, уже работавшее с таблицей")
            insertVia(db.openConnection(), "новое соединение")
            println("ALTER TRIGGER ACTIVE: " + exec(c1, "ALTER TRIGGER $trigger ACTIVE"))
            insertVia(other, "второе соединение, уже работавшее с таблицей")
            insertVia(db.openConnection(), "новое соединение")
            println("UPDATE RDB\$TRIGGERS INACTIVE: " + exec(c1, "UPDATE RDB\$TRIGGERS SET RDB\$TRIGGER_INACTIVE = 1 WHERE RDB\$TRIGGER_NAME = '$trigger'"))
            insertVia(other, "второе соединение, уже работавшее с таблицей")
            insertVia(db.openConnection(), "новое соединение")
            println("UPDATE RDB\$TRIGGERS ACTIVE: " + exec(c1, "UPDATE RDB\$TRIGGERS SET RDB\$TRIGGER_INACTIVE = 0 WHERE RDB\$TRIGGER_NAME = '$trigger'"))
            insertVia(db.openConnection(), "новое соединение")
            println("состояние в метаданных: " + db.engine.metadata(db.openConnection()).trigger(trigger)?.inactive)
        } finally {
            println("DROP TABLE: " + exec(c1, "DROP TABLE $table"))
            val left = c1.createStatement().use { st -> st.executeQuery("select count(*) from rdb\$relations where rdb\$relation_name = '$table'").use { it.next(); it.getInt(1) } }
            println("temp table left: $left")
            db.close()
        }
    }
}
