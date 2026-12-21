package avianfire

/** Описание встроенной функции: подпись, пояснение и параметры. */
class FunctionDoc(val name: String, val signature: String, val text: String, val params: List<Pair<String, String>>)

/**
 * Описания встроенных функций Firebird для подсказки при наведении и автодополнения (ресурс `firebird/functions.tsv`, тексты на русском и английском;
 * версия, с которой функция есть, берётся из `reference.tsv`).
 */
object FunctionDocs {
    private const val RESOURCE = "/firebird/functions.tsv"

    private val docs: Map<String, FunctionDoc> by lazy {
        val text = FunctionDocs::class.java.getResourceAsStream(RESOURCE)?.bufferedReader(Charsets.UTF_8)?.readText().orEmpty()
        parse(text, I18n.lang)
    }

    fun parse(text: String, lang: String): Map<String, FunctionDoc> = text.lineSequence().filter { it.isNotBlank() && !it.startsWith("#") }.mapNotNull { line ->
        val c = line.split('\t')
        if (c.size < 4) return@mapNotNull null
        val parts = (if (lang == "en") c[3] else c[2]).split('¶')
        val params = parts.drop(1).map { p -> p.substringBefore(" — ") to p.substringAfter(" — ", "") }
        c[0].uppercase() to FunctionDoc(c[0].uppercase(), c[1], parts.first(), params)
    }.toMap()

    fun find(name: String): FunctionDoc? = docs[name.uppercase()]

    /** Версия, с которой функция есть (по справочнику слов); null, если она есть с 2.5 или слова нет в справочнике. */
    fun since(name: String): FbVersion? =
        FirebirdReference.entries.filter { it.name.equals(name, ignoreCase = true) && it.kind != WordKind.WORD }.minOfOrNull { it.since }?.takeIf { it > FbVersion.V2_5 }

    /** Текст подсказки в HTML: подпись, пояснение, параметры и, если функции нет в версии сервера [version], предупреждение. */
    fun html(doc: FunctionDoc, version: FbVersion = FbVersion.LATEST): String {
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val sb = StringBuilder("<html><body style='width:380px'>").append(doc.signature.split(Regex("\\s{2,}(?:или|or)\\s{2,}")).joinToString("<br>") { "<b>" + esc(it.trim()) + "</b>" }).append("<br>").append(esc(doc.text))
        if (doc.params.isNotEmpty()) {
            sb.append("<br><br>")
            doc.params.forEach { (n, d) -> sb.append("<b>").append(esc(n)).append("</b>").append(if (d.isEmpty()) "" else " — " + esc(d)).append("<br>") }
        }
        val since = since(doc.name)
        if (since != null) {
            sb.append("<br><i>").append(t(if (version < since) "func.doc.unavailable" else "func.doc.since", since.label)).append("</i>")
        }
        return sb.append("</body></html>").toString()
    }
}
