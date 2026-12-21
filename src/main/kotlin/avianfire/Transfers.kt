package avianfire

import org.apache.sshd.sftp.client.SftpClient
import org.apache.sshd.sftp.client.impl.AbstractSftpClient
import org.apache.sshd.sftp.client.impl.SftpInputStreamAsync
import org.apache.sshd.sftp.client.impl.SftpOutputStreamAsync
import org.apache.sshd.sftp.common.SftpConstants
import org.apache.sshd.sftp.common.SftpException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

enum class TransferDirection { UP, DOWN }

enum class TransferState {
    QUEUED, COUNTING, RUNNING, DONE, SKIPPED, FAILED, PAUSED;

    val finished: Boolean get() = this >= DONE

    /** Остановлена с ошибкой или отменой: в строке есть кнопка «Докачать»/«Повторить». */
    val retryable: Boolean get() = this == FAILED || this == PAUSED
}

/** Что спросить у пользователя: файл уже есть в месте назначения или там остался недокачанный `имя.part`. */
enum class ConflictKind { EXISTS, PARTIAL }

enum class Resolution { REPLACE, RESUME, RESTART, SKIP, CANCEL }

class ConflictQuestion(val kind: ConflictKind, val name: String, val sourceSize: Long, val existingSize: Long)

class ConflictAnswer(val resolution: Resolution, val applyToAll: Boolean = false)

/** Скорость по скользящему окну: мгновенная прыгала бы, а средняя за всё время не отражает перемены. */
class SpeedMeter(private val windowMs: Long = 5000) {
    private val samples = ArrayDeque<LongArray>()

    @Synchronized fun add(now: Long, done: Long) {
        samples.addLast(longArrayOf(now, done))
        while (samples.size > 2 && now - samples.first()[0] > windowMs) samples.removeFirst()
    }

    @Synchronized fun reset() = samples.clear()

    /** Байт в секунду; 0, пока данных мало. */
    @Synchronized fun bytesPerSecond(): Double {
        if (samples.size < 2) return 0.0
        val a = samples.first()
        val b = samples.last()
        val dt = b[0] - a[0]
        return if (dt < 500) 0.0 else (b[1] - a[1]) * 1000.0 / dt
    }
}

/** Одна передача: файл или папка целиком (одна строка в панели, вложенные файлы отдельных строк не имеют). */
class TransferJob(
    val id: Int,
    val direction: TransferDirection,
    val name: String,
    val sourcePath: String,
    val destDir: String,
    val isDir: Boolean,
    knownSize: Long,
) {
    @Volatile var state = TransferState.QUEUED
    /** Общий размер; -1, пока неизвестен (папка до подсчёта). */
    @Volatile var totalBytes = knownSize
    @Volatile var doneBytes = 0L
    /** Размер уже законченных файлов (переданных, пропущенных, с ошибкой); [doneBytes] = они + прогресс текущего файла. */
    @Volatile var settledBytes = 0L
    @Volatile var totalFiles = if (isDir) 0 else 1
    @Volatile var doneFiles = 0
    @Volatile var skippedFiles = 0
    @Volatile var failedFiles = 0
    @Volatile var current = ""
    /** Служебная пометка вместо обычной подписи: ждёт ответа, переподключение. */
    @Volatile var note = ""
    @Volatile var error: String? = null
    @Volatile var cancelled = false
    /** Задачу уже взял поток (чтобы второй поток не взял её же). */
    @Volatile internal var claimed = false
    /** Пользователь отменил передачу совсем: после остановки недокачанные `.part` удаляются, строка убирается. */
    @Volatile var discard = false
    /** Недокачанные файлы `.part` этой передачи (на сервере для отдачи, на этом компьютере для скачивания). */
    internal val parts: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Остановлена обрывом связи или отменой: есть что докачать (иначе кнопка называется «Повторить»). */
    @Volatile var interrupted = false
    /** Докачка запрошена пользователем: недокачанные `.part` берутся без вопросов. */
    @Volatile var resume = false
    @Volatile var startedAt = 0L
    @Volatile var finishedAt = 0L
    val speed = SpeedMeter()
    internal var counted = false
    /** Канал SFTP идущей передачи: при отмене он закрывается, чтобы прервать чтение или запись, застрявшие на медленной или мёртвой связи. */
    @Volatile internal var client: SftpClient? = null
    /** Исходные пути, которыми уже закончено (переданы, пропущены или с ошибкой): при повторе после обрыва их не трогают. */
    internal val processed = HashSet<String>()
    /** Файлы, закончившиеся ошибкой, с размерами: при повторе они передаются заново. */
    internal val failedPaths = HashMap<String, Long>()

    /** Сколько ещё ждать по текущей скорости, секунд. */
    fun etaSeconds(): Long? {
        val bps = speed.bytesPerSecond()
        val left = totalBytes - doneBytes
        return if (bps >= 1 && totalBytes > 0 && left >= 0) (left / bps).toLong() else null
    }
}

