package avianfire

import java.math.BigDecimal
import java.sql.Types
import javax.swing.SortOrder
import javax.swing.RowSorter
import kotlin.test.Test
import kotlin.test.assertEquals

class DataGridTest {
    private val f = GridFormat(GridSettings(), "ru")
    private fun col(type: Int, scale: Int = 0) = GridColumn("C", type, scale, false)

    @Test
    fun numbersUseFieldScale() {
        assertEquals("1 234,50", f.text(col(Types.NUMERIC, 2), BigDecimal("1234.50")))
        assertEquals("7", f.text(col(Types.NUMERIC, 0), BigDecimal("7")))
        assertEquals("2 381", f.text(col(Types.INTEGER), 2381))
        assertEquals("0,5", f.text(col(Types.DOUBLE), 0.5).replace("0,500", "0,5"))
    }

    private fun plain(s: String?) = s?.replace('\u00A0', ' ')

    @Test
    fun floatingPointNumbersAreCutAtMaxFractionAndTheTooltipShowsTheFullValue() {
        val d = col(Types.DOUBLE)
        // «хвост» двоичного представления режется по настройке (6 по умолчанию), минимум знаков задаёт шаблон
        assertEquals("998 438,400", plain(f.text(d, 998438.4)))
        assertEquals("998 438,400", plain(f.text(d, 998438.3999999999)))
        assertEquals("1 234,500", plain(f.text(d, 1234.5)))
        assertEquals("0,123457", plain(f.text(d, 0.123456789)))
        // подсказка: значение без округления, только если в ячейке оно показано округлённым
        assertEquals("998 438,3999999999", plain(f.exact(d, 998438.3999999999)))
        assertEquals("0,123456789", plain(f.exact(d, 0.123456789)))
        assertEquals(null, f.exact(d, 1234.5))
        assertEquals(null, f.exact(d, 998438.4))
        assertEquals(null, f.exact(d, Double.NaN))
        // NUMERIC показан со своим масштабом, округления нет; целые и строки подсказки не дают
        assertEquals(null, f.exact(col(Types.NUMERIC, 2), BigDecimal("1234.50")))
        assertEquals(null, f.exact(col(Types.INTEGER), 5))
        assertEquals(null, f.exact(col(Types.VARCHAR), "x"))
        // предел знаков меняется настройкой, 3 знака шаблона остаются минимумом
        val three = GridFormat(GridSettings(maxFraction = 3), "ru")
        assertEquals("0,123", plain(three.text(d, 0.123456789)))
        assertEquals("0,123456789", plain(three.exact(d, 0.123456789)))
        val ten = GridFormat(GridSettings(maxFraction = 10), "ru")
        assertEquals("0,123456789", plain(ten.text(d, 0.123456789)))
        assertEquals(null, ten.exact(d, 0.123456789))
    }

    @Test
    fun dates() {
        val ts = java.sql.Timestamp.valueOf("2026-10-14 09:05:03")
        assertEquals("14.10.2026 09:05:03", f.text(col(Types.TIMESTAMP), ts))
        assertEquals("14.10.2026", f.text(col(Types.DATE), java.sql.Date.valueOf("2026-10-14")))
        assertEquals("09:05:03", f.text(col(Types.TIME), java.sql.Time.valueOf("09:05:03")))
    }

    @Test
    fun badPatternFallsBack() {
        val bad = GridFormat(GridSettings(intFormat = "#,##0'", dateFormat = "qqqqqqq"), "ru")
        assertEquals("5", bad.text(col(Types.INTEGER), 5))
    }

    @Test
    fun sortsNumbersByValueAndKeepsNullsFirst() {
        val grid = DataGrid()
        val m = GridModel(listOf(col(Types.INTEGER), col(Types.VARCHAR)))
        m.append(listOf(arrayOf(10, "b"), arrayOf(9, "A"), arrayOf(null, "c"), arrayOf(100, null)))
        grid.setModel(m)
        grid.table.rowSorter.sortKeys = listOf(RowSorter.SortKey(0, SortOrder.ASCENDING))
        assertEquals(listOf(null, 9, 10, 100), (0 until 4).map { grid.table.getValueAt(it, 0) })
        grid.table.rowSorter.sortKeys = listOf(RowSorter.SortKey(1, SortOrder.ASCENDING))
        assertEquals(listOf(null, "A", "b", "c"), (0 until 4).map { grid.table.getValueAt(it, 1) })
    }
}

class PendingEditDisplayTest {
    private fun col(type: Int) = GridColumn("C", type, 0, false)

    private fun tip(grid: DataGrid, viewRow: Int, viewColumn: Int): String? {
        val r = grid.table.getCellRect(viewRow, viewColumn, false)
        return grid.table.getToolTipText(java.awt.event.MouseEvent(grid.table, java.awt.event.MouseEvent.MOUSE_MOVED, 0L, 0, r.x + 2, r.y + 2, 0, false))
    }

    @Test
    fun stagedValueIsShownAndExplainedInTheTooltip() {
        val grid = DataGrid()
        val m = GridModel(listOf(col(Types.INTEGER), col(Types.VARCHAR)))
        m.append(listOf(arrayOf(1, "old"), arrayOf(1, "same")))
        grid.setModel(m)
        m.stage(0, 1, "new")
        assertEquals("new", grid.table.getValueAt(0, 1))
        val text = tip(grid, 0, 1)!!
        assertEquals(true, "old" in text && "new" in text)
        assertEquals(null, tip(grid, 1, 1))
    }

    @Test
    fun groupedViewShowsTheStagedValueToo() {
        val grid = DataGrid()
        val m = GridModel(listOf(col(Types.INTEGER), col(Types.VARCHAR)))
        m.append(listOf(arrayOf(1, "old"), arrayOf(2, "other")))
        grid.setModel(m)
        grid.setGroups(listOf(0))
        (grid.table.model as GroupedModel).expandAll()
        m.stage(0, 1, "new")
        val shown = (0 until grid.table.rowCount).map { grid.cellCopyText(it, 0) }
        assertEquals(true, "new" in shown && "old" !in shown, shown.toString())
    }
}

class GridRendererTest {
    @Test
    fun nullColorDoesNotLeakToNextCells() {
        val grid = DataGrid()
        val m = GridModel(listOf(GridColumn("C", Types.INTEGER, 0, false)))
        m.append(listOf(arrayOf<Any?>(null), arrayOf<Any?>(5)))
        grid.setModel(m)
        val t = grid.table
        val nullCell = t.prepareRenderer(t.getCellRenderer(0, 0), 0, 0).foreground
        val valueCell = t.prepareRenderer(t.getCellRenderer(1, 0), 1, 0).foreground
        assertEquals(GridFormat.current().nullColor, nullCell)
        assertEquals(t.foreground, valueCell)
    }
}

