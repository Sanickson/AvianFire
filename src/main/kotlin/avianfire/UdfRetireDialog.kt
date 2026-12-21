package avianfire

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import org.fife.ui.rtextarea.RTextScrollPane
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.math.BigDecimal
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JEditorPane
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTabbedPane
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.SwingUtilities
import javax.swing.UIManager

/**
 * Результат вычисленного в базе выражения: [value] (null: NULL) и [type] как его назвал сервер (`VARCHAR(10)`, `INTEGER`, `NUMERIC(9,2)`).
 * Показывается как литерал с типом, чтобы пустая строка, NULL, CHAR и VARCHAR не путались.
 */
class EvalResult(val value: String?, val type: String) {
    private val text: Boolean get() = type.startsWith("CHAR") || type.startsWith("VARCHAR") || type.startsWith("BLOB SUB_TYPE TEXT")

    /** Для сравнения: NULL отличается от пустой строки. */
    val comparable: String get() = value ?: NULL_MARK

    /** Вид для окна: `'текст'`, `''`, `NULL` или число и тип в скобках. */
    fun shown(): String {
        val v = when {
            value == null -> "NULL"
            text -> "'" + value.replace("'", "''") + "'"
            else -> value
        }
        return "$v   [$type]"
    }

    /** Совпадают ли типы по смыслу: строки (CHAR и VARCHAR), целые, дробные, даты. Длина и точность не важны. */
    fun sameFamily(o: EvalResult): Boolean = family(type) == family(o.type)

    companion object {
        const val NULL_MARK = "\u0000<NULL>"

        fun family(type: String): String = when {
            type.startsWith("CHAR") || type.startsWith("VARCHAR") -> "text"
            type.startsWith("SMALLINT") || type.startsWith("INTEGER") || type.startsWith("BIGINT") || type.startsWith("INT128") -> "integer"
            else -> type.substringBefore('(')
        }

        /** Читает первую строку и первый столбец набора. */
        fun read(rs: java.sql.ResultSet): EvalResult {
            val md = rs.metaData
            rs.next()
            val name = md.getColumnTypeName(1).uppercase()
            val type = when (name) {
                "CHAR", "VARCHAR" -> "$name(${md.getPrecision(1)})"
                "NUMERIC", "DECIMAL" -> "$name(${md.getPrecision(1)},${md.getScale(1)})"
                else -> name
            }
            return EvalResult(rs.getString(1), type)
        }
    }
}

/** Что окну нужно от вкладки со списком UDF: открыть скрипт, перестроить план по шаблону пользователя, выполнить запрос в базе. */
class RetireActions(
    val openScript: (String) -> Unit = {},
    /** Открывает объект базы на строке (для списка мест с пояснениями). */
    val openAt: (Kind, String, Int) -> Unit = { _, _, _ -> },
    /** Строит план заново для шаблона замены (null: наше правило); [VariantChoice] не null: только для вызовов одного из вариантов замены. */
    val rebuild: (String?, VariantChoice?, (Result<RetirePlan>) -> Unit) -> Unit = { _, _, done -> done(Result.failure(IllegalStateException("not connected"))) },
    /** Выполняет `select <выражение> from rdb$database` и отдаёт первый столбец: значение и его тип. */
    val evaluate: (String, (Result<EvalResult>) -> Unit) -> Unit = { _, done -> done(Result.failure(IllegalStateException("not connected"))) },
    /** Перенос строк базы: с ним скрипт копируется в буфер (в SQL-вкладку он открывается с переносом базы сам). */
    val ending: LineEnding = LineEnding.LF,
    /** Связь с базой для автодополнения в поле выражения своей замены. */
    val context: EditorContext? = null,
)

/**
 * Окно отказа от внешней функции ([UdfRetirement]) из трёх вкладок. «Рекомендация»: что мы предлагаем, чем это отличается от UDF и кнопка
 * «Построить скрипт» (скрипт отказа и скрипт создания наших хранимых функций). «Своя замена»: пояснение про `:p1`, `:p2` … и поле для
 * выражения пользователя со своей кнопкой «Построить скрипт». «Проверка результатов»: выражение замены (по умолчанию наше), поле под каждый
 * аргумент исходной функции и кнопка, которая выполняет в базе исходную UDF и замену и показывает результаты рядом.
 */
object UdfRetireDialog {
    private val warnBackground = Color(0xFFF3CD)
    private val warnForeground = Color(0x664D03)
    private val warnBorder = Color(0xE0A800)
    private val mono = EditorFont.create()

    fun show(owner: Component?, plan: RetirePlan, actions: RetireActions) {
        val dialog = create(owner, plan, actions)
        dialog.setLocationRelativeTo(owner?.let { SwingUtilities.getWindowAncestor(it) ?: it })
        dialog.isVisible = true
    }

    /** Строит окно, не показывая его. */
    fun create(owner: Component?, plan: RetirePlan, actions: RetireActions = RetireActions()): JDialog =
        RetireWindow(owner?.let { SwingUtilities.getWindowAncestor(it) }, plan, actions, null)

    /**
     * Режим мастера: окно выбирает только замену. Вместо «Построить скрипт» на вкладках «Рекомендация» и «Своя замена» кнопка «Подтвердить»,
     * скрипта и кнопок «Открыть в редакторе скриптов» и «Копировать» нет. [plan] это план по нашему правилу (без шаблона пользователя).
     */
    class Pick(
        /** Где функция используется (строка из анализа). */
        val usage: String,
        /** Сейчас заданная своя замена, null: наша. */
        val current: String?,
        /** Подтверждение: шаблон пользователя или null для нашей замены. */
        val onConfirm: (String?) -> Unit,
        /** Пояснения автозамены из анализа (ключ → число вызовов): у лёгкого плана этого окна их нет, а предупреждение показывается. */
        val attention: Map<String, Int> = emptyMap(),
    )

    /** Показывает окно выбора замены модально. */
    fun pick(owner: Component?, plan: RetirePlan, actions: RetireActions, pick: Pick) {
        val window = owner?.let { SwingUtilities.getWindowAncestor(it) }
        val dialog = RetireWindow(Ui.modalOwner(window), plan, actions, pick)
        dialog.setLocationRelativeTo(window)
        dialog.isVisible = true
    }

    // ------------------------------------------------------------------ окно

