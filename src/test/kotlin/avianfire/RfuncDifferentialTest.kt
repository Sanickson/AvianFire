package avianfire

import java.io.File
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Сверка правил [RfuncRules] с самой библиотекой rfunc (только чтение: `select ... from rdb$database`). Для каждого набора аргументов
 * вызывается UDF на сервере 2.5 и выражение, которое строит [UdfRewriter] (на 2.5 и, если задан `AVF_RFUNC_FB5_PATH`, на Firebird 5).
 * Нужны `AVF_FB25_JAR` (jar Jaybird 5), `AVF_FB25_PATH` (база 2.5 с модулем rfunc), `AVF_FB25_PORT`; без них тест пропускается.
 *
 * Осторожно: UDF `MOD` и `DIV` с нулевым или NULL-делителем роняют весь сервер Firebird 2.5, поэтому такие значения здесь запрещены
 * ([assertSafe]), и тест останавливается при первой потере соединения.
 */
class RfuncDifferentialTest {
    private val ts = "cast('2024-03-15 10:20:30' as timestamp)"

    /** `ИМЯ | аргумент | аргумент ...`; NS, NI, ND, NT это типизированный NULL. Строки с `~` в начале это ожидаемые расхождения (документируются). */
    // ENCODEDATE и ENCODEDATETIME: UDF не проверяет день, месяц, минуты и секунды (31 февраля это 3 марта, день 0 это последний день прошлого месяца,
    // месяц 13 это январь, 60 минут это час), как и замена. Расхождение только у часа вне 0..23: UDF отвечает ошибкой «value exceeds the range for valid
    // timestamps» (проверено на 2.5.9 на 24, 25, -1 и 100), замена переходит на соседние сутки; в эталон такие вызовы не попадают (там только значения).
    private val vectors = """
        ABS | -1.5
        ABS | NI
        ABS | ND
        ABS | cast(-3 as integer)
        Z | NI
        Z | ND
        Z | 2.5
        C | NS
        C | 'x'
        C | ''
        LONGC | NS
        STRLEN | 'abc'
        STRLEN | ''
        STRLEN | NS
        STRLEN | 'привет'
        STRLEN | cast('ab  ' as char(4))
        STRPOS | 'b' | 'abc'
        STRPOS | 'x' | 'abc'
        STRPOS | '' | 'abc'
        STRPOS | NS | 'abc'
        STRPOS | 'b' | NS
        STRPOS | 'bc' | 'abcbc'
        STRPOS | 'B' | 'abc'
        STRPOS | cast('b' as varchar(5)) | 'abc'
        STRPOS | cast('' as varchar(5)) | 'abc'
        SUBSTR | 'abcdef' | 1 | 3
        SUBSTR | 'abcdef' | 2 | 100
        SUBSTR | 'abcdef' | 3 | 0
        SUBSTR | 'abcdef' | 7 | 2
        SUBSTR | 'abcdef' | 0 | 3
        SUBSTR | 'abcdef' | -2 | 2
        SUBSTR | 'abcdef' | -1 | 1
        SUBSTR | NS | 1 | 2
        SUBSTR | 'abc' | 1 | NI
        ~SUBSTR | 'abc' | NI | 2
        SUBSTR | 'привет' | 2 | 3
        SUBSTR | cast('abcdef' as varchar(10)) | cast(2 as integer) | cast(3 as integer)
        LONGSUBSTR | 'abcdef' | 2 | 3
        CHR | 65
        CHR | 200
        CHR | 10
        ORD | 'A'
        ORD | 'я'
        ORD | ''
        ORD | NS
        CIF | 1 | 'a' | 'b'
        CIF | 0 | 'a' | 'b'
        CIF | NI | 'a' | 'b'
        CIF | 1 | NS | 'b'
        CIF | 0 | 'a' | NS
        CIF | 2 | 'a' | 'b'
        CIF | 1 | 'yes' | ''
        CIF | 0 | 'yes' | ''
        CIF | 1 | '' | 'no'
        CIF | 0 | '' | 'no'
        CIF | 1 | 'it''s' | ''
        LONGCIF | 0 | 'yes' | ''
        CIF | -1 | 'a' | 'b'
        LONGCIF | 1 | 'a' | 'b'
        RIIF | 1 | 5 | 7
        RIIF | 0 | 5 | 7
        RIIF | NI | 5 | 7
        DIF | 1 | 5.5 | 7.5
        DIF | 0 | 5.5 | 7.5
        DIF | 1 | ND | 7.5
        DTIF | 1 | $ts | cast('2020-01-01' as timestamp)
        DTIF | 0 | $ts | cast('2020-01-01' as timestamp)
        DZERO | 6 | 3 | 99
        DZERO | 7 | 2 | 99
        FLOOR | 1.5
        FLOOR | -1.5
        FLOOR | ND
        CEIL | 1.5
        CEIL | -1.5
        CEIL | ND
        ROUND | 2.5 | 0
        ROUND | 3.5 | 0
        ROUND | -2.5 | 0
        ROUND | 1.005 | 2
        ROUND | 2.675 | 2
        ROUND | 1234.5 | -1
        ROUND | 1250 | -2
        ROUND | 0.5 | 0
        ROUND | ND | 0
        ROUND | cast(1.005 as double precision) | 2
        ROUND | cast(0.285 as double precision) | 2
        ROUND | cast(1.255 as double precision) | 2
        ROUND | 1.23456 | NI
        ROUND | 1.2345 | cast(2 as integer)
        ROUND | cast(2.5 as numeric(9,2)) | 0
        ROUND | cast(1234.565 as numeric(18,3)) | 2
        SIGN | -2.5
        SIGN | 0
        SIGN | ND
        MAXNUM | 1 | 2
        MAXNUM | ND | 2
        MINNUM | 1 | 2
        MINNUM | ND | 2
        MINNUM | ND | -2
        MOD | 7 | 3
        MOD | -7 | 3
        MOD | 7 | -3
        MOD | NI | 3
        DIV | 7 | 2
        DIV | -7 | 2
        DIV | NI | 2
        DIV | cast(7 as integer) | cast(2 as integer)
        BITAND | 12 | 10
        BITAND | NI | 10
        BITOR | 12 | 10
        BITXOR | 12 | 10
        BITNOT | 5
        GETBIT | 5 | 0
        GETBIT | 5 | 1
        GETBIT | 5 | 2
        GETBIT | 4 | 3
        IEQUAL | 3 | 3
        IEQUAL | 3 | 4
        IEQUAL | NI | 0
        CEQUAL | 'a' | 'a'
        CEQUAL | 'a' | 'A'
        CEQUAL | 'a' | 'a  '
        CEQUAL | NS | NS
        CEQUAL | NS | ''
        STRCMP | 'a' | 'b'
        STRCMP | 'b' | 'a'
        STRCMP | 'a' | 'a'
        STRCMP | 'abc' | 'abd'
        STRCMP | 'a' | 'B'
        TRIM | '  a b  '
        TRIM | '   '
        TRIM | NS
        LONGTRIM | '  a  '
        LTRIM | '  a  '
        LTRIM | NS
        RTRIM | '  a  '
        RTRIM | NS
        LONGLTRIM | '  a  '
        LONGRTRIM | '  a  '
        RUPPER | 'привет abc'
        RUPPER | NS
        RLOWER | 'ПРИВЕТ ABC'
        LONGRUPPER | 'привет'
        STRREPLACE | 'abcabc' | 'b' | 'XX'
        STRREPLACE | 'abcabc' | '' | 'XX'
        STRREPLACE | 'abcabc' | 'b' | ''
        STRREPLACE | NS | 'b' | 'X'
        STRREPLACE | 'abc' | NS | 'X'
        STRREPLACE | 'abc' | 'b' | NS
        STRSTUFF | 'abcdef' | 2 | 3 | 'XY'
        STRSTUFF | 'abcdef' | 1 | 1 | 'Z'
        STRSTUFF | 'abcdef' | 1 | 0 | 'Z'
        STRSTUFF | 'abcdef' | 7 | 1 | 'Z'
        STRSTUFF | 'abcdef' | 5 | 10 | 'Z'
        STRSTUFF | NS | 1 | 1 | 'Z'
        EXTRACTYEAR | $ts
        EXTRACTMONTH | $ts
        EXTRACTDAY | $ts
        EXTRACTHOUR | $ts
        EXTRACTMINUTE | $ts
        EXTRACTSECOND | $ts
        EXTRACTSECOND | cast('2024-03-15 10:20:30.5' as timestamp)
        EXTRACTDATE | $ts
        DOW | cast('2024-03-15' as timestamp)
        DOW | cast('2024-03-17' as timestamp)
        DOW | cast('2024-03-18' as timestamp)
        WEEK_DAY | cast('2024-03-17' as timestamp)
        WEEK_DAY | cast('2024-03-15' as timestamp)
        INCDATE | cast('2024-01-31' as timestamp) | 0 | 1 | 0
        INCDATE | $ts | 5 | 0 | 0
        INCDATE | $ts | -6 | 0 | 0
        INCDATE | cast('2024-02-29' as timestamp) | 0 | 0 | 1
        INCDATE | cast('2024-03-15' as timestamp) | 1 | 2 | 3
        INCDATE | cast('2024-03-15' as timestamp) | 0 | -6 | 0
        INCDATE | cast('2024-03-31' as timestamp) | 0 | -1 | 0
        INCDATE | $ts | 0 | 0 | 0
        INCDATETIME | $ts | 1 | 2 | 3 | 4 | 5 | 6
        INCDATETIME | $ts | 0 | 0 | 0 | 1 | 0 | 0
        INCDATETIME | $ts | 0 | 0 | 0 | 0 | 30 | 0
        INCDATETIME | $ts | 0 | 0 | 0 | 0 | 0 | 45
        DAYSBETWEEN | cast('2024-03-10' as timestamp) | cast('2024-03-15' as timestamp)
        DAYSBETWEEN | cast('2024-03-15' as timestamp) | cast('2024-03-10' as timestamp)
        DAYSBETWEEN | cast('2024-03-10 23:00' as timestamp) | cast('2024-03-11 01:00' as timestamp)
        DAYPERMONTH | 2 | 2024
        DAYPERMONTH | 2 | 2023
        DAYPERMONTH | 12 | 2023
        DAYPERMONTH | 1 | 1999
        DAYPERMONTH | cast(4 as integer) | cast(2024 as integer)
        ENCODEDATE | 15 | 3 | 2024
        ENCODEDATE | 1 | 1 | 2000
        ENCODEDATE | 29 | 2 | 2024
        ENCODEDATETIME | 15 | 3 | 2024 | 10 | 20 | 30
        ENCODEDATE | 31 | 2 | 2026
        ENCODEDATE | 30 | 2 | 2024
        ENCODEDATE | 0 | 1 | 2024
        ENCODEDATE | 1 | 0 | 2024
        ENCODEDATE | 1 | 13 | 2024
        ENCODEDATE | 32 | 1 | 2024
        ENCODEDATE | -1 | 1 | 2024
        ENCODEDATE | NI | 3 | 2024
        ENCODEDATE | 15 | 3 | 24
        ENCODEDATETIME | 1 | 1 | 2024 | 0 | 60 | 0
        ENCODEDATETIME | 1 | 1 | 2024 | 0 | 0 | 60
        ENCODEDATETIME | 31 | 2 | 2026 | 0 | 0 | 0
        ENCODEDATETIME | 15 | 3 | 2024 | NI | NI | NI
        ENCODEDATETIME | 15 | 3 | 2024 | 10 | 20 | -5
        MINDATE | $ts | cast('2020-01-01' as timestamp)
        MAXDATE | $ts | cast('2020-01-01' as timestamp)
        DTEQUAL | $ts | $ts
        DTEQUAL | $ts | cast('2024-03-16' as timestamp)
        EXTRACTYEAR | NT
        EXTRACTDATE | NT
        INCDATE | NT | 1 | 0 | 0
        MINDATE | NT | cast('2020-01-01' as timestamp)
        DTIF | 1 | NT | cast('2020-01-01' as timestamp)
        MD5SUM | 'abc'
        MD5SUM | 'привет'
        MD5SUM | ''
        MD5SUM | NS
        B_PUT_SEGMENT | 'abc'
        B_PUT_SEGMENT | NS
    """.trimIndent().lines().filter { it.isNotBlank() }