class GridFilterTest {
    private val cols = listOf(
        GridColumn("ID", Types.INTEGER, 0, false), GridColumn("NAME", Types.VARCHAR, 0, false),
        GridColumn("D", Types.DATE, 0, false), GridColumn("S", Types.NUMERIC, 2, false),
    )

    private fun grid(): DataGrid {
        val g = DataGrid()
        val m = GridModel(cols)
        m.append(listOf(
            arrayOf(1, "Alpha", java.sql.Date.valueOf("2026-10-01"), BigDecimal("10.50")),
            arrayOf(2, "beta", java.sql.Date.valueOf("2026-10-14"), BigDecimal("2.00")),
            arrayOf(10, null, null, null),
        ))
        g.setModel(m)
        return g
    }

    private fun shown(g: DataGrid) = (0 until g.table.rowCount).map { g.table.getValueAt(it, 0) }

    @Test
    fun numericComparisonIsByValue() {
        val g = grid()
        g.addCondition(GridCondition.create(0, cols[0], FilterOp.GT, "1")!!)
        assertEquals(listOf(2, 10), shown(g))
        g.clearFilter()
        g.addCondition(GridCondition.create(3, cols[3], FilterOp.LE, "10,5")!!)
        assertEquals(listOf(1, 2), shown(g))
    }

    @Test
    fun dateInputInDisplayAndIsoForms() {
        val g = grid()
        g.addCondition(GridCondition.create(2, cols[2], FilterOp.EQ, "14.10.2026")!!)
        assertEquals(listOf(2), shown(g))
        g.clearFilter()
        g.addCondition(GridCondition.create(2, cols[2], FilterOp.LT, "2026-10-10")!!)
        assertEquals(listOf(1), shown(g))
    }

    @Test
    fun textAndNullConditions() {
        val g = grid()
        g.addCondition(GridCondition.create(1, cols[1], FilterOp.CONTAINS, "ALP")!!)
        assertEquals(listOf(1), shown(g))
        g.clearFilter()
        g.addCondition(GridCondition.create(1, cols[1], FilterOp.IS_NULL, "")!!)
        assertEquals(listOf(10), shown(g))
        g.clearFilter()
        g.addCondition(GridCondition.create(1, cols[1], FilterOp.NE, "alpha")!!)
        assertEquals(listOf(2), shown(g)) // NULL не подходит под сравнение
    }

    @Test
    fun cellValueFilterAndBadInput() {
        val g = grid()
        g.addCondition(GridCondition.ofValue(3, cols[3], FilterOp.EQ, BigDecimal("2.0"))!!)
        assertEquals(listOf(2), shown(g))
        assertEquals(null, GridCondition.create(0, cols[0], FilterOp.EQ, "abc"))
        assertEquals(null, GridCondition.create(2, cols[2], FilterOp.EQ, "вчера"))
    }
}

class GridFooterTest {
    private val cols = listOf(GridColumn("N", Types.INTEGER, 0, false), GridColumn("S", Types.NUMERIC, 2, false), GridColumn("T", Types.VARCHAR, 0, false))

    private fun grid(): DataGrid {
        val g = DataGrid()
        val m = GridModel(cols)
        m.append(listOf(
            arrayOf(1, BigDecimal("1.50"), "b"), arrayOf(2, BigDecimal("2.25"), "a"),
            arrayOf(3, null, "a"), arrayOf(null, BigDecimal("0.25"), null),
        ))
        g.setModel(m)
        g.footer.isVisible = true
        return g
    }

    @Test
    fun aggregatesSkipNulls() {
        val g = grid()
        g.footer.choose(0, Aggregate.SUM); g.footer.choose(1, Aggregate.SUM)
        g.footer.choose(2, Aggregate.COUNT_DISTINCT)
        assertEquals("Σ 6", g.footer.cellText(0))
        assertEquals("Σ 4,00", g.footer.cellText(1))
        assertEquals("U 2", g.footer.cellText(2))
        g.footer.choose(1, Aggregate.AVG)
        assertEquals("μ 1,333", g.footer.cellText(1))
        g.footer.choose(0, Aggregate.MAX); g.footer.choose(2, Aggregate.MIN)
        assertEquals("↑ 3", g.footer.cellText(0))
        assertEquals("↓ a", g.footer.cellText(2))
    }

    @Test
    fun totalsFollowFilter() {
        val g = grid()
        g.footer.choose(0, Aggregate.SUM)
        g.addCondition(GridCondition.create(0, cols[0], FilterOp.GE, "2")!!)
        g.footer.choose(0, Aggregate.SUM) // пересчёт без ожидания таймера
        assertEquals("Σ 5", g.footer.cellText(0))
    }

    @Test
    fun textColumnHasNoSum() {
        assertEquals(false, Aggregate.SUM.allowedFor(ColType.TEXT))
        assertEquals(true, Aggregate.MAX.allowedFor(ColType.TEXT))
    }
}

class GridGroupTest {
    private val cols = listOf(GridColumn("ST", Types.VARCHAR, 0, false), GridColumn("TP", Types.INTEGER, 0, false), GridColumn("N", Types.INTEGER, 0, false))

    private fun grid(): DataGrid {
        val g = DataGrid()
        val m = GridModel(cols)
        m.append(listOf(
            arrayOf("b", 1, 10), arrayOf("a", 2, 20), arrayOf("a", 1, 30), arrayOf(null, 1, 40), arrayOf("b", 1, 50), arrayOf("a", 1, 60),
        ))
        g.setModel(m)
        g.footer.isVisible = true
        return g
    }

    private fun column0(g: DataGrid) = (0 until g.table.rowCount).map { g.table.getValueAt(it, 0) }

    @Test
    fun groupsStartCollapsedAndExpand() {
        val g = grid()
        g.setGroups(listOf(0))
        assertEquals(3, g.table.rowCount) // null, a, b: только заголовки
        assertEquals(2, g.table.columnCount) // столбец группировки скрыт из таблицы
        val gm = g.table.model as GroupedModel
        assertEquals(listOf(1, 3, 2), (0 until 3).map { gm.group(it).count })
        gm.expandAll()
        assertEquals(9, g.table.rowCount)
        assertEquals(listOf(40, 20, 30, 60, 10, 50), (0 until 9).filter { !gm.isGroup(it) }.map { gm.getValueAt(it, 2) })
    }

