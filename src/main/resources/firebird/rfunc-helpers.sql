-- Хранимые функции Firebird 3.0+ вместо функций библиотеки rfunc, у которых нет встроенного аналога.
-- Формат: строка `-- @helper ИМЯ [requires ИМЯ, ИМЯ]`, дальше текст `CREATE OR ALTER ...` до следующей такой строки (без SET TERM).
-- Правила: не вызывать функции, имена которых совпадают с именами UDF rfunc (ABS, FLOOR, CEIL, MOD, POWER, ROUND, SIGN, TRIM(x)):
-- пока UDF объявлена, она перекрывает встроенную функцию, и хранимая функция получила бы зависимость от неё.
-- Поведение сверено с самой библиотекой на сервере 2.5 (тест RfuncHelpersTest, эталон src/test/resources/rfunc-golden.tsv).
-- Не использовать возможности новее Firebird 3.0 (DECFLOAT, INT128, HEX_ENCODE и т. п.).

-- @helper RFUNC_FLOATTOSTR
CREATE OR ALTER FUNCTION RFUNC_FLOATTOSTR (A DOUBLE PRECISION, FMT VARCHAR(255))
RETURNS VARCHAR(255)
AS
    DECLARE VARIABLE I INTEGER;
    DECLARE VARIABLE L INTEGER;
    DECLARE VARIABLE C CHAR(1);
    DECLARE VARIABLE RES VARCHAR(255) = '';
    DECLARE VARIABLE X DOUBLE PRECISION;
    DECLARE VARIABLE AX DOUBLE PRECISION;
    DECLARE VARIABLE NEG SMALLINT;
    DECLARE VARIABLE FMINUS SMALLINT;
    DECLARE VARIABLE FPLUS SMALLINT;
    DECLARE VARIABLE FSPACE SMALLINT;
    DECLARE VARIABLE FHASH SMALLINT;
    DECLARE VARIABLE FZERO SMALLINT;
    DECLARE VARIABLE W INTEGER;
    DECLARE VARIABLE P INTEGER;
    DECLARE VARIABLE T CHAR(1);
    DECLARE VARIABLE BODY VARCHAR(255);
    DECLARE VARIABLE SGN VARCHAR(3);
    DECLARE VARIABLE PFX VARCHAR(3);
    DECLARE VARIABLE M BIGINT;
    DECLARE VARIABLE E INTEGER;
    DECLARE VARIABLE S VARCHAR(40);
    DECLARE VARIABLE INTPART VARCHAR(255);
    DECLARE VARIABLE FRAC VARCHAR(255);
    DECLARE VARIABLE K INTEGER;
    DECLARE VARIABLE N INTEGER;
    DECLARE VARIABLE PAD INTEGER;
    DECLARE VARIABLE V BIGINT;
    DECLARE VARIABLE SCALE DOUBLE PRECISION;
    DECLARE VARIABLE B DOUBLE PRECISION;
    DECLARE VARIABLE EXPSTR VARCHAR(8);
    /* значащие цифры числа нужны только этой функции, поэтому это её локальная подпрограмма */
    DECLARE PROCEDURE FPDIGITS (X DOUBLE PRECISION, ND INTEGER)
    RETURNS (M BIGINT, E INTEGER)
    AS
        DECLARE VARIABLE AX DOUBLE PRECISION;
        DECLARE VARIABLE V DOUBLE PRECISION;
        DECLARE VARIABLE P DOUBLE PRECISION;
        DECLARE VARIABLE B DOUBLE PRECISION;
        DECLARE VARIABLE K INTEGER;
        DECLARE VARIABLE N INTEGER;
        DECLARE VARIABLE LO DOUBLE PRECISION;
        DECLARE VARIABLE HI DOUBLE PRECISION;
        DECLARE VARIABLE TRIES SMALLINT = 0;
    BEGIN
        /* M: ND значащих десятичных цифр числа |X| с округлением «половина от нуля» (целое, ND цифр), E: десятичный порядок первой цифры */
        IF (ND IS NULL OR ND < 1) THEN ND = 1;
        IF (ND > 17) THEN ND = 17;
        AX = CASE WHEN X IS NULL THEN 0 WHEN X < 0 THEN -X ELSE X END;
        IF (AX = 0) THEN
        BEGIN
            M = 0;
            E = 0;
            EXIT;
        END
        HI = 1;
        LO = 1;
        N = 1;
        WHILE (N <= ND) DO
        BEGIN
            HI = HI * 10;
            IF (N < ND) THEN LO = LO * 10;
            N = N + 1;
        END
        E = CAST(LOG10(AX) AS INTEGER);
        IF (CAST(E AS DOUBLE PRECISION) > LOG10(AX)) THEN E = E - 1;
        WHILE (TRIES < 4) DO
        BEGIN
            TRIES = TRIES + 1;
            K = ND - 1 - E;
            N = CASE WHEN K < 0 THEN -K ELSE K END;
            P = 1;
            B = 10;
            WHILE (N > 0) DO
            BEGIN
                IF (BIN_AND(N, 1) = 1) THEN P = P * B;
                B = B * B;
                N = BIN_SHR(N, 1);
            END
            IF (K >= 0) THEN V = AX * P; ELSE V = AX / P;
            M = CAST(V AS BIGINT);
            IF (M >= HI) THEN E = E + 1;
            ELSE IF (M < LO) THEN E = E - 1;
            ELSE TRIES = 99;
        END
    END
BEGIN
    IF (FMT IS NULL) THEN RETURN '';
    X = COALESCE(A, 0);
    L = CHAR_LENGTH(FMT);
    I = 1;
    WHILE (I <= L) DO
    BEGIN
        C = SUBSTRING(FMT FROM I FOR 1);
        I = I + 1;
        IF (C <> '%') THEN
        BEGIN
            RES = RES || C;
        END
        ELSE IF (I > L) THEN
        BEGIN
            RES = RES;
        END
        ELSE IF (SUBSTRING(FMT FROM I FOR 1) = '%') THEN
        BEGIN
            RES = RES || '%';
            I = I + 1;
        END
        ELSE
        BEGIN
            FMINUS = 0; FPLUS = 0; FSPACE = 0; FHASH = 0; FZERO = 0;
            WHILE (I <= L) DO
            BEGIN
                C = SUBSTRING(FMT FROM I FOR 1);
                IF (C = '-') THEN FMINUS = 1;
                ELSE IF (C = '+') THEN FPLUS = 1;
                ELSE IF (C = ' ') THEN FSPACE = 1;
                ELSE IF (C = '#') THEN FHASH = 1;
                ELSE IF (C = '0') THEN FZERO = 1;
                ELSE LEAVE;
                I = I + 1;
            END
            W = 0;
            WHILE (I <= L) DO
            BEGIN
                C = SUBSTRING(FMT FROM I FOR 1);
                IF (C >= '0' AND C <= '9') THEN
                BEGIN
                    W = W * 10 + CAST(C AS INTEGER);
                    I = I + 1;
                END
                ELSE LEAVE;
            END
            P = -1;
            IF (I <= L AND SUBSTRING(FMT FROM I FOR 1) = '.') THEN
            BEGIN
                I = I + 1;
                P = 0;
                WHILE (I <= L) DO
                BEGIN
                    C = SUBSTRING(FMT FROM I FOR 1);
                    IF (C >= '0' AND C <= '9') THEN
                    BEGIN
                        P = P * 10 + CAST(C AS INTEGER);
                        I = I + 1;
                    END
                    ELSE LEAVE;
                END
            END
            WHILE (I <= L AND SUBSTRING(FMT FROM I FOR 1) IN ('l', 'h', 'L')) DO I = I + 1;
            T = CASE WHEN I <= L THEN SUBSTRING(FMT FROM I FOR 1) ELSE '' END;
            I = I + 1;
            NEG = CASE WHEN X < 0 THEN 1 ELSE 0 END;
            AX = CASE WHEN NEG = 1 THEN -X ELSE X END;
            BODY = '';
            PFX = '';
            /* без CASE с '': у CASE из литералов тип CHAR(1), и пустая строка превращается в пробел */
            SGN = '';
            IF (NEG = 1) THEN SGN = '-';
            ELSE IF (FPLUS = 1) THEN SGN = '+';
            ELSE IF (FSPACE = 1) THEN SGN = ' ';
            IF (T IN ('f', 'F')) THEN
            BEGIN
                IF (P < 0) THEN P = 6;
                /* AX * 10^P округляется до целого; для очень больших значений берутся 17 значащих цифр и нули */
                SCALE = 1;
                B = 10;
                N = P;
                WHILE (N > 0) DO
                BEGIN
                    IF (BIN_AND(N, 1) = 1) THEN SCALE = SCALE * B;
                    B = B * B;
                    N = BIN_SHR(N, 1);
                END
                IF (AX * SCALE < 4.5e15) THEN
                BEGIN
                    S = CAST(CAST(AX * SCALE AS BIGINT) AS VARCHAR(30));
                END
                ELSE
                BEGIN
                    EXECUTE PROCEDURE FPDIGITS(AX, 17) RETURNING_VALUES :M, :E;
                    S = CAST(M AS VARCHAR(30));
                    K = E - 16 + P;
                    IF (K > 0) THEN S = RPAD(S, CHAR_LENGTH(S) + K, '0');
                END
                IF (CHAR_LENGTH(S) < P + 1) THEN S = LPAD(S, P + 1, '0');
                INTPART = LEFT(S, CHAR_LENGTH(S) - P);
                FRAC = RIGHT(S, P);
                BODY = INTPART;
                IF (P > 0 OR FHASH = 1) THEN BODY = BODY || '.';
                BODY = BODY || FRAC;
            END
            ELSE IF (T IN ('e', 'E', 'g', 'G')) THEN
            BEGIN
                IF (P < 0) THEN P = 6;
                IF (T IN ('g', 'G') AND P = 0) THEN P = 1;
                IF (T IN ('e', 'E')) THEN N = P + 1; ELSE N = P;
                EXECUTE PROCEDURE FPDIGITS(AX, N) RETURNING_VALUES :M, :E;
                S = LPAD(CAST(M AS VARCHAR(30)), N, '0');
                IF (N > 17) THEN S = RPAD(S, N, '0');
                IF (T IN ('g', 'G') AND E >= -4 AND E < P) THEN
                BEGIN
                    /* без порядка: ND цифр, десятичная точка после E + 1 цифры */
                    IF (E >= 0) THEN
                    BEGIN
                        INTPART = LEFT(S, E + 1);
                        FRAC = SUBSTRING(S FROM E + 2);
                    END
                    ELSE
                    BEGIN
                        INTPART = '0';
                        FRAC = RPAD('', -E - 1, '0') || S;
                    END
                    IF (FHASH = 0) THEN
                        WHILE (CHAR_LENGTH(FRAC) > 0 AND RIGHT(FRAC, 1) = '0') DO FRAC = LEFT(FRAC, CHAR_LENGTH(FRAC) - 1);
                    BODY = INTPART;
                    IF (CHAR_LENGTH(FRAC) > 0 OR FHASH = 1) THEN BODY = BODY || '.';
                    BODY = BODY || FRAC;
                END
                ELSE
                BEGIN
                    INTPART = LEFT(S, 1);
                    FRAC = SUBSTRING(S FROM 2);
                    IF (T IN ('g', 'G') AND FHASH = 0) THEN
                        WHILE (CHAR_LENGTH(FRAC) > 0 AND RIGHT(FRAC, 1) = '0') DO FRAC = LEFT(FRAC, CHAR_LENGTH(FRAC) - 1);
                    BODY = INTPART;
                    IF (CHAR_LENGTH(FRAC) > 0 OR FHASH = 1) THEN BODY = BODY || '.';
                    BODY = BODY || FRAC;
                    EXPSTR = LPAD(CAST(CASE WHEN E < 0 THEN -E ELSE E END AS VARCHAR(5)), 3, '0');
                    BODY = BODY || CASE WHEN T IN ('e', 'g') THEN 'e' ELSE 'E' END || CASE WHEN E < 0 THEN '-' ELSE '+' END || EXPSTR;
                END
            END
            ELSE IF (T IN ('d', 'i', 'u', 'x', 'X', 'o')) THEN
            BEGIN
                /* целое: дробная часть отбрасывается */
                V = CAST(AX AS BIGINT);
                IF (CAST(V AS DOUBLE PRECISION) > AX) THEN V = V - 1;
                IF (T IN ('u', 'x', 'X', 'o') AND NEG = 1) THEN
                BEGIN
                    V = 4294967296 - V;
                    NEG = 0;
                    SGN = '';
                END
                IF (T IN ('d', 'i', 'u')) THEN
                BEGIN
                    S = CAST(V AS VARCHAR(30));
                END
                ELSE
                BEGIN
                    S = '';
                    K = CASE WHEN T = 'o' THEN 3 ELSE 4 END;
                    N = CASE WHEN T = 'o' THEN 7 ELSE 15 END;
                    IF (V = 0) THEN S = '0';
                    WHILE (V > 0) DO
                    BEGIN
                        S = SUBSTRING(CASE WHEN T = 'X' THEN '0123456789ABCDEF' ELSE '0123456789abcdef' END FROM BIN_AND(V, N) + 1 FOR 1) || S;
                        V = BIN_SHR(V, K);
                    END
                END
                IF (P >= 0 AND CHAR_LENGTH(S) < P) THEN S = LPAD(S, P, '0');
                IF (P = 0 AND S = '0') THEN S = '';
                IF (FHASH = 1 AND T = 'x' AND S <> '0') THEN PFX = '0x';
                IF (FHASH = 1 AND T = 'X' AND S <> '0') THEN PFX = '0X';
                IF (FHASH = 1 AND T = 'o' AND LEFT(S, 1) <> '0') THEN PFX = '0';
                IF (T IN ('u', 'x', 'X', 'o')) THEN SGN = '';
                BODY = S;
            END
            ELSE
            BEGIN
                BODY = '';
                SGN = '';
            END
            /* ширина и выравнивание */
            PAD = W - CHAR_LENGTH(SGN) - CHAR_LENGTH(PFX) - CHAR_LENGTH(BODY);
            IF (PAD < 0) THEN PAD = 0;
            IF (FMINUS = 1) THEN
                RES = RES || SGN || PFX || BODY || RPAD('', PAD, ' ');
            ELSE IF (FZERO = 1 AND NOT (T IN ('d', 'i', 'u', 'x', 'X', 'o') AND P >= 0)) THEN
                RES = RES || SGN || PFX || RPAD('', PAD, '0') || BODY;
            ELSE
                RES = RES || RPAD('', PAD, ' ') || SGN || PFX || BODY;
        END
    END
    RETURN RES;
