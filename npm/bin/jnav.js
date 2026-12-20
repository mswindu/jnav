#!/usr/bin/env node
'use strict';
// Thin wrapper: finds a JDK 21+ (the newest one found, ideally 25), starts the core jar with stdio
// passed through unchanged.
const { spawn, spawnSync } = require('node:child_process');
const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const MIN_JAVA = 21;
const PREFERRED_JAVA = 25;
const JAR = path.join(__dirname, '..', 'lib', 'jnav-core.jar');
const VERSION = require('../package.json').version;
const IS_WIN = process.platform === 'win32';
const IS_MAC = process.platform === 'darwin';

function fail(msg) {
  process.stderr.write(`jnav: ${msg}\n`);
  process.exit(2);
}

function javaInHome(home) {
  if (!home) return null;
  const exe = path.join(home, 'bin', IS_WIN ? 'java.exe' : 'java');
  return fs.existsSync(exe) ? exe : null;
}

function parseMajor(text) {
  const m = /(?:version |JAVA_VERSION=)"(\d+)(?:\.(\d+))?/.exec(text || '');
  if (!m) return null;
  let major = parseInt(m[1], 10);
  if (major === 1 && m[2]) major = parseInt(m[2], 10); // "1.8.0_x"
  return major;
}

// Version from the JDK's "release" file: no need to start a JVM.
function majorFromReleaseFile(home) {
  try {
    return parseMajor(fs.readFileSync(path.join(home, 'release'), 'utf8'));
  } catch (_) {
    return null;
  }
}

function javaMajor(exe) {
  const r = spawnSync(exe, ['-version'], { encoding: 'utf8', windowsHide: true });
  if (r.error) return { error: r.error.message };
  const out = `${r.stderr || ''}${r.stdout || ''}`;
  const major = parseMajor(out);
  if (major === null) return { error: `cannot read the version from: ${out.split(/\r?\n/)[0]}` };
  return { major };
}

function listDirs(dir) {
  try {
    return fs.readdirSync(dir, { withFileTypes: true }).filter((d) => d.isDirectory() || d.isSymbolicLink()).map((d) => path.join(dir, d.name));
  } catch (_) {
    return [];
  }
}

// JDK homes in the usual install locations of each OS.
function wellKnownHomes() {
  const home = os.homedir();
  const homes = [];
  const add = (h) => homes.push(h);
  for (const d of listDirs(path.join(home, '.jdks'))) add(d); // IntelliJ downloads
  for (const d of listDirs(path.join(home, '.sdkman', 'candidates', 'java'))) add(d);
  for (const d of listDirs(path.join(home, '.asdf', 'installs', 'java'))) add(d);
  if (IS_WIN) {
    const roots = [process.env.ProgramFiles, process.env['ProgramFiles(x86)'], process.env.LOCALAPPDATA && path.join(process.env.LOCALAPPDATA, 'Programs')]
      .filter(Boolean);
    for (const root of roots) {
      for (const vendor of ['Java', 'Eclipse Adoptium', 'Eclipse Foundation', 'Microsoft', 'Zulu', 'Amazon Corretto', 'BellSoft', 'Semeru', 'RedHat', 'OpenJDK', 'GraalVM']) {
        for (const d of listDirs(path.join(root, vendor))) add(d);
      }
    }
  } else if (IS_MAC) {
    const r = spawnSync('/usr/libexec/java_home', ['-V'], { encoding: 'utf8' });
    // lines like:  21.0.2 (arm64) "Eclipse Adoptium" - "OpenJDK 21.0.2" /Library/Java/JavaVirtualMachines/x.jdk/Contents/Home
    for (const line of `${r.stderr || ''}${r.stdout || ''}`.split(/\r?\n/)) {
      const i = line.indexOf(' /');
      if (i >= 0) add(line.slice(i + 1).trim());
    }
    for (const root of ['/Library/Java/JavaVirtualMachines', path.join(home, 'Library', 'Java', 'JavaVirtualMachines')]) {
      for (const d of listDirs(root)) add(path.join(d, 'Contents', 'Home'));
    }
    for (const root of ['/opt/homebrew/opt', '/usr/local/opt']) {
      for (const d of listDirs(root)) {
        if (/openjdk/.test(path.basename(d))) {
          add(path.join(d, 'libexec', 'openjdk.jdk', 'Contents', 'Home'));
          add(d);
        }
      }
    }
  } else {
    for (const root of ['/usr/lib/jvm', '/usr/java', '/opt/java', '/opt/jdk', '/usr/local/java']) {
      for (const d of listDirs(root)) add(d);
    }
  }
  return homes;
}