    @Test
    fun nestedGroupsAndLeaving() {
        val g = grid()
        g.setGroups(listOf(0, 1))
        val gm = g.table.model as GroupedModel
        gm.expandAll()
        // null/1; a/1, a/2; b/1  → 3 группы верхнего уровня-нет: null, a, b + вложенные: 1, 1, 2, 1
        assertEquals(3 + 4 + 6, g.table.rowCount)
        g.setGroups(emptyList())
        assertEquals(6, g.table.rowCount)
        assertEquals(3, g.table.columnCount)
        assertEquals(listOf("b", "a", "a", null, "b", "a"), column0(g))
    }

    @Test
    fun filterAndFooterWorkOnGroups() {
        val g = grid()
        g.setGroups(listOf(0))
        g.addCondition(GridCondition.create(2, cols[2], FilterOp.GE, "30")!!)
        assertEquals(4, g.visibleCount)
        g.footer.choose(2, Aggregate.SUM)
        assertEquals("Σ 180", g.footer.cellText(2)) // 30+40+50+60, свёрнутые группы тоже входят
        g.clearFilter()
        assertEquals(6, g.visibleCount)
    }

    @Test
    fun groupSortInsideGroups() {
        val g = grid()
        g.setGroups(listOf(0))
        val gm = g.table.model as GroupedModel
        gm.sortKeys = listOf(RowSorter.SortKey(2, SortOrder.DESCENDING))
        gm.rebuild(); gm.expandAll()
        assertEquals(listOf(40, 60, 30, 20, 50, 10), (0 until gm.rowCount).filter { !gm.isGroup(it) }.map { gm.getValueAt(it, 2) })
    }

    @Test
    fun groupTotalsFollowFooterChoicesAndFilter() {
        val g = grid()
        g.setGroups(listOf(0))
        val gm = g.table.model as GroupedModel
        g.footer.choose(2, Aggregate.SUM)
        val f = GridFormat.current()
        val byLabel = (0 until gm.rowCount).associate { (gm.group(it).value as String?) to gm.groupTotal(gm.group(it), 2, Aggregate.SUM, f) }
        assertEquals(mapOf(null to "40", "a" to "110", "b" to "60"), byLabel)
        g.addCondition(GridCondition.create(2, cols[2], FilterOp.GE, "30")!!)
        assertEquals("90", gm.groupTotal((0 until gm.rowCount).map { gm.group(it) }.first { it.value == "a" }, 2, Aggregate.SUM, f))
        assertEquals(mapOf(2 to Aggregate.SUM), g.footer.selected)
    }
}

class GridCopyTest {
    private val cols = listOf(GridColumn("ST", Types.VARCHAR, 0, false), GridColumn("N", Types.INTEGER, 0, false), GridColumn("D", Types.DATE, 0, false))

    private fun grid(): DataGrid {
        val g = DataGrid()
        val m = GridModel(cols)
        m.append(listOf(arrayOf<Any?>("b", 2, null), arrayOf<Any?>("a", 1, java.sql.Date.valueOf("2026-10-14")), arrayOf<Any?>("a\tx", 3, null)))
        g.setModel(m)
        return g
    }

    @Test
    fun cellRowAndTableCopyFollowSortAndFilter() {
        val g = grid()
        g.table.rowSorter.sortKeys = listOf(RowSorter.SortKey(1, SortOrder.ASCENDING))
        assertEquals("1", g.cellCopyText(0, 1))
        assertEquals("", g.cellCopyText(1, 2)) // NULL копируется пустой строкой
        assertEquals("ST\tN\tD\na\t1\t2026-10-14\nb\t2\t\na x\t3\t", g.tableCopyText())
        g.addCondition(GridCondition.create(1, cols[1], FilterOp.GE, "2")!!)
        assertEquals("ST\tN\tD\nb\t2\t\na x\t3\t", g.tableCopyText())
    }

    @Test
    fun selectedRowsAndGroupRows() {
        val g = grid()
        g.table.setRowSelectionInterval(0, 1)
        assertEquals("b\t2\t\na\t1\t2026-10-14", g.selectedCopyText())
        g.setGroups(listOf(0))
        assertEquals(null, g.cellCopyText(0, 0)) // строка-заголовок группы
        // столбец группировки скрыт, группы идут по возрастанию значения, свёрнутые тоже копируются
        assertEquals("N\tD\n1\t2026-10-14\n3\t\n2\t", g.tableCopyText())
    }
}

class GridExportTest {
    private val cols = listOf(
        GridColumn("ID", Types.INTEGER, 0, true), GridColumn("NAME", Types.VARCHAR, 0, false), GridColumn("AMT", Types.NUMERIC, 2, false),
        GridColumn("D", Types.DATE, 0, false), GridColumn("TS", Types.TIMESTAMP, 0, false), GridColumn("OK", Types.BOOLEAN, 0, false),
    )
    private val rows = listOf(
        arrayOf<Any?>(1, "Ёж; \"x\"\nline", BigDecimal("1234.50"), java.sql.Date.valueOf("2026-10-14"), java.sql.Timestamp.valueOf("2026-10-14 13:35:37"), true),
        arrayOf<Any?>(2, null, null, null, null, false),
    )
    private val data = ExportData(cols, rows)
    private val formats = ExportFormats("dd.MM.yyyy HH:mm:ss", "dd.MM.yyyy", "HH:mm:ss", ',')

    @Test
    fun csvQuotesAndFormats() {
        val w = java.io.StringWriter()
        GridExport.csv(data, w, ';', true, formats)
        assertEquals("ID;NAME;AMT;D;TS;OK\r\n" +
            "1;\"Ёж; \"\"x\"\"\nline\";1234,50;14.10.2026;14.10.2026 13:35:37;TRUE\r\n2;;;;;FALSE\r\n", w.toString())
        val noHeader = java.io.StringWriter()
        GridExport.csv(data, noHeader, ',', false, ExportFormats("yyyy-MM-dd HH:mm", "yyyy-MM-dd", "HH:mm", '.'))
        assertEquals("1,\"Ёж; \"\"x\"\"\nline\",1234.50,2026-10-14,2026-10-14 13:35,TRUE\r\n2,,,,,FALSE\r\n", noHeader.toString())
    }

