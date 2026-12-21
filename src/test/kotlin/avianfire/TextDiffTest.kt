package avianfire

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TextDiffTest {
    private fun lcsLength(a: List<String>, b: List<String>): Int {
        val d = Array(a.size + 1) { IntArray(b.size + 1) }
        for (i in a.indices) for (j in b.indices) d[i + 1][j + 1] = if (a[i] == b[j]) d[i][j] + 1 else maxOf(d[i][j + 1], d[i + 1][j])
        return d[a.size][b.size]
    }

    @Test
    fun matchesIsALongestCommonSubsequenceOnRandomInput() {
        val rnd = Random(42)
        repeat(400) {
            val alphabet = listOf("a", "b", "c", "d", "e").take(rnd.nextInt(1, 6))
            val a = List(rnd.nextInt(0, 25)) { alphabet.random(rnd) }
            val b = List(rnd.nextInt(0, 25)) { alphabet.random(rnd) }
            val pairs = assertNotNull(TextDiff.matches(a, b))
            assertEquals(lcsLength(a, b), pairs.size, "a=$a b=$b")
            pairs.forEach { (i, j) -> assertEquals(a[i], b[j]) }
            assertTrue(pairs.zipWithNext().all { (p, q) -> p.first < q.first && p.second < q.second })
        }
    }

    @Test
    fun alignKeepsBothTextsIntactAndInOrder() {
        val rnd = Random(7)
        repeat(300) {
            val alphabet = List(rnd.nextInt(1, 7)) { "l$it" }
            val a = List(rnd.nextInt(0, 30)) { alphabet.random(rnd) }
            val b = List(rnd.nextInt(0, 30)) { alphabet.random(rnd) }
            val rows = TextDiff.align(a, b)
            assertEquals(a, rows.mapNotNull { it.left })
            assertEquals(b, rows.mapNotNull { it.right })
            rows.forEach {
                when (it.kind) {
                    TextDiff.Kind.EQUAL -> assertEquals(it.left, it.right)
                    TextDiff.Kind.CHANGED -> assertTrue(it.left != it.right && it.left != null && it.right != null)
                    TextDiff.Kind.ADDED -> assertTrue(it.left == null && it.right != null)
                    TextDiff.Kind.REMOVED -> assertTrue(it.left != null && it.right == null)
                }
            }
            // номера строк идут подряд
            assertEquals(a.indices.map { it + 1 }, rows.filter { it.left != null }.map { it.oldLine })
            assertEquals(b.indices.map { it + 1 }, rows.filter { it.right != null }.map { it.newLine })
        }
    }

    @Test
    fun replacedLinesArePairedAndTheRestAddedOrRemoved() {
        val rows = TextDiff.align("a\nb\nc\nd\ne", "a\nB\nC\nX\nY\nZ\ne")
        assertEquals(
            listOf("EQUAL", "CHANGED", "CHANGED", "CHANGED", "ADDED", "ADDED", "EQUAL"),
            rows.map { it.kind.name },
        )
        val shrunk = TextDiff.align("a\nb\nc\nd", "a\nd")
        assertEquals(listOf("EQUAL", "REMOVED", "REMOVED", "EQUAL"), shrunk.map { it.kind.name })
    }

    @Test
    fun hunksGroupConsecutiveDifferences() {
        val rows = TextDiff.align("1\n2\n3\n4\n5\n6\n7", "1\nx\n3\n4\n5\ny\nz\n7")
        val hunks = TextDiff.hunks(rows)
        assertEquals(2, hunks.size)
        assertEquals(1 to 1, hunks[0].first to hunks[0].last)
        assertEquals(5, hunks[1].first)
        assertEquals(6, hunks[1].last)
        assertTrue(TextDiff.hunks(TextDiff.align("same\ntext", "same\ntext")).isEmpty())
    }

    @Test
    fun lineEndingsDoNotCreateDifferences() {
        assertTrue(TextDiff.hunks(TextDiff.align("a\r\nb\r\nc", "a\nb\nc")).isEmpty())
        assertTrue(TextDiff.align("", "").isEmpty())
        assertEquals(listOf("ADDED", "ADDED"), TextDiff.align("", "x\ny").map { it.kind.name })
        assertEquals(listOf("REMOVED"), TextDiff.align("x", "").map { it.kind.name })
    }

    @Test
    fun wordsMarkOnlyWhatChangedInsideALine() {
        val old = "x = BITNOT(a) + 1;"
        val new = "x = bin_not(coalesce(a, 0)) + 1;"
        val (l, r) = TextDiff.words(old, new)
        assertEquals(listOf("BITNOT"), l.map { old.substring(it) })
        assertTrue(r.any { new.substring(it).contains("bin_not") } && r.none { new.substring(it).contains("+ 1") })
        // одинаковые строки: нечего подсвечивать
        assertEquals(emptyList<IntRange>() to emptyList<IntRange>(), TextDiff.words("same line", "same line"))
    }

    @Test
    fun manyEditsFallBackToReplacingTheMiddle() {
        val a = List(4000) { "a$it" }
        val b = List(4000) { "b$it" }
        assertEquals(null, TextDiff.matches(a, b))
        val rows = TextDiff.align(a, b)
        assertEquals(4000, rows.size)
        assertTrue(rows.all { it.kind == TextDiff.Kind.CHANGED })
    }

    @Test
    fun largeTextWithSparseEditsIsFast() {
        val a = List(20000) { "line number $it with some text" }
        val b = a.toMutableList().also { it[100] = "changed"; it[10000] = "changed too"; it.removeAt(15000); it.add(19000, "inserted") }
        val started = System.nanoTime()
        val hunks = TextDiff.hunks(TextDiff.align(a, b))
        assertTrue((System.nanoTime() - started) / 1_000_000 < 2000)
        assertEquals(4, hunks.size)
    }
}
