# Koin Dependency Navigation для OpenIDEA

Версия **1.0.4**, идентификатор `dev.inmo.openidea.koin.dependency.navigation`.
JVM-анализатор внутри `.oiplugin` использует общий с IntelliJ-плагином `DiResolver`:
типы, qualifiers, bindings, исходные обёртки и адаптер MicroUtils сохраняют ту же семантику.

Установка и экспорт зависимостей Gradle описаны в [общей инструкции](../../openidea/README.md).
После установки откройте **Show Koin Dependencies**, выполните **Project setup** для Gradle-проекта
и нажмите **Refresh**. Нужна Java 17+; путь к анализатору настраивать не нужно.

В окне видны определения и получения, найденные связи, qualifiers и диагностика.
Выберите запись, чтобы открыть её исходник или перейти к одному из кандидатов.
Поиск фильтрует записи. **Navigate Koin Dependency** в контекстном меню работает у текущего курсора;
если кандидатов несколько, появляется список выбора.

После Refresh появляются gutter-маркеры. Их запрос читает готовый снимок и не запускает Java.
Правки делают снимок устаревшим; перед навигацией нужно сохранить файлы и обновить индекс.
Тестовые source sets включаются отдельной настройкой.

Без корректного classpath неразрешённые DI-вызовы попадают в диагностику.
Совпадение имени функции само по себе не создаёт связь. Ограничения статического сопоставления
описаны в [README Koin-плагина](../README.md).

```bash
./gradlew :koin-dependency-navigation:openidea-plugin:buildPlugin
```

Пакет: `koin-dependency-navigation/openidea-plugin/build/distributions/koin-dependency-navigation-openidea-1.0.4.oiplugin`.
