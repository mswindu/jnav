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
 * JNAV_JAVA_HOME wins if set. Otherwise the newest JDK >= MIN_JAVA among JAVA_HOME, PATH and the
 * usual install locations (JAVA_HOME first on a tie).
 */
function findJava() {
  const pinned = process.env.JNAV_JAVA_HOME && process.env.JNAV_JAVA_HOME.trim();
  if (pinned) {
    const exe = javaInHome(pinned);
    if (!exe) fail(`JNAV_JAVA_HOME=${pinned} has no bin/java`);
    const v = javaMajor(exe);
    if (v.error) fail(`'${exe}' (from JNAV_JAVA_HOME) could not be run: ${v.error}`);
    if (v.major < MIN_JAVA) fail(`needs Java ${MIN_JAVA}+, but JNAV_JAVA_HOME points to Java ${v.major}: ${pinned}`);
    return { exe, from: 'JNAV_JAVA_HOME', major: v.major };
  }
  const seen = new Set();
  const found = [];
  const tried = [];
  const consider = (home, from) => {
    const exe = javaInHome(home);
    if (!exe) return;
    let real = exe;
    try { real = fs.realpathSync(exe); } catch (_) { /* keep */ }
    if (seen.has(real)) return;
    seen.add(real);
    let release = '';
    try { release = fs.readFileSync(path.join(home, 'release'), 'utf8'); } catch (_) { /* no release file */ }
    let major = parseMajor(release);
    if (major === null) {
      // e.g. a launcher shim on PATH: ask the JVM itself
      const v = javaMajor(exe);
      if (v.error) return;
      major = v.major;
    }
    const ea = /JAVA_VERSION="[^"]*-ea/.test(release);
    // A full JDK has lib/ct.sym (needed to check JDK API against the project's Java release) and src.zip.
    const full = fs.existsSync(path.join(home, 'lib', 'ct.sym'));
    found.push({ exe, from, major, ea, full });
    tried.push(`Java ${major}${ea ? ' early access' : ''}${full ? '' : ' (JRE, no lib/ct.sym)'} (${from}: ${home})`);
  };
  if (process.env.JAVA_HOME) consider(process.env.JAVA_HOME.trim(), 'JAVA_HOME');
  for (const h of wellKnownHomes()) consider(h, 'installed JDK');
  // java on PATH, by its real location
  for (const dir of (process.env.PATH || process.env.Path || '').split(path.delimiter)) {
    if (!dir) continue;
    const exe = path.join(dir, IS_WIN ? 'java.exe' : 'java');
    if (!fs.existsSync(exe)) continue;
    let real = exe;
    try { real = fs.realpathSync(exe); } catch (_) { /* keep */ }
    consider(path.dirname(path.dirname(real)), 'PATH');
  }
  const ok = found.filter((f) => f.major >= MIN_JAVA);
  if (ok.length === 0) {
    fail(`needs Java ${MIN_JAVA}+ (${PREFERRED_JAVA} recommended), found: ${tried.length ? tried.join(', ') : 'none'}.\n` +
      `Install a JDK ${MIN_JAVA}+ and set JNAV_JAVA_HOME (or JAVA_HOME) to it.`);
  }
  // A full JDK over a JRE, a release over an early-access build, then the newest version;
  // on a tie the discovery order (JAVA_HOME first).
  const rank = (f) => (f.full ? 1000 : 0) + (f.ea ? 0 : 500) + f.major;
  let best = ok[0];
  for (const f of ok) if (rank(f) > rank(best)) best = f;
  return best;
}

// Same rules as the core (dev.jnav.util.Dirs.cacheDir).
function cacheDir() {
  const env = (n) => (process.env[n] && process.env[n].trim()) || null;
  if (env('JNAV_CACHE_DIR')) return env('JNAV_CACHE_DIR');
  if (env('JNAV_HOME')) return path.join(env('JNAV_HOME'), 'cache');
  const home = os.homedir();
  if (process.platform === 'win32') return path.join(env('LOCALAPPDATA') || path.join(home, 'AppData', 'Local'), 'jnav', 'cache');
  if (process.platform === 'darwin') return path.join(home, 'Library', 'Caches', 'jnav');
  return path.join(env('XDG_CACHE_HOME') || path.join(home, '.cache'), 'jnav');
}

// Paste-ready block for the agent's instruction file (AGENTS.md, CLAUDE.md, ...). README.md and README.ru.md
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

function main() {
  const args = process.argv.slice(2);
  if (args[0] === 'mcp-config') return printMcpConfig(args.slice(1));
  if (args[0] === 'init') {
    const ctx = { launcher: __filename, instructions: AGENT_INSTRUCTIONS, userPath };
    return require('./init.js').init(args.slice(1), ctx).catch((e) => fail(`init failed: ${e.message}`));
  }
  if (!fs.existsSync(JAR)) fail(`core jar not found at ${JAR}; reinstall the package`);

  const java = findJava();
  const v = { major: java.major };
  if (args[0] === 'java') {
    const kind = `${java.ea ? ', early access' : ''}${java.full === false ? ', JRE without lib/ct.sym' : ''}`;
    process.stdout.write(`${java.exe} (Java ${java.major}${kind}, from ${java.from})\n`);
    return;
  }

  const mode = args[0] === 'mcp' ? 'mcp' : 'cli';
  let cds = null;
  if (!process.env.JNAV_NO_CDS) {
    // Class Data Sharing archive, created on first exit, makes later starts faster.
    try {
      const dir = path.join(cacheDir(), 'cds');
      fs.mkdirSync(dir, { recursive: true });
      // The archive is valid only for this exact jar file: key it by path and modification time.
      const id = crypto.createHash('sha1').update(`${JAR}|${fs.statSync(JAR).mtimeMs}|${java.exe}`).digest('hex').slice(0, 12);
      cds = path.join(dir, `jnav-${VERSION}-java${v.major}-${mode}-${id}.jsa`);
    } catch (_) {
      // run without the archive
    }
  }

  const child = spawn(java.exe, [...jvmArgs(cds), '-jar', JAR, ...args], { stdio: 'inherit', windowsHide: true });
  for (const sig of ['SIGINT', 'SIGTERM', 'SIGHUP']) {
    process.on(sig, () => {
      try { child.kill(sig); } catch (_) { /* already gone */ }
    });
  }
  child.on('error', (e) => fail(`cannot start Java: ${e.message}`));
  child.on('exit', (code, signal) => process.exit(code === null ? (signal ? 1 : 0) : code));
}

/**
 * JVM flags, with the CDS archive file (null: none), the same for the MCP server and one-shot commands. Measured on a 260-jar project: a small
 * initial heap (the default is 1/64 of RAM, while ~100 MB is live) and C1 only (requests are short; C2 compiles cost
 * memory and time without paying back) took the MCP server from ~600 MB to ~300 MB, and it answered faster. No -Xmx:
 * large classpaths must not run out of heap.
 */
function jvmArgs(cds) {
  // JVM log output goes to stdout by default, which would break the MCP protocol: only errors, to stderr.
  const jvm = ['-Xlog:disable', '-Xlog:all=error:stderr', '-XX:+UseSerialGC', '-XX:-UsePerfData', '-Xss4m',
    '-Xms32m', '-XX:TieredStopAtLevel=1'];
  if (cds) jvm.push('-XX:+AutoCreateSharedArchive', `-XX:SharedArchiveFile=${cds}`);
  return jvm;
}

if (require.main === module) main();

module.exports = { AGENT_INSTRUCTIONS, jvmArgs };
