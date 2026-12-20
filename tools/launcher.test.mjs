// Tests of the launcher (npm/bin/jnav.js): the JVM flags it passes, which Java it takes, what it does itself; no JVM is started.
// Run: node --test tools/launcher.test.mjs (tools/build.mjs runs it).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const launcher = path.join(root, 'npm', 'bin', 'jnav.js');
const { cacheDir, jvmArgs, findJava } = require(launcher);

test('JVM logging goes to stderr only, never to stdout (the MCP protocol)', () => {
  const args = jvmArgs(null, 25);
  assert.ok(args.includes('-Xlog:disable'), args.join(' '));
  assert.ok(args.includes('-Xlog:all=error:stderr'), args.join(' '));
});

test('small initial heap and C1 only, no maximum heap', () => {
  // measured on a 260-jar project: the MCP server needs ~300 MB instead of ~600 MB and answers faster
  const args = jvmArgs(null, 25);
  assert.ok(args.includes('-Xms32m'), args.join(' '));
  assert.ok(args.includes('-XX:TieredStopAtLevel=1'), args.join(' '));
  assert.ok(!args.some((a) => a.startsWith('-Xmx')), args.join(' '));
});

test('the heap shrinks after a collection on JDK 25 and newer only', () => {
  // on JDK 21 they cause a full collection at every growth of the heap: lookups in large classes took 60% longer
  const flags = ['-XX:MinHeapFreeRatio=10', '-XX:MaxHeapFreeRatio=25', '-XX:-ShrinkHeapInSteps'];
  assert.deepEqual(jvmArgs(null, 25).filter((a) => flags.includes(a)), flags);
  assert.deepEqual(jvmArgs(null, 27).filter((a) => flags.includes(a)), flags);
  assert.ok(!jvmArgs(null, 21).some((a) => a.includes('Heap')), jvmArgs(null, 21).join(' '));
});

test('the CDS archive is used when there is one', () => {
  const args = jvmArgs('/cache/cds/jnav.jsa', 25);
  assert.ok(args.includes('-XX:+AutoCreateSharedArchive'), args.join(' '));
  assert.ok(args.includes('-XX:SharedArchiveFile=/cache/cds/jnav.jsa'), args.join(' '));
  assert.ok(!jvmArgs(null, 25).some((a) => a.includes('SharedArchive')));
});

test('a crash report of the JVM goes to the cache, not into the project', () => {
  const report = `-XX:ErrorFile=${path.join('/cache/logs', 'hs_err_pid%p.log')}`;
  assert.ok(jvmArgs(null, 25, '/cache/logs').includes(report), jvmArgs(null, 25, '/cache/logs').join(' '));
});

// ---- which Java ----

/** Directories that look like JDKs: {name: [major, full JDK]}. */
function jdks(spec) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'jnav-jdks-'));
  const homes = {};
  for (const [name, [major, full]] of Object.entries(spec)) {
    const home = homes[name] = path.join(dir, name);
    fs.mkdirSync(path.join(home, 'bin'), { recursive: true });
    fs.mkdirSync(path.join(home, 'lib'));
    fs.writeFileSync(path.join(home, 'bin', process.platform === 'win32' ? 'java.exe' : 'java'), '');
    fs.writeFileSync(path.join(home, 'release'), `JAVA_VERSION="${major}.0.1"\n`);
    if (full) fs.writeFileSync(path.join(home, 'lib', 'ct.sym'), '');
  }
  return homes;
}

const find = (env, installed, ides = () => [], versionOf = () => ({ error: 'not run' })) =>
  findJava({ env, installed: () => installed, ides, versionOf });

test('the newest full JDK wins; one found only through the shell is not standard', () => {
  const j = jdks({ a21: [21, true], b25: [25, true], jre26: [26, false], old17: [17, true] });
  let r = find({ JAVA_HOME: j.a21 }, [j.b25, j.jre26]);
  assert.deepEqual([r.home, r.from, r.full, r.standard], [j.b25, 'installed JDK', true, true]);
  r = find({ JAVA_HOME: j.b25 }, [j.b25]); // JAVA_HOME names an installed JDK
  assert.deepEqual([r.from, r.standard], ['JAVA_HOME', true]);
  r = find({ JAVA_HOME: j.a21 }, [j.old17]);
  assert.deepEqual([r.home, r.standard], [j.a21, false]);
  r = find({ PATH: path.join(j.jre26, 'bin') }, []);
  assert.deepEqual([r.from, r.full, r.standard], ['PATH', false, false]);
});

test('no suitable Java is an answer, not the end of the process', () => {
  const j = jdks({ old17: [17, true] });
  assert.match(find({ JAVA_HOME: j.old17 }, []).error, /needs Java 21\+.*found: Java 17/);
  assert.match(find({}, []).error, /found: none[\s\S]*your project can stay on its Java version/);
  assert.match(find({ JNAV_JAVA_HOME: '/nowhere' }, []).error, /has no bin\/java/);
});

