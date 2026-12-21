package avianfire

import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals

/** Пачечное чтение версий объектов даёт то же, что чтение по одному (только чтение; нужна `AVF_CORPUS_URL`). */
class ScriptCompareBatchScratchTest {
    @Test fun batchEqualsSingle() {
        val url = System.getenv("AVF_CORPUS_URL") ?: return
        I18n.init("ru")
        DriverManager.getConnection(url, "SYSDBA", "masterkey").use { c ->
            val m = Metadata(c)
            fun names(sql: String) = c.createStatement().use { st -> st.executeQuery(sql).use { rs -> buildList { while (rs.next()) add(rs.getString(1).trim()) } } }
            val procs = names("select first 120 rdb\$procedure_name from rdb\$procedures where rdb\$system_flag = 0 and rdb\$package_name is null order by 1") + "NO_SUCH_PROC"
            val trigs = names("select first 120 rdb\$trigger_name from rdb\$triggers where rdb\$system_flag = 0 order by 1") + "NO_SUCH_TRIG"
            for ((kind, list) in listOf(Kind.PROCEDURES to procs, Kind.TRIGGERS to trigs)) {
                val t0 = System.nanoTime()
                val batch = ScriptObjects.fromDbBatch(m, kind, list)
                val t1 = System.nanoTime()
                val single = list.associateWith { ScriptObjects.fromDb(m, kind, it) }
                val t2 = System.nanoTime()
                println("$kind: пачка ${(t1 - t0) / 1_000_000} мс, по одному ${(t2 - t1) / 1_000_000} мс, объектов ${list.size}")
                for (n in list) assertEquals(single[n], batch[n], "$kind $n")
            }
        }
    }
}
