# IDEAPlugins

Три плагина для **IntelliJ IDEA 2026.3 (263.7307.200)** в одном Gradle-проекте.
У каждого плагина свой идентификатор, версия и установочный ZIP.

Общая Gradle group — `dev.inmo`. Пакеты кода и идентификаторы используют префикс `dev.inmo.idea`:
`dev.inmo.idea.koin.dependency.navigation`, `dev.inmo.idea.navigation.flow.diagram`,
`dev.inmo.idea.function.call.graph`.

| Папка | Плагин | ZIP в `local.dists` |
| --- | --- | --- |
| [`koin-dependency-navigation`](koin-dependency-navigation/README.md) | Переходы между регистрациями и получениями зависимостей Koin | `koin-dependency-navigation-1.0.4.zip` |
| [`navigation-flow-diagram`](navigation-flow-diagram/README.md) | Переходы и диаграмма `dev.inmo.navigation`; также самостоятельный CLI | `navigation-flow-diagram-0.1.2.zip` |
| [`function-call-graph`](function-call-graph/README.md) | Диаграмма вызовов Kotlin/JVM и Java | `function-call-graph-0.1.2.zip` |

Для **OpenIDEA 0.1.43+** есть отдельные версии всех трёх плагинов.
Сборка — `./build-openidea-plugins.sh`, результат — три `.oiplugin` в `local.openidea/`.
Анализаторы и библиотеки включены в пакеты; путь к CLI указывать не нужно. Нужна Java 17+.
Koin и Function Call Graph используют экспортированную модель source sets и зависимостей проекта.
Установка, команда **Project setup**, возможности и проверки описаны в [инструкции OpenIDEA](openidea/README.md).

## Собрать все плагины

Нужны **JDK 25**, **JDK 17** для анализатора/CLI Navigation Flow Diagram и Bash для скрипта.
Настройте `JAVA_HOME` на JDK 25. Единственный Gradle Wrapper 9.5.0 находится в корне:

```bash
./build-plugins.sh
```

Скрипт работает из любого текущего каталога и передаёт аргументы в Gradle.
Он запускает `collectPluginZips`, которая собирает ровно три плагина и обновляет `local.dists/`.
Архив CLI и ZIP от прежних сборок в выборку не попадают: используются выходы задач `buildPlugin`.
Старые ZIP в `local.dists` удаляются только после успешной сборки всех трёх; прочие файлы сохраняются.

По умолчанию Gradle загружает IDEA 2026.3. Для установленной IDE:

```bash
IDEA_PATH=/path/to/intellij-idea
JAVA_HOME="$IDEA_PATH/jbr" ./build-plugins.sh -PlocalIdePath="$IDEA_PATH"
```

`localIdePath` применяется ко всем трём плагинам. В Windows без Bash можно запустить
`gradlew.bat collectPluginZips`. Папка `local.dists`, а также любые файлы и папки с именем
`local.*` на любой глубине игнорируются корневым `.gitignore`.

Установите каждый ZIP через **Settings → Plugins → ⚙ → Install Plugin from Disk**.
Это три самостоятельных плагина, которые можно включать и обновлять по отдельности.
При переходе с прежних идентификаторов удалите старые плагины: новые устанавливаются отдельно.

## Проверки и разработка

Все команды выполняются из корня репозитория:

```bash
# Тесты IntelliJ-плагинов и Navigation CLI, проверка структуры и Plugin Verifier.
./gradlew :check

# Те же проверки вместе со сборкой ZIP в local.dists.
./build-plugins.sh :check

# Работа с отдельным плагином.
./gradlew :koin-dependency-navigation:buildPlugin
./gradlew :navigation-flow-diagram:idea-plugin:runIde
./gradlew :function-call-graph:test

# Самостоятельный CLI: JDK 17+, не входит в local.dists.
./gradlew :navigation-flow-diagram:cli:installDist
```

При необходимости добавьте `-PlocalIdePath=/path/to/intellij-idea` к любой команде.
`./gradlew :build` также выполняет общие проверки и собирает три IntelliJ ZIP.
Двоеточие выбирает корневую задачу: `:check` не запускает отдельные OpenIDEA-проверки.
Отчёты тестов находятся в `<модуль>/build/reports/tests/test/`, отчёты совместимости —
в `<модуль>/build/reports/pluginVerifier/`. У каждого плагина отдельная IDE sandbox.

## Общая конфигурация

