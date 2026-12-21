package avianfire

/**
 * Построчное сравнение двух текстов для показа в две колонки («было» и «станет»): [align] выравнивает строки парами, [words] внутри
 * изменённой строки находит изменившиеся слова. В основе алгоритм Myers (кратчайший скрипт правок за O((N + M)·D)); общие начало
 * и конец отбрасываются до него, а если правок слишком много ([MAX_EDITS]), середина показывается как полностью заменённая.
 */
object TextDiff {
    enum class Kind { EQUAL, CHANGED, ADDED, REMOVED }

    /** Строка выравнивания: слева строка старого текста (null: её нет), справа нового. [oldLine] и [newLine] номера строк с 1 (0: нет). */
    class Row(val left: String?, val right: String?, val kind: Kind, val oldLine: Int, val newLine: Int)

    /** Подряд идущие строки с различиями: [first]..[last] включительно по индексам [Row]. */
    class Hunk(val first: Int, val last: Int)

    const val MAX_EDITS = 3000

    fun lines(text: String): List<String> = if (text.isEmpty()) emptyList() else text.replace("\r\n", "\n").replace('\r', '\n').split('\n')

    /** Выравнивает строки: равные идут парой, на месте замены строки попарно (CHANGED), лишние справа ADDED, лишние слева REMOVED. */
    fun align(oldText: String, newText: String): List<Row> = align(lines(oldText), lines(newText))

    fun align(a: List<String>, b: List<String>): List<Row> {
        var start = 0
        while (start < a.size && start < b.size && a[start] == b[start]) start++
        var endA = a.size
        var endB = b.size
        while (endA > start && endB > start && a[endA - 1] == b[endB - 1]) { endA--; endB-- }
        val rows = ArrayList<Row>(maxOf(a.size, b.size))
        for (i in 0 until start) rows += Row(a[i], b[i], Kind.EQUAL, i + 1, i + 1)
        val midA = a.subList(start, endA)
        val midB = b.subList(start, endB)
        val matches = matches(midA, midB) ?: emptyList()
        var i = 0
        var j = 0
        fun gap(toI: Int, toJ: Int) {
            val dels = toI - i
            val ins = toJ - j
            val paired = minOf(dels, ins)
            for (k in 0 until paired) rows += Row(midA[i + k], midB[j + k], Kind.CHANGED, start + i + k + 1, start + j + k + 1)
            for (k in paired until dels) rows += Row(midA[i + k], null, Kind.REMOVED, start + i + k + 1, 0)
            for (k in paired until ins) rows += Row(null, midB[j + k], Kind.ADDED, 0, start + j + k + 1)
        }
        for ((mi, mj) in matches) {
            gap(mi, mj)
            rows += Row(midA[mi], midB[mj], Kind.EQUAL, start + mi + 1, start + mj + 1)
            i = mi + 1
            j = mj + 1
        }
        gap(midA.size, midB.size)
        for (k in 0 until a.size - endA) rows += Row(a[endA + k], b[endB + k], Kind.EQUAL, endA + k + 1, endB + k + 1)
        return rows
    }

    /** Места с различиями: подряд идущие строки, кроме [Kind.EQUAL]. */
    fun hunks(rows: List<Row>): List<Hunk> {
        val result = ArrayList<Hunk>()
        var from = -1
        rows.forEachIndexed { i, r ->
            if (r.kind != Kind.EQUAL) { if (from < 0) from = i }
            else if (from >= 0) { result += Hunk(from, i - 1); from = -1 }
        }
        if (from >= 0) result += Hunk(from, rows.size - 1)
        return result
    }

    /** Слова, изменившиеся внутри строки: диапазоны символов в старой и в новой строке (подряд идущие объединены). */
    fun words(oldLine: String, newLine: String): Pair<List<IntRange>, List<IntRange>> {
        val a = TOKEN.findAll(oldLine).toList()
        val b = TOKEN.findAll(newLine).toList()
        if (a.size > MAX_TOKENS || b.size > MAX_TOKENS) return listOf(oldLine.indices) to listOf(newLine.indices)
        val pairs = matches(a.map { it.value }, b.map { it.value }) ?: emptyList()
        fun changed(tokens: List<MatchResult>, kept: Set<Int>): List<IntRange> {
            val out = ArrayList<IntRange>()
            tokens.forEachIndexed { i, t ->
                if (i in kept) return@forEachIndexed
                val r = t.range
                if (out.isNotEmpty() && out.last().last + 1 == r.first) out[out.size - 1] = out.last().first..r.last else out += r
            }
            return out
        }
        return changed(a, pairs.mapTo(HashSet()) { it.first }) to changed(b, pairs.mapTo(HashSet()) { it.second })
    }

    private const val MAX_TOKENS = 2000
    private val TOKEN = Regex("\\w+|\\s+|[^\\w\\s]")

    /**
     * Пары индексов общих элементов `(в a, в b)` по возрастанию (наибольшая общая подпоследовательность); null, если правок больше [MAX_EDITS].
     * Элементы сравниваются через `equals`.
     */
    fun <T> matches(a: List<T>, b: List<T>): List<Pair<Int, Int>>? {
        val n = a.size
        val m = b.size
        if (n == 0 || m == 0) return emptyList()
        // элементы заменяются номерами: сравнение чисел быстрее сравнения строк
        val ids = HashMap<T, Int>()
        val x = IntArray(n) { ids.getOrPut(a[it]) { ids.size } }
        val y = IntArray(m) { ids.getOrPut(b[it]) { ids.size } }
        val limit = minOf(MAX_EDITS, n + m)
        val off = limit + 1
        val v = IntArray(2 * limit + 3)
        val trace = ArrayList<IntArray>()
        var found = -1
        search@ for (d in 0..limit) {
            trace += v.copyOfRange(off - d - 1, off + d + 2) // состояние перед шагом d, только диагонали -d-1..d+1
            var k = -d
            while (k <= d) {
                var px = if (k == -d || (k != d && v[off + k - 1] < v[off + k + 1])) v[off + k + 1] else v[off + k - 1] + 1
                var py = px - k
                while (px < n && py < m && x[px] == y[py]) { px++; py++ }
                v[off + k] = px
                if (px >= n && py >= m) { found = d; break@search }
                k += 2
            }
        }
        if (found < 0) return null
        val result = ArrayList<Pair<Int, Int>>()
        var cx = n
        var cy = m
        for (d in found downTo 0) {
            val vd = trace[d]
            val at = d + 1 // индекс диагонали k в срезе: k + d + 1
            val k = cx - cy
            val prevK = if (k == -d || (k != d && vd[at + k - 1] < vd[at + k + 1])) k + 1 else k - 1
            val prevX = vd[at + prevK]
            val prevY = prevX - prevK
            while (cx > prevX && cy > prevY) { cx--; cy--; result += cx to cy }
            if (d > 0) { cx = prevX; cy = prevY }
        }
        result.reverse()
        return result
    }
}
