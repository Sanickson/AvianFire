package avianfire

import java.awt.CardLayout
import java.awt.Component
import javax.swing.Icon
import javax.swing.JPanel
import javax.swing.JTabbedPane
import javax.swing.event.ChangeListener

/**
 * Внешний вид вкладок FlatLaf с крестиком закрытия только у выбранной вкладки и у той, над которой мышь.
 *
 * Крестик справа: обычный крестик FlatLaf. Крестик слева ([PROXY_CLOSE_LEFT] у строки заголовков): FlatLaf считает вкладки
 * незакрываемыми ([isTabClosable]), а крестик рисуем и нажимаем сами: при наведении на вкладку он занимает место значка типа
 * (у вкладки без значка место под него резервируется пустым значком, [getIconForTab]), у выбранной вкладки без наведения его нет.
 */
class HoverCloseTabbedPaneUI : com.formdev.flatlaf.ui.FlatTabbedPaneUI() {
    private val closeLeft: Boolean get() = tabPane?.getClientProperty(CLOSE_LEFT) == true

    /**
     * Где значок каждой вкладки был нарисован в последний раз относительно самой вкладки: это же зона нажатия крестика слева.
     * Относительно вкладки, потому что рисуется в координатах прокручиваемой области (когда вкладки не помещаются и ряд сдвинут),
     * а мышь приходит в координатах всей панели; границы вкладки в них даёт [JTabbedPane.getBoundsAt].
     */
    private val iconRects = HashMap<Int, java.awt.Rectangle>()

    /** Вкладка, у которой мышь прямо над крестиком (подсветка), или -1. */
    private var overClose = -1

    /**
     * Вкладка под мышью. Своя, а не [getRolloverTab]: FlatLaf сбрасывает её при каждой смене значка или названия (`setIconAt`), а у
     * выполняющейся вкладки значок меняется по таймеру, и крестик слева исчезал бы тут же.
     */
    private var hoverTab = -1

    /** У вкладки крестик спрятан ([ProxyTabs.setCloseHiddenAt]): идёт выполнение, вместо значка вращение. */
    private fun closeHidden(tabIndex: Int) =
        (tabPane.getComponentAt(tabIndex) as? javax.swing.JComponent)?.getClientProperty(CLOSE_HIDDEN) == true

    private fun leftClosable(tabIndex: Int) = closeLeft && super.isTabClosable(tabIndex) && !closeHidden(tabIndex)

    override fun isTabClosable(tabIndex: Int) = !closeLeft && super.isTabClosable(tabIndex)

    private val blank = object : Icon {
        override fun paintIcon(c: Component?, g: java.awt.Graphics?, x: Int, y: Int) {}
        override fun getIconWidth() = closeIcon?.iconWidth ?: 16
        override fun getIconHeight() = closeIcon?.iconHeight ?: 16
    }

    override fun getIconForTab(tabIndex: Int): Icon? {
        val icon = super.getIconForTab(tabIndex)
        return if (icon == null && leftClosable(tabIndex)) blank else icon
    }

    override fun paintIcon(g: java.awt.Graphics, tabPlacement: Int, tabIndex: Int, icon: Icon?, iconRect: java.awt.Rectangle, isSelected: Boolean) {
        if (leftClosable(tabIndex)) {
            rects.getOrNull(tabIndex)?.let { tab -> iconRects[tabIndex] = java.awt.Rectangle(iconRect.x - tab.x, iconRect.y - tab.y, iconRect.width, iconRect.height) }
            if (tabIndex == hoverTab) {
                paintCross(g, iconRect, tabIndex == overClose)
                return
            }
        }
        super.paintIcon(g, tabPlacement, tabIndex, icon, iconRect, isSelected)
    }

    private fun paintCross(g: java.awt.Graphics, r: java.awt.Rectangle, hot: Boolean) {
        val g2 = g.create() as java.awt.Graphics2D
        try {
            g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(java.awt.RenderingHints.KEY_STROKE_CONTROL, java.awt.RenderingHints.VALUE_STROKE_PURE)
            val fg = tabPane.foreground
            val side = maxOf(r.width, r.height, closeIcon?.iconWidth ?: 16)
            val cx = r.x + r.width / 2.0
            val cy = r.y + r.height / 2.0
            if (hot) {
                g2.color = java.awt.Color(fg.red, fg.green, fg.blue, 40)
                g2.fill(java.awt.geom.Ellipse2D.Double(cx - side / 2.0, cy - side / 2.0, side.toDouble(), side.toDouble()))
            }
            g2.color = java.awt.Color(fg.red, fg.green, fg.blue, if (hot) 235 else 150)
            g2.stroke = java.awt.BasicStroke(1.4f, java.awt.BasicStroke.CAP_ROUND, java.awt.BasicStroke.JOIN_ROUND)
            val d = side * 0.27
            g2.draw(java.awt.geom.Line2D.Double(cx - d, cy - d, cx + d, cy + d))
            g2.draw(java.awt.geom.Line2D.Double(cx + d, cy - d, cx - d, cy + d))
        } finally {
            g2.dispose()
        }
    }