    /** Векторы для хранимых функций: сетки форматов, значений, дат и строк. Расхождения со знаком `~` документируются, но не проваливают тест. */
    private fun generated(): List<String> = buildList {
        val numbers = listOf("0", "1", "-1", "0.1", "0.5", "1.5", "2.5", "-2.5", "0.25", "0.05", "123.456", "1234.5678", "0.000123456", "123456789.123", "10000000000", "1000000000000000", "0.00001", "255.5", "0.3333333333333333", "-0.0004", "999999.5", "100", "99.99")
        val formats = listOf("%.15g", "%.0f", "%.3g", "%.3f", "%g", "%.4f", "%.2g", "%02.0f", "%e", "%E", "%.1e", "%.0e", "%G", "%.10g", "%.2f", "%.1f", "%8.2f", "%-8.2f|", "%+.1f", "% .1f", "%08.3f", "%#.0f", "%5.1f%%", "x=%.2f;", "%10.4e", "%.12g")
        // SUBSTR с вычисляемым началом (cast не литерал) идёт через RFUNC_SUBSTR: нулевое и отрицательное начало, отрицательная длина, края строки
        val subStrings = listOf("'abcdef'", "''", "'a'", "'привет'", "cast('ab  ' as char(4))", "NS")
        val subStarts = listOf("-10", "-7", "-6", "-3", "-2", "-1", "0", "1", "2", "5", "6", "7", "100", "NI")
        val subLengths = listOf("-100", "-3", "-2", "-1", "0", "1", "2", "3", "6", "100", "NI")
        for (str in subStrings) for (st in subStarts) for (ln in subLengths) add("SUBSTR | $str | " + (if (st == "NI") st else "cast($st as integer)") + " | $ln")
        add("LONGSUBSTR | 'abcdef' | cast(-2 as integer) | 2"); add("LONGSUBSTR | 'abcdef' | cast(0 as integer) | 3")
        // края INTEGER: у UDF окно переполняется (3 и 2147483647 дают пустую строку), RFUNC_SUBSTR считает в BIGINT
        for (v in listOf("3 | 2147483647", "-2147483647 | 2147483647", "2147483647 | 2", "-2147483648 | 2", "2 | -2147483647")) add("~SUBSTR | 'abcdef' | cast(${v.substringBefore(" | ")} as integer) | ${v.substringAfter(" | ")}")
        for (f in formats) for (n in numbers) add("FLOATTOSTR | cast($n as double precision) | '$f'")
        for (n in listOf("13", "255", "0", "7", "65536", "1")) for (f in listOf("%X", "%05X", "%x", "%#x", "%o", "%d", "%05d", "%5d", "%-5d|", "%+d", "%u", "%.3d")) add("FLOATTOSTR | $n | '$f'")
        for (n in listOf("13", "-7", "0", "123456", "42")) for (f in listOf("%d", "%05d", "%5d", "%-5d|", "%+d", "%x", "%X")) add("INTTOSTR | $n | '$f'")
        add("FLOATTOSTR | NI | '%.15g'")
        // двоичные «почти ничьи»: printf берёт точное значение (1.115 это 1.11499999...), мы округляем десятичную запись
        for (n in listOf("1.115", "2.675", "0.285", "1.005", "8.345", "1.255")) add("~FLOATTOSTR | cast($n as double precision) | '%.2f'")
        val stamps = listOf("2024-03-05 14:07:09.5", "2024-01-01 00:00:00", "2024-12-31 23:59:59", "2023-02-28 12:00:00", "2024-07-04 00:30:00", "2024-02-29 13:00:00", "2021-01-03 08:00:00", "1999-12-31 23:00:01", "2000-01-01 12:00:00")
        val dateFormats = listOf("%d.%m.%Y", "%d.%m.%y %H:%M:%S", "%X", "%x", "%c", "%B", "%b", "%A", "%a", "%p", "%I", "%j", "%w", "%U", "%W", "%%", "%d%m%y", " от %d.%m.%Y", "abc", "", "%y%m%d", "%H:%M", "%d.%m.%Y %X", "%Y-%m-%d %H:%M:%S", "%I:%M %p")
        for (st in stamps) for (f in dateFormats) add("DATETOSTR | cast('$st' as timestamp) | '$f'")
        val texts = listOf("a,b,c", ",a,,b,", "", "abc", ",,,", "a, b ,c", "a;b,c", "one two  three", "x")
        for (tx in texts) for (si in listOf("0", "1")) for (dl in listOf("','", "',;'", "' '", "''")) {
            add("WORDCOUNT | '$tx' | $dl | $si")
            for (i in 0..5) add("WORDNUM | '$tx' | $i | $dl | $si")
        }
        add("WORDCOUNT | NS | ',' | 0"); add("WORDNUM | NS | 1 | ',' | 0"); add("WORDNUM | 'a,b' | NI | ',' | 0"); add("WORDNUM | 'a,b' | 1 | NS | 0"); add("WORDCOUNT | 'a,b' | NS | 0"); add("WORDNUM | 'a,b' | -1 | ',' | 0")
        add("LONGWORDNUM | 'x;y;z' | 2 | ';' | 1"); add("LONGWORDNUM | 'x;;z' | 2 | ';' | 1"); add("LONGWORDNUM | 'x;;z' | 2 | ';' | 0")
        for (v in listOf("'ab' | 0", "'ab' | 1", "'ab' | 3", "'' | 3", "NS | 3", "'ab' | NI", "'0' | 5", "'xyz' | 2")) add("STRREPEAT | $v")
        for (v in listOf("'a' | 'banana'", "'an' | 'banana'", "'ana' | 'banana'", "'' | 'banana'", "'x' | 'banana'", "NS | 'banana'", "'a' | NS", "'A' | 'banana'", "'aa' | 'aaaa'", "' ' | 'a b c'")) add("STRCOUNT | $v")
        for (v in listOf("'1+2=3' | '123' | 'abc'", "'abc' | 'a' | 'xyz'", "'abc' | '' | 'x'", "'aXa' | 'a' | 'b'", "NS | 'a' | 'b'", "'abc' | 'aa' | 'xy'", "'abc' | 'ca' | '12'", "'?*x' | '?*' | '_%'", "'01234' | '01234' | '0NBCV'")) add("CONVERTSYMBOLS | $v")
        for (st in stamps + listOf("1858-11-17 00:00:00", "1899-12-30 00:00:00", "1990-06-15 00:00:00", "2024-03-05 18:30:00")) add("DATETODOUBLE | cast('$st' as timestamp)")
        for (v in listOf("45356.5", "0", "45356.99999", "60374.25", "100.125")) add("DOUBLETODATE | $v")
        for (v in listOf("0.75", "45356.5", "0.123456", "0.5", "10.9")) add("DOUBLETOTIME | $v")
        for (v in listOf("2 | 10", "2 | 0.5", "0 | 0", "10 | -2", "2.5 | 2", "1.1 | 3", "ND | 2", "2 | ND")) add("POWER | cast(${v.substringBefore(" | ")} as double precision) | cast(${v.substringAfter(" | ")} as double precision)".replace("cast(ND as double precision)", "ND"))
        for (v in listOf("0 | 0 | 1", "5 | 1 | 1", "5 | 0 | 0", "5 | 2 | 0", "0 | 3 | 1", "5 | 1 | 2", "5 | 1 | 0", "255 | 7 | 0", "5 | 0 | 1", "6 | 0 | 1", "NI | 1 | 1", "5 | 0 | 2", "4 | 0 | 2", "5 | 1 | -1", "5 | 1 | 3")) add("SETBIT | $v")
        for (fn in listOf("PADLEFT", "PADRIGHT", "LONGPADLEFT", "LONGPADRIGHT")) for (v in listOf("'ab' | 5 | '0'", "'abcdef' | 3 | '0'", "'ab' | 2 | '0'", "'' | 3 | 'x'", "'ab' | 0 | 'x'", "'привет' | 8 | '*'", "NS | 3 | 'x'", "'ab' | NI | 'x'")) add("$fn | $v")
        for (fn in listOf("REPEATTRIM", "LONGREPEATTRIM")) for (v in listOf("'1223' | '2'", "'aaabbb' | 'a'", "'a  b' | '  '", "'xyxyxy' | 'xy'", "'abc' | 'z'", "'' | 'a'", "'aaaa' | 'aa'", "'abab' | 'ab'", "'a--b---c' | '-'", "'aaaaa' | 'aa'", "'1122' | '12'", "'AAaa' | 'a'", "NS | 'a'", "'aabbaa' | 'ab'", "'--==--' | '-='", "'a,,b;;c' | ',;'", "'a,,b,,c' | ','", "'a        b' | ' '")) add("$fn | $v")
        val alphabet = "АБВГДЕЁЖЗИЙКЛМНОПРСТУФХЦЧШЩЪЫЬЭЮЯабвгдеёжзийклмнопрстуфхцчшщъыьэюя"
        for (fn in listOf("RLATIN", "RTRANSLIT")) {
            for (ch in alphabet) add("$fn | '$ch'")
            for (v in listOf("'Привет, Мир! 123'", "'abc XYZ'", "'Щёлково'", "''", "'ЖЖ'", "'жЖ'", "'ШЩ'", "'Ъь'", "NS", "'Съешь ещё этих мягких французских булок'")) add("$fn | $v")
        }
        add("LONGRLATIN | 'Привет'"); add("LONGRTRANSLIT | 'Привет'")
        for (d in listOf("2024-03-15 10:20:30", "2024-02-10 00:00:00", "2023-02-10 12:00:00", "2024-12-31 23:59:59", "2024-01-01 00:00:00", "1999-06-30 08:15:00", "2000-02-29 23:00:00")) for (fn in listOf("FIRSTDAYMONTH", "LASTDAYMONTH", "EXTRACTTIME", "TIMETODOUBLE")) add("$fn | cast('$d' as timestamp)")
        for (fn in listOf("FIRSTDAYMONTH", "LASTDAYMONTH", "EXTRACTTIME")) add("$fn | NT")
        add("TIMETODOUBLE | NT")
        for (y in listOf("2024", "2023", "1900", "2000", "2100", "1996", "1", "4", "2400", "NI")) add("ISLEAPYEAR | $y")
        for (v in listOf("'cd'", "'CD'", "'x'", "''", "'f'", "'abcdef'")) add("B_STRPOS | $v | cast('abcdef' as blob sub_type text)")
        add("B_STRPOS | 'cd' | cast(null as blob sub_type text)")
        val spoken = (0..130).toList() + (140..1000 step 10) + listOf(1001, 1002, 1005, 1011, 1012, 1021, 1022, 1100, 1101, 1234, 2000, 2001, 3000, 4000, 5000, 10000, 11000, 12000, 20000, 21000, 22000, 25000, 100000, 101000, 111000, 121000, 200000, 999999, 1000000, 1000001, 1002003, 2000000, 5000000, 11000000, 21000000, 101000000, 1000000000, 2000000000, 1234567, 987654321, 2147483647, -1, -5, -21, -1000)
        for (n in spoken) for (g in listOf("N", "M", "F", "P")) add("NUMINWORDS | $n | '$g'")
        for (g in listOf("'m'", "'X'", "''", "NS")) add("NUMINWORDS | 21 | $g")
        add("NUMINWORDS | NI | 'M'")
        val b = "cast('abcdef' as blob sub_type text)"
        val lines = "cast('l1'||ascii_char(10)||'l2'||ascii_char(13)||ascii_char(10)||'l3' as blob sub_type text)"
        for (v in listOf("1 | 3", "2 | 100", "0 | 3", "-2 | 2", "7 | 2", "3 | 0", "NI | 2")) { val mark = if (v.startsWith("NI")) "~" else ""; add("${mark}B_LONGSUBSTR | $b | $v"); add("${mark}B_SUBSTR | $b | $v") }
        add("B_LONGSUBSTR | cast(null as blob sub_type text) | 1 | 2"); add("B_LONGSUBSTR | cast('привет' as blob sub_type text) | 2 | 3")
        for (v in listOf(b, "cast('' as blob sub_type text)", "cast(null as blob sub_type text)", "cast('привет' as blob sub_type text)", lines)) add("B_TOTAL_LENGTH | $v")
        for (v in listOf("$b | $b", "$b | cast('abcdeg' as blob sub_type text)", "cast('b' as blob sub_type text) | $b", "cast(null as blob sub_type text) | cast(null as blob sub_type text)", "cast('' as blob sub_type text) | $b", "$b | cast('abcdef  ' as blob sub_type text)")) add("B_STRCMP | $v")
        for (v in listOf("'cd'", "'x'", "''", "'CD'", "'f'")) add("B_TEXTPOS | $v | $b")
        add("B_TEXTPOS | 'cd' | cast(null as blob sub_type text)")
        val nl = "ascii_char(10)"
        val lineSets = listOf(lines, b, "cast('' as blob sub_type text)", "cast(null as blob sub_type text)", "cast('a'||$nl as blob sub_type text)", "cast('a'||$nl||$nl||'b' as blob sub_type text)", "cast($nl as blob sub_type text)", "cast($nl||$nl as blob sub_type text)", "cast($nl||'x' as blob sub_type text)")
        for (v in lineSets) { add("B_LINE_COUNT | $v"); for (i in 0..4) add("B_LINE | $v | $i") }
        add("B_LONGLINE | $lines | 2")
    }

