package avianfire

import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OdsReaderTest {
    @Test
    fun unsqueezesRunsAndLiterals() {
        // 3 байта как есть, затем байт 'x' четыре раза, затем конец (0)
        val src = byteArrayOf(3, 'a'.code.toByte(), 'b'.code.toByte(), 'c'.code.toByte(), -4, 'x'.code.toByte(), 0, 99)
        assertEquals("abcxxxx", String(OdsReader.unsqueeze(src, 0, src.size)))
    }

    @Test
    fun rejectsNonDatabaseFiles() {
        assertFailsWith<OdsException> { OdsReader(ByteArray(100)) }
        // ODS 13 (Firebird 4): не поддерживается
        val header = ByteArray(8192).also { it[16] = 0; it[17] = 0x20; it[18] = 13; it[19] = 0x80.toByte() }
        assertFailsWith<OdsException> { OdsReader(header) }
    }

    /** Нужен `AVF_UDB_FILE`: копия `IBEXPERT.UDB` (только чтение). */
    @Test
    fun readsRealUserDatabaseFile() {
        val path = System.getenv("AVF_UDB_FILE") ?: return println("OdsReaderTest skipped")
        val data = IbeImport.readFile(Paths.get(path), java.nio.charset.Charset.forName("windows-1251"))
        val dbs = RegistryStore.entries(data.registry)
        println("UDB dbs=${dbs.size} templates=${data.templates.size}")
        dbs.take(5).forEach { println("UDB  ${it.name} ${it.host}:${it.port} ${it.path} ${it.user} ${it.charset}") }
        data.templates.take(5).forEach { println("UDB  T ${it.name} -> ${it.expansion.replace("\n", "~").take(50)} ${it.enabled}") }
        assertTrue(data.templates.isNotEmpty())
    }
}
