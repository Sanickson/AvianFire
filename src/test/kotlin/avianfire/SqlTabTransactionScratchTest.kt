package avianfire

import javax.swing.JLabel
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Транзакции вкладки редактора запросов на живой базе, только чтение. Нужны `AVF_POOL_PATH` (путь к базе на сервере) и, если порт не 3050,
 * `AVF_POOL_PORT`; Gradle не перезапускает тест при смене переменных: `./gradlew cleanTest test`.
 */
class SqlTabTransactionScratchTest {
    private fun <T> onEdt(block: () -> T): T {
        var result: Result<T>? = null
        SwingUtilities.invokeAndWait { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private fun Db.count(sql: String): Int = connection.createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getInt(1) } }

    @Test
    fun cleanQueryClosesItsTransactionAndSeveralCommandsAreRefused() {
        val path = System.getenv("AVF_POOL_PATH") ?: return println("SqlTabTransactionScratchTest skipped")
        val port = (System.getenv("AVF_POOL_PORT") ?: "3050").toInt()
        val db = Db(ConnectionProfile(port = port, path = path, password = "masterkey", charset = "WIN1251"))
        try {
            val activeOthers = "select count(*) from mon\$transactions t where t.mon\$attachment_id <> current_connection " +
                "and t.mon\$attachment_id in (select a.mon\$attachment_id from mon\$attachments a where a.mon\$system_flag = 0)"
            val attachments = "select count(*) from mon\$attachments where mon\$system_flag = 0"
            val status = JLabel()
            val entry = DbEntry("t", path = path, port = port, charset = "WIN1251")
            val tab = onEdt { QueryTab(entry, { db }, { emptyList() }, { _, _ -> }, { }) }
            val baseTx = db.count(activeOthers)
            val baseAtt = db.count(attachments)

            fun runOne(target: SqlTab) {
                onEdt { target.editor.text = "select 1 from rdb\$database"; target.editor.select(0, 0); status.text = ""; target.run() }
                val deadline = System.currentTimeMillis() + 15_000
                while (System.currentTimeMillis() < deadline) {
                    Thread.sleep(100)
                    val text = onEdt { status.text }
                    if (text.isNotBlank() && text != t("sql.running")) break
                }
                Thread.sleep(300)
            }

            // несколько команд без выделения (весь текст) и в выделении: отказ, соединение не открывается
            onEdt {
                tab.editor.text = "select 1 from rdb\$database;\nselect 2 from rdb\$database;"
                tab.editor.select(0, 0)
                tab.run()
            }
            assertEquals(baseAtt, db.count(attachments), "весь текст из двух команд: отказ, новых соединений нет")
            onEdt { tab.editor.selectAll(); tab.run() }
            assertEquals(baseAtt, db.count(attachments), "выделение из двух команд: отказ")

            // одна команда: выполняется, транзакция закрыта
            runOne(tab)
            assertTrue(db.count(attachments) > baseAtt, "запрос выполнился: соединение вкладки открыто")
            assertFalse(onEdt { tab.hasOpenTransaction() })
            assertEquals(baseTx, db.count(activeOthers), "после запроса без изменений открытых транзакций не прибавилось")
            onEdt { tab.dispose() }

            // галочка «Закрывать транзакцию без изменений» выключена: транзакция остаётся открытой до «Коммит» или «Откат»
            SettingsStore.rememberCloseCleanTransaction(false)
            try {
                val manual = onEdt { QueryTab(entry, { db }, { emptyList() }, { _, _ -> }, { }) }
                runOne(manual)
                assertEquals(baseTx + 1, db.count(activeOthers), "ручной режим: транзакция осталась открытой")
                onEdt { manual.commit() }
                Thread.sleep(500)
                assertEquals(baseTx, db.count(activeOthers), "после «Коммит» открытых транзакций нет")
                onEdt { manual.dispose() }
            } finally {
                SettingsStore.rememberCloseCleanTransaction(true)
            }
        } finally {
            db.close()
        }
    }
}