    @Test
    fun clipboardText() {
        val text = GridExport.text(data, GridExport.TextOptions(header = true, plainControl = true, quoteStrings = true), formats)
        assertEquals("ID\tNAME\tAMT\tD\tTS\tOK\n1\t\"Ёж; \"\"x\"\" line\"\t1234,50\t14.10.2026\t14.10.2026 13:35:37\tTRUE\n2\t\t\t\t\tFALSE", text)
    }

    @Test
    fun htmlEscapesAndAlignsNumbers() {
        val html = GridExport.html(ExportData(cols.take(2), listOf(arrayOf<Any?>(5, "a<b&c"))), true, formats)
        assertEquals(true, html.contains("<th>ID</th>") && html.contains("<td align=\"right\">5</td>") && html.contains("<td>a&lt;b&amp;c</td>"))
    }

    @Test
    fun jsonHasTypes() {
        val json = GridExport.json(data, pretty = false)
        assertEquals("[{\"ID\":1,\"NAME\":\"Ёж; \\\"x\\\"\\nline\",\"AMT\":1234.50,\"D\":\"2026-10-14\",\"TS\":\"2026-10-14T13:35:37\",\"OK\":true}," +
            "{\"ID\":2,\"NAME\":null,\"AMT\":null,\"D\":null,\"TS\":null,\"OK\":false}]", json)
    }

    @Test
    fun xlsxIsWellFormedWithTypedCells() {
        val out = java.io.ByteArrayOutputStream()
        GridExport.xlsx(data, out, header = true)
        val zip = java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(out.toByteArray()))
        val parts = HashMap<String, String>()
        generateSequence { zip.nextEntry }.forEach { parts[it.name] = String(zip.readAllBytes(), Charsets.UTF_8) }
        assertEquals(setOf("[Content_Types].xml", "_rels/.rels", "xl/workbook.xml", "xl/_rels/workbook.xml.rels", "xl/styles.xml", "xl/worksheets/sheet1.xml"), parts.keys)
        val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance()
        parts.values.forEach { factory.newDocumentBuilder().parse(java.io.ByteArrayInputStream(it.toByteArray())) } // каждый файл разбирается как XML
        val sheet = parts["xl/worksheets/sheet1.xml"]!!
        assertEquals(true, sheet.contains("<c r=\"A2\"><v>1</v></c>"))
        assertEquals(true, sheet.contains("<c r=\"C2\" s=\"5\"><v>1234.50</v></c>")) // число со стилем «0.00»
        assertEquals(true, sheet.contains("<c r=\"D2\" s=\"3\"><v>46309</v></c>")) // 14.10.2026 в числе дней от 30.12.1899
        assertEquals(true, sheet.contains("<c r=\"F2\" t=\"b\"><v>1</v></c>"))
        assertEquals(true, sheet.contains("<autoFilter ref=\"A1:F3\"/>"))
        assertEquals(false, sheet.contains("r=\"B3\"")) // NULL: ячейки нет
    }

    @Test
    fun exportScopesFollowSelectionFilterAndColumnOrder() {
        val g = DataGrid()
        val m = GridModel(cols.take(3))
        m.append(listOf(arrayOf<Any?>(3, "c", BigDecimal("3.00")), arrayOf<Any?>(1, "a", BigDecimal("1.00")), arrayOf<Any?>(2, "b", BigDecimal("2.00"))))
        g.setModel(m)
        g.table.rowSorter.sortKeys = listOf(RowSorter.SortKey(0, SortOrder.ASCENDING))
        g.table.setRowSelectionInterval(1, 2)
        assertEquals(2, g.selectedDataRowCount)
        assertEquals(listOf(2, 3), g.exportData(ExportScope.SELECTED).rows.map { it[0] })
        assertEquals(listOf(1, 2, 3), g.exportData(ExportScope.ALL).rows.map { it[0] })
        g.addCondition(GridCondition.create(0, cols[0], FilterOp.GE, "2")!!)
        assertEquals(listOf(2, 3), g.exportData(ExportScope.ALL).rows.map { it[0] })
        g.table.columnModel.moveColumn(0, 2) // порядок столбцов на экране попадает в выгрузку
        assertEquals(listOf("NAME", "AMT", "ID"), g.exportData(ExportScope.ALL).columns.map { it.label })
    }
}

class GridScriptTest {
    private val cols = listOf(
        GridColumn("ID", Types.INTEGER, 0, true), GridColumn("VALUE", Types.VARCHAR, 0, false), GridColumn("AMT", Types.NUMERIC, 2, false),
        GridColumn("D", Types.DATE, 0, false), GridColumn("TS", Types.TIMESTAMP, 0, false), GridColumn("B", Types.BLOB, 0, false),
    )
    private fun fields(vararg keys: Int) = cols.mapIndexed { i, c -> ScriptField(c, i, include = true, key = i in keys) }
    private val row = arrayOf<Any?>(7, "it's  \n", BigDecimal("12.50"), java.sql.Date.valueOf("2026-10-14"), java.sql.Timestamp.valueOf("2026-10-14 13:35:37"), Placeholder.BLOB)
    private val nullRow = arrayOf<Any?>(8, null, null, null, null, null)

    private fun script(o: ScriptOptions, f: List<ScriptField>, vararg rows: Array<Any?>): String =
        StringBuilder().also { GridScript.write(o, f, rows.toList(), it) }.toString()

    @Test
    fun insertQuotesReservedNamesAndEscapesStrings() {
        val o = ScriptOptions(name = "T", commitEvery = 0)
        assertEquals(
            "INSERT INTO T (ID, \"VALUE\", AMT, D, TS, B)\nVALUES (7, 'it''s  \n', 12.50, '2026-10-14', '2026-10-14 13:35:37', NULL);\n" +
                "INSERT INTO T (ID, \"VALUE\", AMT, D, TS, B)\nVALUES (8, NULL, NULL, NULL, NULL, NULL);\n",
            script(o, fields(), row, nullRow),
        )
    }

    @Test
    fun optionsTrimAnsiAndSetNames() {
        val o = ScriptOptions(name = "T", plainControl = true, trimStrings = true, ansiPrefix = true, dateFormat = "dd.MM.yyyy", commitEvery = 0, setNames = "WIN1251")
        val f = fields().filter { it.index in setOf(1, 3, 4) }.also { it.forEach { x -> x.include = true } }
        assertEquals(
            "SET NAMES WIN1251;\nINSERT INTO T (\"VALUE\", D, TS)\nVALUES ('it''s', DATE '14.10.2026', TIMESTAMP '2026-10-14 13:35:37');\n",
            script(o, f, row),
        )
    }

