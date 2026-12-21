package avianfire.debug

import avianfire.ConnectionProfile
import avianfire.Db
import avianfire.ScriptParser
import avianfire.SchemaCompare
import avianfire.SchemaSnapshot
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Сравнение схем на двух временных базах: `AVF_SCRATCH_URL` (эталон, со схемой тестов) и пустая `AVF_SCRATCH2_URL`.
 * Скрипт сравнения выполняется на второй базе, повторное сравнение должно не найти различий.
 */
class SchemaCompareScratchTest {
    private fun profile(url: String) = ConnectionProfile(
        path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1], user = "SYSDBA",
        password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251",
    )

    @Test
    fun scriptMakesSecondDatabaseEqualToFirst() {
        val urlA = System.getenv("AVF_SCRATCH_URL") ?: return println("SchemaCompareScratchTest skipped: no AVF_SCRATCH_URL")
        val urlB = System.getenv("AVF_SCRATCH2_URL") ?: return println("SchemaCompareScratchTest skipped: no AVF_SCRATCH2_URL")
        ScratchDb.connect()?.close()
        val a = Db(profile(urlA)); val b = Db(profile(urlB))
        try {
            fun snapshot(db: Db) = db.pooled(false) { m, _ -> SchemaSnapshot.load(m, db.objects()) }
            val first = SchemaCompare.script(snapshot(a), snapshot(b), "A", "B", false)
            val failures = ArrayList<String>()
            val c = b.openConnection()
            try {
                for (st in ScriptParser.parse(first)) {
                    val text = st.text.trim()
                    if (text.isEmpty()) continue
                    try { c.createStatement().use { it.execute(text) } } catch (e: Exception) { failures += text.lines().first().take(100) + " => " + e.message?.lines()?.last() }
                }
            } finally { b.release(c) }
            println("script statements: ${ScriptParser.parse(first).size}")
            println("statements failed: ${failures.size}"); failures.take(15).forEach { println("  $it") }
            val second = SchemaCompare.script(snapshot(a), snapshot(b), "A", "B", false)
            val left = second.lines().filter { it.isNotBlank() && !it.startsWith("/*") }
            println("remaining differences: ${left.size}"); left.take(25).forEach { println("  $it") }
            assertTrue(failures.isEmpty() && left.isEmpty(), "failed=${failures.size}, remaining=${left.size}")
        } finally { a.close(); b.close() }
    }

    /** Изменения поверх уже одинаковых баз: новые и изменённые объекты у эталона, лишние у второй базы (с удалением лишнего). */
    @Test
    fun changesAndExtrasAreApplied() {
        val urlA = System.getenv("AVF_SCRATCH_URL") ?: return println("SchemaCompareScratchTest skipped: no AVF_SCRATCH_URL")
        val urlB = System.getenv("AVF_SCRATCH2_URL") ?: return println("SchemaCompareScratchTest skipped: no AVF_SCRATCH2_URL")
        ScratchDb.connect()?.close()
        val a = Db(profile(urlA)); val b = Db(profile(urlB))
        fun run(db: Db, vararg sql: String) = db.pooled(false) { _, c -> sql.forEach { st -> runCatching { c.createStatement().use { it.execute(st) } } } }
        val cleanup = arrayOf("drop table LC_EXTRA", "drop table LC_T", "drop domain LC_D", "drop generator LC_G", "drop exception LC_E", "drop procedure LC_P", "drop view LC_V",
            "drop package LC_PK", "drop external function LC_UDF", "drop external function LC_UX", "drop role LC_R", "drop role LC_RX")
        try {
            run(a, *cleanup); run(b, *cleanup)
            val base = "create table LC_T (ID integer not null primary key, NAME varchar(20), X integer)"
            run(a, base); run(b, base)
            run(b, "alter table LC_T add Z integer", "create table LC_EXTRA (ID integer)")
            run(
                a, "alter table LC_T add Y varchar(10)", "alter table LC_T alter column NAME type varchar(50)", "create index LC_IX on LC_T (X)",
                "create domain LC_D as integer default 5 not null", "create generator LC_G", "create exception LC_E 'oops'",
                "create view LC_V as select ID, NAME from LC_T",
            )
            run(a, "create procedure LC_P returns (R integer) as begin R = 1; suspend; end")
            // UDF, роли, пакеты, описания и права: эталон имеет, у второй базы свои лишние
            run(
                a, "create role LC_R", "declare external function LC_UDF integer returns integer by value entry_point 'x' module_name 'm'",
                "create package LC_PK as begin function F returns integer; end", "create package body LC_PK as begin function F returns integer as begin return 1; end end",
                "comment on table LC_T is 'main table'", "comment on column LC_T.NAME is 'the name'", "comment on role LC_R is 'a role'", "comment on external function LC_UDF is 'an udf'",
                "grant select on LC_T to user LC_U", "grant update (NAME) on LC_T to role LC_R with grant option", "grant execute on procedure LC_P to role LC_R",
                "grant LC_R to user LC_U with admin option", "grant usage on generator LC_G to user LC_U",
            )
            run(
                b, "create role LC_RX", "declare external function LC_UX integer returns integer by value entry_point 'y' module_name 'm'",
                "comment on table LC_T is 'old text'", "grant insert on LC_T to user LC_U2", "grant LC_RX to user LC_U2",
            )
            fun snapshot(db: Db) = db.pooled(false) { m, _ -> SchemaSnapshot.load(m, db.objects()) }
            val sa = snapshot(a)
            assertTrue("LC_UDF" in sa.udfs && "LC_PK" in sa.packages && "LC_R" in sa.roles && "TABLE LC_T" in sa.descriptions, "setup of the reference database failed")
            assertTrue(sa.grants.any { it.grantee == "LC_U" && it.objectName == "LC_T" } && sa.grants.any { it.privilege == "M" && it.objectName == "LC_R" }, "grants were not created")
            val script = SchemaCompare.script(sa, snapshot(b), "A", "B", true)
            println(script.lines().filter { it.isNotBlank() && !it.startsWith("/*") }.take(40).joinToString("\n"))
            val failures = ArrayList<String>()
            val c = b.openConnection()
            try {
                for (st in ScriptParser.parse(script)) {
                    val text = st.text.trim()
                    if (text.isEmpty()) continue
                    try { c.createStatement().use { it.execute(text) } } catch (e: Exception) { failures += text.lines().first().take(100) + " => " + e.message?.lines()?.last() }
                }
            } finally { b.release(c) }
            failures.forEach { println("  FAILED $it") }
            val sb2 = snapshot(b)
            assertTrue("LC_UDF" in sb2.udfs && "LC_UX" !in sb2.udfs && "LC_PK" in sb2.packages && "LC_RX" !in sb2.roles, "objects were not synchronized")
            assertTrue(sb2.grants.none { it.grantee == "LC_U2" && it.objectName == "LC_T" }, "extra grant was not revoked")
            val left = SchemaCompare.script(snapshot(a), snapshot(b), "A", "B", true).lines().filter { it.isNotBlank() && !it.startsWith("/*") }
            left.forEach { println("  LEFT $it") }
            assertTrue(failures.isEmpty() && left.isEmpty(), "failed=${failures.size}, remaining=${left.size}")
        } finally {
            run(a, *cleanup); run(b, *cleanup)
            a.close(); b.close()
        }
    }

    @Test
    fun readingSchemaCanBeCancelled() {
        val urlA = System.getenv("AVF_SCRATCH_URL") ?: return println("SchemaCompareScratchTest skipped: no AVF_SCRATCH_URL")
        ScratchDb.connect()?.close()
        val a = Db(profile(urlA))
        try {
            var cancelled = false
            try {
                a.pooled(false) { m, _ -> SchemaSnapshot.load(m, a.objects(), cancelled = { true }) }
            } catch (e: java.util.concurrent.CancellationException) { cancelled = true }
            assertTrue(cancelled)
        } finally { a.close() }
    }

    /** Процедура теряет выходной параметр, которым пользуется другая: без заглушек сервер отвечает «there are 1 dependencies». */
    @Test
    fun removedOutputParameterWithDependentProcedure() {
        val urlA = System.getenv("AVF_SCRATCH_URL") ?: return println("SchemaCompareScratchTest skipped: no AVF_SCRATCH_URL")
        val urlB = System.getenv("AVF_SCRATCH2_URL") ?: return println("SchemaCompareScratchTest skipped: no AVF_SCRATCH2_URL")
        ScratchDb.connect()?.close()
        val a = Db(profile(urlA)); val b = Db(profile(urlB))
        fun run(db: Db, vararg sql: String) = db.pooled(false) { _, c -> sql.forEach { st -> runCatching { c.createStatement().use { it.execute(st) } } } }
        val cleanup = arrayOf("drop procedure LC_QQ", "drop procedure LC_PP")
        try {
            run(a, *cleanup); run(b, *cleanup)
            run(b, "create procedure LC_PP returns (R integer, S integer) as begin R = 1; S = 2; suspend; end",
                "create procedure LC_QQ returns (X integer) as begin for select S from LC_PP into :X do suspend; end")
            run(a, "create procedure LC_PP returns (R integer) as begin R = 1; suspend; end",
                "create procedure LC_QQ returns (X integer) as begin for select R from LC_PP into :X do suspend; end")
            fun snapshot(db: Db) = db.pooled(false) { m, _ -> SchemaSnapshot.load(m, db.objects()) }
            val sa = snapshot(a)
            assertTrue("LC_QQ" in sa.procedures && "LC_PP" in sa.procedures, "setup failed")
            val script = SchemaCompare.script(sa, snapshot(b), "A", "B", true)
            val failures = ArrayList<String>()
            val c = b.openConnection()
            try {
                for (st in ScriptParser.parse(script)) {
                    val text = st.text.trim()
                    if (text.isEmpty()) continue
                    try { c.createStatement().use { it.execute(text) } } catch (e: Exception) { failures += text.lines().first().take(100) + " => " + e.message?.lines()?.last() }
                }
            } finally { b.release(c) }
            failures.forEach { println("  FAILED $it") }
            val left = SchemaCompare.script(snapshot(a), snapshot(b), "A", "B", true).lines().filter { it.isNotBlank() && !it.startsWith("/*") }
            assertTrue(failures.isEmpty() && left.isEmpty(), "failed=$failures, remaining=$left")
        } finally {
            run(a, *cleanup); run(b, *cleanup)
            a.close(); b.close()
        }
    }
}
