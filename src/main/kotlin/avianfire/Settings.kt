package avianfire

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** Как менять регистр литерального текста шаблона (подставляемые имена не затрагиваются). */
@Serializable
enum class CaseMode { AS_IS, FIRST_UPPER, UPPER, LOWER, NAME_CASE }

/** Чем раскрывается шаблон: клавишей Tab, сочетанием Ctrl/⌘+J или пробелом. */
@Serializable
enum class TemplateKey { TAB, SHORTCUT_J, SPACE }

@Serializable
class Template(
    var name: String,
    var expansion: String,
    var enabled: Boolean = true,
    var caseMode: CaseMode = CaseMode.AS_IS,
) {
    fun copy() = Template(name, expansion, enabled, caseMode)
}

/** Как показывать значения в таблицах результатов (шаблоны чисел `DecimalFormat`, даты и времени `DateTimeFormatter`). */
@Serializable
class GridSettings(
    var intFormat: String = "#,##0",
    var decFormat: String = "#,##0.000",
    /** У NUMERIC/DECIMAL брать число знаков после запятой из масштаба поля, а не из шаблона. */
    var useScale: Boolean = true,
    var dateTimeFormat: String = "dd.MM.yyyy HH:mm:ss",
    var dateFormat: String = "dd.MM.yyyy",
    var timeFormat: String = "HH:mm:ss",
    /** Ширина строковых столбцов в символах (0: по содержимому). */
    var stringWidth: Int = 0,
    var nullText: String = "<null>",
    var nullColor: String = "#E53935",
    /** Поля NOT NULL выделять жирным шрифтом. */
    var notNullBold: Boolean = false,
    /** Сколько знаков после запятой показывать у чисел с плавающей точкой (DOUBLE, FLOAT): шаблон задаёт минимум, это предел; полное значение видно в подсказке. */
    var maxFraction: Int = 6,
) {
    fun copy() = GridSettings(intFormat, decFormat, useScale, dateTimeFormat, dateFormat, timeFormat, stringWidth, nullText, nullColor, notNullBold, maxFraction)
}

/** Вид уведомлений одного рода: цвет плашки и текста, жирность, время до автозакрытия. */
@Serializable
class NoticeStyle(var background: String, var textColor: String = "#FFFFFF", var bold: Boolean = true, var seconds: Int = 2, var windowSeconds: Int = 4) {
    fun copy() = NoticeStyle(background, textColor, bold, seconds, windowSeconds)
}

/** Правило открытия файла в SFTP: [patterns] маски имён через запятую (`*.sql, *.txt`), [program] пусто: встроенный редактор, `system`: программа системы по умолчанию, иначе программа или приложение. */
@Serializable
class FileOpener(var patterns: String = "", var program: String = "") {
    fun copy() = FileOpener(patterns, program)
}

/**
 * Настройки SFTP: с какой стороны сервер, скрытые файлы по сторонам и чем открывать файлы: правило для типа файла (если подходит
 * несколько, берётся первое в списке), а для остальных файлов [defaultProgram].
 */
