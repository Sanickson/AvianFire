package avianfire

import org.fife.ui.rsyntaxtextarea.Token
import java.sql.DriverManager
import javax.swing.text.Segment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FirebirdReferenceTest {
    private val v25 = FbVersion.V2_5
    private val v30 = FbVersion.V3_0
    private val v40 = FbVersion.V4_0
    private val v50 = FbVersion.V5_0

    @Test
    fun serverVersionMapsToKnownOne() {
        assertEquals(v25, FbVersion.of(2, 1))
        assertEquals(v25, FbVersion.of(2, 5))
        assertEquals(v30, FbVersion.of(3, 0))
        assertEquals(v40, FbVersion.of(4, 0))
        assertEquals(v50, FbVersion.of(5, 0))
        assertEquals(v50, FbVersion.of(6, 0))
        assertEquals(v25, FbVersion.of(1, 5))
    }

    @Test
    fun fileIsConsistent() {
        val entries = FirebirdReference.entries
        assertTrue(entries.size > 400)
        assertEquals(entries.size, entries.map { it.name to it.kind }.toSet().size, "дубли слово+вид")
        for (e in entries) {
            assertTrue(e.name == e.name.uppercase(), e.name)
            if (e.reservedSince != null) {
                assertTrue(e.reservedSince >= e.since, "${e.name}: зарезервировано раньше, чем появилось")
                val last = e.reservedUntil ?: FbVersion.LATEST
                assertTrue(last <= (e.until ?: FbVersion.LATEST), "${e.name}: зарезервировано дольше, чем существует")
            }
        }
        // число зарезервированных слов совпадает с приложением документации (2.5: 170, 3.0: 196, 4.0: 218, 5.0: 219)
        assertEquals(listOf(170, 196, 218, 219), FbVersion.values().map { FirebirdReference.reserved(it).size })
    }

    @Test
    fun typesAppearWithTheirVersion() {
        assertFalse("boolean" in FirebirdReference.types(v25))
        assertTrue("boolean" in FirebirdReference.types(v30))
        assertFalse("int128" in FirebirdReference.types(v30))
        assertTrue("int128" in FirebirdReference.types(v40))
        assertTrue("decfloat" in FirebirdReference.types(v40))
        assertTrue("varchar" in FirebirdReference.types(v25))
    }

    @Test
    fun keywordsAndReservedWordsAppearWithTheirVersion() {
        assertFalse("lateral" in FirebirdReference.keywords(v30))
        assertTrue("lateral" in FirebirdReference.keywords(v40))
        assertFalse("package" in FirebirdReference.keywords(v25))
        assertTrue("package" in FirebirdReference.keywords(v30))
        assertFalse("COMMENT" in FirebirdReference.reserved(v30))
        assertTrue("COMMENT" in FirebirdReference.reserved(v40))
        assertFalse("SCHEMA" in FirebirdReference.reserved(v40))
        assertTrue("SCHEMA" in FirebirdReference.reserved(v50))
        assertTrue("MAXIMUM_SEGMENT" in FirebirdReference.reserved(v25))
        assertFalse("MAXIMUM_SEGMENT" in FirebirdReference.reserved(v30))
        assertTrue("select" in FirebirdReference.keywords(v25))
    }

    @Test
    fun functionsAppearWithTheirVersion() {
        assertTrue("rdb\$get_context" in FirebirdReference.functions(v25))
        assertFalse("rank" in FirebirdReference.functions(v25))
        assertFalse("row_number" in FirebirdReference.functions(v25))
        assertTrue("row_number" in FirebirdReference.functions(v30))
        assertFalse("cume_dist" in FirebirdReference.functions(v30))
        assertTrue("cume_dist" in FirebirdReference.functions(v40))
        assertFalse("unicode_char" in FirebirdReference.functions(v40))
        assertTrue("unicode_char" in FirebirdReference.functions(v50))
        // функций, которых нет в Firebird 5, в справочнике нет
        for (w in listOf("ltrim", "rtrim", "btrim", "bin_to_uuid", "uuid_to_bin")) assertFalse(w in FirebirdReference.functions(), w)
    }

    @Test
    fun reservedWordsAnyVersionAreQuotedInScripts() {
        assertEquals("\"COMMENT\"", quoteIdentifier("COMMENT"))
        assertEquals("\"SCHEMA\"", quoteIdentifier("SCHEMA"))
        assertEquals("\"MAXIMUM_SEGMENT\"", quoteIdentifier("MAXIMUM_SEGMENT"))
        assertEquals("NAME", quoteIdentifier("NAME"))
        assertEquals("KEY", quoteIdentifier("KEY"))
    }

    @Test
    fun lookupShowsVersionRange() {
        val e = assertNotNull(FirebirdReference.lookup("int128").singleOrNull())
        assertEquals(v40, e.since)
        assertNull(e.until)
        assertTrue(FirebirdReference.lookup("nonexistent_word").isEmpty())
    }

    private fun kinds(line: String, version: FbVersion): Map<String, Int> {
        val maker = FirebirdTokenMaker().apply { this.version = { version } }
        val seg = Segment(line.toCharArray(), 0, line.length)
        var t: Token? = maker.getTokenList(seg, Token.NULL, 0)
        val out = LinkedHashMap<String, Int>()
        while (t != null && t.isPaintable) { if (t.type != Token.WHITESPACE) out[t.lexeme.lowercase()] = t.type; t = t.nextToken }
        return out
    }

    @Test
    fun highlightFollowsEditorVersion() {
        val line = "select cast(x as int128), unicode_char(65) from t cross join lateral (select 1) y"
        val old = kinds(line, v30)
        assertEquals(Token.IDENTIFIER, old["int128"])
        assertEquals(Token.IDENTIFIER, old["unicode_char"])
        assertEquals(Token.IDENTIFIER, old["lateral"])
        assertEquals(Token.RESERVED_WORD, old["select"])
        val now = kinds(line, v50)
        assertEquals(Token.DATA_TYPE, now["int128"])
        assertEquals(Token.FUNCTION, now["unicode_char"])
        assertEquals(Token.RESERVED_WORD, now["lateral"])
        assertEquals(Token.FUNCTION, now["cast"])
    }

    /** Слова последней версии совпадают с `RDB$KEYWORDS` сервера 5.0: нужна `AVF_CORPUS_URL` (только чтение). */
    @Test
    fun matchesServerKeywordsTable() {
        val url = System.getenv("AVF_CORPUS_URL") ?: return
        val server = HashMap<String, Boolean>()
        DriverManager.getConnection(url, "SYSDBA", "masterkey").use { c ->
            val major = c.metaData.databaseMajorVersion
            if (major < 5) return
            c.createStatement().use { st ->
                st.executeQuery("select trim(rdb\$keyword_name), rdb\$keyword_reserved from rdb\$keywords").use { rs ->
                    while (rs.next()) server[rs.getString(1)] = rs.getBoolean(2)
                }
            }
        }
        val known = FirebirdReference.entries.filter { it.existsIn(v50) }.map { it.name }.toSet()
        val reserved = FirebirdReference.reserved(v50)
        // спецсимволы (`<=`, `||`) в справочник не входят
        val words = server.filterKeys { it.matches(Regex("[A-Z][A-Z0-9_$]*")) }
        assertEquals(emptyList(), words.keys.filter { it !in known }.sorted(), "слов сервера нет в справочнике")
        assertEquals(emptyList(), words.filter { it.value }.keys.filter { it !in reserved }.sorted(), "зарезервировано на сервере, но не в справочнике")
        assertEquals(emptyList(), reserved.filter { words[it] != true }.sorted(), "зарезервировано в справочнике, но не на сервере")
    }
}