    /** Спрятанный крестик справа не нажимается (место под него остаётся, чтобы вкладка не меняла ширину). */
    override fun getTabCloseHitArea(tabIndex: Int): java.awt.Rectangle =
        if (closeHidden(tabIndex)) java.awt.Rectangle() else super.getTabCloseHitArea(tabIndex)

    override fun paintTabCloseButton(g: java.awt.Graphics, tabIndex: Int, x: Int, y: Int, w: Int, h: Int) {
        if (closeHidden(tabIndex)) return
        if (tabIndex == tabPane.selectedIndex || tabIndex == getRolloverTab()) super.paintTabCloseButton(g, tabIndex, x, y, w, h)
    }

    /** Вкладка, чей крестик слева виден и находится под точкой (x, y), или -1. */
    private fun closeAt(x: Int, y: Int): Int {
        if (!closeLeft) return -1
        val i = tabForCoordinate(tabPane, x, y)
        if (i < 0 || i != hoverTab || !leftClosable(i)) return -1
        val rel = iconRects[i] ?: return -1
        val tab = tabPane.getBoundsAt(i)
        val r = java.awt.Rectangle(tab.x + rel.x, tab.y + rel.y, rel.width, rel.height)
        val side = maxOf(r.width, r.height, closeIcon?.iconWidth ?: 16)
        val hit = java.awt.Rectangle(r.x + r.width / 2 - side / 2 - 2, r.y + r.height / 2 - side / 2 - 2, side + 4, side + 4)
        return if (hit.contains(x, y)) i else -1
    }

    private fun setHover(index: Int) {
        if (index == hoverTab) return
        val old = hoverTab
        hoverTab = index
        if (closeLeft) for (i in listOf(old, index)) if (i in 0 until tabPane.tabCount) tabPane.repaint(tabPane.getBoundsAt(i))
    }

    private fun setOver(index: Int) {
        if (index == overClose) return
        val old = overClose
        overClose = index
        for (i in listOf(old, index)) if (i in 0 until tabPane.tabCount) tabPane.repaint(tabPane.getBoundsAt(i))
    }

    /** Идёт перетаскивание вкладки: крестики и наведение не показываются. */
    private var dragging = false

    /** Какую вкладку сейчас тянут (её рисуем выделенной рамкой и заливкой), или -1. */
    var dragTab = -1
        set(value) {
            if (field == value) return
            field = value
            tabPane?.repaint()
        }

    override fun paintTab(g: java.awt.Graphics, tabPlacement: Int, rects: Array<java.awt.Rectangle>, tabIndex: Int, iconRect: java.awt.Rectangle, textRect: java.awt.Rectangle) {
        super.paintTab(g, tabPlacement, rects, tabIndex, iconRect, textRect)
        if (tabIndex != dragTab) return
        // вкладку тянут: акцентная рамка и лёгкая заливка поверх неё, чтобы было видно, что она «взята»
        val r = rects[tabIndex]
        val g2 = g.create() as java.awt.Graphics2D
        try {
            g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
            val accent = javax.swing.UIManager.getColor("TabbedPane.underlineColor") ?: java.awt.Color(0x4A90D9)
            val arc = 12
            g2.color = java.awt.Color(accent.red, accent.green, accent.blue, 38)
            g2.fillRoundRect(r.x, r.y, r.width, r.height + arc, arc, arc)
            g2.color = accent
            g2.stroke = java.awt.BasicStroke(2f)
            g2.clip = java.awt.Rectangle(r.x - 2, r.y - 2, r.width + 4, r.height + 2)
            g2.drawRoundRect(r.x + 1, r.y + 1, r.width - 2, r.height + arc, arc, arc)
        } finally {
            g2.dispose()
        }
    }