END

-- @helper RFUNC_DATETOSTR requires RFUNC_TIMESTAMPPREP
CREATE OR ALTER FUNCTION RFUNC_DATETOSTR (DIN TIMESTAMP, FMT VARCHAR(255))
RETURNS VARCHAR(255)
AS
    DECLARE VARIABLE I INTEGER;
    DECLARE VARIABLE L INTEGER;
    DECLARE VARIABLE C CHAR(1);
    DECLARE VARIABLE RES VARCHAR(255) = '';
    DECLARE VARIABLE F CHAR(1);
    DECLARE VARIABLE Y INTEGER;
    DECLARE VARIABLE MO INTEGER;
    DECLARE VARIABLE DY INTEGER;
    DECLARE VARIABLE H INTEGER;
    DECLARE VARIABLE MI INTEGER;
    DECLARE VARIABLE SEC NUMERIC(9, 4);
    DECLARE VARIABLE SI INTEGER;
    DECLARE VARIABLE WD INTEGER;
    DECLARE VARIABLE YD INTEGER;
    DECLARE VARIABLE H12 INTEGER;
    DECLARE VARIABLE PART VARCHAR(40);
    DECLARE VARIABLE D TIMESTAMP;
BEGIN
    /* NULL-дата как у UDF это 17.11.1858 00:00:00 */
    D = RFUNC_TIMESTAMPPREP(DIN);
    IF (FMT IS NULL) THEN RETURN '';
    Y = EXTRACT(YEAR FROM D);
    MO = EXTRACT(MONTH FROM D);
    DY = EXTRACT(DAY FROM D);
    H = EXTRACT(HOUR FROM D);
    MI = EXTRACT(MINUTE FROM D);
    SEC = EXTRACT(SECOND FROM D);
    SI = CAST(SEC AS INTEGER);
    IF (SI > SEC) THEN SI = SI - 1;
    WD = EXTRACT(WEEKDAY FROM D);
    YD = EXTRACT(YEARDAY FROM D);
    H12 = CASE WHEN H = 0 THEN 12 WHEN H > 12 THEN H - 12 ELSE H END;
    L = CHAR_LENGTH(FMT);
    I = 1;
    WHILE (I <= L) DO
    BEGIN
        C = SUBSTRING(FMT FROM I FOR 1);
        I = I + 1;
        IF (C <> '%' OR I > L) THEN
        BEGIN
            IF (C <> '%') THEN RES = RES || C;
        END
        ELSE
        BEGIN
            F = SUBSTRING(FMT FROM I FOR 1);
            I = I + 1;
            PART = CASE F
                WHEN '%' THEN '%'
                WHEN 'd' THEN LPAD(DY, 2, '0')
                WHEN 'm' THEN LPAD(MO, 2, '0')
                WHEN 'y' THEN RIGHT(LPAD(Y, 4, '0'), 2)
                WHEN 'Y' THEN LPAD(Y, 4, '0')
                WHEN 'H' THEN LPAD(H, 2, '0')
                WHEN 'I' THEN LPAD(H12, 2, '0')
                WHEN 'M' THEN LPAD(MI, 2, '0')
                WHEN 'S' THEN LPAD(SI, 2, '0')
                WHEN 'p' THEN CASE WHEN H < 12 THEN 'AM' ELSE 'PM' END
                WHEN 'j' THEN LPAD(YD + 1, 3, '0')
                WHEN 'w' THEN CAST(WD AS VARCHAR(1))
                WHEN 'U' THEN LPAD((YD + 7 - WD) / 7, 2, '0')
                WHEN 'W' THEN LPAD((YD + 7 - CASE WHEN WD = 0 THEN 6 ELSE WD - 1 END) / 7, 2, '0')
                WHEN 'a' THEN SUBSTRING('SunMonTueWedThuFriSat' FROM WD * 3 + 1 FOR 3)
                WHEN 'A' THEN CASE WD WHEN 0 THEN 'Sunday' WHEN 1 THEN 'Monday' WHEN 2 THEN 'Tuesday' WHEN 3 THEN 'Wednesday' WHEN 4 THEN 'Thursday' WHEN 5 THEN 'Friday' ELSE 'Saturday' END
                WHEN 'b' THEN SUBSTRING('JanFebMarAprMayJunJulAugSepOctNovDec' FROM (MO - 1) * 3 + 1 FOR 3)
                WHEN 'B' THEN CASE MO WHEN 1 THEN 'January' WHEN 2 THEN 'February' WHEN 3 THEN 'March' WHEN 4 THEN 'April' WHEN 5 THEN 'May' WHEN 6 THEN 'June' WHEN 7 THEN 'July' WHEN 8 THEN 'August' WHEN 9 THEN 'September' WHEN 10 THEN 'October' WHEN 11 THEN 'November' ELSE 'December' END
                WHEN 'x' THEN LPAD(MO, 2, '0') || '/' || LPAD(DY, 2, '0') || '/' || RIGHT(LPAD(Y, 4, '0'), 2)
                WHEN 'X' THEN LPAD(H, 2, '0') || ':' || LPAD(MI, 2, '0') || ':' || LPAD(SI, 2, '0')
                WHEN 'c' THEN LPAD(MO, 2, '0') || '/' || LPAD(DY, 2, '0') || '/' || RIGHT(LPAD(Y, 4, '0'), 2) || ' ' || LPAD(H, 2, '0') || ':' || LPAD(MI, 2, '0') || ':' || LPAD(SI, 2, '0')
                ELSE ''
            END;
            RES = RES || PART;
        END
    END
    RETURN RES;
END

-- @helper RFUNC_WORDNUM
CREATE OR ALTER FUNCTION RFUNC_WORDNUM (S VARCHAR(16383), N INTEGER, DELIMS VARCHAR(31), NEEDEMPTY SMALLINT)
RETURNS VARCHAR(16383)
AS
    DECLARE VARIABLE I INTEGER = 1;
    DECLARE VARIABLE L INTEGER;
    DECLARE VARIABLE CNT INTEGER = 0;
    DECLARE VARIABLE NXT INTEGER;
    DECLARE VARIABLE P INTEGER;
    DECLARE VARIABLE J INTEGER;
    DECLARE VARIABLE DL INTEGER;
    DECLARE VARIABLE WEND INTEGER;
    DECLARE VARIABLE WL INTEGER;
BEGIN
    /* Отдельная функция, а не локальная подпрограмма: ею заменяются UDF WORDNUM и LONGWORDNUM, и её же вызывают RFUNC_RTRANSLIT и RFUNC_NUMINWORDS. */
    /* N-е слово строки; разделители это набор символов; NEEDEMPTY не 0: пустые слова между разделителями тоже считаются */
    IF (S IS NULL OR N IS NULL OR N < 1) THEN RETURN '';
    L = CHAR_LENGTH(S);
    IF (L = 0) THEN RETURN '';
    DL = CASE WHEN DELIMS IS NULL THEN 0 ELSE CHAR_LENGTH(DELIMS) END;
    WHILE (I <= L + 1) DO
    BEGIN
        NXT = 0;
        J = 1;
        WHILE (J <= DL) DO
        BEGIN
            P = POSITION(SUBSTRING(DELIMS FROM J FOR 1), S, I);
            IF (P > 0 AND (NXT = 0 OR P < NXT)) THEN NXT = P;
            J = J + 1;
        END
        WEND = CASE WHEN NXT = 0 THEN L + 1 ELSE NXT END;
        WL = WEND - I;
        IF (WL > 0 OR COALESCE(NEEDEMPTY, 0) <> 0) THEN
        BEGIN
            CNT = CNT + 1;
            IF (CNT = N) THEN RETURN SUBSTRING(S FROM I FOR WL);
        END
        I = WEND + 1;
    END
    RETURN '';
END

-- @helper RFUNC_WORDCOUNT
CREATE OR ALTER FUNCTION RFUNC_WORDCOUNT (S VARCHAR(16383), DELIMS VARCHAR(31), NEEDEMPTY SMALLINT)
RETURNS INTEGER
AS
    DECLARE VARIABLE I INTEGER = 1;
    DECLARE VARIABLE L INTEGER;
    DECLARE VARIABLE CNT INTEGER = 0;
    DECLARE VARIABLE NXT INTEGER;
    DECLARE VARIABLE P INTEGER;
    DECLARE VARIABLE J INTEGER;
    DECLARE VARIABLE DL INTEGER;
    DECLARE VARIABLE WEND INTEGER;