/**
 * Java runtimes bundled with IntelliJ IDEA (a full JDK in current versions). Used only when there is no other one: a
 * JVM running from the IDE's directory keeps its files open, and on Windows the IDE could not be updated meanwhile.
 * Same locations as the core's IdeaMaven.bundledHomes.
 */
function ideHomes() {
  const home = os.homedir();
  const local = process.env.LOCALAPPDATA || path.join(home, 'AppData', 'Local');
  const bases = IS_WIN
    ? [process.env.ProgramFiles, process.env['ProgramFiles(x86)']].filter(Boolean).map((d) => path.join(d, 'JetBrains'))
      .concat(path.join(local, 'Programs'), path.join(local, 'JetBrains', 'Toolbox', 'apps'))
    : IS_MAC
      ? ['/Applications', path.join(home, 'Applications'), path.join(home, 'Library/Application Support/JetBrains/Toolbox/apps')]
      : ['/opt', '/snap', path.join(home, '.local/share/JetBrains/Toolbox/apps'), path.join(home, 'idea')];
  const homes = [];
  const collect = (dir, depth) => {
    const jbr = IS_MAC ? path.join(dir, 'Contents', 'jbr', 'Contents', 'Home') : path.join(dir, 'jbr');
    if (javaInHome(jbr)) homes.push(jbr);
    else if (depth < 3) for (const d of listDirs(dir)) collect(d, depth + 1); // Toolbox: <ide>/ch-0/<build>
  };
  for (const base of bases) {
    for (const d of listDirs(base)) if (/idea|intellij/i.test(path.basename(d))) collect(d, 0);
  }
  return homes;
}

/**
 * JNAV_JAVA_HOME wins if set. Otherwise the newest JDK >= MIN_JAVA among JAVA_HOME, PATH and the
 * usual install locations (JAVA_HOME first on a tie), then the runtimes of installed IDEs.
 * Returns { error } if there is none. {@code standard}: a server started without this shell's variables finds a
 * suitable Java too. The parameters are replaced by tests: the machine's own JDKs must not matter there.
 */
