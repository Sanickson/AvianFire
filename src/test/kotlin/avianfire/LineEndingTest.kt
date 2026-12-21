package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LineEndingTest {
    @Test
    fun appliesChosenEndingToAnyMix() {
        val mixed = "a\r\nb\nc\rd"
        assertEquals("a\r\nb\r\nc\r\nd", LineEnding.CRLF.apply(mixed))
        assertEquals("a\nb\nc\nd", LineEnding.LF.apply(mixed))
        assertEquals("a\r\nb", LineEnding.CRLF.apply("a\r\nb")) // уже нужный перенос не удваивается
        assertEquals("one line", LineEnding.CRLF.apply("one line"))
    }

    @Test
    fun autoFollowsConnectionCharsetAndExplicitChoiceWins() {
        val entry = DbEntry("t", path = "/x", charset = "UTF8")
        assertEquals(LineEnding.AUTO, entry.lineEnding)
        assertEquals(LineEnding.LF, entry.ending)
        for (windows in listOf("WIN1251", "WIN1252", "DOS866", "NONE", "KOI8R")) assertEquals(LineEnding.CRLF, entry.copyWithCharset(windows).ending, windows)
        for (utf in listOf("UTF8", "utf-8", "UTF_8")) assertEquals(LineEnding.LF, entry.copyWithCharset(utf).ending, utf)
        // явный выбор сильнее кодировки, неизвестное значение читается как «авто»
        entry.lineEnding = "CRLF"
        assertEquals(LineEnding.CRLF, entry.ending)
        entry.lineEnding = "nonsense"
        assertEquals(LineEnding.LF, entry.ending)
    }

    private fun DbEntry.copyWithCharset(cs: String) = DbEntry(name, path = path, charset = cs).also { it.lineEnding = lineEnding }

    @Test
    fun changeLogUsesTheEndingOfTheDatabase() {
        val header = listOf("-- header")
        val lf = ChangeLog.format(listOf("create domain d as integer"), header, ending = LineEnding.LF)
        assertEquals("\n-- header\ncreate domain d as integer;\n", lf)
        val crlf = ChangeLog.format(listOf("create domain d as integer"), header)
        assertEquals("\r\n-- header\r\ncreate domain d as integer;\r\n", crlf)
        // многострочный оператор тоже приводится целиком
        assertTrue("\r" !in ChangeLog.format(listOf("create procedure p as\r\nbegin\r\nend"), header, ending = LineEnding.LF))
    }

    @Test
    fun compareIgnoresLineEndingsInDescriptionsAndRoutines() {
        fun snap(description: String, body: String) = SchemaSnapshot(
            emptyMap(), emptySet(), emptyMap(), mapOf("T" to TableDef(emptyList(), emptyList(), emptyList(), 0)), emptyMap(),
            mapOf("P" to RoutineInfo(RoutineKind.PROCEDURE, "P", emptyList(), emptyList(), null, body, null)), emptyMap(), emptyMap(),
            descriptions = mapOf("TABLE T" to description),
        )
        val unix = snap("first\nsecond", "begin\n  suspend;\nend")
        val windows = snap("first\r\nsecond", "begin\r\n  suspend;\r\nend")
        assertEquals(emptyList(), SchemaCompare.diff(unix, windows).map { it.kind to it.name })
        assertEquals(emptyList(), SchemaCompare.diff(windows, unix).map { it.kind to it.name })
    }
}
