package avianfire

import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Window
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.BorderFactory
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.sql.Types
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.SwingConstants
import javax.swing.table.TableCellRenderer
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.JScrollPane
import javax.swing.SwingWorker

/** Массовые действия над всеми процедурами, функциями или триггерами базы (пункты меню узла дерева). */
enum class BulkAction(val key: String, val icon: String) {
    COMMENT("bulk.comment", "comment"), UNCOMMENT("bulk.uncomment", "uncomment"), RECOMPILE("bulk.recompile", "compile"),
    DEACTIVATE("bulk.deactivate", "deactivate"), ACTIVATE("bulk.activate", "activate");

    companion object {
        val kinds = setOf(Kind.PROCEDURES, Kind.INTERNAL_FUNCTIONS, Kind.TRIGGERS)

        /** Пункты меню узла: у триггеров ещё включение и выключение. */
        fun forKind(kind: Kind): List<BulkAction> = if (kind == Kind.TRIGGERS) listOf(COMMENT, UNCOMMENT, RECOMPILE, DEACTIVATE, ACTIVATE) else listOf(COMMENT, UNCOMMENT, RECOMPILE)
    }
}

object BulkRoutines {
    /** Скрипт массового действия (кроме перекомпиляции) и число объектов, которые он затрагивает; пустой скрипт: делать нечего. */
    class Plan(val script: String, val count: Int)

    fun script(db: Db, readOnly: Boolean, kind: Kind, names: List<String>, action: BulkAction): Plan {
        return when (action) {
            BulkAction.DEACTIVATE, BulkAction.ACTIVATE -> {
                val inactive = action == BulkAction.DEACTIVATE
                // выключать надо активные, включать неактивные
                val targets = db.pooled(readOnly) { m, _ -> m.triggerStates() }.filter { (_, off) -> off != inactive }.map { it.first }
                val text = buildString { targets.forEach { append("ALTER TRIGGER ").append(Ddl.q(it)).append(if (inactive) " INACTIVE" else " ACTIVE").append(";\n") } }
                Plan(text, targets.size)
            }
            BulkAction.COMMENT, BulkAction.UNCOMMENT -> {
                var count = 0
                val text = StringBuilder()
                for (name in names) {
                    val one = db.pooled(readOnly) { m, _ ->
                        when (kind) {
                            Kind.PROCEDURES -> m.procedure(name)?.let { if (action == BulkAction.COMMENT) DisabledObjects.disableProcedure(it) else DisabledObjects.enableProcedure(it) }
                            Kind.INTERNAL_FUNCTIONS -> m.function(name)?.let { if (action == BulkAction.COMMENT) DisabledObjects.disableProcedure(it) else DisabledObjects.enableProcedure(it) }
                            Kind.TRIGGERS -> m.trigger(name)?.let { if (action == BulkAction.COMMENT) DisabledObjects.disableTrigger(it) else DisabledObjects.enableTrigger(it) }
                            else -> null
                        }
                    } ?: continue
                    count++
                    text.append(one.trimEnd()).append("\n\n")
                }
                Plan(text.toString(), count)
            }
            BulkAction.RECOMPILE -> throw IllegalArgumentException("recompile")
        }
    }
}

