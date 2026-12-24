# CLAUDE.md

jnav: MCP server and CLI that shows AI agents the real code of a Java project's jar dependencies and JDK classes,
in the exact versions on the project's classpath. Java core (`core/`) + thin Node.js launcher (`npm/`), shipped as
one npm package. User docs: `README.md`, a short introduction that is also the npm page, and the details in `docs/`;
in Russian `README.ru.md` and `docs/ru/` — keep both languages in sync.

## Commands

Need JDK 21+ (25 recommended), Maven, Node.js 20+. Run from the repository root unless noted.

```
node tools/build.mjs                    # unit, launcher and docs tests, shaded jar (npm/lib/jnav-core.jar), dist/jnav-<ver>.tgz
node tools/build.mjs --skip-tests       # same without tests
cd core && mvn -q test                  # unit tests only
node --test tools/init.test.mjs tools/doctor.test.mjs tools/check.test.mjs tools/launcher.test.mjs  # launcher, no JVM
node --test tools/docs.test.mjs         # user docs: links, both languages alike, size of the README
node tools/regress.mjs                  # compares this tree's answers with those of the commit where it left origin/main
node tools/regress.mjs v0.6.0           # the same against a release; two refs compare two versions
node --test tools/regress.test.mjs      # tests of that comparison, no JVM
node tools/coverage.mjs                 # which lines no test runs, core and launcher (Node.js 22.5+); core only: mvn test -Pcoverage
cd core && mvn -q test -Dtest=QueryTest            # one class
cd core && mvn -q test -Dtest='QueryTest#constructors'  # one method
```

After `build.mjs` (or `mvn package`) the launcher runs from the source tree: `node npm/bin/jnav.js <command>`.
Manual checks against the fixture workspace (needs network on first run: Gradle wrapper, Maven Central):

```
export JNAV_HOME=$(mktemp -d)           # ALWAYS: keeps the real user cache and trusted.txt untouched
node npm/bin/jnav.js trust testprojects/workspace
node npm/bin/jnav.js status --project testprojects/workspace        # waits for Gradle/Maven resolution
node npm/bin/jnav.js lookup "RestClient.Builder.baseUrl" --project testprojects/workspace
node tools/mcp-smoke.mjs --strict testprojects/workspace "RestClient.Builder.baseUrl" "TimeUnit"
```

