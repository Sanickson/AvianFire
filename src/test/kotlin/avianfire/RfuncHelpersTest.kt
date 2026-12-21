package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RfuncHelpersTest {
    /** Все функции модуля rfunc, объявленные в рабочей базе (RDB$FUNCTIONS): пока они объявлены, перекрывают встроенные с теми же именами. */
    private val declared = ("ABS ADD_USER BCCHECKDIGIT BITAND BITNOT BITOR BITXOR B_LINE B_LINE_COUNT B_LONGLINE B_LONGSUBSTR B_MAX_SEGMENT B_NUMBER_SEGMENTS " +
        "B_PUT_SEGMENT B_STRCMP B_STRPOS B_SUBSTR B_TEXTPOS B_TOTAL_LENGTH C CALCEXPR CEIL CEQUAL CHR CIF CONVERTSYMBOLS CREATEGUID DATETODOUBLE DATETOSTR " +
        "DAYPERMONTH DAYSBETWEEN DELETE_USER DIF DIV DOUBLETODATE DOUBLETOTIME DOW DTEQUAL DTIF DZERO ENCODEDATE ENCODEDATETIME EXPRISVALID EXTRACTDATE " +
        "EXTRACTDAY EXTRACTHOUR EXTRACTMINUTE EXTRACTMONTH EXTRACTSECOND EXTRACTTIME EXTRACTYEAR FIRSTDAYMONTH FLOATTOSTR FLOOR GETBIT IEQUAL IIF INCDATE " +
        "INCDATETIME INTTOSTR ISLEAPYEAR LASTDAYMONTH LIBVERSION LONGC LONGCIF LONGCONVERTSYMBOLS LONGLTRIM LONGPADLEFT LONGPADRIGHT LONGREPEATTRIM " +
        "LONGRLATIN LONGRLOWER LONGRTRANSLIT LONGRTRIM LONGRUPPER LONGSTRREPEAT LONGSTRREPLACE LONGSTRSTUFF LONGSUBSTR LONGTRIM LONGWORDNUM LTRIM MAXDATE " +
        "MAXNUM MD5FINAL MD5INIT MD5SUM MD5UPDATE MINDATE MINNUM MOD MODIFY_USER MSGBOX NUMINWORDS ORD PADLEFT PADRIGHT POWER REPEATTRIM RIIF RLATIN RLOWER " +
        "ROUND RTRANSLIT RTRIM RUPPER SETBIT SIGN SOFTROUND STRCMP STRCOUNT STRLEN STRPOS STRREPEAT STRREPLACE STRSTUFF SUBSTR TIMETODOUBLE TRIM WEEK_DAY " +
        "WORDCOUNT WORDNUM Z").split(' ').toSet()

    private fun code(text: String): String = text
        .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), " ").replace(Regex("--[^\\n]*"), " ").replace(Regex("'(?:[^']|'')*'"), "''")

    @Test
    fun helpersDoNotCallFunctionsShadowedByRfunc() {
        val call = Regex("(?<![A-Za-z_0-9$.])([A-Za-z_][A-Za-z_0-9$]*)\\s*\\((?!\\s*(both|leading|trailing)\\b)", RegexOption.IGNORE_CASE)
        // «поздние» (RFUNC_ROUND, RFUNC_POWER) вызывают встроенные функции с именами UDF намеренно: скрипт создаёт их после DROP UDF
        for (name in RfuncHelpers.names - RfuncHelpers.late(RfuncHelpers.names)) for (m in call.findAll(code(RfuncHelpers.source(name)))) {
            val fn = m.groupValues[1].uppercase()
            assertTrue(fn !in declared, "$name вызывает $fn: пока UDF объявлена, она перекроет встроенную функцию")
        }
    }

    @Test
    fun everyRuleHelperExistsAndDependenciesComeFirst() {
        for (rule in RfuncRules.rules.values) for (h in rule.helpers) assertTrue(h in RfuncHelpers.names, "${rule.name} ссылается на отсутствующую функцию $h")
        val ddl = RfuncHelpers.ddlAll(listOf("RFUNC_FLOATTOSTR", "RFUNC_WORDNUM"))
        // значащие цифры числа это локальная подпрограмма FLOATTOSTR, а не отдельный объект базы
        assertTrue("PROCEDURE RFUNC_FPDIGITS" !in ddl && "DECLARE PROCEDURE FPDIGITS" in ddl)
        assertEquals(1, Regex("CREATE OR ALTER FUNCTION RFUNC_FLOATTOSTR").findAll(RfuncHelpers.ddlAll(listOf("RFUNC_FLOATTOSTR", "RFUNC_FLOATTOSTR"))).count())
        assertTrue(ddl.startsWith("SET TERM ^ ;"))
    }

    @Test
    fun versionRequirements() {
        assertEquals(FbVersion.V3_0, RfuncRules.rules.getValue("FLOATTOSTR").minVersion)
        assertEquals(FbVersion.V4_0, RfuncRules.rules.getValue("MD5SUM").minVersion)
        assertEquals(FbVersion.V3_0, RfuncRules.rules.getValue("STRLEN").minVersion) // рекомендация всегда хранимая функция; выражение это альтернатива для 2.5
    }
}
