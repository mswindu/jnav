# Файлы и переменные окружения

[README](https://github.com/mswindu/jnav/blob/main/README.ru.md) · [English version](../configuration.md)

## Файлы

| Что | Windows | macOS | Linux |
|---|---|---|---|
| Кэш (списки jar, декомпиляция, лог) | `%LOCALAPPDATA%\jnav\cache` | `~/Library/Caches/jnav` | `$XDG_CACHE_HOME/jnav` (`~/.cache/jnav`) |
| Доверенные каталоги | `%APPDATA%\jnav\trusted.txt` | `~/Library/Application Support/jnav/trusted.txt` | `$XDG_CONFIG_HOME/jnav/trusted.txt` (`~/.config/jnav`) |
| Параметры Maven (`jnav maven`) | `%APPDATA%\jnav\maven.json` | `~/Library/Application Support/jnav/maven.json` | `$XDG_CONFIG_HOME/jnav/maven.json` |

## Переменные окружения

| Переменная | Что делает |
|---|---|
| `JNAV_JAVA_HOME` | JDK, на которой запускается jnav |
| `JNAV_PROJECT_DIR` | Каталог проекта или workspace по умолчанию |
| `JNAV_HOME` | Кэш (`cache/`) и конфиг (`config/`) внутри этого каталога |
| `JNAV_CACHE_DIR` | Только каталог кэша |
| `JNAV_NO_CDS` | Отключить архив Class Data Sharing, ускоряющий запуск JVM |

Путь к логу показывает `jnav status`.

## Как задать переменные окружения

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
