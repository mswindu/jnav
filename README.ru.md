# jnav

[![CI](https://github.com/mswindu/jnav/actions/workflows/ci.yml/badge.svg)](https://github.com/mswindu/jnav/actions/workflows/ci.yml)
[![Coverage](https://img.shields.io/endpoint?url=https%3A%2F%2Fraw.githubusercontent.com%2Fmswindu%2Fjnav%2Fbadges%2Fcoverage.json)](https://github.com/mswindu/jnav/actions/workflows/coverage.yml)
[![npm](https://img.shields.io/npm/v/@mswindu/jnav.svg)](https://www.npmjs.com/package/@mswindu/jnav)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](https://github.com/mswindu/jnav/blob/main/LICENSE)

**ИИ-агент перестаёт угадывать API Java-библиотек: он читает их настоящий код.**

[Быстрый старт](#быстрый-старт) · [Документация](#документация) ·
[Если что-то не работает](https://github.com/mswindu/jnav/blob/main/docs/ru/troubleshooting.md) ·
[Список изменений](https://github.com/mswindu/jnav/blob/main/CHANGELOG.md) ·
[English version](https://github.com/mswindu/jnav/blob/main/README.md)

## Проблема

Вы пишете на Java с ИИ-агентом, а он вызывает библиотеки по памяти. Это подводит, когда

- **библиотека внутренняя**: модель её никогда не видела и выдумывает классы и методы;
- **в проекте другая версия**: метод переименован, такой перегрузки нет;
- **Java в проекте старее**: такого метода JDK в ней ещё нет.

Сборка падает, и агент угадывает снова или копается в jar-файлах.

## Что делает jnav

jnav даёт агенту инструмент `java_lookup`. Агент называет класс, метод или библиотеку и одним вызовом получает настоящие
сигнатуры и код — из тех же jar и тех же версий, с которыми собирается ваш проект на Gradle или Maven. Если исходников нет,
jnav декомпилирует класс.

![jnav lookup показывает, что есть во внутренней библиотеке без исходников, код одного её метода и код метода Spring в версии проекта](https://raw.githubusercontent.com/mswindu/jnav/main/assets/demo.gif)

jnav ставится один раз, дальше агент сам вызывает `java_lookup`. jnav — это
[MCP](https://modelcontextprotocol.io)-сервер для Claude Code, Codex, Cursor и других агентов. Он работает на вашей машине,
IDE не нужна.

## Пример

1. Вы просите агента: «Добавь списание 10 евро через `billing-client`». Это внутренняя библиотека без исходников.
2. Прежде чем писать код, агент смотрит `BillingClient`, затем `Money` и получает (сокращённо):

   ```
   public class BillingClient
   From: com.acme:billing-client:3.2.0 (build: shop)
   ...
       public Receipt charge(String customerId, Money amount, String idempotencyKey) {
           if (amount.cents() <= 0L) {
               throw new IllegalArgumentException("amount must be positive");
   ...

   public record Money
   ...
       public static Money euros(long euros) {
   ```

3. Теперь он знает, как задать сумму и что нужен ключ идемпотентности, и пишет:

   ```java
   billing.charge(customerId, Money.euros(10), orderId);
   ```

Все имена в этой строке взяты из библиотеки, ни одно — по памяти.

## Что обычно спрашивают

- **Агент и сам может распаковать jar и запустить `javap`.** Может, но это несколько команд: найти jar, выяснить, какая версия
  на самом деле в сборке, распаковать. И `javap` показывает сигнатуры, а не код. С jnav достаточно назвать класс.
- **Нужно ли напоминать агенту про jnav?** `jnav init` добавляет в настройки агентов короткую инструкцию, когда смотреть код (для
  Cursor её нужно добавить самому).
- **Уходит ли мой код наружу?** Сам jnav ничего не отправляет. Его ответы попадают в модель, с которой работает агент, как и
  любой файл, который агент читает.
- **Работает ли с нашим Nexus или Artifactory?** Список jar даёт ваша же сборка Gradle или Maven, с её настройками.

## Быстрый старт

Нужны JDK 21+ для самого jnav (проект может собираться и под более старую Java), Node.js 20+ и проект на Gradle или Maven.
Работает на Windows, macOS и Linux.

```
npm install -g @mswindu/jnav
cd <ваш проект или папка с проектами>
jnav init
```

`jnav init` делает всю настройку и спрашивает, прежде чем что-то менять или запускать:

1. Подключает MCP-сервер и короткие инструкции к найденным агентам: Claude Code, Codex, Gemini CLI, Qwen Code,
   GigaCode, Cursor (только сервер). Для другого клиента `jnav mcp-config` печатает запись для вставки.
2. Спрашивает, можно ли запускать найденные сборки Gradle/Maven: так jnav узнаёт classpath, и при этом выполняется код
   сборки проекта.
3. Ждёт, пока разрешатся зависимости (при первом запуске с пустым кэшем — минуты), и проверяет, что поиск работает.

После этого перезапустите агентов. В другом проекте снова выполните `jnav init`: он спросит только про сборки этого
проекта. Если что-то не работает, `jnav doctor` скажет, что именно и как исправить.

Каждый шаг подробно и запуск через npx:
[Настройка](https://github.com/mswindu/jnav/blob/main/docs/ru/setup.md).

## Инструменты

**`java_lookup`** — основной. Что агент может спросить:

| Вопрос | Запрос | Ответ |
|---|---|---|
| Что умеет этот класс? | `RestClient.Builder` | методы и поля, а у короткого класса весь код |
| Что делает этот метод? | `RestClient.create(String)` | его код, а если есть исходники, то и документация |
| Что есть в этой библиотеке? | `com.acme:billing-client` | список классов, а у большой библиотеки — список пакетов |
| Есть ли этот метод JDK в Java моего проекта? | `List.reversed` | код и предупреждение: "NOT available in Java 17, which this project compiles for" |

Запрос может быть неточным: простые или полные имена, с типами параметров или без них.

Есть ещё два вспомогательных инструмента:

- **`java_source`** — чтобы читать дальше, если ответа `java_lookup` не хватило: класс по номерам строк, поиск внутри него или файлы
  внутри jar, например `META-INF/spring/*.imports` и `*.properties`.
- **`java_explain_error`** — когда сборка уже упала: берёт вывод компилятора и показывает, что есть в библиотеке на самом деле.
  Если агент заранее вызвал `java_lookup`, он почти не нужен.

## В терминале

То же доступно вам и агентам без MCP:

```
jnav lookup "ObjectMapper.readValue(String, Class)"
jnav lookup com.acme:billing-client
jnav source META-INF/services/java.sql.Driver
./gradlew build 2>&1 | jnav explain-error
jnav status
```

Все команды и как читать ответы:
[Команды и ответы](https://github.com/mswindu/jnav/blob/main/docs/ru/usage.md).

## Как это работает

jnav один раз запускает вашу систему сборки, получает список jar и хранит его, пока не изменятся build-файлы. Имена
классов он индексирует, сигнатуры читает из байткода, поэтому они точны и без исходников, а код берёт из sources.jar или
из декомпилятора Vineflower. Подробнее:
[Как это работает](https://github.com/mswindu/jnav/blob/main/docs/ru/how-it-works.md).

## Ограничения

- Только библиотеки и JDK: на класс самого проекта jnav отвечает путём к его исходному файлу.
- Код классов JDK берётся из того JDK, на котором работает jnav. API новее версии Java в проекте помечается
  `NOT available in Java N`.
- Библиотеки на Kotlin и других языках JVM показываются декомпилированными в Java, даже если их исходники опубликованы.
- `Note: results may be incomplete` в ответе значит, что часть зависимостей не разрешена. «Не найдено» **без** этой
  пометки значит, что класса нет в classpath проекта. Исключения: библиотеки Android (`.aar`), каталоги с классами, а также
  jar, добавленный позже в каталог `fileTree` за пределами сборки или в её `build/`.

## Безопасность

- **Запускает** Gradle или Maven, то есть выполняет код сборки проекта, и только для разрешённых вами сборок. Вызов MCP
  разрешить сборку не может. Разрешение действует и на то, что появится позже, например на чужую ветку в этом каталоге.
- **Пишет** в свои каталоги кэша и конфига, а с вашего согласия — в пользовательские настройки агентов. В проект не пишет;
  Gradle и Maven создают свои обычные файлы.
- **Отправляет:** сам ничего. Но в ответах есть код библиотек, в том числе ваших внутренних, и он уходит в модель, с
  которой работает агент.
- **Не разрешайте агенту `jnav *` в оболочке:** команды `jnav trust` и `jnav maven` определяют, что можно запускать.
  Инструментам MCP права в оболочке не нужны.

Подробно и про самый строгий режим:
[Права и безопасность](https://github.com/mswindu/jnav/blob/main/docs/ru/permissions.md). Как сообщить об уязвимости:
[SECURITY.md](https://github.com/mswindu/jnav/blob/main/SECURITY.md).

## Документация

- [Настройка](https://github.com/mswindu/jnav/blob/main/docs/ru/setup.md): требования, выбор JDK, доверенные каталоги,
  каждый агент, другие клиенты MCP, скрипты, обновление, удаление.
- [Команды и ответы](https://github.com/mswindu/jnav/blob/main/docs/ru/usage.md): CLI, разбор упавшей сборки, пометки в
  ответах, `project_dir`.
- [Maven](https://github.com/mswindu/jnav/blob/main/docs/ru/maven.md): `settings.xml`, локальный репозиторий, IntelliJ IDEA,
  переменные, корпоративные репозитории.
- [Если что-то не работает](https://github.com/mswindu/jnav/blob/main/docs/ru/troubleshooting.md): «не найдено», 401/403,
  прокси и закрытый контур, ошибки `npm install -g`, `EACCES`, `EBUSY`.
- [Права и безопасность](https://github.com/mswindu/jnav/blob/main/docs/ru/permissions.md): что jnav запускает, читает, пишет
  и отправляет и как это ограничить.
- [Как это работает](https://github.com/mswindu/jnav/blob/main/docs/ru/how-it-works.md): индекс, исходники, git worktree,
  Gradle toolchain, что происходит в вашем проекте.
- [Файлы и переменные окружения](https://github.com/mswindu/jnav/blob/main/docs/ru/configuration.md): где лежат кэш, лог и
  настройки, `JNAV_JAVA_HOME` и другие.

Эти страницы есть и в npm-пакете, для работы без сети: каталог `docs/` внутри пакета.

## Обновление и удаление

На Windows сначала закройте агентов, которые используют jnav. Затем обновите его и снова выполните `jnav init`:

```
npm install -g @mswindu/jnav@latest
jnav init
```

Затем перезапустите агентов. Чтобы удалить jnav: `jnav init --remove`, затем `npm uninstall -g @mswindu/jnav`. Подробнее:
[Обновление](https://github.com/mswindu/jnav/blob/main/docs/ru/setup.md#обновление),
[Удаление](https://github.com/mswindu/jnav/blob/main/docs/ru/setup.md#удаление).

## Участие в разработке

Сообщения об ошибках и pull request'ы приветствуются. Как собрать из исходников и как устроен проект — в
[CONTRIBUTING.md](https://github.com/mswindu/jnav/blob/main/CONTRIBUTING.md).

## Лицензия

[MIT](https://github.com/mswindu/jnav/blob/main/LICENSE). Сторонние компоненты в составе пакета и их лицензии —
в [THIRD-PARTY-NOTICES.md](https://github.com/mswindu/jnav/blob/main/THIRD-PARTY-NOTICES.md).
