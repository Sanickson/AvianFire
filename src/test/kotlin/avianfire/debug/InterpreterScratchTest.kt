package avianfire.debug

import avianfire.Metadata
import kotlin.test.Test
import kotlin.test.fail

/** Сверяет интерпретатор с настоящим выполнением на процедурах из `debug/interpreter-scratch.sql` (см. [ScratchDb]). */
class InterpreterScratchTest {
    private fun fmt(rows: List<List<Any?>>) = rows.map { r -> r.map { it?.toString() } }

    @Test
    fun interpreterMatchesServer() {
        val c = ScratchDb.connect() ?: return println("InterpreterScratchTest skipped: no AVF_SCRATCH_URL")
        val provider = ScratchDb.db()!!
        c.use {
            val m = Metadata(it)
            val types = TypeResolver(m)
            val cache = HashMap<String, ProcDef?>()
            val loader = { name: String -> cache.getOrPut(name) { m.procedure(name)?.let { ProcDef.from(it) } } }
            it.createStatement().use { st -> st.execute("delete from t where id in (300, 301)") }
            it.commit()
            val cases = listOf(
                Triple("P_LOOP", listOf<Any?>(7), true), Triple("P_LOOP", listOf<Any?>(0), true),
                Triple("P_FOR", listOf<Any?>(100), true), Triple("P_FOR", listOf<Any?>(25), true),
                Triple("P_ERR", listOf<Any?>(0), false), Triple("P_ERR", listOf<Any?>(1), false), Triple("P_ERR", listOf<Any?>(2), false), Triple("P_ERR", listOf<Any?>(3), false),
                Triple("P_ERR2", listOf<Any?>(0), false), Triple("P_ERR2", listOf<Any?>(1), false),
                Triple("P_CUR", listOf<Any?>(), true), Triple("P_CALL", listOf<Any?>(3), false),
                Triple("P_SEL_ONE", listOf<Any?>(0), true), Triple("P_SEL_ONE", listOf<Any?>(2), true), Triple("P_SEL_ONE", listOf<Any?>(4), true),
                Triple("P_USE_GEN", listOf<Any?>(10), false), Triple("P_USE_GEN", listOf<Any?>(2), false), Triple("P_USE_GEN2", listOf<Any?>(6), false),
                Triple("P_ES", listOf<Any?>(2), false), Triple("P_EXT", listOf<Any?>(), false),
                Triple("P_USE_FN", listOf<Any?>(3), false), Triple("P_USE_FN", listOf<Any?>(1), false), Triple("P_LOCAL_FN", listOf<Any?>(4), false), Triple("P_LOCAL_FN", listOf<Any?>(1), false), Triple("P_LOCAL", listOf<Any?>(4), false), Triple("P_LOCAL", listOf<Any?>(1), false), Triple("P_ES_AUTO", listOf<Any?>(5), false), Triple("P_AUTO", listOf<Any?>(0), false), Triple("P_AUTO", listOf<Any?>(1), false),
                Triple("P_EXPR", listOf<Any?>(-3), false), Triple("P_EXPR", listOf<Any?>(0), false), Triple("P_EXPR", listOf<Any?>(5), false), Triple("P_EXPR", listOf<Any?>(200), false),
            )
            val problems = ArrayList<String>()
            fun resetAmount() { it.createStatement().use { st -> st.execute("update t set amount = 10.5 where id = 1") }; it.commit() }
            for ((name, args, selectable) in cases) {
                if (name == "P_ES_AUTO") resetAmount()
                val def = loader(name)!!
                val got = ArrayList<List<Any?>>()
                val externals = provider.connectionProvider()
                try {
                    val interp = Interpreter(it, loader, types::resolve, connections = externals, functions = { n -> m.function(n)?.let { r -> ProcDef.from(r) } })
                    if (selectable) interp.call(def, args) { row -> got += row.values.toList(); true }
                    else got += interp.call(def, args, executable = true).values.toList()
                } catch (e: Exception) { problems += "$name$args interpreter: ${e.javaClass.simpleName}: ${e.message}" }
                it.rollback()
                externals.rollback(); externals.close()
                if (name == "P_EXT") {
                    // внешние изменения откатились вместе с основной транзакцией
                    val left = it.createStatement().use { st -> st.executeQuery("select count(*) from t where id = 901").use { rs -> rs.next(); rs.getInt(1) } }
                    if (left != 0) problems += "P_EXT: the external insert survived the rollback ($left rows)"
                    it.rollback()
                }
                if (name == "P_ES_AUTO") {
                    // автономный EXECUTE STATEMENT в той же базе выполняется в транзакции отладки: после отката ничего не осталось
                    val left = it.createStatement().use { st -> st.executeQuery("select amount from t where id = 1").use { rs -> rs.next(); rs.getBigDecimal(1).toPlainString() } }
                    if (left != "10.50") problems += "P_ES_AUTO: the autonomous statement was committed (amount $left)"
                    it.rollback()
                    resetAmount()
                }
                val real = ArrayList<List<Any?>>()
                val ref = if (args.isEmpty()) "" else "(" + args.joinToString { "?" } + ")"
                it.prepareStatement(if (selectable) "select * from $name$ref" else "execute procedure $name$ref").use { ps ->
                    args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }
                    if (ps.execute()) ps.resultSet.use { rs -> while (rs.next()) real += (1..rs.metaData.columnCount).map { c -> rs.getObject(c) } }
                }
                it.rollback()
                if (name == "P_ES_AUTO") resetAmount()
                if (name == "P_AUTO") {
                    // на сервере автономная транзакция зафиксировалась по-настоящему: убрать за ней
                    it.createStatement().use { st -> st.execute("delete from t where id in (300, 301)") }
                    it.commit()
                }
                if (name == "P_ES") {
                    // известное расхождение (описано в инструкции отладчика): автономная вставка на сервере зафиксирована, её видит внешнее
                    // соединение (ext = 1), а сама процедура до конца вызова нет (auto_cnt = 0); отладчик выполняет её в транзакции
                    // отладки: наоборот (ext = 0, auto_cnt = 1)
                    val row = got.firstOrNull()
                    if (row == null || row[5]?.toString() != "0" || row[6]?.toString() != "1") problems += "$name$args: interpreter ext/auto_cnt ${row?.get(5)}/${row?.get(6)}, expected 0/1"
                    got.replaceAll { r -> r.toMutableList().also { m -> m[5] = real.firstOrNull()?.get(5); m[6] = real.firstOrNull()?.get(6) } }
                    it.createStatement().use { st -> st.execute("delete from t where id = 900") }
                    it.commit()
                }
                if (name == "P_ES_AUTO") {
                    // известное расхождение (описано в инструкции отладчика): сервер до конца вызова показывает процедуре СТАРОЕ значение
                    // (seen = before), хотя автономный оператор уже зафиксировал новое; отладчик видит новое (seen = upd)
                    val row = got.firstOrNull()
                    if (row == null || row[2]?.toString() != row[1]?.toString()) problems += "$name$args: interpreter seen ${row?.get(2)}, expected the updated value ${row?.get(1)}"
                    got.replaceAll { r -> r.toMutableList().also { m -> m[2] = real.firstOrNull()?.get(2) } }
                }
                if (name == "P_AUTO") {
                    // известное расхождение (описано в инструкции отладчика): сервер до конца вызова не показывает процедуре изменения её
                    // автономного блока (after_cnt = 0), отладчик выполняет блок в своей транзакции и показывает их сразу
                    val expectedAfter = if (args[0] == 0) 1 else 0
                    if (got.firstOrNull()?.get(1)?.toString() != expectedAfter.toString()) problems += "$name$args: interpreter after_cnt ${got.firstOrNull()?.get(1)}, expected $expectedAfter"
                    got.replaceAll { r -> r.toMutableList().also { m -> m[1] = real.firstOrNull()?.get(1) } }
                }
                if (fmt(got) != fmt(real)) problems += "$name$args: interpreter ${fmt(got)} but server ${fmt(real)}"
            }
            provider.close()
            if (problems.isNotEmpty()) fail(problems.joinToString("\n"))
        }
    }
}
