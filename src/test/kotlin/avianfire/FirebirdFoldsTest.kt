package avianfire

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import kotlin.test.Test
import kotlin.test.assertEquals

class FirebirdFoldsTest {
    /** (первая строка, последняя скрытая строка, глубина) всех сворачиваемых областей, строки с нуля. */
    private fun folds(text: String): List<Triple<Int, Int, Int>> {
        System.setProperty("java.awt.headless", "true")
        val area = RSyntaxTextArea()
        area.text = text
        val out = ArrayList<Triple<Int, Int, Int>>()
        fun walk(f: org.fife.ui.rsyntaxtextarea.folding.Fold, depth: Int) {
            out += Triple(f.startLine, f.endLine, depth)
            for (i in 0 until f.childCount) walk(f.getChild(i), depth + 1)
        }
        FirebirdFolds.getFolds(area).forEach { walk(it, 0) }
        return out
    }

    @Test
    fun procedureFoldsParamsDeclarationsAndInnerBlocksButNotItsBody() {
        val text = """
            create procedure p (
                a integer,
                b integer
            )
            returns (
                x integer
            )
            as
            declare variable i integer;
            declare variable j integer;
            begin
                if (a = 1) then
                begin
                    x = 1;
                    x = 2;
                end
                suspend;
            end
        """.trimIndent() + "\n"
        assertEquals(
            listOf(Triple(0, 2, 0), Triple(4, 5, 0), Triple(7, 9, 0), Triple(12, 14, 0)),
            folds(text),
        )
    }

    @Test
    fun declarationsWithoutVariablesAndShortBlocksAreNotFolded() {
        assertEquals(emptyList(), folds("create procedure p as\nbegin\n  x = 1;\nend\n"))
        assertEquals(emptyList(), folds("begin\nend\nselect t.end, :end from t\n"))
    }

    @Test
    fun executeBlockAndLocalSubroutine() {
        val text = """
            execute block (
                a integer = ?
            )
            returns (r integer)
            as
            declare procedure s (n integer)
            as
            declare variable k integer;
            begin
                k = n;
                k = k + 1;
            end
            begin
                r = a;
            end
        """.trimIndent() + "\n"
        // параметры блока 0..1, объявления 4..11, внутри них объявления подпрограммы 6..7 и её тело 8..10
        assertEquals(listOf(Triple(0, 1, 0), Triple(4, 11, 0), Triple(6, 7, 1), Triple(8, 10, 1)), folds(text))
    }

    @Test
    fun caseFolds() {
        val text = "x = case\n when 1 then 2\n when 2 then 3\n end;\n"
        assertEquals(listOf(Triple(0, 2, 0)), folds(text))
    }

    @Test
    fun loopQueryFoldsUpToLineBeforeDo() {
        val text = """
            execute block
            as
            declare x integer;
            begin
                for select a
                    from t
                    into :x
                do
                begin
                    x = 1;
                    x = 2;
                end
            end
        """.trimIndent() + "\n"
        // объявления 1..2, запрос цикла 4..6, тело цикла 8..10 (внешний begin не сворачивается)
        assertEquals(listOf(Triple(1, 2, 0), Triple(4, 6, 0), Triple(8, 10, 0)), folds(text))
    }

    @Test
    fun multilineStatementsFoldFromSecondLineThroughSemicolon() {
        val text = """
            create trigger t for tab
            after insert or update or delete
            as
            begin
                select a
                    from t
                    into :x;
                update t set a = 1
                    where id = 2;
                delete from t where id = 1;
                insert into t (a)
                values (1);
                x = case when 1 = 1
                    then 2 end;
            end
        """.trimIndent() + "\n"
        // select 4..6 (три строки), update из двух строк и insert из двух строк не сворачиваются; заголовок триггера не оператор
        assertEquals(listOf(Triple(4, 6, 0)), folds(text))
    }

    @Test
    fun updateOrInsertFoldsInScripts() {
        val text = "update or insert into t (a, b)\nvalues (1, 2)\nmatching (a);\nselect 1\nfrom t;\n"
        assertEquals(listOf(Triple(0, 2, 0)), folds(text))
    }

    @Test
    fun commentsFold() {
        val text = """
            begin
                /* первая
                   вторая
                   третья */
                x = 1;
                -- a
                -- b
                -- c
                x = 2; -- хвост
                -- d
                -- e
                x = 3;
            end
        """.trimIndent() + "\n"
        // внешний голый begin 0..11 (не тело процедуры), блочный комментарий 1..3, серия `--` из трёх строк 5..7 (хвостовой комментарий и пара строк не в счёт)
        assertEquals(listOf(Triple(0, 11, 0), Triple(1, 3, 1), Triple(5, 7, 1)), folds(text))
    }
}