    private fun mac(s: String) = s.replace("NS", "cast(null as varchar(100))").replace("NI", "cast(null as integer)")
        .replace("ND", "cast(null as double precision)").replace("NT", "cast(null as timestamp)")

    private fun assertSafe(name: String, args: List<String>) {
        if (name in setOf("MOD", "DIV")) {
            val d = args[1].trim()
            check(d != "0" && d != "NI" && d != "NS" && d != "ND") { "UDF $name с делителем $d роняет сервер Firebird 2.5" }
        }
        check(name !in setOf("DZERO") || args[1].trim().let { it != "0" && it != "NI" && it != "ND" }) { "DZERO с нулевым делителем не проверялся: может уронить сервер" }
    }

    private fun query(db: Db, expr: String): String = try {
        db.connection.createStatement().use { st -> st.executeQuery("select $expr from rdb\$database").use { rs -> rs.next(); rs.getString(1) ?: "<NULL>" } }
    } catch (e: java.sql.SQLException) {
        if (db.connection.isClosed || e.sqlState?.startsWith("08") == true) error("потеряно соединение на: $expr")
        "ERR: " + (e.message?.lineSequence()?.firstOrNull { it.isNotBlank() } ?: "").take(90)
    }

    private fun same(a: String, b: String): Boolean {
        if (a == b) return true
        // Jaybird 5 и 6 по-разному печатают дробную часть времени: «...30.0» и «...30»
        fun norm(v: String) = v.replace(Regex("(\\d{2}:\\d{2}:\\d{2})\\.0+$"), "$1")
        if (norm(a) == norm(b)) return true
        // числа сравниваются по значению; пробелы по краям строки значимы и не отбрасываются
        if (a != a.trim() || b != b.trim()) return false
        return try {
            val x = BigDecimal(a)
            val y = BigDecimal(b)
            // 15 значащих цифр: 2.5 и 5.0 по-разному печатают DOUBLE
            x.compareTo(y) == 0 || (x.precision() >= 12 && y.precision() >= 12 && x.subtract(y).abs() <= x.abs().max(y.abs()).multiply(BigDecimal("1e-13")))
        } catch (_: NumberFormatException) { false }
    }

