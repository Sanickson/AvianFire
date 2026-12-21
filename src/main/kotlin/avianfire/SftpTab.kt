package avianfire

import org.apache.sshd.sftp.client.SftpClient
import java.awt.BorderLayout
import java.awt.Color
import java.awt.datatransfer.StringSelection
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.concurrent.Executors
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

/** Элемент удалённого дерева: файл или папка сервера (для открытия в редакторе). */
class RemoteItem(val path: String, val name: String, val dir: Boolean, val size: Long = 0, val link: Boolean = false) {
    override fun toString() = name

    companion object {
        fun join(parent: String, name: String) = if (parent.endsWith("/")) parent + name else "$parent/$name"
        fun parentOf(path: String): String = path.trimEnd('/').substringBeforeLast('/', "").ifEmpty { "/" }
    }
}

/** Строка списка файлов панели: файл или папка (`..` это переход наверх). */
class FsEntry(val name: String, val path: String, val dir: Boolean, val size: Long, val modified: Long, val up: Boolean = false)

/** Файловая система одной панели: свой компьютер или сервер по SFTP. Методы блокирующие, вызываются не из потока интерфейса. */
interface FsSource {
    fun home(): String
    /** Приводит путь к каноническому виде и проверяет, что это папка (иначе исключение с понятным текстом). */
    fun folder(path: String): String
    fun list(path: String): List<FsEntry>
    fun parent(path: String): String
    fun join(dir: String, name: String): String
    fun mkdir(path: String)
    fun createFile(path: String)
    fun rename(from: String, to: String)
    fun delete(e: FsEntry)
}

class LocalFs : FsSource {
    override fun home() = System.getProperty("user.home")
    override fun folder(path: String): String {
        val f = File(path).canonicalFile
        if (!f.isDirectory) throw java.io.IOException(t("sftp.notFolder", path))
        return f.path
    }
    override fun list(path: String): List<FsEntry> =
        (File(path).listFiles() ?: throw java.io.IOException(t("sftp.noAccess", path))).map { FsEntry(it.name, it.path, it.isDirectory, it.length(), it.lastModified()) }
    override fun parent(path: String): String = File(path).parent ?: path
    override fun join(dir: String, name: String): String = File(dir, name).path
    override fun mkdir(path: String) { if (!File(path).mkdirs()) throw java.io.IOException(path) }
    override fun createFile(path: String) { if (!File(path).createNewFile()) throw java.io.IOException(path) }
    override fun rename(from: String, to: String) { if (!File(from).renameTo(File(to))) throw java.io.IOException(to) }
    override fun delete(e: FsEntry) { if (!File(e.path).deleteRecursively()) throw java.io.IOException(e.path) }
}

class RemoteFs(private val connection: () -> SshConnection) : FsSource {
    private val sftp: SftpClient get() = connection().files()
    override fun home(): String = sftp.canonicalPath(".")
    override fun folder(path: String): String {
        val p = sftp.canonicalPath(path)
        if (!sftp.stat(p).isDirectory) throw java.io.IOException(t("sftp.notFolder", p))
        return p
    }
    override fun list(path: String): List<FsEntry> {
        val c = sftp
        return c.readDir(path).filter { it.filename != "." && it.filename != ".." }.map { e ->
            val full = join(path, e.filename)
            var dir = e.attributes.isDirectory
            if (e.attributes.isSymbolicLink) dir = runCatching { c.stat(full).isDirectory }.getOrDefault(false)
            FsEntry(e.filename, full, dir, e.attributes.size, e.attributes.modifyTime?.toMillis() ?: 0L)
        }
    }
    override fun parent(path: String) = RemoteItem.parentOf(path)
    override fun join(dir: String, name: String) = RemoteItem.join(dir, name)
    override fun mkdir(path: String) = sftp.mkdir(path)
    override fun createFile(path: String) = sftp.write(path).use { }
    override fun rename(from: String, to: String) = sftp.rename(from, to)
    override fun delete(e: FsEntry) {
        val c = sftp
        fun remove(path: String, dir: Boolean) {
            if (dir) {
                c.readDir(path).filter { it.filename != "." && it.filename != ".." }.forEach { x -> remove(RemoteItem.join(path, x.filename), x.attributes.isDirectory && !x.attributes.isSymbolicLink) }
                c.rmdir(path)
            } else c.remove(path)
        }
        remove(e.path, e.dir)
    }
}

