# Troubleshooting

[README](../README.md) · [Русская версия](ru/troubleshooting.md)

Start with `jnav doctor` in the project directory: it checks Java, the agents' entries, the builds and the MCP server, and
names the command that fixes each problem. It changes nothing and runs no build. `jnav status` shows every build in detail,
whether it is resolved, and why not.
The notes in jnav's answers name the build and the command that fixes it.

- **The first answer says the dependencies are still being resolved** (`still being resolved`). The first run in a
  project waits for Gradle/Maven to download dependencies; with a cold cache this takes minutes. An MCP call waits up
  to 30 s, then answers with what is ready and `results may be incomplete`. Repeat the call in a minute, or run
  `jnav status` in a terminal: it waits until resolution finishes (up to 25 min).
- **`not trusted`, or `jnav is not allowed to run Gradle there`** (or `Maven`). Run the `jnav init "<dir>"` command
  from the note in a terminal. See [Trust your workspace](setup.md#trust-your-workspace).
- **`no Gradle or Maven build found in <dir>`.** The agent started the server in another directory (or reported another
  folder through MCP roots). Pin the project with `jnav init --pin <dir>` (it pins it for all projects of these
  agents) or `jnav mcp-config --project <dir>` and update the agent's entry, or pass `project_dir` in the call.
- **`project_dir does not exist: <dir>`.** The directory in the call or in `jnav mcp-config --project` is wrong.
  Run `jnav mcp-config --project <full path>` again and update the agent's entry.
- **A class is "not found", but the project uses it.** If the answer has no `results may be incomplete`, the class is
  not on the classpath of this build: check the dependency, or pass `project_dir` of the build that has it. Builds inside the
  project that were not searched are named in the answer ([`Not searched:`](usage.md#which-project-a-tool-call-uses)). It may also be a
  class of the project itself in a file with another name, which jnav does not find: search the sources. If the note
  is there, `jnav status` shows which build failed and why.
- **Maven fails: 401/403, unknown host, certificate, no access to Maven Central.** The note names the `settings.xml`
  that was used and the command to fix it. Usually it is the wrong `settings.xml`: set yours with
  `jnav maven <dir> --settings <file>`. See [Maven](maven.md).
- **`jnav init` resolved everything, but the agent's answers say Gradle or Maven failed.** After a change of the build
  files the server resolves them again in the agent's environment, which may lack variables of your terminal
  (`MAVEN_ARGS`, `MAVEN_OPTS`, proxies). Keep what the build needs in `.mvn/maven.config`, `gradle.properties` or
  [`jnav maven`](maven.md).
- **Gradle fails in a closed network.** The note says what could not be reached. A proxy goes into
  `~/.gradle/gradle.properties` (`systemProp.https.proxyHost`, `systemProp.https.proxyPort`), a mirror for Gradle itself into
  `distributionUrl` in `gradle/wrapper/gradle-wrapper.properties`.
- **`${env.X}` in `settings.xml` is empty.** An agent started from the GUI does not see variables from your shell
  profile. See *Environment variables in settings.xml* in [Maven](maven.md).
- **`the project compiles for Java N, but jnav runs on JDK M`.** Install a newer JDK or point `JNAV_JAVA_HOME` at it
  (see [Setting environment variables](configuration.md#setting-environment-variables)); `jnav java` shows the JDK in use.
- **`npm install -g` fails with `EACCES` (macOS, Linux).** npm cannot write to the system Node.js directory. Do not use
  `sudo`: install Node.js with a version manager (nvm, fnm, Volta), or give npm a directory in your home with
  `npm config set prefix ~/.npm-global` and add `~/.npm-global/bin` to `PATH`.
- **`EBUSY` or `EPERM` when updating on Windows.** Quit the agents that use jnav and run the update again
  (see [Update](setup.md#update)).

Still stuck? `jnav status` prints the path of jnav's log. Open an [issue](https://github.com/mswindu/jnav/issues)
with the output of `jnav status` and the part of the log about the failure.
