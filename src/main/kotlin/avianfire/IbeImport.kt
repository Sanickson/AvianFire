package avianfire

import java.nio.charset.Charset

/**
 * Перенос настроек из «User Database» IBExpert: обычная база Firebird со своими таблицами. Читаются `DATABASES` (реестр баз с папками:
 * `REC_TYPE` 0 база, 1 папка; свойства текстом `Ключ=Значение` в `PROPS`) и `KEYBOARD_TEMPLATES` (клавиатурные шаблоны). Пароли IBExpert хранит
 * в зашифрованном виде, они не переносятся. Текст в базе лежит в кодовой странице компьютера с IBExpert, поэтому читается байтами и
 * разбирается в заданной кодировке.
 */
class IbeData(val registry: List<Entry>, val templates: List<Template>)

object IbeImport {
    /** Строка таблицы `DATABASES`. */
    class Row(val id: Long, val parent: Long, val isFolder: Boolean, val order: Int, val props: String)

    fun read(profile: ConnectionProfile, textCharset: Charset): IbeData {
        val rows = ArrayList<Row>()
        val templates = ArrayList<Template>()
        Engines.byId(profile.engine).connect(profile).use { c ->
            c.createStatement().use { st ->
                st.executeQuery("select id, parent_id, rec_type, db_order, props from databases").use { rs ->
                    while (rs.next()) rows += Row(rs.getLong(1), rs.getLong(2), rs.getInt(3) == 1, rs.getInt(4), rs.getBytes(5)?.toString(textCharset).orEmpty())
                }
            }
            c.createStatement().use { st ->
                st.executeQuery("select template, extension, is_active from keyboard_templates order by id").use { rs ->
                    while (rs.next()) {
                        val name = rs.getBytes(1)?.toString(textCharset)?.trim().orEmpty()
                        if (name.isNotEmpty()) templates += Template(name, normalizeNewlines(rs.getBytes(2)?.toString(textCharset).orEmpty()), rs.getInt(3) != 0)
                    }
                }
            }
        }
        return IbeData(buildTree(rows), templates)
    }

    /**
     * Чтение файла `IBEXPERT.UDB` без сервера ([OdsReader]). Столбцы идут в порядке создания таблиц IBExpert: `DATABASES` (ID, PARENT_ID,
     * REC_TYPE, DB_ORDER, PROPS), `KEYBOARD_TEMPLATES` (ID, TEMPLATE, EXTENSION, IS_ACTIVE); если типы столбцов другие, файл не принимается.
     */
    fun readFile(file: java.nio.file.Path, textCharset: Charset): IbeData {
        if (java.nio.file.Files.size(file) > MAX_UDB_BYTES) throw OdsException(t("ods.tooBig"))
        val ods = OdsReader(java.nio.file.Files.readAllBytes(file))
        fun text(v: Any?): String = when (v) {
            is ByteArray -> v.toString(textCharset)
            is BlobId -> ods.blob(v).toString(textCharset)
            else -> ""
        }
        fun number(v: Any?): Long = (v as? Long) ?: throw OdsException(t("ods.layout"))
        val databases = ods.rows("DATABASES").map { r ->
            if (r.size < 5 || r[4] !is BlobId && r[4] != null) throw OdsException(t("ods.layout"))
            Row(number(r[0]), number(r[1]), number(r[2]) == 1L, number(r[3]).toInt(), text(r[4]))
        }
        val templates = ods.rows("KEYBOARD_TEMPLATES").map { r ->
            if (r.size < 4) throw OdsException(t("ods.layout"))
            Triple(number(r[0]), text(r[1]).trim(), r)
        }.sortedBy { it.first }.mapNotNull { (_, name, r) ->
            if (name.isEmpty()) null else Template(name, normalizeNewlines(text(r[2])), number(r[3]) != 0L)
        }
        return IbeData(buildTree(databases), templates)
    }

