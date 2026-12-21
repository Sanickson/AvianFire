package avianfire.debug

import avianfire.ScriptParser
import java.sql.Connection
import java.sql.DriverManager

/**
 * Пустая временная база для сверки с сервером: адрес JDBC в `AVF_SCRATCH_URL` (например
 * `jdbc:firebirdsql://localhost:3050//tmp/avf_scratch.fdb?encoding=WIN1251`), пользователь и пароль в `AVF_SCRATCH_USER` и
 * `AVF_SCRATCH_PASSWORD` (по умолчанию SYSDBA/masterkey). Схема из `debug/interpreter-scratch.sql` накатывается при первом запуске.
 * Без переменной тесты, которые её используют, пропускаются.
 */
object ScratchDb {
    /** Подключение приложения к той же базе (для проверок, которым нужен [Db]: независимые и внешние соединения). */
    fun db(): avianfire.Db? {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return null
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        return avianfire.Db(avianfire.ConnectionProfile(path = path, user = System.getenv("AVF_SCRATCH_USER") ?: "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
    }

    fun connect(): Connection? {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return null
        val c = DriverManager.getConnection(url, System.getenv("AVF_SCRATCH_USER") ?: "SYSDBA", System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey")
        c.autoCommit = true
        val exists = c.createStatement().use { st -> st.executeQuery("select count(*) from rdb\$relations where rdb\$relation_name = 'T'").use { rs -> rs.next() && rs.getInt(1) > 0 } }
        if (!exists) {
            val script = ScratchDb::class.java.getResource("/debug/interpreter-scratch.sql")!!.readText()
            for (s in ScriptParser.parse(script)) {
                val text = s.text.trim()
                if (text.isEmpty() || text.startsWith("commit", true) || text.startsWith("set term", true)) continue
                c.createStatement().use { st -> st.execute(text) }
            }
        }
        c.autoCommit = false
        return c
    }
}
