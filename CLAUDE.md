# AvianFire

Кроссплатформенный клиент для Firebird 3.0+ (2.5 через второй драйвер Jaybird 5): удобный инструмент для повседневной работы автора, открытый для всех. Kotlin (JVM), Swing + FlatLaf, RSyntaxTextArea, Jaybird 6; один дистрибутив с JVM, без нативного `fbclient`. Лицензия Apache-2.0.

## Документы
- `docs/SPEC.md`: функционал и приоритеты (читать в начале работы).
- `docs/NUANCES.md`: нюансы Firebird, драйвера и приложения.
- `docs/HOTKEYS.md`: горячие клавиши (на macOS только Cmd; новые сочетания добавлять пунктами меню в `MainWindow.buildMenu` и в этот файл).
- `docs/TRANSACTIONS.md`: параметры транзакций Firebird и их сочетаемость.

## Сборка и тесты
- Нужен JDK 17. macOS/Linux: `JAVA_HOME=$(/usr/libexec/java_home -v 17) ./gradlew run | test | build`; Windows: `.\gradlew.bat run | test | build`.
- Упаковка: `./gradlew packageApp` (jlink + jpackage, только под ту ОС, где запущена). Версия: `version` в `build.gradle.kts`.
- Тесты `*ScratchTest` и `*CorpusTest` требуют живой Firebird и переменных `AVF_*`; без них пропускаются. Для проверок с DDL использовать временную базу, не рабочую.

## Правила кода
- Строки интерфейса только через `t("ключ")`, ключи добавлять в оба файла `src/main/resources/i18n/messages*.properties`.
- Код не должен зависеть от `org.firebirdsql.*` напрямую (кроме `DbTools.kt`): работа через `Engine`.
- Редакторы кода создавать через `CodeEditor`, не через `RSyntaxTextArea`.
- Новые модальные окна: `JDialog(Ui.modalOwner(owner), …)` с `setLocationRelativeTo(owner)` (мигание окон на macOS, см. `docs/NUANCES.md`).
- Не трогать боевые базы и не выполнять DDL без явной просьбы.
