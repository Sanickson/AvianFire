package avianfire.debug

import avianfire.I18n
import avianfire.UiFont
import java.awt.image.BufferedImage
import java.io.File
import javax.swing.JFrame
import javax.swing.SwingUtilities
import kotlin.test.Test

/** Снимок поля запроса проверки плана (`AVF_RENDER=1`, `build/plan-sql-editor.png`). */
class PlanSqlEditorRenderTest {
    @Test
    fun render() {
        if (System.getenv("AVF_RENDER") != "1") return
        I18n.init("ru"); UiFont.install(); com.formdev.flatlaf.FlatLightLaf.setup()
        val sql = "select p.palletid, p.number, s.name, sum(tl.quantity)\n  from wareslot wl\n       left join wm_task_lot tl on tl.wlotid = wl.wlotid\n where wl.objid = :objid -- комментарий\n   and tl.lastdate < :dt\n group by p.palletid\nhaving RFUNC_ABS(sum(tl.quantity)) > 0.00001"
        lateinit var frame: JFrame
        SwingUtilities.invokeAndWait {
            frame = JFrame().apply { contentPane.add(org.fife.ui.rtextarea.RTextScrollPane(planSqlEditor(avianfire.EditorContext(objects = { listOf(avianfire.CategoryData(avianfire.Kind.TABLES, listOf("WARESLOT", "WM_TASK_LOT", "PALLET", "SITE"))) }), sql))); setSize(700, 220); setLocation(-4000, 0); isVisible = true }
        }
        Thread.sleep(300)
        val img = BufferedImage(700, 220, BufferedImage.TYPE_INT_RGB)
        SwingUtilities.invokeAndWait { frame.contentPane.validate(); frame.contentPane.paint(img.createGraphics()) }
        javax.imageio.ImageIO.write(img, "png", File("build/plan-sql-editor.png"))
        frame.dispose()
    }
}
