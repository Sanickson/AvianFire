package avianfire.debug

import avianfire.CompareOptions
import avianfire.ConnectionProfile
import avianfire.Db
import avianfire.DiffAction
import avianfire.SchemaCompare
import avianfire.SchemaSnapshot
import avianfire.ScriptParser
import java.io.File
import kotlin.test.Test

/**
 * Большая проверка сравнения: эталон `AVF_CORPUS_URL` (боевая база, только чтение, большая база с тысячами объектов) против пустой временной базы
 * `AVF_COPY_URL` (кодировка по умолчанию как у эталона). Скрипт выполняется на пустой базе, затем сравнение повторяется.
 * Отчёт: `build/compare-corpus/report.txt`.
 */
class SchemaCompareCorpusTest {
    private fun profile(url: String) = ConnectionProfile(
        path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1], user = "SYSDBA",
        password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251",
    )

    @Test
    fun emptyDatabaseBecomesCopyOfReference() {
        val source = System.getenv("AVF_CORPUS_URL") ?: return println("SchemaCompareCorpusTest skipped: no AVF_CORPUS_URL")
        val copy = System.getenv("AVF_COPY_URL") ?: return println("SchemaCompareCorpusTest skipped: no AVF_COPY_URL")
        val out = File("build/compare-corpus").apply { mkdirs() }
        val report = StringBuilder()
        fun log(s: String) { println(s); report.appendLine(s) }
        val a = Db(profile(source)); val b = Db(profile(copy))
        try {
            fun snapshot(db: Db, label: String): SchemaSnapshot {
                val started = System.currentTimeMillis()
                var last = ""
                val s = db.pooled(false) { m, _ -> SchemaSnapshot.load(m, db.objects(), { if (it.substringBefore(':') != last) { last = it.substringBefore(':'); println("  $label $it") } }) }
                log("snapshot $label: ${(System.currentTimeMillis() - started) / 1000} s, tables ${s.tables.size}, views ${s.views.size}, procedures ${s.procedures.size}, functions ${s.functions.size}, triggers ${s.triggers.size}, grants ${s.grants.size}")
                return s
            }
            val ref = snapshot(a, "reference")
            val empty = snapshot(b, "target")
            val options = CompareOptions(grantor = "SYSDBA")
            val items = SchemaCompare.diff(ref, empty, options)
            log("items: " + items.groupBy { it.group }.mapValues { it.value.size })
            val script = SchemaCompare.assemble(items.filter { !it.destructive }, "reference", "copy", commentDestructive = false)
            File(out, "script.sql").writeText(script)
            val statements = ScriptParser.parse(script)
            log("script: ${script.length} chars, ${statements.size} statements")
            val failures = ArrayList<String>()
            val c = b.openConnection()
            try {
                for (st in statements) {
                    val text = st.text.trim()
                    if (text.isEmpty()) continue
                    try { c.createStatement().use { it.execute(text) } } catch (e: Exception) {
                        failures += text.lines().first().take(120) + "\n      => " + (e.message?.lines()?.lastOrNull { it.isNotBlank() } ?: e.toString())
                    }
                }
            } finally { b.release(c) }
            log("failed statements: ${failures.size}")
            failures.forEach { report.appendLine("  $it") }
            failures.take(40).forEach { println("  $it") }
            val after = snapshot(b, "target after")
            val second = SchemaCompare.diff(ref, after, options)
            log("remaining items: " + second.groupBy { it.group }.mapValues { it.value.size })
            second.groupBy { it.kind to it.group }.forEach { (k, v) -> log("  ${k.first} ${k.second}: ${v.size} e.g. ${v.take(5).joinToString { it.name }}") }
            File(out, "remaining.sql").writeText(SchemaCompare.assemble(second, "reference", "copy", commentDestructive = false))
        } finally {
            File(out, "report.txt").writeText(report.toString())
            a.close(); b.close()
        }
    }
}
