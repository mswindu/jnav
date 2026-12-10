# jnav

[![CI](https://github.com/mswindu/jnav/actions/workflows/ci.yml/badge.svg)](https://github.com/mswindu/jnav/actions/workflows/ci.yml)
[![npm](https://img.shields.io/npm/v/@mswindu/jnav.svg)](https://www.npmjs.com/package/@mswindu/jnav)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](https://github.com/mswindu/jnav/blob/main/LICENSE)

**Show AI coding agents the real code of Java libraries — in the exact versions your project uses.**

jnav is an [MCP](https://modelcontextprotocol.io) server and CLI that lets an agent look up classes, methods and
resources of a project's jar dependencies (including internal company libraries) and of the JDK. It reads the
classpath from your Gradle or Maven build, so answers match what the compiler sees, not what the model remembers.
No IDE, no network service: everything runs locally.

[Русская версия](https://github.com/mswindu/jnav/blob/main/README.ru.md)

## Why

Agents write Java against library APIs they half-remember: a method that was renamed two versions ago, an overload
that does not exist, a JDK method newer than the project's Java release. The compiler fails, the agent guesses again.
jnav closes that loop:

- **One call, forgiving input.** `RestClient`, `RestClient.Builder.baseUrl`, `ObjectMapper.readValue(String, Class)`,
  `new ObjectMapper` — simple or qualified names, with or without parameter types.
- **Real code.** Source from `*-sources.jar` or the JDK's `src.zip`; decompiled (Vineflower) when there are no sources.
- **Exact versions.** The classpath comes from the build itself, per build in a multi-repository workspace.
  Different versions of one library across builds are reported explicitly.
- **Java release awareness.** JDK API is checked against the release the project compiles for:
  `List.reversed()` in a Java 17 project is flagged as unavailable.
- **Compile error explanations.** Feed it `javac`/Gradle/Maven output and get the methods that really exist,
  correct signatures and imports.
- **Made for models, including small ones.** Three tools, short plain-text answers with an explicit next step,
  a hard cap on answer size.

## Example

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

## Requirements

- **JDK 21 or newer** (25 recommended) to run jnav. It does not have to match the project's Java version.
  A full JDK is preferred: its `lib/ct.sym` is used to check JDK API against the project's release (a JRE lacks it).
- **Node.js 20+** (the `jnav` command is a small Node.js launcher).
- **Gradle or Maven** for your projects: a wrapper (`gradlew`, `mvnw`), the command on `PATH`, or (Maven) the one
  bundled with IntelliJ IDEA. Maven 3.9+ is recommended for multi-module builds (see [Maven](#maven)).

Windows, macOS and Linux are supported.

## Installation

```
npm install -g @mswindu/jnav
jnav version
jnav java        # which JDK jnav runs on
```

The package is published under the `@mswindu` scope; the command it installs is `jnav`.

Without access to npmjs.com (through a mirror or from a file): `npm install -g jnav-<version>.tgz`. The `.tgz` is
attached to every [GitHub release](https://github.com/mswindu/jnav/releases).

jnav picks the JDK in this order: `JNAV_JAVA_HOME` if set; otherwise the newest JDK 21+ among `JAVA_HOME`,
the usual install locations (Windows `Program Files\<vendor>`, macOS `java_home`/Homebrew, Linux `/usr/lib/jvm`,
`~/.jdks`, SDKMAN, asdf) and `PATH`.

### Update

```
npm install -g @mswindu/jnav@latest
jnav version
```

`npm view @mswindu/jnav version` shows the latest version; what changed is in the
[changelog](https://github.com/mswindu/jnav/blob/main/CHANGELOG.md).
Then restart the agent (or reload its MCP servers): a running `jnav mcp` stays on the old version until it restarts.
On Windows quit the agents that use jnav before updating: a running jnav keeps its jar open, and npm may fail to
replace it (`EBUSY`, `EPERM`). Trusted directories, `jnav maven` options and caches are kept; if the new version
resolves dependencies differently, the first request after the update resolves them again. Without access to
npmjs.com, install the new release's `.tgz` the same way as the first time.

## Setup

### 1. Trust your workspace

To read the classpath jnav runs your Gradle/Maven build, which executes the project's build code. It does so only in
directories you trust explicitly:

```
jnav trust ~/work/my-workspace
```

Trust covers the directory and everything below it. Manage it with `jnav trusted` and `jnav untrust <dir>`.

### 2. Register the MCP server with your agent

```
jnav mcp-config
```

prints ready-to-paste entries with absolute paths (they work on Windows too): JSON `mcpServers` for most clients,
TOML for Codex, and a `claude mcp add` command for Claude Code.

The server looks for builds in the directory the agent starts it in: inside a build — its root; in a workspace
folder (for example specs plus `repositories/`) — every build below. If your agent starts servers elsewhere,
pin the directory:

```
jnav mcp-config --project ~/work/my-workspace
```

### 3. Tell the agent when to use it

Add this to your agent's instruction file (`AGENTS.md`, `CLAUDE.md` or similar); `jnav mcp-config` prints it too:

```markdown
## Java libraries
Use the jnav MCP tools for the code of Java libraries (jar dependencies, including internal company libraries) and JDK classes.
- Before writing or changing code that calls a library class, call java_lookup with the class or method name
  (for example "RestClient.Builder.baseUrl") and use the real signatures from the answer. Do not guess library APIs.
- If compilation fails on a library class ("cannot find symbol", "cannot be applied", "no suitable method"),
  call java_explain_error with the compiler output.
- For configuration files inside jars (META-INF/..., *.properties) use java_source.
```

### 4. Check

```
cd ~/work/my-workspace
jnav status
jnav lookup "ObjectMapper.readValue(String, Class)"
```

`jnav status` lists the builds found, how many jars and sources were resolved, what failed and why. The first run in a
project waits for Gradle/Maven (minutes with a cold cache); after that the jar list comes from the cache and is
re-resolved only when build files change.

## Maven

Nothing to configure in the usual case: for every Maven build jnav detects how you build it and shows it in
`jnav trust` and `jnav status`:

- **settings.xml and local repository**, in this order: `jnav maven` options (below), the project's
  `.mvn/maven.config` (`-s`, `-Dmaven.repo.local=`), `MAVEN_ARGS`, the IntelliJ IDEA project's Maven settings
  (`.idea/workspace.xml`: *User settings file*, *Local repository*), then Maven's defaults (`~/.m2/settings.xml` and
  the installation's `conf/settings.xml`).
- **Maven itself**: a custom Maven chosen in IntelliJ IDEA, the project's `mvnw`, `mvn` on `PATH`, the Maven bundled
  with an installed IntelliJ IDEA. If one cannot start (for example `mvnw` cannot download Maven in a closed network),
  the next is used. Without `JAVA_HOME` and `java` on `PATH`, Maven runs on jnav's JDK.
- **maven-dependency-plugin**: 3.8.1; if your repository does not have it, the version your project uses, then the
  newest one already in the local repository.

Each build of a workspace gets its own settings, so a workspace may hold applications built with different
`settings.xml` files. When Maven fails (no access to Maven Central, unknown host, certificate, 401/403), the answer
says which settings.xml was used and the command to fix it. To set things explicitly for a directory and every build
below it (deeper directories override single options):

```
jnav maven ~/work/my-workspace --settings ~/corp/settings.xml
jnav maven ~/work/my-workspace/app2 --repo D:/m2 --arg -Pcorp
jnav maven ~/work/my-workspace               # show what each build uses and why
jnav maven ~/work/my-workspace --reset
```

Other options: `--global-settings <file>`, `--home <Maven directory>`, `--plugin-version <v>`, `--no-args`,
`--compile`.

A `settings.xml` that merely lies in the project is not used by itself (plain `mvn` ignores it too). From the
project root:

```
jnav maven . --settings settings.xml   # relative to the current directory, stored as an absolute path
jnav maven .                           # settings.xml: <project>/settings.xml (jnav maven ...)
```

To make `mvn`, IntelliJ IDEA and CI use it as well, put it into the project's `.mvn/maven.config` instead: `-s` and
`settings.xml` on two lines (Maven 3.9+ reads each line as one argument; the path is relative to the project root).

**Environment variables in settings.xml** (`${env.NEXUS_PASSWORD}` and the like) reach Maven from:
- the environment jnav was started with. An agent started from the GUI does not get variables from `~/.bashrc` or
  `~/.zshrc`;
- the files `mvn` itself runs first: `~/.mavenrc` on Linux/macOS (`export NAME=value`),
  `%USERPROFILE%\mavenrc_pre.cmd` on Windows (`set NAME=value`; `mvn.cmd` does not read `~/.mavenrc`);
- IntelliJ IDEA's Maven Runner settings (*Environment variables*). Also passed: the `-D` options of the importer's
  *VM options* (IDEA resolves dependencies with them) and the network/TLS ones (proxy, truststore) of the Runner's
  *VM options* and *Properties*;
- `jnav maven <dir> --env NAME=value` (`NAME=` unsets, `--no-env` clears). Stored in plain text, like IDEA's own
  settings in `.idea/workspace.xml`: for passwords prefer the system environment or the rc files.

`jnav status` lists the variable names, never their values, and flags a `${env.X}` that none of these sets. The note
on a failed resolution names it too.

**Modules that depend on each other** do not need to be built or installed: jnav reads them from the modules' POMs
(Maven 3.9+). With an older Maven their dependencies are missing and the answer says so; `jnav maven <dir> --compile`
then allows jnav to run `mvn compile` (it updates `target/`).

## MCP tools

| Tool | What it does |
|---|---|
| `java_lookup` | Class → its methods and fields. Method or field → its code (from sources or decompiled). Accepts inexact names. |
| `java_source` | Class source by line range; resource files inside jars (`META-INF/spring/*.imports`, `META-INF/services/*`, `*.properties`). |
| `java_explain_error` | Explains compile errors about library classes: what really exists, correct signatures and imports. |

Each tool takes an optional `project_dir`. jnav uses only the `tools` part of MCP, so it works with simple clients.

## CLI

The same operations are available without MCP, for agents that run shell commands:

```
jnav lookup <class or member> [--all]                 class outline or member code
jnav source <class|resource> [from] [to] [--artifact <text>]
jnav explain-error [file|-]                           explain compile errors (stdin by default)
jnav status                                           builds, coverage, cache, JDK
jnav trust [dir] | jnav untrust <dir> | jnav trusted  manage trusted directories
jnav maven [dir] [options]                            how Maven runs for the builds in dir (see Maven)
jnav cache clean                                      delete cached dependency lists and decompiled code
jnav mcp-config [--project <dir>]                     print the MCP server entry
jnav java | jnav version
```

`lookup`, `source`, `explain-error` and `status` accept `--project <dir>` (default: the current directory or `JNAV_PROJECT_DIR`).

## Reading the answers

- `From:` — the artifact and version a class comes from and the build that uses it. Bracketed notes appear when the
  jar is not on the main compile classpath: `[test classpath only ...]`, `[runtime only ...]`,
  `[only in integrationTestCompileClasspath ...]`. When builds of the workspace use the jar differently, the note
  names the builds it applies to: `(build: one, two) [in one: test classpath only ...]`.
- `NOTE: the builds of this workspace use different versions of this library` — one version is shown; pass
  `project_dir` of the other build to see its version.
- `NOT available in Java N` — a JDK method or class is newer than the release the project compiles for.
- `Code: source (sources.jar)` — real source; `decompiled` — no sources available, or the library is not written in Java.
- `Note: results may be incomplete` — some dependencies are not resolved yet (build failed, directory not trusted,
  resolution still running, or build files just changed). A negative answer **without** this note means the class is
  not on the project's classpath.
- Classes of the project itself are not indexed: jnav answers with the path to their source file.

## What jnav does to your project

- jnav writes nothing into project directories itself. Gradle and Maven create their usual service directories when
  run (`.gradle/`, `build/` of `buildSrc`).
- jnav builds nothing: Maven modules that depend on each other are read from their POMs. Only if you allow it with
  `jnav maven <dir> --compile` (needed for Maven older than 3.9) does it run `mvn compile`, which updates `target/`.
- Maven 4 itself creates `target/` directories (`project-local-repo`) even when it only reads dependencies.
- If a Gradle toolchain JDK is not installed, dependencies are resolved for the toolchain's language version without
  that JDK (noted in `jnav status`).
- After a build file changes, the next call waits (up to 30 s) for the new dependency list instead of answering from
  the old one. Rebuilt jars (SNAPSHOTs) are re-read; idle jars are closed after 10 s so they do not block
  `mvn install` on Windows.

See [SECURITY.md](https://github.com/mswindu/jnav/blob/main/SECURITY.md) for the trust model.

## Files and environment

| What | Windows | macOS | Linux |
|---|---|---|---|
| Cache (jar lists, decompiled code, log) | `%LOCALAPPDATA%\jnav\cache` | `~/Library/Caches/jnav` | `$XDG_CACHE_HOME/jnav` (`~/.cache/jnav`) |
| Trusted directories | `%APPDATA%\jnav\trusted.txt` | `~/Library/Application Support/jnav/trusted.txt` | `$XDG_CONFIG_HOME/jnav/trusted.txt` (`~/.config/jnav`) |
| Maven options (`jnav maven`) | `%APPDATA%\jnav\maven.json` | `~/Library/Application Support/jnav/maven.json` | `$XDG_CONFIG_HOME/jnav/maven.json` |

| Variable | Effect |
|---|---|
| `JNAV_JAVA_HOME` | JDK to run jnav on |
| `JNAV_PROJECT_DIR` | Default project or workspace directory |
| `JNAV_HOME` | Put cache (`cache/`) and config (`config/`) under this directory |
| `JNAV_CACHE_DIR` | Cache directory only |
| `JNAV_NO_CDS` | Disable the Class Data Sharing archive that speeds up JVM start |

The log path is shown by `jnav status`.

## Uninstall

```
npm uninstall -g @mswindu/jnav
```

Then remove the jnav entry from your agent settings and, optionally, the cache and config directories above.

## Contributing

Bug reports and pull requests are welcome. See [CONTRIBUTING.md](https://github.com/mswindu/jnav/blob/main/CONTRIBUTING.md)
for building from source and the project layout.

## License

[MIT](https://github.com/mswindu/jnav/blob/main/LICENSE). Bundled third-party components and their licenses are
listed in [THIRD-PARTY-NOTICES.md](https://github.com/mswindu/jnav/blob/main/THIRD-PARTY-NOTICES.md).
