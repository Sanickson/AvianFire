package avianfire

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.BorderFactory
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.JScrollPane
import javax.swing.ScrollPaneConstants
import javax.swing.SwingConstants
import javax.swing.Timer

/** Размеры, время и скорость для строк очереди передач. */
object TransferFormat {
    fun size(n: Long): String = when {
        n < 1024 -> "$n Б"
        n < 1024 * 1024 -> "%.1f КБ".format(n / 1024.0)
        n < 1024L * 1024 * 1024 -> "%.1f МБ".format(n / 1048576.0)
        else -> "%.2f ГБ".format(n / 1073741824.0)
    }

    fun speed(bytesPerSecond: Double): String = size(bytesPerSecond.toLong()) + "/с"

    /** «56 с», «3 мин 10 с», «1 ч 05 мин». */
    fun duration(seconds: Long): String = when {
        seconds < 60 -> "$seconds с"
        seconds < 3600 -> "${seconds / 60} мин ${"%02d".format(seconds % 60)} с"
        else -> "${seconds / 3600} ч ${"%02d".format(seconds % 3600 / 60)} мин"
    }

    /** То же, без секунд после первых минут: оценка ≈ не обещает секундной точности. */
    fun estimate(seconds: Long): String = when {
        seconds < 60 -> "$seconds с"
        seconds < 600 -> "${seconds / 60} мин ${"%02d".format(seconds % 60)} с"
        seconds < 3600 -> "${seconds / 60} мин"
        else -> "${seconds / 3600} ч ${"%02d".format(seconds % 3600 / 60)} мин"
    }
}

/**
 * Панель очереди передач под панелями файлов: заголовок с общей сводкой и по строке на каждую передачу (файл или папка целиком):
 * направление, имя, прогресс, скорость и оценка оставшегося времени, кнопка отмены (у завершённой это «убрать строку»).
 * Пока очередь пуста, панель не видна. Строки обновляются таймером, пока что-то идёт.
 */
class TransferPanel(private val engine: TransferEngine) : JPanel(BorderLayout()) {
    private val summary = JLabel(" ").apply { font = font.deriveFont(java.awt.Font.BOLD) }
    /** Значок меню «три точки». */
    private val dots = object : javax.swing.Icon {
        override fun getIconWidth() = 16
        override fun getIconHeight() = 16
        override fun paintIcon(c: java.awt.Component, g: java.awt.Graphics, x: Int, y: Int) {
            g.color = c.foreground
            for (i in 0..2) g.fillOval(x + 6, y + 2 + i * 5, 4, 4)
        }
    }
    private val menuButton = JButton(dots).apply {
        putClientProperty("JButton.buttonType", "toolBarButton"); isFocusable = false
        toolTipText = t("transfer.menu")
        addActionListener {
            val jobs = engine.jobs
            val menu = javax.swing.JPopupMenu()
            menu.add(Ui.item(t("transfer.retryAll")) { engine.retryAll(); refresh() }.apply { isEnabled = jobs.any { it.state.retryable } })
            menu.add(Ui.item(t("transfer.cancelAll")) { engine.cancelAll(); refresh() }.apply { isEnabled = jobs.any { !it.state.finished } })
            menu.addSeparator()
            menu.add(Ui.item(t("transfer.clear")) { engine.clearFinished(); refresh() }.apply { isEnabled = jobs.any { it.state.finished } })
            menu.show(this, width - menu.preferredSize.width, height)
        }
    }
    /** Список строк: по ширине окна прокрутки (иначе строки получили бы ширину своего предпочтительного размера). */
    private class RowsBox : JPanel(), javax.swing.Scrollable {
        init { layout = BoxLayout(this, BoxLayout.Y_AXIS); isOpaque = false }
        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
        override fun getScrollableUnitIncrement(r: java.awt.Rectangle, o: Int, d: Int) = 16
        override fun getScrollableBlockIncrement(r: java.awt.Rectangle, o: Int, d: Int) = r.height
        override fun getScrollableTracksViewportWidth() = true
        override fun getScrollableTracksViewportHeight() = false
    }
    private val rowsBox = RowsBox()
    private val scroll = JScrollPane(rowsBox, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER).apply {
        border = BorderFactory.createEmptyBorder()
        viewport.isOpaque = false
        isOpaque = false
    }
    private val rows = LinkedHashMap<TransferJob, Row>()
    private val timer = Timer(250) { refresh() }

