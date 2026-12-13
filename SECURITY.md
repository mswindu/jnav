# Security policy

## Trust model

To read a project's classpath, jnav runs the project's own build: Gradle (with a read-only init script) or Maven
(`maven-dependency-plugin`, and `compile` for multi-module builds whose modules depend on each other). Running a build
executes the build code of that project, so jnav does it **only in directories the user has trusted explicitly**, by
answering the question of `jnav init` or with `jnav trust <dir>`. Both trust the builds found at that moment, not the folder
around them, and refuse directories such as the home directory or a whole drive. An agent cannot add trusted directories
through MCP. An agent that may run shell commands can: it could as well start the build itself, so trust is no barrier
against it.

A dependency list resolved in a trusted directory is cached and also served to an untrusted copy of that build with
the same build files (a git worktree, a clone): nothing is run in the copy, and jars inside it (a local repository in
the project) are only parsed and decompiled, as below.

Other guarantees:

- jnav does not write into project directories; it writes only to its own cache and config directories, except
  `jnav init`, which after confirmation writes the agents' user-level settings and keeps `*.jnav-backup` copies.
- All MCP tools are read-only. jnav makes no network connections itself; Gradle and Maven download dependencies as
  they normally would.
- Classes from jars are parsed and decompiled, never loaded or executed.

## Supported versions

Security fixes are made for the latest released version.

## Reporting a vulnerability

Please do **not** open a public issue. Use GitHub's
[private vulnerability reporting](https://github.com/mswindu/jnav/security/advisories/new) instead, with a
description, steps to reproduce and the affected version. You should get a reply within a week.
