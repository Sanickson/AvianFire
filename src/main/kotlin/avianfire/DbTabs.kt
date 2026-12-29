package avianfire

import com.formdev.flatlaf.FlatClientProperties
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Component
import java.awt.GridLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.function.BiConsumer
import javax.swing.BorderFactory
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JTabbedPane
import javax.swing.JToggleButton
import javax.swing.SwingConstants
import javax.swing.UIManager

/**
 * Открытые базы (проекты) и их вкладки. Это содержимое окна справа: у каждой открытой базы своя панель вкладок,
 * показывается панель выбранной базы. Верхняя строка окна [strip]: кнопка на каждую открытую базу (они делят всю ширину поровну,
 * имя по центру) и справа кнопка открытия окна подключений.
 */
class DbTabs(private val closeTab: (ProxyTabs, Int) -> Unit) : JPanel(CardLayout()) {
    private val panes = LinkedHashMap<DbEntry, ProxyTabs>()

    /** Строки заголовков вкладок всех баз (показана строка выбранной базы): окно ставит её над или под областью содержимого. */
    val tabStrip = JPanel(CardLayout())
    private val buttons = LinkedHashMap<DbEntry, JToggleButton>()
    private val group = ButtonGroup()
    private val emptyPane = newPane()
    private val buttonsPanel = JPanel(GridLayout(1, 0, 0, 0)).apply { isOpaque = false }
    private val hint = JLabel(t("projects.hint"), SwingConstants.CENTER).apply { foreground = Color.GRAY }
    /** Серый значок базы и подсветка скруглённой таблеткой при наведении, как у кнопок баз рядом (жёлтая папка выбивалась из палитры строки). */
    private val openButton = object : JButton(Icons.large("connections", 22)) {
        override fun paintComponent(g: java.awt.Graphics) {
            if (model.isRollover) {
                val g2 = g.create() as java.awt.Graphics2D
                try {
                    g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
                    g2.color = Color(if (model.isPressed) 0xDADDE1 else 0xE6E8EB)
                    g2.fillRoundRect(3, 2, width - 6, height - 4, 14, 14)
                } finally {
                    g2.dispose()
                }
            }
            super.paintComponent(g)
        }
    }.apply {
        toolTipText = t("projects.open.tip")
        isFocusable = false
        isContentAreaFilled = false
        isBorderPainted = false
        isRolloverEnabled = true
        preferredSize = java.awt.Dimension(30, 34)
        addActionListener { onOpenDatabases() }
    }
    private val center = JPanel(CardLayout()).apply { isOpaque = false; add(hint, HINT); add(buttonsPanel, BUTTONS) }

    /** Верхняя строка окна: открытые базы и кнопка «Базы данных». */
    val strip = JPanel(BorderLayout(0, 0)).apply {
        // серый фон как у области без данных; выбранная база белая, как дерево объектов
        background = UIManager.getColor("Panel.background")
        // под строкой тонкая линия: выбранная база не сливается с рабочей областью
        // линия ближе к базам и бледнее; под ней небольшой зазор до вкладок
        border = stripBorder(SettingsStore.current.placement.bottom)
        add(center, BorderLayout.CENTER)
        add(openButton, BorderLayout.EAST)
    }

    /**
     * Рамка верхней строки: при вкладках сверху под ней тонкая линия и зазор до строки вкладок; при вкладках снизу линии нет,
     * содержимое идёт сразу под базами: верхние 4 px шапок редакторов и дерева объектов совпадают.
     */
    private fun stripBorder(bottom: Boolean): javax.swing.border.Border =
        if (bottom) BorderFactory.createEmptyBorder(2, 4, 0, 6)
        else BorderFactory.createCompoundBorder(
            BorderFactory.createCompoundBorder(
                BorderFactory.createEmptyBorder(0, 0, 2, 0),
                BorderFactory.createMatteBorder(0, 0, 1, 0, Color(0xE1E3E7)),
            ),
            BorderFactory.createEmptyBorder(2, 4, 2, 6),
        )

    /** Пользователь выбрал базу кнопкой в верхней строке (не при программном переключении). */
    var onSelected: (DbEntry) -> Unit = {}

    /** Нажата кнопка открытия окна баз. */
    var onOpenDatabases: () -> Unit = {}

    /** Нажат крестик на кнопке базы: закрыть проект (отключиться от базы). */
    var onCloseProject: (DbEntry) -> Unit = {}

    /** Сменилась выбранная вкладка или база: от неё зависит набор меню окна. */
    var onContextChanged: () -> Unit = {}

