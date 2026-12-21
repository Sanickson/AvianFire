package avianfire

/**
 * Временное отключение процедуры или триггера: тело заменяется пустым `begin end`, а исходный текст остаётся в самом объекте
 * в строках-комментариях с меткой [MARKER]. Зависимости (на поле, таблицу, другие процедуры) при этом исчезают, объект под ними
 * можно менять или удалять, а потом найти отключённые объекты по метке и вернуть текст ([restore]).
 *
 * Умеет и возвращать объекты, закомментированные в IBExpert: он оборачивает живой код в `/*$$IBE$$ … $$IBE$$*/` (комментарии самого
 * текста остаются снаружи), а в конец дописывает `SUSPEND;` или `EXIT;`, чтобы процедура осталась рабочей.
 */
object DisabledObjects {
    const val MARKER = "AVIANFIRE-DISABLED"

    /** Прежняя метка (проект назывался FBExpert): объекты, отключённые старыми версиями, по-прежнему считаются отключёнными. */
    private const val LEGACY_MARKER = "FBX-DISABLED"
    private const val LINE_PREFIX = "--|"

    fun isDisabled(source: String) = MARKER in source || LEGACY_MARKER in source || IBE_OPEN in source

    private const val IBE_OPEN = "/*\$\$IBE\$\$"
    private const val IBE_CLOSE = "\$\$IBE\$\$*/"
    private val ibeTail = Regex("^[ \\t]*(?:suspend|exit)[ \\t]*;", RegexOption.IGNORE_CASE)

    /** Тело-заглушка вместо [source] (текст после заголовка, у триггера вместе с `AS`). */
    fun stubBody(source: String, suspend: Boolean = false): String = buildString {
        append("-- ").append(MARKER).append(": ").append(t("disabled.note")).append('\n')
        source.trim('\r', '\n').trimEnd().lineSequence().forEach { append(LINE_PREFIX).append(' ').append(it.trimEnd('\r')).append('\n') }
        // у процедуры с выходными параметрами пустое тело не компилируется в вызывающих (`FOR SELECT … FROM`): нужен SUSPEND
        append(if (suspend) "begin\n    suspend;\nend" else "begin\nend")
    }

    private fun returnsRows(r: RoutineInfo) = r.kind == RoutineKind.PROCEDURE && r.outputs.isNotEmpty()

    private val headerRows = Regex("^\\s*(?:create\\s+(?:or\\s+alter\\s+)?|alter\\s+|recreate\\s+)?procedure\\b[^;]*?\\breturns\\s*\\(", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    /** Исходный текст из заглушки или null, если объект не отключён. */
    fun restore(source: String): String? {
        if (!isDisabled(source)) return null
        if (MARKER !in source && LEGACY_MARKER !in source) return restoreIbExpert(source)
        val lines = source.lineSequence().map { it.trimEnd('\r') }.filter { it.startsWith(LINE_PREFIX) }
            .map { it.removePrefix(LINE_PREFIX).removePrefix(" ") }.toList()
        return if (lines.isEmpty()) null else lines.joinToString("\n")
    }

    /** Текст, закомментированный IBExpert: метки снимаются, дописанные им `SUSPEND;`/`EXIT;` после последней метки убираются. */
    private fun restoreIbExpert(source: String): String? {
        val last = source.lastIndexOf(IBE_CLOSE)
        if (last < 0) return null
        val tail = source.substring(last + IBE_CLOSE.length)
        val added = ibeTail.find(tail)
        val text = source.substring(0, last + IBE_CLOSE.length) + (if (added != null) tail.substring(added.range.last + 1) else tail)
        val out = ArrayList<String>()
        for (line in text.split("\n")) {
            if (IBE_OPEN !in line && IBE_CLOSE !in line) { out += line; continue }
            val cleaned = line.replace(IBE_OPEN, "").replace(IBE_CLOSE, "").trimEnd(' ', '\t', '\r')
            // строка состояла только из меток (и дописанного оператора): пустая строка вместо неё не нужна
            if (cleaned.isNotBlank()) out += cleaned + (if (line.endsWith("\r")) "\r" else "")
        }
        return out.joinToString("\n").trim('\r', '\n').ifBlank { null }
    }

    /** Скрипт, который отключает триггер; null, если он уже отключён. */
    fun disableTrigger(t: TriggerInfo): String? {
        if (isDisabled(t.source)) return null
        return Ddl.wrapTerm(Ddl.triggerHeader(t) + "\nAS\n" + stubBody(t.source))
    }

    /** Скрипт, который возвращает отключённому триггеру исходный текст; null, если он не отключён. */
    fun enableTrigger(t: TriggerInfo): String? {
        val original = restore(t.source) ?: return null
        return Ddl.wrapTerm(Ddl.triggerHeader(t) + "\nAS\n" + original)
    }

    /** Скрипт, который возвращает отключённой процедуре или функции исходный текст; null, если она не отключена. */
    fun enableProcedure(r: RoutineInfo): String? {
        val original = restore(r.source) ?: return null
        return Ddl.wrapTerm(Ddl.routineHeader(r.kind, r.name, r.inputs, r.outputs, r.returns, deterministic = r.deterministic) + "\n" + original)
    }

    /** Скрипт, который отключает процедуру; null, если она уже отключена. */
    fun disableProcedure(r: RoutineInfo): String? {
        if (isDisabled(r.source)) return null
        return Ddl.wrapTerm(Ddl.routineHeader(r.kind, r.name, r.inputs, r.outputs, r.returns, deterministic = r.deterministic) + "\n" + stubBody(r.source, returnsRows(r)))
    }

    /**
     * Текст объекта с закомментированным телом (заголовок остаётся, всё после `AS` уходит в комментарии, вместо него пустой `begin end`);
     * null, если объект уже отключён. [Failure] с причиной, если заголовок не удалось разобрать.
     */
    fun disableText(text: String): String? {
        if (isDisabled(text)) return null
        val (head, rest) = RoutineParser.splitHeader(text) ?: throw IllegalArgumentException(t("routine.cannotSplit"))
        return head.trimEnd() + "\n" + stubBody(rest, headerRows.containsMatchIn(head))
    }

    /** Текст объекта с возвращённым телом; null, если объект не отключён. */
    fun enableText(text: String): String? {
        if (!isDisabled(text)) return null
        val (head, rest) = RoutineParser.splitHeader(text) ?: throw IllegalArgumentException(t("routine.cannotSplit"))
        val original = restore(rest) ?: return null
        return head.trimEnd() + "\n" + original
    }
}
