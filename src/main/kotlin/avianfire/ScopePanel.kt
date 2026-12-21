package avianfire

import java.awt.FlowLayout
import javax.swing.BorderFactory
import javax.swing.ButtonGroup
import javax.swing.JPanel
import javax.swing.JRadioButton

/**
 * Выбор строк для выгрузки: текущая, выделенные, все. Выделенные предлагаются по умолчанию, если их несколько, иначе все;
 * недоступные варианты отключены.
 */
class ScopePanel(grid: DataGrid) : JPanel(FlowLayout(FlowLayout.LEFT, 12, 0)) {
    private val selectedCount = grid.selectedDataRowCount
    private val total = grid.visibleCount
    private val current = JRadioButton(t("export.scope.current")).apply { isEnabled = grid.hasCurrentRow }
    private val selected = JRadioButton(t("export.scope.selected", selectedCount)).apply { isEnabled = selectedCount > 1 }
    private val all = JRadioButton(t("export.scope.all", total)).apply { isEnabled = total > 0 }

    init {
        border = BorderFactory.createTitledBorder(t("export.scope"))
        ButtonGroup().apply { add(current); add(selected); add(all) }
        when {
            selectedCount > 1 -> selected.isSelected = true
            total > 0 -> all.isSelected = true
            else -> current.isSelected = true
        }
        add(current); add(selected); add(all)
    }

    val scope: ExportScope get() = when {
        current.isSelected -> ExportScope.CURRENT
        selected.isSelected -> ExportScope.SELECTED
        else -> ExportScope.ALL
    }
}
