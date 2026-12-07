# jnav

**Показывает ИИ-агенту реальный код Java-библиотек — в тех версиях, которые подключены к проекту.**

jnav — MCP-сервер и CLI. Агент получает классы, методы и ресурсы jar-зависимостей проекта (в том числе внутренних
библиотек компании) и классов JDK. Classpath берётся из сборки Gradle или Maven, поэтому ответ совпадает с тем, что
видит компилятор, а не с тем, что помнит модель. Без IDE и сетевых сервисов: всё работает локально.

[English version](https://github.com/mswindu/jnav/blob/main/README.md)

## Зачем

Агент пишет код по памяти: метод переименован две версии назад, такой перегрузки нет, метод JDK новее версии Java
проекта. Компиляция падает, агент угадывает снова. jnav замыкает этот цикл:

- **Один вызов, неточный ввод.** `RestClient`, `RestClient.Builder.baseUrl`, `ObjectMapper.readValue(String, Class)`,
  `new ObjectMapper` — простые и полные имена, с типами параметров и без.
- **Настоящий код.** Из `*-sources.jar` или `src.zip` JDK; декомпиляция (Vineflower), если исходников нет.
- **Точные версии.** Classpath — из самой сборки, отдельно для каждой сборки в workspace из нескольких репозиториев.
  Разные версии одной библиотеки в разных сборках показываются явно.
- **Учёт версии Java.** API JDK сверяется с версией, под которую собирается проект: `List.reversed()` в проекте на
  Java 17 помечается как недоступный.
- **Разбор ошибок компиляции.** На вход — вывод `javac`/Gradle/Maven, на выходе — какие методы есть на самом деле,
  правильные сигнатуры и импорты.
- **Для моделей, в том числе небольших.** Три инструмента, короткие текстовые ответы с явным следующим шагом,
  жёсткий потолок размера ответа.

## Требования

- **JDK 21+** (рекомендуется 25) для запуска jnav. Версия не обязана совпадать с версией Java проекта.
  Лучше полная JDK: её `lib/ct.sym` нужен для сверки API JDK с версией проекта (в JRE его нет).
- **Node.js 20+** (команда `jnav` — небольшая обёртка на Node.js).
- **Gradle или Maven** проекта: wrapper (`gradlew`, `mvnw`) или команда в `PATH`.

Поддерживаются Windows, macOS и Linux.

## Установка

```
npm install -g @mswindu/jnav
jnav version
jnav java        # на какой JDK работает jnav
```

Пакет опубликован в scope `@mswindu`, команда — `jnav`.

Порядок выбора JDK: `JNAV_JAVA_HOME`, если задан; иначе самая новая JDK 21+ из `JAVA_HOME`, обычных каталогов
установки (Windows — `Program Files\<вендор>`; macOS — `java_home`, Homebrew; Linux — `/usr/lib/jvm`; а также
`~/.jdks`, SDKMAN, asdf) и `PATH`.

Установка без доступа к npmjs.com (например, через зеркало или из файла): `npm install -g jnav-<версия>.tgz`.
Файл `.tgz` прикладывается к каждому [релизу на GitHub](https://github.com/mswindu/jnav/releases).

## Настройка

### 1. Разрешить запуск сборки

Чтобы узнать classpath, jnav запускает Gradle/Maven проекта, а значит выполняет код сборки. Это делается только в
каталогах, которые вы явно разрешили:

```
jnav trust C:\work\my-workspace
```

Разрешение действует на каталог и всё, что внутри. Список — `jnav trusted`, убрать — `jnav untrust <dir>`.

### 2. Подключить MCP-сервер к агенту

```
jnav mcp-config
```

печатает готовые записи с абсолютными путями (так они работают и на Windows): JSON `mcpServers` для большинства
клиентов, TOML для Codex и команду `claude mcp add` для Claude Code.

Сервер ищет сборки в каталоге, где его запустил агент: в самой сборке — её корень; в папке-workspace
(спецификации + `repositories/`) — все сборки ниже. Если агент запускает сервер в другом каталоге, закрепите каталог:

```
jnav mcp-config --project C:\work\my-workspace
```

### 3. Подсказать агенту, когда пользоваться инструментом

Добавьте в файл инструкций агента (`AGENTS.md`, `CLAUDE.md` или аналог) — текст на английском, его читает модель.
`jnav mcp-config` печатает его тоже:

```markdown
## Java libraries
Use the jnav MCP tools for the code of Java libraries (jar dependencies, including internal company libraries) and JDK classes.
- Before writing or changing code that calls a library class, call java_lookup with the class or method name
  (for example "RestClient.Builder.baseUrl") and use the real signatures from the answer. Do not guess library APIs.
- If compilation fails on a library class ("cannot find symbol", "cannot be applied", "no suitable method"),
  call java_explain_error with the compiler output.
- For configuration files inside jars (META-INF/..., *.properties) use java_source.
```

### 4. Проверить

```
cd C:\work\my-workspace
jnav status
jnav lookup "ObjectMapper.readValue(String, Class)"
```

`jnav status` показывает найденные сборки, сколько jar и sources найдено, что не разрешилось и почему. Первый запуск
в проекте ждёт Gradle/Maven (минуты при пустом кэше); дальше список jar берётся из кэша и пересобирается только при
изменении build-файлов.

## Инструменты MCP

| Инструмент | Что делает |
|---|---|
| `java_lookup` | Класс → его методы и поля. Метод или поле → его код (из sources или декомпилированный). Принимает неточные имена. |
| `java_source` | Код класса по номерам строк; файлы ресурсов внутри jar (`META-INF/spring/*.imports`, `META-INF/services/*`, `*.properties`). |
| `java_explain_error` | Разбор ошибок компиляции по классам библиотек: что есть на самом деле, правильные сигнатуры и импорты. |

У каждого инструмента есть необязательный `project_dir`. jnav использует только часть MCP `tools`, поэтому работает
с простыми клиентами.

## Командная строка

Для агента без MCP те же операции доступны из командной строки:

```
jnav lookup <класс или член> [--all]                   оглавление класса или код члена
jnav source <класс|ресурс> [from] [to] [--artifact <текст>]
jnav explain-error [файл|-]                            разбор ошибок компиляции (по умолчанию stdin)
jnav status                                            сборки, покрытие, кэш, JDK
jnav trust [dir] | jnav untrust <dir> | jnav trusted   доверенные каталоги
jnav cache clean                                       очистить кэш списков jar и декомпиляции
jnav mcp-config [--project <dir>]                      запись MCP-сервера для настроек агента
jnav java | jnav version
```

`lookup`, `source`, `explain-error` и `status` принимают `--project <dir>` (по умолчанию — текущий каталог или
`JNAV_PROJECT_DIR`).

## Как читать ответы

- `From:` — артефакт и версия, из которых взят класс, и сборка, которая его использует. В квадратных скобках — если
  jar недоступен основному коду: `[test classpath only ...]`, `[runtime only ...]`,
  `[only in integrationTestCompileClasspath ...]`.
- `NOTE: the builds of this workspace use different versions of this library` — сборки подключают разные версии;
  показана одна, для другой нужен `project_dir` этой сборки.
- `NOT available in Java N` — метод или класс JDK новее версии Java, под которую собирается проект.
- `Code: source (sources.jar)` — исходник; `decompiled` — декомпиляция (sources нет или библиотека не на Java).
- `Note: results may be incomplete` — часть зависимостей не разрешена (сборка упала, каталог не доверенный, сборка
  ещё идёт или build-файлы только что изменились). Отрицательный ответ **без** этой пометки означает, что класса нет
  в classpath проекта.
- Классы самого проекта не индексируются: jnav отвечает путём к их исходному файлу.

## Что jnav делает с проектом

- В каталог проекта jnav сам ничего не пишет. Gradle и Maven при запуске создают свои обычные служебные каталоги
  (`.gradle/`, `build/` у `buildSrc`).
- Многомодульный Maven, где модули зависят друг от друга, не разрешается без сборки этих модулей: jnav повторяет запуск
  с фазой `compile` (обновляется `target/`). Это видно в `jnav status`.
- Если в Gradle настроен toolchain, а такого JDK на машине нет, зависимости разрешаются по версии языка из toolchain
  без самого JDK (пометка в `jnav status`).
- После правки build-файла следующий вызов ждёт нового списка зависимостей (до 30 с), а не отвечает по старому.
  Пересобранный jar (SNAPSHOT) перечитывается; открытые jar закрываются через 10 с простоя, чтобы на Windows не мешать
  `mvn install`.

Модель доверия — в [SECURITY.md](https://github.com/mswindu/jnav/blob/main/SECURITY.md).

## Файлы и переменные окружения

| Что | Windows | macOS | Linux |
|---|---|---|---|
| Кэш (списки jar, декомпиляция, лог) | `%LOCALAPPDATA%\jnav\cache` | `~/Library/Caches/jnav` | `$XDG_CACHE_HOME/jnav` (`~/.cache/jnav`) |
| Доверенные каталоги | `%APPDATA%\jnav\trusted.txt` | `~/Library/Application Support/jnav/trusted.txt` | `$XDG_CONFIG_HOME/jnav/trusted.txt` (`~/.config/jnav`) |

| Переменная | Что делает |
|---|---|
| `JNAV_JAVA_HOME` | JDK, на которой запускается jnav |
| `JNAV_PROJECT_DIR` | Каталог проекта или workspace по умолчанию |
| `JNAV_HOME` | Кэш (`cache/`) и конфиг (`config/`) внутри этого каталога |
| `JNAV_CACHE_DIR` | Только каталог кэша |
| `JNAV_NO_CDS` | Отключить архив Class Data Sharing, ускоряющий запуск JVM |

Путь к логу показывает `jnav status`.

## Удаление

```
npm uninstall -g @mswindu/jnav
```

Затем удалите запись jnav из настроек агента и, при желании, каталоги кэша и конфига из таблицы выше.

## Лицензия

[MIT](https://github.com/mswindu/jnav/blob/main/LICENSE). Сторонние компоненты в составе пакета и их лицензии —
в [THIRD-PARTY-NOTICES.md](https://github.com/mswindu/jnav/blob/main/THIRD-PARTY-NOTICES.md).
