# Files and environment variables

[README](../README.md) · [Русская версия](ru/configuration.md)

## Files

| What | Windows | macOS | Linux |
|---|---|---|---|
| Cache (jar lists, decompiled code, log) | `%LOCALAPPDATA%\jnav\cache` | `~/Library/Caches/jnav` | `$XDG_CACHE_HOME/jnav` (`~/.cache/jnav`) |
| Trusted directories | `%APPDATA%\jnav\trusted.txt` | `~/Library/Application Support/jnav/trusted.txt` | `$XDG_CONFIG_HOME/jnav/trusted.txt` (`~/.config/jnav`) |
| Maven options (`jnav maven`) | `%APPDATA%\jnav\maven.json` | `~/Library/Application Support/jnav/maven.json` | `$XDG_CONFIG_HOME/jnav/maven.json` |

## Environment variables

| Variable | Effect |
|---|---|
| `JNAV_JAVA_HOME` | JDK to run jnav on |
| `JNAV_PROJECT_DIR` | Default project or workspace directory |
| `JNAV_HOME` | Put cache (`cache/`) and config (`config/`) under this directory |
| `JNAV_CACHE_DIR` | Cache directory only |
| `JNAV_NO_CDS` | Disable the Class Data Sharing archive that speeds up JVM start |

The log path is shown by `jnav status`.

## Setting environment variables

```
# macOS / Linux (bash, zsh): this shell only; add the line to ~/.zshrc or ~/.bashrc to keep it
export JNAV_JAVA_HOME=/path/to/jdk-25

# Windows, PowerShell: this window only
$env:JNAV_JAVA_HOME = "C:\Program Files\Java\jdk-25"

# Windows, cmd: this window only
set "JNAV_JAVA_HOME=C:\Program Files\Java\jdk-25"

# Windows, PowerShell or cmd: for your user, in programs started later
setx JNAV_JAVA_HOME "C:\Program Files\Java\jdk-25"
```

After `setx`, restart the agent (from a new terminal window if you start it from one). An agent started from the GUI
(macOS Dock, Windows Start menu) does not read shell profiles such as `~/.zshrc`. For such an agent, put the variable
into the jnav entry of its MCP settings: most clients accept an `env` object there, for example
`"env": { "JNAV_JAVA_HOME": "/path/to/jdk-25" }`. On Windows double the backslashes in JSON:
`"C:\\Program Files\\Java\\jdk-25"`.
