package avianfire

import java.awt.datatransfer.DataFlavor
import java.awt.dnd.DnDConstants
import java.awt.dnd.DropTarget
import java.awt.dnd.DropTargetDragEvent
import java.awt.dnd.DropTargetDropEvent
import java.awt.dnd.DropTargetEvent
import java.awt.dnd.DropTargetListener
import java.io.File
import javax.swing.JComponent
import javax.swing.SwingUtilities

/** Приём файлов, брошенных на компонент из проводника или Finder. */
object FileDrop {
    /**
     * Компонент принимает перетаскиваемые файлы; остальное (перенос текста в редакторе и т. п.) остаётся за прежним `DropTarget`
     * компонента, поэтому вызывать надо после того, как компонент получил свой `TransferHandler`.
     */
    fun install(c: JComponent, onFiles: (List<File>) -> Unit) {
        val old = c.dropTarget
        val listener = object : DropTargetListener {
            private fun files(e: DropTargetDragEvent) = e.isDataFlavorSupported(DataFlavor.javaFileListFlavor)
            override fun dragEnter(e: DropTargetDragEvent) { if (files(e)) e.acceptDrag(DnDConstants.ACTION_COPY) else old?.dragEnter(e) }
            override fun dragOver(e: DropTargetDragEvent) { if (files(e)) e.acceptDrag(DnDConstants.ACTION_COPY) else old?.dragOver(e) }
            override fun dropActionChanged(e: DropTargetDragEvent) { if (files(e)) e.acceptDrag(DnDConstants.ACTION_COPY) else old?.dropActionChanged(e) }
            override fun dragExit(e: DropTargetEvent) { old?.dragExit(e) }
            override fun drop(e: DropTargetDropEvent) {
                if (!e.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) { old?.drop(e) ?: e.rejectDrop(); return }
                e.acceptDrop(DnDConstants.ACTION_COPY)
                val list = try {
                    @Suppress("UNCHECKED_CAST")
                    (e.transferable.getTransferData(DataFlavor.javaFileListFlavor) as List<File>)
                } catch (ex: Exception) { e.dropComplete(false); return }
                e.dropComplete(true)
                // обработка после завершения броска: диалоги кодировки не должны блокировать систему перетаскивания
                SwingUtilities.invokeLater { onFiles(list) }
            }
        }
        c.dropTarget = DropTarget(c, DnDConstants.ACTION_COPY_OR_MOVE, listener, true)
    }
}
