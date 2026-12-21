package avianfire

/**
 * Перенос строк в тексте объектов и скриптах базы. У каждой базы свой ([DbEntry.lineEnding]): им формируется DDL, по нему
 * объекты записываются в базу и в лог изменений (лог потом вливают в другую базу, и перенос там не должен меняться).
 */
enum class LineEnding(val text: String, val titleKey: String) {
    CRLF("\r\n", "line.crlf"),
    LF("\n", "line.lf");

    /** Приводит все переносы текста (`\r\n`, одиночные `\r` и `\n`) к этому. */
    fun apply(s: String): String {
        if (this == LF && '\r' !in s) return s
        val unified = unify(s)
        return if (this == LF) unified else unified.replace("\n", "\r\n")
    }

    companion object {
        /** Все переносы к `\n`: для сравнения текстов, где перенос не считается отличием. */
        fun unify(s: String): String = if ('\r' !in s) s else s.replace(doubledCr, "\n").replace('\r', '\n')

        /** `\r\n`, а также `\r\r\n` (так выглядит текст, к которому перенос `\r\n` применили дважды): это один перенос, а не два. */
        private val doubledCr = Regex("\r+\n")

        /** Значение в настройках базы, когда перенос выбирается по кодировке подключения. */
        const val AUTO = "AUTO"

        /** Явно заданный перенос; null для [AUTO] и неизвестных значений. */
        fun of(name: String?): LineEnding? = values().firstOrNull { it.name == name }

        /**
         * Перенос по кодировке подключения: в UTF-8 это Unix (LF), в остальных (WIN1251, DOS866 и т. д., то есть базы, с которыми
         * работают из Windows и IBExpert) Windows (CRLF).
         */
        fun forCharset(charset: String?): LineEnding =
            if (charset?.uppercase()?.replace("-", "")?.replace("_", "") == "UTF8") LF else CRLF
    }
}

/** Перенос строк этой базы: заданный явно или, пока выбрано «авто», по кодировке подключения. */
val DbEntry.ending: LineEnding get() = LineEnding.of(lineEnding) ?: LineEnding.forCharset(charset)
