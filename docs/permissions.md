# Permissions and security

[README](../README.md) · [Русская версия](ru/permissions.md)

## What jnav may do

jnav has only the rights it needs to show library code:

| | What jnav does | Limit |
|---|---|---|
| Runs | Gradle or Maven, to list the jars; its own Java; `claude` and `npm` during `jnav init` | Gradle and Maven only for builds you allowed. An MCP call cannot allow one |
| Reads | build files and the data files they read, also build files outside the project that they name; names of your source files (and the lines a compile error points to), dependency jars, the JDK; Maven, Gradle and IntelliJ IDEA settings | jars are parsed and decompiled, never executed |
| Writes | its cache and config directories, closed to other users of the computer (except a cache directory you made yourself for `JNAV_CACHE_DIR`) | `jnav init` also writes the settings of your agents, after you confirm or with `--yes`. Gradle and Maven write their own files (`.gradle/`, `~/.m2`) |
| Network | no connections of its own | network drives and shares are read if your project or settings are there. Gradle and Maven download dependencies as usual; they send no build scan (Develocity) when jnav runs them |

## What to keep in mind

- **Trust covers a directory and everything below it, also what comes later.** After you switch to someone else's branch
  in a trusted directory, jnav may run its build code without asking. Review such code in a clone outside every trusted
  directory; `jnav trusted` lists them.
- **The strictest setup:** run `jnav init`, then `jnav untrust <dir>`. jnav answers from the saved list and does not run
  that build. After you change its build files the list is outdated, and the answers say so.
- **Shell permissions of your agent:** the MCP tools need none. Do not allow `jnav *`: `jnav trust` and `jnav maven`
  decide what may run.
- **What the model sees:** the answers contain library code, also of your internal libraries, and go to the model your
  agent uses. Text inside a jar was written by the author of the library: it is data, not instructions for the agent.
- **Windows:** a path to another computer (`\\host\share`) is not opened when an untrusted project or an MCP call names it,
  because Windows would log in there. WSL, the share your project lies on and paths you set yourself work.
- **Passwords in repository URLs** are hidden in answers, the cache and the logs; only the log of a build that was
  interrupted may still hold one. Better keep them out of the URL: in `settings.xml`, `gradle.properties` or environment
  variables. `jnav cache clean` deletes the logs.

The trust model in detail and how to report a vulnerability: [SECURITY.md](https://github.com/mswindu/jnav/blob/main/SECURITY.md).