    /** Где обычно лежит `IBEXPERT.UDB`: Windows (`%APPDATA%`), а также внутри «бутылок» CrossOver и префиксов Wine (macOS, Linux). */
    fun defaultFiles(): List<java.nio.file.Path> {
        val found = ArrayList<java.nio.file.Path>()
        fun tail(root: java.nio.file.Path) = root.resolve("HK-Software").resolve("IBExpert").resolve("IBEXPERT.UDB")
        System.getenv("APPDATA")?.takeIf { it.isNotBlank() }?.let { found.add(tail(java.nio.file.Paths.get(it))) }
        val home = java.nio.file.Paths.get(System.getProperty("user.home"))
        fun users(driveC: java.nio.file.Path) {
            val users = driveC.resolve("users")
            if (!java.nio.file.Files.isDirectory(users)) return
            java.nio.file.Files.list(users).use { list -> list.forEach { found.add(tail(it.resolve("AppData").resolve("Roaming"))) } }
        }
        val bottles = home.resolve("Library").resolve("Application Support").resolve("CrossOver").resolve("Bottles")
        if (java.nio.file.Files.isDirectory(bottles)) java.nio.file.Files.list(bottles).use { list -> list.forEach { users(it.resolve("drive_c")) } }
        users(home.resolve(".wine").resolve("drive_c"))
        return found.filter { java.nio.file.Files.isRegularFile(it) }.distinct()
    }

    private const val MAX_UDB_BYTES = 512L * 1024 * 1024

    /** Кодировки из списка подключения (названия Firebird) в кодировки Java; null, если название неизвестно. */
    fun charsetOf(firebirdName: String): Charset? {
        val name = when (val n = firebirdName.trim().uppercase()) {
            "WIN1251" -> "windows-1251"
            "WIN1252" -> "windows-1252"
            "UTF8", "UNICODE_FSS" -> "UTF-8"
            "DOS866" -> "IBM866"
            "KOI8R" -> "KOI8-R"
            "ISO8859_1" -> "ISO-8859-1"
            else -> n
        }
        return runCatching { Charset.forName(name) }.getOrNull()
    }

    private fun normalizeNewlines(s: String) = s.replace("\r\n", "\n").replace('\r', '\n')

    /** Свойства `Ключ=Значение`, по строке на свойство; значение может быть пустым, после первого `=` остальное его часть. */
    fun parseProps(text: String): Map<String, String> =
        text.lineSequence().mapNotNull { line ->
            val i = line.indexOf('=')
            if (i <= 0) null else line.substring(0, i).trim() to line.substring(i + 1).trim()
        }.toMap()

    /** `127.0.0.1/3055`, `host:3051`, `host` или пусто (локальная): сервер и порт. */
    fun parseServer(text: String): Pair<String, Int> {
        val s = text.trim()
        if (s.isEmpty()) return "localhost" to 3050
        val slash = s.lastIndexOf('/')
        if (slash > 0) return s.substring(0, slash) to (s.substring(slash + 1).toIntOrNull() ?: 3050)
        val colon = s.lastIndexOf(':')
        if (colon > 0 && s.count { it == ':' } == 1) return s.substring(0, colon) to (s.substring(colon + 1).toIntOrNull() ?: 3050)
        return s to 3050
    }

    fun toEntry(props: Map<String, String>): DbEntry {
        val (host, port) = parseServer(props["SrvName"].orEmpty())
        val path = props["DBName"].orEmpty()
        return DbEntry(
            name = props["Alias"]?.takeIf { it.isNotBlank() } ?: path,
            host = host, port = port, path = path,
            user = props["UserName"]?.takeIf { it.isNotBlank() } ?: "SYSDBA",
            charset = props["Charset"]?.takeIf { it.isNotBlank() } ?: "NONE",
            txData = TxMode.NEW, txScript = TxMode.NEW,
        )
    }

    /** Дерево реестра из плоских строк; порядок как в IBExpert (`DB_ORDER`), строки с неизвестным родителем идут в корень. */
    fun buildTree(rows: List<Row>): List<Entry> {
        val ids = rows.map { it.id }.toSet()
        val byParent = rows.groupBy { if (it.parent in ids && it.parent != 0L) it.parent else 0L }
        fun children(parent: Long): List<Entry> = byParent[parent].orEmpty().sortedBy { it.order }.map { r ->
            val props = parseProps(r.props)
            if (r.isFolder) FolderEntry(props["FolderCaption"]?.takeIf { it.isNotBlank() } ?: "?", children(r.id).toMutableList(), expanded = false)
            else toEntry(props)
        }
        return children(0L)
    }

    /** База уже есть в реестре: тот же сервер, порт, путь (регистр и вид косой черты не важны) и пользователь. */
    fun sameDatabase(a: DbEntry, b: DbEntry): Boolean {
        fun norm(p: String) = p.replace('\\', '/').lowercase()
        return Servers.hostOf(a).equals(Servers.hostOf(b), true) && Servers.portOf(a) == Servers.portOf(b) && norm(a.path) == norm(b.path) && a.user.equals(b.user, true)
    }
}
