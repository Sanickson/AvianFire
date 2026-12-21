package avianfire

import java.io.File
import java.io.RandomAccessFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Вторая блокировка занята, пока первая держится; повторный запуск в другом процессе отказывает и будит первый. */
class SingleInstanceTest {
    @Test fun secondLockIsRefusedWhileFirstHoldsIt() {
        val dir = java.nio.file.Files.createTempDirectory("avf-lock").toFile()
        val a = RandomAccessFile(File(dir, "instance.lock"), "rw")
        val la = a.channel.tryLock()
        assertNotNull(la)
        val b = RandomAccessFile(File(dir, "instance.lock"), "rw")
        val lb = try { b.channel.tryLock() } catch (e: java.nio.channels.OverlappingFileLockException) { null }
        assertEquals(null, lb)
        la.release(); a.close(); b.close()
        assertTrue(dir.deleteRecursively())
    }

    @Test fun secondProcessIsRefusedAndFirstGetsShowRequest() {
        val dir = java.nio.file.Files.createTempDirectory("avf-single").toFile()
        val javaBin = File(System.getProperty("java.home"), "bin/java").path
        val cp = System.getProperty("java.class.path")
        val first = ProcessBuilder(javaBin, "-Davianfire.dir=${dir.path}", "-cp", cp, "avianfire.SingleInstanceProbeKt", "first").redirectErrorStream(true).start()
        try {
            val reader = first.inputStream.bufferedReader()
            assertEquals("ready", reader.readLine())
            val second = ProcessBuilder(javaBin, "-Davianfire.dir=${dir.path}", "-cp", cp, "avianfire.SingleInstanceProbeKt", "second").redirectErrorStream(true).start()
            assertEquals("refused", second.inputStream.bufferedReader().readLine())
            second.waitFor()
            assertEquals("show", reader.readLine())
            // с AVF_MULTI проверка отключена
            val multi = ProcessBuilder(javaBin, "-Davianfire.dir=${dir.path}", "-Davianfire.multi=true", "-cp", cp, "avianfire.SingleInstanceProbeKt", "second").redirectErrorStream(true).start()
            assertEquals("accepted", multi.inputStream.bufferedReader().readLine())
            multi.waitFor()
            assertFalse(first.waitFor(0, java.util.concurrent.TimeUnit.SECONDS))
        } finally { first.destroyForcibly(); dir.deleteRecursively() }
    }
}