@Serializable
class SftpSettings(
    var serverLeft: Boolean = true,
    /** Показывать скрытые файлы (имена с точки) в панели сервера и в панели этого компьютера; запоминается при переключении в меню панели. */
    var showHiddenServer: Boolean = true,
    var showHiddenLocal: Boolean = true,
    var openers: MutableList<FileOpener> = mutableListOf(),
    /** Сколько передач идёт одновременно (у каждой свой канал SFTP); 0 в старом файле настроек значит «по умолчанию». */
    var parallelTransfers: Int = DEFAULT_PARALLEL,
    /** Чем открывать файлы, на которые нет правила: пусто это встроенный редактор (двоичные и очень большие файлы открывает программа системы), `system` программа системы, иначе программа или приложение. */
    var defaultProgram: String = "",
    /** Программа, выбранная вручную в списке «Программа по умолчанию»: помнится, пока не выбрана другая или не убрана крестиком. */
    var customProgram: String = "",
    /** Какие папки помнить между открытиями вкладки SFTP: `none`, `server`, `local`, `both`. */
    var rememberDirs: String = "local",
    /** Последняя рабочая папка этого компьютера. */
    var lastLocalDir: String = "",
    /** Последняя рабочая папка на каждом сервере (по номеру сервера). */
    var lastServerDirs: MutableMap<String, String> = mutableMapOf(),
) {
    fun copy() = SftpSettings(serverLeft, showHiddenServer, showHiddenLocal, openers.map { it.copy() }.toMutableList(), parallelTransfers, defaultProgram, customProgram, rememberDirs, lastLocalDir, lastServerDirs.toMutableMap())
    val remembersLocal: Boolean get() = rememberDirs == "local" || rememberDirs == "both"
    val remembersServer: Boolean get() = rememberDirs == "server" || rememberDirs == "both"

    /** Число одновременных передач с учётом пределов. */
    fun parallel(): Int = (if (parallelTransfers <= 0) DEFAULT_PARALLEL else parallelTransfers).coerceIn(1, MAX_PARALLEL)

    companion object {
        const val DEFAULT_PARALLEL = 2
        const val MAX_PARALLEL = 8
    }


    /** Первое правило, под маску которого подходит имя файла [name]; `null`, если подходящего нет. */
    fun openerFor(name: String): FileOpener? = openers.firstOrNull { o ->
        o.patterns.split(',', ';', ' ').map { it.trim() }.filter { it.isNotEmpty() }.any { globMatches(it, name) }
    }

    private fun globMatches(glob: String, name: String): Boolean {
        val re = glob.map { when (it) { '*' -> ".*"; '?' -> "."; else -> Regex.escape(it.toString()) } }.joinToString("")
        return Regex(re, RegexOption.IGNORE_CASE).matches(name)
    }
}

/** Настройки временных уведомлений: по роду и время для уведомлений окна без вкладки (лог, рабочий стол). */
@Serializable
class NoticeSettings(
    var success: NoticeStyle = NoticeStyle("#2E7D32", seconds = 2, windowSeconds = 4),
    var warning: NoticeStyle = NoticeStyle("#CC7A00", seconds = 2, windowSeconds = 4),
    var error: NoticeStyle = NoticeStyle("#C62828", seconds = 2, windowSeconds = 4),
    /** Где показывать: уведомления вкладки и уведомления окна без вкладки ([NoticePosition.name]). */
    var tabPosition: String = NoticePosition.TOP_CENTER.name,
    var windowPosition: String = NoticePosition.TOP_CENTER.name,
) {
    fun copy() = NoticeSettings(success.copy(), warning.copy(), error.copy(), tabPosition, windowPosition)

    fun position(window: Boolean) = runCatching { NoticePosition.valueOf(if (window) windowPosition else tabPosition) }.getOrDefault(NoticePosition.TOP_CENTER)

    fun of(level: NoticeLevel) = when (level) {
        NoticeLevel.SUCCESS -> success
        NoticeLevel.WARNING -> warning
        NoticeLevel.ERROR -> error
    }
}

