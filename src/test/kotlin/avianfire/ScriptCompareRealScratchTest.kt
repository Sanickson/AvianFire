package avianfire

import java.nio.charset.Charset
import java.sql.DriverManager
import kotlin.test.Test

/** Сравнение настоящего скрипта с настоящей базой (только чтение): `AVF_CMP_SCRIPT` и `AVF_CMP_URL`; различия в `build/compare-real.txt`. */
class ScriptCompareRealScratchTest {
    @Test fun real() {
        val path = System.getenv("AVF_CMP_SCRIPT") ?: return
        val url = System.getenv("AVF_CMP_URL") ?: return
        I18n.init("ru")
        val bytes = java.io.File(path).readBytes()
        val text = runCatching { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString() }.getOrElse { String(bytes, Charset.forName("windows-1251")) }
        val objects = ScriptObjects.extract(ScriptParser.parse(text))
        val items = DriverManager.getConnection(url, "SYSDBA", "masterkey").use { c ->
            val m = Metadata(c)
            val db = HashMap<Pair<Kind, String>, String?>()
            objects.map { it.key }.groupBy({ it.first }, { it.second }).forEach { (kind, names) ->
                names.chunked(COMPARE_BATCH).forEach { part -> ScriptObjects.fromDbBatch(m, kind, part).forEach { (n, t) -> db[kind to n] = t } }
            }
            objects.map { CompareItem(it, db[it.key]) }
        }
        val out = StringBuilder()
        out.appendLine("объектов ${items.size}: " + items.groupingBy { it.state }.eachCount())
        for (i in items.filter { it.state == CompareState.CHANGED }) {
            out.appendLine("\n===== ${i.obj.kind} ${i.obj.name}")
            val a = TextDiff.lines(i.db!!); val b = TextDiff.lines(i.obj.text)
            val n = maxOf(a.size, b.size)
            var shown = 0
            for (k in 0 until n) {
                val x = a.getOrNull(k); val y = b.getOrNull(k)
                if (x?.trimEnd() != y?.trimEnd() && shown++ < 6) out.appendLine("  [$k] БАЗА:  ${x?.replace("\t", "\\t")}\n  [$k] СКРИПТ: ${y?.replace("\t", "\\t")}")
            }
        }
        items.firstOrNull { it.obj.name == "RFUNC_ABS" }?.let {
            out.appendLine("\n##### RFUNC_ABS db:\n" + it.db!!.replace("\r", "<CR>").replace("\t", "<TAB>") + "\n##### script:\n" + it.obj.text.replace("\r", "<CR>").replace("\t", "<TAB>"))
        }
        java.io.File("build/compare-real.txt").writeText(out.toString())
    }
}