    fun dragBegan() {
        dragging = true
        setOver(-1)
        setHover(-1)
    }

    /** Перетаскивание кончилось в точке события [e]: наведение определяется заново (вкладки к этому времени переставлены). */
    fun dragEnded(e: java.awt.event.MouseEvent) {
        dragging = false
        dragTab = -1
        mouseMoved(e)
    }

    /** Мышь двигалась по строке заголовков: подсветка крестика слева. */
    fun mouseMoved(e: java.awt.event.MouseEvent) {
        if (dragging) return
        setHover(tabForCoordinate(tabPane, e.x, e.y))
        setOver(closeAt(e.x, e.y))
    }

    /**
     * Нажатие левой кнопкой на крестик слева закрывает вкладку и не выбирает её (иначе выбор разворачивал бы заглушку вкладки).
     * Возвращает true, если событие обработано.
     */
    fun closeEvent(e: java.awt.event.MouseEvent): Boolean {
        if (e.id == java.awt.event.MouseEvent.MOUSE_EXITED) { setOver(-1); setHover(-1) }
        if (e.id == java.awt.event.MouseEvent.MOUSE_ENTERED) setHover(tabForCoordinate(tabPane, e.x, e.y))
        if (e.id !in listOf(java.awt.event.MouseEvent.MOUSE_PRESSED, java.awt.event.MouseEvent.MOUSE_RELEASED, java.awt.event.MouseEvent.MOUSE_CLICKED)) return false
        if (!javax.swing.SwingUtilities.isLeftMouseButton(e)) return false
        val i = closeAt(e.x, e.y)
        if (i < 0) return false
        if (e.id == java.awt.event.MouseEvent.MOUSE_RELEASED) {
            setOver(-1)
            setHover(-1)
            closeTab(i)
        }
        e.consume()
        return true
    }

    companion object {
        /** Клиентское свойство строки заголовков: крестик закрытия слева. */
        const val CLOSE_LEFT = "avianfire.closeLeft"

        /** Клиентское свойство заглушки вкладки: крестик закрытия не показывать и не нажимать. */
        const val CLOSE_HIDDEN = "avianfire.closeHidden"
    }
}

/** Область, в которой показывается содержимое выбранной вкладки одной или нескольких [ProxyTabs]. */
class ContentHost : JPanel(CardLayout()) {
    private fun name(c: Component) = System.identityHashCode(c).toString()

    fun attach(c: Component) = add(c, name(c))

    fun detach(c: Component) = remove(c)

    fun show(c: Component) = (layout as CardLayout).show(this, name(c))
}

/**
 * Вкладки, у которых заголовки и содержимое разнесены: заголовки в панели [strip] (внутри пустые заглушки), содержимое показывает
 * отдельная область [host]. Поэтому строку заголовков можно поставить где угодно (над деревом на всю ширину окна, в одной строке
 * с другой группой вкладок), а содержимое отдельно. Методы называются как у [JTabbedPane] и работают с настоящими компонентами вкладок.
 * Когда [host] делят несколько [ProxyTabs], снаружи следят, чтобы выбрана была вкладка только в одной из них (у другой индекс -1).
 */
class ProxyTabs(val host: ContentHost, closeOnHoverOnly: Boolean = false) {
    /**
     * Строка заголовков; клиентское свойство [PROXY] ведёт обратно к этому объекту (для кнопки закрытия вкладки). С [closeOnHoverOnly]
     * крестик закрытия у невыбранных вкладок виден, только когда над вкладкой мышь ([HoverCloseTabbedPaneUI]).
     */
    val strip: JTabbedPane = (if (closeOnHoverOnly) object : JTabbedPane() {
        override fun updateUI() { setUI(HoverCloseTabbedPaneUI()) }

        override fun processMouseEvent(e: java.awt.event.MouseEvent) {
            if ((ui as? HoverCloseTabbedPaneUI)?.closeEvent(e) == true) return
            when (e.id) {
                java.awt.event.MouseEvent.MOUSE_PRESSED -> dragPress(e)
                java.awt.event.MouseEvent.MOUSE_RELEASED -> dragEnd(e)
            }
            super.processMouseEvent(e)
        }

        override fun processMouseMotionEvent(e: java.awt.event.MouseEvent) {
            super.processMouseMotionEvent(e)
            (ui as? HoverCloseTabbedPaneUI)?.mouseMoved(e)
            if (e.id == java.awt.event.MouseEvent.MOUSE_DRAGGED) dragMove(e)
        }
    } else JTabbedPane()).apply {
        tabLayoutPolicy = JTabbedPane.SCROLL_TAB_LAYOUT
        putClientProperty(PROXY, this@ProxyTabs)
    }
    private val contents = ArrayList<Component>()

