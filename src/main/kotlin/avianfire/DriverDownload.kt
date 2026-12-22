package avianfire

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration

/** Драйвер, который можно скачать из приложения: `drivers/<id>/<файл>` в папке настроек, после этого он появляется в списке драйверов базы. */
class DownloadableDriver(val id: String, val title: String, val fileName: String, val url: String, val sha256: String, val note: String)

object DriverDownloads {
    /** Jaybird 5 для Firebird 2.5: Jaybird 6 работает только с 3.0 и новее. Сборка `java11` подходит JVM приложения (17). */
    val jaybird5 = DownloadableDriver(
        id = "fb25",
        title = "Jaybird 5 (Firebird 2.5)",
        fileName = "jaybird-5.0.13.java11.jar",
        url = "https://repo1.maven.org/maven2/org/firebirdsql/jdbc/jaybird/5.0.13.java11/jaybird-5.0.13.java11.jar",
        sha256 = "de0d6c0a2dcd05a5622f13d1074b9a2b6de7df827bf245e799bba6b3f8774d4c",
        note = "Maven Central, org.firebirdsql.jdbc:jaybird:5.0.13.java11",
    )

    val all: List<DownloadableDriver> = listOf(jaybird5)

    /** Прокси из `HTTPS_PROXY` (без пароля), иначе стандартный выбор Java (свойства `https.proxyHost` и `https.proxyPort`). */
    internal fun proxySelector(): java.net.ProxySelector {
        val raw = System.getenv("HTTPS_PROXY") ?: System.getenv("https_proxy")
        val uri = raw?.takeIf { it.isNotBlank() }?.let { runCatching { URI(if ("://" in it) it else "http://$it") }.getOrNull() }
        return if (uri?.host != null) java.net.ProxySelector.of(java.net.InetSocketAddress(uri.host, if (uri.port > 0) uri.port else 8080)) else java.net.ProxySelector.getDefault()
    }

    /** Скачанные драйверы ещё не загружены приложением, пока они не найдены в папке `drivers` (см. [Engines.reload]). */
    fun installed(d: DownloadableDriver): Boolean = Files.isRegularFile(target(d))

    fun target(d: DownloadableDriver): Path = AppDirs.file("drivers").resolve(d.id).resolve(d.fileName)

    /**
     * Скачивает [d] в папку драйверов. Файл сначала пишется во временный, сверяется с контрольной суммой SHA-256, зашитой в приложение
     * (скачанное не запускается без проверки), и только потом ставится на место. Вызывать из фонового потока; [cancelled] проверяется
     * по ходу загрузки. Возвращает путь файла.
     */
    fun download(d: DownloadableDriver, cancelled: () -> Boolean = { false }, progress: (done: Long, total: Long) -> Unit = { _, _ -> }): Path {
        val file = target(d)
        Files.createDirectories(file.parent)
        val part = file.resolveSibling(d.fileName + ".part")
        try {
            val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(15)).proxy(proxySelector()).build()
            val response = client.send(HttpRequest.newBuilder(URI.create(d.url)).timeout(Duration.ofMinutes(2)).GET().build(), HttpResponse.BodyHandlers.ofInputStream())
            check(response.statusCode() == 200) { t("driver.download.http", response.statusCode().toString()) }
            val total = response.headers().firstValueAsLong("Content-Length").orElse(-1)
            val digest = MessageDigest.getInstance("SHA-256")
            response.body().use { input ->
                Files.newOutputStream(part).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        check(!cancelled()) { t("driver.download.cancelled") }
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        done += n
                        progress(done, total)
                    }
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            check(actual == d.sha256) { t("driver.download.checksum", d.fileName) }
            Files.move(part, file, StandardCopyOption.REPLACE_EXISTING)
            return file
        } finally {
            Files.deleteIfExists(part)
        }
    }
}
