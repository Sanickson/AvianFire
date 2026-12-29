import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

import java.nio.file.Files

plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    application
}

group = "avianfire"
// Версия: baseVersion (две цифры, поднимается вручную при каждом публичном релизе) плюс число коммитов после внутреннего тега v<baseVersion>:
// на самом теге 1.1, дальше 1.1.1, 1.1.2 и так далее; без git или без тега просто 1.1.
// В публичном репозитории истории нет, поэтому tools/publish.sh подставляет сюда готовое значение (fixedVersion).
// Попадает в version.properties (AppVersion.kt), имя jar и пакеты jpackage.
val baseVersion = "1.4"
val fixedVersion: String? = "1.4"
fun commitsSinceBaseTag(): Int? = try {
    val p = ProcessBuilder("git", "rev-list", "--count", "v$baseVersion..HEAD").directory(rootDir).redirectErrorStream(true).start()
    val text = p.inputStream.bufferedReader().readText().trim()
    if (p.waitFor() == 0) text.toIntOrNull() else null
} catch (e: Exception) { null }
version = fixedVersion ?: commitsSinceBaseTag()?.takeIf { it > 0 }?.let { "$baseVersion.$it" } ?: baseVersion

repositories {
    mavenCentral()
    // JediTerm (терминал SSH) не опубликован в Maven Central: репозиторий зависимостей JetBrains, только для него
    maven("https://packages.jetbrains.team/maven/p/ij/intellij-dependencies") {
        content { includeGroup("org.jetbrains.jediterm") }
    }
}

dependencies {
    implementation("org.firebirdsql.jdbc:jaybird:6.0.6")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("com.formdev:flatlaf:3.7.2")
    implementation("com.fifesoft:rsyntaxtextarea:4.0.1")
    implementation("com.fifesoft:autocomplete:4.0.0")
    implementation("com.github.javakeyring:java-keyring:1.0.4")
    // Ключи SSH (Ed25519, PEM с passphrase) для туннелей (docs/SERVERS.md): без BouncyCastle библиотека SSH их не читает.
    // Включён в сборку решением 2026-11-24 (около 10 МБ, уменьшение размера отложено)
    implementation("org.bouncycastle:bcprov-jdk18on:1.80")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.80")
    implementation("org.apache.sshd:sshd-core:2.19.0")
    implementation("org.apache.sshd:sshd-sftp:2.19.0") // файлы сервера SSH (SFTP)
    implementation("org.jetbrains.jediterm:jediterm-core:3.76")
    implementation("org.jetbrains.jediterm:jediterm-ui:3.76")
    implementation("org.slf4j:slf4j-nop:2.0.16") // журнал MINA не нужен
    testImplementation(kotlin("test"))
}

application {
    mainClass.set("avianfire.MainKt")
}

val versionDir = layout.buildDirectory.dir("generated/version")
val writeVersion = tasks.register("writeVersion") {
    val out = versionDir.map { it.file("avianfire-version.properties") }
    val v = project.version.toString()
    inputs.property("version", v)
    outputs.file(out)
    // время сборки пишется при каждой сборке (задача не бывает «актуальной»), оно показывается в «О программе»
    outputs.upToDateWhen { false }
    doLast {
        val built = ZonedDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm xxx"))
        out.get().asFile.apply { parentFile.mkdirs(); writeText("version=$v\nbuilt=$built\n") }
    }
}
sourceSets.main { resources.srcDir(versionDir) }
tasks.processResources { dependsOn(writeVersion) }


tasks.test {
    useJUnitPlatform()
    // Тесты не должны читать и менять настоящие настройки, реестр баз и историю в папке настроек приложения
    systemProperty("user.home", layout.buildDirectory.dir("test-home").get().asFile.absolutePath)
    systemProperty("avianfire.dir", layout.buildDirectory.dir("test-home/avianfire").get().asFile.absolutePath)
    // Тестовая JVM со Swing на macOS иначе регистрируется приложением (значок «java» в Dock, путь на bin/java): клик по нему открывает окно
    // Terminal с `java ; exit;`, а завершение записи снимает всю группу процессов (PyCharm, терминал, Claude Code). С этим свойством значка нет
    systemProperty("apple.awt.UIElement", "true")
    // без этого `apple.awt.UIElement` переводит JVM в безоконный режим и тесты с компонентами Swing падают с HeadlessException
    systemProperty("java.awt.headless", "false")
    // Переменные окружения тестов раньше назывались FBX_* (прежнее имя проекта), теперь AVF_*: старые пока подхватываются
    System.getenv().filter { it.key.startsWith("FBX_") }.forEach { (k, v) ->
        val renamed = "AVF_" + k.removePrefix("FBX_")
        if (System.getenv(renamed) == null) environment(renamed, v)
    }
}

// В режиме разработки (gradlew run) в Dock остаётся «java»: имя и значок приложения появятся только при упаковке в .app.