`mcp-smoke.mjs` drives the server over stdio like an agent, fails on any non-JSON line on stdout, and prints the
size of the tool descriptions in tokens. CI (`.github/workflows/ci.yml`) runs exactly this on Linux and Windows
with JDK 21 + Node 20 and JDK 25 + Node 24, and on macOS with JDK 25, against the package installed from the `.tgz`;
failures show up as annotations in the run summary; a second run with `--roots` starts the server in an empty
directory and passes the project through MCP roots. `regress.yml` runs `tools/regress.mjs` for every pull request and
every push to `main`, with the report in the run summary; `coverage.yml` does the same with `tools/coverage.mjs` and, on `main`, pushes the number of the
README badge to the branch `badges` (no threshold: write a test for a risk, not for the number). `release.yml` runs the same CI before publishing that package.
Run the unit tests on JDK 21 too when touching JDK handling: the local default JDK is usually newer and hides
release-specific gaps (e.g. JDK 21's `ct.sym` lacks release 21).

## Layout

- `core/src/main/java/dev/jnav/`
  - `Main` — CLI entry and command dispatch. `mcp/McpServer` — stdio JSON-RPC: tools, plus `roots/list`
    to the client for the default project folder.
  - `workspace/` — `Workspace`: builds under a start dir, background resolution, the class index, staleness and
    "incomplete" notes. `Modules`: the modules of the builds that the start directory covers, their Java releases and which version of a
    library they use. `Workspaces`: one per directory per process. `ProjectClasses`: the project's own classes of all source sets
    and generated code, by file names only, contents are not read (never indexed as dependencies; lookups redirect to the source file).
  - `build/` — `BuildDiscovery` (find Gradle/Maven roots, workspace with `repositories/`; an included build, `buildSrc` or a sample
    inside a build is a build of its own; which folders are modules the build files let guess and the list of the last run decides, `ResolvedBuild.modules`), `BuildInputs` (cache key =
    hash of build files, plugin code of included builds and data files that scripts read, independent of where the build lies, so worktrees and clones share it; `OutsidePaths` adds
    paths the build files reach outside the build; names of jars too if a Gradle script takes whole directories, `fileTree`; computed again by a call when the last check is 2 s old, so what
    the text of a file says is kept as `BuildFile` until its content changes; what depends on the file system is never kept),
    `GradleResolver` (runs `resources/jnav/gradle-init.gradle`; a jar named by file, `Artifact.file`, stays in the list when it
    does not exist: `ResolvedBuild.absentJars` is checked when the index is built and makes answers incomplete),
    `MavenResolver` (`dependency:list` + sources; one `-U` retry when Maven remembers a failed download; sibling modules
    get empty stand-in jars from `dependency:tree` passed via `maven.repo.local.tail`; `compile` only if allowed;
    launcher and plugin-version fallbacks), `GradleErrors` (failure hints), `MavenSetup` (settings, repo, Maven home,
    args and env per build: jnav config > `.mvn/maven.config` > `MAVEN_ARGS` > `OwnSettings` = a settings.xml lying
    in the project (the next ones are tried if Maven fails with it) > IntelliJ `.idea/workspace.xml` via `IdeaMaven` > defaults; rc files via `MavenRc`), `MavenErrors` (failure hints), `MavenTarget` (Java release of a module from POMs, parents included, if Maven did not tell it),
    `ClasspathCache` (jar lists shared across processes and copies of a build, paths moved to the copy, file locks).
  - `index/` — `ClassIndex` (all class names: JDK first, then jars in classpath order), `JarContainer`,
    `JdkContainer`, `JdkApi` (per-release JDK API from `lib/ct.sym`).
  - `bytecode/ClassModel` — class structure from bytecode (ASM), rendered as Java.
  - `source/` — `SourceProvider` (sources.jar / src.zip, else `Decompiler` = Vineflower), `Members`
    (lines of types and members via JavaParser; the syntax tree is not kept).
  - `ops/` — the operations: `Query` (forgiving parse) → `Resolver` (classes, members through the hierarchy) →
    `Lookup`, `SourceOp` (`TextSearch`: its `find`), `LibraryVersions` (what an answer says of the other versions of a library), `ExplainError` (frozen since 2026-12: fix bugs, add nothing, keep the tool and
    its name; `TypeChoice`: which class a simple name in javac output means),
    `StatusOp`, `TrustOp`, `InitOps` (hidden commands `init-probe` and `warm`: JSON lines for `jnav init`).
    `Style` renders next-step hints as MCP calls or CLI commands.
  - `config/` (`Trust`, `MavenConfig` = `maven.json` overrides from `jnav maven`), `util/` (`Dirs`, `Log`, `Proc`,
    `Text`, `Hashing`, `NetworkPaths` = Windows shares that must not be contacted, `PathText` = a directory inside free text, `Deadline` = what is left of an MCP call's time).
- `npm/bin/jnav.js` — launcher: finds a JDK, adds JVM flags and a CDS archive, runs the jar; implements
  `mcp-config`, `java` and `init` itself: `init.js` (agents' user-level settings, the flow), `init-project.js` (builds:
  trust and warm-up through the core, as a detached process), `check.js` (one lookup through the agent's entry),
  `install.js` (started through npx: global install first), `doctor.js` (reports, never writes; reuses init's plan). Its
  `AGENT_INSTRUCTIONS` is the block users paste into `AGENTS.md` (and `jnav init` writes); both setup pages in `docs/` quote it
  verbatim and `build.mjs` fails if they drift apart.
- `tools/` — `build.mjs`, `mcp-smoke.mjs`, `init.test.mjs` and `doctor.test.mjs` (through `sandbox.mjs`: a fake home, and
  `init-harness.cjs`, which fakes Java and the core), `check.test.mjs`, `launcher.test.mjs` (JVM flags, choice of Java),
  `docs.test.mjs` (README and `docs/`), `regress.mjs` (two versions of jnav answer the same ~9,500 questions; `regress/questions.mjs`
  = what is asked, `invented.txt` = invented methods, `answers.mjs` = reading answers, `compare.mjs` = judging and the report;
  `regress.test.mjs`), `coverage.mjs` (JaCoCo and Node reports as one table, the badge; `coverage.test.mjs`).
  `testprojects/workspace/` — fixture: Gradle Kotlin DSL (version catalog, toolchain 17, extra source set) and
  multi-module Maven with an uninstalled sibling module. `testprojects/libraries/` — the pinned libraries `regress.mjs` asks about.

## Rules that are easy to break

- **stdout belongs to the protocol in `mcp` mode.** Never `System.out.print*` in core code. Diagnostics go to `Log`
  (file in the cache dir); build tools run through `Proc` with output to a log file. The launcher turns JVM logging
  to stderr for the same reason.
- **Answers are plain text for a model, often a weak one.** Short, with an explicit next step; build hints with
  `Style`, never hardcode `java_lookup(...)` or `jnav lookup ...`. Every answer passes through `Lookup.cap`
  (hard limit 24k chars). Tool names, descriptions and schemas in `McpServer.toolsList` are product surface: keep
  them small (smoke test prints the size) and do not rename tools or parameters.
- **Changed answers are compared before they are called done.** Unit tests use small synthetic classes; two regressions passed all of
  them and showed only on real libraries. After a change that can alter an answer (ops, bytecode, source, index) run
  `node tools/regress.mjs` (2-3 minutes): it must not say WORSE, and every changed answer it lists must be intended and
  explained in the PR. If a worse number is the price of something better, say so in the PR; CI stays red for it and the next base
  has the new number. Exit code 2 means nothing was compared. If the wording that `regress/answers.mjs` reads changes, teach it
  the new one and keep the old. Never tune the suggestions for a name of the `blind` set in `invented.txt`.
- **Negative answers must be trustworthy.** If any build is unresolved, stale or still resolving, the answer carries
  `results may be incomplete`; without it "not found" means "not on the classpath". Builds inside the project that were not
  searched are named (`Lookup.notSearched`, from `ResolvedBuild.modules`: what the run really covered). What is true for one module of a
  build may be false for another (version of a library, Java release): ask `Resolver.ref` and `Modules`, not `ClassIndex.primary`. Preserve this when
  touching `Workspace` or the ops.
- **Never write into project directories.** Only the cache/config dirs from `Dirs`. Gradle/Maven run only in dirs
  allowed by `Trust`: build roots, never a folder unless the user asked for it; `jnav init --yes` alone allows
  nothing. The Maven `compile` retry is the single documented exception (updates `target/`), and it runs only when
  the user allowed it with `jnav maven <dir> --compile`. `jnav init` writes agents' user-level settings (never a project),
  only after the user confirms or passes `--yes`. Never log env values or secret `-D` values
  (`Proc.masked`).
- **Least privilege before trust.** Programs are started by their full path (`Proc.cmdExe`, `npm_execpath`) or from the
  launcher's cleaned `PATH`, never by a bare name that the current directory could answer. For a project that may be
  untrusted use `NetworkPaths.isFile/isDirectory` instead of `Files`, and never open a network path that the project or an
  MCP call names. Text of a build tool goes through `Text.withoutCredentials` before it is cut, stored or shown. A name
  from a jar never becomes a path. What README "Security", `docs/permissions.md` and `SECURITY.md` promise must stay true.
- **Tests must not touch the user's home.** Surefire sets `JNAV_HOME`/`JNAV_CACHE_DIR`, `user.home` and
  `USERPROFILE` under `target/` and clears `MAVEN_ARGS` (no developer `~/.mavenrc`/`settings.xml` leaks in); use
  `@TempDir` for files. Maven setup can still be found on the machine (`mvn` on PATH, IntelliJ installs): pass
  explicit values (e.g. global settings) when a test depends on them. Launcher tests set `HOME`, `USERPROFILE`,
  `CODEX_HOME` and `CLAUDE_CONFIG_DIR` to a temporary directory and put a fake `claude` on `PATH`.
- **Cross-platform.** Windows matters: wrappers run as `.\gradlew.bat` (`cmd` may not search the
  current dir), `.cmd` launchers, jar file locks (idle jars are closed), paths with
  spaces. Cache dir rules exist twice — `util/Dirs.java` and `cacheDir()` in `npm/bin/jnav.js` — keep them equal.
- **Timeouts.** MCP clients give up after ~60 s. Each MCP call has a deadline of `McpServer.REQUEST_BUDGET`
  (`FIRST_WAIT` 30 s + `Decompiler.TIMEOUT_SECONDS` 20 s) from its arrival (`util/Deadline`): the wait for the client's
  roots (`ROOTS_WAIT`, once per session), the wait for the index and decompilations take what is left of it, never their
  full timeout again. Tool calls run in a pool
  (`McpServer.POOL_SIZE`), so a long call must not hold locks that other calls need (`Workspace` monitors).
- **Baselines.** Core compiles with `--release 21`: no newer APIs. The launcher is CommonJS for Node 20 with no npm
  dependencies. Decompiled output is Java only (Vineflower's Kotlin plugin is excluded in the shade config).

## Conventions

- English for code, comments, messages and commit subjects. Comments explain why, not what.
- No frameworks: plain JDK + ASM, Vineflower, JavaParser, Gson. Adding a runtime dependency means adding it to
  `THIRD-PARTY-NOTICES.md` with its license text (the shaded jar does not carry license files).
- Operations are `final` classes with a static `run(...)` returning text. Tests are JUnit 5, package-private,
  next to the code they test; prefer small synthetic inputs over the fixture workspace.
- Version lives only in `core/pom.xml`; `npm/package.json` must match (`build.mjs` fails otherwise). The core reads
  it from the filtered `jnav/version.properties`. Do not enable resource filtering for `gradle-init.gradle`.
- `README.md`, `LICENSE`, `CHANGELOG.md`, `THIRD-PARTY-NOTICES.md` and `docs/` are edited at the root; `build.mjs` copies them
  into `npm/` (those copies are git-ignored).
- User-visible changes go to `CHANGELOG.md` under `Unreleased`. Release steps: `CONTRIBUTING.md`.
