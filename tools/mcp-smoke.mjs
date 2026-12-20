// Smoke test of the MCP server over stdio, as an agent would use it.
// Usage: node tools/mcp-smoke.mjs [--strict] [--roots] [--expect <text>] [--launcher <jnav.js>] [--timeout <seconds>] <project dir> ["query" ...]
// Checks that stdout carries only JSON-RPC and prints each tool answer with its time.
// --strict: also fail if an answer is an error or says that results may be incomplete
// (resolve dependencies first, e.g. with `jnav status`).
// --launcher: the jnav.js to run (default: npm/bin/jnav.js of this tree; CI passes the one of the installed package).
// --roots: start the server in an empty temporary directory and tell it the project through MCP roots (roots/list),
// as clients such as Claude Code and VS Code do; fails if the server does not ask.
// --expect: fail if no answer contains this text; may be repeated.
// --timeout: fail if the whole check takes longer (default 300 s), instead of hanging until the CI job times out.
import { spawn, spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const argv = process.argv.slice(2);
const usage = (message) => {
  console.error(message);
  process.exit(2);
};
// --name value or --name=value, any number of them
const options = (name) => {
  const values = [];
  for (let i = 0; i < argv.length; ) {
    if (argv[i] === name) {
      if (argv[i + 1] === undefined) usage(`${name} needs a value`);
      values.push(argv[i + 1]);
      argv.splice(i, 2);
    } else if (argv[i].startsWith(name + '=')) {
      values.push(argv[i].slice(name.length + 1));
      argv.splice(i, 1);
    } else {
      i++;
    }
  }
  return values;
};
const option = (name, def) => options(name).at(-1) ?? def; // the last one wins
const wrapper = path.resolve(option('--launcher', path.join(here, '..', 'npm', 'bin', 'jnav.js')));
const timeoutSeconds = Number(option('--timeout', '300'));
if (!Number.isFinite(timeoutSeconds) || timeoutSeconds <= 0) usage('--timeout needs a number of seconds > 0');
const expected = new Set(options('--expect'));
const strict = argv.includes('--strict');
const roots = argv.includes('--roots');
const positional = argv.filter((a) => a !== '--strict' && a !== '--roots');
const projectDir = path.resolve(positional[0] || '.');
const queries = positional.slice(1);
if (queries.length === 0) queries.push('RestClient.Builder.baseUrl', 'NoSuchClassAnywhere');

// with --roots the server's own directory has no build: only the roots can lead it to the project
const cwd = roots ? fs.mkdtempSync(path.join(os.tmpdir(), 'jnav-smoke-')) : projectDir;
const child = spawn(process.execPath, [wrapper, 'mcp'], { cwd, stdio: ['pipe', 'pipe', 'inherit'] });
let rootsAsked = 0;
let buf = '';
const waiting = new Map();
let failures = 0;
let finished = false;

// Kills the launcher and the JVM it started. On Windows killing the launcher alone leaves the JVM running, holding
// the inherited stderr: a CI step piping into tee would then wait for its own timeout.
function killServer() {
  if (process.platform === 'win32') {
    spawnSync('taskkill', ['/T', '/F', '/PID', String(child.pid)], { stdio: 'ignore', windowsHide: true });
  } else {
    child.kill();
  }
}

const timer = setTimeout(() => {
  console.error(`TIMEOUT: no result after ${timeoutSeconds} s`);
  killServer();
  process.exit(1);
}, timeoutSeconds * 1000);
// Without this a crashed server leaves the requests pending forever. 'close', not 'exit': its last output is read.
child.on('close', (code, signal) => {
  if (finished) return;
  console.error(`SERVER EXITED EARLY: code ${code}, signal ${signal}`);
  process.exit(1);
});

child.stdout.setEncoding('utf8');
child.stdout.on('data', (chunk) => {
  buf += chunk;
  let nl;
  while ((nl = buf.indexOf('\n')) >= 0) {
    const line = buf.slice(0, nl);
    buf = buf.slice(nl + 1);
    if (!line.trim()) continue;
    let msg;
    try {
      msg = JSON.parse(line);
    } catch {
      console.error('NOT JSON ON STDOUT:', line.slice(0, 200));
      failures++;
      continue;
    }
    if (msg.method !== undefined && msg.id !== undefined) {
      // a request of the server to the client
      if (msg.method === 'roots/list' && roots) {
        rootsAsked++;
        const result = { roots: [{ uri: pathToFileURL(projectDir).href, name: path.basename(projectDir) }] };
        child.stdin.write(JSON.stringify({ jsonrpc: '2.0', id: msg.id, result }) + '\n');
        console.log(`roots/list: answered ${result.roots[0].uri}`);
      } else {
        child.stdin.write(JSON.stringify({ jsonrpc: '2.0', id: msg.id, error: { code: -32601, message: 'Method not found' } }) + '\n');
      }
      continue;
    }
    const w = waiting.get(msg.id);
    if (w) {
      waiting.delete(msg.id);
      w(msg);
    }
  }
});

let nextId = 1;
function request(method, params) {
  const id = nextId++;
  child.stdin.write(JSON.stringify({ jsonrpc: '2.0', id, method, params }) + '\n');
  return new Promise((resolve) => waiting.set(id, resolve));
}

const t0 = Date.now();
const init = await request('initialize', {
  protocolVersion: '2025-06-18',
  capabilities: roots ? { roots: { listChanged: true } } : {},
  clientInfo: { name: 'smoke', version: '1' },
});
console.log(`initialize: ${init.result?.serverInfo?.name} ${init.result?.serverInfo?.version}, protocol ${init.result?.protocolVersion} (${Date.now() - t0} ms)`);
child.stdin.write(JSON.stringify({ jsonrpc: '2.0', method: 'notifications/initialized' }) + '\n');

const tools = await request('tools/list', {});
const names = tools.result.tools.map((t) => t.name);
const descChars = tools.result.tools.reduce((n, t) => n + t.description.length + JSON.stringify(t.inputSchema).length, 0);
console.log(`tools: ${names.join(', ')} (descriptions + schemas: ${descChars} chars, ~${Math.round(descChars / 4)} tokens)`);

for (const q of queries) {
  const t = Date.now();
  const r = await request('tools/call', { name: 'java_lookup', arguments: { query: q } });
  const text = r.result?.content?.[0]?.text ?? JSON.stringify(r);
  console.log(`\n=== java_lookup("${q}") ${Date.now() - t} ms, ${text.length} chars, isError=${r.result?.isError}`);
  console.log(text.split('\n').slice(0, 12).join('\n'));
  for (const e of expected) if (text.includes(e)) expected.delete(e);
  if (strict && (r.result?.isError !== false || /results may be incomplete/i.test(text))) {
    console.error(`STRICT: unexpected answer for "${q}"`);
    failures++;
  }
}

for (const e of expected) {
  console.error(`EXPECTED: no answer contains "${e}"`);
  failures++;
}

if (roots && rootsAsked === 0) {
  console.error('ROOTS: the server did not ask for roots/list');
  failures++;
}

const ping = await request('ping', {});
console.log(`\nping: ${JSON.stringify(ping.result)}`);
finished = true;
child.stdin.end();
child.on('close', (code) => {
  clearTimeout(timer);
  if (roots) fs.rmdirSync(cwd); // empty: the server writes nothing there
  console.log(`server exited with ${code}; failures: ${failures}`);
  process.exit(failures === 0 && code === 0 ? 0 : 1);
});