    init {
        isVisible = false
        border = BorderFactory.createMatteBorder(1, 0, 0, 0, Color(0xD0D4DA))
        val head = JPanel(BorderLayout(6, 0)).apply {
            border = BorderFactory.createEmptyBorder(4, 8, 2, 4)
            add(summary, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 2, 0)).apply { isOpaque = false; add(menuButton) }, BorderLayout.EAST)
        }
        add(head, BorderLayout.NORTH)
        add(scroll, BorderLayout.CENTER)
        timer.start()
    }

    fun dispose() { timer.stop() }

    /** Перерисовать сейчас (после изменения очереди; вызывать в потоке интерфейса). */
    fun refresh() {
        val jobs = engine.jobs
        if (jobs.isEmpty()) {
            if (rows.isNotEmpty()) { rows.clear(); rowsBox.removeAll() }
            if (isVisible) { isVisible = false; parent?.revalidate() }
            return
        }
        var structure = false
        for (j in rows.keys.toList()) if (j !in jobs) { rows.remove(j); structure = true }
        for (j in jobs) if (j !in rows) { rows[j] = Row(j); structure = true }
        if (!structure && rows.keys.toList() != jobs) {
            // порядок очереди изменился (приостановленная ушла вниз): строки переставляются в том же порядке
            val old = LinkedHashMap(rows); rows.clear(); for (j in jobs) rows[j] = old[j]!!
            structure = true
        }
        if (structure) {
            rowsBox.removeAll()
            for (j in jobs) rowsBox.add(rows[j]!!)
            rowsBox.revalidate()
        }
        for (r in rows.values) r.update()
        updateSummary(jobs)
        val height = minOf(jobs.size, MAX_ROWS) * ROW_HEIGHT
        val old = scroll.preferredSize
        scroll.preferredSize = Dimension(10, height)
        if (!isVisible) isVisible = true
        if (old.height != height || structure) { revalidate(); parent?.revalidate() }
        repaint()
    }

    private fun updateSummary(jobs: List<TransferJob>) {
        val active = jobs.filter { !it.state.finished }
        if (active.isEmpty()) {
            val failed = jobs.count { it.state == TransferState.FAILED }
            val paused = jobs.count { it.state == TransferState.PAUSED }
            val done = jobs.size - failed - paused
            summary.text = if (failed == 0 && paused == 0) t("transfer.summary.done", done)
            else t("transfer.summary.idle", listOfNotNull(
                done.takeIf { it > 0 }?.let { t("transfer.sum.done", it) },
                paused.takeIf { it > 0 }?.let { t("transfer.sum.paused", it) },
                failed.takeIf { it > 0 }?.let { t("transfer.sum.failed", it) },
            ).joinToString(", "))
            return
        }
        val known = active.all { it.totalBytes >= 0 && !(it.isDir && !it.counted) }
        val done = active.sumOf { it.doneBytes }
        val total = active.sumOf { maxOf(it.totalBytes, 0) }
        val bps = active.sumOf { it.speed.bytesPerSecond() }
        val sb = StringBuilder(t("transfer.summary.active", active.size))
        if (known && total > 0) {
            sb.append(" · ").append(TransferFormat.size(done)).append(" ").append(t("transfer.of")).append(" ").append(TransferFormat.size(total))
            if (bps >= 1) sb.append(" · ").append(TransferFormat.speed(bps)).append(" · ").append(t("transfer.left", TransferFormat.estimate(((total - done) / bps).toLong())))
        } else if (bps >= 1) sb.append(" · ").append(TransferFormat.speed(bps))
        summary.text = sb.toString()
    }

    private inner class Row(val job: TransferJob) : JPanel(BorderLayout(8, 0)) {
        private val upload = job.direction == TransferDirection.UP
        /** Статус слева; по щелчку идущая или ожидающая передача приостанавливается, приостановленная или упавшая продолжается. */
        private val status = JButton().apply {
            putClientProperty("JButton.buttonType", "toolBarButton"); isFocusable = false
            font = font.deriveFont(java.awt.Font.BOLD, font.size2D - 1f)
            horizontalAlignment = SwingConstants.LEFT
            preferredSize = Dimension(STATUS_WIDTH, 26); minimumSize = preferredSize; maximumSize = preferredSize
            addActionListener {
                val s = job.state
                when { s == TransferState.PAUSED || s == TransferState.FAILED -> engine.retry(job); !s.finished -> engine.cancel(job) }
                refresh()
            }
        }
        private val title = JLabel(job.name)
        private val detail = JLabel(" ").apply { foreground = Color.GRAY; font = font.deriveFont(font.size2D - 1f) }
        private val bar = JProgressBar(0, BAR_MAX).apply { preferredSize = Dimension(190, 10); maximumSize = Dimension(190, 10) }
        /** Отменить совсем: удаляет недокачанные файлы и убирает строку (у завершённой просто убирает строку). */
        private val button = JButton("✕").apply {
            putClientProperty("JButton.buttonType", "toolBarButton"); isFocusable = false
            addActionListener { if (job.state == TransferState.DONE || job.state == TransferState.SKIPPED) engine.remove(job) else engine.discard(job); refresh() }
        }

        init {
            isOpaque = false
            border = BorderFactory.createEmptyBorder(3, 8, 3, 4)
            preferredSize = Dimension(10, ROW_HEIGHT)
            maximumSize = Dimension(Int.MAX_VALUE, ROW_HEIGHT)
            minimumSize = Dimension(10, ROW_HEIGHT)
            add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 7)).apply { isOpaque = false; add(status) }, BorderLayout.WEST)
            add(JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                isOpaque = false
                add(javax.swing.Box.createVerticalGlue()); add(title); add(detail); add(javax.swing.Box.createVerticalGlue())
            }, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 4, 10)).apply { isOpaque = false; add(bar); add(button) }, BorderLayout.EAST)
        }

        fun update() {
            val s = job.state
            title.text = if (job.isDir && s == TransferState.RUNNING && job.current.isNotEmpty()) "${job.name}  ›  ${job.current}" else job.name
            title.toolTipText = job.sourcePath
            val text = describe()
            detail.text = text
            detail.toolTipText = text
            detail.foreground = when (s) {
                TransferState.FAILED -> Color(0xB3261E)
                TransferState.DONE -> Color(0x2E7D32)
                else -> Color.GRAY
            }
            val total = job.totalBytes
            when {
                s == TransferState.COUNTING || (s == TransferState.RUNNING && total < 0) -> bar.isIndeterminate = true
                else -> {
                    bar.isIndeterminate = false
                    bar.value = when {
                        s == TransferState.DONE -> BAR_MAX
                        total > 0 -> (job.doneBytes * BAR_MAX / total).coerceIn(0, BAR_MAX.toLong()).toInt()
                        else -> 0
                    }
                }
            }
            bar.isVisible = s != TransferState.SKIPPED
            updateStatus(s)
            button.toolTipText = t(when { s == TransferState.DONE || s == TransferState.SKIPPED -> "transfer.remove"; s.retryable -> "transfer.discard"; else -> "transfer.cancel" })
        }

        private fun updateStatus(s: TransferState) {
            val reconnecting = s == TransferState.RUNNING && job.note.isNotEmpty() && job.note != t("transfer.cancelling")
            val (key, color) = when {
                reconnecting -> "reconnect" to Color(0xCC7A00)
                s == TransferState.RUNNING -> (if (upload) "uploading" else "running") to Color(0x1565C0)
                s == TransferState.COUNTING -> "counting" to Color(0x1565C0)
                s == TransferState.QUEUED -> "queued" to Color(0x6B7280)
                s == TransferState.PAUSED -> "paused" to Color(0xCC7A00)
                s == TransferState.FAILED -> "failed" to Color(0xB3261E)
                s == TransferState.SKIPPED -> "skipped" to Color(0x6B7280)
                else -> "done" to Color(0x2E7D32)
            }
            val arrow = if (upload) "↑ " else "↓ "
            status.text = (if (s == TransferState.DONE || s == TransferState.SKIPPED) "✓ " else arrow) + t("transfer.st.$key")
            status.foreground = color
            status.isEnabled = !s.finished || s.retryable
            status.toolTipText = when {
                s == TransferState.PAUSED -> t("transfer.st.tip.resume")
                s == TransferState.FAILED -> t("transfer.st.tip.retry")
                s == TransferState.QUEUED -> t("transfer.st.tip.queued")
                !s.finished -> t("transfer.st.tip.pause")
                else -> null
            }
        }

        /** У остановленной передачи видно, сколько уже есть: «130,8 МБ из 325,5 МБ · …» (до текста ошибки: он бывает длинным). */
        private fun progressPrefix(): String =
            if (job.interrupted && job.totalBytes > 0 && job.doneBytes in 1 until job.totalBytes) TransferFormat.size(job.doneBytes) + " " + t("transfer.of") + " " + TransferFormat.size(job.totalBytes) + " · " else ""

        private fun describe(): String {
            if (job.note.isNotEmpty()) return job.note
            return when (job.state) {
                TransferState.QUEUED -> t("transfer.queued")
                TransferState.COUNTING -> t("transfer.counting", job.totalFiles)
                TransferState.RUNNING -> {
                    val parts = ArrayList<String>()
                    if (job.isDir) parts += t("transfer.fileOf", job.doneFiles + job.skippedFiles + job.failedFiles + 1, job.totalFiles)
                    parts += if (job.totalBytes > 0) TransferFormat.size(job.doneBytes) + " " + t("transfer.of") + " " + TransferFormat.size(job.totalBytes) else TransferFormat.size(job.doneBytes)
                    val bps = job.speed.bytesPerSecond()
                    if (bps >= 1) parts += TransferFormat.speed(bps)
                    job.etaSeconds()?.let { parts += t("transfer.left", TransferFormat.estimate(it)) }
                    parts.joinToString(" · ")
                }
                TransferState.DONE -> {
                    val time = TransferFormat.duration(((job.finishedAt - job.startedAt) / 1000).coerceAtLeast(0))
                    if (job.isDir) t("transfer.done.dir", job.doneFiles, TransferFormat.size(job.totalBytes), time) else t("transfer.done", TransferFormat.size(job.totalBytes), time)
                }
                TransferState.SKIPPED -> t("transfer.skipped")
                TransferState.PAUSED -> progressPrefix() + t("transfer.cancelled")
                TransferState.FAILED ->
                    progressPrefix() + (if (job.isDir && job.doneFiles > 0) t("transfer.failed.some", job.doneFiles, job.failedFiles, job.error ?: "")
                    else t("transfer.failed", job.error ?: ""))
            }
        }
    }

    private companion object {
        const val MAX_ROWS = 4
        const val ROW_HEIGHT = 40
        const val BAR_MAX = 1000
        const val STATUS_WIDTH = 150
    }
}
