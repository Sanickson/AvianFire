package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EngineTest {
    @Test
    fun unknownIdFallsBackToDefault() {
        assertEquals(Engines.default, Engines.byId("нет-такого"))
        assertEquals(Engines.default, Engines.byId(null))
        assertTrue(Engines.all().first() === Engines.default)
    }

    @Test
    fun ddlCompanionIsDefaultImplementation() {
        assertEquals("\"a b\"", Ddl.q("a b"))
        assertTrue(Engines.default.ddl === Ddl)
    }
}
