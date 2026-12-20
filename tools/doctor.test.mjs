// Tests of `jnav doctor` (npm/bin/doctor.js), see tools/sandbox.mjs.
// Run: node --test tools/doctor.test.mjs (tools/build.mjs runs it).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import { JAVA, launcher, npx, read, run, sandbox, write } from './sandbox.mjs';

const doctor = (sb, args = [], fakes = {}, env = {}) => run('doctor', sb, args, { fakes, env });
const build = (root, more) => ({ root, tool: 'Maven', trusted: true, list: 'ready', ...more });
const probe = (dir, ...builds) => [{ dir, trusted: false, builds }, { broadTrust: [] }];

/** The line with the problem and the one with its fix. */
function problem(r, text) {
  const lines = r.out.split('\n');
  const i = lines.findIndex((l) => l.includes('PROBLEM') && l.includes(text));
  assert.ok(i >= 0, `no problem with "${text}" in:\n${r.out}`);
  return `${lines[i]}\n${lines[i + 1]}`;
}

test('a working setup has no problems; nothing is written and no build is run', () => {
  const sb = sandbox();
  fs.mkdirSync(sb.file('.codex'));
  assert.equal(run('init', sb, ['--yes']).code, 0);
  const before = read(sb.file('.codex', 'config.toml'));
  const r = doctor(sb, [], { probe: probe(sb.project, build(sb.project)) });
  assert.equal(r.code, 0, r.out);
  assert.match(r.out, /No problems found/);
  assert.match(r.out, /dependencies resolved/);
  assert.equal(read(sb.file('.codex', 'config.toml')), before);
  assert.deepEqual(r.calls.map((c) => (c.core ? c.core[0] : 'check')), ['init-probe', 'check']);
  // not in the project: the server would start resolving its builds
  assert.notEqual(r.calls[1].check.want.dir, sb.project);
});

test('no agent with jnav is a problem; with one set up, the others may be without it on purpose', () => {
  const sb = sandbox();
  for (const d of ['.codex', '.cursor']) fs.mkdirSync(sb.file(d));
  let r = doctor(sb);
  assert.match(problem(r, 'config.toml'), /Codex: .*add the jnav MCP server\n\s+Fix: jnav init/);
  problem(r, 'mcp.json');
  assert.equal(run('init', sb, ['--yes', '--agent', 'cursor']).code, 0);
  r = doctor(sb);
  assert.equal(r.code, 0, r.out);
  assert.match(r.out, /- +Codex: without jnav; to set it up: jnav init --agent codex/);
  assert.deepEqual(fs.readdirSync(sb.file('.codex')), []);
});

test('an entry that points nowhere is a problem jnav init fixes', () => {
  const sb = sandbox();
  write(sb.file('.qwen', 'settings.json'), JSON.stringify({ mcpServers: { jnav: { command: '/old/node', args: [launcher, 'mcp'] } } }));
  const r = doctor(sb);
  assert.equal(r.code, 1, r.out);
  assert.match(problem(r, 'settings.json'), /it started \/old\/node \(missing\)\)\n\s+Fix: jnav init/);
  assert.match(problem(r, 'QWEN.md'), /instruction block/);
  assert.match(r.out, /2 problem\(s\) found/);
});

test('a pinned directory is named, and a problem only when it does not exist', () => {
  const sb = sandbox();
  fs.mkdirSync(sb.file('.cursor'));
  const pinned = sb.file('work');
  fs.mkdirSync(pinned);
  assert.equal(run('init', sb, ['--yes', '--pin', pinned]).code, 0);
  let r = doctor(sb);
  assert.equal(r.code, 0, r.out);
  assert.ok(r.out.includes(`pinned to ${pinned}`), r.out);
  fs.rmdirSync(pinned);
  r = doctor(sb);
  assert.equal(r.code, 1, r.out);
  assert.match(problem(r, 'does not exist'), /Fix: jnav init/);
});

test('builds: not allowed, not resolved, resolved with gaps', () => {
  const sb = sandbox();
  const r = doctor(sb, [], { probe: probe(sb.project, build('/a', { trusted: false, list: undefined }), build('/b', { list: undefined }),
    build('/c', { list: 'gaps' }), build('/d', { trusted: false })) });
  assert.equal(r.code, 1, r.out);
  assert.match(problem(r, '/a'), /may not run it\n\s+Fix: jnav init "\/a"/);
  assert.match(problem(r, '/b'), /not resolved yet, or that failed\n\s+Fix: jnav init "\/b"/);
  assert.match(problem(r, '/c'), /some dependencies were not resolved/);
  assert.match(r.out, /ok +Maven build \/d: dependencies resolved; jnav may not run it/); // a git worktree
  assert.match(r.out, /3 problem\(s\)/);
});

test('a jar that the build names but that does not exist is mentioned, not a problem', () => {
  const sb = sandbox();
  const r = doctor(sb, [], { probe: probe(sb.project, build('/a', { missingJars: ['libs/gone.jar'] }), build('/b', { missingJars: [] })) });
  assert.match(r.out, /ok +Maven build \/a: dependencies resolved; jars it names do not exist \(yet\): libs\/gone\.jar\n/);
  assert.match(r.out, /ok +Maven build \/b: dependencies resolved\n/);
});

