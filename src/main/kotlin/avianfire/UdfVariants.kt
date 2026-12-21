package avianfire

/**
 * Выбранный вариант замены: скрипт отказа строится только по вызовам, подходящим под него, остальные вызовы остаются как есть
 * ([Translation.Skip]). [conditions] условия всех вариантов по порядку (последний обычно без условий, «в остальных случаях»), [index] выбранный.
 * Вызов принадлежит первому варианту, чьи условия он выполняет (как выбирает вариант [UdfTemplate.substitute]).
 */
class VariantChoice(val index: Int, val conditions: List<Map<Int, UdfTemplate.ArgKind>>) {
    private fun matches(cond: Map<Int, UdfTemplate.ArgKind>, args: List<CallArg>) = cond.all { (n, k) -> args.getOrNull(n - 1)?.let { k.matches(it) } == true }

    fun accepts(args: List<CallArg>): Boolean {
        if (!matches(conditions[index], args)) return false
        return (0 until index).none { matches(conditions[it], args) }
    }

    /** Правило, которое переводит только вызовы выбранного варианта, остальные оставляет. */
    fun restrict(rule: UdfRule): UdfRule =
        UdfRule(rule.name, rule.arity, rule.minVersion, rule.helpers, rule.optionalHelpers, rule.proposalNote, rule.variants, rule.alternative) { ctx, a ->
            if (accepts(a)) rule.translate(ctx, a) else Translation.Skip
        }
}

/** Вариант замены для меню «Скрипт для условия»: [label] подпись и [conditions] условия. */
class VariantInfo(val label: String, val conditions: Map<Int, UdfTemplate.ArgKind>)

object UdfVariants {
    /** Варианты шаблона пользователя или альтернативы; один вариант (без условий) это пустой список: выбирать не из чего. */
    fun of(template: String): List<VariantInfo> =
        UdfTemplate.parse(template).map { VariantInfo(label(it.conditions, "i"), it.conditions) }.takeIf { it.size > 1 } ?: emptyList()

    /** Варианты нашего правила ([UdfRule.variants]) с теми же подписями, что в образце замены; последним «в остальных случаях». */
    fun of(rule: UdfRule): List<VariantInfo> {
        if (rule.variants.isEmpty()) return emptyList()
        return rule.variants.map { VariantInfo(label(it.conditions), it.conditions) } + VariantInfo(label(emptyMap()), emptyMap())
    }

    /** Подпись варианта шаблона: «Если :p1 — непустая строка (литерал)» или «В остальных случаях». */
    fun label(conditions: Map<Int, UdfTemplate.ArgKind>, prefix: String = "p"): String =
        (if (conditions.isEmpty()) t("udf.variant.otherwise") else UdfRetireDialog.conditionText(conditions, prefix)).removeSuffix(":")
}
