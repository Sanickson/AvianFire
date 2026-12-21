package avianfire

import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JRadioButton
import javax.swing.JScrollPane
import javax.swing.JSpinner
import javax.swing.JTabbedPane
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.SpinnerNumberModel
import javax.swing.SwingUtilities
import javax.swing.SwingWorker
import javax.swing.Timer
import org.firebirdsql.management.FBBackupManager
import org.firebirdsql.management.FBStatisticsManager

/** Инструменты уровня базы данных, вызываются из контекстного меню базы в дереве. */
enum class DbTool(val key: String) {
    EXTRACT("tool.extract"), COMPARE("tool.compare"), STATS("tool.stats"), BACKUP("tool.backup"), RESTORE("tool.restore"),
    MONITOR("tool.monitor"), USERS("tool.users"), PLANS("tool.plans"),
}

/**
 * Инструменты, которых нет для Firebird 2.5: служебные операции идут через встроенный Jaybird 6 (протокол Firebird 3+), а пользователи
 * 2.5 хранятся в отдельной базе безопасности, которую приложение не читает.
 */
fun DbTool.unsupportedOnLegacy(): Boolean = this == DbTool.STATS || this == DbTool.BACKUP || this == DbTool.RESTORE || this == DbTool.USERS || this == DbTool.PLANS

/**
 * База на сервере Firebird 2.5? У подключённой версия известна ([connectedVersion]); у отключённой судим по драйверу в записи реестра:
 * не встроенный драйвер ставят только для старого сервера.
 */
fun isLegacyServer(entry: DbEntry, connectedVersion: FbVersion?): Boolean =
    if (connectedVersion != null) connectedVersion < FbVersion.V3_0 else entry.engine != Engines.DEFAULT_ID

class ExtractRequest(val options: ExtractOptions, val toFile: Boolean, val entry: DbEntry)

object ExtractDialog {
    fun ask(owner: Component?, initial: DbEntry?, connected: () -> Set<DbEntry>, pick: (java.awt.Window?, DbEntry?) -> DbEntry?): ExtractRequest? {
        fun box(key: String, on: Boolean = true) = JCheckBox(t(key), on)
        val roles = box("kind.roles"); val domains = box("kind.domains"); val generators = box("kind.generators")
        val generatorValues = box("extract.generatorValues", false); val exceptions = box("kind.exceptions"); val tables = box("kind.tables")
        val views = box("kind.views"); val procedures = box("kind.procedures"); val functions = box("kind.internalFunctions"); val packages = box("kind.packages")
        val constraints = box("extract.constraints"); val indices = box("kind.indexes"); val triggers = box("kind.triggers")
        val grants = box("extract.grants", false); val comments = box("extract.comments")
        val toEditor = JRadioButton(t("extract.toEditor"), true)
        val toFile = JRadioButton(t("extract.toFile"))
        ButtonGroup().apply { add(toEditor); add(toFile) }
        val panel = JPanel(java.awt.GridLayout(0, 2, 8, 2)).apply {
            listOf(roles, domains, generators, generatorValues, exceptions, tables, views, procedures, functions, packages, constraints, indices, triggers, grants, comments)
                .forEach { add(it) }
            add(toEditor); add(toFile)
        }
        val picker = DbPickerField(initial, connected, pick)
        val content = JPanel(BorderLayout(0, 8)).apply {
            add(JPanel(BorderLayout(8, 0)).apply { add(JLabel(t("service.database")), BorderLayout.WEST); add(picker, BorderLayout.CENTER) }, BorderLayout.NORTH)
            add(panel, BorderLayout.CENTER)
        }
        while (true) {
            if (!Forms.confirm(owner, t("tool.extract"), content)) return null
            if (picker.selected != null) break
            JOptionPane.showMessageDialog(owner, t("service.chooseDb"), t("tool.extract"), JOptionPane.WARNING_MESSAGE)
        }
        return ExtractRequest(
            ExtractOptions(
                roles.isSelected, domains.isSelected, generators.isSelected, generatorValues.isSelected, exceptions.isSelected, tables.isSelected,
                views.isSelected, procedures.isSelected, functions.isSelected, packages.isSelected, constraints.isSelected, indices.isSelected,
                triggers.isSelected, grants.isSelected, comments.isSelected,
            ),
            toFile.isSelected,
            picker.selected!!,
        )
    }
}

