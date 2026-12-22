# Если что-то не работает

[README](https://github.com/mswindu/jnav/blob/main/README.ru.md) · [English version](../troubleshooting.md)

Начните с `jnav doctor` в каталоге проекта: он проверяет Java, записи агентов, сборки и MCP-сервер и для каждой
проблемы называет команду, которая её исправит. Он ничего не меняет и не запускает сборку. `jnav status` подробно
показывает каждую сборку: разрешены ли её зависимости и если нет, то почему. Пометки в ответах jnav называют сборку и
команду, которая это исправит.

- **Первый ответ говорит, что зависимости ещё разрешаются** (`still being resolved`). Первый запуск в проекте ждёт,
  пока Gradle/Maven скачают зависимости; с пустым кэшем это минуты. Вызов MCP ждёт до 30 с, потом отвечает тем, что
  готово, с пометкой `results may be incomplete`. Повторите вызов через минуту или запустите `jnav status`
  в терминале: он дождётся конца разрешения (до 25 мин).
- **`not trusted` или `jnav is not allowed to run Gradle there`** (или `Maven`). Выполните в терминале команду
  `jnav init "<dir>"` из пометки. См. [Разрешить запуск сборки](setup.md#разрешить-запуск-сборки).
- **`no Gradle or Maven build found in <dir>`.** Агент запустил сервер в другом каталоге (или сообщил другую папку
  через MCP roots). Закрепите проект через `jnav init --pin <dir>` (закрепит для всех проектов этих агентов) или
  `jnav mcp-config --project <dir>` и обновите запись в настройках агента, или передайте `project_dir` в вызове.
- **`project_dir does not exist: <dir>`.** Каталог в вызове или в `jnav mcp-config --project` указан неверно.
  Выполните `jnav mcp-config --project <полный путь>` заново и обновите запись в настройках агента.
- **Класс «не найден», хотя проект его использует.** Если в ответе нет `results may be incomplete`, класса нет
  в classpath этой сборки: проверьте зависимость или передайте `project_dir` той сборки, где он есть. Это может быть и
  класс самого проекта в файле с другим именем: такой jnav не находит, поищите его в исходниках. Если пометка есть,
  `jnav status` покажет, какая сборка не разрешилась и почему.
- **Maven падает: 401/403, неизвестный хост, сертификат, нет доступа к Maven Central.** В пометке сказано, какой
  `settings.xml` использовался и какой командой это исправить. Обычно дело в неверном `settings.xml`: задайте свой
  через `jnav maven <dir> --settings <файл>`. См. [Maven](maven.md).
- **`jnav init` всё разрешил, а в ответах агенту сказано, что Gradle или Maven упал.** После изменения build-файлов сервер
  разрешает зависимости заново в окружении агента, где может не быть переменных вашего терминала (`MAVEN_ARGS`,
  `MAVEN_OPTS`, прокси). Храните нужное сборке в `.mvn/maven.config`, `gradle.properties` или [`jnav maven`](maven.md).
- **Gradle падает в закрытой сети.** В пометке сказано, что оказалось недоступно. Прокси задаётся в
  `~/.gradle/gradle.properties` (`systemProp.https.proxyHost`, `systemProp.https.proxyPort`), зеркало для самого Gradle — в
  `distributionUrl` в `gradle/wrapper/gradle-wrapper.properties`.
- **`${env.X}` в `settings.xml` пустая.** Агент, запущенный из GUI, не видит переменные из профиля вашей оболочки.
  См. «Переменные окружения в settings.xml» в разделе [Maven](maven.md).
- **`the project compiles for Java N, but jnav runs on JDK M`.** Установите JDK новее или укажите её в
  `JNAV_JAVA_HOME` (см. [Как задать переменные окружения](configuration.md#как-задать-переменные-окружения)); `jnav
  java` покажет, какая JDK используется.
- **`npm install -g` падает с `EACCES` (macOS, Linux).** npm не может писать в системный каталог Node.js. Не
  используйте `sudo`: установите Node.js через менеджер версий (nvm, fnm, Volta) или дайте npm каталог в домашней
  папке — `npm config set prefix ~/.npm-global` — и добавьте `~/.npm-global/bin` в `PATH`.
- **`EBUSY` или `EPERM` при обновлении на Windows.** Закройте агентов, которые используют jnav, и повторите
  обновление (см. [Обновление](setup.md#обновление)).

Не помогло? `jnav status` печатает путь к логу jnav. Создайте [issue](https://github.com/mswindu/jnav/issues)
с выводом `jnav status` и частью лога о сбое.
