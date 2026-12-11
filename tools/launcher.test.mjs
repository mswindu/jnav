// Tests of the JVM flags the launcher (npm/bin/jnav.js) passes; no JVM is started.
// Run: node --test tools/launcher.test.mjs (tools/build.mjs runs it).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const { jvmArgs } = require(path.join(root, 'npm', 'bin', 'jnav.js'));

test('JVM logging goes to stderr only, never to stdout (the MCP protocol)', () => {
  const args = jvmArgs(null);
  assert.ok(args.includes('-Xlog:disable'), args.join(' '));
  assert.ok(args.includes('-Xlog:all=error:stderr'), args.join(' '));
});

test('small initial heap and C1 only, no maximum heap', () => {
  // measured on a 260-jar project: the MCP server needs ~300 MB instead of ~600 MB and answers faster
  const args = jvmArgs(null);
  assert.ok(args.includes('-Xms32m'), args.join(' '));
  assert.ok(args.includes('-XX:TieredStopAtLevel=1'), args.join(' '));
  assert.ok(!args.some((a) => a.startsWith('-Xmx')), args.join(' '));
});

test('the CDS archive is used when there is one', () => {
  const args = jvmArgs('/cache/cds/jnav.jsa');
  assert.ok(args.includes('-XX:+AutoCreateSharedArchive'), args.join(' '));
  assert.ok(args.includes('-XX:SharedArchiveFile=/cache/cds/jnav.jsa'), args.join(' '));
  assert.ok(!jvmArgs(null).some((a) => a.includes('SharedArchive')));
});