    /** Идёт перестановка вкладок: промежуточные события выбора никому не показываются. */
    private var moving = false

    /** Вкладки можно перетаскивать, меняя порядок (только у строки с [closeOnHoverOnly]: вкладки открытых объектов). */
    private val reorderable = closeOnHoverOnly
    private var dragIndex = -1
    private var dragStartX = 0
    private var dragGrab = 0
    private var dragging = false

    /**
     * История переходов (только у строки с [closeOnHoverOnly]: вкладки открытых объектов; живёт в памяти, пока открыта панель базы):
     * последние выбранные вкладки, самая свежая в конце. При закрытии выбранной вкладки выбирается предыдущая из истории,
     * а если истории нет, вкладка по умолчанию, соседняя.
     */
    private val history = ArrayList<Component>()
    private val trackHistory = closeOnHoverOnly

    /** Идёт удаление вкладки: выбор, который Swing делает сам, в историю не попадает. */
    private var removing = false

    init {
        strip.addChangeListener {
            if (moving) return@addChangeListener
            if (trackHistory && !removing) selectedComponent?.let { c -> history.remove(c); history.add(c) }
            showSelected()
        }
    }

    /** Вкладка [old] заменена вкладкой [new] (заглушка стала настоящей): в истории она остаётся на своём месте. */
    fun replaceInHistory(old: Component, new: Component) {
        val i = history.indexOf(old)
        if (i >= 0) history[i] = new
    }

    private fun dragPress(e: java.awt.event.MouseEvent) {
        dragging = false
        dragIndex = if (reorderable && javax.swing.SwingUtilities.isLeftMouseButton(e)) strip.indexAtLocation(e.x, e.y) else -1
        dragStartX = e.x
        // в каком месте вкладки её взяли: по нему считается, где окажется вкладка под мышью
        dragGrab = if (dragIndex >= 0) e.x - strip.getBoundsAt(dragIndex).x else 0
    }

    private fun dragEnd(e: java.awt.event.MouseEvent) {
        val wasDragging = dragging
        dragIndex = -1
        dragging = false
        if (wasDragging) {
            strip.cursor = java.awt.Cursor.getDefaultCursor()
            javax.swing.SwingUtilities.getWindowAncestor(strip)?.cursor = java.awt.Cursor.getDefaultCursor()
            (strip.ui as? HoverCloseTabbedPaneUI)?.dragEnded(e)
        }
    }

