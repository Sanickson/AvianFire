package avianfire

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import org.fife.ui.rtextarea.SearchContext
import org.fife.ui.rtextarea.SearchEngine
import kotlin.test.Test
import kotlin.test.assertEquals

class EditorUndoAndSearchTest {
    @Test fun undoAfterLoadKeepsText() {
        val area = RSyntaxTextArea(5, 20)
        area.text = "loaded"
        area.discardAllEdits()
        area.undoLastAction()
        assertEquals("loaded", area.text)
        area.append(" more")
        area.undoLastAction()
        assertEquals("loaded", area.text)
    }

    @Test fun searchAndReplace() {
        val area = RSyntaxTextArea(5, 20)
        area.text = "select Id, id2 from t where ID = 1"
        val ctx = SearchContext("id").apply { matchCase = false; wholeWord = true; searchWrap = true }
        assertEquals(true, SearchEngine.find(area, ctx).wasFound())
        assertEquals("Id", area.selectedText)
        ctx.replaceWith = "key"
        assertEquals(2, SearchEngine.replaceAll(area, ctx).count)
        assertEquals("select key, id2 from t where key = 1", area.text)
        val rx = SearchContext("k.y").apply { isRegularExpression = true; replaceWith = "X" }
        assertEquals(2, SearchEngine.replaceAll(area, rx).count)
    }
}
