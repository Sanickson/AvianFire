package avianfire

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Анализ мастера отказа от UDF на живой базе 2.5 с rfunc (только чтение; переменные те же, что у `UdfRetirementScratchTest`) в сравнении с
 * зависимостями сервера и с планами отдельных функций. Сводка в `build/udf-retire/analysis.txt`.
 */
class UdfAnalyzerScratchTest {
    @Test
    fun analysisMatchesDependenciesAndSinglePlans() {
        val jar = System.getenv("AVF_FB25_JAR") ?: return println("UdfAnalyzerScratchTest skipped")
        val path = System.getenv("AVF_FB25_PATH") ?: return
        val dir = File(AppDirs.file("drivers").toString(), "fb25").apply { mkdirs() }
        File(jar).copyTo(File(dir, File(jar).name), overwrite = true)
        val db = Db(ConnectionProfile(port = (System.getenv("AVF_FB25_PORT") ?: "3050").toInt(), path = path, password = "masterkey", charset = "WIN1251", engine = "fb25"))
        val md = db.engine.metadata(db.connection)
        val a = UdfAnalyzer.analyze(md, db.version)
        val out = StringBuilder("UDF: ${a.rows.size}, объектов просмотрено: ${a.objectsScanned}, ${a.millis} мс\n")
        var scanOnly = 0
        var depsOnly = 0
        for (row in a.rows) {
            val deps = md.usedBy(row.name).filter { it.typeCode in setOf(2, 5, 15) }.map { it.typeCode to it.name }.toSet()
            val scanned = row.usages.map { it.typeCode to it.name }.toSet()
            val onlyText = scanned - deps
            val onlyDeps = deps - scanned
            scanOnly += onlyText.size
            depsOnly += onlyDeps.size
            out.append("${row.name.padEnd(16)} ${row.status.name.padEnd(18)} objects=${row.objectCount} calls=${row.calls} strings=${row.callsInStrings} others=${row.others.size}")
            if (onlyText.isNotEmpty()) out.append(" textOnly=${onlyText.map { it.second }}")
            if (onlyDeps.isNotEmpty()) out.append(" depsOnly=${onlyDeps.map { it.second }}")
            out.append('\n')
            // откуда расхождение: строки текста с именем функции
            for ((code, name) in onlyDeps + onlyText) {
                md.objectSource(code, name)?.lines()?.filter { it.contains(row.name, ignoreCase = true) }?.take(6)?.forEach { out.append("      $name: ${it.trim().take(160)}\n") }
            }
            val plan = UdfRetirement.plan(md, row.name, db.version)
            if (plan.verdict == RetireVerdict.READY) {
                // план отдельной функции и анализ сходятся: те же объекты, те же вызовы
                if (row.status == UdfStatus.UNUSED) assertTrue(plan.objects.isEmpty() && plan.blocked.isEmpty() && plan.others.isEmpty(), "${row.name}: анализ считает неиспользуемой")
                else if (row.status == UdfStatus.AUTO) {
                    val planObjects = (plan.objects.map { it.name } + plan.blocked.map { it.name }).toSet()
                    val rowObjects = row.usages.map { it.name }.toSet()
                    // всё, что отдельный план переписывает или блокирует, анализ тоже нашёл (текст может найти больше: сервер не записывает все зависимости)
                    assertTrue(rowObjects.containsAll(planObjects), "${row.name}: анализ не нашёл ${planObjects - rowObjects}")
                    val extra = rowObjects - planObjects - plan.alreadyDisabled.toSet() - plan.others.map { it.name }.toSet()
                    if (extra.isNotEmpty()) out.append("    ${row.name}: найдено текстом, нет в зависимостях сервера: $extra\n")
                }
            }
        }
        out.append("только в тексте: $scanOnly, только в зависимостях: $depsOnly\n")

        // общий скрипт по всем функциям, для которых есть замена (на 2.5 часть замен требует 3.0: они не выбираются)
        val selected = a.rows.filter { it.selectable }
        val started = System.nanoTime()
        val batch = UdfRetirement.planMany(md, selected, db.version)
        out.append("общий скрипт: функций ${selected.size}, объектов ${batch.objects.size}, не тронуто ${batch.blocked.size}, вызовов ${batch.callsReplaced}, удаляются ${batch.dropped.size}, остаются ${batch.kept}, ${(System.nanoTime() - started) / 1_000_000} мс\n")
        val names = selected.map { it.name.uppercase() }.toSet()
        val scanner = UdfRewriter(emptyMap(), db.version)
        for (o in batch.objects) assertTrue(scanner.scan(o.rewrite.text, names).calls.isEmpty(), "${o.name}: после переписывания остались вызовы выбранных функций")
        assertEquals(batch.objects.sumOf { it.rewrite.replacedCount }, batch.callsReplaced)
        // всё, что переписывают планы отдельных функций, переписано и общим (кроме объектов, которые блокирует другая выбранная функция)
        val batchObjects = batch.objects.map { it.name }.toSet() + batch.blocked.map { it.name }
        for (row in selected.filter { it.status == UdfStatus.AUTO }) {
            val single = UdfRetirement.plan(md, row.name, db.version)
            assertTrue(batchObjects.containsAll(single.objects.map { it.name }), "${row.name}: общий план потерял объекты")
        }
        File("build/udf-retire").apply { mkdirs() }.resolve("batch.sql").writeText(batch.script)
        File("build/udf-retire").apply { mkdirs() }.resolve("analysis.txt").writeText(out.toString())
        println(out)
    }
}
