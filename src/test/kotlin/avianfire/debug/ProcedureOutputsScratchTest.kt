package avianfire.debug

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Выходные параметры процедуры для шаблона `sel` (нужна временная база: `AVF_SCRATCH_URL`). */
class ProcedureOutputsScratchTest {
    @Test
    fun outputsInDeclarationOrder() {
        if (System.getenv("AVF_SCRATCH_URL") == null) return println("ProcedureOutputsScratchTest skipped: no AVF_SCRATCH_URL")
        ScratchDb.connect()?.close()
        val db = ScratchDb.db()!!
        try {
            assertNull(db.cachedProcedureOutputs("p_for"))
            assertEquals(listOf("ID", "NM", "TOTAL", "CNT"), db.procedureOutputs("p_for"))
            assertNotNull(db.cachedProcedureOutputs("P_FOR"))
            assertEquals(listOf("I", "S"), db.procedureOutputs("\"P_LOOP\""))
            assertEquals(emptyList(), db.procedureOutputs("NO_SUCH_PROC"))
        } finally {
            db.close()
        }
    }
}
