package avianfire

import kotlinx.serialization.Serializable

/**
 * Шаблоны имён новых объектов базы (задаются в свойствах БД). В шаблоне: `{table}` имя таблицы, `{columns}` поля через `_`.
 * Шаблон без `{columns}`, оканчивающийся на `_`, это начало имени: поля дописываются, когда имя не задано.
 *
 * Хранятся только переопределения: пустое значение означает «по умолчанию», поэтому смена умолчаний в программе
 * доходит до баз, у которых шаблон не меняли.
 */
@Serializable
class NameTemplates(
    var index: String = "",
    var primaryKey: String = "",
    var foreignKey: String = "",
    var unique: String = "",
    var check: String = "",
) {
    val indexTemplate get() = index.ifBlank { DEFAULT_INDEX }
    val primaryKeyTemplate get() = primaryKey.ifBlank { DEFAULT_PRIMARY_KEY }
    val foreignKeyTemplate get() = foreignKey.ifBlank { DEFAULT_FOREIGN_KEY }
    val uniqueTemplate get() = unique.ifBlank { DEFAULT_UNIQUE }
    val checkTemplate get() = check.ifBlank { DEFAULT_CHECK }

    fun forType(type: ConstraintType) = when (type) {
        ConstraintType.PRIMARY -> primaryKeyTemplate
        ConstraintType.UNIQUE -> uniqueTemplate
        ConstraintType.FOREIGN -> foreignKeyTemplate
        ConstraintType.CHECK -> checkTemplate
    }

    companion object {
        const val DEFAULT_INDEX = "{table}_IDX_"
        const val DEFAULT_PRIMARY_KEY = "PK_{table}_{columns}"
        const val DEFAULT_FOREIGN_KEY = "FK_{table}_"
        const val DEFAULT_UNIQUE = "UNQ_{table}_"
        const val DEFAULT_CHECK = "CHK_{table}_"

        /** Значение для хранения: совпадающее с умолчанием не записывается. */
        fun override(text: String, default: String) = text.trim().takeIf { it.isNotEmpty() && it != default } ?: ""

        /** Начало имени для формы: шаблон без полей. */
        fun prefix(template: String, table: String) = template.replace("{table}", table).replace("{columns}", "")

        /** Готовое имя по шаблону и полям. */
        fun name(template: String, table: String, columns: List<String>): String {
            val joined = columns.joinToString("_")
            if ("{columns}" in template) return template.replace("{table}", table).replace("{columns}", joined)
            val start = prefix(template, table)
            return if (start.endsWith("_")) start + joined else start
        }
    }
}
