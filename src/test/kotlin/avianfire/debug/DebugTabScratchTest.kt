package avianfire.debug

import avianfire.ConnectionProfile
import avianfire.Db
import avianfire.DbEntry
import avianfire.DebugCommand
import avianfire.DebugTab
import avianfire.EditorHost
import javax.swing.JLabel
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Сценарий работы с вкладкой отладки на временной базе (см. [ScratchDb]): запуск, шаг внутрь, шаг из, продолжить. */
class DebugTabScratchTest {
    private fun waitFor(what: String, tab: DebugTab, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < end) {
            var ok = false
            SwingUtilities.invokeAndWait { ok = condition() }
            if (ok) return
            Thread.sleep(50)
        }
        var state = ""
        SwingUtilities.invokeAndWait { state = tab.stateName + " log=" + tab.logText }
        throw AssertionError("timeout waiting for $what; state=$state")
    }

    /** Форма входных параметров занимает вкладку, а не модальное окно: клавиши заблокированы, кнопка «Запустить» стартует отладку. */
    @Test
    fun parametersFormCoversTheTabAndBlocksKeys() = withScratchHost { host ->
        var tab: DebugTab? = null
        SwingUtilities.invokeAndWait { tab = DebugTab(host, "P_CALL") }
        val t = tab!!
        waitFor("idle", t) { t.stateName == "IDLE" }
        fun button(c: java.awt.Container, text: String): javax.swing.JButton? = c.components.firstNotNullOfOrNull {
            (it as? javax.swing.JButton)?.takeIf { b -> b.text == text } ?: (it as? java.awt.Container)?.let { n -> button(n, text) }
        }
        SwingUtilities.invokeAndWait { t.onDebug(DebugCommand.INTO) }
        var open = false
        SwingUtilities.invokeAndWait { open = t.paramsOpenForTest }
        assertTrue(open, "форма должна открыться на вкладке")
        // клавиши отладки пока форма открыта не действуют: состояние не меняется
        SwingUtilities.invokeAndWait { t.onDebug(DebugCommand.INTO); t.onRun() }
        var state = ""
        SwingUtilities.invokeAndWait { state = t.stateName }
        assertEquals("IDLE", state)
        // отмена возвращает вкладку
        SwingUtilities.invokeAndWait { t.cancelParamsForTest(); open = t.paramsOpenForTest }
        assertTrue(!open)
        // повторное открытие и запуск кнопкой
        SwingUtilities.invokeAndWait { t.onDebug(DebugCommand.INTO) }
        SwingUtilities.invokeAndWait { button(t, "Запустить")!!.doClick() }
        waitFor("pause after form", t) { t.stateName == "PAUSED" }
        SwingUtilities.invokeAndWait { open = t.paramsOpenForTest }
        assertTrue(!open)
    }

    @Test
    fun runStepIntoOutAndContinue() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("DebugTabScratchTest skipped: no AVF_SCRATCH_URL")
        ScratchDb.connect()?.close()
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        val entry = DbEntry("scratch", path = path, charset = "WIN1251")
        val db = Db(ConnectionProfile(path = path, user = System.getenv("AVF_SCRATCH_USER") ?: "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
        try {
            val host = EditorHost(
                entry = entry, dbProvider = { db }, objectsProvider = { null }, hint = {}, openObject = { _, _ -> }, openSql = {}, openDebugger = { _, _ -> },
                openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
            )
            var tab: DebugTab? = null
            SwingUtilities.invokeAndWait { tab = DebugTab(host, "P_CALL") }
            val t = tab!!
            waitFor("idle", t) { t.stateName == "IDLE" }
            SwingUtilities.invokeAndWait { t.presetParameters(listOf("3")); t.onDebug(DebugCommand.INTO) }
            waitFor("first pause", t) { t.stateName == "PAUSED" }
            var depth = 0
            SwingUtilities.invokeAndWait { depth = t.stackDepth }
            assertEquals(1, depth)

            SwingUtilities.invokeAndWait { t.onDebug(DebugCommand.INTO) }
            waitFor("pause inside P_INNER", t) { t.stateName == "PAUSED" && t.stackDepth == 2 }
            var a: String? = null
            SwingUtilities.invokeAndWait { a = t.variable("A") }
            assertEquals("3", a)
            // во вложенной процедуре «Результат» относится к ней: её выходные параметры, а не параметры вызывающей
            var columns = emptyList<String>()
            var label = ""
            SwingUtilities.invokeAndWait { columns = t.resultColumnNames; label = t.resultLabelText }
            assertEquals(listOf("R", "TXT"), columns)
            assertTrue(label.contains("P_INNER"), label)

            SwingUtilities.invokeAndWait { t.onRun() }
            waitFor("back in P_CALL", t) { t.stateName == "PAUSED" && t.stackDepth == 1 }
            SwingUtilities.invokeAndWait { columns = t.resultColumnNames }
            assertEquals(listOf("R1", "R2", "T1"), columns)

            SwingUtilities.invokeAndWait { t.onRun() }
            waitFor("finish", t) { t.stateName == "IDLE" }
            var rows = 0
            var log = ""
            SwingUtilities.invokeAndWait { rows = t.resultRowCount; log = t.logText }
            assertEquals(1, rows, log)
            assertTrue(!t.hasPendingChanges(), "transaction must be rolled back at the end")
            SwingUtilities.invokeAndWait { t.dispose() }
        } finally {
            db.close()
        }
    }

    @Test
    fun editorReturnsToDebuggedProcedureAfterFinish() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("DebugTabScratchTest skipped: no AVF_SCRATCH_URL")
        ScratchDb.connect()?.close()
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        val entry = DbEntry("scratch", path = path, charset = "WIN1251")
        val db = Db(ConnectionProfile(path = path, user = System.getenv("AVF_SCRATCH_USER") ?: "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
        try {
            val host = EditorHost(
                entry = entry, dbProvider = { db }, objectsProvider = { null }, hint = {}, openObject = { _, _ -> }, openSql = {}, openDebugger = { _, _ -> },
                openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
            )
            var tab: DebugTab? = null
            SwingUtilities.invokeAndWait { tab = DebugTab(host, "P_CALL") }
            val t = tab!!
            waitFor("idle", t) { t.stateName == "IDLE" }
            SwingUtilities.invokeAndWait { t.presetParameters(listOf("3")); t.onDebug(DebugCommand.INTO) }
            waitFor("first pause", t) { t.stateName == "PAUSED" }
            SwingUtilities.invokeAndWait { t.onDebug(DebugCommand.INTO) }
            waitFor("pause inside P_INNER", t) { t.stateName == "PAUSED" && t.stackDepth == 2 }
            var shown: String? = null
            SwingUtilities.invokeAndWait { shown = t.shownProcedure }
            assertEquals("P_INNER", shown)
            // F9 из вызванной процедуры без точек останова выполняет её до конца и возвращает в вызывающую
            SwingUtilities.invokeAndWait { t.onRun() }
            waitFor("back in P_CALL", t) { t.stateName == "PAUSED" && t.stackDepth == 1 }
            SwingUtilities.invokeAndWait { shown = t.shownProcedure }
            assertEquals("P_CALL", shown)
            // F9 из верхней процедуры выполняет всё до конца: редактор показывает её же
            SwingUtilities.invokeAndWait { t.onRun() }
            waitFor("finish", t) { t.stateName == "IDLE" }
            SwingUtilities.invokeAndWait { shown = t.shownProcedure }
            assertEquals("P_CALL", shown)
            SwingUtilities.invokeAndWait { t.dispose() }
        } finally {
            db.close()
        }
    }

    @Test
    fun queryTextIsRememberedPerFrame() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("DebugTabScratchTest skipped: no AVF_SCRATCH_URL")
        ScratchDb.connect()?.close()
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        val entry = DbEntry("scratch", path = path, charset = "WIN1251")
        val db = Db(ConnectionProfile(path = path, user = System.getenv("AVF_SCRATCH_USER") ?: "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
        try {
            val host = EditorHost(
                entry = entry, dbProvider = { db }, objectsProvider = { null }, hint = {}, openObject = { _, _ -> }, openSql = {}, openDebugger = { _, _ -> },
                openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
            )
            var tab: DebugTab? = null
            SwingUtilities.invokeAndWait { tab = DebugTab(host, "P_CALL") }
            val t = tab!!
            waitFor("idle", t) { t.stateName == "IDLE" }
            SwingUtilities.invokeAndWait { t.presetParameters(listOf("3")); t.onDebug(DebugCommand.INTO) }
            waitFor("first pause", t) { t.stateName == "PAUSED" }

            // в первой процедуре выполняем запрос
            SwingUtilities.invokeAndWait { t.queryText = "select 1 from rdb\$database"; t.runQueryNow() }
            waitFor("first query result", t) { t.queryRowCount == 1 }

            // заходим во вторую: там ничего не выполняли, поэтому остаётся запрос из первой
            SwingUtilities.invokeAndWait { t.onDebug(DebugCommand.INTO) }
            waitFor("inside P_INNER", t) { t.stateName == "PAUSED" && t.stackDepth == 2 }
            var text = ""
            SwingUtilities.invokeAndWait { text = t.queryText }
            assertEquals("select 1 from rdb\$database", text)

            // во второй выполняем свой запрос
            SwingUtilities.invokeAndWait { t.queryText = "select 2 from rdb\$database"; t.runQueryNow() }
            waitFor("second query result", t) { t.queryRowCount == 1 && t.queryText.contains("2") }

            // выбор кадра первой процедуры в стеке возвращает её запрос, возврат во вторую (кадр 0) тоже
            SwingUtilities.invokeAndWait { t.selectFrame(1) }
            SwingUtilities.invokeAndWait { text = t.queryText }
            assertEquals("select 1 from rdb\$database", text)
            SwingUtilities.invokeAndWait { t.selectFrame(0) }
            SwingUtilities.invokeAndWait { text = t.queryText }
            assertEquals("select 2 from rdb\$database", text)

            // вышли в первую процедуру: в поле её запрос, а не запрос второй
            SwingUtilities.invokeAndWait { t.onRun() }
            waitFor("back in P_CALL", t) { t.stateName == "PAUSED" && t.stackDepth == 1 }
            SwingUtilities.invokeAndWait { text = t.queryText }
            assertEquals("select 1 from rdb\$database", text)
            SwingUtilities.invokeAndWait { t.dispose() }
        } finally {
            db.close()
        }
    }

    @Test
    fun editedVariableChangesTheRun() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("DebugTabScratchTest skipped: no AVF_SCRATCH_URL")
        ScratchDb.connect()?.close()
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        val entry = DbEntry("scratch", path = path, charset = "WIN1251")
        val db = Db(ConnectionProfile(path = path, user = System.getenv("AVF_SCRATCH_USER") ?: "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
        try {
            val host = EditorHost(
                entry = entry, dbProvider = { db }, objectsProvider = { null }, hint = {}, openObject = { _, _ -> }, openSql = {}, openDebugger = { _, _ -> },
                openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
            )
            var tab: DebugTab? = null
            SwingUtilities.invokeAndWait { tab = DebugTab(host, "P_CALL") }
            val t = tab!!
            waitFor("idle", t) { t.stateName == "IDLE" }
            SwingUtilities.invokeAndWait { t.presetParameters(listOf("3")); t.onDebug(DebugCommand.INTO) }
            waitFor("first pause", t) { t.stateName == "PAUSED" }
            // меняем входной параметр X с 3 на 5: p_inner(5) даёт 25 и p_inner(5, 2) даёт 10, итог r1 = 35
            SwingUtilities.invokeAndWait { t.editVariableForTest("X", "5") }
            waitFor("edited value shown", t) { t.variable("X") == "5" }
            SwingUtilities.invokeAndWait { t.onRun() }
            waitFor("finish", t) { t.stateName == "IDLE" }
            var cell: String? = null
            SwingUtilities.invokeAndWait { cell = t.resultCell(0, 0) }
            assertEquals("35", cell)
            SwingUtilities.invokeAndWait { t.dispose() }
        } finally {
            db.close()
        }
    }

    private fun externalRows(): Int {
        val db = ScratchDb.db()!!
        try {
            return db.openConnection().use { c -> c.createStatement().use { st -> st.executeQuery("select count(*) from t where id = 901").use { rs -> rs.next(); rs.getInt(1) } } }
        } finally { db.close() }
    }

    @Test
    fun externalChangesAreRolledBackWithTheDebugTransaction() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("DebugTabScratchTest skipped: no AVF_SCRATCH_URL")
        ScratchDb.connect()?.close()
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        val entry = DbEntry("scratch", path = path, charset = "WIN1251")
        val db = Db(ConnectionProfile(path = path, user = System.getenv("AVF_SCRATCH_USER") ?: "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
        try {
            val host = EditorHost(
                entry = entry, dbProvider = { db }, objectsProvider = { null }, hint = {}, openObject = { _, _ -> }, openSql = {}, openDebugger = { _, _ -> },
                openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
            )
            var tab: DebugTab? = null
            SwingUtilities.invokeAndWait { tab = DebugTab(host, "P_EXT") }
            val t = tab!!
            waitFor("idle", t) { t.stateName == "IDLE" }

            // отладка ничего не фиксирует: в конце откат, внешняя вставка не остаётся
            SwingUtilities.invokeAndWait { t.presetParameters(emptyList()); t.onDebug(DebugCommand.INTO) }
            waitFor("first pause", t) { t.stateName == "PAUSED" }
            SwingUtilities.invokeAndWait { t.onRun() }
            waitFor("finish with rollback", t) { t.stateName == "IDLE" && t.logText.contains("отменены") }
            assertEquals(0, externalRows())
            SwingUtilities.invokeAndWait { t.dispose() }
        } finally {
            db.close()
        }
    }

    /** Вызов процедуры из остановленной отладки: новым кадром поверх стека, в транзакции отладки под точкой сохранения. */
    @Test
    fun callProcedureFromPausedSession() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("DebugTabScratchTest skipped: no AVF_SCRATCH_URL")
        ScratchDb.connect()?.close()
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        val entry = DbEntry("scratch", path = path, charset = "WIN1251")
        val db = Db(ConnectionProfile(path = path, user = System.getenv("AVF_SCRATCH_USER") ?: "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
        try {
            val host = EditorHost(
                entry = entry, dbProvider = { db }, objectsProvider = { null }, hint = {}, openObject = { _, _ -> }, openSql = {}, openDebugger = { _, _ -> },
                openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
            )
            var tab: DebugTab? = null
            SwingUtilities.invokeAndWait { tab = DebugTab(host, "P_CALL") }
            val t = tab!!
            waitFor("idle", t) { t.stateName == "IDLE" }
            // зависимости P_CALL: вызывает P_INNER
            waitFor("procedure list", t) { t.procedureNames == listOf("P_INNER") }
            SwingUtilities.invokeAndWait { t.presetParameters(listOf("3")); t.onDebug(DebugCommand.INTO) }
            waitFor("paused", t) { t.stateName == "PAUSED" }

            var nonce = 0
            fun count(): String? {
                var r: String? = null
                val alias = "C" + (++nonce)
                SwingUtilities.invokeAndWait { t.queryText = "select count(*) as $alias from t where id = 200"; t.runQueryNow() }
                waitFor("query rows", t) { t.queryColumn(0) == alias && t.queryRowCount == 1 }
                SwingUtilities.invokeAndWait { r = t.queryCell(0, 0) }
                return r
            }
            assertEquals("0", count())

            // вызов всегда останавливается на первом операторе
            SwingUtilities.invokeAndWait { t.debugProcedureForTest("p_touch") }
            waitFor("paused in the called procedure", t) { t.stateName == "PAUSED" && t.stackDepth == 2 }
            var shown: String? = null
            SwingUtilities.invokeAndWait { shown = t.shownProcedure }
            assertEquals("P_TOUCH", shown)
            SwingUtilities.invokeAndWait { t.onRun() } // до конца вызванной процедуры
            waitFor("back in the caller", t) { t.stateName == "PAUSED" && t.stackDepth == 1 }
            SwingUtilities.invokeAndWait { shown = t.shownProcedure }
            assertEquals("P_CALL", shown)
            SwingUtilities.invokeAndWait { assertEquals("NID", t.callResultColumn(0)); assertEquals("1", t.callResultCell(0, 0)) }
            // изменения вызова остаются в транзакции отладки
            assertEquals("1", count())

            // ошибка в вызове (значение не приводится к типу) не ломает остановленную сессию
            SwingUtilities.invokeAndWait { t.presetCallValues("p_inner", listOf("abc")); t.debugProcedureForTest("p_inner") }
            waitFor("failed call reported", t) { t.stateName == "PAUSED" && t.stackDepth == 1 && t.logText.contains("ошибка") }

            // отладка продолжается как обычно
            SwingUtilities.invokeAndWait { t.onDebug(DebugCommand.INTO) }
            waitFor("step after the calls", t) { t.stateName == "PAUSED" }
            SwingUtilities.invokeAndWait { t.onStop() }
            waitFor("stopped", t) { t.stateName == "IDLE" }
            SwingUtilities.invokeAndWait { t.dispose() }
        } finally {
            db.close()
        }
        ScratchDb.connect()?.use { c ->
            c.createStatement().use { st -> st.executeQuery("select count(*) from t where id = 200").use { rs -> rs.next(); assertEquals(0, rs.getInt(1)) } }
            c.rollback()
        }
    }

    /** Список «Процедуры»: имена из литералов EXECUTE STATEMENT (зависимостей в базе у такой связи нет). */
    @Test
    fun procedureListIncludesExecuteStatementLiterals() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("DebugTabScratchTest skipped: no AVF_SCRATCH_URL")
        ScratchDb.connect()?.close()
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        val entry = DbEntry("scratch", path = path, charset = "WIN1251")
        val db = Db(ConnectionProfile(path = path, user = System.getenv("AVF_SCRATCH_USER") ?: "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
        try {
            val host = EditorHost(
                entry = entry, dbProvider = { db }, objectsProvider = { listOf(avianfire.CategoryData(avianfire.Kind.PROCEDURES, listOf("P_TOUCH", "P_INNER", "P_USE_DYN"))) },
                hint = {}, openObject = { _, _ -> }, openSql = {}, openDebugger = { _, _ -> },
                openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
            )
            var tab: DebugTab? = null
            SwingUtilities.invokeAndWait { tab = DebugTab(host, "P_USE_DYN") }
            val t = tab!!
            waitFor("procedure list", t) { t.procedureNames == listOf("P_TOUCH") }
            SwingUtilities.invokeAndWait { t.dispose() }
        } finally {
            db.close()
        }
    }

    private fun withScratchHost(block: (EditorHost) -> Unit) {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("DebugTabScratchTest skipped: no AVF_SCRATCH_URL")
        ScratchDb.connect()?.close()
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        val entry = DbEntry("scratch", path = path, charset = "WIN1251")
        val db = Db(ConnectionProfile(path = path, user = System.getenv("AVF_SCRATCH_USER") ?: "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
        try {
            block(EditorHost(
                entry = entry, dbProvider = { db }, objectsProvider = { null }, hint = {}, openObject = { _, _ -> }, openSql = {}, openDebugger = { _, _ -> },
                openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
            ))
        } finally {
            db.close()
        }
    }

    /** Отладка хранимой функции: вкладка запускается с параметрами, результат один столбец RESULT. */
    @Test
    fun debugStoredFunction() = withScratchHost { host ->
        var tab: DebugTab? = null
        SwingUtilities.invokeAndWait { tab = DebugTab(host, "F_TAG", avianfire.Kind.INTERNAL_FUNCTIONS) }
        val t = tab!!
        waitFor("idle", t) { t.stateName == "IDLE" }
        // список подпрограмм функции: F_SQ с типом «Функция», не локальная
        waitFor("stored function in the list", t) { t.procedureNames.contains("F_SQ") }
        SwingUtilities.invokeAndWait { assertEquals(listOf("F_SQ", "Функция", false, false), t.procedureRow("F_SQ")) }
        SwingUtilities.invokeAndWait { t.presetParameters(listOf("4", "z")); t.onDebug(DebugCommand.INTO) }
        waitFor("paused", t) { t.stateName == "PAUSED" }
        // шаг внутрь `return pre || ':' || f_sq(x)` входит в другую хранимую функцию
        SwingUtilities.invokeAndWait { t.onDebug(DebugCommand.INTO) }
        waitFor("paused in F_SQ", t) { t.stateName == "PAUSED" && t.stackDepth == 2 && t.shownProcedure == "F_SQ" }
        // до конца: после выхода из F_SQ в F_TAG операторов больше нет, функция завершается
        SwingUtilities.invokeAndWait { t.onRun() }
        waitFor("finished", t) { t.stateName == "IDLE" && t.resultRowCount == 1 }
        var columns = emptyList<String>()
        var cell: String? = null
        SwingUtilities.invokeAndWait { columns = t.resultColumnNames; cell = t.resultCell(0, 0) }
        assertEquals(listOf("RESULT"), columns)
        assertEquals("z:16", cell)
        SwingUtilities.invokeAndWait { t.dispose() }
    }

    /** Локальная подпрограмма видна в списке и вызывается из остановки в области видимости выбранного кадра. */
    @Test
    fun callLocalRoutineFromTheList() = withScratchHost { host ->
        var tab: DebugTab? = null
        SwingUtilities.invokeAndWait { tab = DebugTab(host, "P_LOCAL") }
        val t = tab!!
        waitFor("idle", t) { t.stateName == "IDLE" }
        SwingUtilities.invokeAndWait { t.presetParameters(listOf("4")); t.onDebug(DebugCommand.INTO) }
        waitFor("paused", t) { t.stateName == "PAUSED" }
        waitFor("local routines in the list", t) { t.procedureNames.map { it.uppercase() }.containsAll(listOf("ADD_IT", "GEN", "TWICE", "FACT")) }

        SwingUtilities.invokeAndWait { t.presetCallValues("P_LOCAL.ADD_IT", listOf("3", "4")); t.debugProcedureForTest("add_it") }
        waitFor("paused in the local procedure", t) { t.stateName == "PAUSED" && t.stackDepth == 2 }
        SwingUtilities.invokeAndWait { t.onRun() }
        waitFor("back", t) { t.stateName == "PAUSED" && t.stackDepth == 1 && t.callResultColumn(0) == "S" }
        // результат вызова показан на вкладке подпрограмм, а не в окне «Запрос»
        SwingUtilities.invokeAndWait { assertEquals("7", t.callResultCell(0, 0)); assertEquals(0, t.queryRowCount) }
        // в списке: тип, признак локальной
        SwingUtilities.invokeAndWait {
            assertEquals(listOf("add_it", "Процедура", true, false), t.procedureRow("ADD_IT"))
        }

        SwingUtilities.invokeAndWait { t.onStop() }
        waitFor("stopped", t) { t.stateName == "IDLE" }
        SwingUtilities.invokeAndWait { t.dispose() }
    }

    /** Анализ производительности отладки: накопленные счётчики таблиц с начала запуска до остановки и по окончании. */
    @Test
    fun debugShowsPerformanceAnalysis() = withScratchHost { host ->
        var tab: DebugTab? = null
        SwingUtilities.invokeAndWait { tab = DebugTab(host, "P_CUR") }
        val t = tab!!
        waitFor("idle", t) { t.stateName == "IDLE" }
        SwingUtilities.invokeAndWait { t.presetParameters(emptyList()); t.onDebug(DebugCommand.INTO) }
        waitFor("paused", t) { t.stateName == "PAUSED" }
        SwingUtilities.invokeAndWait { t.onRun() }
        waitFor("finished", t) { t.stateName == "IDLE" }
        // процедура читает таблицу T: в статистике она есть, чтения учтены
        waitFor("performance analysis", t) { t.lastPerf()?.tables?.any { it.name == "T" && it.total > 0 } == true }
        SwingUtilities.invokeAndWait { t.dispose() }
    }
}