function findJava({ env = process.env, installed = wellKnownHomes, ides = ideHomes, versionOf = javaMajor } = {}) {
  const pinned = env.JNAV_JAVA_HOME && env.JNAV_JAVA_HOME.trim();
  if (pinned) {
    const exe = javaInHome(pinned);
    if (!exe) return { error: `JNAV_JAVA_HOME=${pinned} has no bin/java` };
    const v = versionOf(exe);
    if (v.error) return { error: `'${exe}' (from JNAV_JAVA_HOME) could not be run: ${v.error}` };
    if (v.major < MIN_JAVA) return { error: `needs Java ${MIN_JAVA}+, but JNAV_JAVA_HOME points to Java ${v.major}: ${pinned}` };
    return { exe, home: pinned, from: 'JNAV_JAVA_HOME', major: v.major, full: hasCtSym(pinned), standard: false };
  }
  const found = new Map(); // by the real path of java
  const tried = [];
  const consider = (home, from, standard) => {
    const exe = javaInHome(home);
    if (!exe) return;
    let real = exe;
    try { real = fs.realpathSync(exe); } catch (_) { /* keep */ }
    if (found.has(real)) {
      if (standard) found.get(real).standard = true; // JAVA_HOME points to an installed JDK
      return;
    }
    let release = '';
    try { release = fs.readFileSync(path.join(home, 'release'), 'utf8'); } catch (_) { /* no release file */ }
    let major = parseMajor(release);
    if (major === null) {
      // e.g. a launcher shim on PATH: ask the JVM itself
      const v = versionOf(exe);
      if (v.error) return;
      major = v.major;
    }
    const ea = /JAVA_VERSION="[^"]*-ea/.test(release);
    const full = hasCtSym(home);
    found.set(real, { exe, home, from, major, ea, full, standard });
    tried.push(`Java ${major}${ea ? ' early access' : ''}${full ? '' : ' (JRE, no lib/ct.sym)'} (${from}: ${home})`);
  };
  if (env.JAVA_HOME) consider(env.JAVA_HOME.trim(), 'JAVA_HOME', false);
  for (const h of installed()) consider(h, 'installed JDK', true);
  // java on PATH, by its real location
  for (const dir of (env.PATH || env.Path || '').split(path.delimiter)) {
    if (!dir) continue;
    const exe = path.join(dir, IS_WIN ? 'java.exe' : 'java');
    if (!fs.existsSync(exe)) continue;
    let real = exe;
    try { real = fs.realpathSync(exe); } catch (_) { /* keep */ }
    consider(path.dirname(path.dirname(real)), 'PATH', false);
  }
  const suitable = () => [...found.values()].filter((f) => f.major >= MIN_JAVA);
  if (suitable().length === 0) for (const h of ides()) consider(h, 'IntelliJ IDEA', true);
  const ok = suitable();
  if (ok.length === 0) {
    return { error: `needs Java ${MIN_JAVA}+ (${PREFERRED_JAVA} recommended), found: ${tried.length ? tried.join(', ') : 'none'}.\n` +
      `Install a JDK ${MIN_JAVA}+ and set JNAV_JAVA_HOME (or JAVA_HOME) to it. Only jnav itself runs on it: your project can stay on its Java version.` };
  }
  // A full JDK over a JRE, a release over an early-access build, then the newest version;
  // on a tie the discovery order (JAVA_HOME first).
  const rank = (f) => (f.full ? 1000 : 0) + (f.ea ? 0 : 500) + f.major;
  let best = ok[0];
  for (const f of ok) if (rank(f) > rank(best)) best = f;
  return { ...best, standard: ok.some((f) => f.standard) };
}

/** A full JDK has lib/ct.sym (needed to check JDK API against the project's Java release) and src.zip. */
function hasCtSym(home) {
  return fs.existsSync(path.join(home, 'lib', 'ct.sym'));
}

/** Whether jnav can run on this home, without starting it: an unknown version counts as suitable. */
function suitableJavaHome(home) {
  const major = majorFromReleaseFile(home);
  return javaInHome(home) !== null && (major === null || major >= MIN_JAVA);
}

// Same rules as the core (dev.jnav.util.Dirs.cacheDir): core/src/test/resources/cache-dirs.json holds both to them.
function cacheDir(variables = process.env, home = os.homedir()) {
  const env = (n) => (variables[n] && variables[n].trim()) || null;
  if (env('JNAV_CACHE_DIR')) return env('JNAV_CACHE_DIR');
  if (env('JNAV_HOME')) return path.join(env('JNAV_HOME'), 'cache');
  if (process.platform === 'win32') return path.join(env('LOCALAPPDATA') || path.join(home, 'AppData', 'Local'), 'jnav', 'cache');
  if (process.platform === 'darwin') return path.join(home, 'Library', 'Caches', 'jnav');
  return path.join(env('XDG_CACHE_HOME') || path.join(home, '.cache'), 'jnav');
}

// Paste-ready block for the agent's instruction file (AGENTS.md, CLAUDE.md, ...). docs/setup.md and docs/ru/setup.md
// quote it verbatim: tools/build.mjs checks that.
const AGENT_INSTRUCTIONS = [
  '## Java libraries',
  'Use the jnav MCP tools for the code of Java libraries (jar dependencies, including internal company libraries) and JDK classes.',
  '- Before writing or changing code that calls a library class, call java_lookup with the class or method name',
  '  (for example "RestClient.Builder.baseUrl") and use the real signatures from the answer. Do not guess library APIs.',
  '- If compilation fails on a library class ("cannot find symbol", "cannot be applied", "no suitable method"),',
  '  call java_explain_error with the compiler output.',
  '- For configuration files inside jars (META-INF/..., *.properties) use java_source.',
].join('\n');