/** Поток вывода службы сервера в текстовое поле (из любого потока). */
class TextAreaStream(private val area: JTextArea, private val charset: java.nio.charset.Charset = Charsets.UTF_8) : OutputStream() {
    private val buffer = ByteArrayOutputStream()

    @Synchronized
    override fun write(b: Int) {
        buffer.write(b)
        if (b == '\n'.code) flush()
    }

    @Synchronized
    override fun flush() {
        if (buffer.size() == 0) return
        val text = buffer.toString(charset)
        buffer.reset()
        SwingUtilities.invokeLater { area.append(text); area.caretPosition = area.document.length }
    }
}

/** Окно с параметрами службы сервера (статистика, резервная копия, восстановление) и протоколом выполнения. */
class ServiceDialog(
    private val frame: JFrame, initial: DbEntry?, private val passwordOf: (DbEntry) -> String?, private val tool: DbTool,
    /** Пути всех подключённых сейчас баз: их нельзя затирать при восстановлении. */
    private val connectedPaths: () -> List<String> = { emptyList() },
    private val connected: () -> Set<DbEntry> = { emptySet() },
    /** Окно выбора базы из реестра. */
    private val pick: (java.awt.Window?, DbEntry?) -> DbEntry? = { _, _ -> null },
    /** База на сервере 2.5: служебные операции для неё недоступны. */
    private val legacy: (DbEntry) -> Boolean = { false },
) :
    JDialog(frame, t(tool.key), false) {
    private var entry: DbEntry? = initial
    private fun defaultFile(e: DbEntry?) = e?.let { it.path.substringBeforeLast('.', it.path) + "_" + java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")) + ".fbk" } ?: ""
    private val serverNote = JLabel(" ")
    private val picker = DbPickerField(initial, connected, pick) { e ->
        entry = e
        fileField.text = defaultFile(e)
        targetField.text = e?.path ?: ""
        refreshNote()
    }
    private val log = JTextArea(18, 80).apply { isEditable = false; font = Font(Font.MONOSPACED, Font.PLAIN, 12) }
    private val run = JButton(t("service.run"))
    private val form: JPanel
    private val fileField = JTextField(defaultFile(initial), 40)
    private val targetField = JTextField(initial?.path ?: "", 40)
    private val optA = JCheckBox()
    private val optB = JCheckBox()
    private val optC = JCheckBox()
    private val optD = JCheckBox()
    private val replace = JCheckBox(t("restore.replace"), false)
    private val pageSize = JComboBox(arrayOf("", "4096", "8192", "16384", "32768")).apply {
        renderer = object : javax.swing.DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: javax.swing.JList<*>?, value: Any?, index: Int, selected: Boolean, focus: Boolean): Component =
                super.getListCellRendererComponent(list, if (value == "") t("restore.pageSame") else value, index, selected, focus)
        }
    }

    init {
        val rows = ArrayList<Pair<String, javax.swing.JComponent>>()
        rows += t("service.database") to picker
        when (tool) {
            DbTool.STATS -> {
                optA.text = t("stats.headerOnly"); optB.text = t("stats.data"); optC.text = t("stats.indices"); optD.text = t("stats.system")
                optB.isSelected = true; optC.isSelected = true
                rows += "" to optA; rows += "" to optB; rows += "" to optC; rows += "" to optD
            }
            DbTool.BACKUP -> {
                optA.text = t("backup.metadataOnly"); optB.text = t("backup.noGc")
                rows += t("backup.file") to fileField; rows += "" to optA; rows += "" to optB
                rows += "" to serverNote
            }
            DbTool.RESTORE -> {
                optA.text = t("restore.noIndexes"); optB.text = t("restore.noShadow")
                rows += t("backup.file") to fileField; rows += t("restore.target") to targetField; rows += t("restore.pageSize") to pageSize
                rows += "" to replace; rows += "" to optA; rows += "" to optB
                rows += "" to serverNote
            }
            else -> {}
        }
        form = Forms.grid(*rows.toTypedArray())
        form.border = javax.swing.BorderFactory.createEmptyBorder(8, 8, 8, 8)
        run.addActionListener { execute() }
        val bottom = JPanel(FlowLayout(FlowLayout.RIGHT)).apply { add(run); add(JButton(t("action.close")).apply { addActionListener { dispose() } }) }
        contentPane.layout = BorderLayout()
        contentPane.add(form, BorderLayout.NORTH)
        contentPane.add(JScrollPane(log), BorderLayout.CENTER)
        contentPane.add(bottom, BorderLayout.SOUTH)
        size = Dimension(820, 560)
        setLocationRelativeTo(frame)
        refreshNote()
    }

    /** Пометка про путь: он указывается на сервере; у не локального сервера она предупреждает, что файл будет не на этом компьютере. */
    private fun refreshNote() {
        val e = entry
        if (e == null) { serverNote.text = " "; return }
        val local = Servers.hostOf(e).lowercase() in setOf("localhost", "127.0.0.1", "::1")
        serverNote.foreground = if (local) java.awt.Color.GRAY else java.awt.Color(0xB45F06)
        val text = if (local) t("backup.serverPath.local") else t("backup.serverPath.remote", Servers.hostOf(e))
        serverNote.text = "<html><body style='width:540px'>" + text.replace("&", "&amp;").replace("<", "&lt;") + "</body></html>"
    }

    private fun execute() {
        val entry = entry ?: return run { JOptionPane.showMessageDialog(this, t("service.chooseDb"), title, JOptionPane.WARNING_MESSAGE) }
        if (legacy(entry)) return run { JOptionPane.showMessageDialog(this, t("tool.legacy", t(tool.key)), title, JOptionPane.WARNING_MESSAGE) }
        val password = passwordOf(entry) ?: return
        // значения полей читаются здесь, в потоке интерфейса
        val backupPath = fileField.text.trim()
        val target = targetField.text.trim()
        val statsHeader = optA.isSelected; val flagA = optA.isSelected; val flagB = optB.isSelected; val flagC = optC.isSelected; val flagD = optD.isSelected
        val replaceTarget = replace.isSelected
        val pageSizeValue = (pageSize.selectedItem as? String)?.toIntOrNull()
        if (tool == DbTool.RESTORE) {
            fun norm(p: String) = p.trim().replace('\\', '/').lowercase()
            if (replaceTarget && (entry.readOnly || connectedPaths().any { norm(it) == norm(target) })) {
                JOptionPane.showMessageDialog(this, t("restore.sameDb"), t("common.error"), JOptionPane.ERROR_MESSAGE)
                return
            }
            if (replaceTarget && JOptionPane.showConfirmDialog(this, t("restore.confirmReplace", target), t("tool.restore"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
        }
        run.isEnabled = false
        log.text = ""
        val stream = TextAreaStream(log)
        object : SwingWorker<Unit, Unit>() {
            override fun doInBackground() {
                Tunnels.with(entry.profile(password)) { p ->
                when (tool) {
                    DbTool.STATS -> {
                        val m = FBStatisticsManager()
                        configure(m, p, entry, password)
                        m.logger = stream
                        if (statsHeader) {
                            m.getHeaderPage()
                        } else {
                            var options = 0
                            if (flagB) options = options or FBStatisticsManager.DATA_TABLE_STATISTICS
                            if (flagC) options = options or FBStatisticsManager.INDEX_STATISTICS
                            if (flagD) options = options or FBStatisticsManager.SYSTEM_TABLE_STATISTICS
                            m.getDatabaseStatistics(options)
                        }
                    }
                    DbTool.BACKUP -> {
                        val m = FBBackupManager()
                        configure(m, p, entry, password)
                        m.setDatabase(entry.path)
                        m.setBackupPath(backupPath)
                        m.logger = stream
                        m.setVerbose(true)
                        var options = 0
                        if (flagA) options = options or FBBackupManager.BACKUP_METADATA_ONLY
                        if (flagB) options = options or FBBackupManager.BACKUP_NO_GARBAGE_COLLECT
                        m.backupDatabase(options)
                    }
                    DbTool.RESTORE -> {
                        val m = FBBackupManager()
                        configure(m, p, entry, password)
                        m.setDatabase(target)
                        m.setBackupPath(backupPath)
                        m.logger = stream
                        m.setVerbose(true)
                        pageSizeValue?.let { m.setRestorePageSize(it) }
                        m.setRestoreReplace(replaceTarget)
                        var options = 0
                        if (flagA) options = options or FBBackupManager.RESTORE_DEACTIVATE_INDEX
                        if (flagB) options = options or FBBackupManager.RESTORE_NO_SHADOW
                        m.restoreDatabase(options)
                    }
                    else -> {}
                }
                }
                stream.flush()
            }

            override fun done() {
                run.isEnabled = true
                try {
                    get()
                    log.append("\n" + t("service.done") + "\n")
                } catch (e: Exception) {
                    log.append("\n" + t("common.error") + ": " + errorMessage(e.cause ?: e) + "\n")
                }
            }
        }.execute()
    }

    private fun configure(m: org.firebirdsql.management.FBServiceManager, p: ConnectionProfile, entry: DbEntry, password: String) {
        // адрес и пользователь из профиля: через туннель это локальный порт, вход может идти от сервера БД или связки
        m.serverName = p.host
        m.portNumber = p.port
        m.user = p.user
        m.password = password
        m.database = entry.path
    }
}

// ---------------------------------------------------------------- мониторинг

/** Возраст в секундах словами: «12 с», «3 мин 10 с», «2 ч 05 мин», «1 д 02 ч». */
fun monitorAge(seconds: Long): String = when {
    seconds < 60 -> t("monitor.age.s", seconds)
    seconds < 3600 -> t("monitor.age.m", seconds / 60, "%02d".format(seconds % 60))
    seconds < 86400 -> t("monitor.age.h", seconds / 3600, "%02d".format(seconds % 3600 / 60))
    else -> t("monitor.age.d", seconds / 86400, "%02d".format(seconds % 86400 / 3600))
}

/** Режим изоляции транзакции по `MON$ISOLATION_MODE`. */
fun monitorIsolation(code: String?): String = when (code) {
    "0" -> t("monitor.iso.0"); "1" -> t("monitor.iso.1"); "2" -> t("monitor.iso.2"); "3" -> t("monitor.iso.3"); "4" -> t("monitor.iso.4")
    else -> code.orEmpty()
}

/** Мониторинг через MON$: соединения, транзакции, запросы; завершение соединения, отмена запроса, остановка транзакции. */
class MonitorTab(host: EditorHost) : ObjectTab(host, Kind.SYSTEM_TABLES, "MON$") {
    private val attachments = ReadOnlyModel(listOf("ID", t("col.user"), t("monitor.address"), t("monitor.process"), t("col.status"), t("monitor.started"), t("monitor.role")))
    private val transactions = ReadOnlyModel(
        listOf("ID", t("monitor.attachment"), t("col.user"), t("monitor.process"), t("monitor.address"), t("col.status"), t("monitor.started"), t("monitor.age"), t("monitor.isolation"), t("monitor.readOnly"), t("monitor.activeStatements")),
        columnClasses = mapOf(10 to Int::class.javaObjectType),
    )
    private val statements = ReadOnlyModel(
        listOf("ID", t("monitor.attachment"), t("col.user"), t("monitor.process"), t("monitor.address"), t("monitor.transaction"), t("col.status"), t("monitor.started"), t("monitor.age"), "SQL"),
    )
    private val attachTable = Ui.table(attachments)
    private val transTable = Ui.table(transactions)
    private val statementTable = Ui.table(statements)
    private val timer = Timer(3000) { reload() }
    private val auto = JCheckBox(t("monitor.auto"))
    private val activeOnly = JCheckBox(t("monitor.activeOnly"), true)
    private val info = JLabel(" ")
    private var attachRaw: List<List<String?>> = emptyList()
    private var transRaw: List<List<String?>> = emptyList()
    private var ownPid: String? = null

    init {
        val tabs = JTabbedPane().apply {
            addTab(t("monitor.attachments"), JPanel(BorderLayout()).apply {
                add(Ui.buttons(Ui.button(t("monitor.kill")) { selectedAttachment()?.let { killAttachment(it) } }), BorderLayout.NORTH)
                add(JScrollPane(attachTable), BorderLayout.CENTER)
            })
            addTab(t("monitor.transactions"), JPanel(BorderLayout()).apply {
                add(Ui.buttons(Ui.button(t("monitor.killTransaction")) { killTransactionConnection() }, Ui.button(t("monitor.cancelTransaction")) { cancelTransactionStatements() }), BorderLayout.NORTH)
                add(JScrollPane(transTable), BorderLayout.CENTER)
            })
            addTab(t("monitor.statements"), JPanel(BorderLayout()).apply {
                add(Ui.buttons(Ui.button(t("monitor.cancel")) { cancelStatement() }, activeOnly), BorderLayout.NORTH)
                add(JScrollPane(statementTable), BorderLayout.CENTER)
            })
        }
        add(Ui.buttons(Ui.hotButton(t("action.refresh"), HotkeyAction.REFRESH) { reload() }, auto, info), BorderLayout.NORTH)
        add(tabs, BorderLayout.CENTER)
        attachTable.menu = { row -> listOfNotNull(if (row >= 0) Ui.item(t("monitor.kill")) { selectedAttachment()?.let { killAttachment(it) } } else null, Ui.item(t("action.refresh")) { reload() }) }
        transTable.menu = { row ->
            listOfNotNull(
                if (row >= 0) Ui.item(t("monitor.killTransaction")) { killTransactionConnection() } else null,
                if (row >= 0) Ui.item(t("monitor.cancelTransaction")) { cancelTransactionStatements() } else null,
                Ui.item(t("action.refresh")) { reload() },
            )
        }
        statementTable.menu = { row -> listOfNotNull(if (row >= 0) Ui.item(t("monitor.cancel")) { cancelStatement() } else null, Ui.item(t("action.refresh")) { reload() }) }
        auto.addActionListener { if (auto.isSelected) timer.start() else timer.stop() }
        activeOnly.addActionListener { reload() }
        reload()
    }

    override fun dispose() { timer.stop(); super.dispose() }

    /** В Firebird 2.5 у `MON$ATTACHMENTS` нет `MON$SYSTEM_FLAG`. */
    private val legacy: Boolean get() = (host.dbProvider()?.version ?: FbVersion.LATEST) < FbVersion.V3_0

    override fun reload() {
        val only = activeOnly.isSelected
        async({ _, c ->
            fun rows(sql: String, cols: Int) = c.createStatement().use { st ->
                st.executeQuery(sql).use { rs -> buildList { while (rs.next()) add((1..cols).map { i -> rs.getString(i)?.trim() }) } }
            }
            val own = rows("select mon\$remote_pid from mon\$attachments where mon\$attachment_id = current_connection", 1).firstOrNull()?.firstOrNull()
            Pair(Triple(
                rows("select mon\$attachment_id, mon\$user, mon\$remote_address, mon\$remote_process, mon\$state, mon\$timestamp, mon\$role, mon\$remote_pid, ${if (legacy) "0" else "mon\$system_flag"} from mon\$attachments order by 1", 9),
                rows(
                    "select t.mon\$transaction_id, t.mon\$attachment_id, a.mon\$user, a.mon\$remote_process, a.mon\$remote_address, t.mon\$state, t.mon\$timestamp, " +
                        "datediff(second from t.mon\$timestamp to current_timestamp), t.mon\$isolation_mode, t.mon\$read_only, " +
                        "(select count(*) from mon\$statements s where s.mon\$transaction_id = t.mon\$transaction_id and s.mon\$state = 1) " +
                        "from mon\$transactions t left join mon\$attachments a on a.mon\$attachment_id = t.mon\$attachment_id order by 1",
                    11,
                ),
                rows(
                    "select s.mon\$statement_id, s.mon\$attachment_id, a.mon\$user, a.mon\$remote_process, a.mon\$remote_address, s.mon\$transaction_id, s.mon\$state, s.mon\$timestamp, " +
                        "datediff(second from s.mon\$timestamp to current_timestamp), s.mon\$sql_text from mon\$statements s " +
                        "left join mon\$attachments a on a.mon\$attachment_id = s.mon\$attachment_id ${if (only) "where s.mon\$state = 1 " else ""}order by 1",
                    10,
                ),
            ), own)
        }) { r ->
            r.onSuccess { (triple, own) ->
                val (a, tr, st) = triple
                ownPid = own
                attachRaw = a
                attachments.rows = a.map { row -> row.take(7).mapIndexed { i, v -> if (i == 4) if (v == "1") t("monitor.active") else t("monitor.idle") else v } }
                transRaw = tr
                transactions.rows = tr.map { row ->
                    row.mapIndexed<String?, Any?> { i, v ->
                        when (i) {
                            5 -> if (v == "1") t("monitor.active") else t("monitor.idle")
                            7 -> v?.toLongOrNull()?.let { monitorAge(it) } ?: v
                            8 -> monitorIsolation(v)
                            9 -> if (v == "1") "✓" else ""
                            10 -> v?.toIntOrNull() ?: 0
                            else -> v
                        }
                    }
                }
                statements.rows = st.map { row ->
                    row.mapIndexed { i, v ->
                        when (i) {
                            6 -> if (v == "1") t("monitor.active") else t("monitor.idle")
                            // возраст это время с начала запроса: у простаивающего запроса он ничего не говорит
                            8 -> if (row[6] == "1") v?.toLongOrNull()?.let { monitorAge(it) } ?: v else ""
                            else -> v?.replace(Regex("\\s+"), " ")
                        }
                    }
                }
                info.text = t("monitor.counts", a.size, tr.size, st.size)
            }.onFailure { timer.stop(); auto.isSelected = false; showError(it) }
        }
    }

    private fun selectedAttachment(): Long? =
        Ui.selectedModelRow(attachTable).takeIf { it >= 0 }?.let { attachRaw.getOrNull(it) }?.get(0)?.toLongOrNull()

    /** Соединение с таким id принадлежит самому AvianFire или системное: его отсюда не завершают. */
    private fun isProtected(id: Long): Boolean {
        val raw = attachRaw.firstOrNull { it[0]?.toLongOrNull() == id } ?: return false
        return raw[8] == "1" || (raw[7] != null && raw[7] == ownPid)
    }

    /** Завершает соединение после подтверждения; незафиксированные изменения его транзакций откатываются. */
    private fun killAttachment(id: Long) {
        if (!checkWritable()) return
        if (isProtected(id)) {
            JOptionPane.showMessageDialog(window, t("monitor.ownAttachment"), t("monitor.kill"), JOptionPane.INFORMATION_MESSAGE)
            return
        }
        if (JOptionPane.showConfirmDialog(window, t("monitor.killConfirm", id), t("monitor.kill"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
        deleteAttachment(id)
    }

    internal fun deleteAttachment(id: Long) {
        async({ _, c -> c.prepareStatement("delete from mon\$attachments where mon\$attachment_id = ?").use { it.setLong(1, id); it.executeUpdate() } }) { r ->
            r.onSuccess { reload() }.onFailure { showError(it) }
        }
    }

    private fun selectedTransaction(): List<String?>? = Ui.selectedModelRow(transTable).takeIf { it >= 0 }?.let { transRaw.getOrNull(it) }

    /** У транзакции нельзя «откатить» её саму: Firebird этого не умеет, остаётся завершить соединение, которому она принадлежит. */
    private fun killTransactionConnection() {
        val tr = selectedTransaction() ?: return
        val id = tr[1]?.toLongOrNull() ?: return
        if (!checkWritable()) return
        if (isProtected(id)) {
            JOptionPane.showMessageDialog(window, t("monitor.ownAttachment"), t("monitor.kill"), JOptionPane.INFORMATION_MESSAGE)
            return
        }
        val who = listOfNotNull(tr[2], tr[3]).joinToString(", ")
        if (JOptionPane.showConfirmDialog(window, t("monitor.killTransactionConfirm", tr[0], id, who), t("monitor.killTransaction"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
        deleteAttachment(id)
    }

    /** Отменяет все активные запросы транзакции; сама транзакция остаётся открытой. */
    private fun cancelTransactionStatements() {
        val tr = selectedTransaction() ?: return
        val id = tr[0]?.toLongOrNull() ?: return
        if (!checkWritable()) return
        val active = tr[10]?.toIntOrNull() ?: 0
        if (active == 0) {
            JOptionPane.showMessageDialog(window, t("monitor.noActiveStatements"), t("monitor.cancelTransaction"), JOptionPane.INFORMATION_MESSAGE)
            return
        }
        if (JOptionPane.showConfirmDialog(window, t("monitor.cancelTransactionConfirm", active, id), t("monitor.cancelTransaction"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
        cancelStatementsOf(id)
    }

    internal fun cancelStatementsOf(transactionId: Long) {
        async({ _, c -> c.prepareStatement("delete from mon\$statements where mon\$transaction_id = ? and mon\$state = 1").use { it.setLong(1, transactionId); it.executeUpdate() } }) { r ->
            r.onSuccess { reload() }.onFailure { showError(it) }
        }
    }

    internal fun statementRows(): List<List<Any?>> = statements.rows

    /** Строки таблицы транзакций (для проверок). */
    internal fun transactionRows(): List<List<Any?>> = transactions.rows

    private fun cancelStatement() {
        if (!checkWritable()) return
        val row = Ui.selectedModelRow(statementTable).takeIf { it >= 0 } ?: return
        val id = statements.rows[row][0]?.toString()?.toLongOrNull() ?: return
        val who = listOfNotNull(statements.rows[row][2], statements.rows[row][3]).joinToString(", ")
        if (JOptionPane.showConfirmDialog(window, t("monitor.cancelConfirm", id, who), t("monitor.cancel"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return
        async({ _, c -> c.prepareStatement("delete from mon\$statements where mon\$statement_id = ?").use { it.setLong(1, id); it.executeUpdate() } }) { r ->
            r.onSuccess { reload() }.onFailure { showError(it) }
        }
    }
}

