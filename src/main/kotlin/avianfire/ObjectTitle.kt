package avianfire

import java.awt.Dimension
import java.awt.Font
import javax.swing.BorderFactory
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextField

/**
 * Заголовок редактора объекта справа в шапке: кнопка «Обновить», тип («Процедура:») и имя в поле с рамкой. Кнопка это и статус: когда в редакторе
 * есть несохранённые изменения ([modified]), её значок оранжевый, а нажатие возвращает всё из базы ([onRefresh]). Поле только для чтения (серое, имя можно выделить
 * и скопировать), пока владелец не разрешил правку ([editable], например ленивый режим редактора процедуры, где имя это часть формы:
 * тогда поле белое); вид в обоих режимах одинаковый, отличается только цвет.
 */
class ObjectTitle(val field: JTextField = JTextField()) : JPanel(java.awt.BorderLayout()) {
    /** Строка из кнопки, типа и поля: высота как у поля фильтра дерева, всегда у верха шапки (на одной линии с ним и с кнопками шапки). */
    private val row = JPanel(java.awt.GridBagLayout()).apply { isOpaque = false }

    private val label = JLabel().apply { font = font.deriveFont(Font.BOLD, 14f) }

    /** Действие кнопки «Обновить» (редактор сам спрашивает подтверждение, если есть несохранённое). */
    var onRefresh: () -> Unit = {}
    private val refresh = Ui.toolButton("refresh", t("action.refresh"), HotkeyAction.REFRESH) { onRefresh() }.apply {
        // кнопка не выше поля: иначе строка выше поля фильтра дерева, и поле имени уходило бы с общей линии
        // и не шире значка с небольшим запасом: кнопка стоит вплотную к названию типа, как его часть
        preferredSize = Dimension((icon?.iconWidth ?: 20) + 8, FIELD_HEIGHT)
    }
    private val poll = javax.swing.Timer(500) { bound?.let { modified = it() } }
    private var bound: (() -> Boolean)? = null

    /** Есть ли в редакторе несохранённые изменения: значок кнопки оранжевый, в подсказке объяснение. */
    var modified: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            refresh.icon = Icons.large(if (value) "refresh-changed" else "refresh")
            // название типа тоже цветом: изменение заметно, даже когда значок мелкий
            label.foreground = if (value) CHANGED else javax.swing.UIManager.getColor("Label.foreground")
            refresh.tipDetail = if (value) t("editor.changed.tip") else null
            refresh.repaint()
        }

    /** Состояние берётся у редактора, пока он на экране (опрос дважды в секунду): для редакторов, где правки копятся в разных разделах. */
    fun bindModified(provider: () -> Boolean) {
        bound = provider
        addHierarchyListener { if (isShowing) poll.start() else poll.stop() }
    }
    private val editableBorder = field.border

    var editable: Boolean = false
        set(value) {
            field = value
            // рамка у поля всегда: в обычном режиме поле серое (FlatLaf рисует так нередактируемое поле), в ленивом белое
            this.field.isEditable = value
            this.field.isOpaque = true
            fit()
        }

    init {
        isOpaque = false
        field.font = field.font.deriveFont(Font.BOLD, 14f)
        // по центру по вертикали: кнопка, название типа и поле стоят на одном уровне
        // сверху 4 px, как у кнопок шапки (и как отступ сверху у поля фильтра дерева): общая линия; снизу 1 px до полоски выполнения
        border = BorderFactory.createEmptyBorder(4, 8, 1, 12)
        // текст поля чуть ниже: у заглавных букв нет подстрочной части, и по умолчанию они стоят ближе к верхней рамке, чем к нижней
        field.margin = java.awt.Insets(FIELD_MARGIN_TOP, 6, FIELD_MARGIN_BOTTOM, 6)
        add(row, java.awt.BorderLayout.NORTH)
        fun place(c: java.awt.Component, x: Int) = row.add(c, java.awt.GridBagConstraints().apply { gridx = x; insets = java.awt.Insets(0, when (x) { 0 -> 0; 1 -> 1; else -> 6 }, 0, 0) })
        place(refresh, 0)
        place(label, 1)
        place(field, 2)
        editable = false
    }

    /** Тип объекта. */
    fun setType(type: String) {
        label.text = type + if (field.isVisible) ":" else ""
    }

    /** Показывает тип и неизменяемое имя; без имени (null) остаётся только тип. */
    fun show(type: String, name: String?) {
        field.isVisible = name != null
        setType(type)
        if (name != null) {
            field.text = name
            field.caretPosition = 0 // длинное имя показывается с начала, а не с конца
        }
        fit()
    }

    /**
     * Ширина поля постоянная ([FIELD_WIDTH]: вмещает имя в 31 символ, прежний предел Firebird), у всех объектов и в обоих режимах, чтобы
     * ничего не прыгало. Имя длиннее (до 63 символов) прокручивается внутри поля, полное имя в подсказке.
     */
    fun fit() {
        field.preferredSize = Dimension(FIELD_WIDTH, FIELD_HEIGHT)
        val fm = field.getFontMetrics(field.font)
        val inset = editableBorder.getBorderInsets(field)
        val clipped = fm.stringWidth(field.text) > FIELD_WIDTH - inset.left - inset.right - field.margin.left - field.margin.right
        field.toolTipText = if (clipped) field.text else null
        revalidate()
    }

    private companion object {
        /** Ширина поля имени: 31 символ заглавных букв жирным 14 px (около 305 px с отступами поля). */
        const val FIELD_WIDTH = 305

        /** Высота поля имени и кнопки «Обновить»: как у обычного текстового поля, в том числе у фильтра дерева объектов. */
        const val FIELD_HEIGHT = 23
        const val FIELD_MARGIN_TOP = 3
        const val FIELD_MARGIN_BOTTOM = 1
        val CHANGED = java.awt.Color(0xC77700)
    }
}
