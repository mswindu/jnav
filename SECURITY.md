# Security policy

## Trust model

To read a project's classpath, jnav runs the project's own build: Gradle with a read-only init script, or Maven with
jnav's own small extension (with `maven-dependency-plugin` if a Maven does not load it). No plugin goal of the project
runs and nothing is built, unless the user allowed `mvn compile` with `jnav maven <dir> --compile`. Reading a build still
executes its build code, so jnav does it **only in directories the user has trusted explicitly**, by answering the
question of `jnav init` or with `jnav trust <dir>`. Both trust the builds found at that moment, not the folder around
them, and refuse directories such as the home directory or a whole drive. An agent cannot add trusted directories
through MCP. An agent that may run shell commands can: it could as well start the build itself, so trust is no barrier
against it.

Trust is about a directory and everything below it, not about its contents: when the build files in a trusted directory
change, for example after a switch to another branch, jnav runs the changed build without asking again.

A dependency list resolved in a trusted directory is cached and also served to an untrusted copy of that build with
the same build files (a git worktree, a clone): nothing is run in the copy, and jars inside it (a local repository in
the project) are only parsed and decompiled, as below.

Other guarantees:

- jnav does not write into project directories; it writes only to its own cache and config directories, except
  `jnav init`, which after confirmation writes the agents' user-level settings and keeps `*.jnav-backup` copies. On Linux
  and macOS these directories are accessible to their owner only (an existing directory you choose with
  `JNAV_CACHE_DIR` keeps its permissions).
- All MCP tools are read-only. jnav makes no network connections itself; Gradle and Maven download dependencies as
  they normally would. jnav runs them with build scans turned off, so a build set up to publish a report of every run
  (Develocity, formerly Gradle Enterprise) publishes none for the runs of jnav. On Windows opening a path like
  `\\host\share` connects to that host and offers it the user's login, so jnav does not open one that an untrusted
  project or an MCP call names. Excepted are WSL, the share the project itself lies on and trusted directories.
- jnav starts programs by their full path or from `PATH` without the entries a project controls (relative ones and
  `node_modules/.bin`), never from the current directory.
- Classes from jars are parsed and decompiled, never loaded or executed. Names inside a jar do not decide where jnav
  writes.
- Credentials in repository URLs are hidden in answers, in the cache and in the logs. The log of a build tool is cleaned
  when the tool ends: if jnav was stopped before that, it keeps what the tool wrote until `jnav cache clean`. Answers go to the model the agent
  uses; they contain code of the dependencies.

Outside of what jnav can control: `npx` runs a package of the requested name that lies in the current project instead
of downloading it. Start `npx @mswindu/jnav` in your home directory, not in a project you do not trust.

What jnav runs, reads, writes and sends in short, and how to restrict it:
[Permissions and security](docs/permissions.md).

## Supported versions

Security fixes are made for the latest released version.

## Reporting a vulnerability

Please do **not** open a public issue. Use GitHub's
[private vulnerability reporting](https://github.com/mswindu/jnav/security/advisories/new) instead, with a
description, steps to reproduce and the affected version. You should get a reply within a week.
