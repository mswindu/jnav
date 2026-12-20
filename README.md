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

**New here?** Start with [Quick start](#quick-start).
**Already using jnav?** [Update](#update) · [CLI](#cli) · [Reading the answers](#reading-the-answers) ·
[Troubleshooting](#troubleshooting) · [Maven](#maven) · [Security](#security)

## Why

Agents write Java against library APIs they half-remember: a method that was renamed two versions ago, an overload
that does not exist, a JDK method newer than the project's Java release. The compiler fails, the agent guesses again.
jnav lets the agent check instead of guess:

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

## Quick start

You need JDK 21+, Node.js 20+ and a Gradle or Maven project (details: [Requirements](#requirements)).
The commands are the same on Windows, macOS and Linux (in cmd, change the drive too: `cd /d <dir>`).

```
npm install -g @mswindu/jnav
cd <your project or workspace>
jnav init
```

or, without installing first (it asks, then installs jnav globally), from your home directory:

```
cd ~
npx -y @mswindu/jnav@latest init <your project or workspace>
```

Do not run `npx` inside a project you do not trust: npx prefers a package of the same name that lies in the project.

`jnav init` does the whole setup and asks before it changes or runs anything:

1. It finds the coding agents on this machine (Claude Code, Codex, Gemini CLI, Qwen Code, GigaCode, Cursor), shows what
   it will change in their user settings and, after you confirm, registers the MCP server and adds the instructions.
   For another client, `jnav mcp-config` prints the entry to paste.
2. It lists the Gradle/Maven builds of the directory and asks whether jnav may run them: that is how it reads the
   classpath, and it executes the project's build code.
3. It waits for Gradle/Maven to resolve the dependencies — minutes on the first run with a cold cache. The last line
   shows how many builds are done and which one runs now. A build that fails is shown with what to do about it. A Maven
   project with a `settings.xml` of its own is resolved with that file; [Maven](#maven) says how to choose another.
4. It starts the MCP server the way your agents will and looks up one class of your dependencies. `Ready` means it works;
   `Ready except` names what is left to do.

Restart the agents, and that is all. In another project run `jnav init` again: the agents are set up already, it only
asks about the builds of that project. To try it by hand: `jnav lookup "ObjectMapper.readValue(String, Class)"`.

If something does not work, `jnav doctor` says what and how to fix it; see also [Troubleshooting](#troubleshooting). Each step is explained in [Setup](#setup).

## How it works

1. jnav finds the Gradle and Maven builds under the directory: a single build, or a *workspace* — a folder with several
   builds below it, for example `repositories/app1`, `repositories/app2`.
2. For a [trusted](#1-trust-your-workspace) build it runs the build tool once to get the jars on the classpath and
   their `*-sources.jar`. The list is cached and resolved again only when build files change (in a Gradle build that
   uses `fileTree` or the like, also when a jar is added or removed). Copies of a build with the same build files (git worktrees, clones) share the cached list, so a new worktree is ready at once, without
   running Gradle or Maven.
3. It indexes the class names of these jars and of the JDK jnav runs on. Classes of the project itself are not indexed:
   for them jnav answers with the path to the source file.
4. The structure of a class — methods, fields, signatures, supertypes — is read from bytecode, so it is exact whether
   or not the library has sources. Code comes from `*-sources.jar` (JDK: `src.zip`); without sources the class is
   decompiled to Java with Vineflower, and the result is cached.
5. JDK API is checked against the Java release the build compiles for, using `lib/ct.sym` of the JDK.

Everything runs on your machine. Only Gradle and Maven use the network, to download dependencies as they normally do.

## Setup

### Requirements

- **JDK 21 or newer** (25 recommended) to run jnav. It does not have to match the project's Java version.
  A full JDK is preferred: its `lib/ct.sym` is used to check JDK API against the project's release (a JRE lacks it).
- **Node.js 20+** (the `jnav` command is a small Node.js launcher).
- **Gradle or Maven** for your projects: a wrapper (`gradlew`, `mvnw`) or the command on `PATH`; for Maven, also the
  one bundled with IntelliJ IDEA. Tested with Maven 3.6.3 to 3.10 and 4.0.

Windows, macOS and Linux are supported.

### Installation

```
npm install -g @mswindu/jnav
jnav version
jnav java
```

`jnav java` shows which JDK jnav runs on.

The package is published under the `@mswindu` scope; the command it installs is `jnav`.

Without access to npmjs.com (through a mirror or from a file): `npm install -g jnav-<version>.tgz`. The `.tgz` is
attached to every [GitHub release](https://github.com/mswindu/jnav/releases).

jnav picks the JDK in this order: `JNAV_JAVA_HOME` if set; otherwise the newest JDK 21+ (a full JDK before a JRE,
a release before an early-access build) among `JAVA_HOME`,
the usual install locations (Windows `Program Files\<vendor>`, macOS `java_home`/Homebrew, Linux `/usr/lib/jvm`,
`~/.jdks`, SDKMAN, asdf) and `PATH`. To pin one, set `JNAV_JAVA_HOME`
(see [Setting environment variables](#setting-environment-variables)).

### Paths in the examples

The examples below use `~/work/my-workspace`. They work as written in every shell: jnav itself reads a leading `~` as
your home directory, because cmd and Windows PowerShell pass `~` to programs unchanged. On Windows `~\work` works too.
This applies to jnav's own paths (directories, `--project`, `--pin`, `--settings`, `--repo`, ...); values of `jnav maven --arg`
and `--env` go to Maven unchanged.

Relative paths work too: `.`, `../app` (on Windows also `..\app`). Quote paths with spaces. A directory that is really
named `~` is written `./~`.

### 1. Trust your workspace

To read the classpath jnav runs your Gradle/Maven build, which executes the project's build code. It does so only for
builds you allowed, with the question of `jnav init` or explicitly:

```
jnav trust ~/work/my-workspace
```

Without a directory, both take the current one. They trust the builds they find there, each by its root directory: in a
module, the whole build it belongs to; in a folder of projects, each project. A project cloned into that folder later is
not trusted until you run `jnav init` or `jnav trust` for it. To trust a folder with everything that will ever be in it:
`jnav trust <dir> --folder` (or `jnav init <dir> --trust-folder`). Your home directory, a whole drive, `Downloads` and the
like are refused. Manage the list with `jnav trusted` and `jnav untrust <dir>`.

Trust keeps jnav from running the build of a repository you only opened. It does not restrain an agent that may run
shell commands: such an agent can start the build itself. What jnav changes in your project:
[What jnav does to your project](#what-jnav-does-to-your-project).

### 2. Register the MCP server with your agent

```
jnav init
```

For the agents it finds, `jnav init` does this step and the next: Claude Code (through `claude mcp add --scope user`, and
`CLAUDE.md` in `~/.claude` or `CLAUDE_CONFIG_DIR`), Codex (`config.toml` and `AGENTS.md` in `~/.codex` or `CODEX_HOME`),
Gemini CLI, Qwen Code and GigaCode (`settings.json` and `GEMINI.md`/`QWEN.md`/`GIGACODE.md` in `~/.gemini`, `~/.qwen`,
`~/.gigacode`), Cursor (`~/.cursor/mcp.json` only: Cursor has no user-level instruction file). It changes only
user-level settings, never a project, shows the plan first and asks before writing (`--dry-run` to only show it). Before its first change to a file it keeps a copy next to it
(`*.jnav-backup`). A file it cannot edit safely (JSON with comments, jnav written in another TOML form) is left as it
is, and the entry to add by hand is printed. Through `npx` it installs jnav globally first, after asking: the path of the
npx cache would not last.
Run it again after moving or upgrading jnav or Node; `jnav init --remove` takes jnav out; `--agent <name>` sets up an
agent that was not found; `--pin <dir>` pins one directory for every project of these agents (rarely needed, see
below). If Java is known only from your shell (`JAVA_HOME`, `PATH`), the entries get `JNAV_JAVA_HOME`: an agent started
from the GUI may not have those variables. A rerun keeps your own settings of the jnav entry (a timeout, extra environment variables), except for Claude
Code, whose entry is registered again. Codex reads `~/.codex/AGENTS.override.md` instead of `AGENTS.md` when it exists:
add the block there yourself. GigaCode does not document its instruction file; if it does not read
`~/.gigacode/GIGACODE.md`, add the block where it does.

One entry serves all your projects, wherever they are: the server works in the project the agent has open.

In a script, or when an agent runs it, nobody can answer the questions: `jnav init --yes` sets up the agents, and only
`--trust <dir>` allows the builds of a directory (`jnav init --yes --trust .`).

For other clients, or to do it by hand:

```
jnav mcp-config
```

`jnav mcp-config` prints ready-to-paste entries with absolute paths (they work on Windows too): JSON `mcpServers` for
most clients, TOML for Codex, and a `claude mcp add` command for Claude Code.

The server looks for builds in the agent's project folder: the folder the agent reports through MCP roots (Claude Code,
VS Code and other clients that support them), else the directory the agent starts the server in. In a build it uses that
build; in a workspace folder, every build below it; a start directory inside the reported folder is kept. Of several
folders it takes the first with a build at its top (else the first); the others are reached with `project_dir`. If your
agent does not report its folder and starts servers elsewhere, pin the directory (a pinned directory wins over the
agent's folder):

```
jnav mcp-config --project ~/work/my-workspace
```

### 3. Tell the agent when to use it

`jnav init` adds this block for Claude Code, Codex, Gemini CLI, Qwen Code and GigaCode. For other agents add it to the
instruction file (`AGENTS.md`, `CLAUDE.md` or similar) yourself; `jnav mcp-config` prints it too:

```markdown
## Java libraries
Use the jnav MCP tools for the code of Java libraries (jar dependencies, including internal company libraries) and JDK classes.
- Before writing or changing code that calls a library class, call java_lookup with the class or method name
  (for example "RestClient.Builder.baseUrl") and use the real signatures from the answer. Do not guess library APIs.
- If compilation fails on a library class ("cannot find symbol", "cannot be applied", "no suitable method"),
  call java_explain_error with the compiler output.
- For configuration files inside jars (META-INF/..., *.properties) use java_source.
```

### 4. Check the agent

Run `jnav status` in the project first: every build should be `ready`. Then restart the agent and ask it about a library class, for example "Which overloads does ObjectMapper.readValue have?". It should
call `java_lookup`. If it does not, run `jnav doctor`, and restart the agent once more.

## MCP tools

| Tool | What it does |
|---|---|
| `java_lookup` | Class → its methods and fields, or the whole code if it is short. Method or field → its code (from sources or decompiled). Library (`group:artifact`) or package → its classes. Accepts inexact names. |
| `java_source` | Class source by line range; resource files inside jars (`META-INF/spring/*.imports`, `META-INF/services/*`, `*.properties`). |
| `java_explain_error` | Explains compile errors about library classes: what really exists, correct signatures and imports, what may replace a removed method. |

Each tool takes an optional `project_dir`: a path, relative to the project folder (`.` is the project) or absolute, or a
`file:` URI. jnav needs only the `tools` part of MCP, so it works with simple clients; it also asks clients that support
roots for their project folder.

## CLI

The same operations are available without MCP, for agents that run shell commands:

```
jnav lookup <class or member> [--all]                 class outline or member code; library or package: its classes
jnav source <class|resource> [from] [to] [--artifact <text>]
                                                      class code by lines, or a resource file in a jar
jnav explain-error [file|-]                           explain compile errors (stdin by default)
jnav status                                           builds, coverage, cache, JDK
jnav trust [dir] [--folder] [--force]                 allow running the builds in dir
jnav untrust <dir> | jnav trusted                     manage trusted directories
jnav maven [dir] [options]                            how Maven runs for the builds in dir (see Maven)
jnav cache clean                                      delete cached dependency lists, decompiled code and logs
jnav init [dir...] [--yes] [--trust <dir>] [--trust-folder] [--dry-run] [--remove] [--agent <name>] [--pin <dir>]
                                                      set up the agents, allow and resolve the builds in dir
jnav doctor [dir]                                     check Java, the agents, the builds in dir and the MCP server
jnav mcp-config [--project <dir>]                     print the MCP server entry
jnav java | jnav version
```

`lookup`, `source`, `explain-error` and `status` accept `--project <dir>` (default: the current directory or `JNAV_PROJECT_DIR`).

### Explaining a failed build

`jnav explain-error` reads compiler output from a file or from stdin. Pass the whole output: the lines after an error
(`symbol:`, `location:`) name the class.

```
# macOS / Linux
./gradlew build 2>&1 | jnav explain-error
./mvnw compile 2>&1 | jnav explain-error

# Windows, PowerShell or cmd
.\gradlew.bat build 2>&1 | jnav explain-error
.\mvnw.cmd compile 2>&1 | jnav explain-error
```

To keep the output, save it to a file and pass the file: `./gradlew build > build.log 2>&1` (Windows:
`.\gradlew.bat build > build.log 2>&1`), then `jnav explain-error build.log`. Any encoding a shell writes is read: UTF-8, UTF-16 (`>` in Windows PowerShell 5.1)
and the system encoding. A pipe in Windows PowerShell 5.1 passes text as ASCII, so letters outside it in paths
become `?`; this does not stop jnav from finding the errors.

## Reading the answers

- `From:` — the artifact and version a class comes from and the build that uses it. Bracketed notes appear when the
  jar is not on the main compile classpath: `[test classpath only ...]`, `[runtime only ...]`,
  `[only in integrationTestCompileClasspath ...]`. When builds of the workspace use the jar differently, the note
  names the builds it applies to: `(build: one, two) [in one: test classpath only ...]`.
  A jar that a Gradle build names by file (`files("libs/x.jar")`, `gradleApi()`) has no coordinates: its path in the
  build is shown instead, or just its name if it lies elsewhere.
- `NOTE: the builds of this workspace use different versions of this library` — one version is shown; pass
  `project_dir` of the other build to see its version.
- `NOT available in Java N` — a JDK method or class is newer than the release the project compiles for.
- `Code: source (sources.jar)` — real source; `decompiled` — no sources available, or the library is not written in Java.
- `Note: results may be incomplete` — some dependencies are not resolved yet (build failed, directory not trusted,
  resolution still running, or build files just changed), or a jar the build names by file does not exist. A negative
  answer **without** this note means the class is not on the project's classpath.
- Classes of the project itself are not indexed: jnav answers with the path to their source file.
- Not covered, without a note: directories of class files (`files("build/classes")`), Android libraries (`.aar`), and a jar
  added later to a `fileTree` directory outside the build or in its `build/` (`jnav cache clean` makes jnav look again).

## Troubleshooting

Start with `jnav doctor` in the project directory: it checks Java, the agents' entries, the builds and the MCP server, and
names the command that fixes each problem. It changes nothing and runs no build. `jnav status` shows every build in detail,
whether it is resolved, and why not.
The notes in jnav's answers name the build and the command that fixes it.

- **The first answer says the dependencies are still being resolved** (`still being resolved`). The first run in a
  project waits for Gradle/Maven to download dependencies; with a cold cache this takes minutes. An MCP call waits up
  to 30 s, then answers with what is ready and `results may be incomplete`. Repeat the call in a minute, or run
  `jnav status` in a terminal: it waits until resolution finishes (up to 25 min).
- **`not trusted`, or `jnav is not allowed to run Gradle there`** (or `Maven`). Run the `jnav init "<dir>"` command
  from the note in a terminal. See [Trust your workspace](#1-trust-your-workspace).
- **`no Gradle or Maven build found in <dir>`.** The agent started the server in another directory (or reported another
  folder through MCP roots). Pin the project with `jnav init --pin <dir>` (it pins it for all projects of these
  agents) or `jnav mcp-config --project <dir>` and update the agent's entry, or pass `project_dir` in the call.
- **`project_dir does not exist: <dir>`.** The directory in the call or in `jnav mcp-config --project` is wrong.
  Run `jnav mcp-config --project <full path>` again and update the agent's entry.
- **A class is "not found", but the project uses it.** If the answer has no `results may be incomplete`, the class is
  not on the classpath of this build: check the dependency, or pass `project_dir` of the build that has it. If the note
  is there, `jnav status` shows which build failed and why.
- **Maven fails: 401/403, unknown host, certificate, no access to Maven Central.** The note names the `settings.xml`
  that was used and the command to fix it. Usually it is the wrong `settings.xml`: set yours with
  `jnav maven <dir> --settings <file>`. See [Maven](#maven).
- **`jnav init` resolved everything, but the agent's answers say Gradle or Maven failed.** After a change of the build
  files the server resolves them again in the agent's environment, which may lack variables of your terminal
  (`MAVEN_ARGS`, `MAVEN_OPTS`, proxies). Keep what the build needs in `.mvn/maven.config`, `gradle.properties` or
  [`jnav maven`](#maven).
- **Gradle fails in a closed network.** The note says what could not be reached. A proxy goes into
  `~/.gradle/gradle.properties` (`systemProp.https.proxyHost`, `systemProp.https.proxyPort`), a mirror for Gradle itself into
  `distributionUrl` in `gradle/wrapper/gradle-wrapper.properties`.
- **`${env.X}` in `settings.xml` is empty.** An agent started from the GUI does not see variables from your shell
  profile. See *Environment variables in settings.xml* in [Maven](#maven).
- **`the project compiles for Java N, but jnav runs on JDK M`.** Install a newer JDK or point `JNAV_JAVA_HOME` at it
  (see [Setting environment variables](#setting-environment-variables)); `jnav java` shows the JDK in use.
- **`npm install -g` fails with `EACCES` (macOS, Linux).** npm cannot write to the system Node.js directory. Do not use
  `sudo`: install Node.js with a version manager (nvm, fnm, Volta), or give npm a directory in your home with
  `npm config set prefix ~/.npm-global` and add `~/.npm-global/bin` to `PATH`.
- **`EBUSY` or `EPERM` when updating on Windows.** Quit the agents that use jnav and run the update again
  (see [Update](#update)).

Still stuck? `jnav status` prints the path of jnav's log. Open an [issue](https://github.com/mswindu/jnav/issues)
with the output of `jnav status` and the part of the log about the failure.

## Maven

Nothing to configure in the usual case: for every Maven build jnav detects how you build it and shows it in
`jnav trust` and `jnav status`:

- **settings.xml and local repository**, in this order: `jnav maven` options (below), the project's
  `.mvn/maven.config` (`-s`, `-Dmaven.repo.local=`), `MAVEN_ARGS`, a `settings.xml` that lies in
  the project (see below), the IntelliJ IDEA project's Maven settings
  (`.idea/workspace.xml`: *User settings file*, *Local repository*), then Maven's defaults (`~/.m2/settings.xml` and
  the installation's `conf/settings.xml`).
- **Maven itself**: a custom Maven chosen in IntelliJ IDEA, the project's `mvnw`, `mvn` on `PATH`, the Maven bundled
  with an installed IntelliJ IDEA. If one cannot start (for example `mvnw` cannot download Maven in a closed network),
  the next is used. Without `JAVA_HOME` and `java` on `PATH`, Maven runs on jnav's JDK.
- **How Maven is asked**: jnav loads its own small Maven extension into Maven (`-Dmaven.ext.class.path`, a jar in
  jnav's cache) and runs the `validate` phase once with the project's plugins switched off; the extension resolves the
  dependencies (and sources jars) of every module inside Maven. Nothing has to be downloaded for it, and no plugin goal
  of the project runs (its build extensions load, as in any Maven run). If a Maven does not load the extension, jnav
  falls back to **maven-dependency-plugin** (`jnav status` says so): 3.8.1; if your repository does not have it, the version your project uses, then the newest one already in
  the local repository.

Each build of a workspace gets its own settings, so a workspace may hold applications built with different
`settings.xml` files. When Maven fails (no access to Maven Central, unknown host, certificate, 401/403), the answer
says which settings.xml was used and the command to fix it. If Maven remembers an earlier failed download (it does not
retry for a day), jnav runs it once more with `-U`. To set things explicitly for a directory and every build
below it (deeper directories override single options):

```
jnav maven ~/work/my-workspace --settings ~/corp/settings.xml
jnav maven ~/work/my-workspace/app2 --repo ~/corp-repository --arg -Pcorp
jnav maven ~/work/my-workspace
jnav maven ~/work/my-workspace --reset
```

Without options, `jnav maven <dir>` shows what each build uses and why; `--reset` removes the options of the directory.

Other options: `--global-settings <file>`, `--home <Maven directory>`, `--plugin-version <v>`, `--no-args`,
`--compile`.

**A `settings.xml` that lies in the project** (in its root, `.mvn/` or `.m2/`; also the only `*settings*.xml` there) is used
first, although plain `mvn` ignores it. If Maven fails with it (a file for CI, say), jnav tries the settings it would use
without it. The file's `<localRepository>` is not used: downloads go where they usually go. `jnav status` shows the file.
To use another one, for a project or a folder of projects:

```
jnav maven <dir> --settings ~/.m2/settings.xml
jnav maven <dir>
```

The path is stored as an absolute one. The second command should then print `settings.xml: <file> (jnav maven ...)`;
`jnav maven <dir> --reset` goes back to the project's file. `-s` in `.mvn/maven.config` or `MAVEN_ARGS` also wins over it.

To make `mvn`, IntelliJ IDEA and CI use the project's file as well, put it into the project's `.mvn/maven.config`, on two
lines (Maven 3.9+ reads each line as one argument; the path is relative to the project root):

```
-s
settings.xml
```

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

**Modules that depend on each other** do not need to be built or installed: jnav reads them from the modules' POMs.
Only when jnav falls back to maven-dependency-plugin does this need Maven 3.9+; with an older Maven their dependencies
are then missing and the answer says so, and `jnav maven <dir> --compile` allows jnav to run `mvn compile` (it updates
`target/`).

## Update

`npm view @mswindu/jnav version` shows the latest version; what changed is in the
[changelog](https://github.com/mswindu/jnav/blob/main/CHANGELOG.md).

1. On Windows, first quit the agents that use jnav: a running jnav keeps its jar open, and npm cannot replace it
   (`EBUSY`, `EPERM`).
2. Update:
   ```
   npm install -g @mswindu/jnav@latest
   jnav version
   ```
   Without access to npmjs.com, install the new release's `.tgz` the same way as the first time.
3. If you set up the agents with `jnav init`, run it again: it updates the instruction block and the paths.
4. Restart the agent (or reload its MCP servers): a running `jnav mcp` stays on the old version until it restarts.

Trusted directories, `jnav maven` options and caches are kept; if the new version resolves dependencies differently,
the first request after the update resolves them again.

## Uninstall

```
jnav init --remove
npm uninstall -g @mswindu/jnav
```

`jnav init --remove` takes the jnav entry and the instruction block out of the agents it finds (for Claude Code, the
user-scope entry); instructions pasted by hand stay, and so do the `*.jnav-backup` files. Remove jnav by hand from other
clients. Optionally also delete the cache and config directories listed in [Files and
environment](#files-and-environment).

## Security

jnav has only the rights it needs to show library code:

| | What jnav does | Limit |
|---|---|---|
| Runs | Gradle or Maven, to list the jars; its own Java; `claude` and `npm` during `jnav init` | Gradle and Maven only for builds you allowed. An MCP call cannot allow one |
| Reads | build files, names of your source files (and the lines a compile error points to), dependency jars, the JDK; Maven, Gradle and IntelliJ IDEA settings | jars are parsed and decompiled, never executed |
| Writes | its cache and config directories, closed to other users of the computer (except a cache directory you made yourself for `JNAV_CACHE_DIR`) | `jnav init` also writes the settings of your agents, after you confirm or with `--yes`. Gradle and Maven write their own files (`.gradle/`, `~/.m2`) |
| Network | no connections of its own | network drives and shares are read if your project or settings are there. Gradle and Maven download dependencies as usual |

What to keep in mind:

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

## What jnav does to your project

- jnav writes nothing into project directories itself. Gradle and Maven create their usual service directories when
  run (`.gradle/`, `build/` of `buildSrc`).
- jnav builds nothing: Maven modules that depend on each other are read from their POMs, and no plugin goal of the
  project runs. Only if you allow it with `jnav maven <dir> --compile` (needed only when jnav falls back to maven-dependency-plugin
  with Maven older than 3.9) does it run `mvn compile`, which updates `target/`.
- Maven 4 itself creates `target/` directories (`project-local-repo`) even when it only reads dependencies.
- If a Gradle toolchain JDK is not installed, dependencies are resolved for the toolchain's language version without
  that JDK (noted in `jnav status`).
- A copy of a resolved build with the same build files (a git worktree, a clone) gets the cached dependency list even if
  its directory is not trusted: nothing runs there, the list is the one Gradle/Maven gave for those build files. Jars
  inside the copy (`libs/`, a local repository) are taken from the copy. When the build files point outside the
  build (`includeBuild("../lib")`, `<module>../x</module>`), the list is shared only by copies that see the same paths
  there; when jnav cannot work out such a path (`rootDir.parentFile`, a Maven profile switched by a file), it is not
  shared at all. For Maven set up in IntelliJ IDEA, a copy shares the list only when it has the same IDEA settings (a
  fresh worktree has no `.idea/workspace.xml`); for Gradle, the same `local.properties`, if the build has one.
- After a build file changes, the next MCP call waits (up to 30 s) for the new dependency list instead of answering from
  the old one. Rebuilt jars (SNAPSHOTs) are re-read; idle jars are closed after 10 s so they do not block
  `mvn install` on Windows.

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

### Setting environment variables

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

## Contributing

Bug reports and pull requests are welcome. See [CONTRIBUTING.md](https://github.com/mswindu/jnav/blob/main/CONTRIBUTING.md)
for building from source and the project layout.

## License

[MIT](https://github.com/mswindu/jnav/blob/main/LICENSE). Bundled third-party components and their licenses are
listed in [THIRD-PARTY-NOTICES.md](https://github.com/mswindu/jnav/blob/main/THIRD-PARTY-NOTICES.md).
