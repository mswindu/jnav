# Changelog

All notable changes to this project are documented here.
The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [0.8.0] - 2026-12-24

### Changed

- Faster in large projects: a call after a pause, when jnav looks whether the build files changed, takes about half the time or less
  (0.23 s before, 0.09 s now with 120 POMs). Commands such as `jnav lookup` start about 0.1 s faster.

### Fixed

- A class of the project itself was called a missing dependency ("Add the dependency to the build file") unless it was a `.java`
  file in `src/main/java`. Now jnav answers with the path of the file for Kotlin, Scala and Groovy, for tests and other source sets, and
  for generated code, also for a file created after the start of the server. If only the name of the file or the package fits, the
  answer names it before it advises to add a dependency.
- A dependency added in some files was not noticed until `jnav cache clean`, and jnav said for sure that its classes do not exist:
  convention plugins of included builds outside `buildSrc` and `build-logic`, `versions.properties` (refreshVersions), JSON, YAML,
  TOML and properties files that a build script reads, POMs with a name of their own, build files outside the project, modules in a
  folder named `build`, `target` or `out`.
- Gradle: of two projects such as `:a:b` and `:a_b` one lost its dependencies.
- Gradle: projects with Isolated Projects turned on could not be resolved ("Configuration Cache cannot be disabled when Isolated
  Projects is enabled").
- `project_dir` of a module works when the folder above it has no build file (`core/network` in many Android projects), and so
  does the folder of such modules.
- The dependencies of a build inside another one could not be seen at all: an included build (`build-logic`), `buildSrc`, a
  sample, a Gradle build in a Maven project. Now `project_dir` of such a build shows them, and an answer that a class does not exist
  names the builds that were not searched (`Not searched:`), also Maven modules of a profile that is off. A build without a
  wrapper uses the nearest one above it, if that folder is trusted too.
- Maven: a released version of one of the project's own modules, used by another module, was called a missing dependency.
- Modules of one build may use different versions of a library and compile for different Java releases. jnav mixed them up: `has no
  member` said nothing of a version that has it, the advice to pass `project_dir` named the directory just searched, and a JDK
  method was `NOT available in Java 11` for all modules if one of them compiles for 11, or if just a parent POM without code
  says so. Now the answers name the modules of each version and release, and `project_dir` of a module shows the library as
  this module sees it, also in `java_source`. A class that moved to another library (`net.jpountz.lz4` to `org.lz4`) is
  shown from the one that the module uses.
- Maven: the Java release that a profile sets was ignored; now Maven itself tells it. Android modules were judged by the release of
  other modules.
- `project_dir` of a Gradle module without a build file showed the build of a sample inside its folder (`streams` in Kafka).
- A jar in a folder beside thousands of others slowed the first look at its code by seconds.
- For a class that both a dependency and the project's main code have, `java_lookup` and `java_source` say first where the
  project's own source is: the code of the jar may be older.

After the update each build is resolved once more.

## [0.7.0] - 2026-12-21

A security release: please update, above all on Windows. Then run `jnav cache clean` once (see *Passwords* below) and
restart the agents.

### Security

- `npx @mswindu/jnav init` or `doctor` in a project could run programs that lie in that project (`npm`, `java`, on Windows
  also `node` and `taskkill`), before any question, and the `.npmrc` of the project could choose where jnav is installed
  from. jnav no longer takes programs or npm settings from the project. `npx` itself still does, and prefers a package of the same
  name that lies there: run it in your home directory, as the README now says.
- Windows: a `cmd.exe` in the directory where the agent started the MCP server was run instead of the one of Windows.
- Windows: an untrusted project could make jnav open a file on another computer (`\\host\share` in `.mvn/maven.config`,
  `.idea/workspace.xml` or a link), and so could a `project_dir` of an MCP call. Windows then offers the user's login to that
  computer. Such paths are opened only once the project is trusted. WSL, paths set by the user and projects on a share that you
  open yourself work as before; one that only `project_dir` names needs `jnav init` first.
- Windows: a class with a name like `C:\x\Evil` in a jar made jnav write its decompiled code there, outside the cache.
- Passwords in the URL of a repository were shown in answers and kept in the cache and the logs when Gradle, or
  Maven through maven-dependency-plugin, could not reach it. They are hidden now. Files written by older versions keep them
  until `jnav cache clean`, which now deletes the logs too.
- Linux and macOS: the cache and config directories are accessible to their owner only.
- If a build is set up to publish a build scan of every run (Develocity, formerly Gradle Enterprise), it published one for the runs
  of jnav too. jnav now runs Gradle with `--no-scan` and Maven with the extension of Develocity turned off.

### Added

- `java_source` searches: with `find` (`jnav source ... --find <text>`) it shows only the lines of a class that contain a text, with their
  neighbours, in any case; `a|b` finds either. It works for files inside jars too: `META-INF/*.properties` searches all of them.

### Changed

- The outline of an enum shows what its constants are created with, also without sources: `Enum constants (boolean defaultState):
  FAIL_ON_UNKNOWN_PROPERTIES(false), ...`. The default of a setting took a lookup of each constant before. Arguments that are long
  or no literals are shown as `(...)`; if the line gets too long, only the names are shown. The outline of an enum no longer
  suggests to look up `values()`.
- `java_source` and `jnav source` without a first line leave out the license comment at the start of a file and say which lines
  that are. Line numbers are those of the file, as before.
- For a member that does not exist `java_lookup` and `java_explain_error` suggest what the class has instead, also when the name is
  invented and not just misspelled: they compare the words of the names (`readJson` → `readValue`) and, for a compile error or a
  query with parameter types, the types of the arguments. Measured on 40 invented methods of the JDK and well-known libraries: the
  right one is among the first three suggestions for 23 in a compile error and for 15 in a lookup without types; before, for 7.
  Each name is listed once with the overload that fits and the number of the others. If nothing is similar, at most 40 names of
  public methods are listed instead of all.
- The README is a short introduction now. The details are in `docs/` (in Russian in `docs/ru/`), also in the npm package. New is
  a page about permissions and security: what jnav runs, reads, writes and sends, and how to restrict it further.
- When a project's own files name a `settings.xml` on a network share, a change of that file alone no longer resolves
  the dependencies again.
- Windows: links in a workspace folder that lead to another computer are not searched for builds. Name the linked
  directory itself instead.

### Fixed

- A constructor asked for without `new` but with its full name, `org.acme.Client(String)`, was answered with "no such class on the
  project's classpath" although the class is there; one of a nested class, `Outer.Inner()`, with "has no member 'Inner'".
- A parameter written as `String args[]` is an array in a lookup too, as `String[] args` is.
- When Maven broke off (out of memory, killed) while `maven-dependency-plugin` listed the dependencies, the part of the list it had
  written counted as complete, so "not found" looked final. Such answers now say that they may be incomplete, and jnav tries again.
- An old `maven-dependency-plugin` used once because the repository could not be reached is no longer preferred from then on.
- `jnav maven` no longer prints the value of a rejected `--env` or `--arg`, which may be a password.
- Spaces around a path in `JNAV_HOME`, `JNAV_CACHE_DIR` and the like are ignored by the core too, as the launcher does.
- `jnav lookup` names its own option `--all` for private members, not the parameter of the MCP tool.
- Gradle: jars that a build names by file were left out, and answers said that their classes are not on the classpath:
  `files("libs/x.jar")`, `fileTree("libs")`, the jar a task of the build makes, `gradleApi()`. They are found now; `From:` shows
  the path of such a jar in the build. If one does not exist (yet), answers say that they may be incomplete and name it, until
  it appears. A jar added to a `fileTree` directory of the build is noticed. After the update the dependencies of each Gradle
  build are resolved once more.
- Gradle: a module that only holds versions (`java-platform`) and has no repositories made every answer say that it may be
  incomplete, although nothing was missing.
- A crash report of the JVM is written to jnav's log directory, not into the project.
- `jnav doctor` said that a pinned server does not search other projects: it does when a call names them.
- `jnav help` said that a `settings.xml` in a project is not used by itself: since 0.5.2 it is.

## [0.6.0] - 2026-12-19

### Changed

- Maven dependencies are resolved by jnav's own small Maven extension instead of maven-dependency-plugin: one Maven run,
  no plugin to download (a corporate repository without maven-dependency-plugin no longer matters), and no plugin goal of
  the project runs. Modules that depend on each other no longer need to be installed or compiled, also with Maven older
  than 3.9 (tested with 3.6.3 to 3.10 and 4.0): before, this needed Maven 3.9+ or `jnav maven <dir> --compile`. If a
  Maven does not load the extension, jnav falls back to maven-dependency-plugin as before (`jnav status` says so).
- The MCP server remembers where the members of a class are instead of its whole syntax tree: after lookups in 20 large JDK
  classes its Java heap holds about 100 MB instead of 350 MB. The first lookup in a large class is faster too, most of all in one
  with much documentation (`Character`: 0.15 s instead of 0.9 s).
- The MCP server collects garbage after an answer if there is much of it. On JDK 25 and newer the memory goes back to the
  system: with 300 jars, after lookups in 20 large classes, the server takes about 265 MB; before, between 270 and
  470 MB from run to run.
- Similar names for a class that was not found come faster when thousands of classes match (`Builder`).
- Module directories of one build passed as `project_dir` share one index instead of about 30 MB each (300 jars).
- The log of the MCP server says how each tool call ended (`ok` = answered, `bad request`, `internal error`) with the first
  line of the answer, so "not found" answers can be told apart, and shows the arguments as the model sent them, before
  jnav corrects names like `projectDir`. Long values, such as a pasted build output, are cut to 300 characters, and all
  arguments of a call to 2000.
- Messages the MCP server rejects or ignores are now logged too: lines that are not JSON, messages and batch elements that
  are not requests, a `method` that is missing, not a string or unknown.

### Fixed

- The MCP server notices builds that appear while it runs: a repository cloned into the workspace folder (before, answers said
  that its classes do not exist, without a word about the missing build), a project created in an empty folder. Both needed a
  restart of the server. A build that moved from Gradle to Maven, modules that got a parent build and deleted builds are
  noticed too.
- An answer that was being prepared while a build finished resolving says that it may be incomplete.
- The code of a member starts at its documentation also when there is another comment below or beside it (Markdown
  documentation too), and no longer at a comment that belongs to the end of the line before.
- An overload is no longer shown with the code of a generic one that comes before it: `Assertions.assertThat(String)` of
  AssertJ showed `assertThat(T)`.
- A record with a compact constructor and another one with as many parameters: each is shown with its own code.
- When a source file could not be parsed completely, the answer says so instead of calling the member generated by the
  compiler or Lombok.

## [0.5.2] - 2026-12-14

### Added

- `jnav init` in a terminal shows a status line while it resolves dependencies: how many builds are done, which one runs now
  and for how long.

### Changed

- A `settings.xml` that lies in a Maven project is now used first, before IntelliJ IDEA's and `~/.m2/settings.xml`; if Maven
  fails with it, those are tried. Before, every repository with its own file needed `jnav maven <dir> --settings <file>`.
  That command, `.mvn/maven.config` and `MAVEN_ARGS` still win: use them to choose another file.
- `jnav init` prints what to do about a failed build on a line of its own instead of after the raw output of the build tool
  (`jnav status` has that), and the same advice for several builds only once.

## [0.5.1] - 2026-12-14

### Fixed

- A method or constructor with very many parameters no longer ends the list of members in `java_lookup`. `Message` of
  telegrambots has a constructor of 7,800 characters, and 0.5.0 showed no signature of its 328 methods. In a list that would be
  cut such a line now shows its first parameters and the number of the others, and `Message()` has a line of its own.

## [0.5.0] - 2026-12-14

### Added

- `java_lookup` of a library (`com.acme:billing-client`, with or without a version, also as `com.acme.billing-client` or just
  `billing-client`) or of a package lists its classes by package, and for a library its configuration files. Large libraries
  are listed by packages with the number of classes. `java_source` answers such names the same way.

### Changed

- `java_lookup` of a short library class (up to 3,000 characters) shows its whole code, private members included, instead
  of the list of members: one call instead of one per member. Long classes, JDK classes, classes whose source lacks
  generated members (Lombok) and classes that cannot be decompiled quickly are listed by members as before.
- `java_lookup` folds overloads. An overload that only lacks the last parameters of a longer one is mentioned in its line
  (`[also without the last 1 to 7 parameters]`): Kotlin compiles default parameter values to dozens of such methods, and a
  class like LiveKit's `EgressServiceClient` was cut before its last methods. Lists of up to 6,000 characters stay as they
  were.
- The list of members of a class in `java_lookup` is limited to about 10,000 characters instead of 19,000. In a longer one
  fields come after the methods, a name with many overloads shows three and the number of the others if the methods do not
  fit, and members that are left out are named, with a call that shows one.
- `java_source` with a pattern that matches many files (`META-INF/*`) gives a narrower search: one jar, or a longer path.
- `java_lookup` of a method with more than five overloads lists all of them; before, only the first 15 could be seen.
- Answers that do not show everything say how much is left and which call shows it. `java_lookup` of a member that many
  classes with the same name have (`Builder.build`) counts the classes it does not list and finds an overload by its
  parameter types beyond the listed classes; `java_explain_error` says that it explains the first 8 of 11 errors;
  `java_source` gives the lines it really shows and the call for the next ones, for files in jars with the jar.
- `java_lookup` of a class that declares no methods of its own (`class Builder extends AbstractBuilder<Builder>`) lists
  the methods it inherits from library classes, grouped by the class that declares them. Before, the answer showed
  nothing to call. "No such member" answers for such classes name the inherited methods too.
- `java_explain_error`: when a library no longer has the called method, the answer also names the methods of the library
  types passed to it, where the replacement often is (`ModelOptionsUtils.merge(options, ...)` of Spring AI 1 became
  `options.mutate()` in 2). The tool's description tells agents to call it first after a failed build.

### Fixed

- `java_lookup` of library coordinates no longer answers that the library is not a dependency when it is one, and a package
  name is no longer taken for a member of a class in another case (`io.netty` for `java.lang.IO`).
- The note that results may be incomplete is no longer cut off together with a long answer.
- "None of the classes has a member" is no longer said of classes that were not checked, the number of files that match a
  pattern in `java_source` is right above 200, and a file without an extension (`LICENSE`) is found with `artifact`.
- `java_explain_error` no longer hangs on a very long line of a build log.
- `java_lookup` of a method named `init` or `constructor` (`Cipher.init`) shows that method, not the constructors.
- MCP tools accept their main argument under a guessed name (`compilerOutput` or `query` instead of `compiler_output`) and
  other names in camelCase. Claude Code can give the model only the names of the tools; `java_explain_error` then ignored
  the argument and answered that there were no compile errors. Without any usable argument it now says which one is missing.

## [0.4.0] - 2026-12-13

### Added

- `jnav init` is now the whole setup. After the agents it lists the Gradle/Maven builds of the directory, asks whether jnav
  may run them, resolves their dependencies with progress (failures are shown with the reason; Ctrl+C stops waiting, not
  the work), and starts the MCP server the way the agents will, to look up one class. `jnav init <dir>...` prepares other
  directories, `--trust <dir>` allows builds without a terminal (`--yes` alone does not), `--trust-folder` allows a folder
  with everything that appears in it later. It exits with 1 if a build fails or the server does not start.
- `jnav init` checks Java before it registers anything. If Java is known only from the shell (`JAVA_HOME`, `PATH`), the
  entries get `JNAV_JAVA_HOME`, so that an agent started from the GUI finds it too. When it updates an entry it says what was
  wrong with the old one (a missing Node or jnav, a pinned directory).
- `jnav doctor`: checks Java, the agents' entries, the builds of a directory and the MCP server, and names the command that
  fixes each problem. Changes nothing and runs no build.
- `npx -y @mswindu/jnav@latest init` works: it asks, installs jnav globally (or uses the installed one) and goes on from
  there.
- The Java runtime bundled with IntelliJ IDEA is used when no other Java 21+ is installed.
- Hints for Gradle failures, as there were for Maven: the wrapper or a repository cannot be reached, a proxy or a
  certificate is refused, the toolchain's JDK is missing.
- `jnav status` warns about trusted directories that cover far more than a project, such as the home directory.

### Changed

- `jnav trust <dir>` trusts the builds it finds there, not the directory: a project cloned into it later is not trusted.
  `--folder` trusts the directory itself, as before. It refuses the home directory, a whole drive, `Downloads` and the like
  (`--force` overrides this in a terminal). Directories trusted before stay trusted.
- `jnav untrust <dir>` takes back what `jnav trust <dir>` added: for a folder of projects the entries below it, in a module
  the build it belongs to. It says what is still trusted above or below the directory.
- `jnav init` leaves the Claude Code entry alone when it is right already.
- `jnav init --project` is now `--pin` (the old name still works).
- Answers about a build that is not trusted tell the user to run `jnav init "<dir>"`.

### Fixed

- `jnav trust` in a module of a build trusted only the module, so the build stayed untrusted.
- Gradle builds whose toolchain JDK is missing are resolved without it on Gradle 7 and 8.0-8.7 too, and a network failure is
  no longer reported as a missing JDK.

## [0.3.0] - 2026-12-11

### Added

- `jnav init`: registers the MCP server and adds the agent instructions for the coding agents found on the machine
  (Claude Code, Codex, Gemini CLI, Qwen Code, GigaCode; Cursor gets only the server entry), at user level
  (`CLAUDE_CONFIG_DIR` and `CODEX_HOME` are honoured). Shows the plan and asks first (`--yes`, `--dry-run`), keeps a
  `*.jnav-backup` of each file before its first change, leaves alone what it cannot edit safely (JSON with comments,
  jnav written in another TOML form) and prints the entry instead. `--agent` sets up an agent that was not found,
  `--project` pins a directory, and `jnav init --remove` takes it out again. It refuses to run from the npx cache, whose
  path would not last.

### Changed

- Copies of a build with the same build files (git worktrees, clones) share the cached dependency list: a new worktree
  is ready at once, without running Gradle or Maven, also when its directory is not trusted, and two copies starting
  together run the build tool once. Jars inside a copy are taken from that copy. Builds whose files point outside the
  build (`includeBuild("../lib")`, `<module>../x</module>`) share only with copies that see the same paths there; builds
  whose outside paths jnav cannot work out (`rootDir.parentFile`, a Maven profile switched by a file) share with no
  copy. After the update every build resolves its dependencies once more (an untrusted build shows its old list as
  outdated until `jnav trust`).
- The cache key of a Gradle build also covers `local.properties` and `gradle.properties` in `GRADLE_USER_HOME` (before,
  always `~/.gradle`).
- MCP: the server asks the agent for its project folder (MCP roots) and searches there, so clients that support roots
  and start servers in another directory no longer need `jnav mcp-config --project`. A directory pinned with `--project`
  or `JNAV_PROJECT_DIR` still wins; a server started inside one of the agent's folders keeps its directory. A relative
  `project_dir` (for example `.`) now means a folder inside the project, not inside the server's start directory.
- Maven: when Maven answers from its record of an earlier failed download ("was cached in the local repository ... not
  reattempted until ..."), jnav runs it once more with `-U`, so an artifact published since, or a repository that
  answered "not found" while it was broken, is used at once instead of the next day. Not when the arguments (also
  `.mvn/maven.config`, `MAVEN_ARGS`) have `-U`, `-o` or `-nsu`, not for uninstalled sibling modules, and at most once a
  day for the same failures and Maven setup (the hint then says how to retry now). Offline mode with missing artifacts
  gets its own hint.
- The MCP server needs about half the memory (on a 260-jar project ~300 MB instead of ~600 MB) and answers faster:
  the JVM starts with a small heap and compiles with C1 only, as one-shot commands already did.

### Fixed

- `jnav mcp-config --project`: the `claude mcp add` line now pins the directory too.
- A git worktree kept inside a build (for example `.claude/worktrees/x`) no longer changes that build's cache key.
- `java_explain_error` with javac or Gradle output, which names types by their simple names (`location: interface
  Builder`): it no longer explains the error against an unrelated class with that name (`java.lang.Thread.Builder`
  instead of `RestClient.Builder`, with "has no member 'baseUrl'"). It chooses by the kind of type javac names, the
  method the code calls, the overloads javac tried, the classes the failing code and its imports name (the file is read
  only inside the workspace), and members with a similar name, says which class it assumed and why, and says that the
  name is ambiguous when nothing decides. "no suitable method" errors about
  generic methods (`Mapper.<T#1>readValue`) and paths with spaces are read too.
- A member inherited from one class no longer says "Declared in ..." twice.
- `jnav explain-error --help` (and `lookup`, `source`, `status` and the other commands of the core) shows the usage
  instead of taking `--help` as an argument.

## [0.2.2] - 2026-12-11

### Changed

- README (English and Russian): a quick start with what each step should print, how jnav works, troubleshooting by
  symptom, update steps, and commands for macOS/Linux, PowerShell and cmd where shells differ.
- MCP: tool calls run in parallel (a quick call no longer waits behind a slow one), and every call is answered
  within about 50 s of its arrival: time waiting in the queue counts against the wait for dependency resolution, and
  decompilations get what is left of the call. A decompilation that takes longer goes on in the background and is
  kept: the answer says the code is still being decompiled and to repeat the call, instead of "decompilation
  failed"; a repeated call gets the code.
- Faster first answer in a folder of many builds (40 builds: 16 s -> 2 s per CLI command): builds with a cached
  dependency list and untrusted builds are read before any Gradle/Maven run and indexed together, instead of
  rebuilding the index after each build; they no longer wait behind a running Gradle or Maven.
- `From:` and other places that name a jar: when the builds of a workspace use the jar differently, the note says in
  which builds it is not available to main code, e.g. `(build: one, two) [in one: test classpath only ...]`; before,
  the note was dropped as soon as one build had the jar on its main classpath. Lists of more than 6 builds are cut
  (`+N more`).

### Fixed

- Paths that start with `~` (`~/work/app`, on Windows also `~\work\app`) mean the home directory in every command,
  `--project`, the path options of `jnav maven`, `project_dir` of MCP calls and `jnav mcp-config --project`. cmd and
  Windows PowerShell pass `~` to programs unchanged, so on Windows jnav used a directory named `~` in the current one
  (`jnav trust ~/work/app` failed with "not a directory"). A directory really named `~` is now written `./~`.
  `jnav mcp-config --project` warns when the directory does not exist.
- `jnav explain-error <file>` failed with `MalformedInputException` on a file in UTF-16 (what `>` writes in Windows
  PowerShell 5.1) or in the system encoding (a localized `javac`). It now reads UTF-8, UTF-16 (with a BOM, or mostly
  ASCII text without one) and other text in the system encoding.
- `jnav explain-error` and `java_explain_error` with compiler output passed through `2>&1` in Windows PowerShell 5.1:
  the error record PowerShell inserts after the first stderr line hid the `location:` line, and the answer said "The
  error does not name the class". The record is now removed and the error line restored, also when PowerShell wrapped
  it at the window width.
- One MCP server used with several `project_dir` values (e.g. a folder of repositories, then one repository or
  module): answers named the builds of other projects in `From:`, "Package ... is in:" and the `project_dir` hint for
  another version, and a jar test-only in one project lost its `[test classpath only ...]` note once another project
  used it on its main classpath. A jar rebuilt on disk (a SNAPSHOT) was re-read only in the first of them to notice:
  the others kept the old class list and answered "not found" for new classes without `results may be incomplete`.
  A jar file known under other coordinates in two projects (a Maven system-scope jar) showed the first project's
  coordinates in `From:`.
- A rare race between re-reading a rebuilt jar and listing its classes could fail a request with an internal error.
- A build re-resolved without a jar (e.g. after a build file change, while the MCP server runs) was still named
  for that jar in `From:`.
- A call made while a build was being resolved could get an index without that build's list (its status was already
  "ready"): right after a build file change it answered from the old list, and on the first resolution of a
  workspace with several builds "not found" could come without `results may be incomplete`.
- `java_explain_error` / `explain-error`, "package ... does not exist": when several jars of the failing file's build
  have the package, the advice to change the scope names the jar that scope belongs to, not the first jar found.
- `java_lookup` / `java_source` (and `lookup` / `source`): a nested class written as `Outer$Inner` without its package
  (e.g. `Map$Entry`) is found; it was answered as not on the project's classpath.
- `java_source` / `source`: a name of only dots (`.`, `..`) is answered as not found instead of failing with an
  internal error.

## [0.2.1] - 2026-12-10

### Changed

- README and `jnav help`: how to use a `settings.xml` that lies in the project (it is not picked up by itself, as with
  `mvn`), and how to update jnav. The English README now also describes installing from a `.tgz` without npmjs.com.

## [0.2.0] - 2026-12-09

### Added

- Maven setup is detected per build without configuration: settings.xml and local repository from
  `.mvn/maven.config`, `MAVEN_ARGS` or the IntelliJ IDEA project's Maven settings; Maven from IntelliJ IDEA (custom
  or bundled) when there is no `mvnw` and no `mvn` on `PATH`. `jnav trust` and `jnav status` show what is used and why.
