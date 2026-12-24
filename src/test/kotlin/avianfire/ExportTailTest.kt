package avianfire

import java.io.StringWriter
import java.sql.Types
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Выгрузка «до конца»: загруженные строки и остаток запроса, который читается по ходу записи. */
class ExportTailTest {
    private val cols = listOf(GridColumn("ID", Types.INTEGER, 0, false, "INTEGER"), GridColumn("NAME", Types.VARCHAR, 0, false, "VARCHAR"))
    private val formats = ExportFormats("yyyy-MM-dd HH:mm", "yyyy-MM-dd", "HH:mm", '.')

    private fun data(finished: BooleanArray): ExportData {
        val rest = (3..5).map { arrayOf<Any?>(it, "n$it") }.iterator()
        return ExportData(cols, listOf(arrayOf<Any?>(1, "n1"), arrayOf<Any?>(2, "n2")), {
            RowTail({ if (rest.hasNext()) rest.next() else null }, {}, { ended -> finished[0] = ended })
        })
    }

    @Test fun csvWritesLoadedRowsAndTheRestAndCountsThem() {
        val done = BooleanArray(1)
        val d = data(done)
        assertTrue(d.hasTail)
        d.open()
        val w = StringWriter()
        val n = GridExport.csv(d, w, ';', false, formats)
        d.close()
        assertEquals(5, n)
        assertEquals("1;n1\r\n2;n2\r\n3;n3\r\n4;n4\r\n5;n5\r\n", w.toString())
        assertTrue(done[0]) // остаток прочитан до конца
    }

    @Test fun scriptWriteReturnsRowCountAndDrainedKeepsAllRows() {
        val d = data(BooleanArray(1))
        d.open()
        val all = d.drained({ false }) { }
        d.close()
        assertEquals(listOf(1, 2, 3, 4, 5), all.rows.map { it[0] })
        assertTrue(!all.hasTail)
    }

    @Test fun withoutOpenOnlyLoadedRowsAreWritten() {
        val d = data(BooleanArray(1))
        val w = StringWriter()
        assertEquals(2, GridExport.csv(d, w, ';', false, formats))
    }
}