BEGIN
    IF (S IS NULL) THEN RETURN 0;
    L = CHAR_LENGTH(S);
    IF (L = 0) THEN RETURN 0;
    DL = CASE WHEN DELIMS IS NULL THEN 0 ELSE CHAR_LENGTH(DELIMS) END;
    WHILE (I <= L + 1) DO
    BEGIN
        NXT = 0;
        J = 1;
        WHILE (J <= DL) DO
        BEGIN
            P = POSITION(SUBSTRING(DELIMS FROM J FOR 1), S, I);
            IF (P > 0 AND (NXT = 0 OR P < NXT)) THEN NXT = P;
            J = J + 1;
        END
        WEND = CASE WHEN NXT = 0 THEN L + 1 ELSE NXT END;
        IF (WEND > I OR COALESCE(NEEDEMPTY, 0) <> 0) THEN CNT = CNT + 1;
        I = WEND + 1;
    END
    RETURN CNT;
END

-- @helper RFUNC_CONVERTSYMBOLS
CREATE OR ALTER FUNCTION RFUNC_CONVERTSYMBOLS (S VARCHAR(16383), FROMSET VARCHAR(255), TOSET VARCHAR(255))
RETURNS VARCHAR(16383)
AS
    DECLARE VARIABLE I INTEGER = 1;
    DECLARE VARIABLE L INTEGER;
    DECLARE VARIABLE P INTEGER;
    DECLARE VARIABLE C CHAR(1);
    DECLARE VARIABLE TS VARCHAR(255);
    DECLARE VARIABLE RES VARCHAR(16383) = '';
BEGIN
    /* Отдельная функция, а не локальная подпрограмма: ею заменяются UDF CONVERTSYMBOLS и LONGCONVERTSYMBOLS, и её же вызывает RFUNC_RLATIN. */
    /* каждый символ S, найденный в FROMSET, заменяется символом TOSET с той же позицией (первое вхождение); если в TOSET такой позиции нет,
       строка на этом обрывается (как у UDF: 'abcxyz', 'abc', 'A' даёт 'A'); NULL в TOSET это пустая строка, пустой или NULL FROMSET оставляет строку */
    IF (S IS NULL) THEN RETURN '';
    IF (FROMSET IS NULL OR CHAR_LENGTH(FROMSET) = 0) THEN RETURN S;
    TS = COALESCE(TOSET, '');
    L = CHAR_LENGTH(S);
    WHILE (I <= L) DO
    BEGIN
        C = SUBSTRING(S FROM I FOR 1);
        P = POSITION(C, FROMSET);
        IF (P > 0) THEN
        BEGIN
            IF (P > CHAR_LENGTH(TS)) THEN RETURN RES;
            C = SUBSTRING(TS FROM P FOR 1);
        END
        RES = RES || C;
        I = I + 1;
    END
    RETURN RES;
END

-- @helper RFUNC_B_LINE_COUNT
CREATE OR ALTER FUNCTION RFUNC_B_LINE_COUNT (B BLOB SUB_TYPE TEXT)
RETURNS INTEGER
AS
    DECLARE VARIABLE L INTEGER;
    DECLARE VARIABLE I INTEGER = 1;
    DECLARE VARIABLE P INTEGER;
    DECLARE VARIABLE CNT INTEGER = 0;
BEGIN
    /* строки разделяются символом перевода строки; пустая последняя строка после завершающего перевода не считается */
    IF (B IS NULL) THEN RETURN 0;
    L = CHAR_LENGTH(B);
    IF (L = 0) THEN RETURN 0;
    WHILE (I <= L) DO
    BEGIN
        P = POSITION(ASCII_CHAR(10), B, I);
        CNT = CNT + 1;
        IF (P = 0) THEN I = L + 1; ELSE I = P + 1;
    END
    RETURN CNT;
END

-- @helper RFUNC_B_LINE
CREATE OR ALTER FUNCTION RFUNC_B_LINE (B BLOB SUB_TYPE TEXT, N INTEGER)
RETURNS VARCHAR(16383)
AS
    DECLARE VARIABLE L INTEGER;
    DECLARE VARIABLE I INTEGER = 1;
    DECLARE VARIABLE P INTEGER;
    DECLARE VARIABLE CNT INTEGER = 0;
    DECLARE VARIABLE WEND INTEGER;
    DECLARE VARIABLE LINE VARCHAR(16383);
BEGIN
    /* N-я строка (с 1) без завершающего перевода строки и возврата каретки */
    IF (B IS NULL OR N IS NULL OR N < 1) THEN RETURN '';
    L = CHAR_LENGTH(B);
    WHILE (I <= L) DO
    BEGIN
        P = POSITION(ASCII_CHAR(10), B, I);
        WEND = CASE WHEN P = 0 THEN L + 1 ELSE P END;
        CNT = CNT + 1;
        IF (CNT = N) THEN
        BEGIN
            LINE = CAST(SUBSTRING(B FROM I FOR WEND - I) AS VARCHAR(16383));
            IF (CHAR_LENGTH(LINE) > 0 AND RIGHT(LINE, 1) = ASCII_CHAR(13)) THEN LINE = LEFT(LINE, CHAR_LENGTH(LINE) - 1);
            RETURN LINE;
        END
        I = WEND + 1;
    END
    RETURN '';
END

-- @helper RFUNC_B_STRCMP
CREATE OR ALTER FUNCTION RFUNC_B_STRCMP (A BLOB SUB_TYPE TEXT, B BLOB SUB_TYPE TEXT)
RETURNS SMALLINT
AS
    DECLARE VARIABLE LA INTEGER;
    DECLARE VARIABLE LB INTEGER;
BEGIN
    /* -1, 0, 1; хвостовые пробелы значимы (в отличие от оператора сравнения) */
    LA = CASE WHEN A IS NULL THEN 0 ELSE CHAR_LENGTH(A) END;
    LB = CASE WHEN B IS NULL THEN 0 ELSE CHAR_LENGTH(B) END;
    IF (LA = 0 AND LB = 0) THEN RETURN 0;
    IF (LA = 0) THEN RETURN -1;
    IF (LB = 0) THEN RETURN 1;
    IF (A < B) THEN RETURN -1;
    IF (A > B) THEN RETURN 1;
    IF (LA < LB) THEN RETURN -1;
    IF (LA > LB) THEN RETURN 1;
    RETURN 0;
END

-- @helper RFUNC_DATETODOUBLE
CREATE OR ALTER FUNCTION RFUNC_DATETODOUBLE (D TIMESTAMP)
RETURNS DOUBLE PRECISION
AS
BEGIN
    /* число суток с 17.11.1858 (дробная часть это время суток); NULL как у rfunc это 0 */
    IF (D IS NULL) THEN RETURN 0;
    RETURN CAST(DATEDIFF(DAY, CAST('1858-11-17' AS DATE), CAST(D AS DATE)) AS DOUBLE PRECISION)
        + (EXTRACT(HOUR FROM D) * 3600 + EXTRACT(MINUTE FROM D) * 60 + EXTRACT(SECOND FROM D)) / 86400.0e0;
END

-- @helper RFUNC_DOUBLETODATE requires RFUNC_ERROR
CREATE OR ALTER FUNCTION RFUNC_DOUBLETODATE (F DOUBLE PRECISION)
RETURNS TIMESTAMP
AS
    DECLARE VARIABLE X DOUBLE PRECISION;
BEGIN
    /* дата 17.11.1858 плюс F суток (NULL это 0). У UDF отрицательное дробное значение это ошибка (отрицательное целое допустимо) */
    X = COALESCE(F, 0);
    IF (X < 0 AND X <> TRUNC(X)) THEN EXCEPTION RFUNC_ERROR 'RFUNC_DOUBLETODATE: negative fractional value';
    RETURN CAST('1858-11-17' AS TIMESTAMP) + X;
END

-- @helper RFUNC_DOUBLETOTIME requires RFUNC_ERROR
CREATE OR ALTER FUNCTION RFUNC_DOUBLETOTIME (F DOUBLE PRECISION)
RETURNS TIMESTAMP
AS
    DECLARE VARIABLE W BIGINT;
    DECLARE VARIABLE X DOUBLE PRECISION;
BEGIN
    /* время суток из дробной части, дата всегда 17.11.1858 */
    X = COALESCE(F, 0);
    IF (X < 0 AND X <> TRUNC(X)) THEN EXCEPTION RFUNC_ERROR 'RFUNC_DOUBLETOTIME: negative fractional value';  /* как у UDF */
    W = CAST(X AS BIGINT);
    IF (CAST(W AS DOUBLE PRECISION) > X) THEN W = W - 1;
    RETURN CAST('1858-11-17' AS TIMESTAMP) + (X - W);
END