- `jnav maven [dir]` shows the Maven setup of each build and overrides it for a directory and the builds below it:
  `--settings`, `--global-settings`, `--repo`, `--home`, `--arg`, `--plugin-version`, `--compile`, `--reset`.
- Environment variables for Maven from IntelliJ IDEA's Maven Runner settings and from
  `jnav maven <dir> --env NAME=value`; `-D` options of IDEA's importer, and network/TLS ones (proxy, truststore) of
  its Runner. A `${env.X}` used
  in settings.xml that nothing sets (environment, `~/.mavenrc` / `mavenrc_pre.cmd`, IDEA, jnav) is flagged in
  `jnav status` and named in the failure note. Variable values are never shown; secret-looking `-D` values are
  masked in the log.
- Maven failures explain themselves: no access to Maven Central (mirror not configured), unknown host, untrusted
  certificate, 401/403, missing parent POM or settings file; the note names the settings.xml used and the fix.

### Changed

- Maven modules that depend on each other are resolved from the modules' POMs (Maven 3.9+) instead of running
  `mvn compile`: nothing is built and `target/` is not touched. `mvn compile` runs only if allowed with
  `jnav maven <dir> --compile`, and only when a sibling module is really what is missing.
- maven-dependency-plugin falls back to the version the project uses, then to the newest one in the local
  repository, when 3.8.1 is not available; the version that worked is remembered.