/** Окно «Перекомпилировать все»: каждый объект заново создаётся своим текстом (`CREATE OR ALTER`), в таблице видно, что вышло. Окно не модальное: объекты открываются двойным щелчком. */
object RecompileDialog {
    fun show(owner: Window?, entry: DbEntry, db: Db, kind: Kind, names: List<String>, open: (Kind, String) -> Unit) {
        val dialog = JDialog(owner, t("bulk.recompile.title", kind.title))
        val columns = listOf(
            GridColumn(t("bulk.col.name"), Types.VARCHAR, 0, false, "VARCHAR"),
            GridColumn(t("bulk.col.status"), Types.VARCHAR, 0, false, "VARCHAR"),
            GridColumn(t("bulk.col.comment"), Types.VARCHAR, 0, false, "VARCHAR"),
        )
        val model = GridModel(columns)
        val grid = DataGrid().apply { exportName = "recompile"; setModel(model) }
        val okText = t("bulk.status.ok")
        val failText = t("bulk.status.fail")
        val ok = Icons.action("ok")
        val fail = Icons.action("fail")
        // в ячейке «Ст» только значок; слово стоит в значении (для фильтра, группировки и выгрузки)
        val statusLabel = JLabel().apply { isOpaque = true; horizontalAlignment = SwingConstants.CENTER }
        fun decorate() {
            val cm = grid.table.columnModel
            for (i in 0 until cm.columnCount) {
                val c = cm.getColumn(i)
                if (c.modelIndex == 1) {
                    c.cellRenderer = TableCellRenderer { t, value, selected, focus, row, col ->
                        val base = t.getDefaultRenderer(Any::class.java).getTableCellRendererComponent(t, value, selected, focus, row, col) as JComponent
                        statusLabel.background = base.background
                        statusLabel.border = base.border
                        statusLabel.icon = when (value) { okText -> ok; failText -> fail; else -> null }
                        statusLabel.toolTipText = value as? String
                        statusLabel
                    }
                    c.preferredWidth = 50; c.maxWidth = 70
                }
                if (c.modelIndex == 0) c.preferredWidth = 280
                if (c.modelIndex == 2) c.preferredWidth = 640
            }
        }
        decorate()
        grid.table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2) return
                val row = grid.table.rowAtPoint(e.point).takeIf { it >= 0 }?.let { grid.dataRowAt(it) } ?: return
                (model.rows.getOrNull(row)?.get(0) as? String)?.let { open(kind, it) }
            }
        })
        val progress = JProgressBar(0, names.size).apply { isStringPainted = true; string = "0 / ${names.size}" }
        val summary = JLabel(t("bulk.hint"))
        val stop = JButton(t("bulk.stop"))
        val close = JButton(t("common.close"))
        val cancelled = AtomicBoolean(false)
        var done = 0
        var failed = 0

        val worker = object : SwingWorker<Unit, Array<Any?>>() {
            override fun doInBackground() {
                // своё соединение с автокоммитом: каждый объект фиксируется сразу, ошибка одного не отменяет остальные
                val conn = db.openConnection(TxKind.SCRIPT)
                try {
                    conn.autoCommit = true
                    for (name in names) {
                        if (cancelled.get()) break
                        val row: Array<Any?> = try {
                            val text = db.pooled(entry.readOnly) { m, _ -> ScriptObjects.fromDb(m, kind, name) }
                                ?: throw IllegalStateException(t("bulk.gone"))
                            conn.createStatement().use { it.execute(text) }
                            arrayOf(name, okText, "")
                        } catch (e: Exception) {
                            db.noteFailure(e)
                            arrayOf(name, failText, (e.message ?: e.toString()).lineSequence().filter { it.isNotBlank() }.joinToString(" "))
                        }
                        publish(row)
                    }
                } finally {
                    runCatching { conn.close() }
                }
            }

            override fun process(chunks: List<Array<Any?>>) {
                model.append(chunks)
                done += chunks.size
                failed += chunks.count { it[1] == failText }
                progress.value = done
                progress.string = "$done / ${names.size}"
                summary.text = t("bulk.summary", done - failed, failed)
            }

            override fun done() {
                stop.isEnabled = false
                close.isEnabled = true
                summary.text = (if (cancelled.get()) t("bulk.stopped") + " " else "") + t("bulk.summary", done - failed, failed)
                // сервер мог изменить зависимости: общие соединения не должны держать устаревший кэш метаданных
                runCatching { db.resetPool() }
                runCatching { get() }.onFailure { summary.text = it.cause?.message ?: it.message ?: t("common.error") }
            }
        }
        stop.addActionListener { cancelled.set(true); stop.isEnabled = false }
        close.isEnabled = false
        close.addActionListener { dialog.dispose() }
        dialog.defaultCloseOperation = JDialog.DO_NOTHING_ON_CLOSE
        dialog.addWindowListener(object : java.awt.event.WindowAdapter() {
            override fun windowClosing(e: java.awt.event.WindowEvent) { if (close.isEnabled) dialog.dispose() }
        })

        dialog.contentPane = JPanel(BorderLayout(0, 8)).apply {
            border = BorderFactory.createEmptyBorder(12, 12, 12, 12)
            add(progress, BorderLayout.NORTH)
            add(grid, BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply {
                add(summary, BorderLayout.CENTER)
                add(JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply { add(stop); add(close) }, BorderLayout.EAST)
            }, BorderLayout.SOUTH)
        }
        dialog.setSize(980, 620)
        dialog.setLocationRelativeTo(owner)
        dialog.isVisible = true
        worker.execute()
    }
}
