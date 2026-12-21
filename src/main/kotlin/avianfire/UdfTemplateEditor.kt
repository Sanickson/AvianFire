package avianfire

import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Dimension
import javax.swing.BorderFactory
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextField

/**
 * Редактор шаблона своей замены ([UdfTemplate]): сам он это общее выражение, которое пишется один раз через подготовленные аргументы `:p1`, `:p2` …,
 * с вариантами «Если :i1 … и :i2 … → выражение» и последним «В остальных случаях». Подготовку аргументов даёт [paramsPanel] (его ставит окно рядом с
 * перечнем аргументов исходной функции): столбец на каждый входной `:iN`, под ним правила «Если число (литерал): `:i1`», «В остальных случаях:
 * `coalesce(:i1, 0)`»; пусто: `:pN` это `:iN`. Значение редактора вместе с таблицей это строка шаблона ([text]).
 */
/**
 * Карточка аргумента: обычная ширина [CARD_WIDTH], шире [CARD_MAX_WIDTH] не растягивается. Окно рассчитано на три карточки целиком и половину четвёртой
 * (видно, что ряд прокручивается); аргументов больше трёх уходят вбок за горизонтальную прокрутку.
 */
private const val CARD_WIDTH = 330
private const val CARD_MAX_WIDTH = 400
private const val CARD_GAP = 10

/**
 * Карточки аргументов в один ряд одной высоты. Если окно шире ряда, лишнее место остаётся справа (карточки не растягиваются сверх [CARD_MAX_WIDTH]);
 * если уже, ряд прокручивается по горизонтали (аргументов больше четырёх бывает редко, вниз их не переносим).
 */
private class ParamStrip : JPanel(), javax.swing.Scrollable {
    init { isOpaque = false; layout = BoxLayout(this, BoxLayout.X_AXIS) }
    override fun getPreferredScrollableViewportSize() = preferredSize
    override fun getScrollableUnitIncrement(r: java.awt.Rectangle?, o: Int, d: Int) = 24
    override fun getScrollableBlockIncrement(r: java.awt.Rectangle?, o: Int, d: Int) = CARD_WIDTH
    override fun getScrollableTracksViewportWidth() = (parent as? javax.swing.JViewport)?.let { it.width >= preferredSize.width } ?: true
    override fun getScrollableTracksViewportHeight() = true
}

