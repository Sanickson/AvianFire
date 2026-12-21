package avianfire.debug

import avianfire.ConnectionProfile
import avianfire.Db
import avianfire.DbEntry
import avianfire.EditorHost
import avianfire.MonitorTab
import java.sql.DriverManager
import javax.swing.JLabel
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Вкладка «Монитор»: транзакции с пользователем, процессом, возрастом; завершение соединения транзакции (см. [ScratchDb]). */
class MonitorScratchTest {
    private fun waitFor(what: String, check: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < end) {
            var ok = false
            SwingUtilities.invokeAndWait { ok = check() }
            if (ok) return
            Thread.sleep(100)
        }
        throw AssertionError("timeout: $what")
    }

    @Test
    fun transactionsShowOwnerAndConnectionCanBeEnded() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("MonitorScratchTest skipped: no AVF_SCRATCH_URL")
        if (java.awt.GraphicsEnvironment.isHeadless()) return println("MonitorScratchTest skipped: headless")
        ScratchDb.connect()?.close()
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        val db = Db(ConnectionProfile(path = path, user = "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
        val other = DriverManager.getConnection(url, "SYSDBA", System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey")
        other.autoCommit = false
        try {
            fun one(sql: String) = other.createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getLong(1) } }
            val transaction = one("select current_transaction from rdb\$database")
            val attachment = one("select current_connection from rdb\$database")
            val host = EditorHost(
                entry = DbEntry("scratch", path = path, charset = "WIN1251"), dbProvider = { db }, objectsProvider = { null }, hint = {}, openObject = { _, _ -> },
                openSql = {}, openDebugger = { _, _ -> }, openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
            )
            var tab: MonitorTab? = null
            SwingUtilities.invokeAndWait { tab = MonitorTab(host) }
            val m = tab!!
            fun row() = m.transactionRows().firstOrNull { it[0] == transaction.toString() }
            waitFor("transaction listed") { row() != null }
            val r = row()!!
            assertEquals(attachment.toString(), r[1])
            assertEquals("SYSDBA", r[2])
            assertTrue((r[7] as String).isNotEmpty() && (r[8] as String).isNotEmpty(), r.toString())
            assertEquals(0, r[10])
            // запросы тоже показывают, чей запрос: сам запрос монитора активен и принадлежит SYSDBA
            waitFor("statements listed") { m.statementRows().isNotEmpty() }
            assertEquals("SYSDBA", m.statementRows().first()[2])

            SwingUtilities.invokeAndWait { m.deleteAttachment(attachment) }
            val end = System.currentTimeMillis() + 15_000
            var gone = false
            while (!gone && System.currentTimeMillis() < end) {
                SwingUtilities.invokeAndWait { m.reload() }
                Thread.sleep(500)
                SwingUtilities.invokeAndWait { gone = row() == null }
            }
            assertTrue(gone, "transaction must disappear after its attachment is deleted")
            var failed = false
            try { one("select 1 from rdb\$database") } catch (e: java.sql.SQLException) { failed = true }
            assertTrue(failed, "disconnected connection must fail")
            SwingUtilities.invokeAndWait { m.dispose() }
        } finally {
            runCatching { other.close() }
            db.close()
        }
    }
}
