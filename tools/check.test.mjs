// Tests of npm/bin/check.js, the lookup `jnav init` makes through the agent's entry, with a fake MCP server; no JVM.
// Run: node --test tools/check.test.mjs (tools/build.mjs runs it).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const { check } = require(path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', 'npm', 'bin', 'check.js'));

/** The entry of a server that answers java_lookup with what the body of {@code answer(args)} returns. */
function server(answer, env) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'jnav-check-'));
  const script = path.join(dir, 'server.js');
  fs.writeFileSync(script, `
const answer = (args) => { ${answer} };
require('readline').createInterface({ input: process.stdin }).on('line', (l) => {
  const m = JSON.parse(l);
  if (m.id === undefined) return;
  const result = m.method === 'initialize' ? { protocolVersion: m.params.protocolVersion } : answer(m.params.arguments);
  process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id: m.id, result }) + '\\n');
});`);
  return { dir, entry: { command: process.execPath, args: [script, 'mcp'], env } };
}

const text = (js) => `return { content: [{ type: 'text', text: ${js} }] };`;
const want = (dir) => ({ dir, query: 'org.slf4j.Logger', from: 'org.slf4j:slf4j-api:2.0.9' });

test('the right answer names the query, the directory and the jar', async () => {
  const s = server(text("args.query + ' ' + args.project_dir + ' From: org.slf4j:slf4j-api:2.0.9'"));
  assert.equal(await check(s.entry, want(s.dir)), null);
  assert.equal(await check(s.entry, { dir: s.dir, query: 'java.util.List' }), null); // a JDK class: no coordinates
});

test('an error or another version is a problem', async () => {
  let s = server(text("'From: org.slf4j:slf4j-api:1.7.36'"));
  assert.match(await check(s.entry, want(s.dir)), /unexpected answer.*1\.7\.36/);
  s = server("return { isError: true, content: [{ type: 'text', text: 'org.slf4j:slf4j-api:2.0.9' }] };");
  assert.match(await check(s.entry, want(s.dir)), /unexpected answer/);
});

test('a command that does not exist, or a server that stops, gives the reason', async () => {
  const dir = os.tmpdir();
  assert.match(await check({ command: path.join(dir, 'no-such-node'), args: [] }, want(dir)), /cannot start .*no-such-node/);
  const stops = { command: process.execPath, args: ['-e', "console.error('jnav: needs Java 21+'); process.exit(2)"] };
  assert.match(await check(stops, want(dir)), /stopped with code 2: jnav: needs Java 21\+/);
});

test('a server that does not answer is stopped with the processes it started', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'jnav-check-'));
  const pidFile = path.join(dir, 'pid');
  // like the launcher: the one that does the work is a child process
  const code = `const c = require('child_process').spawn(process.execPath, ['-e', 'setInterval(() => {}, 1000)'], { stdio: 'ignore' });
require('fs').writeFileSync(${JSON.stringify(pidFile)}, String(c.pid)); setInterval(() => {}, 1000);`;
  assert.match(await check({ command: process.execPath, args: ['-e', code] }, want(dir), 2_000), /no answer after 2 s/);
  const pid = Number(fs.readFileSync(pidFile, 'utf8'));
  const alive = () => {
    try {
      process.kill(pid, 0);
      return true;
    } catch {
      return false;
    }
  };
  for (let i = 0; i < 50 && alive(); i++) await new Promise((r) => setTimeout(r, 100));
  assert.ok(!alive(), `process ${pid} is still running`);
});

test("this shell's Java variables do not reach the server, the entry's do", async () => {
  const before = { ...process.env };
  process.env.JAVA_HOME = 'shell-jdk';
  process.env.JNAV_JAVA_HOME = 'shell-jnav-jdk';
  try {
    const env = "[args.query, 'JAVA_HOME=' + process.env.JAVA_HOME, 'JNAV_JAVA_HOME=' + process.env.JNAV_JAVA_HOME].join(' ')";
    let s = server(text(env));
    assert.equal(await check(s.entry, { ...want(s.dir), from: 'JAVA_HOME=undefined JNAV_JAVA_HOME=undefined' }), null);
    s = server(text(env), { JNAV_JAVA_HOME: 'entry-jdk' });
    assert.equal(await check(s.entry, { ...want(s.dir), from: 'JNAV_JAVA_HOME=entry-jdk' }), null);
  } finally {
    for (const k of ['JAVA_HOME', 'JNAV_JAVA_HOME']) {
      if (before[k] === undefined) delete process.env[k];
      else process.env[k] = before[k];
    }
  }
});
