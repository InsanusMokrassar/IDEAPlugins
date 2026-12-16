# Плагины для OpenIDEA

Все три плагина собираются отдельно для **OpenIDEA 0.1.60+, Plugin API 1.23**.
Каждый `.oiplugin` содержит свой JVM-анализатор и библиотеки. Указывать путь к анализатору,
скачивать CLI или распаковывать его вручную не требуется. IntelliJ IDEA для работы не нужна.

| Пакет | Возможности |
| --- | --- |
| `navigation-flow-diagram-openidea-0.1.2.oiplugin` | Диаграмма `dev.inmo.navigation`, переходы к исходникам, экспорт Mermaid |
| `koin-dependency-navigation-openidea-1.0.4.oiplugin` | Определения и получения Koin, qualifiers, обёртки, переходы и gutter-маркеры |
| `function-call-graph-openidea-0.1.2.oiplugin` | Статически разрешённые вызовы Java/Kotlin, входящие и исходящие связи, ссылки на функции |

## Установка

1. В OpenIDEA выберите **Settings → Plugins → Install Plugin from Package File…**
   и установите нужный `.oiplugin`.
2. Разрешите запрашиваемые возможности, включая `process:java`. Нужна **Java 17+**.
   Исполняемый файл Java выбирается в разрешениях плагина OpenIDEA.
3. Откройте проект и сохраните исходники. Вызовите соответствующую команду **Show…**
   через Find Action, меню Tools или контекстное меню редактора.

При первом анализе плагин подготовит свой приватный кэш. В следующих запусках он проверяет
и переиспользует его; неполный или повреждённый кэш восстанавливается автоматически.
Пакеты включают компиляторные библиотеки, поэтому их размер составляет примерно 61 MiB
для навигации и 129 MiB для каждого семантического плагина. Java в пакет не входит.

## Проект Koin / Function Call Graph

Для точного разрешения типов нужны исходники и **compile classpath каждого source set**.
После открытия Gradle-проекта:

1. В окне плагина нажмите **Project setup**.
2. Скопируйте показанную команду и выполните её в терминале из корня проекта.
   Она использует Gradle Wrapper проекта и входящий в плагин init script:
   `./gradlew --init-script '<путь, показанный плагином>' exportOpenIdeaAnalysis --no-configuration-cache`.
3. Нажмите **Refresh**. Для графа вызовов сначала поставьте курсор на функцию или вызов.

Экспорт создаёт `.openidea/analysis.json`: source roots, упорядоченные classpath и связи
между модулями. Он разрешает зависимости через Gradle, но не запускает компиляцию или генерацию
исходников. Уже настроенные generated source roots учитываются; если нужны сгенерированные
файлы или локальные JAR-зависимости, сначала создайте их обычными задачами проекта.
Повторите экспорт после изменения зависимостей, source sets или build scripts.
Модель содержит локальные пути к зависимостям — её не следует переносить на другую машину.

Поддерживаются Java, Kotlin/JVM и JVM-компиляции Kotlin Multiplatform с их common-исходниками.
Если у KMP-проекта несколько JVM targets, добавьте к команде `-Popenidea.jvmTarget=<имя>`.
Это анализ выбранной JVM-компиляции; Native/JS, Android variants и included builds
автоматически не импортируются. Для другой системы сборки можно подготовить явную модель:

```json
{
  "formatVersion": 1,
  "modules": [
    {
      "name": "main",
      "sourceRoots": ["src/main/kotlin", "src/main/java"],
      "classpath": ["/absolute/path/to/dependency.jar"],
      "dependencies": [],
      "test": false
    }
  ]
}
```

`dependencies` ссылается на имена других модулей этой модели; classpath сохраняет порядок.
Source roots должны находиться внутри открытого проекта. Тестовые модули включаются настройкой
**Include test sources**. Настройка **Project model** позволяет выбрать другой относительный путь;
пустое значение использует `.openidea/analysis.json` автоматически.
Папки с исходниками без Gradle/Maven build files можно анализировать без модели и внешних библиотек.
Неразрешённые обращения не заменяются совпадениями по имени.

Navigation Flow Diagram использует свой синтаксический анализатор и экспорта модели не требует.

