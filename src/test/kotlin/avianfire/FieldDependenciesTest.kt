package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals

class FieldDependenciesTest {
    private fun ops(source: String, found: String = "S") = FieldDependenciesPanel.withNewOld(DependencyOps.clean(source), "STATUS", found)

    @Test
    fun assignmentToNewIsUpdate() {
        assertEquals("U", ops("begin new.status = 1; end", ""))
    }

    @Test
    fun readingNewOrOldIsSelect() {
        assertEquals("S", ops("begin if (old.status <> new.status) then x = 1; end"))
    }

    @Test
    fun assignmentAndReadAreBoth() {
        assertEquals("SU", ops("begin new.status = coalesce(old.status, 0); end", ""))
    }

    @Test
    fun comparisonIsNotAssignment() {
        assertEquals("S", ops("begin if (new.status = 1) then x = 1; end", ""))
    }

    @Test
    fun nothingFoundMeansSelect() {
        assertEquals("S", ops("begin end", ""))
    }
}
