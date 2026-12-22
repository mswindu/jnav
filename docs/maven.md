# Maven

[README](../README.md) · [Русская версия](ru/maven.md)

## What jnav detects

Nothing to configure in the usual case: for every Maven build jnav detects how you build it and shows it in
`jnav trust` and `jnav status`:

- **settings.xml and local repository**, in this order: `jnav maven` options (below), the project's
  `.mvn/maven.config` (`-s`, `-Dmaven.repo.local=`), `MAVEN_ARGS`, a `settings.xml` that lies in
  the project (see below), the IntelliJ IDEA project's Maven settings
  (`.idea/workspace.xml`: *User settings file*, *Local repository*), then Maven's defaults (`~/.m2/settings.xml` and
  the installation's `conf/settings.xml`).
- **Maven itself**: a custom Maven chosen in IntelliJ IDEA, the project's `mvnw` (or the nearest one above it, if
  you trust that folder too), `mvn` on `PATH`, the Maven bundled with an installed IntelliJ IDEA. If one cannot start
  (for example `mvnw` cannot download Maven in a closed network), the next is used. Without `JAVA_HOME` and `java` on `PATH`, Maven runs on jnav's JDK.
- **How Maven is asked**: jnav loads its own small Maven extension into Maven (`-Dmaven.ext.class.path`, a jar in
  jnav's cache) and runs the `validate` phase once with the project's plugins switched off; the extension resolves the
  dependencies (and sources jars) of every module inside Maven. Nothing has to be downloaded for it, and no plugin
  goal of the project runs (its build extensions load, as in any Maven run). If a Maven does not load the extension,
  jnav falls back to **maven-dependency-plugin** (`jnav status` says so): 3.8.1; if your repository does not have it,
  the version your project uses, then the newest one already in the local repository.

Each build of a workspace gets its own settings, so a workspace may hold applications built with different
`settings.xml` files. When Maven fails (no access to Maven Central, unknown host, certificate, 401/403), the answer
says which settings.xml was used and the command to fix it. If Maven remembers an earlier failed download (it does not
retry for a day), jnav runs it once more with `-U`.

## Set the options yourself

To set things explicitly for a directory and every build below it (deeper directories override single options; about
the `~` in paths see [Paths in the examples](setup.md#paths-in-the-examples)):

```
jnav maven ~/work/my-workspace --settings ~/corp/settings.xml
jnav maven ~/work/my-workspace/app2 --repo ~/corp-repository --arg -Pcorp
jnav maven ~/work/my-workspace
jnav maven ~/work/my-workspace --reset
```

Without options, `jnav maven <dir>` shows what each build uses and why; `--reset` removes the options of the directory.

Other options: `--global-settings <file>`, `--home <Maven directory>`, `--plugin-version <v>`, `--no-args`,
`--compile`.

## A settings.xml in the project

A `settings.xml` that lies in the project (in its root, `.mvn/` or `.m2/`; also the only `*settings*.xml` there) is used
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

## Environment variables in settings.xml

Environment variables in `settings.xml` (`${env.NEXUS_PASSWORD}` and the like) reach Maven from:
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

## Modules that depend on each other

Modules that depend on each other do not need to be built or installed: jnav reads them from the modules' POMs.
Only when jnav falls back to maven-dependency-plugin does this need Maven 3.9+; with an older Maven their dependencies
are then missing and the answer says so, and `jnav maven <dir> --compile` allows jnav to run `mvn compile` (it updates
`target/`).
