# jnav

[![CI](https://github.com/mswindu/jnav/actions/workflows/ci.yml/badge.svg)](https://github.com/mswindu/jnav/actions/workflows/ci.yml)
[![npm](https://img.shields.io/npm/v/@mswindu/jnav.svg)](https://www.npmjs.com/package/@mswindu/jnav)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](https://github.com/mswindu/jnav/blob/main/LICENSE)

**Your AI agent writes Java against libraries it half-remembers. jnav shows it the real code.**

A model knows popular libraries from memory, often in another version, and the internal libraries of your company not at
all. With jnav the agent looks instead of guessing: one call returns the real signatures and code of a class or method, from
the very jars your Gradle or Maven build uses, also when there are no sources.

jnav is an [MCP](https://modelcontextprotocol.io) server for Claude Code, Codex, Cursor and others, and a command line tool.
Everything runs locally, without an IDE. Install it once if your agent writes Java with internal or fast-changing libraries:
the agent calls jnav by itself.

[Quick start](#quick-start) · [Documentation](#documentation) ·
[Troubleshooting](https://github.com/mswindu/jnav/blob/main/docs/troubleshooting.md) ·
[Changelog](https://github.com/mswindu/jnav/blob/main/CHANGELOG.md) ·
[Русская версия](https://github.com/mswindu/jnav/blob/main/README.ru.md)

![jnav lookup shows what is in an internal library without sources, the code of one of its methods, and the code of a Spring method in the version of the project](https://raw.githubusercontent.com/mswindu/jnav/main/assets/demo.gif)

## What it changes

| The agent needs | Without jnav | With jnav |
|---|---|---|
| a class of your internal library | it cannot know it: it guesses, or unpacks jars | `java_lookup "BillingClient"`: its methods; a short class with its whole code, decompiled if there are no sources |
| a method of Spring, Jackson, ... | it often writes from memory, maybe for another version | `java_lookup "RestClient.create(String)"`: signature, documentation and code from the version in your build |
| a JDK method | it may take one that is newer than the Java of the project | `java_lookup "List.reversed"`: "NOT available in Java 17, which this project compiles for" |
| a configuration file inside a jar | it looks for the jar and unpacks it | `java_source "META-INF/spring/*.imports"`: up to three matching files with their text, the others as a list |

## Tools

### `java_lookup`: the main one

The agent calls it before it writes code that uses a library. The query can be inexact: a class, a method with or without
parameter types, a library, a package.

- **Class** → its methods and fields; a short class → its whole code.
- **Method or field** → its code, and its documentation if there are sources; many overloads → their signatures.
- **Library or package** → its classes; a large library → its packages.

For example, the agent has to use `billing-client`, an internal library without sources. The same in a terminal:

```
$ jnav lookup BillingClient.charge
Method com.acme.billing.BillingClient.charge
From: com.acme:billing-client:3.2.0 (build: shop)

Code: decompiled (Vineflower 1.12.0, no sources available)
// com/acme/billing/BillingClient.java, lines 10-16
public Receipt charge(String customerId, Money amount, String idempotencyKey) {
    if (amount.cents() <= 0L) {
        throw new IllegalArgumentException("amount must be positive");
    } else {
        return this.gateway.send(new ChargeRequest(customerId, amount, idempotencyKey));
    }
}
```

### `java_source`: to read on

Shows a class by line numbers when `java_lookup` did not show enough, and files inside jars: `META-INF/services/*`,
`*.properties` and others.

### `java_explain_error`: when the build has already failed

Takes the output of the compiler and shows for each error about a library class what really exists: the overloads, the right
import, what may replace a removed method. An agent that looks things up first rarely needs it.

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

## In a terminal

The same works for you, and for agents without MCP:

```
jnav lookup "ObjectMapper.readValue(String, Class)"
jnav lookup com.acme:billing-client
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
- The code of JDK classes comes from the JDK that jnav runs on. API newer than the Java release of the project is marked
  `NOT available in Java N`.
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
