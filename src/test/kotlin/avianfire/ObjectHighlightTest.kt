package avianfire

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import org.fife.ui.rsyntaxtextarea.Token
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals

class ObjectHighlightTest {
    private fun linked(text: String, objects: List<CategoryData>): List<String> {
        var result = emptyList<String>()
        SwingUtilities.invokeAndWait {
            SettingsStore.load()
            val area = RSyntaxTextArea()
            FirebirdSyntax.install(area)
            EditorEnhancements.install(area, { objects }, { _, _ -> })
            area.text = text
            val words = ArrayList<String>()
            var token: Token? = area.getTokenListForLine(0)
            while (token != null && token.isPaintable) {
                if (token.type == Token.ANNOTATION) words += token.lexeme
                token = token.nextToken
            }
            result = words
        }
        return result
    }

    @Test
    fun triggersIndexesAndOtherObjectsAreHighlighted() {
        if (java.awt.GraphicsEnvironment.isHeadless()) return
        val objects = listOf(
            CategoryData(Kind.TABLES, listOf("ORDERS")),
            CategoryData(Kind.TRIGGERS, listOf("ORDERS_BI")),
            CategoryData(Kind.INDEXES, listOf("IDX_QTY")),
        )
        assertEquals(listOf("ORDERS", "orders_bi", "IDX_QTY"), linked("select ORDERS, orders_bi, IDX_QTY, other from x", objects))
    }
}
