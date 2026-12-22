# Команды и ответы

[README](https://github.com/mswindu/jnav/blob/main/README.ru.md) · [English version](../usage.md)

## Команды

То же, что делают [инструменты MCP](https://github.com/mswindu/jnav/blob/main/README.ru.md#инструменты), доступно и из командной строки — для агентов, которые
выполняют команды оболочки:

```
jnav lookup <класс или член> [--all]                   оглавление класса или код члена; библиотека или пакет: список классов
jnav source <класс|ресурс> [from] [to] [--find <текст>] [--artifact <текст>]
                                                       код класса по строкам или файл ресурса из jar; с --find —
                                                       только строки, в которых есть этот текст
jnav explain-error [файл|-]                            разбор ошибок компиляции (по умолчанию stdin)
jnav status                                            сборки, покрытие, кэш, JDK
jnav trust [dir] [--folder] [--force]                  разрешить запуск сборок в dir
jnav untrust <dir> | jnav trusted                      доверенные каталоги
jnav maven [dir] [параметры]                           как запускается Maven для сборок в dir (см. Maven)
jnav cache clean                                       очистить кэш списков jar, декомпиляции и логи
jnav init [dir...] [--yes] [--trust <dir>] [--trust-folder] [--dry-run] [--remove] [--agent <name>] [--pin <dir>]
                                                       настроить агентов, разрешить и подготовить сборки в dir
jnav doctor [dir]                                      проверить Java, агентов, сборки в dir и MCP-сервер
jnav mcp-config [--project <dir>]                      запись MCP-сервера для настроек агента
jnav java | jnav version
```

Параметры `jnav maven` описаны на странице [Maven](maven.md), `jnav init` и `jnav trust` — в [Настройке](setup.md).

`lookup`, `source`, `explain-error` и `status` принимают `--project <dir>` (по умолчанию — текущий каталог или
`JNAV_PROJECT_DIR`).

## Поиск в коде

`--find` (в MCP — параметр `find` инструмента `java_source`) показывает строки класса, в которых есть заданный текст, вместе с
соседними: кто вызывает метод, где читается свойство. Текст ищется как есть, без учёта регистра; `a|b` находит любой из двух.
По шаблону вроде `META-INF/*.properties` поиск идёт во всех подходящих файлах.

```
jnav source org.springframework.core.env.AbstractEnvironment --find "getProperty|containsProperty"
jnav source "META-INF/*.properties" --find "server.port"
```

## Разбор упавшей сборки

`jnav explain-error` читает вывод компилятора из файла или из stdin. Передавайте вывод целиком: строки после ошибки
(`symbol:`, `location:`) называют класс.

```
# macOS / Linux
./gradlew build 2>&1 | jnav explain-error
./mvnw compile 2>&1 | jnav explain-error

# Windows, PowerShell или cmd
.\gradlew.bat build 2>&1 | jnav explain-error
.\mvnw.cmd compile 2>&1 | jnav explain-error
```

Чтобы сохранить вывод, запишите его в файл и передайте файл: `./gradlew build > build.log 2>&1` (Windows:
`.\gradlew.bat build > build.log 2>&1`), затем `jnav explain-error build.log`. Читается любая кодировка, в которой
пишут оболочки: UTF-8, UTF-16 (`>` в Windows PowerShell 5.1) и системная. Через `|` Windows PowerShell 5.1 передаёт
текст в ASCII, поэтому буквы вне ASCII в путях станут `?`; находить ошибки jnav это не мешает.

## Как читать ответы

- `From:` — артефакт и версия, из которых взят класс, и сборка, которая его использует. В квадратных скобках — если
  jar недоступен основному коду: `[test classpath only ...]`, `[runtime only ...]`,
  `[only in integrationTestCompileClasspath ...]`. Если сборки workspace подключают jar по-разному, в скобках
  указано, к каким сборкам это относится: `(build: one, two) [in one: test classpath only ...]`.
  У jar, который сборка Gradle подключает файлом (`files("libs/x.jar")`, `gradleApi()`), координат нет: вместо них
  показан путь в сборке, а если jar лежит не в ней — имя файла.
- `NOTE: the builds of this workspace use different versions of this library` — сборки подключают разные версии;
  показана одна, для другой нужен `project_dir` этой сборки.
- `NOT available in Java N` — метод или класс JDK новее версии Java, под которую собирается проект.
- `Code: source (sources.jar)` — исходник; `decompiled` — декомпиляция (sources нет или библиотека не на Java).
- `Note: results may be incomplete` — часть зависимостей не разрешена (сборка упала, каталог не доверенный, сборка
  ещё идёт или build-файлы только что изменились) или нет jar, который сборка подключает файлом. Отрицательный
  ответ **без** этой пометки означает, что класса нет в classpath проекта.
- `Not searched:` — сборки внутри проекта, зависимости которых не попали в этот поиск (см. ниже).
- `NOTE: the project itself has the source of this class` — показан класс из зависимости, например из выпущенной версии одного
  из модулей проекта, и его код может отличаться от кода проекта.
- Классы самого проекта не индексируются: jnav отвечает путём к их исходному файлу. Файл он находит по имени, в том числе для
  тестов и сгенерированного кода, в обычных папках: `src/<source set>/java` (или `kotlin`, `scala`, `groovy`),
  `build/generated*`, `target/generated*`. Не находятся классы в других папках (`src/com/app`) и классы, объявленные в файле с
  другим именем: в Kotlin и Scala это обычное дело. Если в проекте, помимо тестов, есть код на Kotlin, Scala или Groovy, ответ
  напоминает о втором случае.
- Не учитываются, причём без пометки: каталоги с классами (`files("build/classes")`) и библиотеки Android (`.aar`). Изменения,
  которых jnav не заметит до `jnav cache clean`: jar, добавленный в каталог `fileTree` за пределами сборки или в её `build/`, и
  версии, которые скрипт Gradle читает из файла `.txt` или `.xml`, из файла за пределами сборки или больше 1 МБ, из файла, имя
  которого он составляет из частей, или если скрипт ещё и записывает файлы.

## С каким проектом работает вызов

У каждого инструмента есть необязательный `project_dir`: путь относительно папки проекта (`.` — сам проект) или
абсолютный, либо `file:`-URI. jnav нужна только часть MCP `tools`, поэтому он работает с простыми клиентами; у клиентов,
которые поддерживают roots, он ещё спрашивает папку проекта.

Если каталог — модуль, jnav ищет по всей сборке, в которую этот модуль входит. Отдельная сборка в этот поиск не попадает, и
отрицательный ответ её называет (`Not searched:`): включённая сборка (`includeBuild`, в том числе из-за пределов проекта),
`buildSrc`, пример, который не входит в модули внешней сборки, модуль из выключенного профиля Maven, сборка Gradle внутри
проекта Maven. Передайте её каталог в `project_dir`: jnav отдельно получит её зависимости. Если у неё нет `gradlew` или `mvnw`,
jnav возьмёт ближайший выше, если вы разрешили и ту папку. Включённую сборку без своего файла settings так открыть нельзя,
потому что Gradle в ней не запускается: смотрите её файл сборки.
