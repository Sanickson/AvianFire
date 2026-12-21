package avianfire

import kotlinx.serialization.Serializable
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.sql.Connection
import javax.swing.BorderFactory
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.JTextArea
import javax.swing.SpinnerNumberModel

/** Уровень изоляции транзакции (названия Firebird в скобках у `isc_tpb_*`). */
@Serializable
enum class TxIsolation { READ_COMMITTED, SNAPSHOT, TABLE_STABILITY }

/** Что делать, если нужная строка занята другой транзакцией. */
@Serializable
enum class TxWait { WAIT, TIMEOUT, NOWAIT }

/** Для какой работы открывается соединение: запросы и данные, скрипты и изменение объектов, либо без параметров (служебные чтения, статистика). */
enum class TxKind { DATA, SCRIPT, NONE }

/**
 * Параметры транзакции соединения: изоляция и ожидание блокировок. [timeoutSeconds] действует при [TxWait.TIMEOUT].
 * Умолчание класса это поведение драйвера для баз, зарегистрированных до появления настройки (ждать без ограничения); для новых баз [NEW].
 */
@Serializable
data class TxMode(
    val isolation: TxIsolation = TxIsolation.READ_COMMITTED,
    val wait: TxWait = TxWait.WAIT,
    val timeoutSeconds: Int = 30,
) {
    /** Уровень изоляции JDBC, под которым драйвер хранит параметры. */
    val jdbcIsolation: Int
        get() = when (isolation) {
            TxIsolation.READ_COMMITTED -> Connection.TRANSACTION_READ_COMMITTED
            TxIsolation.SNAPSHOT -> Connection.TRANSACTION_REPEATABLE_READ
            TxIsolation.TABLE_STABILITY -> Connection.TRANSACTION_SERIALIZABLE
        }

    /** Параметры транзакции (TPB): код `isc_tpb_*` и значение (у флагов нет). Коды одинаковы у всех версий Firebird и драйверов. */
    fun tpbItems(): List<Pair<Int, Int?>> = buildList {
        when (isolation) {
            TxIsolation.READ_COMMITTED -> { add(TPB_READ_COMMITTED to null); add(TPB_REC_VERSION to null) }
            TxIsolation.SNAPSHOT -> add(TPB_CONCURRENCY to null)
            TxIsolation.TABLE_STABILITY -> add(TPB_CONSISTENCY to null)
        }
        add(TPB_WRITE to null)
        when (wait) {
            TxWait.WAIT -> add(TPB_WAIT to null)
            TxWait.TIMEOUT -> { add(TPB_WAIT to null); add(TPB_LOCK_TIMEOUT to timeoutSeconds.coerceIn(1, MAX_TIMEOUT)) }
            TxWait.NOWAIT -> add(TPB_NOWAIT to null)
        }
    }

    /** Те же параметры в записи IBExpert, для показа в настройках. */
    val tpbText: String
        get() = tpbItems().joinToString(", ") { (code, value) -> TPB_NAMES.getValue(code) + (value?.let { " $it" } ?: "") }

    companion object {
        /** Режим для новых баз: ждать блокировку 30 секунд, потом понятная ошибка (иначе вкладка ждёт без конца). */
        val NEW = TxMode(wait = TxWait.TIMEOUT, timeoutSeconds = 30)
        const val MAX_TIMEOUT = 3600

        private const val TPB_CONSISTENCY = 1
        private const val TPB_CONCURRENCY = 2
        private const val TPB_WAIT = 6
        private const val TPB_NOWAIT = 7
        private const val TPB_WRITE = 9
        private const val TPB_READ_COMMITTED = 15
        private const val TPB_REC_VERSION = 17
        private const val TPB_LOCK_TIMEOUT = 21

        private val TPB_NAMES = mapOf(
            TPB_CONSISTENCY to "isc_tpb_consistency", TPB_CONCURRENCY to "isc_tpb_concurrency", TPB_WAIT to "isc_tpb_wait", TPB_NOWAIT to "isc_tpb_nowait",
            TPB_WRITE to "isc_tpb_write", TPB_READ_COMMITTED to "isc_tpb_read_committed", TPB_REC_VERSION to "isc_tpb_rec_version",
            TPB_LOCK_TIMEOUT to "isc_tpb_lock_timeout",
        )
    }
}

/**
 * Страница «Транзакции» свойств базы: два блока (запросы и данные; скрипты и изменение объектов), в каждом изоляция и ожидание
 * блокировок, ниже те же параметры в записи IBExpert (только чтение).
 */
class TxPanel(data: TxMode, script: TxMode) : JPanel(BorderLayout(0, 10)) {
    /**
     * Текст с переносом, который не диктует ширину (метка с HTML в Swing считает ширину по-своему и режет текст) и занимает ровно
     * [rows] строк: высота не меняется при переключениях, поэтому окно не растёт и ничего не обрезается.
     */
    private fun note(rows: Int, color: Color = Color.GRAY) = object : JTextArea(rows, 1) {
        override fun getPreferredSize() = Dimension(1, rows * getFontMetrics(font).height + 2)
    }.apply {
        lineWrap = true; wrapStyleWord = true; isEditable = false; isOpaque = false; isFocusable = false
        border = null; font = JLabel().font; foreground = color
    }

    /** Строк под текст: по 55 знаков в строке с запасом на крупный шрифт. */
    private fun rowsFor(text: String) = (text.length + 54) / 55

    private companion object { const val POPUP_COLUMNS = 38 }

