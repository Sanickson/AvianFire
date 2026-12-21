package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals

class VariableNamesTest {
    @Test
    fun collectsDeclaredVariablesAndParameters() {
        val text = """
            create or alter procedure P (A integer, B numeric(18, 2) = 0)
            returns (X varchar(10), Y type of column t.c)
            as
            declare variable I integer;
            declare J integer = 0;
            declare c cursor for (select 1 from t);
            declare procedure sub (n integer) as begin end
            begin
              select t.zzz from t where t.id = :a;
            end
        """.trimIndent()
        assertEquals(setOf("A", "B", "X", "Y", "I", "J", "N"), VariableNames.collect(text))
    }

    @Test
    fun executeBlockParams() {
        assertEquals(setOf("A", "R", "K"), VariableNames.collect("execute block (a integer = ?) returns (r integer) as declare variable k integer; begin end"))
    }

    @Test
    fun routineFlag() {
        assertEquals(false, VariableNames.analyze("select * from t where id = :id").routine)
        assertEquals(true, VariableNames.analyze("create procedure p as begin end").routine)
    }
}
