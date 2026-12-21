package avianfire

import java.awt.event.KeyEvent
import javax.swing.SwingConstants
import javax.swing.text.JTextComponent
import javax.swing.text.NavigationFilter
import javax.swing.text.Position

/**
 * Текст с переводами строк `\r\n` лежит в редакторе как есть, и между `\r` и `\n` у курсора есть лишняя позиция: она выглядит
 * как конец строки, поэтому стрелка «Влево» (или «Вправо») на ней «ничего не делает». Фильтр не пускает курсор в эту щель:
 * стрелки перешагивают `\r\n` целиком, щелчок и «Вниз» ставят курсор перед `\r`, то есть в видимый конец строки.
 */
class CrlfNavigation(private val editor: JTextComponent) : NavigationFilter() {
    /** Позиция [pos] стоит между `\r` и `\n`. */
    private fun inGap(pos: Int): Boolean {
        val doc = editor.document
        return pos > 0 && pos < doc.length && doc.getText(pos - 1, 2) == "\r\n"
    }

    override fun setDot(fb: FilterBypass, dot: Int, bias: Position.Bias) = fb.setDot(if (inGap(dot)) dot - 1 else dot, bias)

    override fun moveDot(fb: FilterBypass, dot: Int, bias: Position.Bias) = fb.moveDot(if (inGap(dot)) dot - 1 else dot, bias)

    override fun getNextVisualPositionFrom(text: JTextComponent, pos: Int, bias: Position.Bias, direction: Int, biasRet: Array<Position.Bias>): Int {
        val next = super.getNextVisualPositionFrom(text, pos, bias, direction, biasRet)
        if (!inGap(next)) return next
        // вправо перешагиваем `\n`, в остальных направлениях встаём перед `\r`
        return if (direction == SwingConstants.EAST || direction == KeyEvent.VK_RIGHT) next + 1 else next - 1
    }

    companion object {
        fun install(editor: JTextComponent) {
            editor.navigationFilter = CrlfNavigation(editor)
        }
    }
}
