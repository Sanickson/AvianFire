package avianfire

import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Window
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.Timer

/**
 * Окно хода долгой работы (дочитывание запроса, выгрузка): строка «обработано N строк» без полосы заполнения и кнопка «Отмена».
 * Появляется, только если работа идёт дольше [delayMs] (быстрая выгрузка проходит без окна). Вызывать из потока интерфейса.
 */
class DelayedProgress(owner: Window, title: String, private val text: () -> String, private val onCancel: () -> Unit, delayMs: Int = 2000) {
    private val label = JLabel(text()).apply { border = BorderFactory.createEmptyBorder(12, 16, 0, 16) }
    private val dialog = JDialog(owner, title, java.awt.Dialog.ModalityType.APPLICATION_MODAL).apply {
        contentPane.layout = BorderLayout(0, 8)
        contentPane.add(label, BorderLayout.NORTH)
        contentPane.add(JProgressBar().apply { isIndeterminate = true; border = BorderFactory.createEmptyBorder(0, 16, 0, 16) }, BorderLayout.CENTER)
        contentPane.add(JPanel(FlowLayout(FlowLayout.RIGHT)).apply {
            add(JButton(t("common.cancel")).apply { addActionListener { isEnabled = false; onCancel() } })
        }, BorderLayout.SOUTH)
        defaultCloseOperation = javax.swing.WindowConstants.DO_NOTHING_ON_CLOSE
        setSize(380, 140)
        setLocationRelativeTo(owner)
    }
    private var finished = false
    private val tick = Timer(300) { label.text = text() }
    // модальное окно показывается из таймера: вызов возвращается, когда окно закрыто ([finish])
    private val show = Timer(delayMs) { if (!finished) dialog.isVisible = true }.apply { isRepeats = false }

    fun start() { show.start(); tick.start() }

    /** Работа закончилась (или отменена): окно закрывается, если успело появиться. */
    fun finish() {
        finished = true
        show.stop(); tick.stop()
        dialog.dispose()
    }
}