test('JNAV_JAVA_HOME wins and says whether it is a full JDK', () => {
  const j = jdks({ a21: [21, false], b25: [25, true] });
  const r = find({ JNAV_JAVA_HOME: j.a21, JAVA_HOME: j.b25 }, [j.b25], () => [], () => ({ major: 21 }));
  assert.deepEqual([r.home, r.from, r.full, r.standard], [j.a21, 'JNAV_JAVA_HOME', false, false]);
});

test("the runtime of an IDE is taken only when there is no other Java", () => {
  const j = jdks({ a21: [21, true], jbr25: [25, true], old17: [17, true] });
  assert.equal(find({}, [j.a21], () => assert.fail('not looked for')).home, j.a21);
  const r = find({ JAVA_HOME: j.old17 }, [], () => [j.jbr25]);
  assert.deepEqual([r.home, r.from, r.standard], [j.jbr25, 'IntelliJ IDEA', true]);
});

test('a java of the project is not taken from PATH', () => {
  // npx puts node_modules/.bin of the project on PATH; a relative entry means the current directory
  const { node_modules: home } = jdks({ node_modules: [99, true] });
  const java = process.platform === 'win32' ? 'java.exe' : 'java';
  for (const bin of ['.bin', 'bin']) {
    fs.mkdirSync(path.join(home, bin), { recursive: true });
    fs.writeFileSync(path.join(home, bin, java), '');
  }
  for (const entry of [path.join(home, '.bin'), 'bin']) {
    const env = { ...process.env, JNAV_JAVA_HOME: '', JAVA_HOME: '', PATH: [entry, process.env.PATH].join(path.delimiter) };
    const r = spawnSync(process.execPath, [path.join(root, 'npm', 'bin', 'jnav.js'), 'java'], { cwd: home, env, encoding: 'utf8' });
    assert.ok(!(r.stdout + r.stderr).includes('Java 99'), `${entry}: ${r.stdout}${r.stderr}`);
  }
});

// ---- the command that runs the core ----

test('the cache is where the core looks for it', () => {
  // the same table as in DirsTest of the core
  const rows = JSON.parse(fs.readFileSync(path.join(root, 'core', 'src', 'test', 'resources', 'cache-dirs.json'), 'utf8'))
    .filter((r) => r.os.includes({ win32: 'windows', darwin: 'mac' }[process.platform] ?? 'linux'));
  assert.ok(rows.length > 0);
  for (const r of rows) assert.equal(path.normalize(cacheDir(r.env, r.home)), path.normalize(r.cache), JSON.stringify(r));
});

/** A copy of the package with an empty core jar, and an environment whose cache is next to it. */
function installed() {
  // real: on macOS the temporary directory is a link, and Node gives a script its real path
  const dir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'jnav-package-')));
  fs.cpSync(path.join(root, 'npm', 'bin'), path.join(dir, 'bin'), { recursive: true });
  fs.copyFileSync(path.join(root, 'npm', 'package.json'), path.join(dir, 'package.json'));
  fs.mkdirSync(path.join(dir, 'lib'));
  const jar = path.join(dir, 'lib', 'jnav-core.jar');
  fs.writeFileSync(jar, '');
  const env = { ...process.env, JNAV_HOME: path.join(dir, 'home') };
  for (const k of ['JNAV_CACHE_DIR', 'JNAV_NO_CDS', 'JNAV_JAVA_HOME', 'JNAV_PROJECT_DIR']) delete env[k];
  const run = (args, extra = {}) => spawnSync(process.execPath, [path.join(dir, 'bin', 'jnav.js'), ...args], { env: { ...env, ...extra }, encoding: 'utf8', input: '' });
  /** coreCommand in a process of its own, as it reads the environment */
  const command = (java, args, extra = {}) => {
    const r = spawnSync(process.execPath, ['-e', `console.log(JSON.stringify(require(${JSON.stringify(path.join(dir, 'bin', 'jnav.js'))}).coreCommand(${JSON.stringify(java)}, ${JSON.stringify(args)})))`],
      { env: { ...env, ...extra }, encoding: 'utf8' });
    return r.status === 0 ? JSON.parse(r.stdout) : r;
  };
  return { dir, jar, run, command };
}

const archive = (c) => c.args.find((a) => a.startsWith('-XX:SharedArchiveFile='));