    /** Меню базы по правой кнопке на её кнопке в верхней строке. */
    var menuFor: (DbEntry) -> JPopupMenu? = { null }

    // ---------- серверы SSH: кнопки в той же строке, делят с базами выбор (один выбранный на всю строку) ----------

    private val serverButtons = LinkedHashMap<String, DbTabButton>()

    /** Выбрана кнопка сервера SSH: окно показывает его рабочую область. */
    var onServerSelected: (String) -> Unit = {}

    /** Нажат крестик на кнопке сервера. */
    var onServerClose: (String) -> Unit = {}

    /** Меню правой кнопки на кнопке сервера. */
    var serverMenuFor: (String) -> JPopupMenu? = { null }

    /** Показана рабочая область базы (кнопкой или программно): окно убирает область сервера. */
    var onDbShown: () -> Unit = {}

    /** Добавляет кнопку сервера [id] в строку; повторный вызов только обновляет название и цвет. */
    fun addServer(id: String, title: String, color: Color?) {
        serverButtons[id]?.let { it.title = title; it.markColor = color; it.toolTipText = title; it.repaint(); return }
        val button = DbTabButton(title, color).apply {
            badge = ">_"
            closeLeft = SettingsStore.current.closeOnLeft
            toolTipText = title
            addActionListener { onServerSelected(id) }
            onClose = { onServerClose(id) }
            addMouseListener(object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) = popup(e)
                override fun mouseReleased(e: MouseEvent) = popup(e)
                private fun popup(e: MouseEvent) {
                    if (e.isPopupTrigger) serverMenuFor(id)?.show(e.component, e.x, e.y)
                }
            })
        }
        group.add(button)
        buttonsPanel.add(button)
        serverButtons[id] = button
        refresh()
    }

    fun selectServer(id: String) {
        serverButtons[id]?.isSelected = true
        noteShown(id)
    }

    /** Недавно показанные базы ([DbEntry]) и серверы (id): первая это показанная сейчас. */
    private val recent = ArrayList<Any>()

    private fun noteShown(target: Any) {
        recent.remove(target)
        recent.add(0, target)
    }

    /** Предыдущая показанная база или сервер (не текущая; закрытые пропускаются): `DbEntry` или id сервера. */
    fun previousTarget(): Any? {
        recent.removeAll { (it is DbEntry && it !in panes) || (it is String && it !in serverButtons) }
        return recent.getOrNull(1)
    }

    /** Открытый сервер, который смотрели последним (или любой открытый); `null`, если серверов нет. */
    fun lastServer(): String? = recent.filterIsInstance<String>().firstOrNull { it in serverButtons } ?: serverButtons.keys.firstOrNull()

    fun removeServer(id: String) {
        serverButtons.remove(id)?.let { group.remove(it); buttonsPanel.remove(it) }
        refresh()
    }

    fun setServerLost(id: String, lost: Boolean) {
        serverButtons[id]?.lost = lost
    }

    /** Меню правого щелчка по заголовку вкладки (панель и номер вкладки). */
    var tabMenuFor: (ProxyTabs, Int) -> JPopupMenu? = { _, _ -> null }

    /** База, вкладки которой показаны сейчас; null, пока нет ни одной открытой базы. */
    var activeEntry: DbEntry? = null
        private set

    /** Панель вкладок показанной базы (пустая заглушка, если баз нет). */
    val active: ProxyTabs get() = activeEntry?.let { panes[it] } ?: emptyPane

    init {
        add(emptyPane.host, EMPTY)
        tabStrip.add(emptyPane.strip, EMPTY)
        (center.layout as CardLayout).show(center, HINT)
        applyPlacement()
        SettingsStore.addListener { javax.swing.SwingUtilities.invokeLater { applyPlacement(); applyCloseSide() } }
    }

    private fun newPane() = ProxyTabs(ContentHost(), closeOnHoverOnly = true).also { pane ->
        Ui.cardTabs(pane.strip); Ui.indentFirstTab(pane.strip)
        // вкладки объектов по высоте как таблетки баз над ними (30 px видимой части), отступы внутри уже стандартных и без минимальной ширины
        Ui.matchTabHeight(pane.strip)
        pane.strip.putClientProperty(FlatClientProperties.TABBED_PANE_TAB_INSETS, java.awt.Insets(3, 8, 3, 8))
        pane.strip.putClientProperty(FlatClientProperties.TABBED_PANE_MINIMUM_TAB_WIDTH, 0)
        pane.addChangeListener { javax.swing.SwingUtilities.invokeLater { onContextChanged() } }
        pane.strip.putClientProperty(FlatClientProperties.TABBED_PANE_TAB_CLOSABLE, true)
        pane.strip.putClientProperty(FlatClientProperties.TABBED_PANE_TAB_CLOSE_CALLBACK, BiConsumer<JTabbedPane, Int> { p, index ->
            (p.getClientProperty(ProxyTabs.PROXY) as? ProxyTabs)?.let { closeTab(it, index) }
        })
        pane.strip.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = popup(e)
            override fun mouseReleased(e: MouseEvent) = popup(e)
            private fun popup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val index = pane.strip.indexAtLocation(e.x, e.y)
                if (index >= 0) tabMenuFor(pane, index)?.show(e.component, e.x, e.y)
            }
        })
        // средняя кнопка (колёсико) закрывает вкладку, как в браузерах и IDE
        pane.strip.addMouseListener(object : MouseAdapter() {
            override fun mouseReleased(e: MouseEvent) {
                if (!javax.swing.SwingUtilities.isMiddleMouseButton(e)) return
                val index = pane.strip.indexAtLocation(e.x, e.y)
                if (index >= 0) closeTab(pane, index)
            }
        })
        // щелчок по заголовку не должен забирать фокус у содержимого: иначе курсор в редакторе мигает, а ввод уходит в заголовок
        pane.strip.isRequestFocusEnabled = false
        pane.strip.addMouseListener(object : MouseAdapter() {
            override fun mouseReleased(e: MouseEvent) {
                if (e.isPopupTrigger || !javax.swing.SwingUtilities.isLeftMouseButton(e) || pane.strip.indexAtLocation(e.x, e.y) < 0) return
                javax.swing.SwingUtilities.invokeLater { (pane.selectedComponent as? EditorTab)?.focusContent() }
            }
        })
        pane.tabPlacement = if (SettingsStore.current.placement.bottom) JTabbedPane.BOTTOM else JTabbedPane.TOP
        pane.closeLeft = SettingsStore.current.closeOnLeft
        pane.fitHeightToTabs()
    }

    /** Строка заголовков сверху или снизу (по настройке); сами заголовки у вкладок снизу рисуются зеркально. */
    private fun applyPlacement() {
        val place = if (SettingsStore.current.placement.bottom) JTabbedPane.BOTTOM else JTabbedPane.TOP
        (panes.values + emptyPane).forEach { it.tabPlacement = place; it.fitHeightToTabs() }
        strip.border = stripBorder(place == JTabbedPane.BOTTOM)
        strip.revalidate(); strip.repaint()
    }

    /** Крестик закрытия у вкладок объектов и кнопок баз слева или справа (по настройке). */
    private fun applyCloseSide() {
        val left = SettingsStore.current.closeOnLeft
        panes.values.forEach { it.closeLeft = left }
        buttons.values.forEach { (it as? DbTabButton)?.closeLeft = left }
        serverButtons.values.forEach { it.closeLeft = left }
    }

    private fun key(entry: DbEntry) = System.identityHashCode(entry).toString()

    fun paneOrNull(entry: DbEntry): ProxyTabs? = panes[entry]

    /** Панель вкладок базы; создаётся вместе с кнопкой в верхней строке, когда база открыта. */
    fun paneFor(entry: DbEntry): ProxyTabs = panes.getOrPut(entry) {
        val pane = newPane()
        pane.host.putClientProperty(Ui.DB_ENTRY, entry)
        add(pane.host, key(entry))
        tabStrip.add(pane.strip, key(entry))
        val color = entry.color?.let { runCatching { Color.decode(it) }.getOrNull() }
        applyUnderline(pane, entry)
        val button = DbTabButton(entry.name, color).apply {
            closeLeft = SettingsStore.current.closeOnLeft
            toolTipText = "${entry.name}  (${entry.address}/${entry.path})"
            addActionListener { activate(entry); onSelected(entry) }
            onClose = { onCloseProject(entry) }
            addMouseListener(object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) = popup(e)
                override fun mouseReleased(e: MouseEvent) = popup(e)
                private fun popup(e: MouseEvent) {
                    if (e.isPopupTrigger) menuFor(entry)?.show(e.component, e.x, e.y)
                }
            })
        }
        group.add(button)
        buttonsPanel.add(button)
        buttons[entry] = button
        refresh()
        pane
    }

    /**
     * Линия выбранной вкладки в цвет метки базы (без метки яркая линия темы). Цвет один в обоих состояниях: FlatLaf рисует линию
     * ярко только пока фокус на самих заголовках, иначе бледно, и вкладки объектов (у них заголовки никогда не в фокусе) отличались бы
     * от внутренних вкладок редакторов.
     */
    private fun applyUnderline(pane: ProxyTabs, entry: DbEntry) {
        val hex = String.format("#%06X", RunStripe.colorFor(entry).rgb and 0xFFFFFF)
        val style = "underlineColor: $hex; inactiveUnderlineColor: $hex"
        pane.strip.putClientProperty(FlatClientProperties.STYLE, style)
        pane.strip.updateUI()
        pane.strip.repaint()
    }

    /** Свойства базы изменились (имя, цвет): обновляет кнопку и линию вкладок открытой базы. */
    fun updateAppearance(entry: DbEntry) {
        val pane = panes[entry] ?: return
        val color = entry.color?.let { runCatching { Color.decode(it) }.getOrNull() }
        applyUnderline(pane, entry)
        Ui.markTabsIn(pane.host)
        (buttons[entry] as? DbTabButton)?.apply {
            title = entry.name
            markColor = color
            toolTipText = "${entry.name}  (${entry.address}/${entry.path})"
            repaint()
        }
        refresh()
    }

    /** Красная точка на кнопке базы, пока связь с ней потеряна. */
    fun setLost(entry: DbEntry, lost: Boolean) {
        (buttons[entry] as? DbTabButton)?.lost = lost
    }

    fun activate(entry: DbEntry) {
        if (entry !in panes) return
        activeEntry = entry
        noteShown(entry)
        (layout as CardLayout).show(this, key(entry))
        (tabStrip.layout as CardLayout).show(tabStrip, key(entry))
        buttons[entry]?.isSelected = true
        refresh()
        onDbShown()
        onContextChanged()
    }

    /** Все вкладки всех баз (для проверки несохранённого при выходе). */
    fun allTabs(): List<Component> = panes.values.flatMap { p -> (0 until p.tabCount).map { p.getComponentAt(it) } }

    /** Закрывает проект базы: убирает её кнопку и панель вкладок (сами вкладки закрыть заранее) и показывает соседнюю. */
    fun removeProject(entry: DbEntry) {
        val pane = panes[entry] ?: return
        panes.remove(entry)
        remove(pane.host)
        tabStrip.remove(pane.strip)
        buttons.remove(entry)?.let { group.remove(it); buttonsPanel.remove(it) }
        if (activeEntry === entry) {
            val next = panes.keys.firstOrNull()
            activeEntry = null
            if (next != null) activate(next) else { (layout as CardLayout).show(this, EMPTY); (tabStrip.layout as CardLayout).show(tabStrip, EMPTY) }
        }
        refresh()
    }

    /** Подсказка вместо кнопок, пока нет открытых баз. */
    fun refresh() {
        (center.layout as CardLayout).show(center, if (panes.isEmpty() && serverButtons.isEmpty()) HINT else BUTTONS)
        buttonsPanel.revalidate(); buttonsPanel.repaint()
        strip.revalidate(); strip.repaint()
    }

    private companion object {
        const val EMPTY = "empty"
        const val HINT = "hint"
        const val BUTTONS = "buttons"
    }
}

