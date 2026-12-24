package avianfire

import java.awt.FlowLayout
import javax.swing.BorderFactory
import javax.swing.ButtonGroup
import javax.swing.JPanel
import javax.swing.JRadioButton

/**
 * Выбор строк для выгрузки: текущая, выделенные, все (загруженные) и, если запрос прочитан не до конца, «до конца» (запрос дочитывается
 * перед выгрузкой, [load]). Выделенные предлагаются по умолчанию, если их несколько, иначе все; недоступные варианты отключены.
 */
class ScopePanel(private val grid: DataGrid) : JPanel(FlowLayout(FlowLayout.LEFT, 12, 0)) {
    private val selectedCount = grid.selectedDataRowCount
    private val total = grid.visibleCount
    private val canFull = grid.remaining?.available?.invoke() == true && !grid.viewRestricted
    private val current = JRadioButton(t("export.scope.current")).apply { isEnabled = grid.hasCurrentRow }
    private val selected = JRadioButton(t("export.scope.selected", selectedCount)).apply { isEnabled = selectedCount > 1 }
    // пока запрос прочитан не весь, «все» это только загруженные строки: так и называется
    private val all = JRadioButton(t(if (canFull) "export.scope.loaded" else "export.scope.all", total)).apply { isEnabled = total > 0 }
    private val full = JRadioButton(t("export.scope.full")).apply { isEnabled = canFull; toolTipText = t("export.scope.full.tip") }

    init {
        border = BorderFactory.createTitledBorder(t("export.scope"))
        ButtonGroup().apply { add(current); add(selected); add(all); add(full) }
        when {
            selectedCount > 1 -> selected.isSelected = true
            total > 0 -> all.isSelected = true
            else -> current.isSelected = true
        }
        add(current); add(selected); add(all)
        if (canFull) add(full)
    }

    val scope: ExportScope get() = when {
        current.isSelected -> ExportScope.CURRENT
        selected.isSelected -> ExportScope.SELECTED
        full.isSelected -> ExportScope.FULL
        else -> ExportScope.ALL
    }
}
