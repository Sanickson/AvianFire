package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals

class ParamTypesTest {
    private fun roundTrip(text: String): String {
        val row = ParamRow()
        ParamTypes.parse(text, row)
        return ParamTypes.build(row)
    }

    @Test
    fun plainTypes() {
        for (t in listOf("INTEGER", "BIGINT", "DOUBLE PRECISION", "DATE", "TIMESTAMP", "BOOLEAN", "VARCHAR(100)", "CHAR(1)", "NUMERIC(18, 2)", "DECIMAL(9, 3)")) assertEquals(t, roundTrip(t))
    }

    @Test
    fun charsetsAndCollations() {
        assertEquals("VARCHAR(10) CHARACTER SET WIN1251", roundTrip("VARCHAR(10) CHARACTER SET WIN1251"))
        assertEquals("VARCHAR(10) CHARACTER SET WIN1251 COLLATE PXW_CYRL", roundTrip("varchar(10) character set WIN1251 collate PXW_CYRL"))
    }

    @Test
    fun blobSubtypeAndUnknownTailKept() {
        assertEquals("BLOB SUB_TYPE 1 SEGMENT SIZE 120", roundTrip("BLOB SUB_TYPE 1 SEGMENT SIZE 120"))
        assertEquals("BLOB SUB_TYPE TEXT CHARACTER SET UTF8", roundTrip("BLOB SUB_TYPE TEXT CHARACTER SET UTF8"))
    }

    @Test
    fun typeOfAndDomains() {
        val col = ParamRow().also { ParamTypes.parse("TYPE OF COLUMN COUNTRY.OKSM", it) }
        assertEquals(true, col.typeOf)
        assertEquals("COUNTRY.OKSM", col.ref)
        assertEquals("TYPE OF COLUMN COUNTRY.OKSM", ParamTypes.build(col))
        assertEquals("TYPE OF R_ID", roundTrip("TYPE OF R_ID"))
        assertEquals("R_ID", roundTrip("R_ID"))
        assertEquals("\"My Domain\"", roundTrip("\"My Domain\""))
    }

    @Test
    fun aliasesAreNormalized() {
        assertEquals("INTEGER", roundTrip("INT"))
        assertEquals("VARCHAR(5)", roundTrip("CHARACTER VARYING(5)"))
    }

    @Test
    fun defaultDisplay() {
        assertEquals("'a'", ParamTypes.displayDefault("= 'a'"))
        assertEquals("0", ParamTypes.displayDefault("DEFAULT 0"))
        assertEquals("", ParamTypes.displayDefault(null))
    }
}