private class CancelledException : RuntimeException()

/**
 * Очередь передач SFTP: задачи идут по одной в своём потоке. Файл пишется во временный `имя.part` и переименовывается, когда
 * дошёл целиком, поэтому недокачанный файл не принять за целый и его можно докачать с того же места. При обрыве связи задача сама
 * переподключается (до [MAX_RETRIES] раз) и продолжает с места обрыва; ошибка одного файла в папке не останавливает остальные.
 * Вопросы («заменить?», «докачать?») задаёт [ask] из потока передачи.
 */
class TransferEngine(
    /** Открывает новый канал SFTP для одной передачи (у каждой задачи свой: окна каналов не делятся, а обрыв одного не трогает другие). */
    private val open: () -> SftpClient,
    private val ask: (ConflictQuestion) -> ConflictAnswer,
    private val changed: () -> Unit = {},
    private val jobFinished: (TransferJob) -> Unit = {},
    private val retryDelayMs: Long = 1500,
    parallel: Int = 2,
) {
    private val list = ArrayList<TransferJob>()
    private val ids = AtomicInteger()
    private val executor = java.util.concurrent.ThreadPoolExecutor(
        parallel.coerceAtLeast(1), parallel.coerceAtLeast(1), 30, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue(),
        object : java.util.concurrent.ThreadFactory {
            private val n = AtomicInteger()
            override fun newThread(r: Runnable) = Thread(r, "sftp-transfer-${n.incrementAndGet()}").apply { isDaemon = true }
        },
    ).apply { allowCoreThreadTimeOut(true) }
    private val remembered = java.util.EnumMap<ConflictKind, Resolution>(ConflictKind::class.java)
    private val askLock = Any()

    /** Меняет число одновременных передач на лету (идущие не прерываются). */
    fun setParallel(n: Int) {
        val v = n.coerceAtLeast(1)
        if (v > executor.maximumPoolSize) { executor.maximumPoolSize = v; executor.corePoolSize = v }
        else { executor.corePoolSize = v; executor.maximumPoolSize = v }
    }

    val jobs: List<TransferJob> get() = synchronized(list) { list.toList() }

    /** Добавляет готовую задачу в список без выполнения (для снимков интерфейса в тестах). */
    internal fun adopt(job: TransferJob) { synchronized(list) { list.add(job) } }

    fun hasActive(): Boolean = synchronized(list) { list.any { !it.state.finished } }

    fun uploadAll(items: List<File>, remoteDir: String): List<TransferJob> =
        enqueue(items.map { TransferJob(ids.incrementAndGet(), TransferDirection.UP, it.name, it.path, remoteDir, it.isDirectory, if (it.isDirectory) -1 else it.length()) })

    fun downloadAll(entries: List<FsEntry>, localDir: String): List<TransferJob> =
        enqueue(entries.map { TransferJob(ids.incrementAndGet(), TransferDirection.DOWN, it.name, it.path, localDir, it.dir, if (it.dir) -1 else it.size) })

    private fun enqueue(new: List<TransferJob>): List<TransferJob> {
        if (new.isEmpty()) return new
        synchronized(list) {
            if (list.none { !it.state.finished }) {
                // новая пачка: прежние удачные строки убираются, строки с ошибкой остаются на виду
                list.removeAll { it.state == TransferState.DONE || it.state == TransferState.SKIPPED }
                synchronized(remembered) { remembered.clear() }
            }
            // та же передача, оставшаяся с ошибкой или отменой, заменяется новой строкой, а не копится рядом
            list.removeAll { old -> old.state.retryable && new.any { it.direction == old.direction && it.sourcePath == old.sourcePath && it.destDir == old.destDir } }
            for (j in new) { list.add(j); place(j, 1) }
        }
        for (j in new) executor.execute { runNext() }
        changed()
        return new
    }

    /** Группа в списке: идут, ждут, остановлены, завершены. Порядок на экране это порядок очереди. */
    private fun rank(j: TransferJob): Int = when (j.state) {
        TransferState.COUNTING, TransferState.RUNNING -> 0
        TransferState.QUEUED -> 1
        TransferState.PAUSED, TransferState.FAILED -> 2
        else -> 3
    }

    /** Ставит задачу сразу за последней, у которой группа не выше [maxRank] (внутри списка под замком [list]). */
    private fun place(job: TransferJob, maxRank: Int) {
        if (!list.remove(job)) return
        list.add(list.indexOfLast { rank(it) <= maxRank } + 1, job)
    }

    /** Берёт первую по списку ожидающую задачу и выполняет её: порядок выполнения совпадает с порядком на экране. */
    private fun runNext() {
        val job = synchronized(list) { list.firstOrNull { it.state == TransferState.QUEUED && !it.claimed }?.also { it.claimed = true } } ?: return
        runJob(job)
    }

    /** Отменяет задачу: ожидающая снимается сразу, идущая останавливается на следующем куске (частичный файл остаётся как `.part`). */
    fun cancel(job: TransferJob, reorder: Boolean = true) {
        if (job.state.finished) return
        job.cancelled = true
        // приостановленная уходит в самый низ остановленных: порядок на экране это порядок очереди
        val wasQueued: Boolean
        synchronized(list) {
            wasQueued = job.state == TransferState.QUEUED
            if (wasQueued) { job.finishedAt = System.currentTimeMillis(); job.state = TransferState.PAUSED }
            if (reorder) place(job, 2)
        }
        if (wasQueued) { changed(); return }
        // идущая: сразу видно «Отмена…», а канал закрывается в отдельном потоке (закрытие на плохой связи может ждать), чтобы
        // застрявшее в сети чтение или запись прервалось, а не ждало очередного куска
        job.note = t("transfer.cancelling")
        changed()
        val c = job.client
        if (c != null) Thread({ runCatching { c.close() } }, "sftp-cancel").apply { isDaemon = true }.start()
    }

    /** Отменяет передачу совсем: останавливает, удаляет недокачанные `.part` и убирает строку (в отличие от [cancel], после которого можно докачать). */
    fun discard(job: TransferJob) {
        job.discard = true
        if (!job.state.finished) cancel(job)
        // идущая дочистится сама, когда остановится (runJob); ожидавшая и уже остановленная чистятся сразу
        if (job.state.finished) cleanup(job)
    }

    private fun cleanup(job: TransferJob) {
        val paths = job.parts.toList()
        synchronized(list) { list.remove(job) }
        changed()
        if (paths.isEmpty()) return
        job.parts.clear()
        Thread({
            if (job.direction == TransferDirection.DOWN) paths.forEach { runCatching { File(it).delete() } }
            else runCatching { open().use { c -> paths.forEach { runCatching { c.remove(it) } } } }
        }, "sftp-discard").apply { isDaemon = true }.start()
    }

    /** Приостанавливает все; порядок строк не меняется (идущие и ожидающие и так выше остановленных). */
    fun cancelAll() = jobs.filter { !it.state.finished }.forEach { cancel(it, reorder = false) }

    /** Есть ли что докачать или повторить. */
    fun hasRetryable(): Boolean = synchronized(list) { list.any { it.state.retryable } }

    /** Продолжает остановленную (ошибкой или отменой) передачу в той же строке: готовые файлы не трогаются, недокачанные идут с места обрыва. */
    fun retry(job: TransferJob, toQueueEnd: Boolean = false) {
        if (!job.state.retryable) return
        job.settledBytes -= job.failedPaths.values.sum()
        job.processed.removeAll(job.failedPaths.keys)
        job.failedPaths.clear()
        job.doneBytes = job.settledBytes
        job.failedFiles = 0
        job.error = null
        job.note = ""
        job.cancelled = false
        job.interrupted = false
        job.resume = true
        // встаёт сразу за последней из идущих: если есть свободный поток, она начнёт идти, иначе станет первой из ожидающих
        synchronized(list) { job.state = TransferState.QUEUED; place(job, if (toQueueEnd) 1 else 0) }
        changed()
        executor.execute { runNext() }
    }

    /** Продолжает все остановленные в том порядке, в каком они стоят в списке. */
    fun retryAll() = jobs.filter { it.state.retryable }.forEach { retry(it, toQueueEnd = true) }

    fun remove(job: TransferJob) {
        if (!job.state.finished) return
        synchronized(list) { list.remove(job) }
        changed()
    }

    fun clearFinished() {
        synchronized(list) { list.removeAll { it.state.finished } }
        changed()
    }

    fun shutdown() {
        cancelAll()
        executor.shutdownNow()
    }

    // ---------- выполнение ----------

    private fun runJob(job: TransferJob) {
        if (job.cancelled) { job.interrupted = true; finish(job, TransferState.PAUSED); return }
        job.startedAt = System.currentTimeMillis()
        var sftp: SftpClient? = null
        try {
            var attempt = 0
            while (true) {
                try {
                    job.note = if (attempt > 0) t("transfer.reconnect.try", attempt, MAX_RETRIES) else job.note
                    changed()
                    val client = open().also { sftp = it; job.client = it }
                    if (!job.counted) { job.state = TransferState.COUNTING; changed(); count(job, client); job.counted = true }
                    job.state = TransferState.RUNNING
                    job.note = ""
                    changed()
                    job.speed.reset()
                    job.speed.add(System.currentTimeMillis(), job.doneBytes)
                    run(job, client, attempt > 0 || job.resume)
                    break
                } catch (e: IOException) {
                    if (job.cancelled) throw CancelledException()
                    if (isFileError(e)) throw e
                    if (++attempt > MAX_RETRIES) { job.interrupted = true; throw e }
                    runCatching { sftp?.close() }
                    sftp = null
                    job.client = null
                    countdown(job, attempt, e)
                }
            }
            job.note = ""
            finish(job, when {
                job.cancelled -> TransferState.PAUSED
                job.failedFiles > 0 -> TransferState.FAILED
                job.doneFiles == 0 && job.skippedFiles > 0 -> TransferState.SKIPPED
                else -> TransferState.DONE
            })
        } catch (e: CancelledException) {
            job.note = ""
            job.interrupted = true
            finish(job, TransferState.PAUSED)
        } catch (e: Throwable) {
            job.note = ""
            if (job.cancelled) {
                // канал закрыт при отмене: что бы он ни бросил, это отмена, а не ошибка
                job.interrupted = true
                finish(job, TransferState.PAUSED)
            } else {
                job.error = e.message ?: e.toString()
                finish(job, TransferState.FAILED)
            }
        } finally {
            job.client = null
            runCatching { sftp?.close() }
            if (job.discard) cleanup(job)
        }
    }

    /** Пауза перед новой попыткой с обратным отсчётом в подписи строки: причина обрыва, номер попытки и сколько ждать. */
    private fun countdown(job: TransferJob, attempt: Int, cause: IOException) {
        val reason = (cause.message ?: cause.javaClass.simpleName).lineSequence().first().let { if (it.length > 90) it.take(90) + "…" else it }
        var left = retryDelayMs * attempt
        while (left > 0) {
            if (job.cancelled) throw CancelledException()
            job.note = t("transfer.reconnect.wait", reason, attempt, MAX_RETRIES, (left + 999) / 1000)
            changed()
            val step = minOf(left, 250L)
            Thread.sleep(step)
            left -= step
        }
    }

    private fun finish(job: TransferJob, state: TransferState) {
        job.finishedAt = System.currentTimeMillis()
        synchronized(list) {
            job.claimed = false
            job.state = state
            // удачно завершённая уходит в самый низ, с ошибкой встаёт к остановленным (приостановленная уже на месте)
            if (state == TransferState.DONE || state == TransferState.SKIPPED) place(job, 3) else if (state == TransferState.FAILED) place(job, 2)
        }
        changed()
        jobFinished(job)
    }

    private fun check(job: TransferJob) { if (job.cancelled) throw CancelledException() }

    /** Ошибка конкретного файла (нет прав, нет файла): остальные файлы папки идут дальше; остальное считается обрывом связи. */
    private fun isFileError(e: Throwable): Boolean =
        e is SftpException || e is java.io.FileNotFoundException || e is java.nio.file.FileSystemException || e is SecurityException

    // ---------- подсчёт ----------

    private fun count(job: TransferJob, sftp: SftpClient) {
        job.totalFiles = 0
        job.totalBytes = 0
        job.doneBytes = 0
        job.settledBytes = 0
        job.doneFiles = 0
        when (job.direction) {
            TransferDirection.UP -> countLocal(job, File(job.sourcePath))
            TransferDirection.DOWN -> {
                if (!job.isDir) { job.totalFiles = 1; job.totalBytes = sftp.stat(job.sourcePath).size }
                else countRemote(job, sftp, job.sourcePath)
            }
        }
    }

    private fun countLocal(job: TransferJob, f: File) {
        check(job)
        if (f.isDirectory) localChildren(f).forEach { countLocal(job, it) }
        else { job.totalFiles++; job.totalBytes += f.length() }
    }

    private fun countRemote(job: TransferJob, sftp: SftpClient, dir: String) {
        for (c in remoteChildren(sftp, dir)) {
            check(job)
            if (c.dir) countRemote(job, sftp, c.path) else { job.totalFiles++; job.totalBytes += c.size }
        }
    }

    private fun localChildren(dir: File): List<File> =
        (dir.listFiles() ?: throw java.nio.file.AccessDeniedException(dir.path))
            .filter { !(it.isDirectory && Files.isSymbolicLink(it.toPath())) }.sortedBy { it.name }

    private class RemoteChild(val name: String, val path: String, val dir: Boolean, val size: Long)

    /** Содержимое папки сервера: ссылка на файл считается файлом (размер по самому файлу), ссылки на папки пропускаются (чтобы не зациклиться). */
    private fun remoteChildren(sftp: SftpClient, dir: String): List<RemoteChild> {
        val out = ArrayList<RemoteChild>()
        for (e in sftp.readDir(dir)) {
            if (e.filename == "." || e.filename == "..") continue
            val path = RemoteItem.join(dir, e.filename)
            var attrs = e.attributes
            if (attrs.isSymbolicLink) attrs = runCatching { sftp.stat(path) }.getOrNull() ?: continue
            if (attrs.isDirectory && e.attributes.isSymbolicLink) continue
            out += RemoteChild(e.filename, path, attrs.isDirectory, attrs.size)
        }
        return out.sortedBy { it.name }
    }

    // ---------- обход ----------

    private fun run(job: TransferJob, sftp: SftpClient, auto: Boolean) {
        when (job.direction) {
            TransferDirection.UP -> walkUp(job, sftp, File(job.sourcePath), RemoteItem.join(job.destDir, job.name), auto)
            TransferDirection.DOWN -> walkDown(job, sftp, job.sourcePath, job.isDir, File(job.destDir, job.name), if (job.isDir) 0 else job.totalBytes, auto)
        }
    }

    /** Один узел обхода: ошибка файла записывается и обход идёт дальше, обрыв связи пробрасывается для повтора. */
    private inline fun node(job: TransferJob, path: String, size: Long, block: () -> Unit) {
        if (path in job.processed) return
        check(job)
        try {
            block()
        } catch (e: IOException) {
            if (job.cancelled) throw CancelledException()
            if (!isFileError(e)) throw e
            fail(job, path, size, e)
        } catch (e: SecurityException) {
            fail(job, path, size, e)
        }
    }

    /** Файл закончен (передан, пропущен или с ошибкой): его размер входит в готовое, а прогресс не зависит от того, сколько реально записано. */
    private fun settle(job: TransferJob, path: String, size: Long) {
        job.settledBytes += size
        job.doneBytes = job.settledBytes
        job.processed += path
    }

    private fun fail(job: TransferJob, path: String, size: Long, e: Throwable) {
        job.failedFiles++
        job.failedPaths[path] = size
        if (job.error == null) job.error = (e.message ?: e.toString())
        settle(job, path, size)
    }

    private fun skip(job: TransferJob, path: String, size: Long) {
        job.skippedFiles++
        settle(job, path, size)
    }

    private fun walkUp(job: TransferJob, sftp: SftpClient, src: File, dest: String, auto: Boolean) {
        if (src.isDirectory) {
            node(job, src.path, 0) {
                try { sftp.mkdir(dest) } catch (e: SftpException) { if (stat(sftp, dest)?.isDirectory != true) throw e }
                for (c in localChildren(src)) walkUp(job, sftp, c, RemoteItem.join(dest, c.name), auto)
            }
        } else node(job, src.path, src.length()) { uploadFile(job, sftp, src, dest, auto) }
    }

    private fun walkDown(job: TransferJob, sftp: SftpClient, srcPath: String, dir: Boolean, target: File, size: Long, auto: Boolean) {
        if (dir) {
            node(job, srcPath, 0) {
                if (!target.isDirectory && !target.mkdirs()) throw java.nio.file.AccessDeniedException(target.path)
                for (c in remoteChildren(sftp, srcPath)) walkDown(job, sftp, c.path, c.dir, File(target, c.name), c.size, auto)
            }
        } else node(job, srcPath, size) { downloadFile(job, sftp, srcPath, size, target, auto) }
    }

    private fun stat(sftp: SftpClient, path: String): SftpClient.Attributes? =
        try { sftp.stat(path) } catch (e: SftpException) { if (e.status == SftpConstants.SSH_FX_NO_SUCH_FILE) null else throw e }

    private fun resolve(job: TransferJob, q: ConflictQuestion): Resolution {
        synchronized(remembered) { remembered[q.kind] }?.let { return it }
        job.note = t("transfer.waiting")
        changed()
        // вопросы идут по одному: ответ «ко всем» на первый снимает остальные
        val a = synchronized(askLock) {
            synchronized(remembered) { remembered[q.kind] }?.let { return@synchronized ConflictAnswer(it) }
            ask(q).also { if (it.applyToAll && it.resolution != Resolution.CANCEL) synchronized(remembered) { remembered[q.kind] = it.resolution } }
        }
        job.note = ""
        if (a.resolution == Resolution.CANCEL) { job.cancelled = true; throw CancelledException() }
        return a.resolution
    }

    private fun uploadFile(job: TransferJob, sftp: SftpClient, src: File, dest: String, auto: Boolean) {
        val size = src.length()
        job.current = src.name
        val part = "$dest.part"
        job.parts += part
        var start = 0L
        var replace = false
        val existing = stat(sftp, dest)
        if (existing != null) {
            when (resolve(job, ConflictQuestion(ConflictKind.EXISTS, src.name, size, existing.size))) {
                Resolution.SKIP -> { skip(job, src.path, size); return }
                else -> replace = true
            }
        }
        if (!replace && sftp is AbstractSftpClient) {
            val p = stat(sftp, part)
            if (p != null && p.size in 1 until size) {
                when (if (auto) Resolution.RESUME else resolve(job, ConflictQuestion(ConflictKind.PARTIAL, src.name, size, p.size))) {
                    Resolution.SKIP -> { skip(job, src.path, size); return }
                    Resolution.RESUME -> start = p.size
                    else -> start = 0
                }
            }
        }
        job.doneBytes = job.settledBytes + start
        if (start > 0) { job.speed.reset(); job.speed.add(System.currentTimeMillis(), job.doneBytes) }
        val modes = if (start > 0) setOf(SftpClient.OpenMode.Write, SftpClient.OpenMode.Create)
        else setOf(SftpClient.OpenMode.Write, SftpClient.OpenMode.Create, SftpClient.OpenMode.Truncate)
        val out: OutputStream =
            if (start > 0) {
                val handle = sftp.open(part, modes)
                val begin = start
                object : SftpOutputStreamAsync(sftp as AbstractSftpClient, WRITE_BUFFER, part, handle) {
                    init { this.offset = begin }
                }
            } else sftp.write(part, modes)
        var copied = 0L
        src.inputStream().use { input ->
            skipFully(input, start)
            out.use { copied = copy(job, input, it) }
        }
        if (start + copied < size) throw IOException(t("transfer.shortFile", src.name))
        if (replace) {
            try { sftp.rename(part, dest, setOf(SftpClient.CopyMode.Overwrite)) }
            catch (e: IOException) { runCatching { sftp.remove(dest) }; sftp.rename(part, dest) }
        } else sftp.rename(part, dest)
        job.parts -= part
        job.doneFiles++
        settle(job, src.path, size)
    }

    private fun downloadFile(job: TransferJob, sftp: SftpClient, srcPath: String, size: Long, dest: File, auto: Boolean) {
        val name = dest.name
        job.current = name
        val part = File(dest.path + ".part")
        job.parts += part.path
        var start = 0L
        var replace = false
        if (dest.exists()) {
            when (resolve(job, ConflictQuestion(ConflictKind.EXISTS, name, size, dest.length()))) {
                Resolution.SKIP -> { skip(job, srcPath, size); return }
                else -> replace = true
            }
        }
        if (!replace && sftp is AbstractSftpClient && part.isFile && part.length() in 1 until size) {
            when (if (auto) Resolution.RESUME else resolve(job, ConflictQuestion(ConflictKind.PARTIAL, name, size, part.length()))) {
                Resolution.SKIP -> { skip(job, srcPath, size); return }
                Resolution.RESUME -> start = part.length()
                else -> start = 0
            }
        }
        job.doneBytes = job.settledBytes + start
        if (start > 0) { job.speed.reset(); job.speed.add(System.currentTimeMillis(), job.doneBytes) }
        val input: InputStream =
            if (start > 0) {
                val handle = sftp.open(srcPath, setOf(SftpClient.OpenMode.Read))
                SftpInputStreamAsync(sftp as AbstractSftpClient, READ_BUFFER, start, size, srcPath, handle)
            } else sftp.read(srcPath)
        var copied = 0L
        input.use { i -> FileOutputStream(part, start > 0).use { copied = copy(job, i, it) } }
        if (start + copied < size) throw IOException(t("transfer.shortFile", name))
        Files.move(part.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        job.parts -= part.path
        job.doneFiles++
        settle(job, srcPath, size)
    }

    private fun skipFully(input: InputStream, count: Long) {
        var left = count
        while (left > 0) {
            val n = input.skip(left)
            if (n <= 0) throw IOException("skip")
            left -= n
        }
    }

    private fun copy(job: TransferJob, input: InputStream, output: OutputStream): Long {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        var sampled = 0L
        while (true) {
            check(job)
            val n = input.read(buf)
            if (n < 0) break
            output.write(buf, 0, n)
            total += n
            job.doneBytes += n
            val now = System.currentTimeMillis()
            if (now - sampled >= 200) { sampled = now; job.speed.add(now, job.doneBytes) }
        }
        return total
    }

    companion object {
        const val MAX_RETRIES = 3
        private const val READ_BUFFER = 32768
        private const val WRITE_BUFFER = 32768
    }
}
