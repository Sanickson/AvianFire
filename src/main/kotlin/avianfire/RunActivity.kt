package avianfire

import javax.swing.Timer

/**
 * Состояние «что-то выполняется» для вкладки: полоска [RunStripe] под панелью кнопок (сразу или после небольшой задержки) и
 * пометка в заголовке вкладки, которая появляется, когда выполнение идёт дольше порога или вкладка не на виду: вместо значка вращение, вместо названия
 * время `м:сс`; по окончании на скрытой вкладке остаётся галочка или красная пометка до её показа.
 * Одна и та же логика у редактора запросов ([SqlTab]) и у редакторов объектов ([ObjectTab]).
 */
class RunActivity(private val showing: () -> Boolean, private val onBusy: (Boolean) -> Unit) {
    /** Состояние для заголовка вкладки: ничего, идёт дольше порога, закончилось не на виду (успех, ошибка или остановка на точке останова в отладке). */
    enum class Badge { NONE, RUNNING, OK, ERROR, PAUSED }

    /** Окно ставит сюда обновление заголовка вкладки: состояние, подпись времени и номер кадра анимации. */
    var onChange: (Badge, String, Int) -> Unit = { _, _, _ -> }

    private var badge = Badge.NONE
    private var startedAt = 0L
    private var tick = 0
    private var failed = false
    private var paused = false
    var running = false
        private set
    private val timer = Timer(120) { showElapsed() }

    /** [silent]: полоска под панелью кнопок не включается (у работы своя полоска, например у чтения для сравнения). */
    fun begin(silent: Boolean = false) {
        if (running) return
        running = true
        failed = false
        paused = false
        startedAt = System.currentTimeMillis()
        timer.start()
        if (!silent) onBusy(true)
    }

    fun fail() { failed = true }

    /** Выполнение остановилось не в конце, а на точке останова (отладка): вместо галочки пометка паузы. */
    fun pause() { paused = true }

    fun end() {
        if (!running) return
        running = false
        timer.stop()
        onBusy(false)
        // после того, как отработают обработчики результата (они могут показать ошибку)
        javax.swing.SwingUtilities.invokeLater { finish() }
    }

    /** Вкладка снова на виду: пометка о завершении в заголовке больше не нужна. */
    fun seen() {
        if (badge == Badge.OK || badge == Badge.ERROR || badge == Badge.PAUSED) set(Badge.NONE)
    }

    private fun set(value: Badge, time: String = "") {
        badge = value
        onChange(value, time, tick)
    }

    private fun showElapsed() {
        if (!running) return
        val sec = (System.currentTimeMillis() - startedAt) / 1000
        // на виду пометка нужна, только если выполнение затянулось; на скрытой вкладке сразу: в фоне что-то идёт
        if (sec >= SHOW_AFTER_SEC || !showing()) {
            tick++
            set(Badge.RUNNING, format(sec))
        } else if (badge == Badge.RUNNING) {
            set(Badge.NONE) // вернулись на вкладку, а выполнение ещё короткое
        }
    }

    private fun finish() {
        if (badge != Badge.RUNNING) return
        set(if (showing()) Badge.NONE else if (failed) Badge.ERROR else if (paused) Badge.PAUSED else Badge.OK, format((System.currentTimeMillis() - startedAt) / 1000))
    }

    private fun format(sec: Long) = if (sec >= 3600) "%d:%02d:%02d".format(sec / 3600, sec / 60 % 60, sec % 60) else "%d:%02d".format(sec / 60, sec % 60)

    companion object {
        const val SHOW_AFTER_SEC = 3L
    }
}
