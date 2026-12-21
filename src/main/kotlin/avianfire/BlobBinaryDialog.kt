package avianfire

import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dialog
import java.awt.Dimension
import java.awt.FlowLayout
import java.io.File
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JDialog
import javax.swing.JFileChooser
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.KeyStroke
import javax.swing.SwingUtilities

/** Двоичное значение, отложенное в таблице до сохранения: в ячейке показывается размер, в базу уходят байты. */
class BinaryValue(val bytes: ByteArray) {
    override fun toString() = t("blob.bin.value", bytes.size.toString())
    override fun equals(other: Any?) = other is BinaryValue && bytes.contentEquals(other.bytes)
    override fun hashCode() = bytes.contentHashCode()
}

/** Что выбрано в двоичном редакторе: новые байты или NULL (`bytes == null`). */
class BinaryEdit(val bytes: ByteArray?)

/** Редактор двоичного BLOB (любой SUB_TYPE, кроме TEXT): HEX и текст, загрузка из файла и сохранение в файл. */
object BlobBinaryDialog {
    /** Больше этого размера BLOB целиком в память редактора не берётся. */
    const val MAX_BYTES = 64 * 1024 * 1024

    /** Показывает окно; null: «Отмена». */
    fun show(owner: Component?, title: String, initial: ByteArray?): BinaryEdit? {
        var result: BinaryEdit? = null
        val parent = owner?.let { SwingUtilities.getWindowAncestor(it) }
        val dialog = JDialog(Ui.modalOwner(parent), title, Dialog.ModalityType.APPLICATION_MODAL)
        val editor = HexEditor(initial ?: ByteArray(0))

        val status = JLabel()
        fun updateStatus() {
            val mode = t(if (editor.insertMode) "blob.bin.insert" else "blob.bin.overwrite")
            status.text = t("blob.bin.size", editor.size.toString(), "%X".format(editor.position), mode)
        }
        editor.onChange = ::updateStatus
        updateStatus()

        var lastDir: File? = null
        val load = JButton(t("blob.bin.load")).apply {
            addActionListener {
                val chooser = JFileChooser(lastDir)
                if (chooser.showOpenDialog(dialog) != JFileChooser.APPROVE_OPTION) return@addActionListener
                lastDir = chooser.currentDirectory
                val file = chooser.selectedFile
                if (file.length() > MAX_BYTES) {
                    JOptionPane.showMessageDialog(dialog, t("blob.bin.tooBig", (MAX_BYTES / 1024 / 1024).toString()), title, JOptionPane.ERROR_MESSAGE)
                    return@addActionListener
                }
                runCatching { file.readBytes() }
                    .onSuccess { editor.setBytes(it); editor.requestFocusInWindow() }
                    .onFailure { JOptionPane.showMessageDialog(dialog, it.message ?: it.toString(), title, JOptionPane.ERROR_MESSAGE) }
            }
        }
        val save = JButton(t("blob.bin.save")).apply {
            addActionListener {
                val chooser = JFileChooser(lastDir)
                if (chooser.showSaveDialog(dialog) != JFileChooser.APPROVE_OPTION) return@addActionListener
                lastDir = chooser.currentDirectory
                runCatching { chooser.selectedFile.writeBytes(editor.bytes()) }
                    .onFailure { JOptionPane.showMessageDialog(dialog, it.message ?: it.toString(), title, JOptionPane.ERROR_MESSAGE) }
            }
        }
        val top = JPanel(FlowLayout(FlowLayout.LEFT, 8, 6)).apply { add(load); add(save); add(status) }

        val ok = JButton(t("common.ok")).apply {
            toolTipText = Hotkeys.display(HotkeyAction.RUN_COMPILE)
            addActionListener { result = BinaryEdit(editor.bytes()); dialog.dispose() }
        }
        val cancel = JButton(t("common.cancel")).apply { toolTipText = "Esc"; addActionListener { dialog.dispose() } }
        val setNull = JButton(t("blob.setNull")).apply {
            toolTipText = t("blob.setNull.tip")
            addActionListener { result = BinaryEdit(null); dialog.dispose() }
        }
        val buttons = JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(8, 12, 10, 12)
            add(setNull, BorderLayout.WEST)
            add(JLabel(t("blob.bin.hint")).apply { foreground = java.awt.Color.GRAY }, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply { add(cancel); add(ok) }, BorderLayout.EAST)
        }
        dialog.contentPane = JPanel(BorderLayout()).apply {
            add(top, BorderLayout.NORTH)
            add(JScrollPane(editor).apply { border = BorderFactory.createMatteBorder(1, 0, 1, 0, java.awt.Color.LIGHT_GRAY) }, BorderLayout.CENTER)
            add(buttons, BorderLayout.SOUTH)
        }
        dialog.rootPane.registerKeyboardAction({ dialog.dispose() }, KeyStroke.getKeyStroke("ESCAPE"), JPanel.WHEN_IN_FOCUSED_WINDOW)
        dialog.rootPane.registerKeyboardAction({ ok.doClick() }, Hotkeys.stroke(HotkeyAction.RUN_COMPILE), JPanel.WHEN_IN_FOCUSED_WINDOW)
        dialog.minimumSize = Dimension(560, 320)
        dialog.pack()
        dialog.setLocationRelativeTo(owner)
        SwingUtilities.invokeLater { editor.requestFocusInWindow() }
        dialog.isVisible = true
        return result
    }
}