class UdfTemplateEditor(
    private val arity: Int,
    private val mono: Font,
    initial: String,
    background: Color? = null,
    /** Подписи аргументов исходной функции («INTEGER») для заголовков столбцов. */
    private val inputs: List<String> = emptyList(),
    /** Только показ (вкладки «Рекомендация», «Альтернатива», «Проверка результатов»): поля и условия не правятся, кнопок добавления и удаления нет. */
    private val readOnly: Boolean = false,
    /** Нижняя полоса карточки аргумента с номером (с нуля): например поле значения в «Проверке результатов»; null: полосы нет. */
    private val footer: ((Int) -> JComponent?)? = null,
    /** Связь с базой для автодополнения и подсветки имён в поле выражения (null: только подсветка синтаксиса). */
    private val context: EditorContext? = null,
) : JPanel(BorderLayout()) {
    private class Row(val combos: List<JComboBox<UdfTemplate.ArgKind>>, val field: ExprField)

    /** Правило подстановки одного аргумента: [combo] вид аргумента (null у строки «в остальных случаях») и выражение. */
    private class ParamRow(val combo: JComboBox<UdfTemplate.ArgKind>?, val field: JTextField)

    /** Цвет области «Станет»: поле выражения заливается им целиком. */
    private val exprFill: Color? = background

    private val rows = ArrayList<Row>()

    /** Замена 1-в-1 ([UdfTemplate.renameTemplate]): вместо выражения только имя, аргументы подставляются сами и не правятся. */
    private var renameMode = false
    private val renameField = JTextField(24).apply {
        font = mono
        addActionListener { listeners.forEach { it() } }
        document.addDocumentListener(object : javax.swing.event.DocumentListener {
            private fun check() {
                val bad = text.isNotBlank() && !UdfTemplate.isValidObjectName(text.trim())
                putClientProperty(com.formdev.flatlaf.FlatClientProperties.OUTLINE, if (bad) com.formdev.flatlaf.FlatClientProperties.OUTLINE_ERROR else null)
                toolTipText = if (bad) t("udf.rename.badName", text.trim()) else null
            }
            override fun insertUpdate(e: javax.swing.event.DocumentEvent) = check()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent) = check()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent) {}
        })
    }
    /** Параметры замены 1-в-1: `(:p1, :p2)` подставляются сами. */
    private fun renameSuffix() = "(" + (1..arity).joinToString(", ") { ":p$it" } + ")"
    /** Карточки аргументов и выражение закрыты для правки: режим чтения или замена 1-в-1. */
    private val locked: Boolean get() = readOnly || renameMode
    private val paramRows: List<MutableList<ParamRow>> = List(arity) { ArrayList() }
    private val listeners = ArrayList<() -> Unit>()
    private val structureListeners = ArrayList<() -> Unit>()
    private val body = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); isOpaque = false }
    private val params = ParamStrip()
    /** Таблица подготовки аргументов: столбцы `:i1`, `:i2` …; ставится окном отдельно от общего выражения. */
    val paramsPanel = JPanel(BorderLayout(0, 4)).apply { isOpaque = false }
    private val addButton = JButton(t("udf.variant.add")).apply { isFocusable = false; addActionListener { addVariant() } }
    /** Строка с кнопкой «+ вариант»: скрывается вместе с кнопкой, иначе под полем остаётся пустая полоса. */
    private val addRow = JPanel(FlowLayout(FlowLayout.LEFT, 0, 4)).apply { isOpaque = false; add(addButton) }

    init {
        isOpaque = background != null
        background?.let { this.background = it }
        if (arity > 0) {
            val screenCap = java.awt.Toolkit.getDefaultToolkit().screenSize.width - 140
            val strip = object : javax.swing.JScrollPane(params, VERTICAL_SCROLLBAR_NEVER, HORIZONTAL_SCROLLBAR_AS_NEEDED) {
                // ширина по четырём карточкам (или меньше, если аргументов меньше; не шире экрана), высота по карточкам плюс полоса прокрутки, когда она нужна
                override fun getPreferredSize(): Dimension {
                    val view = params.preferredSize
                    // до трёх карточек видны целиком; при большем числе окно показывает три и половину четвёртой (понятно, что дальше есть ещё)
                    val cell = (view.width - (arity - 1) * CARD_GAP) / arity
                    val cap = minOf(if (arity <= 3) view.width else 3 * cell + 3 * CARD_GAP + cell / 2, screenCap)
                    val bar = if (view.width > cap) horizontalScrollBar.preferredSize.height else 0
                    return Dimension(minOf(view.width, cap), view.height + bar)
                }
            }
            strip.border = null; strip.isOpaque = false; strip.viewport.isOpaque = false
            paramsPanel.add(strip, BorderLayout.CENTER)
        }
        val main = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(body, BorderLayout.CENTER)
            add(addRow, BorderLayout.SOUTH)
        }
        add(main, BorderLayout.CENTER)
        load(initial)
    }

    /** Шаблон одной строкой ([UdfTemplate.compose]): правила аргументов и варианты общего выражения. */
    /** Включена замена 1-в-1 (переключатель окна); выражение и правила при этом сохраняются и возвращаются при выключении. */
    var oneToOne: Boolean
        get() = renameMode
        set(value) {
            if (renameMode == value) return
            renameMode = value
            rebuild()
            if (value) renameField.requestFocusInWindow()
        }

    var text: String
        get() {
            if (renameMode) return UdfTemplate.renameTemplate(renameField.text.trim())
            val variants = rows.mapIndexed { i, r ->
                val last = i == rows.lastIndex
                val conditions = if (last) emptyMap() else r.combos.withIndex().filter { it.value.selectedItem != UdfTemplate.ArgKind.ANY }.associate { (it.index + 1) to (it.value.selectedItem as UdfTemplate.ArgKind) }
                UdfTemplate.Variant(conditions, r.field.text.trim())
            }
            val rules = paramRows.flatMapIndexed { i, list ->
                list.mapNotNull { pr ->
                    val expr = pr.field.text.trim()
                    if (expr.isEmpty()) null else UdfTemplate.ParamRule(i + 1, (pr.combo?.selectedItem as? UdfTemplate.ArgKind) ?: UdfTemplate.ArgKind.ANY, expr)
                }
            }
            return UdfTemplate.compose(rules, variants)
        }
        set(value) = load(value)

    /** Высота первой строки общего выражения (поля или текста): подпись «Станет» выравнивается по ней. */
    fun firstRowHeight(): Int = if (locked) 0 else rows.firstOrNull()?.field?.preferredSize?.height ?: 0

    /** Ставит фокус в поле общего выражения (первое, если вариантов несколько): главное поле ввода формы. */
    fun focusExpression() { if (renameMode) renameField.requestFocusInWindow() else rows.firstOrNull()?.field?.requestFocusInWindow() }

    /** Сколько вариантов сейчас в общем выражении (последний «в остальных случаях» тоже считается). */
    val variantCount: Int get() = rows.size

    /** Число вариантов изменилось (добавлен, убран, загружен шаблон). */
    fun addStructureListener(l: () -> Unit) { structureListeners += l }

    /** Enter в полях правил аргументов и Cmd+Enter в поле выражения. */
    fun addActionListener(l: () -> Unit) { listeners += l }

    private fun load(template: String) {
        UdfTemplate.renameTarget(template).let { renameMode = it != null; if (it != null) renameField.text = it }
        rows.clear()
        val variants = UdfTemplate.parse(template).ifEmpty { listOf(UdfTemplate.Variant(emptyMap(), "")) }
        // последний вариант всегда «в остальных случаях»
        val fixed = if (variants.last().conditions.isEmpty()) variants else variants + UdfTemplate.Variant(emptyMap(), "")
        fixed.forEach { rows += newRow(it) }
        val rules = UdfTemplate.paramRules(template)
        paramRows.forEachIndexed { i, list ->
            list.clear()
            val mine = rules.filter { it.index == i + 1 }
            mine.filter { it.kind != UdfTemplate.ArgKind.ANY }.forEach { list += newParamRow(it.kind, it.expression) }
            list += newParamRow(null, mine.firstOrNull { it.kind == UdfTemplate.ArgKind.ANY }?.expression ?: if (readOnly) ":i${i + 1}" else "")
        }
        rebuild()
    }

    private fun newParamRow(kind: UdfTemplate.ArgKind?, expression: String): ParamRow {
        val combo = kind?.let { k -> JComboBox(UdfTemplate.ArgKind.values().filter { it != UdfTemplate.ArgKind.ANY }.toTypedArray()).apply { selectedItem = k; isFocusable = true; isEnabled = !readOnly } }
        return ParamRow(combo, JTextField(expression, 14).apply { font = mono; isEditable = !readOnly; addActionListener { listeners.forEach { it() } } })
    }

    private fun addParamCondition(i: Int) {
        val list = paramRows[i]
        list.add(list.lastIndex.coerceAtLeast(0), newParamRow(UdfTemplate.ArgKind.NUMBER, ""))
        rebuild()
        paramRows[i][paramRows[i].lastIndex - 1].field.requestFocusInWindow()
    }

    private fun newRow(v: UdfTemplate.Variant): Row {
        val combos = (1..arity).map { n ->
            JComboBox(UdfTemplate.ArgKind.values()).apply { selectedItem = v.conditions[n] ?: UdfTemplate.ArgKind.ANY; isFocusable = true; isEnabled = !readOnly }
        }
        // выражение пишется в несколько строк с подсветкой синтаксиса (case, вложенные вызовы); Cmd+Enter подтверждает
        val field = ExprField(v.expression, !readOnly, exprFill, context) { listeners.forEach { it() } }
        return Row(combos, field)
    }

    private fun addVariant() {
        rows.add(rows.lastIndex.coerceAtLeast(0), newRow(UdfTemplate.Variant(emptyMap(), "")))
        rebuild()
        rows[rows.lastIndex - 1].field.requestFocusInWindow()
    }

    private fun small(text: String) = JLabel(text).apply { font = font.deriveFont(font.size2D - 1f); foreground = Color(0x555555) }

    /** Выражение обычным текстом (режим чтения). */
    private fun plain(text: String) = JLabel(text).apply { font = mono; verticalAlignment = javax.swing.SwingConstants.TOP }

    private fun tag(text: String, background: Color) = JLabel(text).apply {
        font = mono.deriveFont(Font.BOLD); isOpaque = true; this.background = background
        border = BorderFactory.createEmptyBorder(1, 6, 1, 6)
    }

    /**
     * Карточка одного аргумента. Шапка отделена полосой и линией: «№ 2  INTEGER», затем `:i2` (красноватый фон, как у «Было») `⇒` `:p2` (зеленоватый, как у «Станет»)
     * и справа «+ Условие». Под шапкой правила «Если … : выражение» и «В остальных случаях».
     */
    private fun paramColumn(i: Int): JPanel {
        val column = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); isOpaque = false; border = BorderFactory.createEmptyBorder(6, 8, 6, 8) }
        val list = paramRows[i]
        if (renameMode) column.add(JPanel(BorderLayout()).apply {
            // замена 1-в-1: аргумент передаётся как есть
            isOpaque = false; border = BorderFactory.createEmptyBorder(2, 0, 5, 0); alignmentX = LEFT_ALIGNMENT
            add(plain(":i${i + 1}"), BorderLayout.CENTER)
        }) else if (readOnly) list.forEach { pr ->
            // только показ: обычный текст, без полей и списков
            column.add(JPanel(BorderLayout(0, 1)).apply {
                isOpaque = false; border = BorderFactory.createEmptyBorder(2, 0, 5, 0); alignmentX = LEFT_ALIGNMENT
                val caption = when {
                    pr.combo != null -> t("udf.variant.if") + " " + (pr.combo.selectedItem as UdfTemplate.ArgKind).shortTitle + ":"
                    list.size > 1 -> t("udf.variant.otherwise")
                    else -> null
                }
                caption?.let { add(small(it), BorderLayout.NORTH) }
                add(plain(pr.field.text), BorderLayout.CENTER)
            })
        } else list.forEachIndexed { k, pr ->
            val block = object : JPanel(BorderLayout(0, 2)) {
                override fun getMaximumSize() = java.awt.Dimension(Int.MAX_VALUE, preferredSize.height)
            }.apply { isOpaque = false; border = BorderFactory.createEmptyBorder(2, 0, 4, 0); alignmentX = LEFT_ALIGNMENT }
            if (pr.combo != null) {
                val cond = JPanel(BorderLayout(4, 0)).apply { isOpaque = false }
                cond.add(small(t("udf.variant.if")), BorderLayout.WEST)
                pr.combo.minimumSize = Dimension(40, pr.combo.preferredSize.height)
                cond.add(pr.combo, BorderLayout.CENTER)
                if (!readOnly) cond.add(JButton("×").apply { toolTipText = t("udf.variant.remove"); isFocusable = false; addActionListener { list.remove(pr); rebuild() } }, BorderLayout.EAST)
                block.add(cond, BorderLayout.NORTH)
            } else if (list.size > 1) {
                block.add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { isOpaque = false; add(small(t("udf.variant.otherwise"))) }, BorderLayout.NORTH)
            }
            pr.field.toolTipText = t("udf.params.unchanged", ":p${i + 1}", ":i${i + 1}")
            pr.field.putClientProperty(com.formdev.flatlaf.FlatClientProperties.PLACEHOLDER_TEXT, t("udf.params.placeholder", ":p${i + 1}", ":i${i + 1}"))
            block.add(pr.field, BorderLayout.CENTER)
            column.add(block)
        }
        val type = inputs.getOrNull(i)?.takeIf { it.isNotBlank() }.orEmpty()
        val header = JPanel(BorderLayout(8, 0)).apply {
            isOpaque = true; background = Color(0xEEF1F6)
            border = BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, Color(0xB7C4DA)), BorderFactory.createEmptyBorder(5, 8, 5, 8))
            add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
                isOpaque = false
                add(JLabel("№${i + 1}").apply { font = mono.deriveFont(Font.BOLD) })
                if (type.isNotEmpty()) add(JLabel(type).apply { font = mono })
                add(tag(":i${i + 1}", Color(0xF6B9B9)))
                add(JLabel("⇒").apply { font = mono.deriveFont(Font.BOLD) })
                add(tag(":p${i + 1}", Color(0xB5E3B5)))
            }, BorderLayout.CENTER)
            // условие добавляется справа от самого аргумента: значок и короткая подпись; если шапка тесная (длинный тип), остаётся один значок
            if (!locked) {
                val label = t("udf.params.condition")
                val button = JButton(label, Icons.action("add")).apply {
                    isFocusable = false; toolTipText = t("udf.params.condition.tip", ":i${i + 1}")
                    margin = java.awt.Insets(1, 6, 1, 8)
                    addActionListener { addParamCondition(i) }
                }
                val fullWidth = button.preferredSize.width
                add(button, BorderLayout.EAST)
                val titles = getComponent(0)
                addComponentListener(object : java.awt.event.ComponentAdapter() {
                    override fun componentResized(e: java.awt.event.ComponentEvent) {
                        // ширина заголовка в одну строку: preferredSize у FlowLayout при нехватке места считает перенос, поэтому суммируем детей
                        val kids = (titles as java.awt.Container).components
                        val oneLine = kids.sumOf { it.preferredSize.width } + 6 * (kids.size + 1)
                        val tight = width < oneLine + fullWidth + 8 + insets.left + insets.right
                        val wanted = if (tight) "" else label
                        if (button.text != wanted) { button.text = wanted; revalidate() }
                    }
                })
            }
        }
        // карточка: белый фон и тонкая рамка, чтобы столбцы не сливались с фоном окна
        return object : JPanel(BorderLayout()) {
            override fun getPreferredSize(): Dimension = super.getPreferredSize().let { Dimension(CARD_WIDTH, it.height) }
            override fun getMaximumSize(): Dimension = Dimension(CARD_MAX_WIDTH, Int.MAX_VALUE)
        }.apply {
            isOpaque = true; background = Color.WHITE
            border = BorderFactory.createLineBorder(Color(0xB7C4DA))
            add(header, BorderLayout.NORTH)
            add(rulesScroll(column), BorderLayout.CENTER)
            // нижняя полоса того же цвета, что шапка (поле значения аргумента при проверке)
            footer?.invoke(i)?.let { comp ->
                add(JPanel(BorderLayout()).apply {
                    isOpaque = true; background = Color(0xEEF1F6)
                    border = BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, Color(0xB7C4DA)), BorderFactory.createEmptyBorder(6, 8, 6, 8))
                    add(comp, BorderLayout.CENTER)
                }, BorderLayout.SOUTH)
            }
        }
    }

    /** Правила одного аргумента: видны два блока целиком, если их больше, прокрутка по вертикали внутри карточки. */
    private fun rulesScroll(column: JPanel): JComponent {
        val holder = object : JPanel(BorderLayout()), javax.swing.Scrollable {
            // ширина по области просмотра: поля и списки сжимаются под карточку, а не вылезают за правый край
            override fun getPreferredScrollableViewportSize() = preferredSize
            override fun getScrollableUnitIncrement(r: java.awt.Rectangle?, o: Int, d: Int) = 16
            override fun getScrollableBlockIncrement(r: java.awt.Rectangle?, o: Int, d: Int) = 48
            override fun getScrollableTracksViewportWidth() = true
            override fun getScrollableTracksViewportHeight() = false
        }.apply { isOpaque = false; add(column, BorderLayout.NORTH) }
        return object : javax.swing.JScrollPane(holder, VERTICAL_SCROLLBAR_AS_NEEDED, HORIZONTAL_SCROLLBAR_NEVER) {
            override fun getPreferredSize(): Dimension {
                val kids = column.components
                val cap = kids.take(2).sumOf { it.preferredSize.height } + column.insets.top + column.insets.bottom
                val full = column.preferredSize
                return Dimension(full.width, minOf(full.height, cap))
            }
        }.apply { border = null; isOpaque = false; viewport.isOpaque = false; verticalScrollBar.unitIncrement = 16 }
    }

    private fun rebuild() {
        params.removeAll()
        for (i in 0 until arity) {
            if (i > 0) params.add(javax.swing.Box.createHorizontalStrut(CARD_GAP))
            params.add(paramColumn(i))
        }
        params.add(javax.swing.Box.createHorizontalGlue())
        body.removeAll()
        if (renameMode) {
            body.add(if (readOnly) JPanel(BorderLayout()).apply {
                isOpaque = false; alignmentX = LEFT_ALIGNMENT
                add(plain(renameField.text.trim() + renameSuffix()), BorderLayout.CENTER)
            } else JPanel(BorderLayout(4, 0)).apply {
                isOpaque = false; alignmentX = LEFT_ALIGNMENT
                border = BorderFactory.createEmptyBorder(7, 7, 7, 7)
                add(renameField, BorderLayout.CENTER)
                add(JLabel(renameSuffix()).apply { font = mono }, BorderLayout.EAST)
                maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
            })
        } else if (readOnly) rows.forEachIndexed { i, r ->
            body.add(JPanel(BorderLayout(0, 1)).apply {
                isOpaque = false; border = BorderFactory.createEmptyBorder(0, 0, 6, 0); alignmentX = LEFT_ALIGNMENT
                val last = i == rows.lastIndex
                val caption = when {
                    !last -> UdfRetireDialog.conditionText(r.combos.withIndex().filter { it.value.selectedItem != UdfTemplate.ArgKind.ANY }.associate { (it.index + 1) to (it.value.selectedItem as UdfTemplate.ArgKind) }, "i")
                    rows.size > 1 -> t("udf.variant.otherwise")
                    else -> null
                }
                caption?.let { add(small(it), BorderLayout.NORTH) }
                add(plain(r.field.text), BorderLayout.CENTER)
            })
        } else rows.forEachIndexed { i, r ->
            val last = i == rows.lastIndex
            val block = object : JPanel(BorderLayout(0, 2)) {
                // по высоте ровно столько, сколько нужно (иначе BoxLayout растягивает поле выражения)
                override fun getMaximumSize() = java.awt.Dimension(Int.MAX_VALUE, preferredSize.height)
            }.apply { isOpaque = false; border = BorderFactory.createEmptyBorder(0, 0, if (last) 0 else 8, 0); alignmentX = LEFT_ALIGNMENT }
            if (!last) {
                // «Если :p1 [число] и :p2 [любой]»: условие мелко над выражением
                val cond = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { isOpaque = false }
                cond.add(small(t("udf.variant.if")))
                r.combos.forEachIndexed { n, combo ->
                    if (n > 0) cond.add(small(t("udf.variant.and")))
                    cond.add(JLabel(":i${n + 1}").apply { font = mono.deriveFont(Font.BOLD) })
                    cond.add(combo)
                }
                if (!readOnly) cond.add(JButton("×").apply { toolTipText = t("udf.variant.remove"); isFocusable = false; addActionListener { rows.remove(r); rebuild() } })
                block.add(cond, BorderLayout.NORTH)
            } else if (rows.size > 1) {
                block.add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { isOpaque = false; add(small(t("udf.variant.otherwise"))) }, BorderLayout.NORTH)
            }
            block.add(r.field, BorderLayout.CENTER)
            body.add(block)
        }
        // условия общего выражения не предлагаются (виды аргументов задаются в таблице выше), но шаблоны, где варианты уже есть, редактируются как раньше
        addButton.isVisible = rows.size > 1 && !locked
        addRow.isVisible = addButton.isVisible
        params.revalidate(); params.repaint()
        body.revalidate(); body.repaint()
        revalidate(); repaint()
        // число правил изменилось: окно подгоняется под новую высоту, а не сжимает карточки
        javax.swing.SwingUtilities.getWindowAncestor(this)?.let { w ->
            w.validate(); if (w.preferredSize.height > w.height) w.pack()
        }
        structureListeners.forEach { it() }
    }
}
