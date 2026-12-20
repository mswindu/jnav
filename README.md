# jnav

[![CI](https://github.com/mswindu/jnav/actions/workflows/ci.yml/badge.svg)](https://github.com/mswindu/jnav/actions/workflows/ci.yml)
[![npm](https://img.shields.io/npm/v/@mswindu/jnav.svg)](https://www.npmjs.com/package/@mswindu/jnav)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](https://github.com/mswindu/jnav/blob/main/LICENSE)

**Show AI coding agents the real code of Java libraries — in the exact versions your project uses.**

jnav is an [MCP](https://modelcontextprotocol.io) server and CLI that lets an agent look up classes, methods and
resources of a project's jar dependencies (including internal company libraries) and of the JDK. It reads the
classpath from your Gradle or Maven build, so answers match what the compiler sees, not what the model remembers.
No IDE, no network service: everything runs locally.

[Quick start](#quick-start) · [Documentation](#documentation) ·
[Troubleshooting](https://github.com/mswindu/jnav/blob/main/docs/troubleshooting.md) ·
[Changelog](https://github.com/mswindu/jnav/blob/main/CHANGELOG.md) ·
[Русская версия](https://github.com/mswindu/jnav/blob/main/README.ru.md)

![jnav lookup shows the methods of RestClient.Builder, the code of RestClient.create, and that List.reversed is not available in Java 17](https://raw.githubusercontent.com/mswindu/jnav/main/assets/demo.gif)

## Example

Before it writes code, an agent looks up the real method, in the version the project uses:

```
$ jnav lookup "RestClient.create(String)"
Method org.springframework.web.client.RestClient.create (4 overloads)
From: org.springframework:spring-web:7.0.10 (build: shop)

Code: source (sources.jar)
// org/springframework/web/client/RestClient.java, lines 153-161
...
static RestClient create(String baseUrl) {
	return new DefaultRestClientBuilder().baseUrl(baseUrl).build();
}
...
```

A JDK method is newer than the Java release of the project:

```
$ jnav lookup "List.reversed"
Method java.util.List.reversed
From: JDK 25

Code: source (src.zip)
WARNING: reversed appeared in Java 21 and is NOT available in Java 17, which this project compiles for.
// java/util/List.java, lines 885-903
...
```

The build fails on a method that does not exist. jnav shows the ones that do:

```
$ jnav explain-error build.log
[1] App.java:10  cannot find symbol: method readValues(String,Class<Foo>) in ObjectMapper
    Overloads of com.fasterxml.jackson.databind.ObjectMapper.readValues:
      public <T> MappingIterator<T> readValues(com.fasterxml.jackson.core.JsonParser p, Class<T> valueType) throws java.io.IOException
      ...
    Code: jnav lookup "com.fasterxml.jackson.databind.ObjectMapper.readValues"
```

An agent gets the same answers through MCP.

## Why

Agents write Java against library APIs they half-remember: a method that was renamed two versions ago, an overload
that does not exist. The compiler fails, the agent guesses again. jnav lets the agent check instead of guess:

- **Exact versions.** The classpath comes from the build itself, for each build of a multi-repository workspace.
- **Real code.** From `*-sources.jar` or the JDK's `src.zip`; decompiled when there are no sources.
- **Forgiving input.** `RestClient.Builder.baseUrl`, `ObjectMapper.readValue(String, Class)`, `new ObjectMapper`: one call,
  simple or qualified names.
- **Java release awareness.** JDK API is checked against the release the project compiles for.
- **Made for models, including small ones.** Three tools, short plain-text answers with an explicit next step.

## Quick start

You need JDK 21+ to run jnav (your project may use an older one), Node.js 20+ and a Gradle or Maven project, on Windows,
macOS or Linux.

```
npm install -g @mswindu/jnav
cd <your project or workspace>
jnav init
```

`jnav init` does the whole setup and asks before it changes or runs anything:

1. It registers the MCP server and short instructions in the agents it finds: Claude Code, Codex, Gemini CLI, Qwen Code,
   GigaCode, Cursor (the server only). For another client, `jnav mcp-config` prints the entry to paste.
2. It asks whether jnav may run the Gradle/Maven builds it found: that is how it reads the classpath, and it executes the
   project's build code.
3. It waits for the dependencies, which takes minutes on the first run with a cold cache, and checks that a lookup works.

Then restart the agents. In another project run `jnav init` again: it only asks about the builds of that project.
If something does not work, `jnav doctor` says what and how to fix it.

Or let npx do it (it asks, then installs jnav globally): `npx -y @mswindu/jnav@latest init <your project>`, **from your home
directory**: inside a project you do not trust, npx prefers a package of the same name that lies there. Every step in detail:
[Setup](https://github.com/mswindu/jnav/blob/main/docs/setup.md).

## Tools

| Tool | What it does |
|---|---|
| `java_lookup` | Class → its methods and fields, or the whole code if it is short. Method or field → its code (from sources or decompiled). Library (`group:artifact`) or package → its classes. Accepts inexact names. |
| `java_source` | Class source by line range; resource files inside jars (`META-INF/spring/*.imports`, `META-INF/services/*`, `*.properties`). |
| `java_explain_error` | Explains compile errors about library classes: what really exists, correct signatures and imports, what may replace a removed method. |

The same from a shell, for you or for agents without MCP:

```
jnav lookup "ObjectMapper.readValue(String, Class)"
jnav source META-INF/services/java.sql.Driver
./gradlew build 2>&1 | jnav explain-error
jnav status
```

All commands, and how to read the answers:
[Commands and answers](https://github.com/mswindu/jnav/blob/main/docs/usage.md).

## How it works

jnav runs your build tool once to get the list of jars, and caches it until the build files change. It indexes the class
names, reads signatures from bytecode, so they are exact also without sources, and takes code from the sources jar or from
the Vineflower decompiler. More: [How it works](https://github.com/mswindu/jnav/blob/main/docs/how-it-works.md).

## Limits

- Only libraries and the JDK: for a class of your own project jnav answers with the path to its source file.
- Libraries written in Kotlin or another JVM language are shown decompiled to Java, even if their sources are published.
- `Note: results may be incomplete` in an answer means that some dependencies are not resolved. "Not found" **without** this
  note means that the class is not on the project's classpath, with these exceptions: Android libraries (`.aar`),
  directories of class files, and a jar added later to a `fileTree` directory outside the build or in its `build/`.

## Security

- **Runs:** Gradle or Maven, which executes the project's build code, and only for builds you allowed. An MCP call cannot
  allow one. This trust also covers what comes later, such as someone else's branch in that directory.
- **Writes:** its own cache and config directories, and with your consent the user settings of your agents. Never your
  project; Gradle and Maven write their usual files.
- **Sends:** nothing by itself. Answers hold library code, also of your internal libraries, and go to the model your agent
  uses.
- **Do not allow your agent `jnav *` in the shell:** `jnav trust` and `jnav maven` decide what may run. The MCP tools need no
  shell permissions.

Details and the strictest setup: [Permissions and security](https://github.com/mswindu/jnav/blob/main/docs/permissions.md). To
report a vulnerability: [SECURITY.md](https://github.com/mswindu/jnav/blob/main/SECURITY.md).

## Documentation

- [Setup](https://github.com/mswindu/jnav/blob/main/docs/setup.md): requirements, choice of the JDK, trusted directories, each
  agent, other MCP clients, scripts, update, uninstall.
- [Commands and answers](https://github.com/mswindu/jnav/blob/main/docs/usage.md): the CLI, failed builds, the notes in answers,
  `project_dir`.
- [Maven](https://github.com/mswindu/jnav/blob/main/docs/maven.md): `settings.xml`, local repository, IntelliJ IDEA, variables,
  corporate repositories.
- [Troubleshooting](https://github.com/mswindu/jnav/blob/main/docs/troubleshooting.md): "not found", 401/403, proxy and closed
  networks, `npm install -g` fails, `EACCES`, `EBUSY`.
- [Permissions and security](https://github.com/mswindu/jnav/blob/main/docs/permissions.md): what jnav runs, reads, writes and
  sends, and how to restrict it.
- [How it works](https://github.com/mswindu/jnav/blob/main/docs/how-it-works.md): the index, sources, git worktrees, Gradle
  toolchains, what happens in your project.
- [Files and environment variables](https://github.com/mswindu/jnav/blob/main/docs/configuration.md): where the cache, the log
  and the settings are, `JNAV_JAVA_HOME` and others.

The npm package holds these pages too, to read without network: `docs/` in the directory of the package.

## Update and uninstall

On Windows quit the agents that use jnav first. Then update it and run `jnav init` again:

```
npm install -g @mswindu/jnav@latest
jnav init
```

Then restart the agents. To remove jnav: `jnav init --remove`, then `npm uninstall -g @mswindu/jnav`. Details:
[Update](https://github.com/mswindu/jnav/blob/main/docs/setup.md#update),
[Uninstall](https://github.com/mswindu/jnav/blob/main/docs/setup.md#uninstall).

## Contributing

Bug reports and pull requests are welcome. See [CONTRIBUTING.md](https://github.com/mswindu/jnav/blob/main/CONTRIBUTING.md)
for building from source and the project layout.

## License

[MIT](https://github.com/mswindu/jnav/blob/main/LICENSE). Bundled third-party components and their licenses are
listed in [THIRD-PARTY-NOTICES.md](https://github.com/mswindu/jnav/blob/main/THIRD-PARTY-NOTICES.md).