/** Кнопка базы в верхней строке: выбранная белая таблетка, остальные серые; при наведении появляется крестик закрытия (слева или справа, [closeLeft]). */
private class DbTabButton(var title: String, var markColor: Color?) : JToggleButton() {
    /** Нажат крестик. */
    var onClose: () -> Unit = {}

    /** Пометка перед названием (у кнопки сервера SSH `>_`). */
    var badge: String? = null

    /** Связь с базой потеряна: перед названием красная точка. */
    var lost = false
        set(value) {
            if (field == value) return
            field = value
            repaint()
        }

    /** Крестик слева (как у вкладок объектов при такой же настройке) или справа. */
    var closeLeft = true
        set(value) {
            if (field == value) return
            field = value
            repaint()
        }

    init {
        isFocusable = false
        isContentAreaFilled = false
        isBorderPainted = false
        isRolloverEnabled = true
        preferredSize = java.awt.Dimension(80, 34)
        enableEvents(java.awt.AWTEvent.MOUSE_EVENT_MASK)
    }

    private val closeZone get() = if (closeLeft) 5..27 else (width - 27)..(width - 5)

    override fun processMouseEvent(e: MouseEvent) {
        // нажатие на крестик закрывает базу и не переключает выбор
        if (model.isRollover && e.x in closeZone && e.id in listOf(MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED, MouseEvent.MOUSE_CLICKED)) {
            if (e.id == MouseEvent.MOUSE_RELEASED && javax.swing.SwingUtilities.isLeftMouseButton(e)) onClose()
            e.consume()
            return
        }
        super.processMouseEvent(e)
    }

