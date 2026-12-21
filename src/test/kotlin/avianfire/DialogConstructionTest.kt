package avianfire

import java.awt.GraphicsEnvironment
import javax.swing.JFrame
import javax.swing.SwingUtilities
import kotlin.test.Test

/** Окна создаются без показа: ловит ошибки порядка инициализации и обращения к ненастроенным компонентам. */
class DialogConstructionTest {
    private fun onEdt(block: () -> Unit) {
        var error: Throwable? = null
        SwingUtilities.invokeAndWait { try { block() } catch (e: Throwable) { error = e } }
        error?.let { throw it }
    }

    @Test
    fun dialogsConstruct() {
        if (GraphicsEnvironment.isHeadless()) { println("DC skipped: headless"); return }
        SettingsStore.load()
        val data = FieldDialogData(
            listOf(DomainInfo("R_ID", "INTEGER", true, null, null, null, null, null, baseType = "INTEGER")),
            listOf("UTF8", "WIN1251"), mapOf("WIN1251" to listOf("PXW_CYRL")),
        )
        val existing = ColumnInfo("COL", 0, "VARCHAR(10)", null, false, false, null, null, null, null, "WIN1251", null, baseType = "VARCHAR", length = 10)
        onEdt {
            val frame = JFrame()
            SettingsDialog(frame).dispose()
            FieldDialog(frame, "T", data, null).dispose()
            FieldDialog(frame, "T", data, existing).dispose()
            FieldDialog(frame, "T", data, null, true, EditorLinks({ emptyList() }, { _, _ -> })).dispose()
            ScriptDialog.javaClass // объект создаётся без показа окна
            val form = TableCreateForm(data)
            kotlin.test.assertFailsWith<IllegalArgumentException> { form.script() }
            form.nameField.text = "NEW_TABLE"
            kotlin.test.assertEquals("CREATE TABLE NEW_TABLE (\n    ID INTEGER NOT NULL,\n    CONSTRAINT PK_NEW_TABLE_ID PRIMARY KEY (ID)\n);\n", form.script())
            val ready = RetirePlan("STRLEN", "rfunc", RetireVerdict.READY, FbVersion.V2_5, notes = mapOf("udf.note.nullDate" to 2), callsReplaced = 3, script = "-- test\nCOMMIT;\n")
            UdfRetireDialog.create(frame, ready).dispose()
            UdfRetireDialog.create(frame, RetirePlan("MD5SUM", "rfunc", RetireVerdict.NEEDS_NEWER_SERVER, FbVersion.V3_0, requiredVersion = FbVersion.V4_0)).dispose()
            UdfRetireDialog.create(frame, RetirePlan("MD5INIT", "rfunc", RetireVerdict.MANUAL, FbVersion.V5_0, manualKey = "udf.manual.md5ctx")).dispose()
            UdfRetireDialog.create(frame, RetirePlan("X", "ib_udf", RetireVerdict.NOT_RFUNC, FbVersion.V5_0, meta = PlanMeta(2, "X(INTEGER, CSTRING(10)) → INTEGER"))).dispose()
            ReplaceCallDialog.create(frame, ReplaceCallDialog.Target(Kind.PROCEDURES, "P_ONE", listOf("INTEGER", "VARCHAR(20)"), 3, 1), "", { _, _ -> }, {}).dispose()
            ReplaceCallDialog.create(frame, ReplaceCallDialog.Target(Kind.INTERNAL_FUNCTIONS, "F_ONE", emptyList(), 0, 0), "", { _, _ -> }, {}).dispose()
            frame.dispose()
        }
        println("DC ok")
    }
}
