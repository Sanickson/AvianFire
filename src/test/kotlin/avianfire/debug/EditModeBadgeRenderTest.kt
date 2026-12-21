package avianfire.debug

import avianfire.ConnectionProfile
import avianfire.DataGrid
import avianfire.Db
import avianfire.DbEntry
import avianfire.EditorHost
import avianfire.TableEditorTab
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Значок режима правки в строке инструментов «Данных»: PK у таблицы с ключом, $K у таблицы без ключа; снимок `build/edit-mode-*.png` с AVF_RENDER=1. */
class EditModeBadgeRenderTest {
    private fun field(target: Any, name: String): Any {
        val f = generateSequence<Class<*>>(target.javaClass) { it.superclass }.firstNotNullOf { c -> c.declaredFields.firstOrNull { it.name == name } }
        f.isAccessible = true
        return f.get(target)
    }

    @Test
    fun badgeShowsEditMode() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("EditModeBadgeRenderTest skipped: no AVF_SCRATCH_URL")
        avianfire.I18n.init("ru")
        avianfire.UiFont.install()
        com.formdev.flatlaf.FlatLightLaf.setup()
        val setup = ScratchDb.connect()!!
        setup.autoCommit = true
        for (t in listOf("EM_PK", "EM_NK")) runCatching { setup.createStatement().use { it.execute("drop table $t") } }
        setup.createStatement().use {
            it.execute("create table EM_PK (ID integer not null primary key, NAME varchar(20))")
            it.execute("create table EM_NK (A integer, B varchar(20))")
            it.execute("insert into EM_PK values (1, 'one')"); it.execute("insert into EM_NK values (1, 'a')")
        }
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        val entry = DbEntry("scratch", path = path, charset = "WIN1251")
        var query: avianfire.SqlTab? = null
        val db = Db(ConnectionProfile(path = path, user = System.getenv("AVF_SCRATCH_USER") ?: "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
        try {
            val host = EditorHost(
                entry = entry, dbProvider = { db }, objectsProvider = { null }, hint = {}, openObject = { _, _ -> }, openSql = {}, openDebugger = { _, _ -> },
                openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
            )
            for ((table, expectDbKey) in listOf("EM_PK" to false, "EM_NK" to true)) {
                var tab: TableEditorTab? = null
                SwingUtilities.invokeAndWait { tab = TableEditorTab(host, table, false) }
                @Suppress("UNCHECKED_CAST")
                val data = (field(tab!!, "sections") as List<Any>).first { it.javaClass.simpleName == "DataSection" }
                SwingUtilities.invokeAndWait { (data as avianfire.Section).ensureLoaded() }
                val grid = field(data, "grid") as DataGrid
                val end = System.currentTimeMillis() + 15_000
                while (System.currentTimeMillis() < end && grid.rowEditor?.ready != true) Thread.sleep(100)
                assertTrue(grid.rowEditor?.ready == true)
                val badge = field(grid, "modeBadge") as javax.swing.JLabel
                SwingUtilities.invokeAndWait {
                    assertTrue(badge.isVisible)
                    assertEquals(if (expectDbKey) "DBKEY" else "PK", field(badge, "mode").toString())
                    assertEquals(avianfire.t(if (expectDbKey) "data.mode.dbkey" else "data.mode.pk"), badge.toolTipText)
                }
                if (System.getenv("AVF_RENDER") == "1") {
                    SwingUtilities.invokeAndWait {
                        grid.setSize(700, 120); grid.doLayout()
                        fun layoutAll(c: java.awt.Component) { if (c is java.awt.Container) { c.doLayout(); c.components.forEach { layoutAll(it) } } }
                        layoutAll(grid)
                        val img = BufferedImage(700, 120, BufferedImage.TYPE_INT_RGB)
                        val g = img.createGraphics(); grid.paint(g); g.dispose()
                        File("build").mkdirs(); ImageIO.write(img, "png", File("build/edit-mode-${table.lowercase()}.png"))
                    }
                }
                SwingUtilities.invokeAndWait { tab.dispose() }
            }

            // результат SQL-запроса из одной таблицы, но без ключа: серый значок с причиной в подсказке
            SwingUtilities.invokeAndWait { query = avianfire.QueryTab(DbEntry("scratch"), { db }, { null }, { _, _ -> }, { }) }
            val q = query
            val qg = field(q!!, "dataGrid") as DataGrid
            val badge = field(qg, "modeBadge") as javax.swing.JLabel
            for ((sql, mode, reasonKey) in listOf(
                Triple("select NAME from EM_PK", "NONE", "data.mode.none.cols"),
                Triple("select * from EM_NK", "NONE", "data.mode.none.nokey"),
                Triple("select * from EM_PK", "PK", null),
            )) {
                SwingUtilities.invokeAndWait { q.editor.text = sql; q.run() }
                val end = System.currentTimeMillis() + 15_000
                val expectedTip = reasonKey?.let { avianfire.t(it, "").substringBefore("(").trim().take(20) }
                // ждём именно результат этого запроса: прежний тоже мог быть серым, но с другой причиной
                while (System.currentTimeMillis() < end && !(qg.model.rowCount == 1 && badge.isVisible && field(badge, "mode").toString() == mode &&
                        (expectedTip == null || badge.toolTipText?.startsWith(expectedTip) == true) && (expectedTip != null || badge.toolTipText == avianfire.t("data.mode.pk")))) Thread.sleep(100)
                SwingUtilities.invokeAndWait {
                    assertTrue(badge.isVisible, sql)
                    assertEquals(mode, field(badge, "mode").toString(), sql)
                    if (reasonKey != null) assertTrue(badge.toolTipText.startsWith(avianfire.t(reasonKey, "").substringBefore("(").trim().take(20)), badge.toolTipText)
                    if (System.getenv("AVF_RENDER") == "1" && mode == "NONE" && reasonKey == "data.mode.none.nokey") {
                        qg.setSize(700, 120)
                        fun layoutAll(c: java.awt.Component) { if (c is java.awt.Container) { c.doLayout(); c.components.forEach { layoutAll(it) } } }
                        layoutAll(qg)
                        val img = BufferedImage(700, 120, BufferedImage.TYPE_INT_RGB)
                        val g = img.createGraphics(); qg.paint(g); g.dispose()
                        ImageIO.write(img, "png", File("build/edit-mode-none.png"))
                    }
                }
            }
        } finally {
            query?.let { qt -> runCatching { SwingUtilities.invokeAndWait { qt.dispose() } } }
            for (t in listOf("EM_PK", "EM_NK")) runCatching { setup.createStatement().use { it.execute("drop table $t") } }
            db.close()
        }
    }
}
