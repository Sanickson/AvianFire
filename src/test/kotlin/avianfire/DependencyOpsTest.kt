package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals

class DependencyOpsTest {
    private fun ops(src: String, rel: String) = DependencyOps.detect(DependencyOps.clean(src), rel)

    @Test fun select() = assertEquals("S", ops("select a from markers m join pallet p on 1=1", "MARKERS"))
    @Test fun joined() = assertEquals("S", ops("select a from markers m join pallet p on 1=1", "pallet"))
    @Test fun all() = assertEquals("SUID", ops("select 1 from t; update t set a=1; insert into t values (1); delete from t", "T"))
    @Test fun deleteIsNotSelect() = assertEquals("D", ops("delete from markers where id = 1", "MARKERS"))
    @Test fun updateOrInsert() = assertEquals("UI", ops("update or insert into markers (id) values (1)", "MARKERS"))
    @Test fun commentsAndStrings() = assertEquals("", ops("-- from markers\n/* insert into markers */ select 'delete from markers' from x", "MARKERS"))
    @Test fun prefixNameIsNotMatch() = assertEquals("", ops("select * from markers_lock", "MARKERS"))
    @Test fun quoted() = assertEquals("S", ops("select * from \"Markers\"", "Markers"))
}

class DependencyFieldOpsTest {
    private fun f(src: String, rel: String, vararg fields: String) = DependencyOps.detectFields(DependencyOps.clean(src), rel, fields.toList())

    @Test fun insertUpdateSelect() {
        val r = f(
            "insert into markers (id, status) values (1, 2); update markers set palletid = 5, status = 3 where wlincomeid = 7; select higherid from markers",
            "MARKERS", "ID", "STATUS", "PALLETID", "WLINCOMEID", "HIGHERID", "OTHER",
        )
        assertEquals("I", r["ID"])
        assertEquals("UI", r["STATUS"])
        assertEquals("U", r["PALLETID"])
        assertEquals("S", r["WLINCOMEID"])
        assertEquals("S", r["HIGHERID"])
        assertEquals("S", r["OTHER"])
    }

    @Test fun otherTablesAreIgnored() = assertEquals("S", f("update pallet set a = 1; select b from markers", "MARKERS", "A")["A"])
}

class ExecuteStatementsTest {
    @Test fun literals() {
        val src = """
            -- execute statement 'delete from markers'
            execute statement 'select a from markers where id = ' || :id into :x;
            execute statement :sql;
            v = 'update markers set a = 1';
            execute statement ('insert into markers_lock (id) ' || 'values (1)') with autonomous transaction;
        """.trimIndent()
        val text = ExecuteStatements.literals(src)
        assertEquals("S", DependencyOps.detect(text.substringBefore("insert"), "markers"))
        assertEquals("I", DependencyOps.detect(text, "markers_lock"))
        assertEquals(false, text.contains("update"))
        assertEquals(false, text.contains("delete"))
    }
}
