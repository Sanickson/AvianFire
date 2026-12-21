package avianfire

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTextArea
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.WindowConstants

/**
 * Единый механизм фоновых запросов без участия пользователя (типы данных и т. п.): задача идёт в своём потоке на своём соединении,
 * внизу окна бежит неброский индикатор, по щелчку виден список задач, а ошибка не теряется: индикатор краснеет и открывается окно с текстом.
 * Состояние меняется и слушатели вызываются только в потоке интерфейса.
 */
object BackgroundTasks {
    enum class State { RUNNING, DONE, FAILED }

    /** Тип задачи: фильтр в окне задач; для новых видов фоновых чтений добавлять сюда и ключ `bg.kind.*` в оба файла сообщений. */
    enum class Kind(val key: String, val popupOnError: Boolean, val keep: Int) {
        /** Служебные чтения приложения (типы данных и т. п.): ошибка сразу открывает окно задач. */
        SYSTEM("system", true, 100),

        /** Чтения для автодополнения и подсказок (поля таблиц, параметры процедур): ошибка видна и в самой подсказке, окно не открывается, чтобы не отнимать фокус при наборе. */
        AUTOCOMPLETE("autocomplete", false, 500),

        /** Действия пользователя без вкладки (выгрузка метаданных, создание объекта из дерева): ход виден по индикатору, ошибку показывает само действие. */
        ACTION("action", false, 100),
    }

    class Task(val title: String, val db: String, val kind: Kind = Kind.SYSTEM) {
        val started = System.currentTimeMillis()
        var finished = 0L
        var state = State.RUNNING
        var error: String? = null

        /** Ошибка из-за обрыва связи: о нём уже говорит полоса «Связь потеряна», окно с текстом не нужно. */
        var networkLoss = false
        val millis get() = (if (state == State.RUNNING) System.currentTimeMillis() else finished) - started
    }

    /** Приложение закрывается: ошибки задач, прерванных закрытием соединений, не показываются. */
    @Volatile var shuttingDown = false


    /** Задача короче этого не крутит индикатор в футере (чтения для автодополнения идут часто и иначе значок мигал бы при наборе). */
    const val SPIN_AFTER_MS = 300
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "avianfire-background").apply { isDaemon = true } }
    private val listeners = ArrayList<(Task) -> Unit>()

    /** Недавние задачи, новые первыми. */
    val tasks = ArrayList<Task>()

    /** Ошибок, которые пользователь ещё не видел (окно задач закрывает их счёт). */
    var unseenErrors = 0
        private set

    val running get() = tasks.count { it.state == State.RUNNING }

    /** Выполняющиеся дольше [SPIN_AFTER_MS]: только их показывает индикатор. */
    val spinning get() = tasks.count { it.state == State.RUNNING && it.millis >= SPIN_AFTER_MS }

    /** Вытесняет записи типа [kind] сверх его лимита ([Kind.keep]), другие типы не трогает: самую старую успешную, затем самую старую с ошибкой; выполняющиеся остаются. */
    private fun trim(kind: Kind) {
        while (tasks.count { it.kind == kind } > kind.keep) {
            val i = tasks.indexOfLast { it.kind == kind && it.state == State.DONE }.takeIf { it >= 0 }
                ?: tasks.indexOfLast { it.kind == kind && it.state != State.RUNNING }.takeIf { it >= 0 } ?: return
            tasks.removeAt(i)
        }
    }

    private fun start(task: Task) = SwingUtilities.invokeLater { tasks.add(0, task); trim(task.kind); fire(task) }

    private fun finish(task: Task, error: Throwable?) = SwingUtilities.invokeLater {
        task.finished = System.currentTimeMillis()
        task.state = if (error == null) State.DONE else State.FAILED
        error?.let { task.error = errorMessage(it); task.networkLoss = NetworkLoss.isLoss(it); unseenErrors++ }
        fire(task)
    }

    fun listen(l: (Task) -> Unit) { listeners += l }

    fun markSeen() {
        if (unseenErrors == 0) return
        unseenErrors = 0
        tasks.firstOrNull()?.let { fire(it) }
    }

    fun clearFinished() {
        tasks.removeAll { it.state != State.RUNNING }
        unseenErrors = 0
        fire(Task("", ""))
    }

    private fun fire(task: Task) = listeners.forEach { it(task) }

    /** Запускает [work] в фоне (можно вызывать из любого потока); [onDone] вызывается в потоке интерфейса. */
    fun <T> run(title: String, db: String, work: () -> T, kind: Kind = Kind.SYSTEM, onDone: (Result<T>) -> Unit = {}) {
        val task = Task(title, db, kind)
        start(task)
        pool.execute {
            val result = runCatching(work)
            SwingUtilities.invokeLater {
                finish(task, result.exceptionOrNull())
                onDone(result)
            }
        }
    }

    /**
     * Учитывает работу, которая уже идёт в своём потоке (очередь чтения полей автодополнения и т. п.): задача появляется в списке,
     * по окончании получает состояние, ошибка пробрасывается дальше вызывающему как была.
     */
    fun <T> track(kind: Kind, title: String, db: String, work: () -> T): T {
        val task = Task(title, db, kind)
        start(task)
        try {
            return work().also { finish(task, null) }
        } catch (e: Throwable) {
            finish(task, e)
            throw e
        }
    }
}