    @Test
    fun rulesMatchTheLibraryOnTheServer() {
        val jar = System.getenv("AVF_FB25_JAR") ?: return println("RfuncDifferentialTest skipped")
        val path = System.getenv("AVF_FB25_PATH") ?: return
        val dir = File(AppDirs.file("drivers").toString(), "fb25").apply { mkdirs() }
        File(jar).copyTo(File(dir, File(jar).name), overwrite = true)
        val old = Db(ConnectionProfile(port = (System.getenv("AVF_FB25_PORT") ?: "3050").toInt(), path = path, password = "masterkey", charset = "WIN1251", engine = "fb25"))
        val newPath = System.getenv("AVF_RFUNC_FB5_PATH")
        val new = newPath?.let { Db(ConnectionProfile(port = (System.getenv("AVF_RFUNC_FB5_PORT") ?: "3050").toInt(), path = it, password = "masterkey", charset = "WIN1251", engine = Engines.DEFAULT_ID)) }
        val report = ArrayList<String>()
        val bad = ArrayList<String>()
        var checked = 0
        val installed = new?.let { db -> RfuncHelpers.names.forEach { n -> db.connection.createStatement().use { st -> st.execute(RfuncHelpers.source(n)) } }; true } ?: false
        println("RfuncDifferentialTest: хранимые функции установлены: $installed")
        val golden = ArrayList<String>()
        for (line in vectors + generated()) {
            val expectedDeviation = line.trimStart().startsWith("~")
            val parts = line.trimStart().removePrefix("~").split(" | ").map { it.trim() }
            val name = parts[0]
            val args = parts.drop(1)
            assertSafe(name, args)
            val udf = "$name(${args.joinToString(", ") { mac(it) }})"
            val expected = query(old, udf)
            if (!expected.startsWith("ERR:") && !expectedDeviation) golden += "$udf\t$expected"
            fun candidate(version: FbVersion): Pair<String?, String?> {
                val r = UdfRewriter(RfuncRules.rules, version).rewrite(udf, setOf(name))
                // на 2.5 хранимых функций нет: SUBSTR с вычисляемым началом остаётся substring с предупреждением (известное расхождение)
                if ("udf.note.computedStart" in r.notes) return null to "известное расхождение, предупреждение udf.note.computedStart"
                // положительное начало на 2.5: вызов не переводится (RFUNC_SUBSTR там нет), на 3.0+ сверяется
                if (r.noteHits.any { it.key == "udf.note.substrSafe" }) return null to "на 2.5 не переводится, предупреждение udf.note.substrSafe"
                return if (r.problems.isEmpty() && r.changed) r.text to null else null to (r.problems.firstOrNull()?.reason ?: "не переведено")
            }
            val rule = RfuncRules.rules[name] ?: error("нет правила для $name")
            val targets = buildList {
                if (rule.minVersion <= FbVersion.V2_5) add("2.5" to (old to FbVersion.V2_5))
                if (new != null && rule.minVersion <= new.version) add("5.0" to (new to FbVersion.V5_0))
            }
            val cells = ArrayList<String>()
            for ((label, p) in targets) {
                val (db, version) = p
                val (expr, why) = candidate(version)
                if (expr == null) { cells += "$label: нет замены ($why)"; continue }
                val got = query(db, expr)
                checked++
                val ok = same(expected, got)
                cells += "$label: ${if (ok) "ok" else "РАСХОЖДЕНИЕ $got"}"
                if (!ok && !expectedDeviation) bad += "$udf => UDF=$expected, $label=$got   [$expr]"
            }
            report += "${if (expectedDeviation) "~" else " "} $udf => $expected | ${cells.joinToString(" | ")}"
        }
        File("build/rfunc-golden.tsv").writeText(golden.distinct().joinToString("\n") { it.replace("\r", "\\r").replace("\n", "\\n") }.let { it + "\n" })
        File("build/rfunc-differential.txt").apply { parentFile.mkdirs() }.writeText(report.joinToString("\n"))
        println("RfuncDifferentialTest: проверено $checked сравнений, расхождений ${bad.size}; отчёт build/rfunc-differential.txt")
        bad.forEach { println("  BAD $it") }
        assertTrue(bad.isEmpty(), "расхождения правил и UDF:\n" + bad.joinToString("\n"))
    }
}
