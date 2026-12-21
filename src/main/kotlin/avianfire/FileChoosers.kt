package avianfire

import java.io.File
import javax.swing.JFileChooser

/** Диалоги выбора файла, которые помнят последнюю папку по назначению (`sql`, `csv`, `log`); папки хранятся в настройках. */
object FileChoosers {
    fun create(key: String): JFileChooser = JFileChooser().apply {
        SettingsStore.current.lastDirs[key]?.let(::File)?.takeIf { it.isDirectory }?.let { currentDirectory = it }
    }

    /**
     * Добавляет строку «[подпись] [поле]» в нижний блок окна, под строку «Тип файлов» (внизу, в одной колонке с «Имя файла» и «Тип файлов»).
     * Блок ищется по списку фильтров: его строка и подпись берутся как образец. Если устройство окна другое и блок не найден,
     * поле уходит в боковую панель, чтобы выбор не пропал.
     */
    fun addRow(chooser: JFileChooser, label: String, field: javax.swing.JComponent) {
        val filter = descendants(chooser).filterIsInstance<javax.swing.JComboBox<*>>().firstOrNull { it !== field && it.parent?.parent?.layout is javax.swing.BoxLayout }
        val row = filter?.parent as? javax.swing.JPanel
        val box = row?.parent as? javax.swing.JPanel
        if (filter == null || row == null || box == null || box.layout !is javax.swing.BoxLayout) {
            chooser.accessory = javax.swing.JPanel(java.awt.BorderLayout()).apply {
                border = javax.swing.BorderFactory.createEmptyBorder(0, 8, 0, 0)
                add(javax.swing.JPanel(java.awt.BorderLayout(0, 4)).apply {
                    add(javax.swing.JLabel(label), java.awt.BorderLayout.NORTH)
                    add(field, java.awt.BorderLayout.CENTER)
                }, java.awt.BorderLayout.NORTH)
            }
            return
        }
        val sample = row.components.filterIsInstance<javax.swing.JLabel>().firstOrNull()
        val text = javax.swing.JLabel(label)
        // подписи «Тип файлов» и «Кодировка» должны стоять в одну колонку: ширина по более широкой
        val width = maxOf(sample?.preferredSize?.width ?: 0, text.preferredSize.width)
        sample?.let { it.preferredSize = java.awt.Dimension(width, it.preferredSize.height) }
        text.font = sample?.font ?: text.font
        text.preferredSize = java.awt.Dimension(width, text.preferredSize.height)
        val layout = row.layout as? java.awt.BorderLayout
        val line = javax.swing.JPanel(java.awt.BorderLayout(layout?.hgap ?: 0, layout?.vgap ?: 0)).apply {
            border = row.border
            isOpaque = row.isOpaque
            add(text, java.awt.BorderLayout.WEST)
            add(field, java.awt.BorderLayout.CENTER)
        }
        // между строками окна стоят распорки высотой 5: такая же нужна и перед нашей строкой
        val at = box.components.indexOf(row) + 1
        box.add(javax.swing.Box.createRigidArea(java.awt.Dimension(0, 5)), at)
        box.add(line, at + 1)
        box.revalidate()
    }

    private fun descendants(c: java.awt.Component): Sequence<java.awt.Component> =
        sequenceOf(c) + ((c as? java.awt.Container)?.components?.asSequence()?.flatMap { descendants(it) } ?: emptySequence())

    /** Запоминает папку выбранного файла после подтверждения диалога. */
    fun remember(key: String, chooser: JFileChooser) {
        val dir = chooser.selectedFile?.absoluteFile?.parentFile ?: chooser.currentDirectory ?: return
        SettingsStore.rememberDir(key, dir)
    }

    /** Файл, выбранный в [chooser], с запоминанием папки; null при отмене. */
    fun open(owner: java.awt.Component?, key: String, chooser: JFileChooser): File? =
        if (chooser.showOpenDialog(owner) == JFileChooser.APPROVE_OPTION) chooser.selectedFile.also { remember(key, chooser) } else null

    fun save(owner: java.awt.Component?, key: String, chooser: JFileChooser): File? =
        if (chooser.showSaveDialog(owner) == JFileChooser.APPROVE_OPTION) chooser.selectedFile.also { remember(key, chooser) } else null
}