    @Test
    fun updateUsesWhereAndIsNullForKeys() {
        val f = fields(0, 1).also { it[0].include = false; it[1].include = false; it[3].include = false; it[4].include = false; it[5].include = false }
        val o = ScriptOptions(kind = ScriptKind.UPDATE, name = "T", commitEvery = 0)
        assertEquals("UPDATE T SET AMT = 12.50 WHERE ID = 7 AND \"VALUE\" = 'it''s  \n';\n", script(o, f, row))
        assertEquals("UPDATE T SET AMT = NULL WHERE ID = 8 AND \"VALUE\" IS NULL;\n", script(o, f, nullRow))
    }

    @Test
    fun updateOrInsertAndProcedure() {
        val f = fields(0).also { it.drop(2).forEach { x -> x.include = false } }
        assertEquals("UPDATE OR INSERT INTO T (ID, \"VALUE\")\nVALUES (8, NULL)\nMATCHING (ID);\n",
            script(ScriptOptions(kind = ScriptKind.UPDATE_OR_INSERT, name = "T", commitEvery = 0), f, nullRow))
        assertEquals("UPDATE OR INSERT INTO T (ID, \"VALUE\")\nVALUES (8, NULL);\n",
            script(ScriptOptions(kind = ScriptKind.UPDATE_OR_INSERT, name = "T", commitEvery = 0), fields().also { it.drop(2).forEach { x -> x.include = false } }, nullRow))
        assertEquals("EXECUTE PROCEDURE P (8, NULL);\n",
            script(ScriptOptions(kind = ScriptKind.EXECUTE_PROCEDURE, name = "P", commitEvery = 0), fields().also { it.drop(2).forEach { x -> x.include = false } }, nullRow))
    }

    @Test
    fun commitsAndBlocks() {
        val o = ScriptOptions(name = "T", commitEvery = 2)
        val f = fields().also { it.drop(1).forEach { x -> x.include = false } }
        val rows = (1..5).map { arrayOf<Any?>(it, null, null, null, null, null) }.toTypedArray()
        assertEquals("INSERT INTO T (ID)\nVALUES (1);\nINSERT INTO T (ID)\nVALUES (2);\nCOMMIT;\nINSERT INTO T (ID)\nVALUES (3);\nINSERT INTO T (ID)\nVALUES (4);\nCOMMIT;\nINSERT INTO T (ID)\nVALUES (5);\nCOMMIT;\n", script(o, f, *rows))
        o.executeBlock = true
        o.blockRows = 2; o.commitEvery = 1
        assertEquals("SET TERM ^ ;\nEXECUTE BLOCK AS\nBEGIN\n  INSERT INTO T (ID)\n  VALUES (1);\n  INSERT INTO T (ID)\n  VALUES (2);\nEND^\nCOMMIT^\n" +
            "EXECUTE BLOCK AS\nBEGIN\n  INSERT INTO T (ID)\n  VALUES (3);\n  INSERT INTO T (ID)\n  VALUES (4);\nEND^\nCOMMIT^\n" +
            "EXECUTE BLOCK AS\nBEGIN\n  INSERT INTO T (ID)\n  VALUES (5);\nEND^\nCOMMIT^\nSET TERM ; ^\n", script(o, f, *rows))
    }

    @Test
    fun validation() {
        val f = fields()
        assertEquals(t("script.err.name"), GridScript.validate(ScriptOptions(name = " "), f))
        assertEquals(t("script.err.noWhere"), GridScript.validate(ScriptOptions(kind = ScriptKind.UPDATE, name = "T"), f))
        assertEquals(null, GridScript.validate(ScriptOptions(kind = ScriptKind.UPDATE, name = "T"), fields(0)))
        assertEquals(t("script.err.noFields"), GridScript.validate(ScriptOptions(name = "T"), f.onEach { it.include = false }))
    }

    @Test
    fun fractionsOfSecondAreKeptInScripts() {
        val lit = GridScript.Literals(ScriptOptions())
        val col = GridColumn("TS", Types.TIMESTAMP, 0, false)
        assertEquals("'2026-10-14 13:35:07.123'", lit.of(col, java.sql.Timestamp.valueOf("2026-10-14 13:35:07.123")))
        assertEquals("'2026-10-14 13:35:07'", lit.of(col, java.sql.Timestamp.valueOf("2026-10-14 13:35:07")))
        assertEquals("'2026-10-14 13:35:07.1234'", lit.of(col, java.sql.Timestamp.valueOf("2026-10-14 13:35:07.1234")))
        assertEquals("TIME '09:05:03.5'", GridScript.Literals(ScriptOptions(ansiPrefix = true)).of(GridColumn("T", Types.TIME, 0, false), java.time.LocalTime.of(9, 5, 3, 500_000_000)))
        // шаблон с долями секунды (S) сам пишет их, повторно они не добавляются
        val own = GridScript.Literals(ScriptOptions(dateTimeFormat = "yyyy-MM-dd HH:mm:ss.SSS"))
        assertEquals("'2026-10-14 13:35:07.123'", own.of(col, java.sql.Timestamp.valueOf("2026-10-14 13:35:07.123")))
    }

    @Test
    fun hexBinaryAndIdentifierRules() {
        assertEquals("x'AB12'", GridScript.Literals(ScriptOptions()).of(GridColumn("O", Types.BINARY, 0, false), "0xAB12"))
        assertEquals("\"Mixed Case\"", GridScript.identifier("Mixed Case"))
        assertEquals("NAME_1", GridScript.identifier("NAME_1"))
    }
}

class ExportDialogsConstructTest {
    @Test
    fun dialogsConstructWithoutShowing() {
        if (java.awt.GraphicsEnvironment.isHeadless()) { println("EDC skipped: headless"); return }
        SettingsStore.load()
        var error: Throwable? = null
        javax.swing.SwingUtilities.invokeAndWait {
            try {
                val g = DataGrid()
                val m = GridModel(listOf(GridColumn("ID", Types.INTEGER, 0, true), GridColumn("N", Types.VARCHAR, 0, false)))
                m.append(listOf(arrayOf<Any?>(1, "a")))
                g.setModel(m)
                g.openScript = { }
                ExportDialog(g, g, "result").dispose()
                ScriptExportDialog(g, g).dispose()
            } catch (e: Throwable) { error = e }
        }
        error?.let { throw it }
    }
}

