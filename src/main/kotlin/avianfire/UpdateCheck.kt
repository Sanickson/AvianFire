package avianfire

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import javax.swing.SwingUtilities

/**
 * Проверка новой версии: при запуске один запрос к публичному API GitHub (последний выпуск репозитория). Без авторизации и без данных
 * пользователя (в запросе только общее имя клиента). Приложение ничего не скачивает и не ставит: по щелчку открывается страница выпуска.
 * Ошибки сети молча игнорируются. Выключается галочкой в настройках (`Settings.checkUpdates`).
 */
object UpdateCheck {
    const val REPO = "Sanickson/AvianFire"
    private const val API = "https://api.github.com/repos/$REPO/releases/latest"
    private const val PAGE_PREFIX = "https://github.com/$REPO/"

    /** Выпуск на GitHub: версия без `v` и страница, где его скачать. */
    data class Release(val version: String, val url: String)

    /** Состояние проверки. */
    enum class Status { NEVER, CHECKING, OK, FAILED }

    /** Последний выпуск, который вернул GitHub (новее текущей версии или нет); читать и менять только в потоке Swing. */
    var latest: Release? = null
        private set
    var status: Status = Status.NEVER
        private set
    private val listeners = mutableListOf<() -> Unit>()

    /** Выпуск новее текущей версии (даже если пользователь его пропустил). */
    val newer: Release? get() = latest?.takeIf { isNewer(it.version, AppVersion.VERSION) }

    /** Выпуск, о котором надо напоминать: новее текущей версии и не пропущен. */
    val available: Release? get() = newer?.takeIf { !isSkipped(it.version) }

    fun isSkipped(version: String): Boolean = SettingsStore.current.skippedVersion.removePrefix("v") == version.removePrefix("v")

    /** Версия сборки сравнима с выпусками (не `dev`). */
    val comparable: Boolean get() = parse(AppVersion.VERSION) != null

    fun onChange(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }
    /** Сообщает подписчикам (плашке, окну «Обновление»), что что-то изменилось, в том числе настройки. */
    fun changed() = listeners.toList().forEach { it() }

    /** Пропускает версию (напоминаний о ней не будет) или, с пустым [version], снимает пропуск. */
    fun skip(version: String) {
        SettingsStore.apply(SettingsStore.current.copy().also { it.skippedVersion = version.removePrefix("v") })
        changed()
    }

    /** Включает или выключает автоматическую проверку; при включении проверяет сразу, если давно не проверяли. */
    fun setAuto(on: Boolean) {
        SettingsStore.apply(SettingsStore.current.copy().also { it.checkUpdates = on })
        changed()
        if (on) checkIfStale()
    }

    /** `v1.1.11` → [1, 1, 11]; null, если это не номер из чисел через точку (сборка `dev`). */
    fun parse(version: String): List<Int>? {
        val parts = version.trim().removePrefix("v").removePrefix("V").split('.')
        if (parts.isEmpty() || parts.any { it.isEmpty() || !it.all(Char::isDigit) || it.length > 6 }) return null
        return parts.map { it.toInt() }
    }

    /** true, если [latest] новее [current]; при непонятной версии любой из двух false. */
    fun isNewer(latest: String, current: String): Boolean {
        val a = parse(latest) ?: return false
        val b = parse(current) ?: return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** Разбирает ответ API; null, если в нём нет тега или страница выпуска ведёт не на наш репозиторий. */
    fun parseRelease(json: String): Release? {
        val obj = runCatching { Json.parseToJsonElement(json).jsonObject }.getOrNull() ?: return null
        val tag = obj["tag_name"]?.jsonPrimitive?.content ?: return null
        val url = obj["html_url"]?.jsonPrimitive?.content?.takeIf { it.startsWith(PAGE_PREFIX) } ?: return null
        return Release(tag.removePrefix("v"), url)
    }

    /** Последний выпуск с GitHub. Блокирует поток: вызывать из фонового. */
    fun fetchLatest(): Release? {
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).proxy(DriverDownloads.proxySelector()).build()
        val request = HttpRequest.newBuilder(URI.create(API)).timeout(Duration.ofSeconds(15))
            .header("Accept", "application/vnd.github+json").header("User-Agent", AppVersion.NAME).GET().build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        return if (response.statusCode() == 200) parseRelease(response.body()) else null
    }

    /** Не чаще раза в час (с момента прошлой попытки). */
    private const val MIN_INTERVAL_MS = 60L * 60 * 1000
    private var lastAttempt = 0L

    /** Версия для показа: `v1.1.11`; у сборки без номера (`dev`) как есть. */
    fun label(version: String): String = if (parse(version) != null) "v" + version.removePrefix("v") else version

    /**
     * Проверяет в фоне, если автоматическая проверка включена, версия сборки числовая и с прошлой попытки прошло больше часа (вызывается
     * при запуске и при каждом показе окна «Подключения»). Вызывать из потока Swing.
     */
    fun checkIfStale() {
        if (!SettingsStore.current.checkUpdates || !comparable) return
        if (System.currentTimeMillis() - lastAttempt < MIN_INTERVAL_MS) return
        checkNow()
    }

    /** Проверяет сейчас, не глядя на настройку и интервал (кнопка «Проверить сейчас»). Вызывать из потока Swing. */
    fun checkNow() {
        if (status == Status.CHECKING) return
        lastAttempt = System.currentTimeMillis()
        status = Status.CHECKING
        changed()
        Thread({
            val release = runCatching { fetchLatest() }.getOrNull()
            SwingUtilities.invokeLater {
                if (release != null) { latest = release; status = Status.OK } else status = Status.FAILED
                changed()
            }
        }, "update-check").apply { isDaemon = true }.start()
    }

    /** Открывает страницу выпуска в браузере системы. */
    fun open(release: Release) {
        val d = java.awt.Desktop.getDesktop()
        if (java.awt.Desktop.isDesktopSupported() && d.isSupported(java.awt.Desktop.Action.BROWSE)) runCatching { d.browse(URI.create(release.url)) }
    }
}
