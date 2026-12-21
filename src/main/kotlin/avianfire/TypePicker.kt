package avianfire

import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel

/** Поля выбора типа Firebird: тип, длина, точность, масштаб, кодировка, сортировка, подтип BLOB. Общие для диалога поля и редактора домена. */
class TypePicker(private val charsets: List<String>, private val collations: Map<String, List<String>>, version: FbVersion = FbVersion.LATEST) {
    private val types = availableTypes(version)
    private val typeBox = JComboBox(types.toTypedArray())
    private val length = JSpinner(SpinnerNumberModel(100, 1, 32765, 1))
    private val precision = JSpinner(SpinnerNumberModel(18, 1, 38, 1))
    private val scale = JSpinner(SpinnerNumberModel(0, 0, 38, 1))
    private val charset = JComboBox(arrayOf("") + charsets.toTypedArray())
    private val collate = JComboBox<String>()
    private val subtype = JComboBox(arrayOf("0 - Binary", "1 - Text")).apply { isEditable = true }
    private val segment = JSpinner(SpinnerNumberModel(80, 1, 32767, 1))

    /** Строки формы «подпись → поле» для `Forms.grid`. */
    val rows: Array<Pair<String, JComponent>> get() = arrayOf(
        t("col.type") to typeBox, t("col.length") to length, t("col.precision") to precision, t("col.scale") to scale,
        t("col.charset") to charset, t("col.collation") to collate, t("col.subtype") to subtype, t("field.segment") to segment,
    )

    /** Сортировка выбрана (и применима к типу) или пустая строка. */
    val collation: String get() = if (collate.isEnabled) (collate.selectedItem as? String).orEmpty() else ""

    init {
        typeBox.addActionListener { updateControls() }
        charset.addActionListener { fillCollations() }
        select("INTEGER", null, null, null, null, null, null)
    }

    /** Подписка на любое изменение выбора (для обновления предпросмотра). */
    fun onChange(action: () -> Unit) {
        listOf(typeBox, charset, collate, subtype).forEach { it.addActionListener { action() } }
        listOf(length, precision, scale, segment).forEach { it.addChangeListener { action() } }
    }

    fun setEnabled(on: Boolean) {
        listOf<JComponent>(typeBox, length, precision, scale, charset, collate, subtype, segment).forEach { it.isEnabled = on }
        if (on) updateControls()
    }

    /** Заполняет поля по метаданным поля или домена. */
    fun select(baseType: String, length: Int?, precision: Int?, scale: Int?, subType: Int?, charsetName: String?, collation: String?) {
        typeBox.selectedItem = baseType.takeIf { it in types } ?: "INTEGER"
        val text = baseType == "CHAR" || baseType == "VARCHAR"
        if (text) length?.let { this.length.value = it }
        precision?.let { this.precision.value = it }
        scale?.let { this.scale.value = it }
        if (baseType == "BLOB") {
            subtype.selectedItem = when (subType) { 1 -> "1 - Text"; 0, null -> "0 - Binary"; else -> subType.toString() }
            length?.let { segment.value = it }
        }
        charset.selectedItem = charsetName?.takeIf { (text || baseType == "BLOB") && it in charsets } ?: ""
        fillCollations()
        collate.selectedItem = collation ?: ""
        updateControls()
    }

    fun sql(): String {
        val type = typeBox.selectedItem as String
        val cs = (charset.selectedItem as? String).orEmpty()
        val csPart = if (cs.isNotEmpty()) " CHARACTER SET $cs" else ""
        return when (type) {
            "CHAR", "VARCHAR" -> "$type(${length.value})$csPart"
            "NUMERIC", "DECIMAL" -> "$type(${precision.value}, ${scale.value})"
            "BLOB" -> {
                val sub = (subtype.selectedItem as? String).orEmpty().trim().substringBefore(' ').let { if (it.equals("text", true)) "1" else if (it.equals("binary", true)) "0" else it }.ifEmpty { "0" }
                "BLOB SUB_TYPE $sub SEGMENT SIZE ${segment.value}" + if (sub == "1") csPart else ""
            }
            else -> type
        }
    }

    private fun updateControls() {
        if (!typeBox.isEnabled) return
        val type = typeBox.selectedItem as String
        val text = type == "CHAR" || type == "VARCHAR"
        val numeric = type == "NUMERIC" || type == "DECIMAL"
        val blob = type == "BLOB"
        length.isEnabled = text
        precision.isEnabled = numeric; scale.isEnabled = numeric
        charset.isEnabled = text || blob
        collate.isEnabled = text
        subtype.isEnabled = blob; segment.isEnabled = blob
    }

    private fun fillCollations() {
        val cs = charset.selectedItem as? String ?: ""
        collate.removeAllItems()
        collate.addItem("")
        collations[cs.ifEmpty { charsets.firstOrNull() ?: "" }]?.forEach { collate.addItem(it) }
    }
}

private val allTypes = listOf(
    "SMALLINT", "INTEGER", "BIGINT", "FLOAT", "DOUBLE PRECISION", "NUMERIC", "DECIMAL", "DATE", "TIME", "TIMESTAMP",
    "TIME WITH TIME ZONE", "TIMESTAMP WITH TIME ZONE", "CHAR", "VARCHAR", "BLOB", "BOOLEAN", "INT128", "DECFLOAT(16)", "DECFLOAT(34)",
)

/** Типы, которые есть в Firebird [version] (по справочнику слов: `BOOLEAN` с 3.0, `INT128`, `DECFLOAT` и часовые пояса с 4.0). */
fun availableTypes(version: FbVersion): List<String> {
    val known = FirebirdReference.types(version)
    return allTypes.filter { type ->
        when {
            "TIME ZONE" in type -> "zone" in known
            else -> type.substringBefore('(').substringBefore(' ').lowercase() in known
        }
    }
}
