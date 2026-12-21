package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals

class DurationTest {
    private fun en(s: String) = s.replace(" ч ", " h ").replace("мин", "min").replace(" с ", " s ").replace("мс", "ms")

    @Test fun formats() {
        assertEquals("25 min 07 s 274 ms", en(Duration.format(1507274.0)))
        assertEquals("12 s 345 ms", en(Duration.format(12345.0)))
        assertEquals("2 s 000 ms", en(Duration.format(2000.0)))
        assertEquals("20 min 00 s 000 ms", en(Duration.format(1200000.0)))
        assertEquals("1 h 02 min 05 s 004 ms", en(Duration.format(3725004.0)))
    }
}