- If `mvnw` cannot start (e.g. it cannot download Maven), jnav uses the next available Maven. Maven and Gradle get
  jnav's JDK as `JAVA_HOME` when neither `JAVA_HOME` nor `java` on `PATH` is available.
- The cache key of a Maven build includes the settings files, local repository, arguments, rc files and
  environment variables in use.

## [0.1.1] - 2026-12-07

### Added

- `jnav mcp-config` also prints the instruction block for `AGENTS.md`/`CLAUDE.md` that tells the agent when to
  call jnav.

## [0.1.0] - 2026-12-07

First public release.

### Added

- MCP server over stdio with three tools: `java_lookup`, `java_source`, `java_explain_error`.
- CLI with the same operations: `lookup`, `source`, `explain-error`, plus `status`, `trust`/`untrust`/`trusted`,
  `cache clean`, `mcp-config`, `java`, `version`.
- Classpath resolution through the project's own Gradle (init script) and Maven (`maven-dependency-plugin`) builds,
  including multi-build workspaces, extra source sets, version catalogs, toolchains without an installed JDK and
  multi-module Maven builds with dependencies between modules.
- Dependency lists cached per build-file hash and shared between processes; refreshed when build files change.
- Forgiving queries: simple or qualified names, nested classes, `Class.method`, `Class#method`, parameter types,
  constructors; overloads collected through the whole type hierarchy.