class GridSingleTableTest {
    private fun grid(vararg tables: String): DataGrid {
        val g = DataGrid()
        g.setModel(GridModel(tables.mapIndexed { i, t -> GridColumn("C$i", Types.INTEGER, 0, false, "", t) }))
        return g
    }

    @Test
    fun singleTableIgnoresComputedColumns() {
        assertEquals("MARKERS", grid("MARKERS", "MARKERS", "").singleTable)
        assertEquals(null, grid("MARKERS", "WM_TASKTYPE").singleTable)
        assertEquals(null, grid("", "").singleTable)
    }
}

class GridEditTest {
    private val cols = listOf(GridColumn("ID", Types.INTEGER, 0, true), GridColumn("NAME", Types.VARCHAR, 0, false))

    private fun grid(edits: MutableList<Triple<Int, Int, String>>): DataGrid {
        val g = DataGrid()
        val m = GridModel(cols)
        m.append(listOf(arrayOf<Any?>(3, "c"), arrayOf<Any?>(1, "a"), arrayOf<Any?>(2, "b")))
        m.editable = { it == 1 }
        m.onEdit = { r, c, text -> edits += Triple(r, c, text) }
        g.setModel(m)
        return g
    }

    @Test
    fun editReportsModelRowEvenWhenSortedOrGrouped() {
        val edits = ArrayList<Triple<Int, Int, String>>()
        val g = grid(edits)
        g.table.rowSorter.sortKeys = listOf(RowSorter.SortKey(0, SortOrder.ASCENDING))
        assertEquals(true, g.table.isCellEditable(0, 1))
        assertEquals(false, g.table.isCellEditable(0, 0))
        g.table.setValueAt("A!", 0, 1) // верхняя строка по сортировке: ID = 1, в модели она вторая
        assertEquals(listOf(Triple(1, 1, "A!")), edits)
        g.setGroups(listOf(0))
        val gm = g.table.model as GroupedModel
        gm.expandAll()
        assertEquals(false, g.table.isCellEditable(0, 0)) // строка группы
        val dataRow = (0 until gm.rowCount).first { !gm.isGroup(it) }
        g.table.setValueAt("G", dataRow, 0) // в таблице осталась только колонка NAME (ID скрыта группировкой)
        assertEquals(Triple(1, 1, "G"), edits.last())
    }

    @Test
    fun setValueUpdatesCellAndCurrentCellIsReported() {
        val g = grid(ArrayList())
        g.model.setValue(2, 1, "changed")
        assertEquals("changed", g.model.rows[2][1])
        g.table.setRowSelectionInterval(1, 1)
        g.table.columnModel.selectionModel.setSelectionInterval(1, 1)
        g.table.columnModel.selectionModel.anchorSelectionIndex = 1
        g.table.columnModel.selectionModel.leadSelectionIndex = 1
        assertEquals(1 to 1, g.currentCell())
    }

    @Test
    fun serverSortHandlerReplacesLocalSorting() {
        val g = DataGrid()
        var clicked: Int? = null
        g.serverSort = { clicked = it }
        g.setModel(GridModel(cols))
        assertEquals(false, (g.table.rowSorter as javax.swing.DefaultRowSorter<*, *>).isSortable(0))
        g.serverSortState = 1 to true
        assertEquals(null, clicked)
    }

    @Test
    fun stagedChangesAreShownDiscardedAndAccepted() {
        val g = grid(ArrayList())
        val m = g.model
        m.stage(1, 1, "A2")
        m.stage(1, 0, 10)
        assertEquals("A2", m.getValueAt(1, 1)) // показывается правка, исходное значение не тронуто
        assertEquals("a", m.rows[1][1])
        assertEquals(true, m.isChanged(1, 1))
        m.stage(1, 0, 1) // вернули исходное значение: это уже не правка
        assertEquals(false, m.isChanged(1, 0))
        assertEquals(1, m.changes.size)
        m.discardChanges()
        assertEquals("a", m.getValueAt(1, 1))
        m.stage(2, 1, null)
        m.acceptChanges()
        assertEquals(null, m.rows[2][1])
        assertEquals(0, m.changes.size)
    }
}

class FieldInputsTest {
    private fun col(base: String, length: Int? = null, precision: Int? = null, scale: Int? = null, sub: Int? = null) =
        ColumnInfo("C", 0, base, null, false, false, null, null, null, null, null, null, baseType = base, length = length, precision = precision, scale = scale, subType = sub)

    private fun type(input: ValueInput, s: String) {
        val field = input.component as javax.swing.JTextField
        field.text = ""
        for (ch in s) field.document.insertString(field.document.length, ch.toString(), null)
    }

    @Test
    fun numberFieldsRejectWrongCharactersAndNormalizeSeparator() {
        val int = valueInputFor(col("INTEGER"))
        type(int, "12a3-4"); assertEquals("1234", int.text) // буква и минус посередине не вводятся
        type(int, "-7"); assertEquals("-7", int.text)
        val money = valueInputFor(col("NUMERIC", precision = 9, scale = 2))
        type(money, "12,345"); assertEquals("12.34", money.text) // лишний знак после запятой не вводится, запятая становится точкой
        val limited = valueInputFor(col("NUMERIC", precision = 4, scale = 1))
        type(limited, "12345"); assertEquals("1234", limited.text) // не больше четырёх цифр
        val float = valueInputFor(col("DOUBLE PRECISION"))
        type(float, "1.5e-3"); assertEquals("1.5e-3", float.text)
    }

    @Test
    fun textFieldsKeepMaximumLength() {
        val text = valueInputFor(col("VARCHAR", length = 3))
        type(text, "abcdef"); assertEquals("abc", text.text)
        assertEquals(true, valueInputFor(col("BLOB", sub = 1)) is MemoInput)
        assertEquals(true, valueInputFor(col("BLOB", sub = 0)) is DisabledInput)
    }

    @Test
    fun datesAndTimesConvertToServerForm() {
        val date = valueInputFor(col("DATE"))
        date.text = "2026-10-14"
        assertEquals("2026-10-14", date.text)
        assertEquals("", DateInput(false).text) // пустое поле даёт пустое значение
        val d = DateInput(false)
        (d.component.getComponent(0) as javax.swing.JTextField).text = "14.10.2026"
        assertEquals("2026-10-14", d.text)
        val stamp = valueInputFor(col("TIMESTAMP"))
        stamp.text = "2026-08-16 12:30:12.098"
        assertEquals("2026-08-16 12:30:12.098", stamp.text)
        stamp.text = "2026-08-16 00:00:00.0"
        assertEquals("2026-08-16 00:00:00", stamp.text) // «.0» не переносится в поле
        assertEquals("09:05:00", normalizeTime("9:5"))
        assertEquals("13:35:07", normalizeTime("13:35:07"))
        val time = valueInputFor(col("TIME"))
        time.text = "9:05"
        assertEquals("09:05:00", time.text)
        assertEquals("", valueInputFor(col("TIMESTAMP")).text)
    }