/**
 * Неброский индикатор фоновых задач в узкой (4 px) серой полосе внизу окна: в покое ничего не рисуется, пока идут задачи, справа бежит
 * серый отрезок высотой 2 px, после ошибки остаётся приглушённо-красный прямоугольник до открытия окна задач. Щелчок открывает окно задач;
 * то же окно открывает пункт меню «Справка → Фоновые задачи» ([showWindow]).
 */
class BackgroundBar(private val owner: () -> Component?) : JComponent() {
    private var phase = 0
    private val timer = Timer(40) { phase = (phase + 2) % (TRACK + SEGMENT * 2); repaint() }
    private var window: BackgroundWindow? = null

    init {
        isOpaque = true
        preferredSize = Dimension(0, 4)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) { if (e.x >= width - HIT_WIDTH) showWindow(null) }
        })
        BackgroundTasks.listen { task ->
            update()
            if (task.state == BackgroundTasks.State.FAILED && task.kind.popupOnError && !task.networkLoss && !BackgroundTasks.shuttingDown) showWindow(task)
        }
        update()
    }

    private fun update() {
        val running = BackgroundTasks.running
        if (running > 0 && !timer.isRunning) timer.start()
        if (running == 0) timer.stop()
        toolTipText = if (running > 0) t("bg.tip", running) else null
        repaint()
    }

    fun showWindow(select: BackgroundTasks.Task?) {
        val w = window ?: BackgroundWindow(SwingUtilities.getWindowAncestor(owner() ?: this)).also { window = it }
        w.select(select)
        w.isVisible = true
        w.toFront()
    }

    override fun paintComponent(g: Graphics) {
        g.color = background
        g.fillRect(0, 0, width, height)
        val x = width - TRACK - MARGIN
        val y = (height - 2) / 2
        if (BackgroundTasks.spinning > 0) {
            g.color = Color(0x9AA0A6, false).let { Color(it.red, it.green, it.blue, 70) }
            g.fillRect(x, y, TRACK, 2)
            // отрезок въезжает справа налево и уезжает за левый край дорожки
            val from = x + TRACK - phase
            val left = from.coerceAtLeast(x)
            val right = (from + SEGMENT).coerceAtMost(x + TRACK)
            if (right > left) { g.color = Color(0x80868B); g.fillRect(left, y, right - left, 2) }
        } else if (BackgroundTasks.unseenErrors > 0) {
            g.color = Color(0xC96A6A)
            g.fillRect(x, y, TRACK, 2)
        }
    }

    private companion object {
        const val TRACK = 56
        const val SEGMENT = 18
        const val MARGIN = 24
        const val HIT_WIDTH = 120
    }
}

/** Окно со списком фоновых задач и подробностями выбранной (текст ошибки целиком). */
class BackgroundWindow(owner: java.awt.Window?) : JDialog(owner, t("bg.title")) {
    private val clock = DateTimeFormatter.ofPattern("HH:mm:ss")
    private val model = ReadOnlyModel(listOf(t("bg.col.time"), t("bg.col.db"), t("bg.col.kind"), t("bg.col.task"), t("bg.col.state"), t("bg.col.duration")))
    private val table = Ui.table(model)
    private val details = JTextArea().apply { isEditable = false; lineWrap = true; wrapStyleWord = true; font = Font(Font.MONOSPACED, Font.PLAIN, 12) }
    private var shown: List<BackgroundTasks.Task> = emptyList()

    /** Фильтры: null значит «все». По умолчанию только ошибки, окно само открывается при ошибке. */
    private val kindBox = javax.swing.JComboBox<Any>((listOf<Any>(t("bg.filter.allKinds")) + BackgroundTasks.Kind.entries).toTypedArray()).apply {
        renderer = FilterRenderer { (it as? BackgroundTasks.Kind)?.let { k -> t("bg.kind." + k.key) } }
    }
    private val stateBox = javax.swing.JComboBox<Any>((listOf<Any>(t("bg.filter.allStates")) + BackgroundTasks.State.entries).toTypedArray()).apply {
        renderer = FilterRenderer { (it as? BackgroundTasks.State)?.let { s -> t("bg.state." + s.name.lowercase()) } }
        selectedItem = BackgroundTasks.State.FAILED
    }
    private val dbBox = javax.swing.JComboBox<Any>(arrayOf<Any>(t("bg.filter.allDbs")))
    private val dbFilter get() = dbBox.selectedItem as? String
    private val kindFilter get() = kindBox.selectedItem as? BackgroundTasks.Kind
    private val stateFilter get() = stateBox.selectedItem as? BackgroundTasks.State