-- @helper RFUNC_SUBSTR
-- Замена SUBSTR/LONGSUBSTR, когда начало не число (переменная, выражение): встроенный SUBSTRING ведёт себя иначе, если оно нулевое или
-- отрицательное. Правило rfunc (сверено с UDF на сервере 2.5, граничные значения в RfuncDifferentialTest):
--   * отрицательное начало P считается с конца строки: P' = длина + P + 1 (-1 это последний символ), нулевое остаётся нулём;
--   * длина N >= 0 даёт окно [P', P' + N - 1], отрицательная длина окно назад [P' + N + 1, P'] (то есть |N| символов, оканчивающихся на P');
--   * окно обрезается по границам строки [1, длина], пустое окно даёт пустую строку;
--   * NULL в любом аргументе это 0 (строка NULL даёт пустую строку).
-- Арифметика в BIGINT: у UDF на краях INTEGER окно переполнялось (например, начало 3 и длина 2147483647 давали пустую строку), здесь нет.
CREATE OR ALTER FUNCTION RFUNC_SUBSTR (S VARCHAR(16383), P INTEGER, N INTEGER)
RETURNS VARCHAR(16383)
AS
    DECLARE VARIABLE LEN BIGINT;
    DECLARE VARIABLE A BIGINT;
    DECLARE VARIABLE B BIGINT;
    DECLARE VARIABLE LN BIGINT;
BEGIN
    IF (S IS NULL) THEN RETURN '';
    LEN = CHAR_LENGTH(S);
    A = COALESCE(P, 0);
    LN = COALESCE(N, 0);
    IF (A < 0) THEN A = LEN + A + 1;
    IF (LN >= 0) THEN
        B = A + LN - 1;
    ELSE BEGIN
        B = A;
        A = A + LN + 1;
    END
    IF (A < 1) THEN A = 1;
    IF (B > LEN) THEN B = LEN;
    IF (B < A) THEN RETURN '';
    RETURN SUBSTRING(S FROM A FOR B - A + 1);
END

-- @helper RFUNC_STRPOS
CREATE OR ALTER FUNCTION RFUNC_STRPOS (S VARCHAR(16383), T VARCHAR(16383))
RETURNS INTEGER
AS
BEGIN
    /* позиция S в T с 1; пустая или NULL искомая строка даёт 0, NULL в T это пустая строка, как у UDF STRPOS */
    IF (S IS NULL OR CHAR_LENGTH(S) = 0) THEN RETURN 0;
    RETURN POSITION(S, COALESCE(T, ''));
END

-- @helper RFUNC_STRCOUNT
CREATE OR ALTER FUNCTION RFUNC_STRCOUNT (S VARCHAR(16383), T VARCHAR(16383))
RETURNS INTEGER
AS
    DECLARE VARIABLE X VARCHAR(16383);
BEGIN
    /* сколько раз S встречается в T без наложений; пустая или NULL искомая строка даёт 0 */
    IF (S IS NULL OR CHAR_LENGTH(S) = 0) THEN RETURN 0;
    X = COALESCE(T, '');
    RETURN (CHAR_LENGTH(X) - CHAR_LENGTH(REPLACE(X, S, ''))) / CHAR_LENGTH(S);
END

-- @helper RFUNC_CEQUAL
CREATE OR ALTER FUNCTION RFUNC_CEQUAL (A VARCHAR(16383), B VARCHAR(16383))
RETURNS INTEGER
AS
    DECLARE VARIABLE X VARCHAR(16383);
    DECLARE VARIABLE Y VARCHAR(16383);
BEGIN
    /* 1, если строки равны (регистр учитывается), включая хвостовые пробелы: сравнение Firebird пробелы в конце не различает, поэтому ещё и длина; NULL это пустая строка */
    X = COALESCE(A, '');
    Y = COALESCE(B, '');
    IF (X = Y AND CHAR_LENGTH(X) = CHAR_LENGTH(Y)) THEN RETURN 1;
    RETURN 0;
END

-- @helper RFUNC_STRCMP
CREATE OR ALTER FUNCTION RFUNC_STRCMP (A VARCHAR(16383), B VARCHAR(16383))
RETURNS INTEGER
AS
    DECLARE VARIABLE X VARCHAR(16383);
    DECLARE VARIABLE Y VARCHAR(16383);
BEGIN
    /* -1, 0 или 1; NULL это пустая строка. Сравнение Firebird не различает хвостовые пробелы ('a' = 'a '), а UDF (strcmp) различает: при равенстве решает длина */
    X = COALESCE(A, '');
    Y = COALESCE(B, '');
    IF (X < Y) THEN RETURN -1;
    IF (X > Y) THEN RETURN 1;
    IF (CHAR_LENGTH(X) < CHAR_LENGTH(Y)) THEN RETURN -1;
    IF (CHAR_LENGTH(X) > CHAR_LENGTH(Y)) THEN RETURN 1;
    RETURN 0;
END

-- @helper RFUNC_B_STRPOS
CREATE OR ALTER FUNCTION RFUNC_B_STRPOS (S VARCHAR(16383), B BLOB SUB_TYPE TEXT)
RETURNS INTEGER
AS
BEGIN
    /* позиция S в тексте BLOB с 1; пустая или NULL искомая строка и NULL в BLOB дают 0 */
    IF (S IS NULL OR CHAR_LENGTH(S) = 0) THEN RETURN 0;
    RETURN COALESCE(POSITION(S, B), 0);
END

-- @helper RFUNC_B_TEXTPOS
CREATE OR ALTER FUNCTION RFUNC_B_TEXTPOS (S VARCHAR(16383), B BLOB SUB_TYPE TEXT)
RETURNS INTEGER
AS
BEGIN
    /* то же, что RFUNC_B_STRPOS, но без учёта регистра */
    IF (S IS NULL OR CHAR_LENGTH(S) = 0) THEN RETURN 0;
    RETURN COALESCE(POSITION(UPPER(S), UPPER(B)), 0);
END

-- @helper RFUNC_SETBIT
CREATE OR ALTER FUNCTION RFUNC_SETBIT (V BIGINT, N INTEGER, F INTEGER)
RETURNS BIGINT
AS
    DECLARE VARIABLE X BIGINT;
    DECLARE VARIABLE R BIGINT;
    DECLARE VARIABLE M BIGINT;
BEGIN
    /* бит номер N (с нуля) 32-разрядного числа V: F = 1 включает, F = 0 выключает, другое значение F оставляет число как есть; NULL это 0;
       как у UDF: номер вне 0..31 число не меняет, результат знаковый 32-разрядный (бит 31 даёт отрицательное число) */
    X = COALESCE(V, 0);
    IF (COALESCE(N, 0) < 0 OR COALESCE(N, 0) > 31) THEN RETURN X;
    M = BIN_SHL(1, COALESCE(N, 0));
    R = X;
    IF (COALESCE(F, 0) = 1) THEN R = BIN_OR(X, M);
    ELSE IF (COALESCE(F, 0) = 0) THEN R = BIN_AND(X, BIN_NOT(M));
    ELSE RETURN X;
    IF (R >= 2147483648) THEN R = R - 4294967296;
    IF (R < -2147483648) THEN R = R + 4294967296;
    RETURN R;
END

-- @helper RFUNC_ERROR
CREATE OR ALTER EXCEPTION RFUNC_ERROR 'RFUNC: invalid argument'

-- @helper RFUNC_ENCODEDATETIME requires RFUNC_ERROR
CREATE OR ALTER FUNCTION RFUNC_ENCODEDATETIME (D INTEGER, M INTEGER, Y INTEGER, H INTEGER, MI INTEGER, S INTEGER)
RETURNS TIMESTAMP
AS
    DECLARE VARIABLE T BIGINT;
BEGIN
    /* как у UDF: день и месяц не проверяются (31 февраля это 3 марта), NULL это 0; время суток (часы, минуты и секунды вместе, в секундах)
       должно быть от 0 до 86399, иначе ошибка: 24:00:00, 23:60:00, -1 секунда, а вот 23:59:59 или -1 час и 60 минут допустимы */
    T = CAST(COALESCE(H, 0) AS BIGINT) * 3600 + CAST(COALESCE(MI, 0) AS BIGINT) * 60 + COALESCE(S, 0);
    IF (T < 0 OR T > 86399) THEN EXCEPTION RFUNC_ERROR 'RFUNC_ENCODEDATETIME: time of day out of range';
    RETURN DATEADD(SECOND, T, DATEADD(DAY, COALESCE(D, 0) - 1, DATEADD(MONTH, COALESCE(M, 0) - 1, DATEADD(YEAR, COALESCE(Y, 0) - 1900, CAST('1900-01-01' AS TIMESTAMP)))));
END

-- @helper RFUNC_ISLEAPYEAR
CREATE OR ALTER FUNCTION RFUNC_ISLEAPYEAR (Y INTEGER)
RETURNS INTEGER
AS
    DECLARE VARIABLE V INTEGER;
BEGIN
    V = COALESCE(Y, 0);
    IF (BIN_AND(V, 3) <> 0) THEN RETURN 0;
    IF (V / 100 * 100 <> V) THEN RETURN 1;
    IF (V / 400 * 400 = V) THEN RETURN 1;
    RETURN 0;
END

-- @helper RFUNC_STRSTUFF
CREATE OR ALTER FUNCTION RFUNC_STRSTUFF (S VARCHAR(16383), P INTEGER, N INTEGER, T VARCHAR(16383))
RETURNS VARCHAR(16383)
AS
    DECLARE VARIABLE X VARCHAR(16383);
    DECLARE VARIABLE L INTEGER;
    DECLARE VARIABLE A INTEGER;
    DECLARE VARIABLE B INTEGER;
    DECLARE VARIABLE TAIL VARCHAR(16383) = '';
BEGIN
    /* в строке S с позиции P убрать N символов и вставить T. Как у UDF: начало меньше 1 это 1, NULL это 0 и пустая строка, начало за концом строки
       дописывает вставку, длина больше остатка убирает остаток. Отрицательная длина у UDF работает по странному правилу (хвост берётся не с того
       места, это ошибка библиотеки); оно повторено, чтобы результат совпал, но полагаться на него не стоит. */
    X = COALESCE(S, '');
    L = CHAR_LENGTH(X);
    A = COALESCE(P, 0) - 1;
    IF (A < 0) THEN A = 0;
    IF (A > L) THEN A = L;
    B = A + COALESCE(N, 0);
    IF (COALESCE(N, 0) >= 0) THEN
    BEGIN
        IF (B < L) THEN TAIL = SUBSTRING(X FROM B + 1);
    END
    ELSE IF (B >= 0) THEN
        TAIL = SUBSTRING(X FROM B + 1 FOR L - A);
    RETURN LEFT(X, A) || COALESCE(T, '') || TAIL;
END

-- @helper RFUNC_DAYPERMONTH requires RFUNC_ISLEAPYEAR
CREATE OR ALTER FUNCTION RFUNC_DAYPERMONTH (M INTEGER, Y INTEGER)
RETURNS INTEGER
AS
    DECLARE VARIABLE X INTEGER;
BEGIN
    /* число дней в месяце M года Y по календарю, без ограничений на год (год 0 и 10000 допустимы); месяц вне 1..12 и NULL дают 0, NULL в году это 0 */
    X = COALESCE(M, 0);
    IF (X < 1 OR X > 12) THEN RETURN 0;
    IF (X = 2) THEN
    BEGIN
        IF (RFUNC_ISLEAPYEAR(Y) = 1) THEN RETURN 29;
        RETURN 28;
    END
    IF (X IN (4, 6, 9, 11)) THEN RETURN 30;
    RETURN 31;
END

-- @helper RFUNC_INCDATE requires RFUNC_TIMESTAMPPREP
CREATE OR ALTER FUNCTION RFUNC_INCDATE (DIN TIMESTAMP, DAYS INTEGER, MONTHS INTEGER, YEARS INTEGER)
RETURNS TIMESTAMP
AS
    DECLARE VARIABLE D TIMESTAMP;
    DECLARE VARIABLE R TIMESTAMP;
    DECLARE VARIABLE EOM SMALLINT = 0;
BEGIN
    /* как у UDF: сначала годы и месяцы, потом дни; если исходная дата последний день месяца, результат последний день нового месяца
       (30 апреля плюс месяц это 31 мая, 29 февраля плюс год это 28 февраля). NULL-дата это 17.11.1858 (как у UDF), NULL в числах это 0 */
    D = RFUNC_TIMESTAMPPREP(DIN);
    /* 31 декабря проверяется отдельно: прибавление суток или месяца к декабрю 9999 года выходит за границу дат */
    IF (EXTRACT(MONTH FROM D) = 12 AND EXTRACT(DAY FROM D) = 31) THEN EOM = 1;
    ELSE IF (EXTRACT(DAY FROM DATEADD(DAY, 1, D)) = 1) THEN EOM = 1;
    R = DATEADD(MONTH, COALESCE(MONTHS, 0) + COALESCE(YEARS, 0) * 12, D);
    IF (EOM = 1) THEN
    BEGIN
        IF (EXTRACT(MONTH FROM R) = 12) THEN R = DATEADD(DAY, 31 - EXTRACT(DAY FROM R), R);
        ELSE R = DATEADD(DAY, -1, DATEADD(MONTH, 1, DATEADD(DAY, 1 - EXTRACT(DAY FROM R), R)));
    END
    RETURN DATEADD(DAY, COALESCE(DAYS, 0), R);
END

-- @helper RFUNC_INCDATETIME requires RFUNC_ERROR, RFUNC_TIMESTAMPPREP
CREATE OR ALTER FUNCTION RFUNC_INCDATETIME (DIN TIMESTAMP, DAYS INTEGER, MONTHS INTEGER, YEARS INTEGER, H INTEGER, MI INTEGER, S INTEGER)
RETURNS TIMESTAMP
AS
    DECLARE VARIABLE D TIMESTAMP;
    DECLARE VARIABLE R TIMESTAMP;
    DECLARE VARIABLE EOM SMALLINT = 0;
    DECLARE VARIABLE TOD BIGINT;
    DECLARE VARIABLE INC BIGINT;
BEGIN
    /* как RFUNC_INCDATE, плюс время: дробные секунды отбрасываются (UDF считает целыми секундами); время суток не может уйти ниже 00:00:00
       (это ошибка, на предыдущие сутки не переходит), а выше 24 часов переходит на следующие сутки. NULL-дата это 17.11.1858 (как у UDF). */
    D = RFUNC_TIMESTAMPPREP(DIN);
    TOD = CAST(EXTRACT(HOUR FROM D) AS BIGINT) * 3600 + CAST(EXTRACT(MINUTE FROM D) AS BIGINT) * 60 + CAST(TRUNC(EXTRACT(SECOND FROM D)) AS BIGINT);
    INC = CAST(COALESCE(H, 0) AS BIGINT) * 3600 + CAST(COALESCE(MI, 0) AS BIGINT) * 60 + COALESCE(S, 0);
    IF (TOD + INC < 0) THEN EXCEPTION RFUNC_ERROR 'RFUNC_INCDATETIME: time of day below 00:00:00';
    IF (EXTRACT(MONTH FROM D) = 12 AND EXTRACT(DAY FROM D) = 31) THEN EOM = 1;
    ELSE IF (EXTRACT(DAY FROM DATEADD(DAY, 1, D)) = 1) THEN EOM = 1;
    R = DATEADD(MONTH, COALESCE(MONTHS, 0) + COALESCE(YEARS, 0) * 12, CAST(CAST(D AS DATE) AS TIMESTAMP));
    IF (EOM = 1) THEN
    BEGIN
        IF (EXTRACT(MONTH FROM R) = 12) THEN R = DATEADD(DAY, 31 - EXTRACT(DAY FROM R), R);
        ELSE R = DATEADD(DAY, -1, DATEADD(MONTH, 1, DATEADD(DAY, 1 - EXTRACT(DAY FROM R), R)));
    END
    RETURN DATEADD(SECOND, TOD + INC, DATEADD(DAY, COALESCE(DAYS, 0), R));
END

-- @helper RFUNC_REPEATTRIM
CREATE OR ALTER FUNCTION RFUNC_REPEATTRIM (S VARCHAR(16383), C VARCHAR(255))
RETURNS VARCHAR(16383)
AS
    DECLARE VARIABLE R VARCHAR(16383);
    DECLARE VARIABLE Q VARCHAR(1);
    DECLARE VARIABLE D VARCHAR(2);
BEGIN
    /* серии подряд идущих первых символов C (rfunc берёт только первый символ второго аргумента) схлопываются в один */
    IF (S IS NULL) THEN RETURN '';
    IF (C IS NULL OR CHAR_LENGTH(C) = 0) THEN RETURN '';  /* как у UDF: пустой или NULL второй аргумент даёт пустую строку (проверено на 2.5.9) */
    Q = LEFT(C, 1);
    D = Q || Q;
    R = S;
    WHILE (POSITION(D, R) > 0) DO R = REPLACE(R, D, Q);
    RETURN R;
END

-- @helper RFUNC_RLATIN requires RFUNC_CONVERTSYMBOLS
CREATE OR ALTER FUNCTION RFUNC_RLATIN (S VARCHAR(16383))
RETURNS VARCHAR(16383)
AS
BEGIN
    /* RFUNC_CONVERTSYMBOLS вызывается как отдельная функция: это самостоятельная замена UDF CONVERTSYMBOLS, она нужна и другим заменам, поэтому не спрятана внутрь. */
    /* кириллица Windows-1251 в похожие латинские буквы (Ж и Й это J, Ъ и Ь это _), как rfunc */
    RETURN RFUNC_CONVERTSYMBOLS(S,
        'АБВГДЕЁЖЗИЙКЛМНОПРСТУФХЦЧШЩЪЫЬЭЮЯабвгдеёжзийклмнопрстуфхцчшщъыьэюя',
        'ABVGDEEJZIJKLMNOPRSTUFHCCSS_I_EUJabvgdeejzijklmnoprstufhccss_i_euj');
END

-- @helper RFUNC_RTRANSLIT requires RFUNC_WORDNUM
CREATE OR ALTER FUNCTION RFUNC_RTRANSLIT (S VARCHAR(16383))
RETURNS VARCHAR(16383)
AS
    DECLARE VARIABLE UP VARCHAR(40) = 'АБВГДЕЁЖЗИЙКЛМНОПРСТУФХЦЧШЩЪЫЬЭЮЯ';
    DECLARE VARIABLE LO VARCHAR(40) = 'абвгдеёжзийклмнопрстуфхцчшщъыьэюя';
    DECLARE VARIABLE TBL VARCHAR(200) = 'A|B|V|G|D|E|YO|ZH|Z|I|Y|K|L|M|N|O|P|R|S|T|U|F|KH|TS|CH|SH|SCH||Y||E|YU|YA';
    DECLARE VARIABLE I INTEGER = 1;
    DECLARE VARIABLE L INTEGER;
    DECLARE VARIABLE P INTEGER;
    DECLARE VARIABLE C VARCHAR(1);
    DECLARE VARIABLE RES VARCHAR(16383) = '';
BEGIN
    /* RFUNC_WORDNUM вызывается как отдельная функция: это самостоятельная замена UDF WORDNUM, она нужна и другим заменам, поэтому не спрятана внутрь. */
    /* транслитерация кириллицы Windows-1251 в латиницу, как rfunc: Ё это YO, Щ это SCH, Ъ и Ь пропадают, заглавные дают заглавные группы (ZH) */
    IF (S IS NULL) THEN RETURN '';
    L = CHAR_LENGTH(S);
    WHILE (I <= L) DO
    BEGIN
        C = SUBSTRING(S FROM I FOR 1);
        P = POSITION(C, UP);
        IF (P > 0) THEN
            RES = RES || RFUNC_WORDNUM(TBL, P, '|', 1);
        ELSE
        BEGIN
            P = POSITION(C, LO);
            IF (P > 0) THEN RES = RES || LOWER(RFUNC_WORDNUM(TBL, P, '|', 1)); ELSE RES = RES || C;
        END
        I = I + 1;
    END
    RETURN RES;
END

-- @helper RFUNC_BCCHECKDIGIT
CREATE OR ALTER FUNCTION RFUNC_BCCHECKDIGIT (S VARCHAR(255))
RETURNS SMALLINT
AS
    DECLARE VARIABLE I INTEGER;
    DECLARE VARIABLE C VARCHAR(1);
    DECLARE VARIABLE TOTAL INTEGER = 0;
    DECLARE VARIABLE W INTEGER = 3;
    DECLARE VARIABLE T INTEGER;
BEGIN
    /* контрольная цифра штрихкода EAN/UPC для кода без неё: цифры справа налево с весами 3, 1, 3, 1...; не цифра или пустая строка дают NULL */
    IF (S IS NULL OR CHAR_LENGTH(S) = 0) THEN RETURN NULL;
    I = CHAR_LENGTH(S);
    WHILE (I >= 1) DO
    BEGIN
        C = SUBSTRING(S FROM I FOR 1);
        IF (C < '0' OR C > '9') THEN RETURN NULL;
        TOTAL = TOTAL + CAST(C AS INTEGER) * W;
        W = 4 - W;
        I = I - 1;
    END
    T = TOTAL - TOTAL / 10 * 10;
    RETURN CASE WHEN T = 0 THEN 0 ELSE 10 - T END;
END

-- @helper RFUNC_NUMINWORDS requires RFUNC_WORDNUM
CREATE OR ALTER FUNCTION RFUNC_NUMINWORDS (N INTEGER, GENDER VARCHAR(1))
RETURNS VARCHAR(255)
AS
    DECLARE VARIABLE V BIGINT;
    DECLARE VARIABLE RES VARCHAR(255) = '';
    DECLARE VARIABLE G INTEGER;
    DECLARE VARIABLE GEN VARCHAR(1);
    DECLARE FUNCTION TRIAD (G INTEGER, GEN VARCHAR(1), FINAL SMALLINT) RETURNS VARCHAR(100)
    AS
        DECLARE VARIABLE H INTEGER;
        DECLARE VARIABLE R INTEGER;
        DECLARE VARIABLE TN INTEGER;
        DECLARE VARIABLE U INTEGER;
        DECLARE VARIABLE OUT VARCHAR(100) = '';
        DECLARE VARIABLE UNITS VARCHAR(100);
    BEGIN
        H = G / 100;
        R = G - H * 100;
        IF (H > 0) THEN OUT = OUT || RFUNC_WORDNUM('|сто|двести|триста|четыреста|пятьсот|шестьсот|семьсот|восемьсот|девятьсот', H + 1, '|', 1) || ' ';
        UNITS = CASE GEN
            WHEN 'M' THEN '|один|два|три|четыре|пять|шесть|семь|восемь|девять'
            WHEN 'F' THEN '|одна|две|три|четыре|пять|шесть|семь|восемь|девять'
            WHEN 'P' THEN '|одни|двое|трое|четверо|пятеро|шестеро|семеро|восьмеро|девятеро'
            ELSE '|одно|два|три|четыре|пять|шесть|семь|восемь|девять'
        END;
        IF (R >= 10 AND R <= 19) THEN
        BEGIN
            /* собирательное «десятеро» только для круглого десятка в последней группе */
            IF (R = 10 AND FINAL = 1 AND GEN = 'P') THEN OUT = OUT || 'десятеро '; ELSE
                OUT = OUT || RFUNC_WORDNUM('десять|одиннадцать|двенадцать|тринадцать|четырнадцать|пятнадцать|шестнадцать|семнадцать|восемнадцать|девятнадцать', R - 9, '|', 1) || ' ';
        END
        ELSE
        BEGIN
            TN = R / 10;
            U = R - TN * 10;
            IF (TN > 0) THEN OUT = OUT || RFUNC_WORDNUM('||двадцать|тридцать|сорок|пятьдесят|шестьдесят|семьдесят|восемьдесят|девяносто', TN + 1, '|', 1) || ' ';
            IF (U > 0) THEN OUT = OUT || RFUNC_WORDNUM(UNITS, U + 1, '|', 1) || ' ';
        END
        RETURN OUT;
    END
    DECLARE FUNCTION SCALEWORD (G INTEGER, FORMS VARCHAR(60)) RETURNS VARCHAR(30)
    AS
        DECLARE VARIABLE R100 INTEGER;
        DECLARE VARIABLE R10 INTEGER;
        DECLARE VARIABLE K INTEGER = 3;
    BEGIN
        R100 = G - G / 100 * 100;
        R10 = G - G / 10 * 10;
        IF (R100 >= 11 AND R100 <= 14) THEN K = 3;
        ELSE IF (R10 = 1) THEN K = 1;
        ELSE IF (R10 >= 2 AND R10 <= 4) THEN K = 2;
        RETURN RFUNC_WORDNUM(FORMS, K, '|', 1) || ' ';
    END
BEGIN
    /* RFUNC_WORDNUM вызывается как отдельная функция: это самостоятельная замена UDF WORDNUM, она нужна и другим заменам, поэтому не спрятана внутрь. */
    /* число прописью по-русски, как rfunc: слово и пробел после каждого, ноль это «ноль» без пробела, минус ставится перед словами;
       род N, M, F или P (собирательные: двое, трое...), любой другой или NULL это средний род; тысячи женского рода, миллионы и миллиарды мужского */
    V = COALESCE(N, 0);
    IF (V = 0) THEN RETURN 'ноль';
    IF (V < 0) THEN
    BEGIN
        RES = '-';
        V = -V;
    END
    GEN = CASE WHEN GENDER IN ('M', 'F', 'P') THEN GENDER ELSE 'N' END;
    G = V / 1000000000;
    IF (G > 0) THEN RES = RES || TRIAD(G, 'M', 0) || SCALEWORD(G, 'миллиард|миллиарда|миллиардов');
    G = (V / 1000000) - (V / 1000000000) * 1000;
    IF (G > 0) THEN RES = RES || TRIAD(G, 'M', 0) || SCALEWORD(G, 'миллион|миллиона|миллионов');
    G = (V / 1000) - (V / 1000000) * 1000;
    IF (G > 0) THEN RES = RES || TRIAD(G, 'F', 0) || SCALEWORD(G, 'тысяча|тысячи|тысяч');
    G = V - (V / 1000) * 1000;
    IF (G > 0) THEN RES = RES || TRIAD(G, GEN, 1);
    RETURN RES;
END

-- @helper RFUNC_CHR
CREATE OR ALTER FUNCTION RFUNC_CHR (N INTEGER)
RETURNS VARCHAR(1)
AS
    DECLARE VARIABLE C INTEGER;
BEGIN
    /* символ с кодом N по модулю 256, как у UDF CHR; код 0 и NULL дают пустую строку (у UDF C-строка обрывается на нуле) */
    C = BIN_AND(COALESCE(N, 0), 255);
    IF (C = 0) THEN RETURN '';
    RETURN ASCII_CHAR(C);
END

-- @helper RFUNC_GETBIT
CREATE OR ALTER FUNCTION RFUNC_GETBIT (V BIGINT, N INTEGER)
RETURNS INTEGER
AS
BEGIN
    /* значение бита номер N (с нуля) числа V: 0 или 1; номер вне 0..31 даёт -1, как у UDF; NULL это 0 */
    IF (COALESCE(N, 0) < 0 OR COALESCE(N, 0) > 31) THEN RETURN -1;
    RETURN BIN_AND(BIN_SHR(COALESCE(V, 0), COALESCE(N, 0)), 1);
END

-- @helper RFUNC_FIRSTDAYMONTH requires RFUNC_TIMESTAMPPREP
CREATE OR ALTER FUNCTION RFUNC_FIRSTDAYMONTH (DIN TIMESTAMP)
RETURNS TIMESTAMP
AS
    DECLARE VARIABLE D TIMESTAMP;
BEGIN
    /* первое число месяца, время 00:00:00; NULL-дата это 17.11.1858 (как у UDF) */
    D = RFUNC_TIMESTAMPPREP(DIN);
    RETURN DATEADD(DAY, 1 - EXTRACT(DAY FROM D), CAST(CAST(D AS DATE) AS TIMESTAMP));
END

-- @helper RFUNC_LASTDAYMONTH requires RFUNC_TIMESTAMPPREP
CREATE OR ALTER FUNCTION RFUNC_LASTDAYMONTH (DIN TIMESTAMP)
RETURNS TIMESTAMP
AS
    DECLARE VARIABLE D TIMESTAMP;
BEGIN
    /* последнее число месяца, время 00:00:00; NULL-дата это 17.11.1858 (как у UDF) */
    D = RFUNC_TIMESTAMPPREP(DIN);
    /* декабрь считается отдельно: прибавление месяца к декабрю 9999 года выходит за границу дат */
    IF (EXTRACT(MONTH FROM D) = 12) THEN RETURN DATEADD(DAY, 31 - EXTRACT(DAY FROM D), CAST(CAST(D AS DATE) AS TIMESTAMP));
    RETURN DATEADD(DAY, -1, DATEADD(MONTH, 1, DATEADD(DAY, 1 - EXTRACT(DAY FROM D), CAST(CAST(D AS DATE) AS TIMESTAMP))));
END

-- @helper RFUNC_EXTRACTTIME requires RFUNC_TIMESTAMPPREP
CREATE OR ALTER FUNCTION RFUNC_EXTRACTTIME (DIN TIMESTAMP)
RETURNS TIMESTAMP
AS
    DECLARE VARIABLE D TIMESTAMP;
BEGIN
    /* время суток на дате 17.11.1858 (как у UDF); NULL-дата это 17.11.1858 00:00:00 */
    D = RFUNC_TIMESTAMPPREP(DIN);
    RETURN CAST('1858-11-17' AS TIMESTAMP) + (D - CAST(CAST(D AS DATE) AS TIMESTAMP));
END

-- @helper RFUNC_TIMETODOUBLE
CREATE OR ALTER FUNCTION RFUNC_TIMETODOUBLE (D TIMESTAMP)
RETURNS DOUBLE PRECISION
AS
BEGIN
    /* доля суток от времени (полдень это 0.5); NULL-дата это 0 (как у UDF) */
    IF (D IS NULL) THEN RETURN 0;
    /* десятитысячные доли секунды делятся на их число в сутках: так же округляет UDF (деление секунд на 86400 в последнем знаке даёт другое число) */
    RETURN CAST((EXTRACT(HOUR FROM D) * 3600 + EXTRACT(MINUTE FROM D) * 60) * 10000 + EXTRACT(SECOND FROM D) * 10000 AS BIGINT) / 864000000.0e0;
END

-- @helper RFUNC_STRREPEAT
CREATE OR ALTER FUNCTION RFUNC_STRREPEAT (S VARCHAR(16383), N INTEGER)
RETURNS VARCHAR(16383)
AS
    DECLARE VARIABLE X VARCHAR(16383);
BEGIN
    /* строка S, повторённая N раз (N меньше 1 или NULL это пустая строка); NULL в S это пустая строка. У UDF результат обрезался до 255 символов */
    X = COALESCE(S, '');
    RETURN RPAD('', CHAR_LENGTH(X) * MAXVALUE(COALESCE(N, 0), 0), X);
END

-- Функции дат, где NULL-дата у UDF это 17.11.1858 00:00:00, а результат никогда не NULL.

-- @helper RFUNC_TIMESTAMPPREP
CREATE OR ALTER FUNCTION RFUNC_TIMESTAMPPREP (D TIMESTAMP)
RETURNS TIMESTAMP
AS
BEGIN
    /* подготовка даты-аргумента: NULL-дата как у UDF это 17.11.1858 00:00:00; остальные даты как есть. Используется функциями дат ниже, чтобы дата NULL
       заменялась в одном месте */
    IF (D IS NULL) THEN RETURN CAST('1858-11-17' AS TIMESTAMP);
    RETURN D;
END

-- @helper RFUNC_EXTRACTYEAR requires RFUNC_TIMESTAMPPREP
CREATE OR ALTER FUNCTION RFUNC_EXTRACTYEAR (D TIMESTAMP)
RETURNS INTEGER
AS
BEGIN
    /* год; NULL-дата это 17.11.1858 (как у UDF) */
    RETURN EXTRACT(YEAR FROM RFUNC_TIMESTAMPPREP(D));
END

-- @helper RFUNC_EXTRACTMONTH requires RFUNC_TIMESTAMPPREP
CREATE OR ALTER FUNCTION RFUNC_EXTRACTMONTH (D TIMESTAMP)
RETURNS INTEGER
AS
BEGIN
    /* месяц; NULL-дата это 17.11.1858 (как у UDF) */
    RETURN EXTRACT(MONTH FROM RFUNC_TIMESTAMPPREP(D));
END

-- @helper RFUNC_EXTRACTDAY requires RFUNC_TIMESTAMPPREP
CREATE OR ALTER FUNCTION RFUNC_EXTRACTDAY (D TIMESTAMP)
RETURNS INTEGER
AS
BEGIN
    /* число месяца; NULL-дата это 17.11.1858 (как у UDF) */
    RETURN EXTRACT(DAY FROM RFUNC_TIMESTAMPPREP(D));
END

-- @helper RFUNC_EXTRACTHOUR requires RFUNC_TIMESTAMPPREP
CREATE OR ALTER FUNCTION RFUNC_EXTRACTHOUR (D TIMESTAMP)
RETURNS INTEGER
AS
BEGIN
    /* часы; NULL-дата это 17.11.1858 00:00:00 (как у UDF) */
    RETURN EXTRACT(HOUR FROM RFUNC_TIMESTAMPPREP(D));
END

-- @helper RFUNC_EXTRACTMINUTE requires RFUNC_TIMESTAMPPREP
CREATE OR ALTER FUNCTION RFUNC_EXTRACTMINUTE (D TIMESTAMP)
RETURNS INTEGER
AS
BEGIN
    /* минуты; NULL-дата это 17.11.1858 00:00:00 (как у UDF) */
    RETURN EXTRACT(MINUTE FROM RFUNC_TIMESTAMPPREP(D));
END

-- @helper RFUNC_EXTRACTSECOND requires RFUNC_TIMESTAMPPREP
CREATE OR ALTER FUNCTION RFUNC_EXTRACTSECOND (D TIMESTAMP)
RETURNS INTEGER
AS
BEGIN
    /* секунды, дробная часть отбрасывается; NULL-дата это 17.11.1858 00:00:00 (как у UDF) */
    RETURN CAST(TRUNC(EXTRACT(SECOND FROM RFUNC_TIMESTAMPPREP(D))) AS INTEGER);
END

-- @helper RFUNC_EXTRACTDATE requires RFUNC_TIMESTAMPPREP
CREATE OR ALTER FUNCTION RFUNC_EXTRACTDATE (D TIMESTAMP)
RETURNS TIMESTAMP
AS
BEGIN
    /* дата без времени (00:00:00); NULL-дата это 17.11.1858 (как у UDF) */
    RETURN CAST(CAST(RFUNC_TIMESTAMPPREP(D) AS DATE) AS TIMESTAMP);
END

-- @helper RFUNC_DOW requires RFUNC_TIMESTAMPPREP
CREATE OR ALTER FUNCTION RFUNC_DOW (D TIMESTAMP)
RETURNS INTEGER
AS
    DECLARE VARIABLE W INTEGER;
BEGIN
    /* день недели: понедельник 1 ... воскресенье 7; NULL-дата это 17.11.1858 (среда, 3) */
    W = EXTRACT(WEEKDAY FROM RFUNC_TIMESTAMPPREP(D));
    IF (W = 0) THEN RETURN 7;
    RETURN W;
END

-- @helper RFUNC_WEEK_DAY requires RFUNC_TIMESTAMPPREP
CREATE OR ALTER FUNCTION RFUNC_WEEK_DAY (D TIMESTAMP)
RETURNS INTEGER
AS
BEGIN
    /* день недели: воскресенье 0 ... суббота 6; NULL-дата это 17.11.1858 (среда, 3) */
    RETURN EXTRACT(WEEKDAY FROM RFUNC_TIMESTAMPPREP(D));
END

-- @helper RFUNC_DAYSBETWEEN requires RFUNC_TIMESTAMPPREP
CREATE OR ALTER FUNCTION RFUNC_DAYSBETWEEN (A TIMESTAMP, B TIMESTAMP)
RETURNS INTEGER
AS
BEGIN
    /* число суток от A до B; NULL-дата это 17.11.1858 00:00:00 (как у UDF) */
    RETURN DATEDIFF(DAY, RFUNC_TIMESTAMPPREP(A), RFUNC_TIMESTAMPPREP(B));
END

-- @helper RFUNC_MINDATE requires RFUNC_TIMESTAMPPREP
CREATE OR ALTER FUNCTION RFUNC_MINDATE (A TIMESTAMP, B TIMESTAMP)
RETURNS TIMESTAMP
AS
    DECLARE VARIABLE X TIMESTAMP;
    DECLARE VARIABLE Y TIMESTAMP;
BEGIN
    /* меньшая из двух дат; NULL-дата это 17.11.1858 00:00:00 (как у UDF) */
    X = RFUNC_TIMESTAMPPREP(A);
    Y = RFUNC_TIMESTAMPPREP(B);
    IF (X < Y) THEN RETURN X;
    RETURN Y;
END

-- @helper RFUNC_MAXDATE requires RFUNC_TIMESTAMPPREP
CREATE OR ALTER FUNCTION RFUNC_MAXDATE (A TIMESTAMP, B TIMESTAMP)
RETURNS TIMESTAMP
AS
    DECLARE VARIABLE X TIMESTAMP;
    DECLARE VARIABLE Y TIMESTAMP;
BEGIN
    /* большая из двух дат; NULL-дата это 17.11.1858 00:00:00 (как у UDF) */
    X = RFUNC_TIMESTAMPPREP(A);
    Y = RFUNC_TIMESTAMPPREP(B);
    IF (X > Y) THEN RETURN X;
    RETURN Y;
END

-- @helper RFUNC_DTEQUAL requires RFUNC_TIMESTAMPPREP
CREATE OR ALTER FUNCTION RFUNC_DTEQUAL (A TIMESTAMP, B TIMESTAMP)
RETURNS INTEGER
AS
BEGIN
    /* 1, если даты равны; NULL-дата это 17.11.1858 00:00:00 (как у UDF), поэтому NULL равен этой дате */
    IF (RFUNC_TIMESTAMPPREP(A) = RFUNC_TIMESTAMPPREP(B)) THEN RETURN 1;
    RETURN 0;
END

-- @helper RFUNC_DTIF requires RFUNC_TIMESTAMPPREP
CREATE OR ALTER FUNCTION RFUNC_DTIF (C INTEGER, A TIMESTAMP, B TIMESTAMP)
RETURNS TIMESTAMP
AS
BEGIN
    /* A, если C не ноль, иначе B (NULL в C это 0); NULL-дата в результате это 17.11.1858 00:00:00 (как у UDF) */
    IF (COALESCE(C, 0) = 0) THEN RETURN RFUNC_TIMESTAMPPREP(B);
    RETURN RFUNC_TIMESTAMPPREP(A);
END

-- @helper RFUNC_ENCODEDATE
CREATE OR ALTER FUNCTION RFUNC_ENCODEDATE (D INTEGER, M INTEGER, Y INTEGER)
RETURNS TIMESTAMP
AS
    DECLARE VARIABLE MM BIGINT;
    DECLARE VARIABLE YY BIGINT;
    DECLARE VARIABLE Q BIGINT;
    DECLARE VARIABLE PY BIGINT;
    DECLARE VARIABLE A4 BIGINT;
    DECLARE VARIABLE A100 BIGINT;
    DECLARE VARIABLE A400 BIGINT;
    DECLARE VARIABLE N BIGINT;
    DECLARE VARIABLE LEAP SMALLINT = 0;
BEGIN
    /* дата по дню, месяцу и году, как у UDF: месяц и год приводятся к 1..12 (месяц 13 это январь следующего года, 0 декабрь предыдущего), день прибавляется
       к первому числу (день 0 это последний день предыдущего месяца), NULL это 0. Считается числом суток от 01.01.0001 без промежуточных дат, поэтому
       год 0 и месяц 13 года 9999 допустимы, пока итоговая дата в диапазоне. */
    MM = COALESCE(M, 0) - 1;
    Q = MM / 12;
    IF (MM - Q * 12 < 0) THEN Q = Q - 1;
    YY = COALESCE(Y, 0) + Q;
    MM = MM - Q * 12;
    PY = YY - 1;
    A4 = PY / 4;
    IF (PY - A4 * 4 < 0) THEN A4 = A4 - 1;
    A100 = PY / 100;
    IF (PY - A100 * 100 < 0) THEN A100 = A100 - 1;
    A400 = PY / 400;
    IF (PY - A400 * 400 < 0) THEN A400 = A400 - 1;
    N = PY * 365 + A4 - A100 + A400;
    IF (YY = YY / 4 * 4 AND (YY <> YY / 100 * 100 OR YY = YY / 400 * 400)) THEN LEAP = 1;
    N = N + CASE MM WHEN 0 THEN 0 WHEN 1 THEN 31 WHEN 2 THEN 59 + LEAP WHEN 3 THEN 90 + LEAP WHEN 4 THEN 120 + LEAP WHEN 5 THEN 151 + LEAP
        WHEN 6 THEN 181 + LEAP WHEN 7 THEN 212 + LEAP WHEN 8 THEN 243 + LEAP WHEN 9 THEN 273 + LEAP WHEN 10 THEN 304 + LEAP ELSE 334 + LEAP END;
    N = N + COALESCE(D, 0) - 1;
    RETURN DATEADD(DAY, N, CAST('0001-01-01' AS TIMESTAMP));
END

-- ---------------------------------------------------------------------------------------------------------------------------------------------
-- Функции чисел, условные и строковые: хранимые функции с теми же типами параметров и результата, что у UDF rfunc (NULL у UDF это 0 или пустая строка).
-- В телах не вызываются встроенные функции, чьи имена совпадают с именами UDF (ABS, FLOOR, CEIL, SIGN, MOD, TRIM(x), IIF): пока UDF объявлена, имя привязалось бы к ней.
-- Исключение ROUND и POWER, им нужны встроенные: они помечены `late`, скрипт отказа создаёт их после DROP своей UDF.
-- ---------------------------------------------------------------------------------------------------------------------------------------------

-- @helper RFUNC_ABS
CREATE OR ALTER FUNCTION RFUNC_ABS (X DOUBLE PRECISION)
RETURNS DOUBLE PRECISION
AS
BEGIN
    IF (X IS NULL) THEN RETURN 0;
    IF (X < 0) THEN RETURN -X;
    RETURN X;
END

-- @helper RFUNC_Z
CREATE OR ALTER FUNCTION RFUNC_Z (X DOUBLE PRECISION)
RETURNS DOUBLE PRECISION
AS
BEGIN
    RETURN COALESCE(X, 0);
END

-- @helper RFUNC_FLOOR
CREATE OR ALTER FUNCTION RFUNC_FLOOR (X DOUBLE PRECISION)
RETURNS DOUBLE PRECISION
AS
    DECLARE VARIABLE V DOUBLE PRECISION;
    DECLARE VARIABLE R DOUBLE PRECISION;
BEGIN
    /* наибольшее целое не больше X (результат DOUBLE PRECISION, как у UDF) */
    V = COALESCE(X, 0);
    R = TRUNC(V);
    IF (R > V) THEN R = R - 1;
    RETURN R;
END

-- @helper RFUNC_CEIL
CREATE OR ALTER FUNCTION RFUNC_CEIL (X DOUBLE PRECISION)
RETURNS DOUBLE PRECISION
AS
    DECLARE VARIABLE V DOUBLE PRECISION;
    DECLARE VARIABLE R DOUBLE PRECISION;
BEGIN
    /* наименьшее целое не меньше X (результат DOUBLE PRECISION, как у UDF) */
    V = COALESCE(X, 0);
    R = TRUNC(V);
    IF (R < V) THEN R = R + 1;
    RETURN R;
END

-- @helper RFUNC_ROUND late
CREATE OR ALTER FUNCTION RFUNC_ROUND (X DOUBLE PRECISION, N INTEGER)
RETURNS DOUBLE PRECISION
AS
BEGIN
    /* округление X до N знаков (отрицательное N это десятки, сотни...); NULL это 0. Вызывает встроенный ROUND, поэтому создаётся после удаления UDF ROUND */
    RETURN ROUND(COALESCE(X, 0), COALESCE(N, 0));
END

-- @helper RFUNC_SOFTROUND late requires RFUNC_ROUND, RFUNC_POWER
CREATE OR ALTER FUNCTION RFUNC_SOFTROUND (X DOUBLE PRECISION, N INTEGER)
RETURNS DOUBLE PRECISION
AS
    DECLARE VARIABLE V DOUBLE PRECISION;
    DECLARE VARIABLE S DOUBLE PRECISION;
BEGIN
    /* как ROUND, но округляется только положительное число, у которого X * 10^N не меньше 1; остальные (в том числе все отрицательные) остаются как есть, как у UDF SOFTROUND; NULL это 0 */
    V = COALESCE(X, 0);
    S = V * RFUNC_POWER(10, COALESCE(N, 0));
    /* от 2 в степени 52 у числа уже нет дробной части, округлять нечего (а ROUND на таких значениях выходит за целый 64-битный диапазон) */
    IF (V > 0 AND S >= 1 AND S < 4503599627370496) THEN RETURN RFUNC_ROUND(V, N);
    RETURN V;
END

-- @helper RFUNC_SIGN
CREATE OR ALTER FUNCTION RFUNC_SIGN (X DOUBLE PRECISION)
RETURNS SMALLINT
AS
BEGIN
    IF (X > 0) THEN RETURN 1;
    IF (X < 0) THEN RETURN -1;
    RETURN 0;
END

-- @helper RFUNC_MAXNUM
CREATE OR ALTER FUNCTION RFUNC_MAXNUM (A DOUBLE PRECISION, B DOUBLE PRECISION)
RETURNS DOUBLE PRECISION
AS
    DECLARE VARIABLE X DOUBLE PRECISION;
    DECLARE VARIABLE Y DOUBLE PRECISION;
BEGIN
    X = COALESCE(A, 0);
    Y = COALESCE(B, 0);
    IF (X > Y) THEN RETURN X;
    RETURN Y;
END

-- @helper RFUNC_MINNUM
CREATE OR ALTER FUNCTION RFUNC_MINNUM (A DOUBLE PRECISION, B DOUBLE PRECISION)
RETURNS DOUBLE PRECISION
AS
    DECLARE VARIABLE X DOUBLE PRECISION;
    DECLARE VARIABLE Y DOUBLE PRECISION;
BEGIN
    X = COALESCE(A, 0);
    Y = COALESCE(B, 0);
    IF (X < Y) THEN RETURN X;
    RETURN Y;
END

-- @helper RFUNC_MOD
CREATE OR ALTER FUNCTION RFUNC_MOD (A INTEGER, B INTEGER)
RETURNS INTEGER
AS
    DECLARE VARIABLE X BIGINT;
    DECLARE VARIABLE Y BIGINT;
BEGIN
    /* остаток от деления (знак как у делимого); нулевой или NULL делитель это ошибка деления на ноль (UDF с таким делителем роняла сервер 2.5) */
    X = COALESCE(A, 0);
    Y = COALESCE(B, 0);
    RETURN X - (X / Y) * Y;
END

-- @helper RFUNC_DIV
CREATE OR ALTER FUNCTION RFUNC_DIV (A INTEGER, B INTEGER)
RETURNS INTEGER
AS
    DECLARE VARIABLE X BIGINT;
    DECLARE VARIABLE Y BIGINT;
BEGIN
    /* целая часть частного (к нулю); нулевой или NULL делитель это ошибка деления на ноль (UDF с таким делителем роняла сервер 2.5) */
    X = COALESCE(A, 0);
    Y = COALESCE(B, 0);
    RETURN X / Y;
END

-- @helper RFUNC_DZERO
CREATE OR ALTER FUNCTION RFUNC_DZERO (A DOUBLE PRECISION, B DOUBLE PRECISION, C DOUBLE PRECISION)
RETURNS DOUBLE PRECISION
AS
    DECLARE VARIABLE X DOUBLE PRECISION;
    DECLARE VARIABLE Y DOUBLE PRECISION;
BEGIN
    /* A / B, при нулевом B (и NULL) результат C */
    X = COALESCE(A, 0);
    Y = COALESCE(B, 0);
    IF (Y = 0) THEN RETURN COALESCE(C, 0);
    RETURN X / Y;
END

-- @helper RFUNC_BITAND
CREATE OR ALTER FUNCTION RFUNC_BITAND (A INTEGER, B INTEGER)
RETURNS INTEGER
AS
BEGIN
    RETURN BIN_AND(COALESCE(A, 0), COALESCE(B, 0));
END

-- @helper RFUNC_BITOR
CREATE OR ALTER FUNCTION RFUNC_BITOR (A INTEGER, B INTEGER)
RETURNS INTEGER
AS
BEGIN
    RETURN BIN_OR(COALESCE(A, 0), COALESCE(B, 0));
END

-- @helper RFUNC_BITXOR
CREATE OR ALTER FUNCTION RFUNC_BITXOR (A INTEGER, B INTEGER)
RETURNS INTEGER
AS
BEGIN
    RETURN BIN_XOR(COALESCE(A, 0), COALESCE(B, 0));
END

-- @helper RFUNC_BITNOT
CREATE OR ALTER FUNCTION RFUNC_BITNOT (A INTEGER)
RETURNS INTEGER
AS
BEGIN
    RETURN BIN_NOT(COALESCE(A, 0));
END

-- @helper RFUNC_IEQUAL
CREATE OR ALTER FUNCTION RFUNC_IEQUAL (A INTEGER, B INTEGER)
RETURNS INTEGER
AS
BEGIN
    IF (COALESCE(A, 0) = COALESCE(B, 0)) THEN RETURN 1;
    RETURN 0;
END

-- @helper RFUNC_POWER late
CREATE OR ALTER FUNCTION RFUNC_POWER (X DOUBLE PRECISION, Y DOUBLE PRECISION)
RETURNS DOUBLE PRECISION
AS
    DECLARE VARIABLE A DOUBLE PRECISION;
    DECLARE VARIABLE B DOUBLE PRECISION;
    DECLARE VARIABLE R DOUBLE PRECISION;
BEGIN
    /* X в степени Y; NULL это 0. Firebird не принимает отрицательное основание, если показатель не целого типа, даже при целом значении, а UDF считает:
       знак по чётности показателя. Вызывает встроенный POWER, поэтому создаётся после удаления UDF POWER */
    A = COALESCE(X, 0);
    B = COALESCE(Y, 0);
    IF (A < 0 AND B = TRUNC(B)) THEN
    BEGIN
        R = POWER(-A, B);
        IF (B / 2 <> TRUNC(B / 2)) THEN R = -R;
        RETURN R;
    END
    RETURN POWER(A, B);
END

-- @helper RFUNC_CIF
CREATE OR ALTER FUNCTION RFUNC_CIF (C INTEGER, A VARCHAR(16383), B VARCHAR(16383))
RETURNS VARCHAR(16383)
AS
BEGIN
    /* A, если C не ноль, иначе B (NULL в C это 0, NULL в строках это пустая строка) */
    IF (COALESCE(C, 0) = 0) THEN RETURN COALESCE(B, '');
    RETURN COALESCE(A, '');
END

-- @helper RFUNC_RIIF
CREATE OR ALTER FUNCTION RFUNC_RIIF (C INTEGER, A INTEGER, B INTEGER)
RETURNS INTEGER
AS
BEGIN
    IF (COALESCE(C, 0) = 0) THEN RETURN COALESCE(B, 0);
    RETURN COALESCE(A, 0);
END

-- @helper RFUNC_DIF
CREATE OR ALTER FUNCTION RFUNC_DIF (C INTEGER, A DOUBLE PRECISION, B DOUBLE PRECISION)
RETURNS DOUBLE PRECISION
AS
BEGIN
    IF (COALESCE(C, 0) = 0) THEN RETURN COALESCE(B, 0);
    RETURN COALESCE(A, 0);
END

-- @helper RFUNC_C
CREATE OR ALTER FUNCTION RFUNC_C (S VARCHAR(16383))
RETURNS VARCHAR(16383)
AS
BEGIN
    /* строка как есть (NULL это пустая строка); тип результата VARCHAR, а не CHAR: у CHAR пустая строка дополнялась бы пробелами */
    RETURN COALESCE(S, '');
END

-- @helper RFUNC_STRLEN
CREATE OR ALTER FUNCTION RFUNC_STRLEN (S VARCHAR(32765))
RETURNS INTEGER
AS
BEGIN
    RETURN CHAR_LENGTH(COALESCE(S, ''));
END

-- @helper RFUNC_ORD
CREATE OR ALTER FUNCTION RFUNC_ORD (S VARCHAR(16383))
RETURNS SMALLINT
AS
BEGIN
    /* код первого символа (пустая строка и NULL это 0) */
    RETURN ASCII_VAL(COALESCE(S, ''));
END

-- @helper RFUNC_TRIM
CREATE OR ALTER FUNCTION RFUNC_TRIM (S VARCHAR(16383))
RETURNS VARCHAR(16383)
AS
BEGIN
    /* пробелы с обоих концов; у UDF TRIM результат для NULL тоже NULL. Форма both from: иначе имя привязалось бы к ещё объявленной UDF TRIM */
    IF (S IS NULL) THEN RETURN NULL;
    RETURN TRIM(BOTH FROM S);
END

-- @helper RFUNC_LONGTRIM
CREATE OR ALTER FUNCTION RFUNC_LONGTRIM (S VARCHAR(16383))
RETURNS VARCHAR(16383)
AS
BEGIN
    /* у LONGTRIM, в отличие от TRIM, NULL даёт пустую строку */
    RETURN TRIM(BOTH FROM COALESCE(S, ''));
END

-- @helper RFUNC_LTRIM
CREATE OR ALTER FUNCTION RFUNC_LTRIM (S VARCHAR(16383))
RETURNS VARCHAR(16383)
AS
BEGIN
    RETURN TRIM(LEADING FROM COALESCE(S, ''));
END

-- @helper RFUNC_RTRIM
CREATE OR ALTER FUNCTION RFUNC_RTRIM (S VARCHAR(16383))
RETURNS VARCHAR(16383)
AS
BEGIN
    RETURN TRIM(TRAILING FROM COALESCE(S, ''));
END

-- @helper RFUNC_RUPPER
CREATE OR ALTER FUNCTION RFUNC_RUPPER (S VARCHAR(16383))
RETURNS VARCHAR(16383)
AS
BEGIN
    RETURN UPPER(COALESCE(S, ''));
END

-- @helper RFUNC_RLOWER
CREATE OR ALTER FUNCTION RFUNC_RLOWER (S VARCHAR(16383))
RETURNS VARCHAR(16383)
AS
BEGIN
    RETURN LOWER(COALESCE(S, ''));
END

-- @helper RFUNC_STRREPLACE
CREATE OR ALTER FUNCTION RFUNC_STRREPLACE (S VARCHAR(16383), A VARCHAR(8127), B VARCHAR(8127))
RETURNS VARCHAR(16383)
AS
BEGIN
    RETURN REPLACE(COALESCE(S, ''), COALESCE(A, ''), COALESCE(B, ''));
END

-- @helper RFUNC_PADLEFT
CREATE OR ALTER FUNCTION RFUNC_PADLEFT (S VARCHAR(16383), N INTEGER, C VARCHAR(255))
RETURNS VARCHAR(16383)
AS
    DECLARE VARIABLE X VARCHAR(16383);
    DECLARE VARIABLE L INTEGER;
BEGIN
    /* S, дополненная слева символом C до N символов (или обрезанная до N). Как у UDF: отрицательная длина и NULL в длине (это 0) дают пустую строку;
       пустой или NULL заполнитель: строка длиннее или равная N обрезается до N, а если дополнять надо, результат пустая строка */
    X = COALESCE(S, '');
    L = COALESCE(N, 0);
    IF (L < 0) THEN RETURN '';
    IF (C IS NULL OR CHAR_LENGTH(C) = 0) THEN
    BEGIN
        IF (CHAR_LENGTH(X) >= L) THEN RETURN LEFT(X, L);
        RETURN '';
    END
    RETURN LPAD(X, L, C);
END

-- @helper RFUNC_PADRIGHT
CREATE OR ALTER FUNCTION RFUNC_PADRIGHT (S VARCHAR(16383), N INTEGER, C VARCHAR(255))
RETURNS VARCHAR(16383)
AS
    DECLARE VARIABLE X VARCHAR(16383);
    DECLARE VARIABLE L INTEGER;
BEGIN
    /* S, дополненная справа символом C до N символов (или обрезанная до N). Как у UDF: отрицательная длина и NULL в длине (это 0) дают пустую строку;
       пустой или NULL заполнитель: строка длиннее или равная N обрезается до N, а если дополнять надо, остаётся как есть (у PADLEFT в этом случае пустая строка) */
    X = COALESCE(S, '');
    L = COALESCE(N, 0);
    IF (L < 0) THEN RETURN '';
    IF (C IS NULL OR CHAR_LENGTH(C) = 0) THEN
    BEGIN
        IF (CHAR_LENGTH(X) >= L) THEN RETURN LEFT(X, L);
        RETURN X;
    END
    RETURN RPAD(X, L, C);
END

-- @helper RFUNC_CREATEGUID
CREATE OR ALTER FUNCTION RFUNC_CREATEGUID ()
RETURNS VARCHAR(36)
AS
BEGIN
    RETURN LOWER(UUID_TO_CHAR(GEN_UUID()));
END

-- @helper RFUNC_MD5SUM
CREATE OR ALTER FUNCTION RFUNC_MD5SUM (S VARCHAR(16383))
RETURNS VARCHAR(32)
AS
BEGIN
    /* MD5 строки заглавными шестнадцатеричными цифрами; нужен Firebird 4.0 (CRYPT_HASH) */
    RETURN HEX_ENCODE(CRYPT_HASH(COALESCE(S, '') USING MD5));
END

-- @helper RFUNC_B_PUT_SEGMENT
CREATE OR ALTER FUNCTION RFUNC_B_PUT_SEGMENT (S VARCHAR(32765))
RETURNS BLOB SUB_TYPE TEXT
AS
BEGIN
    RETURN CAST(COALESCE(S, '') AS BLOB SUB_TYPE TEXT);
END

-- @helper RFUNC_B_TOTAL_LENGTH
CREATE OR ALTER FUNCTION RFUNC_B_TOTAL_LENGTH (B BLOB SUB_TYPE TEXT)
RETURNS INTEGER
AS
BEGIN
    RETURN COALESCE(CHAR_LENGTH(B), 0);
END
