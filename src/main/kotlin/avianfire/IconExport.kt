package avianfire

import java.io.File
import javax.imageio.ImageIO

/** Служебная точка входа для сборки (`gradlew packageApp`): рисует значок приложения в PNG разных размеров в папку из аргумента. */
object IconExport {
    @JvmStatic
    fun main(args: Array<String>) {
        System.setProperty("java.awt.headless", "true")
        val dir = File(args[0]).apply { mkdirs() }
        for (size in listOf(16, 32, 48, 64, 128, 256, 512, 1024)) ImageIO.write(AppIcon.render(size), "png", File(dir, "icon_$size.png"))
        writeIco(File(dir, "icon.ico"), listOf(16, 32, 48, 64, 128, 256).map { File(dir, "icon_$it.png") to it })
    }

    /** `.ico` для Windows: заголовок, таблица записей и PNG-изображения как есть (так принимают Windows Vista и новее). */
    private fun writeIco(file: File, images: List<Pair<File, Int>>) {
        val data = images.map { it.first.readBytes() }
        val out = java.io.ByteArrayOutputStream()
        fun le16(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF) }
        fun le32(v: Int) { le16(v and 0xFFFF); le16((v shr 16) and 0xFFFF) }
        le16(0); le16(1); le16(images.size)
        var offset = 6 + 16 * images.size
        images.forEachIndexed { i, (_, size) ->
            out.write(if (size >= 256) 0 else size); out.write(if (size >= 256) 0 else size) // ширина и высота, 0 означает 256
            out.write(0); out.write(0); le16(1); le16(32); le32(data[i].size); le32(offset)
            offset += data[i].size
        }
        data.forEach { out.write(it) }
        file.writeBytes(out.toByteArray())
    }
}
