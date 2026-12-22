package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdateCheckTest {
    @Test fun parsesTags() {
        assertEquals(listOf(1, 1, 11), UpdateCheck.parse("v1.1.11"))
        assertEquals(listOf(1, 1), UpdateCheck.parse("1.1"))
        assertNull(UpdateCheck.parse("dev"))
        assertNull(UpdateCheck.parse("1.1-beta"))
        assertNull(UpdateCheck.parse(""))
    }

    @Test fun comparesNumerically() {
        assertTrue(UpdateCheck.isNewer("1.1.12", "1.1.11"))
        assertTrue(UpdateCheck.isNewer("1.1.11", "1.1.9"))
        assertTrue(UpdateCheck.isNewer("1.2", "1.1.11"))
        assertFalse(UpdateCheck.isNewer("1.1", "1.1.0"))
        assertFalse(UpdateCheck.isNewer("1.1.11", "1.1.11"))
        assertFalse(UpdateCheck.isNewer("1.1.10", "1.1.11"))
        assertFalse(UpdateCheck.isNewer("1.2", "dev"))
    }

    @Test fun parsesApiAnswerAndRejectsForeignLinks() {
        val ok = UpdateCheck.parseRelease("""{"tag_name":"v1.1.12","html_url":"https://github.com/Sanickson/AvianFire/releases/tag/v1.1.12","body":"x"}""")
        assertEquals(UpdateCheck.Release("1.1.12", "https://github.com/Sanickson/AvianFire/releases/tag/v1.1.12"), ok)
        assertNull(UpdateCheck.parseRelease("""{"tag_name":"v1.1.12","html_url":"https://evil.example/x"}"""))
        assertNull(UpdateCheck.parseRelease("""{"message":"Not Found"}"""))
        assertNull(UpdateCheck.parseRelease("not json"))
    }

    @Test fun labelsVersions() {
        assertEquals("v1.1.11", UpdateCheck.label("1.1.11"))
        assertEquals("v1.1.11", UpdateCheck.label("v1.1.11"))
        assertEquals("dev", UpdateCheck.label("dev"))
    }
}