// Same rule as the core (dev.jnav.util.Dirs.userPath): PowerShell and cmd pass ~ to programs as is.
function userPath(p) {
  if (p === '~') return os.homedir();
  if (p.startsWith('~/') || (process.platform === 'win32' && p.startsWith('~\\'))) {
    return path.join(os.homedir(), p.slice(2).replace(/^[/\\]+/, ''));
  }
  return p;
}

function printMcpConfig(args) {
  const i = args.indexOf('--project');
  const project = i >= 0 && args[i + 1] ? path.resolve(userPath(args[i + 1])) : null;
  // every call of the server would fail with "project_dir does not exist"; a warning, never a reason to print nothing
  if (project) {
    let dir = false;
    try { dir = fs.statSync(project).isDirectory(); } catch (_) { /* missing or unreadable */ }
    if (!dir) process.stderr.write(`jnav: warning: not a directory: ${project}\n`);
  }
  const server = { command: process.execPath, args: [__filename, 'mcp'] };
  if (project) server.env = { JNAV_PROJECT_DIR: project };
  const toml = [
    '[mcp_servers.jnav]',
    `command = ${JSON.stringify(process.execPath)}`,
    `args = [${JSON.stringify(__filename)}, "mcp"]`,
  ];
  if (project) toml.push(`env = { JNAV_PROJECT_DIR = ${JSON.stringify(project)} }`);
  process.stdout.write(
    'MCP server entry for jnav (absolute paths, works on Windows, macOS and Linux).\n\n' +
      'JSON clients ("mcpServers" section):\n' +
      JSON.stringify({ mcpServers: { jnav: server } }, null, 2) +
      '\n\nCodex (~/.codex/config.toml):\n' +
      toml.join('\n') +
      '\n\nClaude Code:\n' +
      `claude mcp add --scope user jnav${project ? ` -e ${JSON.stringify(`JNAV_PROJECT_DIR=${project}`)}` : ''} -- ` +
      `${JSON.stringify(process.execPath)} ${JSON.stringify(__filename)} mcp\n` +
      (project
        ? ''
        : "\nThe server searches the agent's project folder (MCP roots) or the directory the agent starts it in.\n" +
          'If your agent does not report its folder and starts servers elsewhere, run\n' +
          '`jnav mcp-config --project <workspace dir>` to pin the directory.\n') +
      '\n`jnav init` does all this for Claude Code, Codex, Gemini CLI, Qwen Code, GigaCode\n' +
      'and Cursor (only the server entry).\n' +
      "\nAgent instructions: add this to AGENTS.md, CLAUDE.md or your agent's instruction file,\n" +
      'so the model calls jnav instead of guessing library APIs:\n\n' +
      AGENT_INSTRUCTIONS +
      '\n'
  );
}

/**
 * PATH without the entries that a project decides: relative ones (they mean the current directory) and node_modules/.bin,
 * which npx and npm put first. A program is looked for there by name: Java, node, claude, Maven, Gradle.
 */
