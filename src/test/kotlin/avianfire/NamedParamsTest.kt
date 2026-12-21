package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals

class NamedParamsTest {
    @Test fun replacesOnlyOutsideLiterals() {
        assertEquals("where a = ? and b between ? and ? and c = ':x' -- :y\n/* :z */ and \":q\" = 1",
            NamedParams.toPositional("where a = :dtid_sale and b between :dbeg and :dend and c = ':x' -- :y\n/* :z */ and \":q\" = 1"))
    }

    @Test fun placeholderCanDependOnTheName() {
        val types = mapOf("QSIGN" to "smallint", "DOCID" to "bigint")
        assertEquals("tl.quantity*cast(? as smallint) and d = cast(? as bigint) and x = ? and ':qsign' = 1",
            NamedParams.toPositional("tl.quantity*:qsign and d = :DocId and x = :other and ':qsign' = 1") { name -> types[name.uppercase()]?.let { "cast(? as $it)" } ?: "?" })
    }
}