// ---- Упаковка: jlink (свой образ JVM) + jpackage (.app, .dmg, .msi, .deb/.rpm). jpackage собирает только под ОС, на которой запущен. ----
val os = org.gradle.internal.os.OperatingSystem.current()
val packageDir = layout.buildDirectory.dir("package")
val jdkHome: String = System.getenv("JAVA_HOME") ?: System.getProperty("java.home")
fun jdkTool(name: String) = File(jdkHome, "bin/$name" + if (os.isWindows) ".exe" else "").absolutePath

/**
 * Шаблон MSI из jpackage считает установку той же версии «понижением» и отказывает («удалите старую версию»), поэтому пересборку
 * с прежним номером приходится сначала удалять. Берём шаблон `main.wxs` из этого же JDK и разрешаем равную версию в обеих проверках:
 * равная версия попадает в «обновляемые» (`IncludeMaximum`), но не в «более новые» (`IncludeMinimum`); код продукта (`Product Id`) создаётся заново
 * при каждой сборке, иначе при той же версии он совпадает с установленным. Шаблон из JDK не копируется в репозиторий.
 */
fun sameVersionUpgradeResources(root: File, run: (Array<String>) -> Unit): File {
    val dir = File(root, "resources").apply { deleteRecursively(); mkdirs() }
    val extracted = File(root, "wxs-template").apply { deleteRecursively(); mkdirs() }
    run(arrayOf(jdkTool("jimage"), "extract", "--dir", extracted.absolutePath, "--include", "regex:.*/jpackage/internal/resources/main\\.wxs", File(jdkHome, "lib/modules").absolutePath))
    val template = extracted.walkTopDown().firstOrNull { it.name == "main.wxs" } ?: throw GradleException("В JDK не найден шаблон main.wxs для jpackage")
    val upgradeAttr = "IncludeMaximum=\"\$(var.JpUpgradeVersionOnlyDetectUpgrade)\""
    val downgradeAttr = "IncludeMinimum=\"\$(var.JpUpgradeVersionOnlyDetectDowngrade)\""
    // Код продукта jpackage считает от имени и версии: у сборки той же версии он совпадает с установленной и установщик отвечает 1638 («уже установлена другая версия»)
    val productAttr = "Id=\"\$(var.JpProductCode)\""
    val text = template.readText()
    if (upgradeAttr !in text || downgradeAttr !in text || productAttr !in text) throw GradleException("Шаблон main.wxs в этом JDK устроен иначе, правку обновления той же версии нужно обновить в build.gradle.kts")
    File(dir, "main.wxs").writeText(text.replace(upgradeAttr, "IncludeMaximum=\"yes\"").replace(downgradeAttr, "IncludeMinimum=\"no\"").replace(productAttr, "Id=\"*\""))
    return dir
}

val packageIcons = tasks.register<JavaExec>("packageIcons") {
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("avianfire.IconExport")
    args(packageDir.get().dir("icons").asFile.absolutePath)
    outputs.dir(packageDir.get().dir("icons"))
}