function pathWithoutProject(value) {
  return value.split(path.delimiter)
    .filter((d) => path.isAbsolute(d.replace(/^"/, '')) && !/[\\/]node_modules[\\/]\.bin[\\/]?"?$/i.test(d))
    .join(path.delimiter);
}

/** The command that runs the core with these arguments on the Java that {@link findJava} gave. */
function coreCommand(java, args) {
  if (!fs.existsSync(JAR)) fail(`core jar not found at ${JAR}; reinstall the package`);
  const mode = args[0] === 'mcp' ? 'mcp' : 'cli';
  const logs = path.join(cacheDir(), 'logs');
  try {
    // 0700: build logs are nobody else's business; the core corrects the permissions of existing directories
    fs.mkdirSync(logs, { recursive: true, mode: 0o700 });
  } catch (_) {
    // the JVM then writes a crash report where it can
  }
  let cds = null;
  if (!process.env.JNAV_NO_CDS) {
    // Class Data Sharing archive, created on first exit, makes later starts faster.
    try {
      const dir = path.join(cacheDir(), 'cds');
      fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
      // The archive is valid only for this exact jar file: key it by path and modification time.
      const id = crypto.createHash('sha1').update(`${JAR}|${fs.statSync(JAR).mtimeMs}|${java.exe}`).digest('hex').slice(0, 12);
      cds = path.join(dir, `jnav-${VERSION}-java${java.major}-${mode}-${id}.jsa`);
    } catch (_) {
      // run without the archive
    }
  }
  return { command: java.exe, args: [...jvmArgs(cds, java.major, logs), '-jar', JAR, ...args] };
}

function main() {
  if (process.env.PATH) process.env.PATH = pathWithoutProject(process.env.PATH);
  const args = process.argv.slice(2);
  if (args[0] === 'mcp-config') return printMcpConfig(args.slice(1));
  if (args[0] === 'init' || args[0] === 'doctor') {
    const ctx = {
      launcher: __filename, instructions: AGENT_INSTRUCTIONS, userPath, findJava, suitableJavaHome, coreCommand,
      check: require('./check.js').check,
      terminal: Boolean(process.stdin.isTTY && process.stdout.isTTY),
    };
    const run = args[0] === 'init' ? require('./init.js').init : require('./doctor.js').doctor;
    return run(args.slice(1), ctx).catch((e) => fail(`${args[0]} failed: ${e.message}`));
  }
  if (args[0] === 'trust' && args.includes('--force') && !process.stdin.isTTY) {
    fail('trust --force works only in a terminal: the user has to run it');
  }

  const java = findJava();
  if (java.error) fail(java.error);
  if (args[0] === 'java') {
    const kind = `${java.ea ? ', early access' : ''}${java.full === false ? ', JRE without lib/ct.sym' : ''}`;
    process.stdout.write(`${java.exe} (Java ${java.major}${kind}, from ${java.from})\n`);
    return;
  }

  const core = coreCommand(java, args);
  const child = spawn(core.command, core.args, { stdio: 'inherit', windowsHide: true });
  for (const sig of ['SIGINT', 'SIGTERM', 'SIGHUP']) {
    process.on(sig, () => {
      try { child.kill(sig); } catch (_) { /* already gone */ }
    });
  }
  child.on('error', (e) => fail(`cannot start Java: ${e.message}`));
  child.on('exit', (code, signal) => process.exit(code === null ? (signal ? 1 : 0) : code));
}

/**
 * JVM flags, the same for the MCP server and one-shot commands.
 *
 * {@code cds}: the CDS archive file (null: none). {@code logs}: the directory for crash reports; by default the JVM writes
 * them into the current directory, the user's project.
 *
 * Measured on a 260-jar project: a small initial heap (the default is 1/64 of RAM, while ~100 MB is live) and C1 only
 * (requests are short; C2 compiles cost memory and time without paying back) took the MCP server from ~600 MB to ~300 MB,
 * and it answered faster. No -Xmx: large classpaths must not run out of heap. Instead, from JDK 25 on, a full collection
 * shrinks the heap at once to little more than what is live; the MCP server asks for one when it has much garbage
 * (HeapCleanup). JDK 21 runs a full collection whenever the old generation is full, so with a tight heap it runs many: 20
 * lookups took 2.0 s instead of 1.3 s.
 * JDK 22 to 24 were not measured.
 */
function jvmArgs(cds, major, logs) {
  // JVM log output goes to stdout by default, which would break the MCP protocol: only errors, to stderr.
  const jvm = ['-Xlog:disable', '-Xlog:all=error:stderr', '-XX:+UseSerialGC', '-XX:-UsePerfData', '-Xss4m',
    '-Xms32m', '-XX:TieredStopAtLevel=1'];
  if (major >= 25) jvm.push('-XX:MinHeapFreeRatio=10', '-XX:MaxHeapFreeRatio=25', '-XX:-ShrinkHeapInSteps');
  if (logs) jvm.push(`-XX:ErrorFile=${path.join(logs, 'hs_err_pid%p.log')}`, `-XX:ReplayDataFile=${path.join(logs, 'replay_pid%p.log')}`);
  if (cds) jvm.push('-XX:+AutoCreateSharedArchive', `-XX:SharedArchiveFile=${cds}`);
  return jvm;
}

if (require.main === module) main();

module.exports = { AGENT_INSTRUCTIONS, cacheDir, coreCommand, jvmArgs, findJava, suitableJavaHome, userPath };
