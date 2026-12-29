package avianfire

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.LayoutManager
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Ellipse2D
import java.awt.geom.RoundRectangle2D
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.Scrollable
import javax.swing.UIManager

/** Рисунок на значке плитки (рисуется кодом, как остальные значки приложения). */
enum class TileGlyph { SERVER, SERVER_PROXY, SERVER_JUMP, DATABASE, DATABASE_LOCAL, DATABASE_TUNNEL, DATABASE_PROXY, KEY, KEY_PASSWORD, KEY_AGENT, SHIELD, TUNNEL, TUNNEL_OFF, PROXY_SOCKS, PROXY_HTTP }

/**
 * Плитка списка: значок с цветом [accent], название, пояснение [subtitle] и справа необязательные подпись [extra] и точка состояния [status].
 * [id] связывает плитку с объектом, из которого она сделана.
 */
class Tile(
    val id: Any,
    val title: String,
    val subtitle: String,
    val glyph: TileGlyph,
    val accent: Color,
    val status: Color? = null,
    val extra: String? = null,
    /** Короткая метка в правом нижнем углу значка (например, номер драйвера). */
    val badge: String? = null,
    /** Подпись внутри значка туннеля, между стрелками: через что он идёт. */
    val mark: String? = null,
)

/**
 * Список плиток в несколько колонок (как хосты в Termius): число колонок зависит от ширины, плитки растягиваются. Выбор щелчком и стрелками,
 * двойной щелчок и Enter вызывают [onActivate], Delete [onDelete], правая кнопка [menuFor]. Кладётся в `JScrollPane`.
 */
class TileGrid : JPanel(null), Scrollable {
    var onActivate: (Tile) -> Unit = {}
    var onDelete: (Tile) -> Unit = {}
    var onSelect: (Tile?) -> Unit = {}
    var menuFor: (Tile) -> JPopupMenu? = { null }

    /** Текст фильтра: его вхождения в названии и пояснении плиток подсвечиваются (без учёта регистра). */
    var highlight: String = ""

    private var tiles: List<Tile> = emptyList()
    private val views = ArrayList<TileView>()
    var selectedId: Any? = null
        private set

    val selected: Tile? get() = tiles.firstOrNull { it.id == selectedId }

