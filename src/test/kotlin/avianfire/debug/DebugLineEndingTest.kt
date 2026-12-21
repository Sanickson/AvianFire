package avianfire.debug

import avianfire.RoutineInfo
import avianfire.RoutineKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Текст из базы с `\r\n` в отладке приводится к `\n`: разбор и редактор работают с одной строкой, смещения совпадают. */
class DebugLineEndingTest {
    @Test
    fun procedureSourceIsUnifiedOnce() {
        val crlf = "begin\r\n  R = 1;\r\n  suspend;\r\nend"
        val info = RoutineInfo(RoutineKind.PROCEDURE, "P", emptyList(), emptyList(), null, crlf, null)
        val def = ProcDef.from(info)
        assertFalse('\r' in def.source)
        assertEquals("begin\n  R = 1;\n  suspend;\nend", def.source)
        // тот же результат, что у текста, сохранённого с `\n`: номера строк и содержимое не зависят от переноса
        val lf = ProcDef.from(RoutineInfo(RoutineKind.PROCEDURE, "P", emptyList(), emptyList(), null, crlf.replace("\r\n", "\n"), null))
        assertEquals(lf.source, def.source)
    }

    @Test
    fun executeBlockTextIsUnified() {
        val block = ExecuteBlockParser.parse("execute block (A integer = ?)\r\nreturns (R integer)\r\nas\r\nbegin\r\n  R = :A;\r\n  suspend;\r\nend")!!
        assertFalse('\r' in block.display)
        assertFalse('\r' in block.body)
        // тело и показываемый текст одной длины: смещения разбора совпадают со смещениями в редакторе
        assertEquals(block.display.length, block.body.length)
        assertTrue(block.display.lines().size >= 6)
    }
}
