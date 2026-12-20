// Tests of the launcher (npm/bin/jnav.js): the JVM flags it passes and which Java it takes; no JVM is started.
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
const { jvmArgs, findJava } = require(path.join(root, 'npm', 'bin', 'jnav.js'));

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
