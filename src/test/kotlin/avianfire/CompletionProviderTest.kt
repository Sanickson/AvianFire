package avianfire

import javax.swing.JTextArea
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CompletionProviderTest {
    private val data = listOf(
        CategoryData(Kind.TABLES, listOf("COUNTRY", "CITY", "orders")),
        CategoryData(Kind.PROCEDURES, listOf("CALC_TOTAL")),
        CategoryData(Kind.TRIGGERS, listOf("CITY_BI")),
    )

    private fun complete(text: String): List<String> {
        val provider = SqlCompletionProvider({ data }, { null })
        val area = JTextArea(text).apply { caretPosition = text.length }
        return provider.getCompletions(area).map { it.replacementText }
    }

    @Test
    fun objectsByPrefixCaseInsensitive() {
        val r = complete("select * from c")
        assertTrue(r.containsAll(listOf("COUNTRY", "CITY", "CALC_TOTAL")))
        assertTrue("\"orders\"" !in r)
    }

    @Test
    fun lowercaseNameIsQuoted() {
        assertEquals(listOf("\"orders\""), complete("select * from \"or").filter { it.startsWith("\"") })
    }

    @Test
    fun keywordsFollowTypedCase() {
        assertTrue("select" in complete("sel"))
        assertTrue("SELECT" in complete("SEL"))
    }

    @Test
    fun nothingInsideStringOrComment() {
        assertTrue(complete("select 'co").isEmpty())
        assertTrue(complete("-- co").isEmpty())
        assertTrue(complete("/* co").isEmpty())
        assertTrue(complete("select 'a' || co").isNotEmpty())
    }

    @Test
    fun variablesOfTheFrameAreOffered() {
        val provider = SqlCompletionProvider({ data }, { null }, variables = { listOf("BARCODE" to "VARCHAR(255)", "NUM" to "SMALLINT") })
        val text = "select :ba"
        val area = JTextArea(text).apply { caretPosition = text.length }
        assertEquals(listOf("BARCODE"), provider.getCompletions(area).map { it.replacementText })
    }

    private fun autoOpens(text: String): Boolean {
        val provider = SqlCompletionProvider({ data }, { null })
        return provider.isAutoActivateOkay(JTextArea(text), text.length - 1)
    }

    @Test
    fun autoOpensAfterThreeLettersOrDot() {
        assertFalse(autoOpens("select ci"))
        assertTrue(autoOpens("select cit"))
        assertTrue(autoOpens("select city."))
        assertFalse(autoOpens("select city "))
        assertFalse(autoOpens("select 'cit"))
        assertFalse(autoOpens("-- cit"))
        assertFalse(autoOpens("select 1; ci"))
        // слово, которому ничего не соответствует (например, русская «б» после идентификатора), список не открывает
        assertFalse(autoOpens("select cityб"))
        assertFalse(autoOpens("select zzz"))
    }

    @Test
    fun keywordsFirstAndSystemTablesLast() {
        val withSystem = data + CategoryData(Kind.SYSTEM_TABLES, listOf("SEC\$USERS", "RDB\$SEQUENCES"))
        val provider = SqlCompletionProvider({ withSystem }, { null })
        val area = JTextArea("select se").apply { caretPosition = text.length }
        val r = provider.getCompletions(area).map { it.replacementText }
        assertTrue(r.indexOf("second") < r.indexOf("SEC\$USERS"), r.toString())
        assertEquals("SEC\$USERS", r.last(), r.toString())
    }

    @Test
    fun variablesComeBeforeKeywords() {
        val provider = SqlCompletionProvider({ data }, { null }, variables = { listOf("SELECTED" to "INTEGER") })
        val area = JTextArea("sel").apply { caretPosition = text.length }
        val r = provider.getCompletions(area).map { it.replacementText }
        assertEquals("SELECTED", r.first(), r.toString())
        assertTrue("select" in r, r.toString())
    }

    @Test
    fun fieldsOfCteAreOfferedAfterDot() {
        val sql = "with o as (\n select t.CODE, t.CODEEXT, count(*) cnt, t.TXT as text_\n from CITY t where t.X = ':a' -- from nothing\n),\n p(a, b) as (select 1, 2 from rdb\$database)\nselect list(o."
        assertEquals(listOf("CNT", "CODE", "CODEEXT", "TEXT_"), complete(sql).sorted())
        assertEquals(listOf("A", "B"), complete(sql.replace("list(o.", "list(p.")).sorted())
        // через алиас в FROM и с началом имени
        assertEquals(listOf("CNT", "CODE", "CODEEXT"), complete("with o as (select CODE, CODEEXT, count(*) cnt from CITY) select * from o x where x.c").sorted())
        // имя CTE предлагается как объект
        assertTrue("o" in complete("with o as (select 1 a from rdb\$database) select * from o"))
    }
}

class StatementBoundsTest {
    @kotlin.test.Test fun semicolonInsideLiteralIsNotBoundary() {
        val text = "select 'a;b' from t;\nselect '3810;', 1 from x\nsel"
        val (s, e) = statementBounds(text, text.length)
        kotlin.test.assertEquals("\nselect '3810;', 1 from x\nsel", text.substring(s, e))
        val (s2, e2) = statementBounds(text, 5)
        kotlin.test.assertEquals("select 'a;b' from t", text.substring(s2, e2))
    }
}