    @Test
    fun booleanComboMapsToTrueFalseOrNothing() {
        val b = valueInputFor(col("BOOLEAN"))
        assertEquals("", b.text)
        b.text = "true"; assertEquals("true", b.text)
        b.text = "FALSE"; assertEquals("false", b.text)
        b.text = ""; assertEquals("", b.text)
    }

    @Test
    fun foreignKeyEditorStartsWithCurrentValueAndReturnsText() {
        val editor = ForeignKeyCellEditor(NumberInput(NumberInput.Kind.INTEGER), java.sql.Types.INTEGER) { current -> if (current == "7") "42" else null }
        val table = javax.swing.JTable(2, 1)
        editor.getTableCellEditorComponent(table, 7, true, 0, 0)
        assertEquals("7", editor.cellEditorValue)
        editor.getTableCellEditorComponent(table, null, true, 1, 0)
        assertEquals("", editor.cellEditorValue)
    }
}

class ForeignKeyEditorStartTest {
    private fun mouse(clicks: Int) = java.awt.event.MouseEvent(javax.swing.JPanel(), java.awt.event.MouseEvent.MOUSE_PRESSED, 0L, 0, 5, 5, clicks, false)

    @Test
    fun editingStartsFromDoubleClickOrKeyboardOnly() {
        val editor = ForeignKeyCellEditor(NumberInput(NumberInput.Kind.INTEGER), java.sql.Types.INTEGER) { null }
        assertEquals(false, editor.isCellEditable(mouse(1))) // одиночный щелчок только выбирает ячейку
        assertEquals(true, editor.isCellEditable(mouse(2)))
        assertEquals(true, editor.isCellEditable(java.awt.event.KeyEvent(javax.swing.JPanel(), java.awt.event.KeyEvent.KEY_PRESSED, 0L, 0, java.awt.event.KeyEvent.VK_ENTER, '\n')))
    }

    @Test
    fun pickerButtonIgnoresTheClickThatStartedEditing() {
        var opened = 0
        val editor = ForeignKeyCellEditor(NumberInput(NumberInput.Kind.INTEGER), java.sql.Types.INTEGER) { opened++; null }
        val panel = editor.getTableCellEditorComponent(javax.swing.JTable(1, 1), 1, true, 0, 0) as javax.swing.JPanel
        val button = panel.components.filterIsInstance<javax.swing.JButton>().single()
        editor.isCellEditable(mouse(2)) // правка началась от мыши
        button.doClick() // этот же щелчок, повторённый на кнопке
        assertEquals(0, opened)
        Thread.sleep(700)
        button.doClick() // настоящее нажатие позже
        assertEquals(1, opened)
    }
}

class InputCellEditorTest {
    @Test
    fun editorFiltersCharactersAndRefusesIncompleteValues() {
        val editor = InputCellEditor(NumberInput(NumberInput.Kind.INTEGER), java.sql.Types.INTEGER)
        val panel = editor.getTableCellEditorComponent(javax.swing.JTable(1, 1), 5, true, 0, 0) as javax.swing.JPanel
        val field = panel.components.filterIsInstance<javax.swing.JTextField>().single()
        assertEquals("5", editor.cellEditorValue)
        field.text = ""
        for (ch in "ab12") field.document.insertString(field.document.length, ch.toString(), null) // буквы не вводятся
        assertEquals("12", editor.cellEditorValue)
        field.text = "-" // одинокий минус не число: правка не принимается
        assertEquals(false, editor.stopCellEditing())
        field.text = "-3"
        assertEquals(true, editor.stopCellEditing())
        assertEquals("-3", editor.cellEditorValue)
    }

    @Test
    fun dateEditorGivesIsoAndBooleanEditorGivesWords() {
        val date = InputCellEditor(valueInputFor(ColumnInfo("D", 0, "DATE", null, false, false, null, null, null, null, null, null, baseType = "DATE"), compact = true), java.sql.Types.DATE)
        date.getTableCellEditorComponent(javax.swing.JTable(1, 1), java.sql.Date.valueOf("2026-10-14"), true, 0, 0)
        assertEquals("2026-10-14", date.cellEditorValue)
        val flag = InputCellEditor(BoolInput(), java.sql.Types.BOOLEAN)
        flag.getTableCellEditorComponent(javax.swing.JTable(1, 1), true, true, 0, 0)
        assertEquals("true", flag.cellEditorValue)
        flag.getTableCellEditorComponent(javax.swing.JTable(1, 1), null, true, 0, 0)
        assertEquals("", flag.cellEditorValue)
    }

    @Test
    fun dateTimeCellInputIsOneFieldWithShortcuts() {
        val input = valueInputFor(ColumnInfo("T", 0, "TIMESTAMP", null, false, false, null, null, null, null, null, null, baseType = "TIMESTAMP"), compact = true)
        input.text = "2026-08-16 12:30:12.098"
        assertEquals("2026-08-16 12:30:12.098", input.text)
        input.text = "2026-08-16 00:00:00.0"
        assertEquals("2026-08-16 00:00:00", input.text)
        val field = input.component.getComponent(0) as javax.swing.JTextField
        field.text = "14.10.2026" // только дата: полночь
        assertEquals("2026-10-14 00:00:00", input.text)
        field.text = "14.10.2026 9:05"
        assertEquals("2026-10-14 09:05:00", input.text)
        field.text = "14.10.2026 25:99" // недопустимое время возвращается как есть, разбор покажет ошибку
        assertEquals("14.10.2026 25:99", input.text)
        field.text = ""
        assertEquals("", input.text)
    }
}

class CellEditorSelectionTest {
    @Test
    fun editorStartsWithWholeTextSelectedAndCaretAtTheBeginning() {
        val editor = InputCellEditor(valueInputFor(ColumnInfo("T", 0, "TIMESTAMP", null, false, false, null, null, null, null, null, null, baseType = "TIMESTAMP"), compact = true), java.sql.Types.TIMESTAMP)
        val panel = editor.getTableCellEditorComponent(javax.swing.JTable(1, 1), java.sql.Timestamp.valueOf("2026-10-14 13:35:37"), true, 0, 0) as javax.swing.JPanel
        val field = (panel.getComponent(0) as javax.swing.JPanel).components.filterIsInstance<javax.swing.JTextField>().single()
        assertEquals("14.10.2026 13:35:37", field.text)
        assertEquals(0, field.caretPosition)
        assertEquals(field.text, field.selectedText)
    }
}