test('a trusted directory that covers everything is a problem', () => {
  const sb = sandbox();
  const r = doctor(sb, [], { probe: [{ dir: sb.project, builds: [] }, { broadTrust: [{ path: '/home/me', reason: 'it is your home directory' }] }] });
  assert.match(problem(r, '/home/me'), /Fix: jnav untrust "\/home\/me"/);
});

test('without Java the agents are still checked, the rest cannot be', () => {
  const sb = sandbox();
  fs.mkdirSync(sb.file('.codex'));
  const r = doctor(sb, [], { java: { error: 'needs Java 21+, found: none' } });
  assert.equal(r.code, 1, r.out);
  problem(r, 'needs Java 21+');
  problem(r, 'config.toml');
  assert.deepEqual(r.calls, []);
});

test('a server that does not start is a problem with the reason', () => {
  const sb = sandbox();
  const r = doctor(sb, [], { problem: 'the server stopped with code 2' });
  assert.equal(r.code, 1, r.out);
  assert.match(problem(r, 'as an agent starts it'), /the server stopped with code 2/);
});

test('a Java known only from this shell has to be in the entries', () => {
  const sb = sandbox();
  fs.mkdirSync(sb.file('.cursor'));
  assert.equal(run('init', sb, ['--yes']).code, 0);
  const r = doctor(sb, [], { java: { ...JAVA, from: 'JAVA_HOME', standard: false } });
  assert.match(problem(r, 'mcp.json'), /it did not say where Java is/);
});

test('the directory can be given; bad arguments exit with 2', () => {
  const sb = sandbox();
  const other = sb.file('other');
  fs.mkdirSync(other);
  const r = doctor(sb, [other], { probe: probe(other) });
  assert.deepEqual(r.calls[0].core, ['init-probe', other]);
  assert.equal(doctor(sb, ['--what']).code, 2);
  assert.equal(doctor(sb, [sb.file('nowhere')]).code, 2);
});

test('an agent jnav cannot be registered with counts as one without it', () => {
  const sb = sandbox();
  for (const d of ['.claude', '.codex']) fs.mkdirSync(sb.file(d)); // and no claude command
  let r = doctor(sb);
  problem(r, 'claude command is not on PATH');
  problem(r, 'config.toml'); // Claude Code has no jnav either, so Codex is not left out on purpose
  assert.equal(run('init', sb, ['--yes', '--agent', 'codex']).code, 0);
  r = doctor(sb);
  assert.equal(r.code, 0, r.out);
  assert.match(r.out, /- +Claude Code: without jnav/);
});

test('an entry added by hand to a file jnav cannot read is not a problem', () => {
  const sb = sandbox();
  write(sb.file('.cursor', 'mcp.json'), `{ // mine\n "mcpServers": { "jnav": { "command": "node", "args": [${JSON.stringify(launcher)}, "mcp"] } } }`);
  let r = doctor(sb);
  assert.equal(r.code, 0, r.out);
  assert.match(r.out, /ok +Cursor: .*cannot be checked/);
  write(sb.file('.cursor', 'mcp.json'), '{ // mine\n "mcpServers": { "jnav": { "command": "node", "args": ["/old/jnav.js", "mcp"] } } }');
  r = doctor(sb);
  assert.equal(r.code, 1, r.out);
  problem(r, 'mcp.json');
});

test('advice that works: a bad JNAV_JAVA_HOME, a drive, a build in the home directory', () => {
  const sb = sandbox();
  let r = doctor(sb, [], { java: { error: 'JNAV_JAVA_HOME=/gone has no bin/java' } }, { JNAV_JAVA_HOME: '/gone' });
  assert.match(problem(r, '/gone'), /Fix: correct or unset JNAV_JAVA_HOME/);
  r = doctor(sb, [], { probe: [{ dir: sb.project, builds: [build('/home/me', { trusted: false, list: undefined, tooBroad: 'it is your home directory' })] },
    { broadTrust: [{ path: 'C:\\', reason: 'it is the root of a drive' }] }] });
  assert.match(problem(r, '/home/me'), /Fix: remove its build files.*jnav trust "\/home\/me" --force/);
  assert.match(problem(r, 'root of a drive'), /Fix: jnav untrust "C:\/"/);
});

/** Doctor run by npx, with an installed jnav of this version. */
function throughNpx(sb, globalVersion) {
  const n = npx(sb, globalVersion);
  return doctor(sb, [], n.fakes, n.env);
}

test('through npx the installed jnav answers, unless it is older', () => {
  const sb = sandbox();
  let r = throughNpx(sb, '99.0.0');
  assert.ok(r.out.includes(`INSTALLED ${JSON.stringify(['doctor', sb.project])}`), r.out);
  r = throughNpx(sb, '0.0.1'); // it may not know this command
  assert.equal(r.code, 1, r.out);
  assert.match(r.out, /The installed jnav is 0\.0\.1.*npm install -g/);
  const none = sandbox();
  assert.match(throughNpx(none, null).out, /not installed/);
});
