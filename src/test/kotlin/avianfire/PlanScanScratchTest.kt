package avianfire

import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertTrue

/** Обход «Анализ планов» на живой базе (только чтение; нужна `AVF_CORPUS_URL`, Firebird 3+): все процедуры, функции и триггеры таблиц. */
class PlanScanScratchTest {
    @Test
    fun scansWholeDatabase() {
        val url = System.getenv("AVF_CORPUS_URL") ?: return
        val engine = Engines.default
        DriverManager.getConnection(url, "SYSDBA", "masterkey").use { c ->
            c.isReadOnly = true
            val m = engine.metadata(c)
            fun names(sql: String) = c.createStatement().use { st -> st.executeQuery(sql).use { rs -> buildList { while (rs.next()) add(rs.getString(1).trim()) } } }
            val categories = listOf(
                CategoryData(Kind.PROCEDURES, names("select rdb\$procedure_name from rdb\$procedures where rdb\$package_name is null and coalesce(rdb\$system_flag,0)=0")),
                CategoryData(Kind.INTERNAL_FUNCTIONS, names("select rdb\$function_name from rdb\$functions where rdb\$package_name is null and rdb\$module_name is null and coalesce(rdb\$system_flag,0)=0")),
                CategoryData(Kind.TRIGGERS, names("select rdb\$trigger_name from rdb\$triggers where coalesce(rdb\$system_flag,0)=0")),
            )
            val started = System.currentTimeMillis()
            var last = 0
            val r = PlanScanner.scan(engine, c, m, categories, { false }) { done, total, hits -> if (done / 500 != last) { last = done / 500; println("scan $done/$total hits=${hits.sumOf { it.hits.size }}") } }
            val all = r.objects
            println("scan: checked=${r.checked} withQueries=${all.size} queries=${all.sumOf { it.queries }} warnObjects=${all.count { it.warnings > 0 }} noteObjects=${all.count { it.notes > 0 }} both=${all.sumOf { o -> o.hits.count { it.review.warnings > 0 && it.review.infos > 0 } }} unparsed=${r.unparsed} noPlan=${all.sumOf { it.errors }} in ${(System.currentTimeMillis() - started) / 1000} s")
            assertTrue(all.isNotEmpty())
        }
    }
}
