# Navigation Flow Diagram для OpenIDEA

Версия **0.1.2**, идентификатор `dev.inmo.openidea.navigation.flow.diagram`.
Использует тот же Kotlin PSI-анализатор, что и IntelliJ-плагин и standalone CLI.

Установите `navigation-flow-diagram-openidea-0.1.2.oiplugin` в OpenIDEA 0.1.60+
и разрешите Java 17+. **Анализатор уже внутри пакета**: поле Analyzer directory больше не нужно.
Откройте проект, сохраните файлы, вызовите **Show Navigation Flow Diagram** и нажмите **Refresh**.
Экспортировать Gradle-модель для этого плагина не требуется.

[Общая инструкция установки и сборки](../../openidea/README.md).

## Возможности

- Интерактивная диаграмма конфигураций и View. Сплошные стрелки — переходы, пунктирные — вложенные View.
- Фильтр экрана, масштаб и перемещение, переходы к объявлениям, регистрациям и всем местам вызова.
- Список неразрешённых случаев. Конечный экран для `pop` и других обратных операций не придумывается.
- Копирование и экспорт видимого графа в Mermaid; интерфейс работает без сетевых запросов.
- Настройка **Include test sources** включает тесты; после её изменения нужен Refresh.

Граф — снимок сохранённых `.kt`/`.kts`. После правок переходы блокируются до обновления.
Перед показом результата сверяются хеши всех прочитанных исходников, перед переходом — целевой файл.
Автоматической фоновой переиндексации и навигационных gutter-маркеров пока нет.
Лимиты задачи OpenIDEA — 60 секунд и 6 MiB JSON.

Поддержанные операции и ограничения анализа описаны в [README анализатора](../README.md).

## Сборка

Из корня репозитория:

```bash
./build-openidea-plugin.sh
```

Результат: `navigation-flow-diagram/openidea-plugin/build/distributions/navigation-flow-diagram-openidea-0.1.2.oiplugin`.
Задачи `buildPlugin` и совместимый alias `bundleOpenIdea` теперь собирают один самодостаточный `.oiplugin`.
Отдельный ZIP с CLI для установки не нужен.

Для дополнительного теста протокола с самостоятельным CLI:

```bash
./gradlew :navigation-flow-diagram:cli:installDist
cargo test --locked --manifest-path navigation-flow-diagram/openidea-plugin/Cargo.toml real_cli_round_trip -- --ignored
```