@Serializable
class Settings(
    var language: String = "ru",
    var author: String = System.getProperty("user.name") ?: "",
    var templateKey: TemplateKey = TemplateKey.TAB,
    var templates: MutableList<Template> = DefaultTemplates.create(),
    /** Переопределённые горячие клавиши: имя действия -> `mod+shift+75` (см. [Hotkeys.encode]). */
    var hotkeys: MutableMap<String, String> = mutableMapOf(),
    /** Цвета подсветки по группам лексем (см. [SyntaxStyleSpec.encode]); не заданные берутся по умолчанию. */
    var syntaxColors: MutableMap<String, String> = mutableMapOf(),
    /** Подсвечивать остальные вхождения выделенного слова или строки. */
    var editorOccurrences: Boolean = true,
    var occurrenceColor: String = DefaultEditorColors.WORD,
    var literalColor: String = DefaultEditorColors.LITERAL,
    /** Сколько последних запусков процедуры или функции помнить (0: не хранить). */
    var runHistorySize: Int = 5,
    /** Сколько последних запросов помнить в истории каждой вкладки SQL-редактора (0: не хранить). */
    var sqlHistorySize: Int = 25,
    /** Последняя папка выбора файла по назначению (`sql`, `csv`, `log`). */
    var lastDirs: MutableMap<String, String> = mutableMapOf(),
    /** При подключении к базе открывать вкладки, которые были открыты в прошлый раз. */
    var restoreWorkspace: Boolean = true,
    /** Где вкладки открытых объектов: [TabsPlacement.name]. */
    var tabsPlacement: String = TabsPlacement.TOP.name,
    /** Сколько строк результата запроса читать за один раз (первая порция и кнопка «Ещё»). */
    var fetchChunk: Int = 1000,
    /** Предел строк в таблице результата; дальше чтение прекращается. */
    var maxResultRows: Int = 1_000_000,
    var grid: GridSettings = GridSettings(),
    /** Форматтер кода: ширина отступа и регистр слов по группам ([TextCase.name]). */
    var formatIndent: Int = 4,
    var formatKeywords: String = TextCase.LOWER.name,
    var formatTypes: String = TextCase.LOWER.name,
    var formatFunctions: String = TextCase.KEEP.name,
    var formatConstants: String = TextCase.UPPER.name,
    var formatObjects: String = TextCase.KEEP.name,
    /** Для видов объектов со вкладкой-списком: true показывать все объекты базы, false только те, на которые щёлкнули в дереве; нет записи: умолчание [listsAll]. */
    var objectLists: MutableMap<String, Boolean> = mutableMapOf(),
    /** Сколько секунд ждать подключения к базе (потом «не удалось подключиться»). */
    var connectTimeoutSeconds: Int = 20,
    /** Формат `#date` и `#time` в шаблонах (шаблоны Java). */
    var templateDateFormat: String = "dd.MM.yyyy",
    var templateTimeFormat: String = "HH:mm:ss",
    /** Шрифт редакторов кода: семейство и размер (по умолчанию встроенный AvianFire Mono, одинаковый на всех ОС). */
    var editorFontFamily: String = "AvianFire Mono",
    var editorFontSize: Int = 14,
    /** Шрифт интерфейса (дерево, вкладки, формы, таблицы): семейство и размер; по умолчанию встроенный AvianFire Sans, пусто значит системный. Применяется после перезапуска. */
    var uiFontFamily: String = "AvianFire Sans",
    var uiFontSize: Int = 13,
    /** Положение и размер окна «Базы данных»: `x,y,ширина,высота` (пусто: по умолчанию). */
    var registryBounds: String = "",
    /** Линия от `begin`/`case` или скобки под курсором к паре (1 px, цвет слова открытия). */
    var editorBlocks: Boolean = true,
    /** Цвет строки с курсором. */
    var currentLineColor: String = DefaultEditorColors.CURRENT_LINE,
    /** Сетка отступов в редакторах: вертикальные линии через каждые [gridStep] символов (кроме нулевой колонки), заметность 0..100 %, стиль [GridStyle.name]. */
    var indentGrid: Boolean = true,
    var gridStep: Int = 4,
    var gridAlpha: Int = 20,
    var gridStyle: String = GridStyle.DOTTED.name,
    /** Задержка автоматического открытия подсказок в миллисекундах (0: само не открывается, только Ctrl+Пробел); слово должно быть не короче [autoCompleteChars] символов, после точки хватает точки. */
    var autoCompleteDelay: Int = 100,
    var autoCompleteChars: Int = 3,
    /** Редактор запросов закрывает транзакцию сам после запроса, который не менял данные (иначе она остаётся открытой до «Коммит» или «Откат»). */
    var closeCleanTransaction: Boolean = true,
    /** Запрос без результата (DML, процедура): какую вкладку показать после выполнения, [AfterNoResult.name]. */
    var afterNoResult: String = AfterNoResult.DETAILS.name,
    /** Где крестик закрытия у вкладок объектов и кнопок баз: [CloseSide.name]. */
    var closeSide: String = CloseSide.AUTO.name,
    /** Порядок полей в списке после точки (`алиас.`, `new.`, `old.`): [FieldOrder.name]. */
    var fieldOrder: String = FieldOrder.ALPHABET.name,
    /** Tab в редакторах кода вставляет [tabWidth] пробелов (иначе символ табуляции); ширина табуляции в колонках; рисовать ли символы табуляции стрелкой. */
    var tabAsSpaces: Boolean = true,
    var tabWidth: Int = 4,
    var showTabs: Boolean = true,
    var notices: NoticeSettings = NoticeSettings(),
    var sftp: SftpSettings = SftpSettings(),
    /** При запуске проверять на GitHub, нет ли новой версии (`UpdateCheck`). */
    var checkUpdates: Boolean = true,
    /** Версия, о которой не напоминать (плашка обновления её не показывает); пусто: ничего не пропущено. */
    var skippedVersion: String = "",
    /** Чем поднимать VPN L2TP, [VpnEngine.name], и свои пути к программам (пусто: искать самим), [VpnTools]. */
    var vpnEngine: String = VpnEngine.AUTO.name,
    var vpn2portPath: String = "",
    var dockerPath: String = "",
) {
    fun copy() = Settings(
        language, author, templateKey, templates.map { it.copy() }.toMutableList(), hotkeys.toMutableMap(), syntaxColors.toMutableMap(),
        editorOccurrences, occurrenceColor, literalColor, runHistorySize, sqlHistorySize, lastDirs.toMutableMap(), restoreWorkspace, tabsPlacement, fetchChunk, maxResultRows, grid.copy(), formatIndent, formatKeywords, formatTypes, formatFunctions, formatConstants, formatObjects, objectLists.toMutableMap(), connectTimeoutSeconds, templateDateFormat, templateTimeFormat, editorFontFamily, editorFontSize, uiFontFamily, uiFontSize, registryBounds, editorBlocks, currentLineColor, indentGrid, gridStep, gridAlpha, gridStyle, autoCompleteDelay, autoCompleteChars, closeCleanTransaction, afterNoResult, closeSide, fieldOrder, tabAsSpaces, tabWidth, showTabs, notices.copy(), sftp.copy(), checkUpdates, skippedVersion, vpnEngine, vpn2portPath, dockerPath,
    )

    /** Показывать во вкладке-списке все объекты вида [kind] (по умолчанию все только исключения). */
    fun listsAll(kind: Kind): Boolean = objectLists[kind.name] ?: (kind == Kind.EXCEPTIONS)

    /** Настройки форматтера; [objectNames] это имена объектов подключённой базы (строчными). */
    fun formatOptions(objectNames: Set<String> = emptySet()): FormatOptions {
        fun case(name: String, default: TextCase) = runCatching { TextCase.valueOf(name) }.getOrDefault(default)
        return FormatOptions(
            formatIndent.coerceIn(1, 16), case(formatKeywords, TextCase.LOWER), case(formatTypes, TextCase.LOWER),
            case(formatFunctions, TextCase.KEEP), case(formatConstants, TextCase.UPPER), case(formatObjects, TextCase.KEEP), objectNames,
        )
    }

    /** Значения, сохранённые прежними версиями (`TOP_FULL`, `BOTTOM_FULL`), читаются как сверху или снизу. */
    val afterNoResultMode: AfterNoResult get() = AfterNoResult.entries.firstOrNull { it.name == afterNoResult } ?: AfterNoResult.DETAILS
    /** Крестик закрытия слева (вместо значка при наведении): по настройке, а при «как в системе» слева везде, кроме Windows. */
    val closeOnLeft: Boolean get() = when (CloseSide.entries.firstOrNull { it.name == closeSide } ?: CloseSide.AUTO) {
        CloseSide.LEFT -> true
        CloseSide.RIGHT -> false
        CloseSide.AUTO -> !System.getProperty("os.name", "").lowercase().contains("win")
    }
    val placement: TabsPlacement get() = if (tabsPlacement.startsWith("BOTTOM")) TabsPlacement.BOTTOM else TabsPlacement.TOP
}

