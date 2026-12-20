# Contributing to jnav

Thanks for your interest! Bug reports, ideas and pull requests are welcome.

## Reporting a problem

Open an [issue](https://github.com/mswindu/jnav/issues) with:

- `jnav version` and `jnav java`;
- your OS, build tool (Gradle/Maven and version) and agent/MCP client;
- the output of `jnav doctor` and `jnav status` in the project directory;
- the query and the answer you got, and what you expected;
- relevant lines from the log (its path is shown by `jnav status`).

Remove internal names and code you cannot share.

## Development setup

You need JDK 21+ (25 recommended), Maven 3.9+ and Node.js 20+.

```
git clone https://github.com/mswindu/jnav.git
cd jnav
node tools/build.mjs
```

This runs the unit tests and the node tests of the launcher and the documentation, builds the shaded core jar into `npm/lib/jnav-core.jar` and
packs `dist/jnav-<version>.tgz`. Afterwards the launcher works straight from the source tree:

```
node npm/bin/jnav.js version
```

Unit tests only: `cd core && mvn test` (one class: `mvn test -Dtest=QueryTest`).

### Manual and end-to-end checks

`testprojects/workspace/` is a small workspace with a Gradle (Kotlin DSL, version catalog, toolchain, extra source
set) and a multi-module Maven build. Point `JNAV_HOME` to a temporary directory so the checks do not touch your own
cache and trusted directories:

```
export JNAV_HOME=$(mktemp -d)        # PowerShell: $env:JNAV_HOME = "$env:TEMP\jnav-dev"
node npm/bin/jnav.js trust testprojects/workspace
node npm/bin/jnav.js status --project testprojects/workspace
node npm/bin/jnav.js lookup "RestClient.Builder.baseUrl" --project testprojects/workspace
node tools/mcp-smoke.mjs --strict testprojects/workspace "RestClient.Builder.baseUrl" "TimeUnit"
```

`mcp-smoke.mjs` talks to the MCP server over stdio as an agent would and fails if anything but JSON-RPC appears on
stdout. CI runs the same steps on Linux, macOS and Windows.

### Did the answers get worse?

```
node tools/regress.mjs            # this tree against the commit where the branch left origin/main
node tools/regress.mjs v0.6.0     # or against a release
```

This builds both versions and asks them the same questions about real libraries (`testprojects/libraries`) and the JDK: existing
classes and methods, misspelled and invented names, compile errors. It fails if the new version finds less, suggests the right name
less often, loses the signatures of a class or answers with an error. Other changes of the answers about existing things it only
lists (all of them with `--report <file>`): look through them and explain them in the pull request. It takes a few minutes; CI does the same for every pull request. If a lower number is
intended, say why in the pull request: the check stays red there, and the numbers of the merged commit are the next base.

### What do the tests not run?

```
node tools/coverage.mjs           # Node.js 22.5+
```

This runs all tests and prints the share of lines and branches they run, for the core (JaCoCo, details in
`core/target/site/jacoco/index.html`) and the launcher, the files with the most untested lines first. CI shows the same table for
every pull request. There is no threshold, and the badge counts only the core, on Linux. jnav's Maven extension is left out: it runs
inside Maven, where JaCoCo does not see it, and `MavenProbeTest` checks it with a real Maven.

Test helpers: `TestBuilds` (jars and projects without a build tool), `FakeTool` (a script in place of `mvn` or `gradlew`).

## Project layout

| Path | Contents |
|---|---|
| `core/` | Java core (Maven): dependency resolution, class index, bytecode and source reading, operations, MCP server, CLI |
| `npm/` | npm package: Node.js launcher `bin/jnav.js` (`bin/init.js`: `jnav init`) and `package.json` |
| `tools/` | `build.mjs` (build and pack), `mcp-smoke.mjs` (MCP smoke test), `init.test.mjs` (tests of `jnav init`), `launcher.test.mjs` (JVM flags of the launcher), `docs.test.mjs` (links in the documentation, both languages alike), `regress.mjs` (compares the answers of two versions), `coverage.mjs` (what the tests run) |
| `docs/`, `docs/ru/` | user documentation in English and Russian; the READMEs are short introductions to it |
| `assets/` | the GIF of the READMEs; `assets/demo/Dockerfile` says how to record it again |
| `testprojects/` | fixture workspace for manual and CI checks, libraries for `regress.mjs` |

Packages of the core (`dev.jnav`):

- `build/` — finding builds, cache keys from build files, running Gradle (init script) and Maven
  (`maven-dependency-plugin`), jar lists shared between processes.
- `workspace/` — builds of a workspace, background resolution, staleness, the project's own classes.
- `index/` — names of all classes in jars and the JDK; JDK API per Java release from `ct.sym`.
- `bytecode/` — class structure from bytecode (ASM) rendered as Java.
- `source/` — sources from `sources.jar` / `src.zip`, decompilation (Vineflower), member ranges (JavaParser).
- `ops/` — operations: `Lookup`, `SourceOp`, `ExplainError`, `StatusOp`.
- `mcp/` — MCP server over stdio (tools, plus `roots/list` to the client for the project folder).

## Guidelines

- **Keep stdout clean.** In MCP mode stdout carries only JSON-RPC: log through `dev.jnav.util.Log`, never
  `System.out`.
- **Answers are for models.** Plain text, short, with an explicit next step; respect the answer size cap. Changes to
  tool names, descriptions or parameters change agent behaviour — discuss them in an issue first.
- **Never write into the user's project.** Only into jnav's cache and config directories.
- **Cross-platform.** Code paths for Windows, macOS and Linux; mind paths with spaces and Windows file locks.
- **Java 21 baseline** for the core; Node.js 20, no npm dependencies for the launcher.
- **New runtime dependency** → add it with its license text to `THIRD-PARTY-NOTICES.md`.
- Add tests for behaviour changes; user-visible changes go to `CHANGELOG.md` under *Unreleased*.
- English in code, comments and commit messages. Commit subjects in imperative mood ("Fix ...", "Add ...").

## Releasing (maintainers)

1. Set the version in `core/pom.xml` and `npm/package.json` (they must match; the build checks it).
2. Move the *Unreleased* entries in `CHANGELOG.md` under `## [X.Y.Z] - YYYY-MM-DD`.
   `node tools/release-notes.mjs` prints the release notes and fails if the section is missing, undated or empty.
3. Commit and push to `main`, then tag that commit and push the tag: `git tag vX.Y.Z && git push origin vX.Y.Z`.
4. The `Release` workflow checks that the tag matches the version and is on `main`, runs the whole CI matrix, then
   publishes the package CI built and tested to npm (with provenance) and creates the GitHub release with the
   `.tgz`. If CI fails, nothing is published: fix, commit, and move the tag (`git tag -f`, `git push -f origin vX.Y.Z`).
   A re-run is safe: a version already on npm is skipped, an existing GitHub release is updated.

*Release* → *Run workflow* in the Actions tab is a dry run of the same steps on the chosen branch or tag: nothing is
published (only a pushed tag publishes). It is most useful after step 2, before tagging: then it also runs
`npm publish --dry-run` (for a version already on npm that step is skipped).

The workflow uses npm [trusted publishing](https://docs.npmjs.com/trusted-publishers): no token is stored in the
repository. npm allows configuring it only for a package that already exists, so the very first version is
published by hand:

1. Download the `jnav-package` artifact of a green CI run on `main` (Actions → run → *Artifacts*), unzip it and run
   `npm publish ./jnav-X.Y.Z.tgz` (needs `npm login`).
2. On npmjs.com: package → *Settings* → *Trusted publishing* → GitHub Actions: user `mswindu`, repository `jnav`,
   workflow `release.yml`, no environment; allow `npm publish`.
3. Optionally, in *Publishing access*, choose "Require two-factor authentication and disallow tokens".

## License

By contributing you agree that your contributions are licensed under the [MIT License](LICENSE).