- Source from `*-sources.jar` and the JDK `src.zip`; decompilation with Vineflower when no sources exist.
- JDK API checked against the project's target Java release using `lib/ct.sym`.
- Scope notes (`test classpath only`, `runtime only`, other configurations) and explicit notes when builds of a
  workspace use different versions of a library.
- Explicit "results may be incomplete" note whenever some dependencies are not resolved.
- Node.js launcher that finds the newest suitable JDK on Windows, macOS and Linux and uses a CDS archive for faster
  start.

[Unreleased]: https://github.com/mswindu/jnav/compare/v0.8.0...HEAD
[0.8.0]: https://github.com/mswindu/jnav/compare/v0.7.0...v0.8.0
[0.7.0]: https://github.com/mswindu/jnav/compare/v0.6.0...v0.7.0
[0.6.0]: https://github.com/mswindu/jnav/compare/v0.5.2...v0.6.0
[0.5.2]: https://github.com/mswindu/jnav/compare/v0.5.1...v0.5.2
[0.5.1]: https://github.com/mswindu/jnav/compare/v0.5.0...v0.5.1
[0.5.0]: https://github.com/mswindu/jnav/compare/v0.4.0...v0.5.0
[0.4.0]: https://github.com/mswindu/jnav/compare/v0.3.0...v0.4.0
[0.3.0]: https://github.com/mswindu/jnav/compare/v0.2.2...v0.3.0
[0.2.2]: https://github.com/mswindu/jnav/compare/v0.2.1...v0.2.2
[0.2.1]: https://github.com/mswindu/jnav/compare/v0.2.0...v0.2.1
[0.2.0]: https://github.com/mswindu/jnav/compare/v0.1.1...v0.2.0
[0.1.1]: https://github.com/mswindu/jnav/compare/v0.1.0...v0.1.1
[0.1.0]: https://github.com/mswindu/jnav/releases/tag/v0.1.0