/** Вид линий сетки отступов. */
enum class GridStyle(val key: String) {
    SOLID("editor.grid.style.solid"),
    DOTTED("editor.grid.style.dotted"),
    DASHED("editor.grid.style.dashed"),
}

/** Куда переключаться после запроса, который ничего не вернул: на «Анализ», на «Подробно» или остаться на вкладке запроса (там появляется панель «Итого»). */
enum class AfterNoResult(val key: String) {
    ANALYSIS("settings.afterNoResult.analysis"),
    DETAILS("settings.afterNoResult.details"),
    STAY("settings.afterNoResult.stay"),
}

/** Порядок полей в подсказке после точки: по алфавиту или как в таблице. */
enum class FieldOrder(val key: String) {
    ALPHABET("settings.fieldOrder.alphabet"),
    TABLE("settings.fieldOrder.table"),
}

/** Место крестика закрытия: «как в системе» это слева на macOS и Linux, справа на Windows. */
enum class CloseSide(val key: String) {
    AUTO("settings.closeSide.auto"),
    LEFT("settings.closeSide.left"),
    RIGHT("settings.closeSide.right"),
}

/** Расположение строки вкладок открытых объектов: на всю ширину окна, над или под деревом объектов и областью редактора. */
enum class TabsPlacement(val bottom: Boolean, val key: String) {
    TOP(false, "settings.tabs.top"),
    BOTTOM(true, "settings.tabs.bottom"),
}

