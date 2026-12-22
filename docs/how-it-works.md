# How it works

[README](../README.md) · [Русская версия](ru/how-it-works.md)

## Finding and reading the classes

1. jnav finds the Gradle and Maven builds under the directory: a single build, or a *workspace* — a folder with several
   builds below it, for example `repositories/app1`, `repositories/app2`.
2. For a [trusted](setup.md#trust-your-workspace) build it runs the build tool once to get the jars on the classpath
   and their `*-sources.jar`. The list is cached and resolved again only when build files change: build scripts, POMs, version
   catalogs, `gradle.properties`, the code of convention plugins, data files that a script reads. If a Gradle build
   uses `fileTree` or the like, a jar added or removed counts as a change too. Copies of a build with the same build files
   (git worktrees, clones) share the cached list, so a new worktree is ready at once, without running Gradle or Maven.
3. It indexes the class names of these jars and of the JDK jnav runs on. Classes of the project itself are not indexed:
   for them jnav answers with the path to the source file, which it finds by its name.
4. The structure of a class — methods, fields, signatures, supertypes — is read from bytecode, so it is exact whether
   or not the library has sources. Code comes from `*-sources.jar` (JDK: `src.zip`); without sources the class is
   decompiled to Java with Vineflower, and the result is cached.
5. JDK API is checked against the Java release each module compiles for, using `lib/ct.sym` of the JDK.

Everything runs on your machine. Only Gradle and Maven use the network, to download dependencies as they normally do.

## What jnav does to your project

- jnav writes nothing into project directories itself. Gradle and Maven create their usual service directories when
  run (`.gradle/`, `build/` of `buildSrc`).
- jnav builds nothing: Maven modules that depend on each other are read from their POMs, and no plugin goal of the
  project runs. Only if you allow it with `jnav maven <dir> --compile` (needed only when jnav falls back to
  maven-dependency-plugin with Maven older than 3.9) does it run `mvn compile`, which updates `target/`.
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