/** Перетаскиваемые между панелями записи: панель-источник и выбранные строки (только внутри приложения). */
class PaneDrag(val pane: FilePane, val entries: List<FsEntry>) : java.awt.datatransfer.Transferable {
    override fun getTransferDataFlavors() = arrayOf(flavor)
    override fun isDataFlavorSupported(f: java.awt.datatransfer.DataFlavor) = f == flavor
    override fun getTransferData(f: java.awt.datatransfer.DataFlavor): Any = if (f == flavor) this else throw java.awt.datatransfer.UnsupportedFlavorException(f)
    companion object { val flavor = java.awt.datatransfer.DataFlavor(PaneDrag::class.java, "avianfire/pane-entries") }
}

/**
 * Одна панель двухпанельного менеджера файлов (как в Termius): путь и кнопки сверху, таблица «Имя, Размер, Изменён», двойной щелчок по
 * папке входит в неё. Чтение и действия идут в отдельном потоке; ошибки строкой под таблицей. [openFile] вызывается для файла
 * (у удалённой панели это открытие в редакторе), [transfer] кнопкой и пунктом меню передаёт выбранное в другую панель.
 */
class FilePane(
    private val title: String,
    private val source: FsSource,
    private val transferLabel: String,
    /** Значок панели вместо подписи: «server» или «computer»; при наведении он сменяется значком «обновить». */
    private val iconName: String,
    private val openFile: ((FsEntry) -> Unit)?,
    internal val transfer: (List<FsEntry>) -> Unit,
    /** Показывать ли скрытые файлы в начале и что делать при переключении (запомнить в настройках). */
    initialHidden: Boolean = true,
    private val hiddenChanged: (Boolean) -> Unit = {},
    /** Сохранённая рабочая папка для первого показа (`null`: домашняя) и что делать при смене папки. */
    private val savedDir: () -> String? = { null },
    private val dirChanged: (String) -> Unit = {},
) : JPanel(BorderLayout()) {
    private class Model : AbstractTableModel() {
        var rows: List<FsEntry> = emptyList()
        private val names = listOf(t("sftp.col.name"), t("sftp.col.size"), t("sftp.col.modified"))
        override fun getRowCount() = rows.size
        override fun getColumnCount() = 3
        override fun getColumnName(c: Int) = names[c]
        override fun getValueAt(r: Int, c: Int): Any = rows[r].let { e ->
            when (c) {
                0 -> e
                1 -> if (e.dir) "" else size(e.size)
                else -> if (e.up || e.modified == 0L) "" else SimpleDateFormat("yyyy-MM-dd HH:mm").format(Date(e.modified))
            }
        }
        private fun size(n: Long): String = when {
            n < 1024 -> "$n Б"
            n < 1024 * 1024 -> "%.1f КБ".format(n / 1024.0)
            n < 1024L * 1024 * 1024 -> "%.1f МБ".format(n / 1048576.0)
            else -> "%.2f ГБ".format(n / 1073741824.0)
        }
    }

    private val model = Model()
    private val table = JTable(model).apply {
        setShowGrid(false)
        intercellSpacing = java.awt.Dimension(0, 0)
        rowHeight = 24
        fillsViewportHeight = true
        autoCreateRowSorter = false
        tableHeader.reorderingAllowed = false
        columnModel.getColumn(0).preferredWidth = 260
        columnModel.getColumn(1).preferredWidth = 80
        columnModel.getColumn(2).preferredWidth = 130
        columnModel.getColumn(0).cellRenderer = object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(t: JTable, v: Any?, sel: Boolean, foc: Boolean, r: Int, c: Int): java.awt.Component {
                val e = v as FsEntry
                super.getTableCellRendererComponent(t, highlight(e.name, sel), sel, false, r, c)
                // значки приложения (жёлтая папка, документ): стандартные серые контуры темы бледные
                icon = if (e.dir) Icons.folder(false) else Icons.action("script")
                iconTextGap = 6
                if (!sel) background = rowColor(r, t)
                return this
            }
        }
        // полосы через строку, как в остальных таблицах приложения
        val plain = object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(t: JTable, v: Any?, sel: Boolean, foc: Boolean, r: Int, c: Int): java.awt.Component {
                super.getTableCellRendererComponent(t, v, sel, false, r, c)
                horizontalAlignment = if (c == 1) SwingConstants.RIGHT else SwingConstants.LEFT
                if (!sel) background = rowColor(r, t)
                return this
            }
        }
        columnModel.getColumn(1).cellRenderer = plain
        columnModel.getColumn(2).cellRenderer = plain
    }
    private val pathField = JTextField()
    private companion object { const val GAP = 3 }
    private val pathBar = PathBar(source, pathField) { go(it) }
    /** Переключатель фильтра: нажат, пока поле фильтра открыто; повторное нажатие скрывает поле и снимает фильтр. */
    private val filterToggle = JButton(Icons.large("search")).apply {
        putClientProperty("JButton.buttonType", "toolBarButton"); isFocusable = false
        toolTipText = t("sftp.filter")
        addActionListener { toggleFilter(!filterField.isVisible) }
    }
    private val filterField = JTextField().apply {
        isVisible = false
        columns = 14
        putClientProperty("JTextField.placeholderText", t("sftp.filter.placeholder"))
    }
    private val status = JLabel(" ").apply { foreground = Color(0x8C1D18); border = BorderFactory.createEmptyBorder(2, 6, 2, 6); isVisible = false }
    private var sortColumn = 0
    private var ascending = true
    private var showHidden = initialHidden
    private var hoverRow = -1

    /** Цвет невыбранной строки: полосы через строку, строка под мышью подсвечена слабее выбранной. */
    private fun rowColor(row: Int, t: JTable): Color = when {
        row == hoverRow -> Color(0xD2E2F7)
        row % 2 == 1 -> Color(0xF4F7FB)
        else -> t.background
    }
    private var loaded: List<FsEntry> = emptyList()

    /** Файлы из окна системы, брошенные на панель (задаёт владелец; `null`: панель их не принимает). */
    var externalFiles: ((List<File>) -> Unit)? = null
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "files-$title").apply { isDaemon = true } }
    @Volatile private var disposed = false

    /** Чтение папок идёт в отдельных потоках: зависшее чтение не задерживает следующую загрузку. */
    private val navIo = Executors.newCachedThreadPool { r -> Thread(r, "files-nav-$title").apply { isDaemon = true } }
    /** Номер последней загрузки: результат устаревшей (отменённой или вытесненной новой) отбрасывается. */
    private val navGen = java.util.concurrent.atomic.AtomicInteger()
    /** Идёт чтение папки: список не реагирует на действия, пока оно не кончилось или не отменено. */
    @Volatile private var loading = false

    /** Накладка поверх списка на время чтения папки: затеняет и блокирует список, показывает ход и кнопку «Отмена». */
    private val overlay = object : JPanel(java.awt.GridBagLayout()) {
        init { isOpaque = false; isVisible = false }
        override fun paintComponent(g: java.awt.Graphics) {
            g.color = Color(70, 80, 100, 70); g.fillRect(0, 0, width, height)
        }
    }.apply {
        val cancel = JButton(t("sftp.loading.cancel")).apply { isFocusable = true; addActionListener { cancelLoad() } }
        add(JPanel().apply {
            isOpaque = false
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
            val bar = javax.swing.JProgressBar().apply { isIndeterminate = true; preferredSize = java.awt.Dimension(180, 6); maximumSize = preferredSize; alignmentX = 0.5f }
            val label = JLabel(t("sftp.loading")).apply { alignmentX = 0.5f; border = BorderFactory.createEmptyBorder(8, 0, 8, 0) }
            cancel.alignmentX = 0.5f
            add(bar); add(label); add(cancel)
        })
        val swallow = object : MouseAdapter() {}
        addMouseListener(swallow); addMouseMotionListener(swallow); addMouseWheelListener(swallow)
        registerKeyboardAction({ cancelLoad() }, javax.swing.KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), JComponent.WHEN_IN_FOCUSED_WINDOW)
        putClientProperty("cancel", cancel)
    }
    private val overlayTimer = javax.swing.Timer(150) {
        if (loading) { overlay.isVisible = true; (overlay.getClientProperty("cancel") as? JButton)?.requestFocusInWindow() }
    }.apply { isRepeats = false }

    private fun beginLoad(): Int {
        val gen = navGen.incrementAndGet()
        loading = true
        overlayTimer.restart()
        return gen
    }

    private fun endLoad() {
        loading = false
        overlayTimer.stop()
        if (overlay.isVisible) { overlay.isVisible = false; table.requestFocusInWindow() }
    }

    /** Отмена чтения: результат отбрасывается, остаётся прежняя папка. */
    private fun cancelLoad() { navGen.incrementAndGet(); endLoad(); pathBar.setPath(cwd) }

    private class Loaded(val dir: String, val entries: List<FsEntry>)

    /** Читает папку в отдельном потоке и показывает её, если за это время не началась другая загрузка. */
    private fun load(work: () -> Loaded) {
        val gen = beginLoad()
        navIo.execute {
            try {
                val r = work()
                swing { if (gen == navGen.get()) { endLoad(); apply(r) } }
            } catch (e: Throwable) {
                if (!disposed) swing { if (gen == navGen.get()) { endLoad(); pathBar.setPath(cwd); fail(e) } }
            }
        }
    }

    private fun apply(r: Loaded) {
        if (r.dir != cwd) { filterField.text = "" }
        cwd = r.dir
        pathBar.setPath(r.dir)
        dirChanged(r.dir)
        loaded = r.entries
        render()
        setStatus(null)
    }

    private var pending = 0

    /** Курсор «занят» на время остальных действий (создание, удаление, переименование). */
    private fun busy(delta: Int) {
        pending = (pending + delta).coerceAtLeast(0)
        table.cursor = if (pending > 0) java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.WAIT_CURSOR) else java.awt.Cursor.getDefaultCursor()
    }

    var cwd: String = ""
        private set

    init {
        // зазоры задаются без промежутка раскладки: у кнопок есть свой внутренний отступ (3 px), столько же между полями
        val head = JPanel(BorderLayout(0, 0)).apply {
            // сверху отступа нет: под полосой вкладок уже есть зазор 4 px, иначе сверху вдвое больше, чем снизу; по бокам тоже нет: у кнопок свой внутренний отступ, значок и крестик сами не прилипают к краю
            border = BorderFactory.createEmptyBorder(0, 0, 4, 0)
            // значок панели; под мышью он превращается в «обновить» и по щелчку обновляет папку
            add(JButton(Icons.large(iconName)).apply {
                putClientProperty("JButton.buttonType", "toolBarButton"); isFocusable = false
                toolTipText = title + " — " + t("sftp.refresh")
                addMouseListener(object : MouseAdapter() {
                    override fun mouseEntered(e: MouseEvent) { icon = Icons.large("refresh") }
                    override fun mouseExited(e: MouseEvent) { icon = Icons.large(iconName) }
                })
                addActionListener { reload() }
            }, BorderLayout.WEST)
            add(pathBar, BorderLayout.CENTER)
            // поле фильтра раскрывается в этой же строке слева от лупы: отдельной строки нет, список не сдвигается
            // GridBag: поле растягивается на всю высоту строки, как поле пути
            add(JPanel(java.awt.GridBagLayout()).apply {
                isOpaque = false
                add(filterField, java.awt.GridBagConstraints().apply { gridx = 0; fill = java.awt.GridBagConstraints.BOTH; weighty = 1.0; insets = java.awt.Insets(0, GAP, 0, 0) })
                add(filterToggle, java.awt.GridBagConstraints().apply { gridx = 1; fill = java.awt.GridBagConstraints.VERTICAL })
            }, BorderLayout.EAST)
        }
        add(head, BorderLayout.NORTH)
        // накладка чтения это стеклянный слой над всей областью списка: затеняет и заголовок со строкой «..», и сами строки
        val listArea = JScrollPane(table).apply {
            border = BorderFactory.createMatteBorder(1, 0, 0, 0, Color(0xE1E3E7))
        }
        add(javax.swing.JLayer(listArea).apply { glassPane = overlay }, BorderLayout.CENTER)
        add(status, BorderLayout.SOUTH)

        filterField.document.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent) = render()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent) = render()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent) = render()
        })
        filterField.registerKeyboardAction({ toggleFilter(false) }, javax.swing.KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), JComponent.WHEN_FOCUSED)
        // подсветка строки под мышью (слабее, чем выбранная)
        fun hover(row: Int) { if (row != hoverRow) { hoverRow = row; table.repaint() } }
        table.addMouseMotionListener(object : java.awt.event.MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) = hover(table.rowAtPoint(e.point))
            override fun mouseDragged(e: MouseEvent) = hover(-1)
        })
        table.addMouseListener(object : MouseAdapter() { override fun mouseExited(e: MouseEvent) = hover(-1) })
        // сортировка щелчком по заголовку: папки всегда сверху, повторный щелчок меняет направление
        table.tableHeader.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val col = table.columnAtPoint(e.point).takeIf { it >= 0 } ?: return
                if (col == sortColumn) ascending = !ascending else { sortColumn = col; ascending = true }
                render()
            }
        })
        updateHeaders()
        // перетаскивание в другую панель (передача) и приём файлов из окна системы
        table.dragEnabled = true
        table.dropMode = javax.swing.DropMode.ON
        table.transferHandler = object : javax.swing.TransferHandler() {
            override fun getSourceActions(c: javax.swing.JComponent) = COPY
            override fun createTransferable(c: javax.swing.JComponent): java.awt.datatransfer.Transferable? =
                selected().takeIf { it.isNotEmpty() }?.let { items -> setDragImage(dragImage(items)); dragImageOffset = java.awt.Point(12, 12); PaneDrag(this@FilePane, items) }
            override fun canImport(s: TransferSupport): Boolean {
                if (s.isDataFlavorSupported(PaneDrag.flavor)) return (s.transferable.getTransferData(PaneDrag.flavor) as PaneDrag).pane !== this@FilePane
                return externalFiles != null && s.isDataFlavorSupported(java.awt.datatransfer.DataFlavor.javaFileListFlavor)
            }
            override fun importData(s: TransferSupport): Boolean {
                if (!canImport(s)) return false
                if (s.isDataFlavorSupported(PaneDrag.flavor)) {
                    val d = s.transferable.getTransferData(PaneDrag.flavor) as PaneDrag
                    d.pane.transfer(d.entries)
                } else {
                    @Suppress("UNCHECKED_CAST")
                    externalFiles?.invoke(s.transferable.getTransferData(java.awt.datatransfer.DataFlavor.javaFileListFlavor) as List<File>)
                }
                return true
            }
        }
        table.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = popup(e)
            override fun mouseReleased(e: MouseEvent) = popup(e)
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && SwingUtilities.isLeftMouseButton(e)) table.rowAtPoint(e.point).takeIf { it >= 0 }?.let { activate(model.rows[it]) }
            }
            private fun popup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val row = table.rowAtPoint(e.point)
                if (row >= 0 && !table.isRowSelected(row)) table.setRowSelectionInterval(row, row)
                menu().show(table, e.x, e.y)
            }
        })
        fun key(code: Int, mods: Int, name: String, action: () -> Unit) {
            table.inputMap.put(javax.swing.KeyStroke.getKeyStroke(code, mods), name)
            table.actionMap.put(name, object : javax.swing.AbstractAction() { override fun actionPerformed(e: java.awt.event.ActionEvent?) = action() })
        }
        // «..» не входит в selected() (её нельзя передавать и удалять), но Enter по ней должен подниматься наверх
        key(KeyEvent.VK_ENTER, 0, "fp-open") { table.selectedRows.singleOrNull()?.let { model.rows.getOrNull(it) }?.let { activate(it) } }
        key(KeyEvent.VK_BACK_SPACE, 0, "fp-up") { go(source.parent(cwd)) }
        key(KeyEvent.VK_DELETE, 0, "fp-del") { delete(selected()) }
        key(KeyEvent.VK_BACK_SPACE, java.awt.event.InputEvent.META_DOWN_MASK, "fp-del2") { delete(selected()) }
        key(KeyEvent.VK_F5, 0, "fp-transfer") { sendSelected() }
        key(KeyEvent.VK_F, java.awt.Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx, "fp-filter") { toggleFilter(true) }
    }

    /** Показывает сохранённую папку, если она ещё есть, иначе домашнюю (первое открытие). */
    fun start() = load {
        val dir = savedDir()?.takeIf { it.isNotBlank() }?.let { runCatching { source.folder(it) }.getOrNull() } ?: source.home()
        Loaded(dir, source.list(dir))
    }

    fun go(path: String) {
        if (path.isBlank()) return
        load { val target = source.folder(path); Loaded(target, source.list(target)) }
    }

    fun reload() {
        val dir = cwd
        if (dir.isEmpty()) return
        load { Loaded(dir, source.list(dir)) }
    }

    fun dispose() { disposed = true; overlayTimer.stop(); io.shutdownNow(); navIo.shutdownNow() }

    private fun selected(): List<FsEntry> = if (loading) emptyList() else table.selectedRows.toList().mapNotNull { model.rows.getOrNull(it) }.filter { !it.up }

    private fun sendSelected() { selected().takeIf { it.isNotEmpty() }?.let(transfer) }

    private fun activate(e: FsEntry) {
        if (loading) return
        when {
            e.up -> go(e.path)
            e.dir -> go(e.path)
            else -> openFile?.invoke(e)
        }
    }

    /** Имя с выделенным найденным фрагментом (оранжевым, на выбранной строке жирным); без фильтра имя как есть. */
    private fun highlight(name: String, selected: Boolean): String {
        val q = if (filterField.isVisible) filterField.text.trim() else ""
        if (q.isEmpty() || name == "..") return name
        fun esc(x: String) = x.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val sb = StringBuilder("<html>")
        var from = 0
        while (true) {
            val i = name.indexOf(q, from, ignoreCase = true)
            if (i < 0) break
            sb.append(esc(name.substring(from, i)))
            val part = esc(name.substring(i, i + q.length))
            sb.append(if (selected) "<b>$part</b>" else "<font color='#E8590C'>$part</font>")
            from = i + q.length
        }
        return sb.append(esc(name.substring(from))).append("</html>").toString()
    }

    /** Поле фильтра по имени в строке пути: [show] задаёт видимость, без него переключает. */
    private fun toggleFilter(show: Boolean = !filterField.isVisible) {
        filterField.isVisible = show
        // открытый фильтр закрывается крестиком, закрытый открывается лупой
        filterToggle.icon = Icons.large(if (show) "close" else "search")
        filterToggle.toolTipText = t(if (show) "sftp.filter.close" else "sftp.filter")
        filterField.parent?.revalidate()
        if (show) { filterField.requestFocusInWindow(); filterField.selectAll() }
        else { filterField.text = ""; table.requestFocusInWindow() }
        revalidate()
    }

    private fun comparator(): Comparator<FsEntry> {
        val key: Comparator<FsEntry> = when (sortColumn) {
            1 -> compareBy { it.size }
            2 -> compareBy { it.modified }
            else -> compareBy { it.name.lowercase() }
        }
        return compareBy<FsEntry> { !it.dir }.then(if (ascending) key else key.reversed())
    }

    /** Показывает загруженный список с текущей сортировкой и признаком скрытых файлов. */
    private fun render() {
        val dir = cwd
        val q = filterField.text.trim().lowercase()
        val list = loaded.filter { (showHidden || !it.name.startsWith(".")) && (q.isEmpty() || it.name.lowercase().contains(q)) }.sortedWith(comparator())
        model.rows = if (dir.isNotEmpty() && source.parent(dir) != dir) listOf(FsEntry("..", source.parent(dir), true, 0, 0, up = true)) + list else list
        model.fireTableDataChanged()
        updateHeaders()
    }

    private fun updateHeaders() {
        val names = listOf(t("sftp.col.name"), t("sftp.col.size"), t("sftp.col.modified"))
        for (i in 0 until 3) table.columnModel.getColumn(i).headerValue = names[i] + if (i == sortColumn) (if (ascending) " ▲" else " ▼") else ""
        table.tableHeader.repaint()
    }

    private fun setStatus(text: String?) {
        status.text = text ?: " "
        status.toolTipText = text
        status.isVisible = !text.isNullOrBlank()
        revalidate()
    }

    /** Образ перетаскиваемого: значок и имя (при нескольких строках имя первой и число остальных) на светлой плашке. */
    private fun dragImage(items: List<FsEntry>): java.awt.image.BufferedImage {
        val first = items.first()
        val text = if (items.size == 1) first.name else t("sftp.dragMany", first.name, items.size - 1)
        val label = JLabel(text, if (first.dir) Icons.folder(false) else Icons.action("script"), SwingConstants.LEFT).apply {
            isOpaque = true
            background = Color(0xE8F0FB)
            border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(Color(0x9DB8E0)), BorderFactory.createEmptyBorder(3, 8, 3, 10))
            iconTextGap = 6
            font = table.font
        }
        val size = label.preferredSize
        label.setSize(size)
        val img = java.awt.image.BufferedImage(size.width, size.height, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.composite = java.awt.AlphaComposite.SrcOver.derive(0.92f)
        label.paint(g)
        g.dispose()
        return img
    }

    // ---------- меню и действия ----------

    private fun menu(): JPopupMenu {
        val sel = selected()
        val one = sel.singleOrNull()
        return JPopupMenu().apply {
            // разделитель только между группами, в которых есть пункты (на пустом месте меню не начинается с линии)
            fun sep() { if (componentCount > 0 && getComponent(componentCount - 1) !is JPopupMenu.Separator) addSeparator() }
            if (one != null && !one.dir && openFile != null) add(Ui.item(t("sftp.open")) { openFile.invoke(one) })
            if (sel.isNotEmpty()) add(Ui.item(transferLabel) { transfer(sel) })
            sep()
            add(Ui.item(t("sftp.newFolder")) { create(folder = true) })
            add(Ui.item(t("sftp.newFile")) { create(folder = false) })
            if (one != null) add(Ui.item(t("sftp.rename")) { rename(one) })
            if (sel.isNotEmpty()) add(Ui.item(t("sftp.delete")) { delete(sel) })
            sep()
            if (sel.isNotEmpty()) add(Ui.item(t("sftp.copyPath")) { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(sel.joinToString("\n") { it.path }), null) })
            add(javax.swing.JCheckBoxMenuItem(t("settings.sftp.hidden"), showHidden).apply { addActionListener { showHidden = isSelected; render(); hiddenChanged(showHidden) } })
            add(Ui.item(t("sftp.refresh")) { reload() })
        }
    }

    private fun ask(text: String, initial: String = ""): String? =
        JOptionPane.showInputDialog(SwingUtilities.getWindowAncestor(this), text, initial)?.trim()?.takeIf { it.isNotEmpty() }

    private fun create(folder: Boolean) {
        val name = ask(t(if (folder) "sftp.newFolder.prompt" else "sftp.newFile.prompt")) ?: return
        bg { val p = source.join(cwd, name); if (folder) source.mkdir(p) else source.createFile(p); swing { reload() } }
    }

    private fun rename(e: FsEntry) {
        val name = ask(t("sftp.rename.prompt"), e.name) ?: return
        if (name == e.name) return
        bg { source.rename(e.path, source.join(source.parent(e.path), name)); swing { reload() } }
    }

    private fun delete(items: List<FsEntry>) {
        if (items.isEmpty()) return
        val what = if (items.size == 1) items[0].path else t("sftp.delete.many", items.size)
        if (JOptionPane.showConfirmDialog(SwingUtilities.getWindowAncestor(this), t("sftp.delete.confirm", what), t("sftp.delete"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
        bg { items.forEach { source.delete(it) }; swing { reload() } }
    }

    private fun bg(action: () -> Unit) {
        if (SwingUtilities.isEventDispatchThread()) busy(1) else SwingUtilities.invokeLater { busy(1) }
        io.execute {
            try { action() } catch (e: Throwable) { if (!disposed) fail(e) }
            finally { SwingUtilities.invokeLater { busy(-1) } }
        }
    }

    private fun swing(action: () -> Unit) = SwingUtilities.invokeLater { if (!disposed) action() }

    private fun fail(e: Throwable) {
        val text = e.message?.takeIf { it.isNotBlank() } ?: e.toString()
        swing { setStatus(text) }
    }

    fun showError(text: String) = swing { setStatus(text) }

    override fun requestFocusInWindow(): Boolean = table.requestFocusInWindow()
}

/**
 * Вкладка «Файлы» сервера: две панели, слева папки этого компьютера, справа сервера. Кнопки по центру и F5 передают выбранное
 * в другую панель; передачи идут очередью по одной, внизу имя файла, полоса хода и «Отменить». Файлы из окна системы можно
 * перетащить на правую панель (загрузка).
 */
class SftpTab(private val serverKey: String, private val connection: () -> SshConnection, private val openFile: (remote: Boolean, FsEntry) -> Unit) : JPanel(BorderLayout()), ServerPanel.Focusable {
    private val local = LocalFs()
    private val remote = RemoteFs(connection)
    @Volatile private var disposed = false

    /** Очередь передач: одна строка на файл или папку, докачка и вопросы о замене (см. [TransferEngine]). */
    private val engine: TransferEngine = TransferEngine(
        open = { connection().newSftp() },
        ask = ::askConflict,
        parallel = SettingsStore.current.sftp.parallel(),
        changed = { swing { queue.refresh() } },
        jobFinished = { job -> swing { if (job.direction == TransferDirection.UP) remotePane.reload() else localPane.reload() } },
    )
    private val queue: TransferPanel = TransferPanel(engine)
    /** Число одновременных передач из настроек применяется к открытой вкладке сразу. */
    private val settingsListener: () -> Unit = { engine.setParallel(SettingsStore.current.sftp.parallel()) }

    private val localPane: FilePane = FilePane(t("sftp.local"), local, t("sftp.upload"), "computer", { e -> openFile(false, e) }, { upload(it) }, SettingsStore.current.sftp.showHiddenLocal, { v -> SettingsStore.current.sftp.showHiddenLocal = v; SettingsStore.saveCurrent() },
        { SettingsStore.current.sftp.takeIf { it.remembersLocal }?.lastLocalDir },
        { d -> SettingsStore.current.sftp.let { if (it.remembersLocal && it.lastLocalDir != d) { it.lastLocalDir = d; SettingsStore.saveCurrent() } } })
    private val remotePane: FilePane = FilePane(t("sftp.remote"), remote, t("sftp.download"), "server", { e -> openFile(true, e) }, { download(it) }, SettingsStore.current.sftp.showHiddenServer, { v -> SettingsStore.current.sftp.showHiddenServer = v; SettingsStore.saveCurrent() },
        { SettingsStore.current.sftp.takeIf { it.remembersServer }?.lastServerDirs?.get(serverKey) },
        { d -> SettingsStore.current.sftp.let { if (it.remembersServer && it.lastServerDirs[serverKey] != d) { it.lastServerDirs[serverKey] = d; SettingsStore.saveCurrent() } } })

    init {
        // слева сервер, справа этот компьютер (как в Termius)
        val serverLeft = SettingsStore.current.sftp.serverLeft
        add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, if (serverLeft) remotePane else localPane, if (serverLeft) localPane else remotePane).apply { resizeWeight = 0.5; border = null }, BorderLayout.CENTER)
        add(queue, BorderLayout.SOUTH)
        // файлы из окна системы: загрузка в открытую папку сервера
        remotePane.externalFiles = { enqueueUpload(it) }
        SettingsStore.addListener(settingsListener)
    }

    fun start() { localPane.start(); remotePane.start() }

    fun reload() { remotePane.reload() }

    fun dispose() { disposed = true; SettingsStore.removeListener(settingsListener); engine.shutdown(); queue.dispose(); localPane.dispose(); remotePane.dispose() }

    override fun focusContent() { remotePane.requestFocusInWindow() }

    // ---------- передачи ----------

    private fun upload(items: List<FsEntry>) = enqueueUpload(items.map { File(it.path) })

    private fun enqueueUpload(files: List<File>) {
        engine.uploadAll(files, remotePane.cwd)
    }

    private fun download(items: List<FsEntry>) {
        engine.downloadAll(items, localPane.cwd)
    }

    /** Вопрос из потока передачи: файл уже есть или остался недокачанный `.part`. Блокирует поток передачи, пока пользователь не ответит. */
    private fun askConflict(q: ConflictQuestion): ConflictAnswer {
        var answer = ConflictAnswer(Resolution.CANCEL)
        if (disposed) return answer
        val ask = {
            val all = javax.swing.JCheckBox(t("transfer.conflict.all"))
            val partial = q.kind == ConflictKind.PARTIAL
            val text = if (partial) t("transfer.conflict.partial", q.name, TransferFormat.size(q.existingSize), TransferFormat.size(q.sourceSize))
            else t("transfer.conflict.exists", q.name, TransferFormat.size(q.existingSize), TransferFormat.size(q.sourceSize))
            val body = JPanel(BorderLayout(0, 8)).apply { add(JLabel("<html><body style='width:340px'>" + text.replace("&", "&amp;").replace("<", "&lt;") + "</body></html>"), BorderLayout.CENTER); add(all, BorderLayout.SOUTH) }
            val options = if (partial) listOf(Resolution.RESUME to t("transfer.conflict.resume"), Resolution.RESTART to t("transfer.conflict.restart"), Resolution.SKIP to t("transfer.conflict.skip"), Resolution.CANCEL to t("transfer.conflict.cancel"))
            else listOf(Resolution.REPLACE to t("transfer.conflict.replace"), Resolution.SKIP to t("transfer.conflict.skip"), Resolution.CANCEL to t("transfer.conflict.cancel"))
            val picked = JOptionPane.showOptionDialog(
                SwingUtilities.getWindowAncestor(this), body, t(if (partial) "transfer.conflict.partial.title" else "transfer.conflict.exists.title"),
                JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE, null, options.map { it.second }.toTypedArray(), options[0].second,
            )
            answer = ConflictAnswer(options.getOrNull(picked)?.first ?: Resolution.CANCEL, all.isSelected)
        }
        try { SwingUtilities.invokeAndWait(ask) } catch (e: Exception) { return ConflictAnswer(Resolution.CANCEL) }
        return answer
    }

    private fun swing(action: () -> Unit) = SwingUtilities.invokeLater { if (!disposed) action() }
}
