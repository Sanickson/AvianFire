package avianfire

import java.awt.Window
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingWorker

/**
 * Запускает выгрузку в фоне: [work] пишет данные (читая [ExportData.sequence], остаток запроса при этом читается из курсора),
 * сообщает ход и проверяет отмену; окно хода («Выгружено строк: N из M», «Отмена») появляется, если работа идёт дольше двух секунд.
 * По окончании в потоке интерфейса остаток запроса закрывается и вызывается [done] (отмена приходит как [CancellationException]).
 */
object ExportRunner {
    fun <T> run(owner: Window, title: String, data: ExportData, work: (cancelled: () -> Boolean, progress: (Int) -> Unit) -> T, done: (Result<T>) -> Unit) {
        data.open()
        val cancelled = AtomicBoolean(false)
        val written = AtomicInteger()
        val total = if (data.hasTail) null else data.rows.size
        val progress = DelayedProgress(owner, title, { if (total != null) t("export.writing", written.get(), total) else t("export.writing.open", written.get()) }, { cancelled.set(true); data.cancel() })
        val worker = object : SwingWorker<T, Unit>() {
            override fun doInBackground(): T {
                val r = work({ cancelled.get() }) { written.set(it) }
                // чтение остатка, прерванное отменой, заканчивается «нормально»: выгрузка при этом неполная
                if (cancelled.get()) throw CancellationException()
                return r
            }

            override fun done() {
                progress.finish()
                data.close()
                done(try { Result.success(get()) } catch (e: Exception) { Result.failure(e.cause ?: e) })
            }
        }
        progress.start()
        worker.execute()
    }
}