    init {
        layout = GridLayoutManager()
        isFocusable = true
        border = javax.swing.BorderFactory.createEmptyBorder(PAD, PAD, PAD, PAD)
        addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) { requestFocusInWindow() }
        })
        addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                when (e.keyCode) {
                    KeyEvent.VK_LEFT -> move(-1)
                    KeyEvent.VK_RIGHT -> move(1)
                    KeyEvent.VK_UP -> move(-columns())
                    KeyEvent.VK_DOWN -> move(columns())
                    KeyEvent.VK_ENTER -> selected?.let { onActivate(it) }
                    KeyEvent.VK_DELETE -> selected?.let { onDelete(it) }
                    KeyEvent.VK_BACK_SPACE -> if (e.isMetaDown) selected?.let { onDelete(it) }
                }
            }
        })
    }

    private fun columns(): Int = (layout as GridLayoutManager).columnsFor(width - 2 * PAD).coerceAtLeast(1)

    private fun move(delta: Int) {
        if (tiles.isEmpty()) return
        val i = tiles.indexOfFirst { it.id == selectedId }
        select(tiles[(if (i < 0) 0 else i + delta).coerceIn(0, tiles.lastIndex)].id)
    }

    /** Заменяет плитки; выбранная остаётся выбранной, если она есть в новом списке (иначе первая). */
    fun setTiles(list: List<Tile>) {
        tiles = list
        removeAll(); views.clear()
        for (t in list) { val v = TileView(t); views += v; add(v) }
        if (tiles.none { it.id == selectedId }) selectedId = tiles.firstOrNull()?.id
        views.forEach { it.repaint() }
        revalidate(); repaint()
        onSelect(selected)
    }

    fun select(id: Any?) {
        selectedId = id
        views.forEach { it.repaint() }
        scrollRectToVisible(views.firstOrNull { it.tile.id == id }?.bounds ?: return)
        onSelect(selected)
    }

    private inner class TileView(val tile: Tile) : JComponent() {
        private var hover = false

        init {
            toolTipText = tile.subtitle.takeIf { it.isNotBlank() }?.let { "${tile.title}: $it" }
            addMouseListener(object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    this@TileGrid.requestFocusInWindow()
                    select(tile.id)
                    if (e.isPopupTrigger) popup(e)
                }
                override fun mouseReleased(e: MouseEvent) { if (e.isPopupTrigger) popup(e) }
                override fun mouseClicked(e: MouseEvent) { if (e.clickCount == 2 && e.button == MouseEvent.BUTTON1) onActivate(tile) }
                override fun mouseEntered(e: MouseEvent) { hover = true; repaint() }
                override fun mouseExited(e: MouseEvent) { hover = false; repaint() }
            })
        }

        private fun popup(e: MouseEvent) { menuFor(tile)?.show(this, e.x, e.y) }

        override fun paintComponent(g0: Graphics) {
            val g = g0 as Graphics2D
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            val chosen = tile.id == selectedId
            val base = UIManager.getColor("TextField.background") ?: Color.WHITE
            val borderColor = UIManager.getColor("Component.borderColor") ?: Color(0xD0D0D0)
            val focus = UIManager.getColor("Component.focusColor") ?: Color(0x4A90E2)
            val shape = RoundRectangle2D.Float(1f, 1f, width - 2f, height - 2f, 14f, 14f)
            g.color = if (hover && !chosen) blend(base, borderColor, 0.18f) else base
            g.fill(shape)
            g.stroke = BasicStroke(if (chosen) 2f else 1f)
            g.color = if (chosen) focus else borderColor
            g.draw(shape)
            // значок
            val box = ICON
            val ix = 12; val iy = (height - box) / 2
            g.color = tile.accent
            g.fill(RoundRectangle2D.Float(ix.toFloat(), iy.toFloat(), box.toFloat(), box.toFloat(), 12f, 12f))
            glyph(g, tile.glyph, ix, iy, box, tile.mark)
            tile.badge?.let { badge(g, it, ix, iy, box, tile.accent) }
            // справа точка состояния и подпись
            var right = width - 14
            tile.status?.let {
                g.color = it
                g.fill(Ellipse2D.Float((right - 10).toFloat(), (height - 10) / 2f, 10f, 10f))
                right -= 18
            }
            val fg = UIManager.getColor("Label.foreground") ?: Color.BLACK
            val gray = UIManager.getColor("Label.disabledForeground") ?: Color.GRAY
            val titleFont = font.deriveFont(Font.BOLD, 15f)
            val subFont = font.deriveFont(12.5f)
            tile.extra?.let { text ->
                g.font = subFont
                val w = g.fontMetrics.stringWidth(text)
                g.color = gray
                g.drawString(text, right - w, (height + g.fontMetrics.ascent) / 2 - 2)
                right -= w + 12
            }
            val left = ix + box + 14
            val room = (right - left).coerceAtLeast(20)
            g.font = titleFont
            g.color = fg
            drawMarked(g, clip(tile.title, g, room), left, height / 2 - 4, fg)
            g.font = subFont
            drawMarked(g, clip(tile.subtitle, g, room), left, height / 2 + 14, gray)
        }

        /** Строка [text] с подсветкой вхождений [highlight] под буквами. */
        private fun drawMarked(g: Graphics2D, text: String, x: Int, y: Int, color: Color) {
            val q = highlight
            if (q.isNotEmpty()) {
                val fm = g.fontMetrics
                g.color = Color(255, 196, 0, 120)
                var from = text.indexOf(q, 0, ignoreCase = true)
                while (from >= 0) {
                    val x0 = x + fm.stringWidth(text.substring(0, from))
                    val w = fm.stringWidth(text.substring(from, from + q.length))
                    g.fill(RoundRectangle2D.Float(x0.toFloat() - 1, (y - fm.ascent).toFloat(), w + 2f, (fm.ascent + fm.descent).toFloat(), 4f, 4f))
                    from = text.indexOf(q, from + q.length, ignoreCase = true)
                }
            }
            g.color = color
            g.drawString(text, x, y)
        }

        private fun clip(text: String, g: Graphics2D, room: Int): String {
            val fm = g.fontMetrics
            if (fm.stringWidth(text) <= room) return text
            var s = text
            while (s.isNotEmpty() && fm.stringWidth("$s…") > room) s = s.dropLast(1)
            return "$s…"
        }

        private fun blend(a: Color, b: Color, k: Float) = Color(
            (a.red + (b.red - a.red) * k).toInt(), (a.green + (b.green - a.green) * k).toInt(), (a.blue + (b.blue - a.blue) * k).toInt(),
        )

        override fun getPreferredSize() = Dimension(MIN_WIDTH, TILE_HEIGHT)
    }

    /** Колонки по ширине: плитки не уже [MIN_WIDTH], делят ширину поровну. */
    private class GridLayoutManager : LayoutManager {
        fun columnsFor(width: Int) = ((width + GAP) / (MIN_WIDTH + GAP)).coerceAtLeast(1)

        override fun addLayoutComponent(name: String?, comp: Component?) {}
        override fun removeLayoutComponent(comp: Component?) {}
        override fun preferredLayoutSize(parent: Container): Dimension = size(parent)
        override fun minimumLayoutSize(parent: Container): Dimension = Dimension(MIN_WIDTH + 2 * PAD, TILE_HEIGHT + 2 * PAD)

        private fun size(parent: Container): Dimension {
            val inset = parent.insets
            val avail = (parent.width - inset.left - inset.right).takeIf { it > 0 } ?: (MIN_WIDTH * 2 + GAP)
            val cols = columnsFor(avail)
            val rows = (parent.componentCount + cols - 1) / cols
            return Dimension(MIN_WIDTH + inset.left + inset.right, inset.top + inset.bottom + rows * TILE_HEIGHT + (rows - 1).coerceAtLeast(0) * GAP)
        }

        override fun layoutContainer(parent: Container) {
            val inset = parent.insets
            val avail = parent.width - inset.left - inset.right
            val cols = columnsFor(avail)
            val w = (avail - (cols - 1) * GAP) / cols
            for (i in 0 until parent.componentCount) {
                val c = i % cols; val r = i / cols
                parent.getComponent(i).setBounds(inset.left + c * (w + GAP), inset.top + r * (TILE_HEIGHT + GAP), w, TILE_HEIGHT)
            }
        }
    }

    // Scrollable: ширина следует за окном (колонки перестраиваются), высота растёт по числу строк
    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableUnitIncrement(r: Rectangle, o: Int, d: Int) = 24
    override fun getScrollableBlockIncrement(r: Rectangle, o: Int, d: Int) = r.height - 24
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = false

    companion object {
        const val TILE_HEIGHT = 68
        const val MIN_WIDTH = 300
        const val GAP = 10
        const val PAD = 10
        const val ICON = 42

        private fun stripes(g: Graphics2D, l: Float, w: Float, y: Int, u: Float) {
            for (i in 0..2) g.fill(RoundRectangle2D.Float(l, y + 10f * u + i * 8.5f * u, w, 6.5f * u, 3f, 3f))
        }

        private fun cylinder(g: Graphics2D, l: Float, t: Float, w: Float, h: Float, u: Float) {
            val e = 7f * u
            g.draw(Ellipse2D.Float(l, t, w, e))
            g.draw(java.awt.geom.Line2D.Float(l, t + e / 2, l, t + h - e / 2))
            g.draw(java.awt.geom.Line2D.Float(l + w, t + e / 2, l + w, t + h - e / 2))
            g.draw(java.awt.geom.Arc2D.Float(l, t + h - e, w, e, 180f, 180f, java.awt.geom.Arc2D.OPEN))
            g.draw(java.awt.geom.Arc2D.Float(l, t + 8f * u, w, e, 180f, 180f, java.awt.geom.Arc2D.OPEN))
        }

        /** Белый кружок с цветной цифрой в правом нижнем углу значка. */
        private fun badge(g: Graphics2D, text: String, x: Int, y: Int, s: Int, accent: Color) {
            val d = s * 0.42f
            val oldStroke = g.stroke; val oldFont = g.font
            g.font = oldFont.deriveFont(Font.BOLD, d * 0.66f)
            val fm = g.fontMetrics
            // из одного знака кружок, из нескольких вытянутая «таблетка»
            val w = maxOf(d, fm.stringWidth(text) + d * 0.5f)
            val bx = x + s - w + d * 0.25f; val by = y + s - d * 0.75f
            val shape = RoundRectangle2D.Float(bx, by, w, d, d, d)
            g.color = Color.WHITE
            g.fill(shape)
            g.color = accent
            g.stroke = BasicStroke(1.6f)
            g.draw(shape)
            g.drawString(text, bx + (w - fm.stringWidth(text)) / 2f, by + (d + fm.ascent - fm.descent) / 2f)
            g.stroke = oldStroke; g.font = oldFont
        }

        /** Белый рисунок на цветном значке: [x], [y] левый верхний угол квадрата со стороной [s]. */
        internal fun glyph(g: Graphics2D, kind: TileGlyph, x: Int, y: Int, s: Int, mark: String? = null) {
            g.color = Color.WHITE
            val u = s / 42f
            g.stroke = BasicStroke(2.2f * u, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            fun f(v: Float) = v * u
            when (kind) {
                TileGlyph.SERVER -> stripes(g, x + f(9f), f(24f), y, u)
                TileGlyph.SERVER_PROXY -> {
                    // сервер за прокси: узел-посредник и линия к стойке
                    stripes(g, x + f(21f), f(17f), y, u)
                    g.draw(Ellipse2D.Float(x + f(4f), y + f(17f), f(8f), f(8f)))
                    g.draw(java.awt.geom.Line2D.Float(x + f(12f), y + f(21f), x + f(21f), y + f(21f)))
                }
                TileGlyph.SERVER_JUMP -> {
                    // сервер, до которого идут через другой сервер: стрелки перед стойкой
                    stripes(g, x + f(21f), f(17f), y, u)
                    for (dx in listOf(5f, 11f)) {
                        g.draw(java.awt.geom.Line2D.Float(x + f(dx), y + f(15f), x + f(dx + 5f), y + f(21f)))
                        g.draw(java.awt.geom.Line2D.Float(x + f(dx), y + f(27f), x + f(dx + 5f), y + f(21f)))
                    }
                }
                TileGlyph.DATABASE -> cylinder(g, x + f(11f), y + f(9f), f(20f), f(24f), u)
                TileGlyph.DATABASE_LOCAL -> {
                    // база на этом компьютере: цилиндр на подставке
                    cylinder(g, x + f(11f), y + f(6f), f(20f), f(21f), u)
                    g.fill(RoundRectangle2D.Float(x + f(8f), y + f(31f), f(26f), f(4f), 3f, 3f))
                }
                TileGlyph.DATABASE_TUNNEL -> {
                    // через туннель: две стрелки перед цилиндром
                    cylinder(g, x + f(21f), y + f(9f), f(17f), f(24f), u)
                    for (dx in listOf(5f, 11f)) {
                        g.draw(java.awt.geom.Line2D.Float(x + f(dx), y + f(15f), x + f(dx + 5f), y + f(21f)))
                        g.draw(java.awt.geom.Line2D.Float(x + f(dx), y + f(27f), x + f(dx + 5f), y + f(21f)))
                    }
                }
                TileGlyph.DATABASE_PROXY -> {
                    // через прокси: узел-посредник и линия к цилиндру
                    cylinder(g, x + f(21f), y + f(9f), f(17f), f(24f), u)
                    g.draw(Ellipse2D.Float(x + f(4f), y + f(17f), f(8f), f(8f)))
                    g.draw(java.awt.geom.Line2D.Float(x + f(12f), y + f(21f), x + f(21f), y + f(21f)))
                }
                TileGlyph.KEY -> {
                    val cx = x + f(15f); val cy = y + f(21f)
                    g.draw(Ellipse2D.Float(cx - f(6f), cy - f(6f), f(12f), f(12f)))
                    g.draw(java.awt.geom.Line2D.Float(cx + f(6f), cy, x + f(33f), cy))
                    g.draw(java.awt.geom.Line2D.Float(x + f(27f), cy, x + f(27f), cy + f(5f)))
                    g.draw(java.awt.geom.Line2D.Float(x + f(32f), cy, x + f(32f), cy + f(4f)))
                }
                TileGlyph.KEY_PASSWORD -> {
                    // пароль: замок
                    g.draw(java.awt.geom.RoundRectangle2D.Float(x + f(11f), y + f(20f), f(20f), f(14f), f(3f), f(3f)))
                    g.draw(java.awt.geom.Arc2D.Float(x + f(14f), y + f(8f), f(14f), f(24f), 0f, 180f, java.awt.geom.Arc2D.OPEN))
                    g.fill(Ellipse2D.Float(x + f(19f), y + f(25f), f(4f), f(4f)))
                }
                TileGlyph.KEY_AGENT -> {
                    // агент ключей: силуэт «от чьего имени»
                    g.draw(Ellipse2D.Float(x + f(15.5f), y + f(9f), f(11f), f(11f)))
                    g.draw(java.awt.geom.Arc2D.Float(x + f(9f), y + f(25f), f(24f), f(24f), 0f, 180f, java.awt.geom.Arc2D.OPEN))
                }
                TileGlyph.SHIELD -> {
                    // щит с галочкой: известные (доверенные) хосты
                    val path = java.awt.geom.Path2D.Float()
                    path.moveTo(x + f(21f), y + f(8f)); path.lineTo(x + f(32f), y + f(12f)); path.lineTo(x + f(32f), y + f(21f))
                    path.curveTo(x + f(32f), y + f(28f), x + f(26f), y + f(32f), x + f(21f), y + f(35f))
                    path.curveTo(x + f(16f), y + f(32f), x + f(10f), y + f(28f), x + f(10f), y + f(21f))
                    path.lineTo(x + f(10f), y + f(12f)); path.closePath()
                    g.draw(path)
                    g.draw(java.awt.geom.Line2D.Float(x + f(15.5f), y + f(21f), x + f(19.5f), y + f(25f)))
                    g.draw(java.awt.geom.Line2D.Float(x + f(19.5f), y + f(25f), x + f(27f), y + f(16f)))
                }
                TileGlyph.PROXY_HTTP -> {
                    // веб-прокси: глобус
                    val cx = x + f(21f); val cy = y + f(21f); val r = f(12f)
                    g.draw(Ellipse2D.Float(cx - r, cy - r, 2 * r, 2 * r))
                    g.draw(Ellipse2D.Float(cx - f(5f), cy - r, f(10f), 2 * r))
                    g.draw(java.awt.geom.Line2D.Float(cx - r, cy, cx + r, cy))
                    g.draw(java.awt.geom.Line2D.Float(cx - f(10f), cy - f(6f), cx + f(10f), cy - f(6f)))
                    g.draw(java.awt.geom.Line2D.Float(cx - f(10f), cy + f(6f), cx + f(10f), cy + f(6f)))
                }
                TileGlyph.PROXY_SOCKS -> {
                    // SOCKS: узел-посредник, через который расходятся соединения
                    val cx = x + f(21f); val cy = y + f(21f)
                    val ends = listOf(10f to 10f, 32f to 10f, 21f to 34f)
                    for ((ex, ey) in ends) {
                        g.draw(java.awt.geom.Line2D.Float(cx, cy, x + f(ex), y + f(ey)))
                        g.fill(Ellipse2D.Float(x + f(ex) - f(3.2f), y + f(ey) - f(3.2f), f(6.4f), f(6.4f)))
                    }
                    g.fill(Ellipse2D.Float(cx - f(5f), cy - f(5f), f(10f), f(10f)))
                }
                TileGlyph.TUNNEL, TileGlyph.TUNNEL_OFF -> {
                    // две стрелки туда и обратно; у закрытого туннеля они пунктиром. С подписью типа стрелки раздвинуты к краям
                    val solid = BasicStroke(2.2f * u, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                    val line = if (kind == TileGlyph.TUNNEL_OFF) BasicStroke(2.2f * u, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 10f, floatArrayOf(3f * u, 3.5f * u), 0f) else solid
                    val l = x + f(9f); val r = x + f(33f)
                    val top = y + f(if (mark == null) 15f else 10f)
                    val bottom = y + f(if (mark == null) 27f else 32f)
                    val head = f(if (mark == null) 5f else 4f)
                    g.stroke = line
                    g.draw(java.awt.geom.Line2D.Float(l, top, r, top))
                    g.draw(java.awt.geom.Line2D.Float(l, bottom, r, bottom))
                    g.stroke = solid
                    g.draw(java.awt.geom.Line2D.Float(r - head, top - head, r, top))
                    g.draw(java.awt.geom.Line2D.Float(r - head, top + head, r, top))
                    g.draw(java.awt.geom.Line2D.Float(l + head, bottom - head, l, bottom))
                    g.draw(java.awt.geom.Line2D.Float(l + head, bottom + head, l, bottom))
                    if (mark != null) {
                        val oldFont = g.font
                        g.font = oldFont.deriveFont(Font.BOLD, f(11f))
                        val width = g.fontMetrics.stringWidth(mark)
                        g.drawString(mark, x + (s - width) / 2f, y + f(25f))
                        g.font = oldFont
                    }
                }
            }
        }
    }
}

/** Значок со значком плитки (цветной скруглённый квадрат с белым рисунком) нужного размера: для пунктов меню и списков. */
class TileIcon(private val kind: TileGlyph, private val accent: Color, private val size: Int = 24) : javax.swing.Icon {
    override fun getIconWidth() = size
    override fun getIconHeight() = size
    override fun paintIcon(c: Component?, g0: Graphics, x: Int, y: Int) {
        val g = g0.create() as Graphics2D
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.color = accent
        g.fill(RoundRectangle2D.Float(x.toFloat(), y.toFloat(), size.toFloat(), size.toFloat(), size * 0.28f, size * 0.28f))
        TileGrid.glyph(g, kind, x, y, size)
        g.dispose()
    }
}