    /** Оранжевый цвет предупреждения (пункт Table Stability и значок). */
    private val warningColor = Color(0xC25A00)

    /** Текст всплывающего пояснения узкого окна: высота считается по настоящему переносу строк при этой ширине, лишних пустых строк нет. */
    private fun popupText(text: String, color: Color = Color.DARK_GRAY) = JTextArea(1, POPUP_COLUMNS).apply {
        lineWrap = true; wrapStyleWord = true; isEditable = false; isOpaque = false; isFocusable = false
        border = null; font = JLabel().font; foreground = color; this.text = text
        val width = preferredSize.width
        setSize(width, Short.MAX_VALUE.toInt())
        preferredSize = Dimension(width, preferredSize.height)
    }

    /** Пояснение к выбранному режиму: предупреждение (у Table Stability) и параметры транзакции в записи IBExpert. */
    internal fun infoContent(mode: TxMode): JPanel = JPanel(BorderLayout(0, 6)).apply {
        border = BorderFactory.createEmptyBorder(8, 10, 8, 10)
        if (mode.isolation == TxIsolation.TABLE_STABILITY) add(popupText(t("tx.warn.stability"), warningColor), BorderLayout.NORTH)
        add(popupText(t("tx.tpb") + ": " + mode.tpbText), BorderLayout.CENTER)
    }

    private inner class Block(initial: TxMode) {
        val isolation = JComboBox(arrayOf(t("tx.isolation.rc"), t("tx.isolation.snapshot"), t("tx.isolation.stability"))).apply {
            selectedIndex = initial.isolation.ordinal
            // Table Stability оранжевым: режим опасный для остальных пользователей
            renderer = object : javax.swing.DefaultListCellRenderer() {
                override fun getListCellRendererComponent(list: javax.swing.JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean): java.awt.Component {
                    val c = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus)
                    if (value == t("tx.isolation.stability") && !isSelected) c.foreground = warningColor
                    return c
                }
            }
        }
        val wait = JComboBox(arrayOf(t("tx.wait.wait"), t("tx.wait.timeout"), t("tx.wait.nowait"))).apply { selectedIndex = initial.wait.ordinal }
        val seconds = JSpinner(SpinnerNumberModel(initial.timeoutSeconds.coerceIn(1, TxMode.MAX_TIMEOUT), 1, TxMode.MAX_TIMEOUT, 1))
        /** Значок «i» в строке блокировок: по нажатию показывает параметры транзакции и предупреждение. */
        val info = javax.swing.JButton().apply {
            isFocusable = false; isBorderPainted = false; isContentAreaFilled = false
            // правый край значка по краю списка изоляции выше, его середина под стрелкой списка
            margin = Insets(0, 2, 0, 6)
            cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
            addActionListener {
                val popup = javax.swing.JPopupMenu()
                popup.add(infoContent(mode()))
                // окно над значком, правым краем по значку: форму под ним не закрывает
                val size = popup.preferredSize
                popup.show(this, width - size.width, -size.height - 2)
            }
        }

        fun mode() = TxMode(TxIsolation.values()[isolation.selectedIndex], TxWait.values()[wait.selectedIndex], (seconds.value as Number).toInt())

        fun refresh() {
            seconds.isEnabled = wait.selectedIndex == TxWait.TIMEOUT.ordinal
            val stability = mode().isolation == TxIsolation.TABLE_STABILITY
            info.icon = Icons.info(stability)
            info.toolTipText = t(if (stability) "tx.info.tip.warning" else "tx.info.tip")
            isolation.foreground = if (stability) warningColor else null
        }

        fun panel(title: String): JPanel = JPanel(GridBagLayout()).apply {
            border = BorderFactory.createCompoundBorder(BorderFactory.createTitledBorder(title), BorderFactory.createEmptyBorder(2, 8, 8, 8))
            fun row(y: Int, label: String, field: javax.swing.JComponent) {
                add(JLabel(label), GridBagConstraints().apply { gridx = 0; gridy = y; anchor = GridBagConstraints.WEST; insets = Insets(3, 0, 3, 10) })
                add(field, GridBagConstraints().apply { gridx = 1; gridy = y; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; insets = Insets(3, 0, 3, 0) })
            }
            row(0, t("tx.isolation"), isolation)
            row(1, t("tx.wait"), JPanel(BorderLayout()).apply {
                add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
                    add(wait)
                    add(javax.swing.Box.createHorizontalStrut(8))
                    add(seconds)
                    add(JLabel(" " + t("tx.seconds")))
                }, BorderLayout.WEST)
                add(info, BorderLayout.EAST)
            })
            isolation.addActionListener { refresh() }
            wait.addActionListener { refresh() }
            seconds.addChangeListener { refresh() }
            refresh()
        }
    }

    private val dataBlock = Block(data)
    private val scriptBlock = Block(script)

    val data: TxMode get() = dataBlock.mode()
    val script: TxMode get() = scriptBlock.mode()

    init {
        border = BorderFactory.createEmptyBorder(14, 16, 10, 16)
        add(JPanel(BorderLayout(0, 10)).apply {
            add(dataBlock.panel(t("tx.group.data")), BorderLayout.NORTH)
            add(scriptBlock.panel(t("tx.group.script")), BorderLayout.CENTER)
        }, BorderLayout.NORTH)
        val hint = t("tx.hint")
        add(note(rowsFor(hint)).apply { text = hint }, BorderLayout.CENTER)
    }
}
