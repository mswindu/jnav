# jnav

[![CI](https://github.com/mswindu/jnav/actions/workflows/ci.yml/badge.svg)](https://github.com/mswindu/jnav/actions/workflows/ci.yml)
[![npm](https://img.shields.io/npm/v/@mswindu/jnav.svg)](https://www.npmjs.com/package/@mswindu/jnav)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](https://github.com/mswindu/jnav/blob/main/LICENSE)

**ИИ-агент пишет Java-код с библиотеками, которые помнит лишь наполовину. jnav показывает ему настоящий код.**

Популярные библиотеки модель знает по памяти, и часто в другой версии, а внутренние библиотеки вашей компании не знает
вовсе. С jnav агент смотрит, а не угадывает: один вызов возвращает настоящие сигнатуры и код класса или метода из тех самых
jar, с которыми собирается ваш проект на Gradle или Maven, даже если исходников нет.

jnav — [MCP](https://modelcontextprotocol.io)-сервер для Claude Code, Codex, Cursor и других агентов и утилита командной
строки. Всё работает локально, IDE не нужна. Установите его один раз, если агент пишет на Java с внутренними или быстро
меняющимися библиотеками: вызывать jnav он будет сам.

[Быстрый старт](#быстрый-старт) · [Документация](#документация) ·
[Если что-то не работает](https://github.com/mswindu/jnav/blob/main/docs/ru/troubleshooting.md) ·
[Список изменений](https://github.com/mswindu/jnav/blob/main/CHANGELOG.md) ·
[English version](https://github.com/mswindu/jnav/blob/main/README.md)

![jnav lookup показывает, что есть во внутренней библиотеке без исходников, код одного её метода и код метода Spring в версии проекта](https://raw.githubusercontent.com/mswindu/jnav/main/assets/demo.gif)

## Что меняется

| Что нужно агенту | Без jnav | С jnav |
|---|---|---|
| класс вашей внутренней библиотеки | знать его он не может: угадывает или распаковывает jar | `java_lookup "BillingClient"`: методы, а у короткого класса весь код; если исходников нет — декомпилированный |
| метод Spring, Jackson, ... | часто пишет по памяти, возможно, для другой версии | `java_lookup "RestClient.create(String)"`: сигнатура, документация и код из той версии, что в вашей сборке |
| метод JDK | может взять метод новее, чем Java проекта | `java_lookup "List.reversed"`: "NOT available in Java 17, which this project compiles for" |
| файл конфигурации внутри jar | ищет jar и распаковывает | `java_source "META-INF/spring/*.imports"`: до трёх подходящих файлов с текстом, остальные списком |

## Инструменты

### `java_lookup` — основной

Агент вызывает его, прежде чем писать код, который использует библиотеку. Запрос может быть неточным: класс, метод с
типами параметров или без них, библиотека, пакет.

- **Класс** → его методы и поля; короткий класс → весь код.
- **Метод или поле** → его код, а если есть исходники, то и документация; много перегрузок → их сигнатуры.
- **Библиотека или пакет** → список классов; большая библиотека → список пакетов.

Например, агенту нужна `billing-client` — внутренняя библиотека без исходников. То же в терминале:

```
$ jnav lookup BillingClient.charge
Method com.acme.billing.BillingClient.charge
From: com.acme:billing-client:3.2.0 (build: shop)

Code: decompiled (Vineflower 1.12.0, no sources available)
// com/acme/billing/BillingClient.java, lines 10-16
public Receipt charge(String customerId, Money amount, String idempotencyKey) {
    if (amount.cents() <= 0L) {
        throw new IllegalArgumentException("amount must be positive");
    } else {
        return this.gateway.send(new ChargeRequest(customerId, amount, idempotencyKey));
    }
}
```

### `java_source` — чтобы читать дальше

Показывает класс по номерам строк, если ответа `java_lookup` не хватило, и файлы внутри jar: `META-INF/services/*`,
`*.properties` и другие.

### `java_explain_error` — когда сборка уже упала

Берёт вывод компилятора и для каждой ошибки, связанной с классом библиотеки, показывает, что есть на самом деле: перегрузки, правильный
импорт, чем заменить удалённый метод. Агенту, который сначала смотрит, он нужен редко.

## Быстрый старт

Нужны JDK 21+ для самого jnav (проект может собираться и под более старую Java), Node.js 20+ и проект на Gradle или Maven.
Работает на Windows, macOS и Linux.

```
npm install -g @mswindu/jnav
cd <ваш проект или workspace>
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

Или через npx (он спросит и сам установит jnav глобально): `npx -y @mswindu/jnav@latest init <ваш проект>` — **из домашнего
каталога**. Внутри проекта, которому вы не доверяете, npx возьмёт пакет с таким же именем, если он там лежит. Каждый шаг
подробно:
[Настройка](https://github.com/mswindu/jnav/blob/main/docs/ru/setup.md).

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