    private class RetireWindow(owner: java.awt.Window?, private val first: RetirePlan, private val actions: RetireActions, private val pick: Pick?) :
        JDialog(owner, t("udf.retire.title", first.udf), if (pick != null) ModalityType.APPLICATION_MODAL else ModalityType.MODELESS) {
        private val recHead = infoPane(wrapping = true)
        private val recTail = infoPane(wrapping = true)
        private val customInfo = infoPane(wrapping = true)
        /** Под таблицей аргументов: что сделает скрипт и предупреждения (после построения). */
        private val customResult = infoPane(wrapping = true)
        private val altHead = infoPane(wrapping = true)
        private val altTail = infoPane(wrapping = true)
        private val altTemplate: String? = first.meta.alternativeTemplate
        /** Для показа и копирования: `coalesce` вынесены в правила подготовки аргументов (см. [UdfTemplate.withPreparation]). */
        private val altPrepared: String? = altTemplate?.let { UdfTemplate.withPreparation(it) }
        private val oursTemplate: String? = RfuncRules.templateFromAutomatic(first.udf, first.serverVersion)
        private val customField = UdfTemplateEditor(first.meta.arity, mono, (pick?.current ?: first.meta.template).orEmpty(), Color(0xE8F6E8), first.meta.inputs, context = actions.context)
        /** Шаблон замены для проверки: нашу замену, свою с вкладки «Своя замена» или (по умолчанию) то, что было выбрано. Только показывается, не правится. */
        private var checkRaw: String = pick?.current ?: first.meta.template ?: first.meta.defaultTemplate.orEmpty()
        /** Выбрана своя замена: проверка берёт текст прямо из поля вкладки «Своя замена», чтобы правки там были видны сразу, а не копия на момент выбора. */
        private var followCustom: Boolean = checkRaw.trim() == customField.text.trim() && checkRaw.isNotBlank()
        private var checkTemplate: String
            get() = if (followCustom) customField.text else checkRaw
            set(v) { checkRaw = v; followCustom = false }
        private val paramFields = ArrayList<JTextField>()
        private val checkResult = JTextArea(4, 60).apply { isEditable = false; font = mono; lineWrap = true; wrapStyleWord = true; border = BorderFactory.createEmptyBorder(6, 8, 6, 8) }
        private val checkVerdict = JLabel(t("udf.check.heading")).apply { font = font.deriveFont(Font.BOLD); border = BorderFactory.createEmptyBorder(4, 8, 4, 8) }
        /** Над результатами всегда заголовок обычным цветом; после сравнения вместо него вердикт цветом. */
        private fun resetVerdict() { checkVerdict.text = t("udf.check.heading"); checkVerdict.foreground = javax.swing.UIManager.getColor("Label.foreground") }


        init {
            // кнопки действий вкладки стоят внизу окна в одной строке с «Закрыть», слева; у каждой вкладки свои
            val tabs = JTabbedPane()
            val cards = JPanel(java.awt.CardLayout())
            fun addTab(title: String, tab: Tab) {
                tabs.addTab(title, tab.content)
                cards.add(tab.bar, tabs.tabCount.toString())
            }
            addTab(t("udf.dlg.tab.recommend"), recommendTab())
            if (altTemplate != null) addTab(t("udf.dlg.tab.alt"), alternativeTab(altTemplate))
            addTab(t("udf.dlg.tab.custom"), customTab())
            addTab(t("udf.dlg.tab.check"), checkTab())
            tabs.addChangeListener { (cards.layout as java.awt.CardLayout).show(cards, (tabs.selectedIndex + 1).toString()); refreshExprLater?.invoke() }
            contentPane.layout = BorderLayout()
            contentPane.add(tabs, BorderLayout.CENTER)
            contentPane.add(JPanel(BorderLayout()).apply {
                add(cards, BorderLayout.CENTER)
                add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 4)).apply { add(Ui.button(t(if (pick != null) "common.cancel" else "common.close")) { dispose() }) }, BorderLayout.EAST)
            }, BorderLayout.SOUTH)
            refreshRecommend(first, pick?.usage, pick?.attention.orEmpty())
            fit(customInfo, null, customIntroHtml())
            fit(customResult, null, customResultHtml(first, null))
            if (altTemplate != null) { fit(altHead, null, alternativeIntroHtml()); fit(altTail, null, alternativeWorseHtml(first)) }
            pack()
        }

        /** Список мест, где сработало пояснение: двойной щелчок открывает объект на этой строке. */
        private fun showPlaces(key: String) {
            val places = UdfRetireDialog.notePlaces(first, key)
            if (places.isNotEmpty()) return showPlaces(key, places)
            // лёгкий план окна мастера объектов не читал: план строится здесь (чтение объектов базы)
            actions.rebuild(pick?.current, null) { r ->
                r.onSuccess { p -> notePlaces(p, key).takeIf { it.isNotEmpty() }?.let { showPlaces(key, it) } }.onFailure { error(it) }
            }
        }

        private fun showPlaces(key: String, places: List<NotePlace>) = UdfRetireDialog.showPlaces(this, key, places, actions.openAt)

        /** [wrapping]: высота по реальной ширине родителя (без пустых полос, когда окно шире расчётных 900 px); такой блок кладётся прямо в раскладку, а не в прокрутку. */
        private fun infoPane(wrapping: Boolean = false): JEditorPane = (if (wrapping) object : JEditorPane("text/html", "") {
            override fun getPreferredSize(): Dimension {
                val w = parent?.width?.takeIf { it > 0 } ?: 900
                setSize(w, Short.MAX_VALUE.toInt())
                return Dimension(w, super.getPreferredSize().height)
            }
            override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
        } else JEditorPane("text/html", "")).apply {
            isEditable = false
            addHyperlinkListener { e ->
                val d = e.description.orEmpty()
                if (e.eventType == javax.swing.event.HyperlinkEvent.EventType.ACTIVATED && d.startsWith("note:")) showPlaces(d.removePrefix("note:"))
            }
            putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, true)
            border = BorderFactory.createEmptyBorder(8, 10, 8, 10)
        }

        /** Красная строка: вызов с входными аргументами `:i1`, `:i2` …, чтобы сразу было видно, какой аргумент какой (подписи «Было» нет). */
        private fun wasRow(): JComponent {
            val call = first.udf + "(" + (1..first.meta.arity).joinToString(", ") { ":i$it" } + ")"
            return JPanel(BorderLayout()).apply {
                background = Color(0xFFECEC); border = BorderFactory.createEmptyBorder(9, 10, 9, 10)
                add(JLabel(call).apply { font = mono }, BorderLayout.CENTER)
            }
        }

        /**
         * «Заменить на»: заголовок над зелёной областью. Редактируемое выражение ([editable]: «Своя замена») занимает область целиком, это тот же редактор,
         * что в других местах, только залитый зелёным; нередактируемое (рекомендация, альтернатива, проверка) показывается текстом с отступом.
         */
        private fun proposalEditor(editor: UdfTemplateEditor, editable: Boolean = false): JComponent =
            JPanel(BorderLayout(0, 4)).apply {
                isOpaque = false
                add(JPanel(BorderLayout()).apply {
                    isOpaque = false
                    val heading = JLabel().apply { font = font.deriveFont(Font.BOLD); border = BorderFactory.createEmptyBorder(0, 6, 0, 0) }
                    // при замене 1-в-1 заголовок это «Заменить 1-в-1 на»
                    fun title() { heading.text = t(if (editor.oneToOne) "udf.becomes.rename" else "replaceCall.becomes") }
                    title(); editor.addStructureListener { title() }
                    add(heading, BorderLayout.WEST)
                    // подсказка по полю только у редактируемого выражения
                    if (editable) add(ExprField.infoButton(), BorderLayout.EAST)
                }, BorderLayout.NORTH)
                add(JPanel(BorderLayout()).apply {
                    background = Color(0xE8F6E8); border = if (editable) BorderFactory.createEmptyBorder() else BorderFactory.createEmptyBorder(7, 7, 7, 7)
                    add(editor, BorderLayout.CENTER)
                }, BorderLayout.CENTER)
            }

        private fun codeArea() = CodeEditor(10, 100, editable = false)

        // ---------- общие блоки «Было — Аргументы — Станет»

        /** «Было»: вызов с входными аргументами. */
        private fun blockWas() = JPanel(BorderLayout()).apply { border = BorderFactory.createEmptyBorder(4, 10, 4, 10); add(wasRow(), BorderLayout.CENTER) }

        /** «Аргументы»: заголовок с пояснением и таблица подготовки `:iN ⇒ :pN` редактора [editor]. */
        private fun blockParams(editor: UdfTemplateEditor) = JPanel(BorderLayout(0, 4)).apply {
            border = BorderFactory.createEmptyBorder(4, 10, 4, 10)
            if (first.meta.arity > 0) {
                add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
                    add(JLabel(t("udf.params.heading")).apply { font = font.deriveFont(Font.BOLD) })
                    add(JLabel(t("udf.params.title")).apply { font = font.deriveFont(font.size2D - 1f); foreground = Color(0x555555) })
                }, BorderLayout.NORTH)
                add(editor.paramsPanel, BorderLayout.CENTER)
            }
        }

        /** Те же три блока только для чтения (вкладки «Рекомендация», «Альтернатива», «Проверка результатов»): шаблон показывается, но не правится. */
        private fun readOnlyBlocks(template: String, footer: ((Int) -> JComponent?)? = null): JComponent {
            val editor = UdfTemplateEditor(first.meta.arity, mono, template, Color(0xE8F6E8), first.meta.inputs, readOnly = true, footer = footer)
            return JPanel().apply {
                layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
                add(blockWas()); add(blockParams(editor)); add(JPanel(BorderLayout()).apply { border = BorderFactory.createEmptyBorder(4, 10, 4, 10); add(proposalEditor(editor), BorderLayout.CENTER) })
                for (c in components) (c as? JComponent)?.alignmentX = java.awt.Component.LEFT_ALIGNMENT
            }
        }

        /** Вкладка прокручивается по высоте (до высоты экрана без запаса), по ширине повторяет окно. */
        private fun scrollTab(inner: JComponent): JScrollPane {
            val tracking = object : JPanel(BorderLayout()), javax.swing.Scrollable {
                override fun getPreferredScrollableViewportSize() = Dimension(preferredSize.width, minOf(preferredSize.height, (java.awt.Toolkit.getDefaultToolkit().screenSize.height - 280).coerceAtLeast(500)))
                override fun getScrollableUnitIncrement(r: java.awt.Rectangle?, o: Int, d: Int) = 16
                override fun getScrollableBlockIncrement(r: java.awt.Rectangle?, o: Int, d: Int) = 64
                override fun getScrollableTracksViewportWidth() = true
                override fun getScrollableTracksViewportHeight() = false
            }.apply { add(inner, BorderLayout.NORTH) }
            return JScrollPane(tracking).apply { border = null; horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER }
        }

        // ---------- 1. Рекомендация

        /** Содержимое «Рекомендации»: описание и сигнатура, три блока для нашей замены (если она есть), затем пояснения и предупреждения. */
        private fun recommendContent(): JComponent = scrollTab(JPanel().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
            add(recHead); oursTemplate?.let { add(readOnlyBlocks(it)) }; add(recTail)
            for (c in components) (c as? JComponent)?.alignmentX = java.awt.Component.LEFT_ALIGNMENT
            addComponentListener(object : java.awt.event.ComponentAdapter() { override fun componentResized(e: java.awt.event.ComponentEvent) { recHead.revalidate(); recTail.revalidate() } })
        })

        private fun refreshRecommend(plan: RetirePlan, usage: String?, attention: Map<String, Int>) {
            fit(recHead, null, recommendationHeadHtml(plan))
            fit(recTail, null, recommendationTailHtml(plan, usage, attention))
        }

        private fun recommendTab(): Tab {
            if (pick != null) return pickRecommendTab(pick)
            val canBuild = first.verdict == RetireVerdict.READY && first.meta.defaultTemplate != null
            if (!canBuild) {
                // скрипт отказа построить нельзя (нет замены или сервер старше нужного), но скрипт хранимых функций RFUNC_* можно открыть и проверить на другой базе
                val helpers = first.meta.helperScript
                return Tab(recommendContent(), bar(helpers?.let { h -> Ui.button(t("udf.retire.openHelpers")) { actions.openScript(h) } }))
            }
            val ourRule = RfuncRules.rules[first.udf]
            return Tab(
                recommendContent(),
                bar(
                    Ui.button(t("udf.template.build")) { buildOurs() },
                    if (ourRule != null && UdfVariants.of(ourRule).size > 1) variantButton({ null }, { UdfVariants.of(ourRule) }) else null,
                    // скрипт только хранимых функций RFUNC_*: можно открыть и создать их заранее, до построения скрипта отказа
                    first.meta.helperScript?.let { helpers -> Ui.button(t("udf.retire.openHelpers")) { actions.openScript(helpers) } },
                ),
            )
        }

        /** Содержимое вкладки и её кнопки действий (внизу окна). */
        private class Tab(val content: JComponent, val bar: JPanel)

        private fun bar(vararg buttons: Component?): JPanel = JPanel(FlowLayout(FlowLayout.LEFT, 8, 4)).apply { buttons.filterNotNull().forEach { add(it) } }

        /** «Рекомендация» в режиме мастера: описание и сразу под ним «Подтвердить» (наша замена), скрипта нет. */
        private fun pickRecommendTab(pick: Pick): Tab {
            val ours = first.verdict == RetireVerdict.READY && first.meta.defaultTemplate != null
            val confirm = Ui.button(t("udf.pick.confirm")) { pick.onConfirm(null); dispose() }.apply {
                isEnabled = ours
                if (!ours) toolTipText = t("udf.pick.noOurs")
            }
            val buttons = bar(confirm, first.meta.helperScript?.let { helpers -> Ui.button(t("udf.retire.openHelpers")) { actions.openScript(helpers) } })
            return Tab(recommendContent(), buttons)
        }

        /** Высота блока с текстом подгоняется под содержимое, чтобы между описанием и полем ввода не оставалось пустого места. */
        private fun fit(pane: JEditorPane, scroll: JScrollPane?, html: String, max: Int = 560) {
            pane.text = html
            pane.caretPosition = 0
            if (scroll == null) return
            pane.setSize(Dimension(900, Short.MAX_VALUE.toInt()))
            val h = pane.preferredSize.height
            scroll.preferredSize = Dimension(940, minOf(max, h + 12))
            scroll.revalidate()
        }

        private fun buildOurs() {
            actions.rebuild(null, null) { r ->
                r.onSuccess { p -> openBuilt(p); refreshRecommend(p, null, emptyMap()) }.onFailure { error(it) }
            }
        }

        // ---------- 2. Альтернатива

        /** Не рекомендованный вариант: описание, чем он хуже, и кнопка (скрипт отказа с этой заменой или, в режиме мастера, подтверждение как своей). */
        private fun alternativeTab(template: String): Tab {
            // строится то, что показано на вкладке: шаблон с правилами подготовки аргументов (литерал остаётся литералом, без coalesce)
            val shown = altPrepared ?: template
            val main = if (pick != null) Ui.button(t("udf.pick.confirm")) { pick.onConfirm(shown); dispose() }
            else Ui.button(t("udf.template.build")) { actions.rebuild(shown, null) { r -> r.onSuccess { p -> openBuilt(p) }.onFailure { error(it) } } }
            val byCondition = if (pick == null && UdfVariants.of(template).size > 1) variantButton({ template }) { UdfVariants.of(template) } else null
            return Tab(
                scrollTab(JPanel().apply {
                    layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
                    add(altHead); altPrepared?.let { add(readOnlyBlocks(it)) }; add(altTail)
                    for (c in components) (c as? JComponent)?.alignmentX = java.awt.Component.LEFT_ALIGNMENT
                    addComponentListener(object : java.awt.event.ComponentAdapter() { override fun componentResized(e: java.awt.event.ComponentEvent) { altHead.revalidate(); altTail.revalidate() } })
                }),
                bar(main, byCondition),
            )
        }

        // ---------- 3. Своя замена

        /** Подтверждает шаблон из поля: проверяет его, совпадение с нашим означает нашу замену. */
        private fun confirmOwn(pick: Pick) {
            val text = customField.text.trim()
            if (text.isEmpty()) return error(IllegalArgumentException(t("udf.template.empty")))
            try { UdfTemplate.validate(text, first.meta.arity) } catch (e: IllegalArgumentException) { return error(e) }
            pick.onConfirm(text.takeIf { it != first.meta.defaultTemplate })
            dispose()
        }

        private fun customTab(): Tab {
            val field = JPanel(BorderLayout(6, 0)).apply {
                border = BorderFactory.createEmptyBorder(4, 10, 4, 10)
                add(proposalEditor(customField, editable = true), BorderLayout.CENTER)
            }
            // три блока сверху вниз: «Было» (входные :i1, :i2 …), «Аргументы» (подготовка :i → :p) и «Станет» (общее выражение через :p1, :p2 …)
            val top = JPanel().apply {
                layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
                add(customInfo); add(customResult); add(copyRow()); add(blockWas()); add(blockParams(customField))
                for (c in components) (c as? JComponent)?.alignmentX = java.awt.Component.LEFT_ALIGNMENT
                // высота текстовых блоков зависит от ширины: при её изменении пересчитываем
                addComponentListener(object : java.awt.event.ComponentAdapter() {
                    override fun componentResized(e: java.awt.event.ComponentEvent) { customInfo.revalidate(); customResult.revalidate() }
                })
            }
            val content = scrollTab(JPanel(BorderLayout()).apply { add(top, BorderLayout.CENTER); add(field, BorderLayout.SOUTH) })
            if (pick != null) {
                customField.addActionListener { confirmOwn(pick) }
                return Tab(content, bar(Ui.button(t("udf.pick.confirm")) { confirmOwn(pick) }))
            }
            customField.addActionListener { buildOwn() }
            // «Скрипт для условия» нужен, только когда в шаблоне больше одного варианта: кнопка появляется и исчезает вместе с вариантами
            val byCondition = variantButton({ customField.text.trim() }) { UdfVariants.of(customField.text.trim()) }
            val buttons = bar(Ui.button(t("udf.template.build")) { buildOwn() }, byCondition)
            fun sync() { byCondition.isVisible = customField.variantCount > 1; buttons.revalidate(); buttons.repaint() }
            customField.addStructureListener { sync() }
            sync()
            return Tab(content, buttons)
        }

        /**
         * Над «Было» справа: «копировать → Рекомендация», «копировать → Альтернатива» (если они есть) и «Сбросить». Копирование вставляет шаблон в редактор,
         * дальше его можно править; сброс очищает таблицу аргументов и выражение, чтобы начать с нуля.
         */
        private fun copyRow(): JComponent {
            fun button(icon: String, text: String, tip: String, action: () -> Unit) = javax.swing.JButton(text, Icons.action(icon)).apply {
                toolTipText = tip; isFocusable = false; margin = java.awt.Insets(2, 8, 2, 10)
                addActionListener {
                    action()
                    // после копирования таблица и выражение могут стать выше окна: подгоняем окно, а не прячем «Станет» под прокрутку
                    this@RetireWindow.validate()
                    if (this@RetireWindow.preferredSize.height > this@RetireWindow.height) this@RetireWindow.pack()
                }
            }
            val buttons = listOfNotNull(
                oursTemplate?.let { tpl -> button("copy", t("udf.dlg.copyAuto.button"), t("udf.dlg.copyAuto")) { customField.text = tpl } },
                altPrepared?.let { tpl -> button("copy", t("udf.dlg.copyAlt.button"), t("udf.dlg.copyAlt")) { customField.text = tpl } },
                button("delete", t("udf.dlg.reset"), t("udf.dlg.reset.tip")) { customField.text = "" },
            )
            // слева переключатель «Заменить 1-в-1»: только другое имя, аргументы не правятся
            val oneToOne = javax.swing.JCheckBox(t("udf.rename.toggle")).apply {
                toolTipText = t("udf.rename.toggle.tip"); isFocusable = false; isOpaque = false
                isSelected = customField.oneToOne
                addActionListener {
                    customField.oneToOne = isSelected
                    this@RetireWindow.validate()
                    if (this@RetireWindow.preferredSize.height > this@RetireWindow.height) this@RetireWindow.pack()
                }
            }
            customField.addStructureListener { oneToOne.isSelected = customField.oneToOne }
            val right = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply { isOpaque = false; buttons.forEach { add(it) } }
            return JPanel(BorderLayout()).apply {
                border = BorderFactory.createEmptyBorder(2, 10, 2, 10)
                add(oneToOne, BorderLayout.WEST); add(right, BorderLayout.EAST)
            }
        }

        private fun buildOwn() {
            val text = customField.text.trim()
            if (text.isEmpty()) return error(IllegalArgumentException(t("udf.template.empty")))
            actions.rebuild(text, null) { r ->
                r.onSuccess { p -> openBuilt(p); fit(customResult, null, customResultHtml(first, p)) }.onFailure { error(it) }
            }
        }

        // ---------- скрипт

        /**
         * Кнопка «Скрипт для варианта»: меню вариантов замены (по условиям шаблона), скрипт строится только по вызовам выбранного варианта,
         * остальные вызовы остаются как есть, а `DROP` функции закомментирован. [template] даёт шаблон на момент нажатия (null: наше правило),
         * [variants] условия его вариантов; когда вариант один, выбирать не из чего.
         */
        private fun variantButton(template: () -> String?, variants: () -> List<VariantInfo>): javax.swing.JButton {
            val button = Ui.button(t("udf.dlg.variantScript")) {}
            button.addActionListener {
                val text = template()
                val list = try {
                    if (text != null && text.isNotEmpty()) UdfTemplate.validate(text, first.meta.arity)
                    variants()
                } catch (e: IllegalArgumentException) { return@addActionListener error(e) }
                val menu = javax.swing.JPopupMenu()
                if (list.isEmpty()) menu.add(javax.swing.JMenuItem(t("udf.dlg.variantNone")).apply { isEnabled = false })
                list.forEachIndexed { i, info ->
                    menu.add(javax.swing.JMenuItem(info.label).apply {
                        addActionListener {
                            actions.rebuild(text?.takeIf { it.isNotEmpty() }, VariantChoice(i, list.map { it.conditions })) { r -> r.onSuccess { p -> openBuilt(p) }.onFailure { error(it) } }
                        }
                    })
                }
                menu.show(button, 0, button.height)
            }
            return button
        }

        /** Готовый скрипт сразу открывается в редакторе скриптов (в окне он был бы мал и неудобен), окно закрывается. */
        private fun openBuilt(p: RetirePlan) {
            val script = p.script ?: return error(IllegalStateException(t("udf.script.none")))
            actions.openScript(script)
            dispose()
        }

        private fun error(e: Throwable) {
            JOptionPane.showMessageDialog(this, e.message ?: e.toString(), t("common.error"), JOptionPane.WARNING_MESSAGE)
        }

        // ---------- 4. Проверка результатов

        private fun checkTab(): Tab {
            fun section(title: String, body: JComponent) = JPanel(BorderLayout(0, 4)).apply {
                alignmentX = java.awt.Component.LEFT_ALIGNMENT
                border = BorderFactory.createEmptyBorder(4, 10, 6, 10)
                add(JLabel(title).apply { font = font.deriveFont(Font.BOLD) }, BorderLayout.NORTH)
                add(body, BorderLayout.CENTER)
            }

            // значения аргументов: поля стоят внизу карточек аргументов (SQL-выражение как есть: строка в кавычках, число, cast, любое выражение; пусто или NULL это NULL нужного типа)
            val inputs = first.meta.inputs.ifEmpty { List(first.meta.arity) { "" } }
            if (paramFields.isEmpty()) inputs.forEachIndexed { _, type ->
                val example = argumentExample(type)
                paramFields += JTextField(20).apply {
                    font = mono
                    toolTipText = t("udf.dlg.check.value", example)
                    putClientProperty("JTextField.placeholderText", t("udf.dlg.check.placeholder", example))
                    addActionListener { compare() }
                }
            }

            // что проверяется: рекомендация, альтернатива или своя замена; показывается теми же блоками «Было — Аргументы — Станет», что на вкладках, плюс поля значений
            val exprHolder = JPanel(BorderLayout())
            val hasOurs = first.meta.defaultTemplate != null && oursTemplate != null
            // выбранная кнопка отмечена обводкой и цветом текста (акцент темы, как подчёркивание вкладок), без серой заливки
            val accent = javax.swing.UIManager.getColor("TabbedPane.underlineColor") ?: javax.swing.UIManager.getColor("Component.accentColor") ?: Color(0x2D6FC9)
            val choices = ArrayList<javax.swing.JButton>()
            fun choice(text: String, enabled: Boolean, choose: () -> Unit) = javax.swing.JButton(text).apply {
                isFocusable = false; isEnabled = enabled; margin = java.awt.Insets(2, 10, 2, 10)
                addActionListener { choose(); refreshExprLater?.invoke() }
                choices += this
            }
            fun mark(selected: javax.swing.JButton?) = choices.forEach { b ->
                val on = b === selected
                b.putClientProperty("JComponent.outline", if (on) accent else null)
                b.foreground = if (on) accent else javax.swing.UIManager.getColor("Button.foreground")
            }
            val oursButton = choice(t("udf.dlg.tab.recommend"), hasOurs) { checkTemplate = first.meta.defaultTemplate.orEmpty() }
            val altButton = altTemplate?.let { alt -> choice(t("udf.dlg.tab.alt"), true) { checkTemplate = alt } }
            val customButton = choice(t("udf.dlg.tab.custom"), true) { checkRaw = customField.text; followCustom = true }
            fun refreshExpr() {
                val ours = hasOurs && checkTemplate.trim() == first.meta.defaultTemplate
                val alt = !ours && altTemplate != null && checkTemplate.trim() == altTemplate
                mark(if (ours) oursButton else if (alt) altButton else customButton)
                exprHolder.removeAll()
                exprHolder.add(readOnlyBlocks(if (ours) oursTemplate else if (alt) UdfTemplate.withPreparation(checkTemplate) else checkTemplate) { i -> paramFields.getOrNull(i) }, BorderLayout.CENTER)
                exprHolder.revalidate(); exprHolder.repaint()
                // другой шаблон может быть выше (больше правил): подгоняем окно, а не режем содержимое
                if (isShowing) { this@RetireWindow.validate(); if (this@RetireWindow.preferredSize.height > this@RetireWindow.height) this@RetireWindow.pack() }
            }
            refreshExprLater = ::refreshExpr
            refreshExpr()
            val exprBody = JPanel(BorderLayout(0, 2)).apply {
                alignmentX = java.awt.Component.LEFT_ALIGNMENT
                // кнопки выбора над «Было», справа (как копирование и сброс на «Своей замене»)
                add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply {
                    border = BorderFactory.createEmptyBorder(2, 10, 2, 10)
                    add(oursButton); altButton?.let { add(it) }; add(customButton)
                }, BorderLayout.NORTH)
                add(exprHolder, BorderLayout.CENTER)
            }

            val intro = infoPane(wrapping = true).apply { alignmentX = java.awt.Component.LEFT_ALIGNMENT }
            fit(intro, null, "<html><body style='font-family:sans-serif'><p>${esc(t("udf.dlg.check.intro"))}</p></body></html>")
            val top = javax.swing.Box.createVerticalBox().apply {
                add(intro)
                add(exprBody)
            }
            // над результатами: вывод проверки слева и значок-подсказка справа (по клику объясняет, какая замена выполняется)
            val infoButton = javax.swing.JButton(Icons.info(false)).apply {
                isFocusable = false; isBorderPainted = false; isContentAreaFilled = false
                margin = java.awt.Insets(0, 2, 0, 2); toolTipText = t("udf.check.info.tip")
                cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
                addActionListener {
                    val popup = javax.swing.JPopupMenu()
                    // JLabel с HTML: перенос по заданной ширине и размер по шрифту (в JEditorPane внутри меню текст обрезался справа)
                    popup.add(JLabel(checkInfoHtml()).apply { border = BorderFactory.createEmptyBorder(8, 12, 10, 12) })
                    val size = popup.preferredSize
                    popup.show(this, width - size.width, height + 2)
                }
            }
            val verdictRow = JPanel(BorderLayout()).apply {
                border = BorderFactory.createEmptyBorder(4, 10, 2, 10)
                add(checkVerdict, BorderLayout.CENTER); add(infoButton, BorderLayout.EAST)
            }
            checkVerdict.border = BorderFactory.createEmptyBorder(2, 0, 2, 0)
            val results = JPanel(BorderLayout()).apply {
                add(verdictRow, BorderLayout.NORTH)
                add(JPanel(BorderLayout()).apply {
                    border = BorderFactory.createEmptyBorder(0, 10, 8, 10)
                    add(JScrollPane(checkResult).apply { preferredSize = Dimension(900, 170) }, BorderLayout.CENTER)
                }, BorderLayout.CENTER)
            }
            // вся вкладка одной областью с прокруткой: блоки меняются по высоте (другой шаблон, число аргументов), а результаты не должны вытеснять их и обрезать
            return Tab(
                scrollTab(JPanel(BorderLayout()).apply {
                    add(top, BorderLayout.NORTH)
                    add(results, BorderLayout.CENTER)
                    addComponentListener(object : java.awt.event.ComponentAdapter() { override fun componentResized(e: java.awt.event.ComponentEvent) { intro.revalidate() } })
                }),
                bar(Ui.button(t("udf.dlg.check.run")) { compare() }),
            )
        }

        private var refreshExprLater: (() -> Unit)? = null
        /** Что выполнено в последнем запуске проверки (показывается в подсказке над результатами). */
        private var lastVariant: String = ""

        private fun checkInfoHtml(): String = buildString {
            append("<html><div style='width:560px'><b>").append(esc(t("udf.check.info.title"))).append("</b><br>").append(esc(t("udf.check.info.intro"))).append("<ul style='margin-top:2px;margin-bottom:2px'>")
            for (k in listOf("udf.check.info.general", "udf.check.info.special", "udf.check.info.own")) append("<li>").append(esc(t(k))).append("</li>")
            append("</ul>")
            if (lastVariant.isNotBlank()) append("<b>").append(esc(t("udf.check.info.last"))).append("</b> ").append(esc(lastVariant))
            append("</div></html>")
        }

        /** Какой вариант замены выполнен: общий (как в поле), своя замена или упрощённый правилом под литеральные значения. */
        private fun variantText(values: List<String>, expr: String): String {
            val template = checkTemplate.trim().ifEmpty { null }
            if (template != null && template == altTemplate) return t("udf.check.variant.alt")
            if (template != null && template != first.meta.defaultTemplate) return t("udf.check.variant.custom")
            val general = try { UdfRetirement.replacementExpression(first, (1..values.size).joinToString(", ") { ":p$it" }, template) } catch (_: IllegalArgumentException) { return "" }
            val substituted = Regex(":p(\\d+)\\b").replace(general) { m -> values.getOrNull(m.groupValues[1].toInt() - 1) ?: m.value }
            if (substituted == expr) return t("udf.check.variant.general")
            return t("udf.check.variant.special")
        }

        /** Вызывает исходную UDF и замену на одних значениях в базе пользователя и показывает результаты рядом. */
        private fun compare() {
            if (unsafeCall(first.udf, paramFields.map { it.text })) {
                checkResult.text = t("udf.check.unsafe", first.udf); resetVerdict(); return
            }
            val values = paramFields.mapIndexed { i, f -> argument(f.text) }
            val args = values.joinToString(", ")
            val expr = try { UdfRetirement.replacementExpression(first, args, checkTemplate.trim().ifEmpty { null }) } catch (e: IllegalArgumentException) {
                checkResult.text = e.message.orEmpty(); resetVerdict(); return
            }
            val udfCall = "${first.udf}($args)"
            checkResult.text = ""
            resetVerdict()
            fun firstLine(e: Throwable) = "ERROR: ${e.message?.lineSequence()?.firstOrNull { l -> l.isNotBlank() }}"
            actions.evaluate(udfCall) { udf ->
                actions.evaluate(expr) { repl ->
                    val a = udf.map { it.shown() }.getOrElse { firstLine(it) }
                    val b = repl.map { it.shown() }.getOrElse { firstLine(it) }
                    checkResult.text = t("udf.check.udf", udfCall, a) + "\n" + t("udf.check.repl", expr, b)
                    lastVariant = variantText(values, expr)
                    val ua = udf.getOrNull()
                    val ub = repl.getOrNull()
                    val same = ua != null && ub != null && sameValue(ua.comparable, ub.comparable)
                    val sameType = ua != null && ub != null && ua.sameFamily(ub)
                    checkVerdict.text = when {
                        !same -> t("udf.check.diff")
                        !sameType -> t("udf.check.sameValueOtherType")
                        else -> t("udf.check.same")
                    }
                    checkVerdict.foreground = when {
                        !same -> Color(0xC62828)
                        !sameType -> Color(0xE65100)
                        else -> Color(0x2E7D32)
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ тексты

    /**
     * UDF `MOD` и `DIV` с нулевым или пустым (NULL) делителем роняют весь сервер Firebird 2.5, поэтому форма такой вызов не выполняет.
     * [texts] это поля значений по порядку аргументов (пустое поле и `NULL` значат NULL).
     */
    fun unsafeCall(udf: String, texts: List<String>): Boolean {
        if (udf.uppercase() !in setOf("MOD", "DIV") || texts.size < 2) return false
        val divisor = texts[1].trim()
        return divisor.isEmpty() || divisor.equals("null", ignoreCase = true) || divisor.toBigDecimalOrNull()?.signum() == 0
    }

    /** Пример значения для подсказки в поле: по объявленному типу (вводится любое SQL-выражение, пример показывает обычную запись). */
    fun argumentExample(declaredType: String): String {
        val d = declaredType.trim().uppercase().removeSuffix(" BY DESCRIPTOR")
        return when {
            d.startsWith("CSTRING") || d.startsWith("VARCHAR") || d.startsWith("CHAR") || d.startsWith("BLOB") -> "'текст'"
            d.startsWith("TIMESTAMP") -> "cast('2026-01-01 10:20:30' as timestamp)"
            d.startsWith("DATE") -> "cast('2026-01-01' as date)"
            d.startsWith("TIME") -> "cast('10:20:30' as time)"
            else -> "7"
        }
    }

    /**
     * Значение аргумента из формы: ровно то, что введено (только крайние пробелы убираются), без приведения типа и других преобразований:
     * это проверка, как поведёт себя вызов с данным значением, и ошибку сервера (если выражение не подходит) нужно видеть как есть. Можно любое
     * выражение: строки в кавычках, `cast(…)`, `NULL`, `cast(NULL as …)`; неявные преобразования Firebird работают. Единственное исключение: пустое
     * поле это `NULL`, потому что пустой аргумент (`F(, 1)`) это просто синтаксическая ошибка.
     */
    fun argument(text: String): String = text.trim().ifEmpty { "NULL" }

    /** Совпадение значений: строки равны, числа равны по значению (`3.0` и `3`), метки времени без дробной части. */
    fun sameValue(a: String, b: String): Boolean {
        if (a == b) return true
        fun norm(v: String) = v.replace(Regex("(\\d{2}:\\d{2}:\\d{2})\\.0+$"), "$1")
        if (norm(a) == norm(b)) return true
        if (a != a.trim() || b != b.trim()) return false
        return try { BigDecimal(a).compareTo(BigDecimal(b)) == 0 } catch (_: NumberFormatException) { false }
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\n", "<br>")

    private fun hex(c: Color) = "#%02x%02x%02x".format(c.red, c.green, c.blue)

    private fun StringBuilder.open() {
        val label = UIManager.getFont("Label.font")
        val fg = UIManager.getColor("Label.foreground") ?: Color.BLACK
        append("<html><body style='font-family:").append(label.family).append("; font-size:").append(label.size).append("pt; color:").append(hex(fg)).append("'>")
    }

    private fun StringBuilder.warnBlock(lines: List<String>, links: List<WarnLine> = emptyList()) {
        if (lines.isEmpty() && links.isEmpty()) return
        append("<table width='100%' cellpadding='7' cellspacing='0' bgcolor='").append(hex(warnBackground)).append("' style='border: 2px solid ").append(hex(warnBorder)).append("'><tr><td>")
        append("<font color='").append(hex(warnForeground)).append("'><b>").append(esc(t("udf.retire.warn"))).append("</b>")
        lines.forEach { append("<br>&nbsp;&bull;&nbsp;").append(esc(it)) }
        links.forEach { w ->
            append("<br>&nbsp;&bull;&nbsp;")
            if (w.note == null) append(esc(w.text))
            else append(esc(t(w.note))).append(" <a href='note:").append(w.note).append("'>").append(esc(t("udf.note.calls", w.count))).append("</a>").append(noteTail(w.note))
        }
        append("</font></td></tr></table>")
    }

    /** Условие варианта своей замены словами: «Если :p1 — непустая строка (литерал) и :p2 — число (литерал):». */
    fun conditionText(conditions: Map<Int, UdfTemplate.ArgKind>, prefix: String = "p"): String =
        t("udf.variant.if") + " " + conditions.entries.joinToString(" " + t("udf.variant.and") + " ") { (n, k) -> ":$prefix$n — ${k.shortTitle}" } + ":"

    /** Вкладка «Рекомендация», верх: зачем отказываться от UDF и сигнатура. Дальше идут блоки «Было — Аргументы — Станет». */
    fun recommendationHeadHtml(plan: RetirePlan): String = buildString {
        open()
        append("<p>").append(esc(t("udf.retire.why"))).append("</p>")
        if (plan.meta.signature.isNotBlank()) append("<p><tt>").append(esc(t("udf.signature", plan.meta.signature))).append("</tt></p>")
        append("</body></html>")
    }

    /** Вкладка «Рекомендация», низ: почему нет замены (если её нет) или что учесть, что сделает скрипт и чем замена отличается от UDF. */
    fun recommendationTailHtml(plan: RetirePlan, usage: String? = null, attention: Map<String, Int> = emptyMap()): String = buildString {
        open()
        val rule = RfuncRules.rules[plan.udf]
        val example = RfuncRules.example(plan.udf, plan.serverVersion)
        if (example == null) {
            append("<p><b>").append(esc(t("udf.retire.proposal"))).append("</b>")
            append("<br>").append(esc(t("udf.retire.noProposal")))
            when (plan.verdict) {
                RetireVerdict.NOT_RFUNC -> append("<br>").append(esc(t("udf.retire.notRfunc", plan.udf, plan.module)))
                RetireVerdict.MANUAL -> append("<br>").append(esc(t(plan.manualKey ?: "udf.retire.noRule", plan.udf)))
                RetireVerdict.NO_RULE -> append("<br>").append(esc(t("udf.retire.noRule", plan.udf)))
                else -> {}
            }
            if (plan.verdict == RetireVerdict.READY) append("<br>").append(esc(t("udf.retire.dropOnly", "DROP EXTERNAL FUNCTION ${Ddl.q(plan.udf)};")))
            else append("<br>").append(esc(t("udf.retire.templateHint")))
            append("</p>")
        } else {
            val expr = example.second
            val notes = ArrayList<String>()
            if (rule != null && rule.helpers.isNotEmpty()) notes += t("udf.retire.proposal.helpers", rule.helpers.sorted().joinToString(), rule.minVersion.orNewer)
            rule?.proposalNote?.let { notes += t(it) }
            if (CallArg.EMPTY_VARCHAR in expr) notes += t("udf.proposal.note.emptyVarchar")
            if (notes.isNotEmpty()) {
                append("<p><b>").append(esc(t("udf.retire.proposal.notes"))).append("</b><br><font size='-1' color='#555555'>")
                append(notes.joinToString("<br>") { "&nbsp;&bull;&nbsp;" + esc(it) })
                append("</font></p>")
            }
            if (usage == null && plan.verdict == RetireVerdict.READY) {
                append("<p><b>").append(esc(t("udf.retire.willDo"))).append("</b><br>")
                append(esc(if (plan.objects.isEmpty() && plan.blocked.isEmpty() && plan.others.isEmpty()) t("udf.retire.noDeps") else t("udf.retire.ready", plan.objects.size, plan.callsReplaced)))
                if (plan.alreadyDisabled.isNotEmpty()) append("<br>").append(esc(t("udf.retire.disabled", plan.alreadyDisabled.joinToString())))
                append("</p>")
            }
        }
        if (usage != null) append("<p><b>").append(esc(t("udf.pick.usage"))).append("</b><br>").append(esc(usage)).append("</p>")
        warnBlock(emptyList(), warningLines(plan, attention))
        append("</body></html>")
    }

    /** Вкладка «Альтернатива», верх: что это за вариант. Дальше идут блоки «Было — Аргументы — Станет». */
    fun alternativeIntroHtml(): String = buildString { open(); append("<p>").append(esc(t("udf.alt.intro"))).append("</p>"); append("</body></html>") }

    /** Вкладка «Альтернатива», низ: чем вариант хуже рекомендованного. */
    fun alternativeWorseHtml(plan: RetirePlan): String = buildString {
        open()
        plan.meta.alternativeNote?.let { note ->
            val keys = note.split(' ').filter { it.isNotEmpty() }
            // у пояснения может быть парный ключ «.better»: чем вариант лучше рекомендованного (отдельным блоком)
            val better = keys.map { "$it.better" }.filter { I18n.has(it) }
            append("<p><b>").append(esc(t("udf.alt.worse"))).append("</b>"); keys.forEach { append("<br>").append(esc(t(it))) }; append("</p>")
            if (better.isNotEmpty()) { append("<p><b>").append(esc(t("udf.alt.better"))).append("</b>"); better.forEach { append("<br>").append(esc(t(it))) }; append("</p>") }
        }
        append("</body></html>")
    }

    /** Вкладка «Своя замена», верх: как писать шаблон (список аргументов и правила их подготовки стоят ниже отдельной таблицей). */
    fun customIntroHtml(): String = buildString {
        open()
        append("<p>").append(esc(t("udf.dlg.custom.intro"))).append("</p>")
        append("</body></html>")
    }

    /** Вкладка «Своя замена», под таблицей аргументов: после построения скрипта итог, всегда предупреждения. */
    fun customResultHtml(first: RetirePlan, built: RetirePlan?): String = buildString {
        open()
        if (built != null) {
            append("<p><b>").append(esc(t("udf.retire.willDo"))).append("</b><br>")
            append(esc(if (built.objects.isEmpty() && built.blocked.isEmpty() && built.others.isEmpty()) t("udf.retire.noDeps") else t("udf.retire.ready", built.objects.size, built.callsReplaced)))
            append("</p>")
        }
        warnBlock(listOf(t("udf.dlg.custom.warn")) + (built?.let { warnings(it).filter { w -> w != t("udf.note.custom") } } ?: emptyList()))
        append("</body></html>")
    }

    /** Строка предупреждений: [note] ключ пояснения, у которого есть список мест (в окне это ссылка), [count] число мест. */
    class WarnLine(val text: String, val note: String? = null, val count: Int = 0)

    /** Отличия от UDF, пропущенное и невозможное; пусто, если сказать нечего. */
    fun warnings(plan: RetirePlan): List<String> = warningLines(plan).map { it.text }

    /** Продолжение пояснения после ссылки на места (если оно у него есть). */
    fun noteTail(key: String): String = if (key in RfuncRules.NOTE_TAILS) " " + esc(t("$key.tail")) else ""

    fun warningLines(plan: RetirePlan, extraNotes: Map<String, Int> = emptyMap()): List<WarnLine> {
        val lines = ArrayList<WarnLine>()
        if (plan.legacyBase) lines += WarnLine(t("udf.retire.legacyBase"))
        if (plan.verdict == RetireVerdict.NEEDS_NEWER_SERVER) lines += WarnLine(t("udf.retire.needsNewer", plan.udf, plan.requiredVersion!!.orNewer, plan.serverVersion.label))
        plan.notes.ifEmpty { extraNotes }.forEach { (k, v) -> lines += WarnLine("${t(k)} ${t("udf.note.calls", v)}", k, v) }
        // объекты, не тронутые только из-за небезопасного начала SUBSTR на 2.5, отдельно не перечисляются: о них говорит пояснение со ссылкой на места
        val manual = plan.blocked.filter { b -> b.problems.any { it.reason != RetirePlan.LEGACY_REASON } }
        if (manual.isNotEmpty()) lines += WarnLine(t("udf.retire.blocked", manual.joinToString { it.name }))
        plan.others.groupBy { it.typeName }.forEach { (type, deps) -> lines += WarnLine(t("udf.retire.others", type, deps.joinToString { it.name })) }
        if (plan.verdict == RetireVerdict.READY && !plan.canDrop) {
            val key = when {
                plan.waitsForServer && plan.needsManual -> "udf.retire.dropSkipped.both"
                plan.waitsForServer -> "udf.retire.dropSkipped.server"
                else -> "udf.retire.dropSkipped"
            }
            lines += WarnLine(t(key))
        }
        return lines
    }

    /** Окно со списком мест, где сработало пояснение [key]: двойной щелчок открывает объект на этой строке через [openAt]. */
    fun showPlaces(parent: Component, key: String, places: List<NotePlace>, openAt: (Kind, String, Int) -> Unit) {
        // дерево: вид объекта (число объектов) → объект (число вызовов) → строка и текст вызова
        val root = javax.swing.tree.DefaultMutableTreeNode()
        places.groupBy { it.kind }.toSortedMap().forEach { (kind, inKind) ->
            val kindNode = javax.swing.tree.DefaultMutableTreeNode(PlaceGroup(kind, kind.title, inKind.map { it.name }.distinct().size, true))
            inKind.groupBy { it.name }.toSortedMap().forEach { (name, inObject) ->
                val objectNode = javax.swing.tree.DefaultMutableTreeNode(PlaceGroup(kind, name, inObject.size, false))
                inObject.sortedBy { it.line }.forEach { objectNode.add(javax.swing.tree.DefaultMutableTreeNode(it)) }
                kindNode.add(objectNode)
            }
            root.add(kindNode)
        }
        val tree = javax.swing.JTree(root).apply {
            isRootVisible = false
            showsRootHandles = true
            // как дерево объектов базы: значок вида, жирный вид с синим числом, объекты обычным шрифтом, строки с вызовами моноширинным
            cellRenderer = object : javax.swing.tree.DefaultTreeCellRenderer() {
                private fun esc(x: String) = x.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                override fun getTreeCellRendererComponent(t: javax.swing.JTree, v: Any?, sel: Boolean, exp: Boolean, leaf: Boolean, row: Int, focus: Boolean): Component {
                    val o = (v as? javax.swing.tree.DefaultMutableTreeNode)?.userObject
                    val c = super.getTreeCellRendererComponent(t, "", sel, exp, leaf, row, focus)
                    val count = { n: Int -> if (sel) " ($n)" else " <font color=\"#3B6FD0\">($n)</font>" }
                    when (o) {
                        is PlaceGroup -> {
                            icon = Icons.of(o.kind)
                            text = "<html>" + esc(o.title) + count(o.count) + "</html>"
                            font = t.font.deriveFont(if (o.isKind) Font.BOLD else Font.PLAIN)
                        }
                        is NotePlace -> {
                            icon = null
                            text = "<html><font color=\"" + (if (sel) "#FFFFFF" else "#808080") + "\">" + o.line + "</font>&nbsp;&nbsp;<code>" + esc(o.snippet) + "</code></html>"
                            font = t.font.deriveFont(Font.PLAIN)
                        }
                    }
                    return c
                }
            }
            for (i in 0 until root.childCount) expandRow(i) // виды раскрыты, объекты свёрнуты
        }
        fun openSelected() {
            val pl = (tree.lastSelectedPathComponent as? javax.swing.tree.DefaultMutableTreeNode)?.userObject as? NotePlace ?: return
            openAt(pl.kind, pl.name, pl.line)
        }
        tree.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) { if (e.clickCount == 2) openSelected() }
        })
        tree.inputMap.put(javax.swing.KeyStroke.getKeyStroke("ENTER"), "openPlace")
        tree.actionMap.put("openPlace", object : javax.swing.AbstractAction() { override fun actionPerformed(e: java.awt.event.ActionEvent?) = openSelected() })
        val window = (parent as? java.awt.Window) ?: SwingUtilities.getWindowAncestor(parent)
        val dlg = JDialog(window, t(key), java.awt.Dialog.ModalityType.MODELESS)
        dlg.contentPane.layout = BorderLayout()
        dlg.contentPane.add(JLabel(t("udf.places.hint", places.size)).apply { border = BorderFactory.createEmptyBorder(6, 8, 6, 8) }, BorderLayout.NORTH)
        dlg.contentPane.add(JScrollPane(tree), BorderLayout.CENTER)
        dlg.setSize(860, 380)
        dlg.setLocationRelativeTo(parent)
        dlg.isVisible = true
    }

    /** Места, где сработало пояснение [key]: объект, строка в его тексте, фрагмент. */
    private class PlaceGroup(val kind: Kind, val title: String, val count: Int, val isKind: Boolean)

    class NotePlace(val kind: Kind, val name: String, val line: Int, val snippet: String)

    fun notePlaces(plan: RetirePlan, key: String): List<NotePlace> =
        plan.objects.flatMap { o -> o.rewrite.noteHits.filter { it.key == key }.map { NotePlace(o.kind, o.name, it.line + o.lineShift, it.snippet) } } +
            plan.blocked.flatMap { b -> b.noteHits.filter { it.key == key }.map { NotePlace(b.kind, b.name, it.line + b.lineShift, it.snippet) } }

    /** Текст для исходов без скрипта (и для проверок): то же, что показывает окно, одной строкой. */
    fun message(plan: RetirePlan): String = buildString {
        append(t("udf.retire.why")).append("\n\n")
        RfuncRules.example(plan.udf, plan.serverVersion)?.let { (call, expr) -> append(t("udf.retire.proposal.call", call)).append("\n    ").append(expr).append('\n') }
        when (plan.verdict) {
            RetireVerdict.NOT_RFUNC -> append(t("udf.retire.notRfunc", plan.udf, plan.module))
            RetireVerdict.MANUAL -> append(t(plan.manualKey ?: "udf.retire.noRule", plan.udf))
            RetireVerdict.NO_RULE -> append(t("udf.retire.noRule", plan.udf))
            RetireVerdict.NEEDS_NEWER_SERVER -> append(t("udf.retire.needsNewer", plan.udf, plan.requiredVersion!!.orNewer, plan.serverVersion.label))
            RetireVerdict.READY -> append(t("udf.retire.ready", plan.objects.size, plan.callsReplaced))
        }
    }
}