    private fun readable(c: Color): Color {
        var r = c
        fun luminance(x: Color) = (0.299 * x.red + 0.587 * x.green + 0.114 * x.blue) / 255
        while (luminance(r) > 0.55 && r != Color.BLACK) r = r.darker()
        return r
    }

    private fun blend(a: Color, b: Color, share: Double) =
        Color((a.red * (1 - share) + b.red * share).toInt(), (a.green * (1 - share) + b.green * share).toInt(), (a.blue * (1 - share) + b.blue * share).toInt())

    private fun clip(text: String, fm: java.awt.FontMetrics, max: Int): String {
        if (fm.stringWidth(text) <= max) return text
        var s = text
        while (s.isNotEmpty() && fm.stringWidth("$s…") > max) s = s.dropLast(1)
        return "$s…"
    }

    /** Разделитель справа рисуется только между двумя невыбранными соседями без наведения. */
    private fun separatorVisible(): Boolean {
        if (isSelected || model.isRollover) return false
        val siblings = parent?.components ?: return false
        val next = siblings.getOrNull(siblings.indexOf(this) + 1) as? DbTabButton ?: return false
        return !next.isSelected && !next.model.isRollover
    }

    override fun paintComponent(g: java.awt.Graphics) {
        val g2 = g.create() as java.awt.Graphics2D
        try {
            g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING, java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            val w = width
            val h = height
            val tree = UIManager.getColor("Tree.background") ?: Color.WHITE
            val arc = 14
            if (isSelected) {
                // «утопленная» таблетка: белая, со скруглением и тонкой рамкой, отделена от остальной строки
                g2.color = tree
                g2.fillRoundRect(2, 2, w - 4, h - 4, arc, arc)
                g2.color = Color(0xC4C8CE)
                g2.drawRoundRect(2, 2, w - 5, h - 5, arc, arc)
                g2.color = Color(0xE3E5E9)
                g2.drawLine(arc / 2 + 3, 3, w - arc / 2 - 4, 3)
            } else {
                // неактивная: такая же серая рамка, как у выбранной, без белой заливки, при наведении ещё и серая заливка
                if (model.isRollover) {
                    g2.color = Color(0xE6E8EB)
                    g2.fillRoundRect(2, 2, w - 4, h - 4, arc, arc)
                }
                g2.color = Color(0xC4C8CE)
                g2.drawRoundRect(2, 2, w - 5, h - 5, arc, arc)
            }
            g2.font = font.deriveFont(if (isSelected) java.awt.Font.BOLD else java.awt.Font.PLAIN)
            val fm = g2.fontMetrics
            val text = clip(badge?.let { "$it $title" } ?: title, fm, w - 64)
            // метка базы: название цветом базы (светлые цвета темнеют, чтобы читались на белом и сером)
            val label = markColor?.let { readable(it) }
            g2.color = when {
                label != null -> if (isSelected) label else blend(label, Color(0x6B7078), 0.35)
                isSelected -> UIManager.getColor("Label.foreground") ?: Color.BLACK
                else -> Color(0x6B7078)
            }
            g2.drawString(text, (w - fm.stringWidth(text)) / 2, (h + fm.ascent - fm.descent) / 2)
            if (lost) {
                g2.color = Color(0xD93025)
                val d = 8
                g2.fillOval((w - fm.stringWidth(text)) / 2 - d - 5, (h - d) / 2, d, d)
            }
            if (model.isRollover) {
                // крестик закрытия: слева, как у проектов в PyCharm, или справа
                g2.color = Color(0x80858C)
                g2.stroke = java.awt.BasicStroke(1.4f, java.awt.BasicStroke.CAP_ROUND, java.awt.BasicStroke.JOIN_ROUND)
                val cy = h / 2
                val x0 = if (closeLeft) 12 else w - 20
                g2.drawLine(x0, cy - 4, x0 + 8, cy + 4)
                g2.drawLine(x0 + 8, cy - 4, x0, cy + 4)
            }
        } finally {
            g2.dispose()
        }
    }
}
