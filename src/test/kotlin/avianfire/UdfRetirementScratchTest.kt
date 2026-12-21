package avianfire

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Построение скриптов отказа от rfunc на живой базе 2.5 (только чтение; те же переменные, что у `Fb25ScratchTest`). Скрипты в `build/udf-retire/`. */
class UdfRetirementScratchTest {
    @Test
    fun plansOnFirebird25() {
        val jar = System.getenv("AVF_FB25_JAR") ?: return println("UdfRetirementScratchTest skipped")
        val path = System.getenv("AVF_FB25_PATH") ?: return
        val dir = File(AppDirs.file("drivers").toString(), "fb25").apply { mkdirs() }
        File(jar).copyTo(File(dir, File(jar).name), overwrite = true)
        val db = Db(ConnectionProfile(port = (System.getenv("AVF_FB25_PORT") ?: "3050").toInt(), path = path, password = "masterkey", charset = "WIN1251", engine = "fb25"))
        val md = db.engine.metadata(db.connection)
        val out = File("build/udf-retire").apply { mkdirs() }
        for (name in listOf("IEQUAL", "STRLEN", "CIF", "TRIM", "DOW", "MD5SUM", "ADD_USER", "FLOATTOSTR", "B_PUT_SEGMENT", "IIF", "POWER", "BCCHECKDIGIT", "MD5INIT", "PADLEFT")) {
            val plan = UdfRetirement.plan(md, name, db.version)
            println("$name: ${plan.verdict} objects=${plan.objects.size} blocked=${plan.blocked.map { it.name }} others=${plan.others.map { it.typeName + " " + it.name }} calls=${plan.callsReplaced} drop=${plan.canDrop}")
            plan.script?.let { File(out, "$name.sql").writeText(it) }
            if (plan.verdict != RetireVerdict.READY) assertNotNull(UdfRetireDialog.message(plan))
        }
        assertEquals(RetireVerdict.NEEDS_NEWER_SERVER, UdfRetirement.plan(md, "MD5SUM", db.version).verdict)
        assertEquals(RetireVerdict.MANUAL, UdfRetirement.plan(md, "ADD_USER", db.version).verdict)
        assertTrue(UdfRetirement.plan(md, "IEQUAL", db.version).objects.isNotEmpty())
        // шаблон пользователя для функции без правила: ADD_USER (одна процедура зависит от неё)
        val custom = UdfRetirement.plan(md, "ADD_USER", db.version, template = "rfunc_add_user(:p1, :p3)")
        assertEquals(RetireVerdict.READY, custom.verdict)
        assertTrue(custom.meta.template == "rfunc_add_user(:p1, :p3)" && custom.meta.arity == 10)
        assertTrue(custom.script!!.contains("rfunc_add_user(") && custom.notes.containsKey("udf.note.custom"))
        File(out, "ADD_USER-custom.sql").writeText(custom.script!!)
        // проверка на значениях: выражение замены строится тем же правилом
        val strlen = UdfRetirement.plan(md, "STRLEN", db.version)
        assertEquals("char_length(coalesce('abc', ''))".replace("coalesce('abc', '')", "'abc'"), UdfRetirement.replacementExpression(strlen, "'abc'"))
        assertEquals("rfunc_add_user(1, 3)", UdfRetirement.replacementExpression(custom, "1, 2, 3, 4, 5, 6, 7, 8, 9, 10"))
        // шаблон из поля проверки (не из плана) и наше правило без шаблона
        assertEquals("rfunc_add_user(10, 1)", UdfRetirement.replacementExpression(strlen.let { UdfRetirement.plan(md, "ADD_USER", db.version) }, "1, 2, 3, 4, 5, 6, 7, 8, 9, 10", "rfunc_add_user(:p10, :p1)"))
        assertEquals(10, UdfRetirement.plan(md, "ADD_USER", db.version).meta.inputs.size)
        // без зависимых объектов функцию можно просто удалить, в том числе без правила
        val unused = UdfRetirement.plan(md, "IIF", db.version)
        assertEquals(RetireVerdict.READY, unused.verdict)
        assertTrue(unused.script!!.contains("DROP EXTERNAL FUNCTION IIF;"))
    }
}
