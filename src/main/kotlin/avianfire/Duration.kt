package avianfire

/** Длительность для показа человеку без потери точности: `1507274 ms` → `25 мин 07 с 274 мс`; до секунды остаются миллисекунды. */
object Duration {
    fun format(ms: Double): String {
        val unit = t("unit.ms")
        if (ms < 10) return "%.1f %s".format(ms, unit)
        if (ms < 1000) return "%.0f %s".format(ms, unit)
        val total = Math.round(ms)
        val h = total / 3_600_000
        val m = total % 3_600_000 / 60_000
        val s = total % 60_000 / 1000
        val rest = total % 1000
        // все уровни от старшего значащего до миллисекунд, нули тоже: так видно разряды
        val parts = ArrayList<String>()
        if (h > 0) parts += "$h ${t("unit.h")}"
        if (h > 0 || m > 0) parts += (if (h > 0) "%02d" else "%d").format(m) + " " + t("unit.min")
        parts += (if (h > 0 || m > 0) "%02d" else "%d").format(s) + " " + t("unit.s")
        parts += "%03d".format(rest) + " " + unit
        return parts.joinToString(" ")
    }
}
