# jnav

[![CI](https://github.com/mswindu/jnav/actions/workflows/ci.yml/badge.svg)](https://github.com/mswindu/jnav/actions/workflows/ci.yml)
[![Coverage](https://img.shields.io/endpoint?url=https%3A%2F%2Fraw.githubusercontent.com%2Fmswindu%2Fjnav%2Fbadges%2Fcoverage.json)](https://github.com/mswindu/jnav/actions/workflows/coverage.yml)
[![npm](https://img.shields.io/npm/v/@mswindu/jnav.svg)](https://www.npmjs.com/package/@mswindu/jnav)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](https://github.com/mswindu/jnav/blob/main/LICENSE)

**Your AI agent stops guessing the APIs of Java libraries: it reads their real code.**

[Quick start](#quick-start) · [Documentation](#documentation) ·
[Troubleshooting](https://github.com/mswindu/jnav/blob/main/docs/troubleshooting.md) ·
[Changelog](https://github.com/mswindu/jnav/blob/main/CHANGELOG.md) ·
[Русская версия](https://github.com/mswindu/jnav/blob/main/README.ru.md)

## The problem

You write Java with an AI agent, and it calls libraries from memory. That goes wrong when

- **the library is internal**: the model has never seen it, so it invents classes and methods;
- **your project uses another version**: the method was renamed, the overload does not exist;
- **your project targets an older Java**: the JDK method does not exist there yet.

The build fails, and the agent guesses again or digs through jar files.

## What jnav does

jnav gives the agent a tool, `java_lookup`. The agent names a class, a method or a library and gets the real signatures and
code in one call, from the exact jars and versions your Gradle or Maven build uses. If there are no sources, jnav decompiles.

![jnav lookup shows what is in an internal library without sources, the code of one of its methods, and the code of a Spring method in the version of the project](https://raw.githubusercontent.com/mswindu/jnav/main/assets/demo.gif)

You install jnav once; after that the agent calls `java_lookup` by itself. jnav is an [MCP](https://modelcontextprotocol.io) server for
Claude Code, Codex, Cursor and others. It runs on your machine, without an IDE.

## An example

1. You ask the agent: "Add a charge of 10 euros with `billing-client`." This is an internal library without sources.
2. Before it writes code, the agent looks up `BillingClient`, then `Money`, and gets (shortened):

   ```
   public class BillingClient
   From: com.acme:billing-client:3.2.0 (build: shop)
   ...
       public Receipt charge(String customerId, Money amount, String idempotencyKey) {
           if (amount.cents() <= 0L) {
               throw new IllegalArgumentException("amount must be positive");
   ...

   public record Money
   ...
       public static Money euros(long euros) {
   ```

3. Now it knows how to make the amount and that an idempotency key is required, and it writes:

   ```java
   billing.charge(customerId, Money.euros(10), orderId);
   ```

Every name in this line comes from the library, none from memory.

## Questions you may have

- **The agent can unpack jars and run `javap` by itself.** It can, with several commands: find the jar, find the version your
  build really uses, unpack it; and `javap` shows signatures, not code. With jnav it just names the class.
- **Do I have to remind the agent?** `jnav init` adds a short instruction to the settings of your agents that says when to look
  (for Cursor you add it yourself).
- **Does my code leave the machine?** jnav sends nothing. Its answers go to the model your agent uses, like every file the agent
  reads.
- **Does it work with our Nexus or Artifactory?** The list of jars comes from your own Gradle or Maven build, with its settings.

## Quick start

You need JDK 21+ to run jnav (your project may use an older one), Node.js 20+ and a Gradle or Maven project, on Windows,
macOS or Linux.

```
npm install -g @mswindu/jnav
cd <your project, or a folder of projects>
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

Every step in detail, and how to start through npx:
[Setup](https://github.com/mswindu/jnav/blob/main/docs/setup.md).

## Tools

**`java_lookup`** is the main one. What the agent can ask:

| Question | Query | Answer |
|---|---|---|
| What can this class do? | `RestClient.Builder` | its methods and fields; a short class with its whole code |
| What does this method do? | `RestClient.create(String)` | its code, and its documentation if there are sources |
| What is in this library? | `com.acme:billing-client` | its classes; for a large library, its packages |
| Is this JDK method available in my project? | `List.reversed` | the code, and a warning: "NOT available in Java 17, which this project compiles for" |

The query can be inexact: simple or full names, with or without parameter types.

Two more tools for special cases:

- **`java_source`** shows more when `java_lookup` is not enough: a class by line numbers, a search inside it, or files inside jars,
  such as `META-INF/spring/*.imports` and `*.properties`.
- **`java_explain_error`** helps when the build has already failed: it takes the output of the compiler and shows what really
  exists in the library. An agent that looks things up first rarely needs it.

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
