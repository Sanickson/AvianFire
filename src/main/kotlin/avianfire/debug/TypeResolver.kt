package avianfire.debug

import avianfire.Metadata

/** Приводит объявленный тип переменной к типу, годному для `CAST`: раскрывает `TYPE OF COLUMN` и `TYPE OF домен`, убирает `NOT NULL`. */
class TypeResolver(private val m: Metadata) {
    private val cache = HashMap<String, String>()
    private val typeOfColumn = Regex("^TYPE\\s+OF\\s+COLUMN\\s+(\"[^\"]+\"|[\\p{L}\\p{N}_$]+)\\s*\\.\\s*(\"[^\"]+\"|[\\p{L}\\p{N}_$]+)$", RegexOption.IGNORE_CASE)
    private val typeOfDomain = Regex("^TYPE\\s+OF\\s+(\"[^\"]+\"|[\\p{L}\\p{N}_$]+)$", RegexOption.IGNORE_CASE)
    private val notNull = Regex("\\s+NOT\\s+NULL\\s*$", RegexOption.IGNORE_CASE)
    private val segment = Regex("\\s+SEGMENT\\s+SIZE\\s+\\d+", RegexOption.IGNORE_CASE)
    private var domains: Map<String, String>? = null

    fun resolve(type: String): String = cache.getOrPut(type) { compute(type.trim().replace(notNull, "")) }

    private fun compute(t: String): String {
        typeOfColumn.find(t)?.let { m ->
            val table = normalizeName(m.groupValues[1])
            val column = normalizeName(m.groupValues[2])
            val info = this.m.columns(table).firstOrNull { it.name == column } ?: return t
            return info.typeText.replace(segment, "")
        }
        typeOfDomain.find(t)?.let { m ->
            val name = normalizeName(m.groupValues[1])
            val all = domains ?: this.m.allDomains().associate { it.name to it.typeText }.also { domains = it }
            return (all[name] ?: return t).replace(segment, "")
        }
        return t.replace(segment, "")
    }
}
