# jnav

[![CI](https://github.com/mswindu/jnav/actions/workflows/ci.yml/badge.svg)](https://github.com/mswindu/jnav/actions/workflows/ci.yml)
[![npm](https://img.shields.io/npm/v/@mswindu/jnav.svg)](https://www.npmjs.com/package/@mswindu/jnav)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](https://github.com/mswindu/jnav/blob/main/LICENSE)

**Показывает ИИ-агенту реальный код Java-библиотек — в тех версиях, которые подключены к проекту.**

jnav — MCP-сервер и CLI. Агент получает классы, методы и ресурсы jar-зависимостей проекта (в том числе внутренних
библиотек компании) и классов JDK. Classpath берётся из сборки Gradle или Maven, поэтому ответ совпадает с тем, что
видит компилятор, а не с тем, что помнит модель. Без IDE и сетевых сервисов: всё работает локально.

[English version](https://github.com/mswindu/jnav/blob/main/README.md)

**Впервые здесь?** Начните с [быстрого старта](#быстрый-старт).
**Уже пользуетесь?** [Обновление](#обновление) · [Командная строка](#командная-строка) ·
[Как читать ответы](#как-читать-ответы) · [Если что-то не работает](#если-что-то-не-работает) · [Maven](#maven)

## Зачем

Агент пишет код по памяти: метод переименован две версии назад, такой перегрузки нет, метод JDK новее версии Java
проекта. Компиляция падает, агент угадывает снова. jnav даёт агенту проверить, а не угадывать:

- **Один вызов, имя можно писать неточно.** `RestClient`, `RestClient.Builder.baseUrl`, `ObjectMapper.readValue(String, Class)`,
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

## Пример

```
$ jnav lookup "List.reversed"
Method java.util.List.reversed
From: JDK 25

Code: source (src.zip)
WARNING: reversed appeared in Java 21 and is NOT available in Java 17, which this project compiles for.
// java/util/List.java, lines 885-903
...
```

```
$ jnav explain-error build.log
[1] App.java:10  cannot find symbol: method readValues(String,Class<Foo>) in ObjectMapper
    Overloads of com.fasterxml.jackson.databind.ObjectMapper.readValues:
      public <T> MappingIterator<T> readValues(com.fasterxml.jackson.core.JsonParser p, Class<T> valueType) throws java.io.IOException
      ...
    Code: jnav lookup "com.fasterxml.jackson.databind.ObjectMapper.readValues"
```

## Быстрый старт

Нужны JDK 21+, Node.js 20+ и проект на Gradle или Maven (подробнее — [Требования](#требования)).
Команды одинаковые на Windows, macOS и Linux (в cmd, чтобы сменить и диск, пишите `cd /d <каталог>`).

```
npm install -g @mswindu/jnav
cd <ваш проект или workspace>
jnav init
```

или без предварительной установки (он спросит и сам установит jnav глобально): `npx -y @mswindu/jnav@latest init`.

`jnav init` делает всю настройку и спрашивает, прежде чем что-то менять или запускать:

1. Находит агентов на этой машине (Claude Code, Codex, Gemini CLI, Qwen Code, GigaCode, Cursor), показывает, что
   поменяет в их пользовательских настройках, и после подтверждения регистрирует MCP-сервер и добавляет инструкции.
   Для другого клиента `jnav mcp-config` печатает запись для вставки.
2. Показывает сборки Gradle/Maven в каталоге и спрашивает, можно ли jnav их запускать: так он узнаёт classpath, и при
   этом выполняется код сборки проекта.
3. Ждёт, пока Gradle/Maven разрешат зависимости: при первом запуске с пустым кэшем — минуты. Последняя строка
   показывает, сколько сборок готово и какая идёт сейчас. Если сборка не удалась, сказано, что делать. Maven-проект, в
   котором лежит свой `settings.xml`, разрешается с ним; как выбрать другой файл — в разделе [Maven](#maven).
4. Запускает MCP-сервер так же, как это сделают агенты, и ищет один класс из ваших зависимостей. `Ready` — всё работает,
   `Ready except` — что осталось сделать.

Перезапустите агентов — и готово. В другом проекте снова выполните `jnav init`: агенты уже настроены, он спросит только
про сборки этого проекта. Попробовать вручную: `jnav lookup "ObjectMapper.readValue(String, Class)"`.

Если что-то не работает, `jnav doctor` скажет, что именно и как исправить; см. также
[Если что-то не работает](#если-что-то-не-работает). Подробно каждый шаг описан
в разделе [Настройка](#настройка).

## Как это работает

1. jnav находит сборки Gradle и Maven в каталоге: одну сборку или *workspace* — папку с несколькими сборками внутри,
   например `repositories/app1`, `repositories/app2`.
2. Для [разрешённой](#1-разрешить-запуск-сборки) сборки он один раз запускает инструмент сборки и получает jar из
   classpath и их `*-sources.jar`. Список кэшируется и строится заново, только когда меняются build-файлы. Копии
   сборки с теми же build-файлами (git worktree, клоны) пользуются общим списком: новый worktree готов сразу, без
   запуска Gradle или Maven.
3. Имена классов из этих jar и из JDK, на которой работает jnav, попадают в индекс. Классы самого проекта не
   индексируются: на них jnav отвечает путём к исходному файлу.
4. Структура класса — методы, поля, сигнатуры, родительские типы — читается из байткода, поэтому она точна независимо
   от того, есть ли у библиотеки исходники. Код берётся из `*-sources.jar` (для JDK — из `src.zip`); если исходников
   нет, класс декомпилируется в Java с помощью Vineflower, результат кэшируется.
5. API JDK сверяется с версией Java, под которую собирается проект, по `lib/ct.sym` из JDK.

Всё работает на вашей машине. В сеть ходят только Gradle и Maven — скачивают зависимости, как обычно.

## Настройка

### Требования

- **JDK 21+** (рекомендуется 25) для запуска jnav. Версия не обязана совпадать с версией Java проекта.
  Лучше полная JDK: её `lib/ct.sym` нужен для сверки API JDK с версией проекта (в JRE его нет).
- **Node.js 20+** (команда `jnav` — небольшая обёртка на Node.js).
- **Gradle или Maven** проекта: wrapper (`gradlew`, `mvnw`) или команда в `PATH`, а для Maven — ещё и Maven,
  встроенный в IntelliJ IDEA. Проверено с Maven от 3.6.3 до 3.10 и 4.0.

Поддерживаются Windows, macOS и Linux.

### Установка

```
npm install -g @mswindu/jnav
jnav version
jnav java
```

`jnav java` показывает, на какой JDK работает jnav.

Пакет опубликован в scope `@mswindu`, команда — `jnav`.

Установка без доступа к npmjs.com (например, через зеркало или из файла): `npm install -g jnav-<версия>.tgz`.
Файл `.tgz` прикладывается к каждому [релизу на GitHub](https://github.com/mswindu/jnav/releases).

Порядок выбора JDK: `JNAV_JAVA_HOME`, если задан; иначе самая новая JDK 21+ (полная JDK раньше JRE, релиз раньше
early-access сборки) из `JAVA_HOME`, обычных каталогов
установки (Windows — `Program Files\<вендор>`; macOS — `java_home`, Homebrew; Linux — `/usr/lib/jvm`; а также
`~/.jdks`, SDKMAN, asdf) и `PATH`. Чтобы закрепить конкретную JDK, задайте `JNAV_JAVA_HOME`
(см. [Как задать переменные окружения](#как-задать-переменные-окружения)).

### Пути в примерах

В примерах ниже используется `~/work/my-workspace`. Они работают как написано в любой оболочке: jnav сам понимает `~`
в начале пути как домашний каталог, потому что cmd и Windows PowerShell передают `~` программе без изменений. На
Windows работает и `~\work`. Это касается путей самого jnav (каталоги, `--project`, `--pin`, `--settings`, `--repo`, ...);
значения `jnav maven --arg` и `--env` передаются в Maven как есть.

Относительные пути тоже работают: `.`, `../app` (на Windows и `..\app`). Пути с пробелами берите в кавычки. Каталог,
который действительно называется `~`, пишите как `./~`.

### 1. Разрешить запуск сборки

Чтобы узнать classpath, jnav запускает Gradle/Maven проекта, а значит выполняет код сборки. Это делается только для
сборок, которые вы разрешили: ответом на вопрос `jnav init` или явно:

```
jnav trust ~/work/my-workspace
```

Без каталога обе команды берут текущий. Разрешаются найденные там сборки, каждая — по своему корневому каталогу: в
модуле — вся сборка, к которой он относится, в папке с проектами — каждый проект. Проект, который склонируют в эту папку
позже, не разрешён, пока вы не выполните для него `jnav init` или `jnav trust`. Разрешить папку со всем, что в ней
когда-либо появится: `jnav trust <dir> --folder` (или `jnav init <dir> --trust-folder`). Домашний каталог, целый диск,
`Downloads` и подобные папки разрешить нельзя. Список — `jnav trusted`, убрать — `jnav untrust <dir>`.

Разрешение не даёт jnav запустить сборку репозитория, который вы только открыли. Агента, которому можно выполнять команды
в терминале, оно не ограничивает: он может запустить сборку и сам. Что jnav меняет в проекте —
[Что jnav делает с проектом](#что-jnav-делает-с-проектом).

### 2. Подключить MCP-сервер к агенту

```
jnav init
```

Для найденных агентов `jnav init` делает этот шаг и следующий: Claude Code (через `claude mcp add --scope user` и `CLAUDE.md` в
`~/.claude` или `CLAUDE_CONFIG_DIR`), Codex (`config.toml` и `AGENTS.md` в `~/.codex` или `CODEX_HOME`), Gemini CLI и
Qwen Code и GigaCode (`settings.json` и `GEMINI.md`/`QWEN.md`/`GIGACODE.md` в `~/.gemini`, `~/.qwen`, `~/.gigacode`),
Cursor (только `~/.cursor/mcp.json`: у Cursor нет файла инструкций уровня пользователя). Он меняет только
пользовательские настройки, никогда — проект, сначала показывает план и спрашивает перед записью (`--dry-run` — только
показать). Перед первым изменением файла сохраняет копию рядом
(`*.jnav-backup`). Файл, который нельзя безопасно отредактировать (JSON с комментариями, jnav в другой форме TOML), он
не трогает и печатает запись для ручной вставки. При запуске через `npx` он сначала, спросив, устанавливает jnav
глобально: путь в кэше npx не сохранится. Запустите его снова после переноса или обновления jnav или Node; `jnav init --remove` убирает jnav;
`--agent <имя>` настраивает агента, которого он не нашёл; `--pin <dir>` закрепляет один каталог для всех проектов
этих агентов (нужно редко, см. ниже). Если Java известна только вашей оболочке (`JAVA_HOME`, `PATH`), в записи
добавляется `JNAV_JAVA_HOME`: у агента, запущенного из GUI, этих переменных может не быть. Повторный запуск сохраняет ваши собственные настройки записи jnav (таймаут,
дополнительные переменные окружения), кроме Claude Code, где запись регистрируется заново. Codex читает
`~/.codex/AGENTS.override.md` вместо `AGENTS.md`, если он есть: добавьте блок туда сами. У GigaCode файл инструкций не
описан в документации; если он не читает `~/.gigacode/GIGACODE.md`, добавьте блок туда, где он их читает.

Одна запись обслуживает все ваши проекты, где бы они ни лежали: сервер работает с проектом, который открыт у агента.

В скрипте или когда команду запускает агент, на вопросы ответить некому: `jnav init --yes` настраивает агентов, а сборки
каталога разрешает только `--trust <dir>` (`jnav init --yes --trust .`).

Для других клиентов или чтобы сделать это вручную:

```
jnav mcp-config
```

`jnav mcp-config` печатает готовые записи с абсолютными путями (так они работают и на Windows): JSON `mcpServers`
для большинства клиентов, TOML для Codex и команду `claude mcp add` для Claude Code.

Сервер ищет сборки в папке проекта агента: в папке, которую агент сообщает через MCP roots (Claude Code, VS Code и
другие клиенты, которые это поддерживают), а иначе — в каталоге, где агент запустил сервер. Внутри сборки он работает с
этой сборкой, в папке workspace — со всеми сборками внутри; каталог запуска внутри сообщённой папки сохраняется. Из
нескольких папок берётся первая со сборкой наверху (иначе первая); к остальным — через `project_dir`. Если агент не
сообщает свою папку и запускает сервер в другом каталоге, закрепите каталог (закреплённый каталог важнее папки агента):

```
jnav mcp-config --project ~/work/my-workspace
```

### 3. Подсказать агенту, когда пользоваться инструментом

`jnav init` добавляет этот блок для Claude Code, Codex, Gemini CLI, Qwen Code и GigaCode. Для других агентов добавьте
его в файл инструкций (`AGENTS.md`, `CLAUDE.md` или аналог) сами — текст на английском, его читает модель.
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

### 4. Проверить агента

Сначала выполните `jnav status` в проекте: все сборки должны быть `ready`.
Затем перезапустите агента и спросите его о классе библиотеки, например «Какие перегрузки есть у
ObjectMapper.readValue?». Он должен вызвать `java_lookup`. Если нет — выполните `jnav doctor` и ещё раз
перезапустите агента.

## Инструменты MCP

| Инструмент | Что делает |
|---|---|
| `java_lookup` | Класс → его методы и поля, а короткий — весь код сразу. Метод или поле → его код (из sources или декомпилированный). Библиотека (`group:artifact`) или пакет → список классов. Принимает неточные имена. |
| `java_source` | Код класса по номерам строк; файлы ресурсов внутри jar (`META-INF/spring/*.imports`, `META-INF/services/*`, `*.properties`). |
| `java_explain_error` | Разбор ошибок компиляции по классам библиотек: что есть на самом деле, правильные сигнатуры и импорты, чем можно заменить удалённый метод. |

У каждого инструмента есть необязательный `project_dir`: путь относительно папки проекта (`.` — сам проект) или
абсолютный, либо `file:`-URI. jnav нужна только часть MCP `tools`, поэтому он работает с простыми клиентами; у клиентов,
которые поддерживают roots, он ещё спрашивает папку проекта.

## Командная строка

Для агента без MCP те же операции доступны из командной строки:

```
jnav lookup <класс или член> [--all]                   оглавление класса или код члена; библиотека или пакет: список классов
jnav source <класс|ресурс> [from] [to] [--artifact <текст>]
                                                       код класса по строкам или файл ресурса из jar
jnav explain-error [файл|-]                            разбор ошибок компиляции (по умолчанию stdin)
jnav status                                            сборки, покрытие, кэш, JDK
jnav trust [dir] [--folder] [--force]                  разрешить запуск сборок в dir
jnav untrust <dir> | jnav trusted                      доверенные каталоги
jnav maven [dir] [параметры]                           как запускается Maven для сборок в dir (см. Maven)
jnav cache clean                                       очистить кэш списков jar и декомпиляции
jnav init [dir...] [--yes] [--trust <dir>] [--trust-folder] [--dry-run] [--remove] [--agent <name>] [--pin <dir>]
                                                       настроить агентов, разрешить и подготовить сборки в dir
jnav doctor [dir]                                      проверить Java, агентов, сборки в dir и MCP-сервер
jnav mcp-config [--project <dir>]                      запись MCP-сервера для настроек агента
jnav java | jnav version
```

`lookup`, `source`, `explain-error` и `status` принимают `--project <dir>` (по умолчанию — текущий каталог или
`JNAV_PROJECT_DIR`).

### Разбор упавшей сборки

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
`.\gradlew.bat build > build.log 2>&1`), затем `jnav explain-error build.log`. Читается любая кодировка, в которой пишут оболочки: UTF-8, UTF-16 (`>` в Windows
PowerShell 5.1) и системная. Через `|` Windows PowerShell 5.1 передаёт текст в ASCII, поэтому буквы вне ASCII в путях
станут `?`; находить ошибки jnav это не мешает.

## Как читать ответы

- `From:` — артефакт и версия, из которых взят класс, и сборка, которая его использует. В квадратных скобках — если
  jar недоступен основному коду: `[test classpath only ...]`, `[runtime only ...]`,
  `[only in integrationTestCompileClasspath ...]`. Если сборки workspace подключают jar по-разному, в скобках
  указано, к каким сборкам это относится: `(build: one, two) [in one: test classpath only ...]`.
- `NOTE: the builds of this workspace use different versions of this library` — сборки подключают разные версии;
  показана одна, для другой нужен `project_dir` этой сборки.
- `NOT available in Java N` — метод или класс JDK новее версии Java, под которую собирается проект.
- `Code: source (sources.jar)` — исходник; `decompiled` — декомпиляция (sources нет или библиотека не на Java).
- `Note: results may be incomplete` — часть зависимостей не разрешена (сборка упала, каталог не доверенный, сборка
  ещё идёт или build-файлы только что изменились). Отрицательный ответ **без** этой пометки означает, что класса нет
  в classpath проекта.
- Классы самого проекта не индексируются: jnav отвечает путём к их исходному файлу.

## Если что-то не работает

Начните с `jnav doctor` в каталоге проекта: он проверяет Java, записи агентов, сборки и MCP-сервер и для каждой проблемы
называет команду, которая её исправит. Он ничего не меняет и не запускает сборку. `jnav status` подробно показывает каждую
сборку: разрешены ли её зависимости и если нет, то почему. Пометки в ответах jnav называют сборку и команду, которая это исправит.

- **Первый ответ говорит, что зависимости ещё разрешаются** (`still being resolved`). Первый запуск в проекте ждёт,
  пока Gradle/Maven скачают зависимости; с пустым кэшем это минуты. Вызов MCP ждёт до 30 с, потом отвечает тем, что
  готово, с пометкой `results may be incomplete`. Повторите вызов через минуту или запустите `jnav status`
  в терминале: он дождётся конца разрешения (до 25 мин).
- **`not trusted` или `jnav is not allowed to run Gradle there`** (или `Maven`). Выполните в терминале команду
  `jnav init "<dir>"` из пометки. См. [Разрешить запуск сборки](#1-разрешить-запуск-сборки).
- **`no Gradle or Maven build found in <dir>`.** Агент запустил сервер в другом каталоге (или сообщил другую папку
  через MCP roots). Закрепите проект через `jnav init --pin <dir>` (закрепит для всех проектов этих агентов) или
  `jnav mcp-config --project <dir>` и обновите запись в настройках агента, или передайте `project_dir` в вызове.
- **`project_dir does not exist: <dir>`.** Каталог в вызове или в `jnav mcp-config --project` указан неверно.
  Выполните `jnav mcp-config --project <полный путь>` заново и обновите запись в настройках агента.
- **Класс «не найден», хотя проект его использует.** Если в ответе нет `results may be incomplete`, класса нет
  в classpath этой сборки: проверьте зависимость или передайте `project_dir` той сборки, где он есть. Если пометка
  есть, `jnav status` покажет, какая сборка не разрешилась и почему.
- **Maven падает: 401/403, неизвестный хост, сертификат, нет доступа к Maven Central.** В пометке сказано, какой
  `settings.xml` использовался и какой командой это исправить. Обычно дело в неверном `settings.xml`: задайте свой
  через `jnav maven <dir> --settings <файл>`. См. [Maven](#maven).
- **`jnav init` всё разрешил, а в ответах агенту сказано, что Gradle или Maven упал.** После изменения build-файлов сервер
  разрешает зависимости заново в окружении агента, где может не быть переменных вашего терминала (`MAVEN_ARGS`,
  `MAVEN_OPTS`, прокси). Храните нужное сборке в `.mvn/maven.config`, `gradle.properties` или [`jnav maven`](#maven).
- **Gradle падает в закрытой сети.** В пометке сказано, что оказалось недоступно. Прокси задаётся в
  `~/.gradle/gradle.properties` (`systemProp.https.proxyHost`, `systemProp.https.proxyPort`), зеркало для самого Gradle — в
  `distributionUrl` в `gradle/wrapper/gradle-wrapper.properties`.
- **`${env.X}` в `settings.xml` пустая.** Агент, запущенный из GUI, не видит переменные из профиля вашей оболочки.
  См. «Переменные окружения в settings.xml» в разделе [Maven](#maven).
- **`the project compiles for Java N, but jnav runs on JDK M`.** Установите JDK новее или укажите её в
  `JNAV_JAVA_HOME` (см. [Как задать переменные окружения](#как-задать-переменные-окружения)); `jnav java` покажет,
  какая JDK используется.
- **`npm install -g` падает с `EACCES` (macOS, Linux).** npm не может писать в системный каталог Node.js. Не
  используйте `sudo`: установите Node.js через менеджер версий (nvm, fnm, Volta) или дайте npm каталог в домашней
  папке — `npm config set prefix ~/.npm-global` — и добавьте `~/.npm-global/bin` в `PATH`.
- **`EBUSY` или `EPERM` при обновлении на Windows.** Закройте агентов, которые используют jnav, и повторите
  обновление (см. [Обновление](#обновление)).

Не помогло? `jnav status` печатает путь к логу jnav. Создайте [issue](https://github.com/mswindu/jnav/issues)
с выводом `jnav status` и частью лога о сбое.

## Maven

Обычно настраивать ничего не нужно: для каждой Maven-сборки jnav сам определяет, как вы её собираете, и показывает
это в `jnav trust` и `jnav status`:

- **settings.xml и локальный репозиторий** в таком порядке: параметры `jnav maven` (ниже), `.mvn/maven.config`
  проекта (`-s`, `-Dmaven.repo.local=`), `MAVEN_ARGS`, `settings.xml`, который лежит в проекте
  (см. ниже), настройки Maven проекта IntelliJ IDEA (`.idea/workspace.xml`:
  *User settings file*, *Local repository*), затем умолчания Maven (`~/.m2/settings.xml` и `conf/settings.xml`
  установки Maven).
- **Сам Maven**: выбранный в IntelliJ IDEA свой Maven, `mvnw` проекта, `mvn` из `PATH`, Maven из установленной
  IntelliJ IDEA. Если один не запускается (например, `mvnw` не может скачать Maven в закрытом контуре), берётся
  следующий. Если нет ни `JAVA_HOME`, ни `java` в `PATH`, Maven запускается на JDK самого jnav.
- **Как jnav спрашивает Maven**: jnav подключает к Maven своё небольшое расширение (`-Dmaven.ext.class.path`, jar в
  кэше jnav) и один раз запускает фазу `validate`, отключив плагины проекта; расширение внутри Maven разрешает
  зависимости (и sources jar) всех модулей. Для этого ничего не нужно скачивать, и ни одна цель плагинов проекта не
  выполняется (расширения сборки загружаются, как при любом запуске Maven). Если какой-то Maven расширение не загружает, jnav переходит на **maven-dependency-plugin** (`jnav status`
  об этом пишет): 3.8.1; если его нет в вашем репозитории — версия, которую использует проект, затем самая новая из уже
  скачанных в локальный репозиторий.

У каждой сборки workspace свои настройки, поэтому в одном workspace могут быть приложения с разными `settings.xml`.
Если Maven падает (нет доступа к Maven Central, неизвестный хост, сертификат, 401/403), в ответе сказано, какой
settings.xml использовался и какой командой это исправить. Если Maven помнит прошлую неудачную загрузку (и сутки не
пробует снова), jnav один раз повторяет его с `-U`. Задать явно для каталога и всех сборок внутри (более
глубокий каталог переопределяет отдельные параметры):

```
jnav maven ~/work/my-workspace --settings ~/corp/settings.xml
jnav maven ~/work/my-workspace/app2 --repo ~/corp-repository --arg -Pcorp
jnav maven ~/work/my-workspace
jnav maven ~/work/my-workspace --reset
```

Без параметров `jnav maven <dir>` показывает, что использует каждая сборка и почему; `--reset` удаляет параметры
каталога.

Другие параметры: `--global-settings <файл>`, `--home <каталог Maven>`, `--plugin-version <v>`, `--no-args`,
`--compile`.

**`settings.xml`, который лежит в проекте** (в корне, `.mvn/` или `.m2/`; подходит и единственный там файл
`*settings*.xml`), используется первым, хотя обычный `mvn` его не видит. Если с ним Maven падает (например, файл для CI),
jnav пробует настройки, которые взял бы без него. `<localRepository>` из этого файла не действует: jar-ы скачиваются туда
же, куда обычно. Какой файл используется, показывает `jnav status`. Взять другой файл для проекта или папки с проектами:

```
jnav maven <dir> --settings ~/.m2/settings.xml
jnav maven <dir>
```

Путь сохраняется как абсолютный. Вторая команда после этого должна вывести `settings.xml: <файл> (jnav maven ...)`;
`jnav maven <dir> --reset` возвращает файл проекта. `-s` в `.mvn/maven.config` или `MAVEN_ARGS` тоже важнее него.

Чтобы файл проекта использовали также `mvn`, IntelliJ IDEA и CI, пропишите его в `.mvn/maven.config` проекта
двумя строками (Maven 3.9+ читает каждую строку как один аргумент; путь — от корня проекта):

```
-s
settings.xml
```

**Переменные окружения в settings.xml** (`${env.NEXUS_PASSWORD}` и подобные) попадают в Maven:
- из окружения, в котором запущен jnav. Агент, запущенный из GUI, не получает переменные из `~/.bashrc` и `~/.zshrc`;
- из файлов, которые `mvn` выполняет сам перед стартом: `~/.mavenrc` на Linux/macOS (`export NAME=value`),
  `%USERPROFILE%\mavenrc_pre.cmd` на Windows (`set NAME=value`; `mvn.cmd` не читает `~/.mavenrc`);
- из настроек Maven Runner в IntelliJ IDEA (*Environment variables*). Также передаются опции `-D` из *VM options*
  импорта (с ними IDEA сама разрешает зависимости) и сетевые/TLS-опции (прокси, truststore) из *VM options*
  и *Properties* Runner'а;
- из `jnav maven <dir> --env NAME=value` (`NAME=` снимает переменную, `--no-env` очищает все). Значения хранятся
  открытым текстом, как и настройки самой IDEA в `.idea/workspace.xml`: пароли лучше задавать через системное
  окружение или rc-файлы.

`jnav status` показывает имена переменных, но никогда не значения, и отмечает `${env.X}`, которую не задаёт ни один
из этих источников. Это же сказано в пометке о неудачном разрешении зависимостей.

**Модули, зависящие друг от друга**, не нужно собирать или устанавливать: jnav читает их из POM модулей. Maven 3.9+
для этого нужен, только если jnav перешёл на maven-dependency-plugin; со старым Maven их зависимости тогда не попадают в
список, и ответ об этом говорит, а `jnav maven <dir> --compile` разрешает jnav запускать `mvn compile` (обновляет
`target/`).

## Обновление

`npm view @mswindu/jnav version` показывает последнюю версию; что изменилось — в
[списке изменений](https://github.com/mswindu/jnav/blob/main/CHANGELOG.md).

1. На Windows сначала закройте агентов, которые используют jnav: запущенный jnav держит свой jar открытым, и npm не
   сможет его заменить (`EBUSY`, `EPERM`).
2. Обновите:
   ```
   npm install -g @mswindu/jnav@latest
   jnav version
   ```
   Без доступа к npmjs.com установите `.tgz` нового релиза так же, как в первый раз.
3. Если агенты настроены через `jnav init`, запустите его снова: он обновит блок инструкций и пути.
4. Перезапустите агента (или перезагрузите его MCP-серверы): запущенный `jnav mcp` работает на старой версии до
   перезапуска.

Доверенные каталоги, параметры `jnav maven` и кэш сохраняются; если новая версия разрешает зависимости иначе, первый
запрос после обновления разрешит их заново.

## Удаление

```
jnav init --remove
npm uninstall -g @mswindu/jnav
```

`jnav init --remove` убирает запись jnav и блок инструкций из найденных агентов (у Claude Code — запись уровня
пользователя); вставленные вручную инструкции и файлы `*.jnav-backup` остаются. Из других клиентов уберите jnav вручную.
При желании удалите и каталоги кэша и конфига из раздела [Файлы и переменные окружения](#файлы-и-переменные-окружения).

## Что jnav делает с проектом

- В каталог проекта jnav сам ничего не пишет. Gradle и Maven при запуске создают свои обычные служебные каталоги
  (`.gradle/`, `build/` у `buildSrc`).
- jnav ничего не собирает: модули Maven, зависящие друг от друга, читаются из их POM, и цели плагинов проекта не
  выполняются. `mvn compile` (обновляет `target/`) запускается, только если вы это разрешили через
  `jnav maven <dir> --compile` (нужно, только когда jnav перешёл на maven-dependency-plugin с Maven старше 3.9).
- Maven 4 сам создаёт каталоги `target/` (`project-local-repo`), даже когда только читает зависимости.
- Если в Gradle настроен toolchain, а такой JDK на машине нет, зависимости разрешаются по версии языка из toolchain
  без самой JDK (пометка в `jnav status`).
- Копия разрезолвленной сборки с теми же build-файлами (git worktree, клон) получает список зависимостей из кэша, даже
  если её каталог не доверенный: там ничего не запускается, а список — тот, что Gradle/Maven дали для этих build-файлов.
  jar внутри копии (локальный репозиторий в проекте) берутся из копии. Если build-файлы ссылаются за пределы сборки
  (`includeBuild("../lib")`, `<module>../x</module>`), список общий только для копий, которые видят там те же пути; если
  jnav не может вычислить такой путь (`rootDir.parentFile`, профиль Maven по наличию файла), список не общий вовсе. Для
  Maven, настроенного в IntelliJ IDEA, копия получает общий список, только если у неё те же настройки IDEA (у свежего
  worktree нет `.idea/workspace.xml`); для Gradle — тот же `local.properties`, если он есть у сборки.
- После правки build-файла следующий вызов MCP ждёт нового списка зависимостей (до 30 с), а не отвечает по старому.
  Пересобранный jar (SNAPSHOT) перечитывается; открытые jar закрываются через 10 с простоя, чтобы на Windows не мешать
  `mvn install`.

Модель доверия — в [SECURITY.md](https://github.com/mswindu/jnav/blob/main/SECURITY.md).

## Файлы и переменные окружения

| Что | Windows | macOS | Linux |
|---|---|---|---|
| Кэш (списки jar, декомпиляция, лог) | `%LOCALAPPDATA%\jnav\cache` | `~/Library/Caches/jnav` | `$XDG_CACHE_HOME/jnav` (`~/.cache/jnav`) |
| Доверенные каталоги | `%APPDATA%\jnav\trusted.txt` | `~/Library/Application Support/jnav/trusted.txt` | `$XDG_CONFIG_HOME/jnav/trusted.txt` (`~/.config/jnav`) |
| Параметры Maven (`jnav maven`) | `%APPDATA%\jnav\maven.json` | `~/Library/Application Support/jnav/maven.json` | `$XDG_CONFIG_HOME/jnav/maven.json` |

| Переменная | Что делает |
|---|---|
| `JNAV_JAVA_HOME` | JDK, на которой запускается jnav |
| `JNAV_PROJECT_DIR` | Каталог проекта или workspace по умолчанию |
| `JNAV_HOME` | Кэш (`cache/`) и конфиг (`config/`) внутри этого каталога |
| `JNAV_CACHE_DIR` | Только каталог кэша |
| `JNAV_NO_CDS` | Отключить архив Class Data Sharing, ускоряющий запуск JVM |

Путь к логу показывает `jnav status`.

### Как задать переменные окружения

```
# macOS / Linux (bash, zsh): только в этой оболочке; чтобы сохранить, добавьте строку в ~/.zshrc или ~/.bashrc
export JNAV_JAVA_HOME=/path/to/jdk-25

# Windows, PowerShell: только в этом окне
$env:JNAV_JAVA_HOME = "C:\Program Files\Java\jdk-25"

# Windows, cmd: только в этом окне
set "JNAV_JAVA_HOME=C:\Program Files\Java\jdk-25"

# Windows, PowerShell или cmd: для вашего пользователя, в программах, запущенных позже
setx JNAV_JAVA_HOME "C:\Program Files\Java\jdk-25"
```

После `setx` перезапустите агента (из нового окна терминала, если запускаете его оттуда). Агент, запущенный из GUI
(Dock в macOS, меню «Пуск» в Windows), не читает профили оболочки вроде `~/.zshrc`. Для такого агента задайте
переменную в записи jnav в его настройках MCP: большинство клиентов принимает там объект `env`, например
`"env": { "JNAV_JAVA_HOME": "/path/to/jdk-25" }`. На Windows удваивайте обратные слэши в JSON:
`"C:\\Program Files\\Java\\jdk-25"`.

## Участие в разработке

Сообщения об ошибках и pull request'ы приветствуются. Как собрать из исходников и как устроен проект — в
[CONTRIBUTING.md](https://github.com/mswindu/jnav/blob/main/CONTRIBUTING.md).

## Лицензия

[MIT](https://github.com/mswindu/jnav/blob/main/LICENSE). Сторонние компоненты в составе пакета и их лицензии —
в [THIRD-PARTY-NOTICES.md](https://github.com/mswindu/jnav/blob/main/THIRD-PARTY-NOTICES.md).
