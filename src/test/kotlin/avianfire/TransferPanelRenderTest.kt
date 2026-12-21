package avianfire

import java.awt.BorderLayout
import java.awt.image.BufferedImage
import java.io.File
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlin.test.Test

/** Снимок панели очереди передач в PNG (`build/transfer-panel.png`) с задачами во всех состояниях. Запускается только с AVF_RENDER=1. */
class TransferPanelRenderTest {
    private fun job(id: Int, dir: TransferDirection, name: String, folder: Boolean, size: Long, state: TransferState, setup: TransferJob.() -> Unit = {}): TransferJob =
        TransferJob(id, dir, name, "/srv/$name", "/home", folder, size).also { it.setup(); it.state = state }

    @Test fun render() {
        if (System.getenv("AVF_RENDER") != "1") return
        I18n.init("ru")
        UiFont.install()
        com.formdev.flatlaf.FlatLightLaf.setup()
        val engine = TransferEngine({ error("нет") }, { ConflictAnswer(Resolution.CANCEL) })
        val now = System.currentTimeMillis()
        val running = job(1, TransferDirection.DOWN, "DBKURS-2026-12-07-11-30-hot.7z", false, 1_300_000_000L, TransferState.RUNNING) {
            doneBytes = 512_000_000L; startedAt = now - 40_000
            speed.add(now - 3000, 400_000_000L); speed.add(now, 512_000_000L)
        }
        val folder = job(2, TransferDirection.UP, "backup-2026", true, -1, TransferState.RUNNING) {
            counted = true; totalBytes = 5_000_000_000L; doneBytes = 1_400_000_000L; totalFiles = 3000; doneFiles = 120; current = "images/part-0121.bin"
            speed.add(now - 3000, 1_300_000_000L); speed.add(now, 1_400_000_000L)
        }
        val queued = job(3, TransferDirection.DOWN, "dump.sql", false, 22_000_000L, TransferState.QUEUED)
        val counting = job(4, TransferDirection.UP, "photos", true, -1, TransferState.COUNTING) { totalFiles = 1432 }
        val done = job(5, TransferDirection.DOWN, "report.pdf", false, 3_400_000L, TransferState.DONE) { totalBytes = 3_400_000L; startedAt = now - 5000; finishedAt = now }
        val interrupted = job(8, TransferDirection.DOWN, "DBKURS-2026-12-07-11-30-hot.7z", false, 325_500_000L, TransferState.FAILED) { totalBytes = 325_500_000L; doneBytes = 130_800_000L; interrupted = true; error = "Не удалось подключиться к SSH-серверу 10.0.12.1:22: Timed out after 20000 msec"; finishedAt = now }
        val failed = job(6, TransferDirection.UP, "logs", true, -1, TransferState.FAILED) { counted = true; totalBytes = 900_000L; totalFiles = 14; doneFiles = 13; failedFiles = 1; error = "Permission denied: /var/log/secure"; finishedAt = now }
        val waiting = job(7, TransferDirection.UP, "a.txt", false, 100, TransferState.RUNNING) { note = t("transfer.waiting") }
        for (j in listOf(interrupted, running, folder, queued, counting, done, failed, waiting)) engine.adopt(j)

        val panel = TransferPanel(engine)
        val frame = JFrame().apply {
            contentPane.layout = BorderLayout()
            contentPane.add(JLabel(" (панели файлов)", JLabel.CENTER).apply { preferredSize = java.awt.Dimension(900, 120) }, BorderLayout.CENTER)
            contentPane.add(panel, BorderLayout.SOUTH)
            setSize(900, 420); setLocation(-4000, 0); isVisible = true
        }
        SwingUtilities.invokeAndWait { panel.refresh() }
        Thread.sleep(300)
        val img = BufferedImage(900, 420, BufferedImage.TYPE_INT_RGB)
        SwingUtilities.invokeAndWait { frame.contentPane.validate(); frame.contentPane.paint(img.createGraphics()) }
        javax.imageio.ImageIO.write(img, "png", File("build/transfer-panel.png"))
        fun scrollers(c: java.awt.Container): List<javax.swing.JScrollPane> = c.components.flatMap { (if (it is javax.swing.JScrollPane) listOf(it) else emptyList()) + (if (it is java.awt.Container) scrollers(it) else emptyList()) }
        SwingUtilities.invokeAndWait { scrollers(panel).forEach { it.viewport.viewPosition = java.awt.Point(0, 1000) } }
        Thread.sleep(200)
        val img2 = BufferedImage(900, 420, BufferedImage.TYPE_INT_RGB)
        SwingUtilities.invokeAndWait { frame.contentPane.paint(img2.createGraphics()) }
        javax.imageio.ImageIO.write(img2, "png", File("build/transfer-panel2.png"))
        panel.dispose()
        frame.dispose()
    }
}
