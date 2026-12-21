package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals

class LegacyTableStatsTest {
    private fun entry(relation: Int, count: Long) = byteArrayOf(
        relation.toByte(), (relation shr 8).toByte(), count.toByte(), (count shr 8).toByte(), (count shr 16).toByte(), (count shr 24).toByte(),
    )

    private fun item(code: Int, vararg entries: ByteArray): ByteArray {
        val body = entries.fold(ByteArray(0)) { a, b -> a + b }
        return byteArrayOf(code.toByte(), body.size.toByte(), (body.size shr 8).toByte()) + body
    }

    @Test
    fun parsesPerTableCounters() {
        val answer = item(23, entry(0, 1103), entry(5, 4762)) + item(24, entry(5, 72), entry(300, 70000)) + byteArrayOf(1)
        val parsed = LegacyTableStats.parse(answer)
        assertEquals(mapOf(0 to 1103L, 5 to 4762L), parsed[23])
        assertEquals(mapOf(5 to 72L, 300 to 70000L), parsed[24])
    }

    @Test
    fun emptyAndTruncatedAnswersAreSafe() {
        assertEquals(emptyMap(), LegacyTableStats.parse(byteArrayOf(1)))
        assertEquals(emptyMap(), LegacyTableStats.parse(ByteArray(0)))
        // обрезанный на середине пары ответ не падает: неполная запись отбрасывается
        assertEquals(emptyMap(), LegacyTableStats.parse(item(23, entry(7, 5)).copyOf(7))[23])
        assertEquals(mapOf(7 to 5L), LegacyTableStats.parse(item(23, entry(7, 5), entry(8, 9)).copyOf(12))[23])
    }
}
