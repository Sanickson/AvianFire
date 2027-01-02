package avianfire

import com.formdev.flatlaf.FlatLightLaf
import javax.swing.SwingUtilities

fun main() {
    System.setProperty("apple.laf.useScreenMenuBar", "true")
    System.setProperty("apple.awt.application.name", "AvianFire")
    // второй экземпляр на ту же папку настроек не запускается: он просит первый показать окно и выходит (отладка: AVF_MULTI=1)
    if (!SingleInstance.acquire()) return
    SettingsStore.load()
    I18n.init(SettingsStore.current.language)
    UiFont.install()
    FlatLightLaf.setup()
    EditorFont.install()
    freeDebuggerKeys()
    localizeSwing()
    SwingUtilities.invokeLater {
        val window = MainWindow()
        // главное окно сразу, с экраном приветствия; окно «Подключения» открывается кнопкой
        window.prepareStart()
        window.isVisible = true
        SingleInstance.onShowRequest { bringToFront(window) }
        UpdateCheck.checkIfStale()
        // настройки VPN из прежних версий: перенести в vpn2port или удалить
        if (Servers.vpns.any { it.legacy }) VpnMigrationDialog(window, window::removeVpns).isVisible = true
    }
}

/** Стандартные кнопки и заголовки диалогов Swing на выбранном языке интерфейса (у FlatLaf нет перевода). */
private fun localizeSwing() {
    val texts = mapOf(
        "OptionPane.okButtonText" to "common.ok", "OptionPane.cancelButtonText" to "common.cancel", "OptionPane.yesButtonText" to "common.yes",
        "OptionPane.noButtonText" to "common.no", "OptionPane.inputDialogTitle" to "common.input", "OptionPane.messageDialogTitle" to "common.message",
        "OptionPane.titleText" to "common.select",
        "FileChooser.openButtonText" to "chooser.open", "FileChooser.saveButtonText" to "chooser.save", "FileChooser.cancelButtonText" to "common.cancel",
        "FileChooser.openDialogTitleText" to "chooser.open", "FileChooser.saveDialogTitleText" to "chooser.save", "FileChooser.lookInLabelText" to "chooser.lookIn",
        "FileChooser.saveInLabelText" to "chooser.saveIn", "FileChooser.fileNameLabelText" to "chooser.fileName", "FileChooser.filesOfTypeLabelText" to "chooser.filesOfType",
        "FileChooser.newFolderToolTipText" to "chooser.newFolder", "FileChooser.upFolderToolTipText" to "chooser.up", "FileChooser.homeFolderToolTipText" to "chooser.home",
        "FileChooser.listViewButtonToolTipText" to "chooser.list", "FileChooser.detailsViewButtonToolTipText" to "chooser.details",
        "FileChooser.saveButtonToolTipText" to "chooser.save", "FileChooser.openButtonToolTipText" to "chooser.open",
        "FileChooser.cancelButtonToolTipText" to "chooser.cancelTip", "FileChooser.acceptAllFileFilterText" to "chooser.allFiles",
        "FileChooser.fileNameHeaderText" to "chooser.colName", "FileChooser.fileSizeHeaderText" to "chooser.colSize",
        "FileChooser.fileTypeHeaderText" to "chooser.colType", "FileChooser.fileDateHeaderText" to "chooser.colDate",
        "FileChooser.fileAttrHeaderText" to "chooser.colAttr", "FileChooser.directoryDescriptionText" to "chooser.folder",
        "FileChooser.fileDescriptionText" to "chooser.file", "FileChooser.folderNameLabelText" to "chooser.folderName",
    )
    texts.forEach { (uiKey, key) -> javax.swing.UIManager.put(uiKey, t(key)) }
}

/**
 * У разделителя панелей (`JSplitPane`) на F8 стандартное «начать изменение размера», у таблицы «перейти к заголовку». Эти привязки
 * действуют на всех предков компонента в фокусе, поэтому перехватывают F8 (шаг через в отладчике) раньше пункта меню,
 * где бы ни находился фокус. Убираем F8 и Shift+F8 из них; вызывать после установки внешнего вида, до создания окон.
 */
internal fun freeDebuggerKeys() {
    val keys = listOf(java.awt.event.KeyEvent.VK_F8, java.awt.event.KeyEvent.VK_F6).flatMap { code ->
        listOf(javax.swing.KeyStroke.getKeyStroke(code, 0), javax.swing.KeyStroke.getKeyStroke(code, java.awt.event.InputEvent.SHIFT_DOWN_MASK))
    }
    for (name in listOf("SplitPane.ancestorInputMap", "SplitPane.ancestorInputMap.RightToLeft", "Table.ancestorInputMap", "Table.ancestorInputMap.RightToLeft")) {
        val map = javax.swing.UIManager.get(name) as? javax.swing.InputMap ?: continue
        keys.forEach { map.remove(it) }
    }
}

/** Выводит окно на передний план: разворачивает свёрнутое и просит ОС сделать приложение активным. */
private fun bringToFront(window: java.awt.Frame) {
    if (window.extendedState and java.awt.Frame.ICONIFIED != 0) window.extendedState = window.extendedState and java.awt.Frame.ICONIFIED.inv()
    runCatching {
        val desktop = java.awt.Desktop.getDesktop()
        if (desktop.isSupported(java.awt.Desktop.Action.APP_REQUEST_FOREGROUND)) desktop.requestForeground(true)
    }
    window.isVisible = true
    window.toFront()
    window.requestFocus()
}
