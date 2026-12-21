package avianfire

import avianfire.debug.PsqlParser
import java.io.File
import kotlin.test.Test

/**
 * Прогон правил по выгрузке исходников объектов, которые используют rfunc (`AVF_RFUNC_SRC`: папка с файлами `P_ИМЯ.sql` для процедур
 * и `T_ИМЯ.sql` для триггеров, только чтение базы при выгрузке). Печатает охват и проверяет, что результат по-прежнему разбирает
 * `PsqlParser` там, где разбирался исходный текст. Отчёт в `build/rfunc-corpus.txt`.
 */
class RfuncCorpusTest {
    private fun parses(src: String, trigger: Boolean): Boolean = runCatching {
        PsqlParser.parse(if (trigger) src.replaceFirst(Regex("^\\s*AS\\b", RegexOption.IGNORE_CASE), "") else src)
    }.isSuccess

    @Test
    fun rewriteWholeCorpus() {
        val dir = System.getenv("AVF_RFUNC_SRC")?.let { File(it) } ?: return println("RfuncCorpusTest skipped")
        val rewriter = UdfRewriter(RfuncRules.rules, FbVersion.V5_0)
        val names = RfuncRules.rules.keys
        var objects = 0; var changedObjects = 0; var calls = 0; var regress = 0
        val problems = java.util.TreeMap<String, Int>()
        val perFunction = java.util.TreeMap<String, Int>()
        val notes = java.util.TreeMap<String, Int>()
        val unresolvedObjects = HashSet<String>()
        val report = StringBuilder()
        for (f in dir.listFiles()!!.sortedBy { it.name }) {
            val src = f.readText()
            val trigger = f.name.startsWith("T_")
            objects++
            val r = rewriter.rewrite(src, names)
            if (r.changed) changedObjects++
            calls += r.replacedCount
            r.replaced.forEach { (k, v) -> perFunction.merge(k, v, Int::plus) }
            r.notes.forEach { (k, v) -> notes.merge(k, v, Int::plus) }
            r.problems.forEach { p -> problems.merge("${p.function} ${p.reason}", 1, Int::plus); unresolvedObjects += f.name; report.appendLine("${f.name}:${p.line} ${p.function} ${p.reason} ${p.detail.orEmpty()} :: ${p.snippet}") }
            if (r.changed && parses(src, trigger) && !parses(r.text, trigger)) {
                regress++
                report.appendLine("REGRESSION ${f.name}")
                File("build/rfunc-corpus").apply { mkdirs() }.resolve(f.name).writeText(r.text)
            }
        }
        // что осталось в тексте после перевода (комментарии и строки не считаются)
        val left = java.util.TreeMap<String, Int>()
        for (f in dir.listFiles()!!) {
            val r = rewriter.rewrite(f.readText(), names).text
            if (rewriter.rewrite(r, names).text != r) left.merge(f.name, 1, Int::plus)
        }
        File("build/rfunc-corpus.txt").apply { parentFile.mkdirs() }.writeText(report.toString())
        println("RfuncCorpusTest: объектов $objects, с заменами $changedObjects, вызовов заменено $calls, регрессий разбора $regress, объектов с нерешёнными вызовами ${unresolvedObjects.size}")
        println("  по функциям: $perFunction")
        println("  проблемы: $problems")
        println("  пояснения: $notes")
        println("  повторный проход меняет текст у: ${left.keys}")
        File("build/rfunc-corpus").apply { mkdirs() }
        for (n in listOf("P_BARCODE_CHECKSUM", "P_SUMINWORDS", "P_MFGETDATE")) File(dir, "$n.sql").takeIf { it.exists() }?.let { f -> File("build/rfunc-corpus/$n.after.sql").writeText(rewriter.rewrite(f.readText(), names).text) }
    }
}