/** Цвета редактора по умолчанию (`#RRGGBB`). */
object DefaultEditorColors {
    const val WORD = "#B4F5A4"
    const val LITERAL = "#80FFFF"
    const val CURRENT_LINE = "#FFFFAA"

    fun parse(text: String, fallback: String): java.awt.Color =
        try { java.awt.Color.decode(text) } catch (_: Exception) { java.awt.Color.decode(fallback) }

    fun encode(c: java.awt.Color) = String.format("#%06X", c.rgb and 0xFFFFFF)
}

object DefaultTemplates {
    private fun tpl(name: String, expansion: String) = Template(name, expansion)

    fun create(): MutableList<Template> = mutableListOf(
        tpl("if", "if (|) then\nbegin\n  \nend"),
        tpl("ife", "if (|) then\nbegin\n  \nend\nelse\nbegin\n  \nend"),
        tpl("ist", "insert into # (~{ #,}^)\nvalues (~{ ,}^)"),
        tpl("sel", "select~{ #,}^\nfrom #\nwhere |"),
        tpl("ex", "execute block\nas\nbegin\n  |\nend"),
        tpl("dcl", "declare variable |;"),
        tpl("toc", "type of column |"),
        tpl("nn", "NOT NULL"),
        tpl("me", "/* #author #date */"),
    )
}

object SettingsStore {
    private val json = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }
    private val file: Path = AppDirs.file("settings.json")
    private val listeners = mutableListOf<() -> Unit>()

    var current: Settings = Settings()
        private set

    /** Файл настроек уже был при запуске (иначе это первый запуск: можно предложить перенос из IBExpert). */
    var existedAtStart = false
        private set

    fun load() {
        existedAtStart = Files.exists(file)
        if (!Files.exists(file)) {
            current = Settings()
            return
        }
        current = try {
            json.decodeFromString<Settings>(Files.readString(file))
        } catch (e: Exception) {
            Files.move(file, file.resolveSibling("settings.json.bad"), StandardCopyOption.REPLACE_EXISTING)
            Settings()
        }
    }

    /** Применяет и сохраняет настройки, уведомляет подписчиков (например, открытые редакторы). */
    fun apply(settings: Settings) {
        current = settings
        write(settings)
        listeners.toList().forEach { it() }
    }

    private fun write(settings: Settings) {
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling("settings.json.tmp")
        Files.writeString(tmp, json.encodeToString(settings))
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /** Запоминает папку выбора файла; подписчики не уведомляются (это не настройка поведения), ошибка записи не мешает работе. */
    fun rememberDir(key: String, dir: java.io.File) {
        if (current.lastDirs[key] == dir.absolutePath) return
        current.lastDirs[key] = dir.absolutePath
        try { write(current) } catch (_: Exception) { }
    }

    /** Запоминает настройки раздела «VPN L2TP»; подписчики не уведомляются. */
    fun rememberVpnTools(engine: VpnEngine, vpn2portPath: String, dockerPath: String) {
        current.vpnEngine = engine.name; current.vpn2portPath = vpn2portPath; current.dockerPath = dockerPath
        write(current)
    }

    /** Запоминает выбор галочки «Закрывать транзакцию без изменений» (новые вкладки начинают с него); подписчики не уведомляются. */
    fun rememberCloseCleanTransaction(on: Boolean) {
        if (current.closeCleanTransaction == on) return
        current.closeCleanTransaction = on
        try { write(current) } catch (_: Exception) { }
    }

    /** Запоминает положение и размер окна «Базы данных»; подписчики не уведомляются, ошибка записи не мешает работе. */
    fun rememberRegistryBounds(r: java.awt.Rectangle) {
        val text = "${r.x},${r.y},${r.width},${r.height}"
        if (current.registryBounds == text) return
        current.registryBounds = text
        try { write(current) } catch (_: Exception) { }
    }

    /** Записывает текущие настройки, как они есть (например, чтобы файл появился и первый запуск больше не считался первым). */
    fun saveCurrent() { try { write(current) } catch (_: Exception) { } }

    fun addListener(l: () -> Unit) { listeners += l }

    fun removeListener(l: () -> Unit) { listeners -= l }
}
