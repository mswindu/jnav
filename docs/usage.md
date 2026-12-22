# Commands and answers

[README](../README.md) · [Русская версия](ru/usage.md)

## Commands

The operations of the [MCP tools](../README.md#tools) are available without MCP too, for agents that run shell commands:

```
jnav lookup <class or member> [--all]                 class outline or member code; library or package: its classes
jnav source <class|resource> [from] [to] [--find <text>] [--artifact <text>]
                                                      class code by lines, or a resource file in a jar; with
                                                      --find only the lines that contain the text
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

The options of `jnav maven` are described in [Maven](maven.md), `jnav init` and `jnav trust` in [Setup](setup.md).

`lookup`, `source`, `explain-error` and `status` accept `--project <dir>` (default: the current directory or
`JNAV_PROJECT_DIR`).

## Searching in the code

`--find` (in MCP the parameter `find` of `java_source`) shows the lines of a class that contain a text, with their neighbours: who calls a
method, where a property is read. The text is searched as it is, in any case; `a|b` finds either. A pattern such as
`META-INF/*.properties` searches all files that match.

```
jnav source org.springframework.core.env.AbstractEnvironment --find "getProperty|containsProperty"
jnav source "META-INF/*.properties" --find "server.port"
```

## Explaining a failed build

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

To keep the output, save it to a file and pass the file: `./gradlew build > build.log 2>&1` (Windows: `.\gradlew.bat
build > build.log 2>&1`), then `jnav explain-error build.log`. Any encoding a shell writes is read: UTF-8, UTF-16 (`>`
in Windows PowerShell 5.1) and the system encoding. A pipe (`|`) in Windows PowerShell 5.1 passes text as ASCII, so letters
outside it in paths become `?`; this does not stop jnav from finding the errors.

## Reading the answers

- `From:` — the artifact and version a class comes from and the build that uses it. Bracketed notes appear when the
  jar is not on the main compile classpath: `[test classpath only ...]`, `[runtime only ...]`,
  `[only in integrationTestCompileClasspath ...]`. When builds of the workspace use the jar differently, the note
  names the builds it applies to: `(build: one, two) [in one: test classpath only ...]`.
  A jar that a Gradle build names by file (`files("libs/x.jar")`, `gradleApi()`) has no coordinates: its path in the
  build is shown instead, or just its name if it lies elsewhere.
- `NOTE: the builds of this workspace use different versions of this library`, or `the modules of this project` — one version is
  shown, the one that most modules use; the note names the others and who uses them. With `project_dir` of a module or build the
  answer is about its version. If only another version has a method, the answer says which one (`Another version in this project
  has it`).
- `NOT available in Java N` — a JDK method or class is newer than the release the project compiles for. If the modules compile for
  different releases, the answer names those that lack it, and with `project_dir` of a module only its release counts. Modules of
  Android apps and libraries are not checked: there the Android SDK decides which classes exist.
- `Code: source (sources.jar)` — real source; `decompiled` — no sources available, or the library is not written in Java.
- `Note: results may be incomplete` — some dependencies are not resolved yet (build failed, directory not trusted,
  resolution still running, or build files just changed), or a jar the build names by file does not exist. A negative
  answer **without** this note means the class is not on the project's classpath.
- `Not searched:` — builds inside the project whose dependencies are not in this search (see below).
- `NOTE: the project itself has the source of this class` — the class shown is of a dependency, for example a released version of
  one of the project's modules, and its code may differ from the project's.
- Classes of the project itself are not indexed: jnav answers with the path to their source file. It finds the file by its
  name, for tests and generated code too, in the usual folders: `src/<source set>/java` (or `kotlin`, `scala`, `groovy`),
  `build/generated*`, `target/generated*`. Two kinds of classes it does not find: those in other folders (`src/com/app`), and
  those declared in a file with another name, as is common in Kotlin and Scala. If the project has code in Kotlin, Scala or
  Groovy besides tests, the answer mentions the second kind.
- Not covered, without a note: directories of class files (`files("build/classes")`) and Android libraries (`.aar`). Changes
  that jnav does not notice until `jnav cache clean`: a jar added to a `fileTree` directory outside the build or in its
  `build/`, and versions that a Gradle script reads from a `.txt` or `.xml` file, from a file outside the build or larger than
  1 MB, from one whose name it puts together, or if the script writes files too.

## Which project a tool call uses

Each tool takes an optional `project_dir`: a path, relative to the project folder (`.` is the project) or absolute, or a
`file:` URI. jnav needs only the `tools` part of MCP, so it works with simple clients; it also asks clients that support
roots for their project folder.

In a module, jnav searches the whole build that the module belongs to, and shows libraries in the versions that the module uses. A build of its own is not searched with it, and a
negative answer names it (`Not searched:`): an included build (`includeBuild`, also from outside the project), `buildSrc`, a
sample that is not a module of the build around it, a module of a Maven profile that is off, a Gradle build inside a Maven
project. Pass its directory as `project_dir`: jnav resolves its dependencies separately. If it has no `gradlew` or `mvnw`, jnav
takes the nearest one above, if you trust that folder too. An included build without a settings file of its own cannot be opened
this way, because Gradle does not start there: see its build file.