## Работа со снимками

Анализ читает сохранённые файлы. После изменений используйте **Refresh**; старые переходы
блокируются. SHA-256 текстов, реально прочитанных анализатором, сверяются с редактором до показа
результата. Перед переходом дополнительно проверяется целевой файл и конфигурация проекта.
Окна разных проектов изолированы. После выгрузки неактивного плагина нужен новый Refresh.

Действует лимит задачи OpenIDEA в 60 секунд и лимит результата 6 MiB. Очень большие проекты
могут потребовать уменьшить выбранные source sets. Удалённые проекты пока не проверены:
приватный кэш плагина и Java должны быть доступны в окружении запуска процесса проекта.

Подробности интерфейсов: [Navigation Flow Diagram](../navigation-flow-diagram/openidea-plugin/README.md),
[Koin Dependency Navigation](../koin-dependency-navigation/openidea-plugin/README.md),
[Function Call Graph](../function-call-graph/openidea-plugin/README.md).

## Сборка и проверки

Нужны JDK 25 для общей Gradle-конфигурации, JDK 17 для JVM-анализаторов,
Rust с `wasm32-wasip2`, Node.js и Python 3 для проверок. Rust SDK закреплён на теге `v0.1.60`.
Собранные компоненты используют Plugin API 1.23 и требуют OpenIDEA 0.1.60 или новее;
манифесты указывают `engines.openidea = "^1.23"`. Пакеты для прежнего API 1.6
нужно собирать с прежней версией SDK.

```bash
rustup target add wasm32-wasip2
./build-openidea-plugins.sh
```

Результат — ровно три текущих `.oiplugin` в `local.openidea/`. Отдельные пакеты также находятся
в `<плагин>/openidea-plugin/build/distributions/`. Скрипт принимает аргументы Gradle,
например `-PlocalIdePath=/path/to/intellij-idea`. Для одной навигации сохранён
`./build-openidea-plugin.sh`; отдельная задача каждого адаптера — `:…:openidea-plugin:buildPlugin`.
Сборка IntelliJ ZIP и каталог `local.dists` не требуют Rust.

```bash
./gradlew :openidea:analyzer:test :openidea:bootstrap:check \
  :navigation-flow-diagram:analyzer:test :navigation-flow-diagram:cli:test
for plugin in navigation-flow-diagram koin-dependency-navigation function-call-graph; do
  cargo test --locked --manifest-path "$plugin/openidea-plugin/Cargo.toml"
  node --test "$plugin"/openidea-plugin/web/*.test.mjs
  openidea-plugin check "$plugin/openidea-plugin/build/plugin"
done
cargo test --locked --manifest-path openidea/runtime/Cargo.toml
python3 openidea/tests/bundle-smoke.py
python3 -m unittest discover -s openidea/gradle -p '*_test.py' -v
node openidea/tests/verify-wasm.mjs */openidea-plugin/build/plugin/dist/plugin.wasm
```

Проверка экспортера использует отдельные временные Gradle-проекты и кэшированный Gradle 9.5
(другой путь можно задать через `GRADLE_EXECUTABLE`). JVM-тесты проверяют реальные разрешения Koin/MicroUtils,
Java↔Kotlin, перегрузки, области модулей и позиции. Bootstrap проверяется настоящей Java,
включая восстановление кэша. Официальный валидатор OpenIDEA проверяет пакеты и совместимость API.

Workflow **Build OpenIDEA plugins** собирает и проверяет три пакета, затем сохраняет их
в artifact `idea-plugins-openidea`. Его можно запустить вручную или вызвать из общего
**Package IDEAPlugins**. Общий workflow параллельно собирает IntelliJ-пакеты и затем
объединяет оба результата в один ZIP с папками `intellij/` и `openidea/` для GitHub Release.
Отдельный запуск OpenIDEA workflow релиз не публикует.

Официальные источники: [OpenIDEA v0.1.60](https://github.com/l0ng-ai/openidea/releases/tag/v0.1.60),
[Plugin SDK](https://github.com/l0ng-ai/openidea/tree/v0.1.60/sdk/rust/openidea-plugin).
