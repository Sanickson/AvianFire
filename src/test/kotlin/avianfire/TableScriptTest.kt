package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TableScriptTest {
    private fun f(name: String, type: String = "INTEGER", notNull: Boolean = false, pk: Boolean = false, default: String = "", description: String = "", domain: String? = null) =
        FieldSpec(name, domain, type, notNull, pk, default, "", "", "", description, "")

    @Test
    fun simpleTableWithPrimaryKey() {
        val script = TableScript.create("CUSTOMER", 0, listOf(f("ID", pk = true), f("NAME", "VARCHAR(100)", notNull = true), f("CODE", domain = "R_CODE", default = "'X'")), "")
        assertEquals(
            "CREATE TABLE CUSTOMER (\n    ID INTEGER NOT NULL,\n    NAME VARCHAR(100) NOT NULL,\n    CODE R_CODE DEFAULT 'X',\n    CONSTRAINT PK_CUSTOMER_ID PRIMARY KEY (ID)\n);\n",
            script,
        )
    }

    @Test
    fun temporaryTableAndComments() {
        val script = TableScript.create("T1", 5, listOf(f("A", description = "поле 'A'")), "таблица")
        assertEquals(
            "CREATE GLOBAL TEMPORARY TABLE T1 (\n    A INTEGER\n)\nON COMMIT DELETE ROWS;\nCOMMENT ON TABLE T1 IS 'таблица';\nCOMMENT ON COLUMN T1.A IS 'поле ''A''';\n",
            script,
        )
    }

    @Test
    fun compositeKeyAndQuoting() {
        val script = TableScript.create("my table", 0, listOf(f("A", pk = true), f("b c", pk = true)), "")
        assertEquals(true, script.contains("CREATE TABLE \"my table\" ("))
        assertEquals(true, script.contains("CONSTRAINT \"PK_my table_A_b c\" PRIMARY KEY (A, \"b c\")"))
    }

    @Test
    fun incompleteDescriptionIsRejected() {
        assertFailsWith<IllegalArgumentException> { TableScript.create("", 0, listOf(f("A")), "") }
        assertFailsWith<IllegalArgumentException> { TableScript.create("T", 0, emptyList(), "") }
        assertFailsWith<IllegalArgumentException> { TableScript.create("T", 0, listOf(f("A"), f("a")), "") }
    }
}
