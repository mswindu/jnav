# jnav

[![CI](https://github.com/mswindu/jnav/actions/workflows/ci.yml/badge.svg)](https://github.com/mswindu/jnav/actions/workflows/ci.yml)
[![npm](https://img.shields.io/npm/v/@mswindu/jnav.svg)](https://www.npmjs.com/package/@mswindu/jnav)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](https://github.com/mswindu/jnav/blob/main/LICENSE)

**Показывает ИИ-агенту реальный код Java-библиотек — в тех версиях, которые подключены к проекту.**

jnav — [MCP](https://modelcontextprotocol.io)-сервер и CLI. Агент получает классы, методы и ресурсы jar-зависимостей
проекта (в том числе внутренних библиотек компании) и классов JDK. Classpath берётся из сборки Gradle или Maven,
поэтому ответ совпадает с тем, что видит компилятор, а не с тем, что помнит модель. Без IDE и сетевых сервисов: всё
работает локально.

[Быстрый старт](#быстрый-старт) · [Документация](#документация) ·
[Если что-то не работает](https://github.com/mswindu/jnav/blob/main/docs/ru/troubleshooting.md) ·
[Список изменений](https://github.com/mswindu/jnav/blob/main/CHANGELOG.md) ·
[English version](https://github.com/mswindu/jnav/blob/main/README.md)

![jnav lookup показывает методы RestClient.Builder, код RestClient.create и то, что List.reversed недоступен в Java 17](https://raw.githubusercontent.com/mswindu/jnav/main/assets/demo.gif)

## Пример

Прежде чем писать код, агент смотрит настоящий метод — в той версии, что подключена к проекту:

```
$ jnav lookup "RestClient.create(String)"
Method org.springframework.web.client.RestClient.create (4 overloads)
From: org.springframework:spring-web:7.0.10 (build: shop)

Code: source (sources.jar)
// org/springframework/web/client/RestClient.java, lines 153-161
...
static RestClient create(String baseUrl) {
	return new DefaultRestClientBuilder().baseUrl(baseUrl).build();
}
...
```

Метод JDK новее, чем версия Java в проекте:

```
$ jnav lookup "List.reversed"
Method java.util.List.reversed
From: JDK 25

Code: source (src.zip)
WARNING: reversed appeared in Java 21 and is NOT available in Java 17, which this project compiles for.
// java/util/List.java, lines 885-903
...
```

Сборка падает на методе, которого нет. jnav показывает те, что есть:

```
$ jnav explain-error build.log
[1] App.java:10  cannot find symbol: method readValues(String,Class<Foo>) in ObjectMapper
    Overloads of com.fasterxml.jackson.databind.ObjectMapper.readValues:
      public <T> MappingIterator<T> readValues(com.fasterxml.jackson.core.JsonParser p, Class<T> valueType) throws java.io.IOException
      ...
    Code: jnav lookup "com.fasterxml.jackson.databind.ObjectMapper.readValues"
```

Агент получает такие же ответы через MCP.

## Зачем

Агент пишет код по памяти: метод переименован две версии назад, такой перегрузки нет. Компиляция падает, агент
угадывает снова. С jnav агент проверяет, а не угадывает:

- **Точные версии.** Classpath — из самой сборки, отдельно для каждой сборки в workspace из нескольких репозиториев.
- **Настоящий код.** Из `*-sources.jar` или `src.zip` JDK; декомпиляция, если исходников нет.
- **Имя можно писать неточно.** `RestClient.Builder.baseUrl`, `ObjectMapper.readValue(String, Class)`, `new ObjectMapper`:
  один вызов, простые и полные имена.
- **Учёт версии Java.** API JDK сверяется с версией, под которую собирается проект.
- **Для моделей, в том числе небольших.** Три инструмента, короткие текстовые ответы с явным следующим шагом.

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

## Инструменты

| Инструмент | Что делает |
|---|---|
| `java_lookup` | Класс → его методы и поля, а короткий — весь код сразу. Метод или поле → его код (из sources или декомпилированный). Библиотека (`group:artifact`) или пакет → список классов. Принимает неточные имена. |
| `java_source` | Код класса по номерам строк; файлы ресурсов внутри jar (`META-INF/spring/*.imports`, `META-INF/services/*`, `*.properties`). |
| `java_explain_error` | Разбор ошибок компиляции по классам библиотек: что есть на самом деле, правильные сигнатуры и импорты, чем можно заменить удалённый метод. |

То же из командной строки — для вас или для агентов без MCP:

```
jnav lookup "ObjectMapper.readValue(String, Class)"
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