test('the core gets its arguments after the jar, crash reports and archive go to the cache', () => {
  const p = installed();
  const c = p.command({ exe: '/jdk/bin/java', major: 25 }, ['lookup', 'a b', '--all']);
  assert.equal(c.command, '/jdk/bin/java');
  assert.deepEqual(c.args.slice(-5), ['-jar', p.jar, 'lookup', 'a b', '--all']);
  assert.ok(archive(c).startsWith(`-XX:SharedArchiveFile=${path.join(p.dir, 'home', 'cache', 'cds')}`), archive(c));
  assert.ok(c.args.some((a) => a.startsWith(`-XX:ErrorFile=${path.join(p.dir, 'home', 'cache', 'logs')}`)), c.args.join(' '));
  assert.ok(fs.statSync(path.join(p.dir, 'home', 'cache', 'logs')).isDirectory());
});

test('an archive belongs to one jar, one Java and one mode; a wrong one would be used silently', () => {
  const p = installed();
  const java = { exe: '/jdk/bin/java', major: 25 };
  const first = archive(p.command(java, ['lookup']));
  assert.equal(archive(p.command(java, ['status'])), first);
  assert.notEqual(archive(p.command(java, ['mcp'])), first);
  assert.notEqual(archive(p.command({ exe: '/other/bin/java', major: 25 }, ['lookup'])), first);
  fs.utimesSync(p.jar, new Date(), new Date(Date.now() + 60_000)); // an update of the package
  assert.notEqual(archive(p.command(java, ['lookup'])), first);
  assert.equal(archive(p.command(java, ['lookup'], { JNAV_NO_CDS: '1' })), undefined);
});

test('a package without its jar says so', () => {
  const p = installed();
  fs.rmSync(p.jar);
  const r = p.command({ exe: '/jdk/bin/java', major: 25 }, ['lookup']);
  assert.equal(r.status, 2);
  assert.match(r.stderr, /core jar not found at .*reinstall the package/);
  assert.equal(r.stdout, '');
});

// ---- what the launcher does itself ----

test('trust --force is refused without a terminal: an agent must not widen what it may run', () => {
  const p = installed();
  // Java is not even looked for: with this directory that would be the error
  const r = p.run(['trust', '/', '--force'], { JNAV_JAVA_HOME: path.join(p.dir, 'no-jdk') });
  assert.equal(r.status, 2);
  assert.equal(r.stderr, 'jnav: trust --force works only in a terminal: the user has to run it\n');
});

test('a JNAV_JAVA_HOME that is no JDK ends with code 2 and nothing on stdout', () => {
  const p = installed();
  for (const args of [['lookup', 'List'], ['mcp'], ['java']]) {
    const r = p.run(args, { JNAV_JAVA_HOME: path.join(p.dir, 'no-jdk') });
    assert.deepEqual([r.status, r.stdout], [2, ''], args.join(' '));
    assert.match(r.stderr, /^jnav: JNAV_JAVA_HOME=.*no-jdk has no bin\/java/);
  }
});

test('an older Java in JNAV_JAVA_HOME is named, not replaced by another', () => {
  const j = jdks({ old17: [17, true], b25: [25, true] });
  assert.match(find({ JNAV_JAVA_HOME: j.old17 }, [j.b25], () => [], () => ({ major: 17 })).error, /needs Java 21\+, but JNAV_JAVA_HOME points to Java 17/);
  assert.match(find({ JNAV_JAVA_HOME: j.old17 }, [j.b25]).error, /could not be run: not run/);
});

test('mcp-config prints entries that a client can read', () => {
  const p = installed();
  const script = path.join(p.dir, 'bin', 'jnav.js');
  const json = (out) => JSON.parse(/^\{[\s\S]*?^\}/m.exec(out)[0]).mcpServers.jnav;
  let r = p.run(['mcp-config']);
  assert.deepEqual([r.status, r.stderr], [0, '']);
  assert.deepEqual(json(r.stdout), { command: process.execPath, args: [script, 'mcp'] });
  assert.ok(r.stdout.includes(`[mcp_servers.jnav]\ncommand = ${JSON.stringify(process.execPath)}\nargs = [${JSON.stringify(script)}, "mcp"]\n`), r.stdout);
  assert.ok(r.stdout.includes('## Java libraries'));

  r = p.run(['mcp-config', '--project', p.dir]);
  assert.equal(r.stderr, '');
  assert.deepEqual(json(r.stdout).env, { JNAV_PROJECT_DIR: p.dir });
  assert.ok(r.stdout.includes(`env = { JNAV_PROJECT_DIR = ${JSON.stringify(p.dir)} }`), r.stdout);
  assert.ok(r.stdout.includes(`-e ${JSON.stringify(`JNAV_PROJECT_DIR=${p.dir}`)}`), r.stdout);

  r = p.run(['mcp-config', '--project', path.join(p.dir, 'none')]);
  assert.match(r.stderr, /warning: not a directory: /);
  assert.deepEqual([r.status, json(r.stdout).env.JNAV_PROJECT_DIR], [0, path.join(p.dir, 'none')]);
});
