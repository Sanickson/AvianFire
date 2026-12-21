# Параметры транзакции Firebird (TPB): флаги и что с чем сочетается

Сняты 10.11.2026 на сервере 2.5.9 (Jaybird 5.0.13) и 5.0.1 (Jaybird 6.0.6) пробами на временных базах: каждый флаг сам по себе и каждая пара флагов в одной транзакции (какие принимает сервер, что получилось по `MON$TRANSACTIONS`). Список кодов взят из драйверов (`ISCConstants` Jaybird 5, `TpbItems` Jaybird 6). Назначение редких флагов: [Firebird 5.0 Language Reference, SET TRANSACTION](https://fb5doc.tetrasys.fi/The_Firebird_5.0_Language_Reference/fblangref50-transacs/fblangref50-transacs-statements/fblangref50-transacs-settransac/fblangref50-transacs-settransac-params/fblangref50-transacs-settransac-iso/fblangref50-transacs-settransac-restartreqs), [Language Reference 2.5, SET TRANSACTION](https://www.firebirdsql.org/refdocs/langrefupd25-set-trans.html), [Jaybird `TransactionParameterBuffer`](https://www.firebirdsql.org/docs/drivers/java/3.0.x/docs/org/firebirdsql/gds/TransactionParameterBuffer.html). Приложение пока использует часть флагов (см. `TxSettings.kt`).

## Список флагов

| Код | Флаг | Группа | Что делает | Версия |
|---|---|---|---|---|
| 1 | `isc_tpb_consistency` | изоляция | Snapshot Table Stability: таблицы, к которым обратилась транзакция, блокируются от записи другими | все |
| 2 | `isc_tpb_concurrency` | изоляция | Snapshot: одна картина данных на всю транзакцию (по умолчанию, если изоляция не указана) | все |
| 15 | `isc_tpb_read_committed` | изоляция | Read Committed: видны чужие подтверждённые изменения | все |
| 17 | `isc_tpb_rec_version` | вариант Read Committed | при чужой неподтверждённой записи читать последнюю подтверждённую версию | все (на 4.0+ сервер приводит к Read Consistency) |
| 18 | `isc_tpb_no_rec_version` | вариант Read Committed | при чужой неподтверждённой записи ждать (если не `nowait`) | все (на 4.0+ так же) |
| 22 | `isc_tpb_read_consistency` | вариант Read Committed | оператор видит данные на момент своего начала, при конфликте обновления перезапускается | только 4.0+ (на 2.5: «invalid format») |
| 6 | `isc_tpb_wait` | блокировки | при занятой строке ждать (по умолчанию) | все |
| 7 | `isc_tpb_nowait` | блокировки | при занятой строке сразу ошибка | все |
| 21 | `isc_tpb_lock_timeout` + число | блокировки | ждать не дольше N секунд, потом ошибка (только вместе с `wait`) | все, с 2.0 |
| 8 | `isc_tpb_read` | доступ | только чтение | все (Jaybird 6 из своего TPB этот флаг игнорирует, нужен `Connection.setReadOnly`) |
| 9 | `isc_tpb_write` | доступ | чтение и запись (по умолчанию) | все (то же) |
| 14 | `isc_tpb_ignore_limbo` | самостоятельный | игнорировать записи «зависших» (limbo) транзакций; нужен в основном утилите `gfix` | все |
| 16 | `isc_tpb_autocommit` | самостоятельный | сервер сам делает `COMMIT RETAIN` после каждого оператора | все |
| 19 | `isc_tpb_restart_requests` | самостоятельный | перезапустить запросы соединения под этой транзакцией (служебный) | все |
| 20 | `isc_tpb_no_auto_undo` | самостоятельный | не вести журнал отката: быстрее на больших загрузках, откат только помечает транзакцию; у транзакции без изменений игнорируется | все |
| 10, 11 | `isc_tpb_lock_read`, `isc_tpb_lock_write` + имя таблицы | резервирование таблицы | заранее заблокировать таблицу на чтение или запись; сразу за именем идёт вид блокировки | все |
| 3, 4, 5 | `isc_tpb_shared`, `isc_tpb_protected`, `isc_tpb_exclusive` | вид блокировки при резервировании | общая, защищённая, исключительная | все |
| 12, 13 | `isc_tpb_verb_time`, `isc_tpb_commit_time` | — | устарели | — |
| 23 | `isc_tpb_at_snapshot_number` + число | — | Snapshot на заданном номере транзакции | 4.0+, только в Jaybird 6 |
| 1, 3 | `isc_tpb_version1`, `isc_tpb_version3` | заголовок | версия формата TPB; драйвер ставит сам | — |

## Правила, которые проверяет сервер

Правила получены из ответов сервера (тексты ошибок «Option … is not valid if … was used previously in TPB»), одинаково на 2.5.9 и 5.0.1, если не указано иное.

1. **Изоляция: не больше одной** из `consistency`, `concurrency`, `read_committed`. Без изоляции сервер берёт Snapshot (`concurrency`).
2. **`rec_version`, `no_rec_version`, `read_consistency` только вместе с `read_committed`** и друг с другом не сочетаются (из них не больше одного). Сам `read_committed` без варианта: на 2.5 это `no_rec_version`, на 5.0 Read Consistency. Порядок `rec_version` и `read_committed` значения не имеет.
3. **Блокировки: `wait` и `nowait` взаимоисключающие**; `lock_timeout` только с `wait`. Порядок значим: «`nowait` после `lock_timeout`», «`wait` после `nowait`», «`lock_timeout` после `nowait`» сервер отвергает.
4. **Доступ: `read` и `write` взаимоисключающие**; на 2.5 порядок значим («`read` после `write`» отвергается). Jaybird 6 эти флаги из своего TPB выбрасывает, поэтому ошибки не будет, но и действия тоже.
5. **`ignore_limbo`, `autocommit`, `restart_requests`, `no_auto_undo`** сочетаются со всем.
6. **Резервирование таблиц** (`lock_read` или `lock_write`, имя таблицы, затем `shared`, `protected` или `exclusive`) принимается при любой изоляции, все шесть сочетаний (проверено только приём TPB, не поведение блокировок).

## Перекрёстные таблицы

Обозначения: ✓ сочетаются; ✗и две изоляции; ✗R нужен `read_committed`; ✗д варианты Read Committed взаимоисключающие; ✗в конфликт `wait`, `nowait`, `lock_timeout`; ✗р конфликт `read` и `write`; ✗ф сервер не знает флага (2.5); ≈ принимается, но Jaybird 6 флаги доступа игнорирует; ○ принимается, но без `read_committed` не действует.

### Firebird 2.5.9

| |1|2|3|4|5|6|7|8|9|10|11|12|13|14|15|
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
|1. consistency|·|✗и|✗и|✗R|✗R|✗ф|✓|✓|✓|✓|✓|✓|✓|✓|✓|
|2. concurrency|✗и|·|✗и|✗R|✗R|✗ф|✓|✓|✓|✓|✓|✓|✓|✓|✓|
|3. read_committed|✗и|✗и|·|✓|✓|✗ф|✓|✓|✓|✓|✓|✓|✓|✓|✓|
|4. rec_version|✗R|✗R|✓|·|✗д|✗ф|✗R|✗R|✗R|✗R|✗R|✗R|✗R|✗R|✗R|
|5. no_rec_version|✗R|✗R|✓|✗д|·|✗ф|✗R|✗R|✗R|✗R|✗R|✗R|✗R|✗R|✗R|
|6. read_consistency|✗ф|✗ф|✗ф|✗ф|✗ф|·|✗ф|✗ф|✗ф|✗ф|✗ф|✗ф|✗ф|✗ф|✗ф|
|7. wait|✓|✓|✓|✗R|✗R|✗ф|·|✗в|✓|✓|✓|✓|✓|✓|✓|
|8. nowait|✓|✓|✓|✗R|✗R|✗ф|✗в|·|✗в|✓|✓|✓|✓|✓|✓|
|9. lock_timeout|✓|✓|✓|✗R|✗R|✗ф|✓|✗в|·|✓|✓|✓|✓|✓|✓|
|10. read|✓|✓|✓|✗R|✗R|✗ф|✓|✓|✓|·|✗р|✓|✓|✓|✓|
|11. write|✓|✓|✓|✗R|✗R|✗ф|✓|✓|✓|✗р|·|✓|✓|✓|✓|
|12. ignore_limbo|✓|✓|✓|✗R|✗R|✗ф|✓|✓|✓|✓|✓|·|✓|✓|✓|
|13. autocommit|✓|✓|✓|✗R|✗R|✗ф|✓|✓|✓|✓|✓|✓|·|✓|✓|
|14. restart_requests|✓|✓|✓|✗R|✗R|✗ф|✓|✓|✓|✓|✓|✓|✓|·|✓|
|15. no_auto_undo|✓|✓|✓|✗R|✗R|✗ф|✓|✓|✓|✓|✓|✓|✓|✓|·|

### Firebird 5.0.1

| |1|2|3|4|5|6|7|8|9|10|11|12|13|14|15|
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
|1. consistency|·|✗и|✗и|✗R|✗R|✗R|✓|✓|✓|✓|✓|✓|✓|✓|✓|
|2. concurrency|✗и|·|✗и|✗R|✗R|✗R|✓|✓|✓|✓|✓|✓|✓|✓|✓|
|3. read_committed|✗и|✗и|·|✓|✓|✓|✓|✓|✓|✓|✓|✓|✓|✓|✓|
|4. rec_version|✗R|✗R|✓|·|✗д|✗д|✗R|✗R|✗R|✗R|✗R|✗R|✗R|✗R|✗R|
|5. no_rec_version|✗R|✗R|✓|✗д|·|✗д|✗R|✗R|✗R|✗R|✗R|✗R|✗R|✗R|✗R|
|6. read_consistency|✗R|✗R|✓|✗д|✗д|·|○|○|○|○|○|○|○|○|○|
|7. wait|✓|✓|✓|✗R|✗R|○|·|✗в|✓|✓|✓|✓|✓|✓|✓|
|8. nowait|✓|✓|✓|✗R|✗R|○|✗в|·|✗в|✓|✓|✓|✓|✓|✓|
|9. lock_timeout|✓|✓|✓|✗R|✗R|○|✓|✗в|·|✓|✓|✓|✓|✓|✓|
|10. read|✓|✓|✓|✗R|✗R|○|✓|✓|✓|·|≈|✓|✓|✓|✓|
|11. write|✓|✓|✓|✗R|✗R|○|✓|✓|✓|≈|·|✓|✓|✓|✓|
|12. ignore_limbo|✓|✓|✓|✗R|✗R|○|✓|✓|✓|✓|✓|·|✓|✓|✓|
|13. autocommit|✓|✓|✓|✗R|✗R|○|✓|✓|✓|✓|✓|✓|·|✓|✓|
|14. restart_requests|✓|✓|✓|✗R|✗R|○|✓|✓|✓|✓|✓|✓|✓|·|✓|
|15. no_auto_undo|✓|✓|✓|✗R|✗R|○|✓|✓|✓|✓|✓|✓|✓|✓|·|

Одиночные флаги: `rec_version` и `no_rec_version` без `read_committed` отвергаются (✗R); на 5.0 `read_consistency` один принимается, но действия не имеет (○, транзакция остаётся Snapshot).

## Что из этого следует для настроек в приложении

Допустимые наборы флагов складываются из независимых выборов, каждый из которых из своей группы:

- изоляция: Snapshot, Snapshot Table Stability, Read Committed (+ вариант: `rec_version`, `no_rec_version`, на 4.0+ `read_consistency`);
- блокировки: `wait` (+ `lock_timeout`), `nowait`;
- доступ: чтение или запись (через `Connection.setReadOnly`, а не через TPB, из-за Jaybird 6);
- самостоятельные галочки: `no_auto_undo`, `ignore_limbo`, `restart_requests` (`autocommit` приложению не нужен);
- резервирование таблиц: список (таблица, `lock_read` или `lock_write`, вид).

Ручной ввод списка флагов не нужен: недопустимое сочетание в таких виджетах (выпадающие списки и галочки по группам) собрать нельзя, а итоговые параметры в записи `isc_tpb_*` показываются только для чтения.
