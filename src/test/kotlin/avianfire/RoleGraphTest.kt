package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RoleGraphTest {
    // B включает A, C включает B (цепочка C → B → A)
    private val edges = mapOf("B" to setOf("A"), "C" to setOf("B"))

    @Test
    fun cyclesAreFoundThroughChains() {
        assertEquals(setOf("B", "A"), RoleGraph.reachable(edges, "C"))
        // выдать C роли A нельзя: C уже включает A через B; A роли C выдать можно (это не круг)
        assertTrue(RoleGraph.wouldCycle(edges, "C", "A"))
        assertTrue(RoleGraph.wouldCycle(edges, "B", "A"))
        assertFalse(RoleGraph.wouldCycle(edges, "A", "C"))
        assertTrue(RoleGraph.wouldCycle(edges, "A", "A"))
    }

    @Test
    fun existingCyclesDoNotLoopForever() {
        assertEquals(setOf("Y", "X"), RoleGraph.reachable(mapOf("X" to setOf("Y"), "Y" to setOf("X")), "X"))
    }

    @Test
    fun lockedRowsCannotBeEdited() {
        val model = FlagModel("a", "b")
        model.rows = listOf(FlagRow(null, "R1", 0, 0, emptyList(), "", "cycle"), FlagRow(null, "R2", 0, 0, emptyList(), ""))
        assertFalse(model.isCellEditable(0, 1))
        assertTrue(model.isCellEditable(1, 1))
        assertNull(model.rows[1].locked)
    }
}
