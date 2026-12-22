# Maven

[README](https://github.com/mswindu/jnav/blob/main/README.ru.md) · [English version](../maven.md)

## Что jnav определяет сам

Обычно настраивать ничего не нужно: для каждой Maven-сборки jnav сам определяет, как вы её собираете, и показывает
это в `jnav trust` и `jnav status`:

- **settings.xml и локальный репозиторий** в таком порядке: параметры `jnav maven` (ниже), `.mvn/maven.config`
  проекта (`-s`, `-Dmaven.repo.local=`), `MAVEN_ARGS`, `settings.xml`, который лежит в проекте
  (см. ниже), настройки Maven проекта IntelliJ IDEA (`.idea/workspace.xml`:
  *User settings file*, *Local repository*), затем умолчания Maven (`~/.m2/settings.xml` и `conf/settings.xml`
  установки Maven).
- **Сам Maven**: выбранный в IntelliJ IDEA свой Maven, `mvnw` проекта (или ближайший выше, если вы
  разрешили и ту папку), `mvn` из `PATH`, Maven из установленной IntelliJ IDEA. Если один не запускается
  (например, `mvnw` не может скачать Maven в закрытом контуре), берётся следующий. Если нет ни `JAVA_HOME`, ни `java` в `PATH`, Maven запускается на JDK самого jnav.
- **Как jnav спрашивает Maven**: jnav подключает к Maven своё небольшое расширение (`-Dmaven.ext.class.path`, jar в
  кэше jnav) и один раз запускает фазу `validate`, отключив плагины проекта; расширение внутри Maven разрешает
  зависимости (и sources jar) всех модулей. Для этого ничего не нужно скачивать, и ни одна цель плагинов проекта не
  выполняется (расширения сборки загружаются, как при любом запуске Maven). Если какой-то Maven расширение не
  загружает, jnav переходит на **maven-dependency-plugin** (`jnav status` об этом пишет): 3.8.1; если его нет в вашем
  репозитории — версия, которую использует проект, затем самая новая из уже скачанных в локальный репозиторий.

У каждой сборки workspace свои настройки, поэтому в одном workspace могут быть приложения с разными `settings.xml`.
Если Maven падает (нет доступа к Maven Central, неизвестный хост, сертификат, 401/403), в ответе сказано, какой
settings.xml использовался и какой командой это исправить. Если Maven помнит прошлую неудачную загрузку (и сутки не
пробует снова), jnav один раз повторяет его с `-U`.

## Задать параметры самому

Так параметры задаются явно для каталога и всех сборок внутри (более глубокий каталог переопределяет отдельные
параметры; про `~` в путях — [Пути в примерах](setup.md#пути-в-примерах)):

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

## settings.xml в проекте

`settings.xml`, который лежит в проекте (в корне, `.mvn/` или `.m2/`; подходит и единственный там файл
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

## Переменные окружения в settings.xml

Переменные окружения в `settings.xml` (`${env.NEXUS_PASSWORD}` и подобные) попадают в Maven:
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

## Модули, зависящие друг от друга

Модули, зависящие друг от друга, не нужно собирать или устанавливать: jnav читает их из POM модулей. Maven 3.9+
для этого нужен, только если jnav перешёл на maven-dependency-plugin; со старым Maven их зависимости тогда не попадают в
список, и ответ об этом говорит, а `jnav maven <dir> --compile` разрешает jnav запускать `mvn compile` (обновляет
`target/`).