- `gradle.properties` — версия IDEA, диапазон совместимости `263.7307–263.*`, JDK 25
  для плагинов и независимая версия общего архива `bundleVersion`.
- `gradle/libs.versions.toml` — версии Kotlin, IntelliJ Platform Gradle Plugin и библиотек.
- `build.gradle.kts` — общие репозитории, SDK, toolchain, тесты, Plugin Verifier и сбор ZIP.
- `settings.gradle.kts` — состав модулей.
- `koin-dependency-navigation/build.gradle.kts`, `navigation-flow-diagram/build.gradle.kts` и
  `function-call-graph/build.gradle.kts` — независимые версии плагинов.

У Navigation Flow Diagram сохранены `analyzer`, `cli` и `idea-plugin`. Анализатор и CLI используют
JDK 17; Kotlin compiler остаётся `compileOnly` для анализатора и не включается в ZIP плагина.
Общая конфигурация не добавляет зависимостей между тремя плагинами.

## GitHub Actions и публикация

Сборка разделена на три workflow:

- **Build IntelliJ IDEA plugins** (`intellij.yml`) проверяет и собирает три IntelliJ ZIP,
  затем сохраняет их в artifact `idea-plugins-intellij`.
- **Build OpenIDEA plugins** (`openidea.yml`) проверяет и собирает три самодостаточных
  `.oiplugin`, затем сохраняет их в artifact `idea-plugins-openidea`.
- **Package IDEAPlugins** (`package.yml`) при push в `main` или ручном запуске на `main`
  вызывает первые два workflow параллельно. Задача `bundle` ждёт успеха обоих,
  скачивает их артефакты из этого же запуска и создаёт общий ZIP без повторной сборки.

Оба платформенных workflow можно запускать вручную отдельно. Такой запуск сохраняет только
пакеты выбранной IDE; GitHub Release создаёт общий workflow. Все Actions artifacts хранятся
14 дней, отчёты неудачных проверок — 7 дней. Сборки и упаковка относятся к одному коммиту;
артефакты других запусков не подмешиваются.

Общий архив `IDEAPlugins-1.1.0.zip` содержит:

```text
intellij/
  koin-dependency-navigation-1.0.4.zip
  navigation-flow-diagram-0.1.2.zip
  function-call-graph-0.1.2.zip
openidea/
  koin-dependency-navigation-openidea-1.0.4.oiplugin
  navigation-flow-diagram-openidea-0.1.2.oiplugin
  function-call-graph-openidea-0.1.2.oiplugin
```

Имя архива и GitHub Release берётся из `GITHUB_REPOSITORY`, версия — из `bundleVersion`
в корневом `gradle.properties`. Версии отдельных плагинов независимы.
Этот же ZIP сохраняется в Actions без дополнительной ZIP-обёртки и публикуется в
GitHub Release **IDEAPlugins 1.1.0** с тегом `IDEAPlugins-v1.1.0`.
Для установки распакуйте общий архив и выберите пакеты из папки своей IDE.

Локальная сборка такого же архива:

```bash
./build-plugins.sh
./build-openidea-plugins.sh
GITHUB_REPOSITORY=InsanusMokrassar/IDEAPlugins python3 .github/scripts/package_plugins.py
```

Результат: `build/distributions/IDEAPlugins-1.1.0.zip`. Исходные платформенные пакеты остаются
в `local.dists/` и `local.openidea/`. Упаковка требует ровно три ожидаемых plugin ID для каждой
IDE, сохраняет байты пакетов без изменений и фиксирует метаданные ZIP для воспроизводимого SHA-256.
Если одна сборка не удалась или набор пакетов неполон, общий архив не публикуется.

Теги и опубликованные ZIP не заменяются. Новый состав общего архива получил `bundleVersion=1.1.0`;
выпущенный `IDEAPlugins-v1.0.0` и прежние релизы Koin `v…` сохраняются.
Повторный запуск того же коммита проверяет SHA-256 существующего архива; другой коммит или
содержимое требуют новой `bundleVersion`. Незавершённый draft можно завершить только при
совпадающем теге и отсутствии конфликта assets. Публикации выполняются последовательно;
устаревший коммит не публикуется поверх нового `main`.

Проверки публикации без сети:

```bash
python3 -m unittest discover -s .github/scripts -p 'test_*.py'
```

Gradle Wrapper проверяет SHA-256 дистрибутива. Подробности работы и ограничения каждого плагина
описаны в README соответствующей папки.
