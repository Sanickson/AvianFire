package avianfire

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Подключение не завершилось за отведённое время (порт недоступен, проброс не включён, сервер не отвечает). */
class ConnectTimeoutException(val seconds: Int, stageMessage: String? = null) : RuntimeException(stageMessage ?: t("explorer.connectTimeout", seconds))

/** Список объектов базы не прочитан за отведённое время: соединение открыто, но сервер перестал отвечать. */
class LoadTimeoutException(val seconds: Int) : RuntimeException(t("explorer.loadTimeout", seconds))

/**
 * Ограничивает время подключения. У драйвера и операционной системы свои ожидания (минута и больше, а если сервер принял соединение и молчит,
 * то бесконечное), поэтому подключение идёт в отдельном потоке, а вызывающий ждёт не дольше [seconds]. Брошенная попытка заканчивается сама,
 * а полученное ею соединение сразу закрывается.
 */
object ConnectGuard {
    private val executor = Executors.newCachedThreadPool { r -> Thread(r, "connect").apply { isDaemon = true } }

    private val paused = java.util.concurrent.atomic.AtomicInteger()

    /** Этап подключения, на котором сейчас работает поток [run]: по нему сообщение о превышении времени говорит, что именно не удалось. */
    private class Stage(val progress: Progress?) { @Volatile var describe: ((Int) -> String)? = null }

    /** Идущая подготовка, не входящая в предел: что поднимается (название) и сколько секунд. */
    class Preparing(val what: String) {
        private val start = System.nanoTime()
        fun seconds(): Int = ((System.nanoTime() - start) / 1_000_000_000L).toInt()
    }

    /** То, что окно показывает во время одной попытки: счётчик против предела и подготовку перед ней (подъём VPN). */
    class Progress {
        val watch = Stopwatch()
        @Volatile var preparing: Preparing? = null
    }
    private val currentStage = ThreadLocal<Stage?>()

    /**
     * Запоминает этап подключения (из потока, запущенного [run]): если время выйдет, пока он идёт, сообщение будет [describe] от числа секунд предела.
     * Вне [run] ничего не делает.
     */
    fun step(describe: (Int) -> String) { currentStage.get()?.describe = describe }

    /**
     * Выполняет [block] (диалог, в котором пользователь отвечает: доверять ли отпечатку хоста, ввести пароль), не засчитывая это время в
     * ожидание подключения: иначе подключение «не уложилось бы», пока открыто окно.
     */
    fun <T> awaitingUser(block: () -> T): T {
        pauseBegin()
        try { return block() } finally { pauseEnd() }
    }

    /**
     * Долгая подготовка к подключению (подъём VPN): в предел и в счётчик не входит, а окно, следящее за попыткой через [Progress],
     * показывает, что именно сейчас поднимается.
     */
    fun <T> preparing(what: String, block: () -> T): T {
        val progress = currentStage.get()?.progress
        progress?.preparing = Preparing(what)
        try { return awaitingUser(block) } finally { progress?.preparing = null }
    }

    // сколько всего прошло времени в ожиданиях пользователя (для отсчёта в окнах проверки)
    private val pauseLock = Any()
    private var pausedTotal = 0L
    private var pausedSince = 0L

    private fun pauseBegin() = synchronized(pauseLock) { if (paused.getAndIncrement() == 0) pausedSince = System.nanoTime() }
    private fun pauseEnd() = synchronized(pauseLock) { if (paused.decrementAndGet() == 0) pausedTotal += System.nanoTime() - pausedSince }
    private fun pausedNow(): Long = synchronized(pauseLock) { pausedTotal + if (paused.get() > 0) System.nanoTime() - pausedSince else 0L }

    /** Секундомер проверки подключения: не считает время, пока пользователь отвечает в окне (отпечаток хоста, пароль). */
    class Stopwatch {
        private val start = System.nanoTime()
        private val pausedAtStart = pausedNow()
        fun seconds(): Int = ((System.nanoTime() - start - (pausedNow() - pausedAtStart)) / 1_000_000_000L).toInt().coerceAtLeast(0)

        /** Подпись «Проверка… N с из M», а когда проверка шла дольше предела (у SSH он по шагам, общего нет) просто «Проверка… N с». */
        fun caption(limit: Int): String = seconds().let { if (it > limit) t("db.test.runningLong", it) else t("db.test.running", it, limit) }
    }

    /** Ждёт [future] не дольше [seconds]; время, пока идёт [awaitingUser], не считается. */
    private fun <V> await(future: CompletableFuture<V>, seconds: Int): V {
        var deadline = System.nanoTime() + seconds * 1_000_000_000L
        var last = System.nanoTime()
        while (true) {
            try {
                return future.get(200, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                val now = System.nanoTime()
                if (paused.get() > 0) deadline += now - last
                else if (now >= deadline) throw e
                last = now
            }
        }
    }

    /** Время ожидания подключения из настроек, секунд. */
    val seconds: Int get() = SettingsStore.current.connectTimeoutSeconds.coerceIn(3, 600)

    fun <T : AutoCloseable> run(seconds: Int = this.seconds, progress: Progress? = null, work: () -> T): T {
        val stage = Stage(progress)
        val future = CompletableFuture.supplyAsync({
            currentStage.set(stage)
            try { work() } finally { currentStage.remove() }
        }, executor)
        try {
            return await(future, seconds)
        } catch (e: TimeoutException) {
            abandon(future)
            throw ConnectTimeoutException(seconds, stage.describe?.invoke(seconds))
        } catch (e: InterruptedException) {
            abandon(future)
            throw e
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    /**
     * Время ожидания чтения списка объектов после подключения, секунд. Соединение уже открыто, но если связь оборвалась молча,
     * запрос ждал бы бесконечно: у сокета нет таймаута чтения (он оборвал бы и долгие запросы), поэтому ограничивается сам этот шаг.
     */
    val loadSeconds: Int get() = (seconds * 3).coerceAtLeast(30)

    /** Выполняет [work] не дольше [seconds]; по истечении [LoadTimeoutException], а брошенный поток доработает сам, когда закроют соединение. */
    fun <T> limit(seconds: Int = loadSeconds, work: () -> T): T {
        val future = CompletableFuture.supplyAsync(work, executor)
        try {
            return await(future, seconds)
        } catch (e: TimeoutException) {
            throw LoadTimeoutException(seconds)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    private fun <T : AutoCloseable> abandon(future: CompletableFuture<T>) {
        future.whenComplete { r, _ -> runCatching { r?.close() } }
    }
}
