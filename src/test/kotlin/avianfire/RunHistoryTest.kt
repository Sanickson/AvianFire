package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals

class RunHistoryTest {
    @Test fun keepsLastEntriesAndDedupes() {
        // Файл истории определяется при первом обращении к RunHistory; подменяем домашнюю папку до него.
        System.setProperty("user.home", java.nio.file.Files.createTempDirectory("avf-hist").toString())
        val key = "k"
        for (i in 1..5) RunHistory.add(key, listOf(i.toString(), null), 3)
        assertEquals(listOf("5", "4", "3"), RunHistory.list(key, 3).map { it.values[0] })
        RunHistory.add(key, listOf("5", null), 3)
        assertEquals(3, RunHistory.list(key, 3).size)
        assertEquals(true, RunHistory.list(key, 3)[0].label().contains("5, NULL"))
        assertEquals(0, RunHistory.list(key, 0).size)
    }
}