val packageApp = tasks.register("packageApp") {
    group = "distribution"
    description = "Собирает приложение с собственной JVM и установщик для текущей ОС (результат в build/package/out)"
    dependsOn(tasks.installDist, packageIcons)
    notCompatibleWithConfigurationCache("запускает внешние процессы")
    doLast {
        val root = packageDir.get().asFile
        val out = File(root, "out").apply { deleteRecursively(); mkdirs() }
        val runtime = File(root, "runtime").apply { deleteRecursively() }
        val lib = File(tasks.installDist.get().destinationDir, "lib")
        // тексты лицензий обязаны идти вместе с программой: всё из lib попадает в установщик
        listOf("LICENSE", "NOTICE").forEach { File(projectDir, it).copyTo(File(lib, it), true) }
        File(projectDir, "licenses").copyRecursively(File(lib, "licenses"), true)
        val ver = project.version.toString()
        // установщики (в первую очередь MSI) ждут major.minor.build: у версии из двух цифр добавляется .0 только в пакете
        val pkgVer = if (ver.count { it == '.' } == 1) "$ver.0" else ver
        fun run(vararg cmd: String) {
            val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText()
            if (p.waitFor() != 0) throw GradleException("Команда завершилась с ошибкой: ${cmd.joinToString(" ")}\n$text")
            if (text.isNotBlank()) logger.info(text)
        }
        fun runOut(vararg cmd: String): String {
            val p = ProcessBuilder(*cmd).redirectErrorStream(false).start()
            val text = p.inputStream.bufferedReader().readText()
            if (p.waitFor() != 0) throw GradleException("Команда завершилась с ошибкой: ${cmd.joinToString(" ")}")
            return text.trim().lines().last().trim() // предупреждения jdeps идут в тот же поток, список модулей в конце
        }

        // Какие модули JDK нужны приложению; jdeps не видит загрузку по имени (ServiceLoader, JDBC, шифры), их добавляем явно
        val jars = lib.listFiles { f -> f.extension == "jar" }!!.map { it.absolutePath }
        val found = runOut(jdkTool("jdeps"), "--print-module-deps", "--ignore-missing-deps", "--multi-release", "17", "--class-path", jars.joinToString(File.pathSeparator), *jars.toTypedArray())
        val modules = (found.split(",").map { it.trim() } + listOf("java.sql", "java.naming", "java.management", "java.logging", "java.prefs", "java.xml", "jdk.crypto.ec", "jdk.unsupported", "java.net.http", "jdk.localedata"))
            .filter { it.isNotEmpty() }.toSortedSet().joinToString(",")
        run(jdkTool("jlink"), "--add-modules", modules, "--strip-debug", "--no-header-files", "--no-man-pages", "--compress", "2", "--output", runtime.absolutePath)

        val icons = File(root, "icons")
        val icon: String? = when {
            os.isMacOsX -> {
                val set = File(root, "AvianFire.iconset").apply { deleteRecursively(); mkdirs() }
                for (s in listOf(16, 32, 128, 256, 512)) {
                    File(icons, "icon_$s.png").copyTo(File(set, "icon_${s}x$s.png"), true)
                    File(icons, "icon_${s * 2}.png").copyTo(File(set, "icon_${s}x$s@2x.png"), true)
                }
                val icns = File(root, "AvianFire.icns")
                run("iconutil", "-c", "icns", set.absolutePath, "-o", icns.absolutePath)
                icns.absolutePath
            }
            os.isLinux -> File(icons, "icon_512.png").absolutePath
            else -> File(icons, "icon.ico").absolutePath
        }

        val common = mutableListOf(
            jdkTool("jpackage"), "--name", "AvianFire", "--app-version", pkgVer, "--vendor", "AvianFire", "--description", "SQL client for Firebird 2.5-5.0",
            "--copyright", "GPL-3.0", "--runtime-image", runtime.absolutePath, "--dest", out.absolutePath,
        )
        if (icon != null) common += listOf("--icon", icon)
        val mainJar = "avianfire-$ver.jar"
        run(*(common + listOf("--type", "app-image", "--input", lib.absolutePath, "--main-jar", mainJar, "--main-class", "avianfire.MainKt",
            "--java-options", "-Dfile.encoding=UTF-8") + when {
            os.isMacOsX -> listOf("--mac-package-name", "AvianFire", "--mac-package-identifier", "io.github.sanickson.avianfire")
            else -> emptyList()
        }).toTypedArray())

        val image = out.listFiles()!!.first { it.name.startsWith("AvianFire") }
        if (os.isMacOsX) {
            // .dmg собирается hdiutil: jpackage оформляет его через AppleScript и Finder, ждёт разрешения в окне и не работает без экрана (CI)
            // Папку не чистим deleteRecursively: она идёт по символической ссылке Applications и удаляет настоящие программы; rm ссылки не разворачивает
            val stage = File(root, "dmg")
            if (stage.exists()) run("rm", "-rf", stage.absolutePath)
            stage.mkdirs()
            run("ditto", image.absolutePath, File(stage, image.name).absolutePath)
            Files.createSymbolicLink(File(stage, "Applications").toPath(), File("/Applications").toPath())
            run("hdiutil", "create", "-volname", "AvianFire $ver", "-srcfolder", stage.absolutePath, "-ov", "-format", "UDZO", File(out, "AvianFire-$ver-${System.getProperty("os.arch")}.dmg").absolutePath)
            run("rm", "-rf", stage.absolutePath) // ссылка Applications не должна оставаться в проекте: IDE идёт по ней и индексирует /Applications
        } else {
            val installer = if (os.isWindows) "msi" else "deb"
            val installerDir = File(root, "installer").apply { deleteRecursively(); mkdirs() }
            // Параметры установщика допустимы только вместе с --type msi/deb, не с app-image
            val installerOptions = if (os.isWindows) listOf("--win-menu", "--win-shortcut", "--win-dir-chooser", "--win-menu-group", "AvianFire", "--win-per-user-install",
                "--win-upgrade-uuid", "3f6c1d52-8b0e-4a77-9c1e-5d2a7b9e4f10", // UUID не менять: по нему новая версия заменяет старую
                "--resource-dir", sameVersionUpgradeResources(root) { run(*it) }.absolutePath)
            else listOf("--linux-deb-maintainer", "avianfire@mail.ru")
            val forInstaller = common.toMutableList().also {
                it[it.indexOf("--dest") + 1] = installerDir.absolutePath
                val i = it.indexOf("--runtime-image") // с готовым образом приложения runtime-image не задаётся
                it.removeAt(i); it.removeAt(i)
            }
            run(*(forInstaller + listOf("--type", installer, "--app-image", image.absolutePath) + installerOptions).toTypedArray())
            installerDir.listFiles()!!.forEach { it.copyTo(File(out, it.name), true) }
        }
        logger.lifecycle("Готово: ${out.absolutePath}")
    }
}
