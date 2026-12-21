package avianfire

import java.io.File
import java.nio.charset.Charset
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Лог изменений объектов базы: воспроизводимый SQL-скрипт в формате проектных миграций
 * (`SET TERM ^ ;` вокруг процедур и триггеров, `COMMIT;` после каждой записи, CRLF).
 * Пишется только после успешного выполнения. Файл потом вручную переименовывается в миграцию.
 */
object ChangeLog {
    private val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val ddlStart = Regex("^(create|alter|drop|recreate|comment|grant|revoke|set\\s+generator|set\\s+statistics|declare\\s+external)\\b", RegexOption.IGNORE_CASE)
    private val needsTerm = Regex(
        "^(create\\s+(or\\s+alter\\s+)?|alter\\s+|recreate\\s+)(procedure|function|trigger|package)\\b|^execute\\s+block\\b|^create\\s+or\\s+alter\\s+package\\b",
        RegexOption.IGNORE_CASE,
    )
    private val leadingNoise = Regex("^(?:\\s+|--[^\\n]*|/\\*.*?\\*/)+", RegexOption.DOT_MATCHES_ALL)

    /** Оператор меняет схему (а не данные). */
    private val passwordWord = Regex("\\bpassword\\b", RegexOption.IGNORE_CASE)
    private val userDdl = Regex("^(create|alter|drop)\\s+(or\\s+alter\\s+|current\\s+)?user\\b", RegexOption.IGNORE_CASE)

    /** Оператор меняет схему. Операторы с паролями (CREATE/ALTER USER) в лог не попадают. */
    fun isDdl(statement: String): Boolean {
        val head = statement.replaceFirst(leadingNoise, "")
        if (passwordWord.containsMatchIn(statement) || userDdl.containsMatchIn(head)) return false
        return ddlStart.containsMatchIn(head)
    }

    /** Пользователь ОС и компьютер: кто записал изменение (имя компьютера узнаётся один раз, оно может долго искаться). */
    private val osUser: String by lazy {
        val host = System.getenv("COMPUTERNAME") ?: System.getenv("HOSTNAME") ?: runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrNull()
        System.getProperty("user.name").orEmpty() + (if (host.isNullOrBlank()) "" else "@$host")
    }

    /**
     * Строки-комментарии перед записью по настройкам базы [entry]: `-- дата время пользователь@база`, при желании `-- Server: …`
     * (сервер, путь и версия Firebird) и `-- OS: пользователь@компьютер`. [serverVersion] даёт сам сервер (пусто: не пишется).
     */
    fun headerLines(entry: DbEntry, serverVersion: String = "", now: LocalDateTime = LocalDateTime.now(), os: String = osUser): List<String> {
        val lines = ArrayList<String>()
        val first = listOfNotNull(
            if (entry.logStamp) now.format(stamp) else null,
            if (entry.logUserDb) entry.user + "@" + entry.name else null,
        )
        if (first.isNotEmpty()) lines += "-- " + first.joinToString(" ")
        if (entry.logServer) lines += "-- Server: ${entry.address}/${entry.path}" + if (serverVersion.isNotBlank()) ", $serverVersion" else ""
        if (entry.logOs && os.isNotBlank()) lines += "-- OS: $os"
        return lines
    }

    /** Строка о кодировке в начале нового файла лога. */
    fun fileHeaderLine(entry: DbEntry): String =
        "-- AvianFire change log. Charset: ${entry.logCharset}. Replay with the same connection charset.${entry.ending.text}"

    /** Пример лога из двух записей по настройкам [entry] (окно параметров записи): так выглядит файл при текущих галочках. */
    fun preview(entry: DbEntry, serverVersion: String, now: LocalDateTime = LocalDateTime.now()): String {
        fun record(statement: String, at: LocalDateTime) =
            format(listOf(statement), headerLines(entry, serverVersion, at), commit = entry.logCommit, ending = entry.ending)
        return (if (entry.logFileHeader) fileHeaderLine(entry) else "") +
            record("create domain d as integer", now) + record("alter table t add c integer", now.plusMinutes(5))
    }

    fun format(statements: List<String>, header: List<String>, commit: Boolean = false, ending: LineEnding = LineEnding.CRLF): String {
        val sb = StringBuilder()
        sb.append('\n')
        header.forEach { sb.append(it).append('\n') }
        for (raw in statements) {
            val st = raw.trim().removeSuffix(";").trimEnd()
            if (st.isEmpty()) continue
            if (needsTerm.containsMatchIn(st.replaceFirst(leadingNoise, ""))) {
                sb.append("SET TERM ^ ;\n").append(st).append("^\nSET TERM ; ^\n")
            } else {
                sb.append(st).append(";\n")
            }
        }
        if (commit) sb.append("COMMIT;\n")
        return ending.apply(sb.toString())
    }

    /** Дописывает запись в файл лога базы. Возвращает текст ошибки или null. */
    fun record(entry: DbEntry, statements: List<String>, db: Db? = null): String? {
        val path = entry.logPath?.takeIf { it.isNotBlank() } ?: return null
        val ddl = statements.filter { isDdl(it) }
        if (ddl.isEmpty()) return null
        return try {
            val file = File(path)
            val charset = Charset.forName(entry.logCharset)
            val isNew = !file.exists() || file.length() == 0L
            file.parentFile?.mkdirs()
            val fileHeader = if (isNew && entry.logFileHeader) fileHeaderLine(entry) else ""
            val text = fileHeader + format(ddl, headerLines(entry, db?.serverVersionText.orEmpty()), commit = entry.logCommit, ending = entry.ending)
            val encoder = charset.newEncoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            val bytes = try {
                val buf = encoder.encode(java.nio.CharBuffer.wrap(text))
                ByteArray(buf.remaining()).also { buf.get(it) }
            } catch (e: java.nio.charset.CharacterCodingException) {
                return "${entry.logCharset}: ${e.message}"
            }
            file.appendBytes(bytes)
            null
        } catch (e: Exception) {
            e.message ?: e.toString()
        }
    }
}