    private class FilterRenderer(val label: (Any?) -> String?) : javax.swing.DefaultListCellRenderer() {
        override fun getListCellRendererComponent(list: javax.swing.JList<*>?, value: Any?, index: Int, selected: Boolean, focus: Boolean): Component =
            super.getListCellRendererComponent(list, label(value) ?: value, index, selected, focus)
    }

    init {
        defaultCloseOperation = WindowConstants.HIDE_ON_CLOSE
        val split = JSplitPane(JSplitPane.VERTICAL_SPLIT, JScrollPane(table), JScrollPane(details)).apply { resizeWeight = 0.5 }
        val bar = Ui.buttons(Ui.button(t("bg.clear")) { BackgroundTasks.clearFinished() }, Ui.button(t("bg.close")) { isVisible = false })
        contentPane.layout = BorderLayout()
        val filters = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 8, 6)).apply {
            add(javax.swing.JLabel(t("bg.filter.db"))); add(dbBox)
            add(javax.swing.JLabel(t("bg.filter.kind"))); add(kindBox)
            add(javax.swing.JLabel(t("bg.filter.state"))); add(stateBox)
        }
        dbBox.addActionListener { if (!rebuildingDbs) refresh() }
        kindBox.addActionListener { refresh() }
        stateBox.addActionListener { refresh() }
        contentPane.add(filters, BorderLayout.NORTH)
        contentPane.add(split, BorderLayout.CENTER)
        contentPane.add(JPanel(BorderLayout()).apply { border = BorderFactory.createEmptyBorder(0, 0, 0, 0); add(bar, BorderLayout.EAST) }, BorderLayout.SOUTH)
        size = Dimension(760, 420)
        setLocationRelativeTo(owner)
        table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showDetails() }
        BackgroundTasks.listen { refresh() }
        // пока окно открыто, длительность выполняющихся задач обновляется
        Timer(1000) { if (isVisible && BackgroundTasks.running > 0) refresh() }.start()
        addComponentListener(object : java.awt.event.ComponentAdapter() {
            override fun componentHidden(e: java.awt.event.ComponentEvent) = BackgroundTasks.markSeen()
        })
        refresh()
    }

    fun select(task: BackgroundTasks.Task?) {
        // задача, ради которой окно открылось, не должна прятаться за фильтром
        if (task != null && !matches(task)) { dbBox.selectedIndex = 0; kindBox.selectedIndex = 0; stateBox.selectedIndex = 0 }
        refresh()
        val i = (if (task != null) shown.indexOf(task) else shown.indexOfFirst { it.state == BackgroundTasks.State.FAILED }).takeIf { it >= 0 } ?: return
        table.setRowSelectionInterval(table.convertRowIndexToView(i), table.convertRowIndexToView(i))
    }

    private fun matches(task: BackgroundTasks.Task) =
        (dbFilter == null || task.db == dbFilter) && (kindFilter == null || task.kind == kindFilter) && (stateFilter == null || task.state == stateFilter)

    private var rebuildingDbs = false

    /** Список баз в фильтре: те, что есть в задачах; выбранная остаётся выбранной, пока она в списке. */
    private fun syncDbs() {
        val dbs = BackgroundTasks.tasks.map { it.db }.filter { it.isNotEmpty() }.distinct().sorted()
        val current = dbFilter
        if ((0 until dbBox.itemCount).drop(1).map { dbBox.getItemAt(it) } == dbs) return
        rebuildingDbs = true
        try {
            dbBox.removeAllItems()
            dbBox.addItem(t("bg.filter.allDbs"))
            dbs.forEach { dbBox.addItem(it) }
            dbBox.selectedItem = current?.takeIf { it in dbs } ?: dbBox.getItemAt(0)
        } finally {
            rebuildingDbs = false
        }
    }

    private fun refresh() {
        syncDbs()
        val keep = table.selectedRow.takeIf { it >= 0 }?.let { shown.getOrNull(table.convertRowIndexToModel(it)) }
        shown = BackgroundTasks.tasks.filter(::matches)
        model.rows = shown.map {
            listOf(
                java.time.Instant.ofEpochMilli(it.started).atZone(java.time.ZoneId.systemDefault()).toLocalTime().format(clock),
                it.db, t("bg.kind." + it.kind.key), it.title,
                t("bg.state." + it.state.name.lowercase()),
                if (it.state == BackgroundTasks.State.RUNNING) (it.millis / 1000).toString() + " " + t("bg.sec") else it.millis.toString() + " " + t("bg.ms"),
            )
        }
        keep?.let { k -> shown.indexOf(k).takeIf { it >= 0 }?.let { table.setRowSelectionInterval(table.convertRowIndexToView(it), table.convertRowIndexToView(it)) } }
        showDetails()
    }

    private fun showDetails() {
        val task = table.selectedRow.takeIf { it >= 0 }?.let { shown.getOrNull(table.convertRowIndexToModel(it)) }
        details.text = when {
            task == null -> ""
            task.error != null -> task.title + "\n" + task.db + "\n\n" + task.error
            else -> task.title + "\n" + task.db
        }
        details.caretPosition = 0
    }
}
