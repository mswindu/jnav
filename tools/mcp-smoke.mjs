// Smoke test of the MCP server over stdio, as an agent would use it.
// Usage: node tools/mcp-smoke.mjs [--strict] <project dir> ["query" ...]
// Checks that stdout carries only JSON-RPC and prints each tool answer with its time.
// --strict: also fail if an answer is an error or says that results may be incomplete
// (resolve dependencies first, e.g. with `jnav status`).
import { spawn } from 'node:child_process';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const wrapper = path.join(here, '..', 'npm', 'bin', 'jnav.js');
const argv = process.argv.slice(2);
const strict = argv.includes('--strict');
const positional = argv.filter((a) => a !== '--strict');
const projectDir = path.resolve(positional[0] || '.');
const queries = positional.slice(1);
if (queries.length === 0) queries.push('RestClient.Builder.baseUrl', 'NoSuchClassAnywhere');

const child = spawn(process.execPath, [wrapper, 'mcp'], { cwd: projectDir, stdio: ['pipe', 'pipe', 'inherit'] });
let buf = '';
const waiting = new Map();
let failures = 0;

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
  capabilities: {},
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
  if (strict && (r.result?.isError !== false || /results may be incomplete/i.test(text))) {
    console.error(`STRICT: unexpected answer for "${q}"`);
    failures++;
  }
}

const ping = await request('ping', {});
console.log(`\nping: ${JSON.stringify(ping.result)}`);
child.stdin.end();
child.on('exit', (code) => {
  console.log(`server exited with ${code}; failures: ${failures}`);
  process.exit(failures === 0 && code === 0 ? 0 : 1);
});
