# Setup

[README](../README.md) · [Русская версия](ru/setup.md)

## Requirements

- **JDK 21 or newer** (25 recommended) to run jnav. It does not have to match the project's Java version.
  A full JDK is preferred: its `lib/ct.sym` is used to check JDK API against the project's release (a JRE lacks it).
- **Node.js 20+** (the `jnav` command is a small Node.js launcher).
- **Gradle or Maven** for your projects: a wrapper (`gradlew`, `mvnw`) or the command on `PATH`; for Maven, also the
  one bundled with IntelliJ IDEA. Tested with Maven 3.6.3 to 3.10 and 4.0.

Windows, macOS and Linux are supported.

## Installation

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
(see [Setting environment variables](configuration.md#setting-environment-variables)).

Without installing first (jnav asks, then installs itself globally), from your home directory:

```
cd ~
npx -y @mswindu/jnav@latest init <your project or workspace>
```

Do not run `npx` inside a project you do not trust: npx prefers a package of the same name that lies in the project.

## What `jnav init` does

`jnav init` does the whole setup and asks before it changes or runs anything:

1. It finds the coding agents on this machine (Claude Code, Codex, Gemini CLI, Qwen Code, GigaCode, Cursor), shows what
   it will change in their user settings and, after you confirm, registers the MCP server and adds the instructions.
   For another client, `jnav mcp-config` prints the entry to paste.
2. It lists the Gradle/Maven builds of the directory and asks whether jnav may run them: that is how it reads the
   classpath, and it executes the project's build code.
3. It waits for Gradle/Maven to resolve the dependencies — minutes on the first run with a cold cache. The last line
   shows how many builds are done and which one runs now. A build that fails is shown with what to do about it. A Maven
   project with a `settings.xml` of its own is resolved with that file; [Maven](maven.md) says how to choose another.
4. It starts the MCP server the way your agents will and looks up one class of your dependencies. `Ready` means it works;
   `Ready except` names what is left to do.

Restart the agents, and that is all. In another project run `jnav init` again: the agents are set up already, it only
asks about the builds of that project. To try it by hand: `jnav lookup "ObjectMapper.readValue(String, Class)"`.

## Paths in the examples

The examples below use `~/work/my-workspace`. They work as written in every shell: jnav itself reads a leading `~` as
your home directory, because cmd and Windows PowerShell pass `~` to programs unchanged. On Windows `~\work` works too.
This applies to jnav's own paths (directories, `--project`, `--pin`, `--settings`, `--repo`, ...); values of `jnav
maven --arg` and `--env` go to Maven unchanged.

Relative paths work too: `.`, `../app` (on Windows also `..\app`). Quote paths with spaces. A directory that is really
named `~` is written `./~`. In cmd, `cd` changes the drive only with `/d`: `cd /d <dir>`.

## Trust your workspace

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
[What jnav does to your project](how-it-works.md#what-jnav-does-to-your-project).

## Register the MCP server with your agent

```
jnav init
```

For the agents it finds, `jnav init` does this step and the next: Claude Code (through `claude mcp add --scope user`,
and `CLAUDE.md` in `~/.claude` or `CLAUDE_CONFIG_DIR`), Codex (`config.toml` and `AGENTS.md` in `~/.codex` or
`CODEX_HOME`), Gemini CLI, Qwen Code and GigaCode (`settings.json` and `GEMINI.md`/`QWEN.md`/`GIGACODE.md` in
`~/.gemini`, `~/.qwen`, `~/.gigacode`), Cursor (`~/.cursor/mcp.json` only: Cursor has no user-level instruction file).
It changes only user-level settings, never a project, shows the plan first and asks before writing (`--dry-run` to
only show it). Before its first change to a file it keeps a copy next to it (`*.jnav-backup`). A file it cannot edit
safely (JSON with comments, jnav written in another TOML form) is left as it is, and the entry to add by hand is
printed. Through `npx` it installs jnav globally first, after asking: the path of the npx cache would not last. Run it
again after moving or upgrading jnav or Node; `jnav init --remove` takes jnav out; `--agent <name>` sets up an agent
that was not found; `--pin <dir>` pins one directory for every project of these agents (rarely needed, see below). If
Java is known only from your shell (`JAVA_HOME`, `PATH`), the entries get `JNAV_JAVA_HOME`: an agent started from the
GUI may not have those variables. A rerun keeps your own settings of the jnav entry (a timeout, extra environment
variables), except for Claude Code, whose entry is registered again. Codex reads `~/.codex/AGENTS.override.md` instead
of `AGENTS.md` when it exists: add the block there yourself. GigaCode does not document its instruction file; if it
does not read `~/.gigacode/GIGACODE.md`, add the block where it does.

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

## Tell the agent when to use it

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

## Check the agent

Run `jnav status` in the project first: every build should be `ready`. Then restart the agent and ask it about a
library class, for example "Which overloads does ObjectMapper.readValue have?". It should call `java_lookup`. If it
does not, run `jnav doctor`, and restart the agent once more.

## Update

`npm view @mswindu/jnav version` shows the latest version; what changed is in the
[changelog](../CHANGELOG.md).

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
clients. Optionally also delete the cache and config directories listed in
[Files and environment variables](configuration.md).