    /**
     * Вкладка тянется мышью: она меняется местами с соседней, когда её край (там, где она оказалась бы под мышью) проходит
     * середину соседней плюс [DRAG_HYSTERESIS] px. Порог в обратную сторону отстоит от середины на столько же в другую сторону,
     * поэтому между «вперёд» и «назад» есть зазор: от дрожания руки на пороге вкладки не прыгают туда и обратно.
     */
    private fun dragMove(e: java.awt.event.MouseEvent) {
        if (dragIndex < 0 || !javax.swing.SwingUtilities.isLeftMouseButton(e)) return
        if (!dragging) {
            if (kotlin.math.abs(e.x - dragStartX) < 6) return
            dragging = true
            (strip.ui as? HoverCloseTabbedPaneUI)?.dragBegan()
            val move = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.MOVE_CURSOR)
            strip.cursor = move
            javax.swing.SwingUtilities.getWindowAncestor(strip)?.cursor = move
        }
        if (dragIndex >= contents.size) { dragIndex = -1; return }
        (strip.ui as? HoverCloseTabbedPaneUI)?.dragTab = dragIndex
        // один обмен на событие мыши: границы вкладок после обмена пересчитывает moveTab
        val a = strip.getBoundsAt(dragIndex)
        val left = e.x - dragGrab
        val right = left + a.width
        if (dragIndex < contents.size - 1 && strip.getBoundsAt(dragIndex + 1).let { right > it.x + it.width / 2 + DRAG_HYSTERESIS }) {
            moveTab(dragIndex, dragIndex + 1); dragIndex++
            (strip.ui as? HoverCloseTabbedPaneUI)?.dragTab = dragIndex
        } else if (dragIndex > 0 && strip.getBoundsAt(dragIndex - 1).let { left < it.x + it.width / 2 - DRAG_HYSTERESIS }) {
            moveTab(dragIndex, dragIndex - 1); dragIndex--
            (strip.ui as? HoverCloseTabbedPaneUI)?.dragTab = dragIndex
        }
    }

    /** Переставляет вкладку с места [from] на место [to]; выбранной остаётся та же вкладка. */
    fun moveTab(from: Int, to: Int) {
        if (from == to || from !in contents.indices || to !in contents.indices) return
        val selected = strip.selectedIndex
        val stub = strip.getComponentAt(from)
        val title = strip.getTitleAt(from)
        val icon = strip.getIconAt(from)
        val disabledIcon = strip.getDisabledIconAt(from)
        val tip = strip.getToolTipTextAt(from)
        val background = strip.getBackgroundAt(from)
        val foreground = strip.getForegroundAt(from)
        val enabled = strip.isEnabledAt(from)
        val newSelected = when {
            selected == from -> to
            from < selected && to >= selected -> selected - 1
            from > selected && to <= selected -> selected + 1
            else -> selected
        }
        moving = true
        try {
            contents.add(to, contents.removeAt(from))
            strip.removeTabAt(from)
            strip.insertTab(title, icon, stub, tip, to)
            strip.setDisabledIconAt(to, disabledIcon)
            if (background != strip.background) strip.setBackgroundAt(to, background)
            if (foreground != strip.foreground) strip.setForegroundAt(to, foreground)
            strip.setEnabledAt(to, enabled)
            strip.selectedIndex = newSelected
        } finally {
            moving = false
        }
        showSelected()
        // сразу пересчитать границы вкладок: по ним следующий шаг перетаскивания решает, куда двигаться
        strip.revalidate()
        strip.doLayout()
    }

    val tabCount: Int get() = contents.size

    /** Крестик закрытия слева (при наведении вместо значка) или справа; только у строки с [closeOnHoverOnly]. */
    var closeLeft: Boolean
        get() = strip.getClientProperty(HoverCloseTabbedPaneUI.CLOSE_LEFT) == true
        set(value) {
            if (closeLeft == value) return
            strip.putClientProperty(HoverCloseTabbedPaneUI.CLOSE_LEFT, value)
            strip.revalidate()
            strip.repaint()
        }

    var selectedIndex: Int
        get() = strip.selectedIndex
        set(value) { strip.selectedIndex = value }

    var selectedComponent: Component?
        get() = contents.getOrNull(strip.selectedIndex)
        set(value) {
            val i = contents.indexOf(value)
            require(i >= 0) { "component not found in tabs" }
            strip.selectedIndex = i
        }

    var tabPlacement: Int
        get() = strip.tabPlacement
        set(value) { strip.tabPlacement = value }

    fun insertTab(title: String?, icon: Icon?, component: Component, tip: String?, index: Int) {
        val at = index.coerceIn(0, contents.size)
        contents.add(at, component)
        host.attach(component)
        strip.insertTab(title, icon, JPanel().apply { isOpaque = false }, tip, at)
    }

    fun addTab(title: String?, icon: Icon?, component: Component, tip: String?) = insertTab(title, icon, component, tip, contents.size)

    fun addTab(title: String?, component: Component) = insertTab(title, null, component, null, contents.size)

    fun removeTabAt(index: Int) {
        val wasSelected = index == strip.selectedIndex
        val c = contents.removeAt(index)
        history.remove(c)
        // события выбора при удалении приходят уже после изменения списка заголовков: список содержимого должен ему соответствовать
        removing = true
        try { strip.removeTabAt(index) } finally { removing = false }
        host.detach(c)
        if (trackHistory && wasSelected) {
            val back = history.lastOrNull { it in contents }
            if (back != null) strip.selectedIndex = contents.indexOf(back)
        }
        showSelected()
    }

    fun remove(component: Component) { indexOfComponent(component).takeIf { it >= 0 }?.let { removeTabAt(it) } }

    fun removeAll() {
        while (contents.isNotEmpty()) removeTabAt(contents.size - 1)
    }

    fun getComponentAt(index: Int): Component = contents[index]

    fun indexOfComponent(component: Component?): Int = contents.indexOf(component)

    fun getTitleAt(index: Int): String = strip.getTitleAt(index)

    fun setTitleAt(index: Int, title: String?) = strip.setTitleAt(index, title)

    fun setIconAt(index: Int, icon: Icon?) = strip.setIconAt(index, icon)

    /** Спрятать крестик закрытия у вкладки (пока в ней идёт выполнение) или вернуть. */
    fun setCloseHiddenAt(index: Int, hidden: Boolean) {
        val stub = strip.getComponentAt(index) as? javax.swing.JComponent ?: return
        if ((stub.getClientProperty(HoverCloseTabbedPaneUI.CLOSE_HIDDEN) == true) == hidden) return
        stub.putClientProperty(HoverCloseTabbedPaneUI.CLOSE_HIDDEN, if (hidden) true else null)
        strip.repaint()
    }

    fun getIconAt(index: Int): Icon? = strip.getIconAt(index)

    fun setEnabledAt(index: Int, enabled: Boolean) = strip.setEnabledAt(index, enabled)

    fun isEnabledAt(index: Int): Boolean = strip.isEnabledAt(index)

    fun addChangeListener(l: ChangeListener) = strip.addChangeListener { e -> if (!moving) l.stateChanged(e) }

    /**
     * Ширина строки заголовков по умолчанию равна ширине пустой заглушки, а не заголовков: вкладки раскладываются по ширине
     * контейнера. Когда строка стоит рядом с другой (две группы вкладок в одной строке), ей нужна ровно ширина своих вкладок:
     * она считается на такой же панели без содержимого, растянутой на всю ширину.
     */
    fun fitWidthToTabs() {
        if (contents.isEmpty()) return
        val probe = measure()
        val last = probe.getBoundsAt(probe.tabCount - 1)
        strip.preferredSize = java.awt.Dimension(last.x + last.width + 6, tabHeight(probe))
        strip.revalidate()
    }

    /**
     * Высота строки заголовков по умолчанию больше самих вкладок (под ними место для содержимого, которого здесь нет), и линия под
     * вкладками оказывается выше нижней границы строки. Высота подгоняется под вкладки; вызывать после настройки вида строки.
     */
    fun fitHeightToTabs() {
        val probe = measure(listOf("X"))
        strip.preferredSize = java.awt.Dimension(strip.preferredSize.width, tabHeight(probe))
        strip.revalidate()
    }

    /** Высота строки заголовков: у вкладок сверху от верха до низа вкладки, у вкладок снизу от верха вкладки до низа пробной панели (иначе строка была бы во всю высоту пробы). */
    private fun tabHeight(probe: JTabbedPane): Int = probe.getBoundsAt(0).let {
        if (probe.tabPlacement == JTabbedPane.BOTTOM) probe.height - it.y else it.y + it.height
    } + 1

    /** Такая же панель с теми же заголовками, растянутая по ширине, чтобы узнать размеры вкладок. */
    private fun measure(titles: List<String>? = null): JTabbedPane {
        val probe = JTabbedPane().apply {
            tabLayoutPolicy = JTabbedPane.SCROLL_TAB_LAYOUT
            tabPlacement = strip.tabPlacement
            for (key in listOf(com.formdev.flatlaf.FlatClientProperties.TABBED_PANE_TAB_TYPE, com.formdev.flatlaf.FlatClientProperties.TABBED_PANE_MINIMUM_TAB_WIDTH,
                com.formdev.flatlaf.FlatClientProperties.TABBED_PANE_TAB_CLOSABLE, com.formdev.flatlaf.FlatClientProperties.TABBED_PANE_TAB_AREA_INSETS,
                com.formdev.flatlaf.FlatClientProperties.TABBED_PANE_TAB_HEIGHT, com.formdev.flatlaf.FlatClientProperties.TABBED_PANE_TAB_INSETS)) putClientProperty(key, strip.getClientProperty(key))
            if (titles != null) titles.forEach { addTab(it, JPanel()) } else for (i in 0 until strip.tabCount) addTab(strip.getTitleAt(i), strip.getIconAt(i), JPanel())
            setSize(4000, 120)
            doLayout()
        }
        return probe
    }

    /** Показать содержимое выбранной вкладки (когда [host] делят несколько панелей). */
    fun showSelected() { contents.getOrNull(strip.selectedIndex)?.let { host.show(it) } }

    companion object {
        const val PROXY = "avianfire.proxyTabs"

        /** Зазор между порогами обмена вкладок при перетаскивании, px. */
        private const val DRAG_HYSTERESIS = 8
    }
}