class ErrorTextTest {
    private val objects = listOf(
        CategoryData(Kind.TABLES, listOf("WM_TASKTYPE", "DOCUMENT")),
        CategoryData(Kind.PROCEDURES, listOf("GS1_128_FILL")),
        CategoryData(Kind.INDEXES, listOf("FK_DOCWARES")),
    )

    private fun linked(area: ObjectTextArea): List<String> {
        val found = ArrayList<String>()
        for (line in 0 until area.lineCount) {
            var token: org.fife.ui.rsyntaxtextarea.Token? = area.getTokenListForLine(line)
            while (token != null && token.isPaintable) {
                if (token.type == org.fife.ui.rsyntaxtextarea.Token.ANNOTATION) found += token.lexeme
                token = token.nextToken
            }
        }
        return found
    }

    @Test
    fun errorTextHighlightsDatabaseObjectsIncludingQuotedNames() {
        val area = ObjectTextArea({ objects }, { _, _ -> })
        area.setContent("Dynamic SQL Error\nTable unknown\nWM_TASKTYPE\nAt procedure 'GS1_128_FILL' line: 3, col: 5\nviolation of FOREIGN KEY constraint \"FK_DOCWARES\" on table \"DOCUMENT\"\ntable select unknown_name")
        // ключевые слова не окрашиваются, найдены имена объектов (в кавычках тоже), чужие слова нет
        assertEquals(listOf("WM_TASKTYPE", "'GS1_128_FILL'", "\"FK_DOCWARES\"", "\"DOCUMENT\""), linked(area))
    }

    @Test
    fun errorPanelShowsReplacesAndHides() {
        val panel = ErrorPanel({ objects }, { _, _ -> })
        assertEquals(false, panel.isVisible)
        panel.show("first")
        assertEquals("first", panel.shown)
        panel.show("second\nline")
        assertEquals("second\nline", panel.shown)
        panel.reset() // началось новое действие: текст стёрт, панель пока на месте
        assertEquals(true, panel.isVisible)
        assertEquals("", panel.shown)
        panel.show("third")
        panel.clear() // действие прошло без ошибки: панель закрыта
        assertEquals(false, panel.isVisible)
        assertEquals("", panel.shown)
    }
}

class GridKeepViewTest {
    private val cols = listOf(GridColumn("ST", Types.VARCHAR, 0, false), GridColumn("N", Types.INTEGER, 0, false))

    private fun model(vararg rows: Array<Any?>) = GridModel(cols).also { it.append(rows.toList()) }

    private fun grid(): DataGrid {
        val g = DataGrid()
        g.setModel(model(arrayOf("a", 1), arrayOf("b", 2), arrayOf("a", 3), arrayOf("c", 4)))
        g.footer.isVisible = true
        return g
    }

    @Test
    fun rereadDataKeepsGroupsExpandedStateFilterAndTotals() {
        val g = grid()
        g.setGroups(listOf(0))
        (g.table.model as GroupedModel).let { gm -> gm.toggle((0 until gm.rowCount).first { gm.group(it).value == "a" }) } // развёрнута только группа «a»
        g.addCondition(GridCondition.create(1, cols[1], FilterOp.GE, "2")!!)
        g.footer.choose(1, Aggregate.SUM)
        // данные тех же столбцов перечитаны (сортировка на сервере): вид остаётся
        g.setModel(model(arrayOf("c", 4), arrayOf("a", 3), arrayOf("b", 2), arrayOf("a", 1)), keepView = true)
        val gm = g.table.model as GroupedModel
        assertEquals(1, g.table.columnCount) // столбец группировки по-прежнему убран из таблицы
        assertEquals(3, g.visibleCount) // условие N >= 2 действует
        val a = (0 until gm.rowCount).first { gm.isGroup(it) && gm.group(it).value == "a" }
        assertEquals(true, gm.isExpanded(gm.group(a)))
        val b = (0 until gm.rowCount).first { gm.isGroup(it) && gm.group(it).value == "b" }
        assertEquals(false, gm.isExpanded(gm.group(b)))
        assertEquals("Σ 9", g.footer.cellText(1))
    }

    @Test
    fun otherColumnsOrNoKeepViewResetTheView() {
        val g = grid()
        g.setGroups(listOf(0))
        g.setModel(model(arrayOf("a", 1)), keepView = false)
        assertEquals("GridModel", g.table.model.javaClass.simpleName)
        g.setGroups(listOf(0))
        g.setModel(GridModel(listOf(GridColumn("OTHER", Types.INTEGER, 0, false), cols[1])), keepView = true)
        assertEquals("GridModel", g.table.model.javaClass.simpleName) // другие столбцы: прежняя группировка не подходит
    }

    @Test
    fun headerClickSortsInsideGroupsWithoutLosingThem() {
        com.formdev.flatlaf.FlatLightLaf.setup()
        val g = grid()
        val scroll = DataGrid::class.java.getDeclaredField("scroll").apply { isAccessible = true }.get(g) as javax.swing.JScrollPane
        val h = g.table.tableHeader
        scroll.setColumnHeaderView(h)
        g.setGroups(listOf(0))
        g.setBounds(0, 0, 600, 300)
        fun l(c: java.awt.Container) { c.doLayout(); c.components.forEach { if (it is java.awt.Container) l(it) } }; l(g)
        val x = h.getHeaderRect(0).x + 10
        fun ev(id: Int) = java.awt.event.MouseEvent(h, id, 0L, 0, x, 8, 1, false, java.awt.event.MouseEvent.BUTTON1)
        h.dispatchEvent(ev(java.awt.event.MouseEvent.MOUSE_PRESSED)); h.dispatchEvent(ev(java.awt.event.MouseEvent.MOUSE_RELEASED)); h.dispatchEvent(ev(java.awt.event.MouseEvent.MOUSE_CLICKED))
        val gm = g.table.model as GroupedModel
        assertEquals(1, g.table.columnCount)
        assertEquals(RowSorter.SortKey(1, SortOrder.ASCENDING), gm.sortKeys.single())
        assertEquals(3, (0 until gm.rowCount).count { gm.isGroup(it) })
    }
}
