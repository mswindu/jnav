// Shared by tools/init.test.mjs and tools/doctor.test.mjs: a fake home directory, a fake `claude`, and running a command of
// the launcher with Java, the core and the check of the MCP server replaced by tools/init-harness.cjs.
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

export const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
export const launcher = path.join(root, 'npm', 'bin', 'jnav.js');
export const WIN = process.platform === 'win32';

export function sandbox() {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), 'jnav-init-'));
  const bin = path.join(home, 'fake-bin');
  fs.mkdirSync(bin);
  // the directory jnav init runs in; real: on macOS the temporary directory is a link
  const project = path.join(fs.realpathSync(home), 'project');
  fs.mkdirSync(project);
  return { home, bin, project, file: (...p) => path.join(home, ...p) };
}

export function write(f, text) {
  fs.mkdirSync(path.dirname(f), { recursive: true });
  fs.writeFileSync(f, text);
}

export const read = (f) => fs.readFileSync(f, 'utf8');

export const JAVA = { exe: '/jdk/bin/java', home: '/jdk', from: 'installed JDK', major: 25, full: true, standard: true };

/** This process's environment without the user's agents, jnav settings and signs of an agent that runs the tests. */
export function cleanEnv(sb) {
  const env = {};
  for (const [k, v] of Object.entries(process.env)) {
    if (!/^(path|home|userprofile|npm_execpath|nodefaultcurrent|codex_|claude|jnav_|gemini_cli|qwen_code|cursor_agent)/i.test(k)) env[k] = v;
  }
  return { ...env, HOME: sb.home, USERPROFILE: sb.home, JNAV_HOME: sb.file('jnav-home'),
    PATH: [sb.bin, path.dirname(process.execPath)].join(path.delimiter) };
}

/**
 * Runs `jnav <command> <args>` in the project directory, by default one without builds and without a terminal.
 * @param fakes see tools/init-harness.cjs; the calls it logs are in the result
 */
export function run(command, sb, args, { env = {}, fakes = {}, input = '' } = {}) {
  const log = sb.file('calls.log');
  fs.rmSync(log, { force: true });
  write(sb.file('fakes.json'), JSON.stringify({
    java: JAVA, probe: [{ dir: sb.project, trusted: false, builds: [] }], warm: [], warmExit: 0, terminal: false, problem: null, log, ...fakes,
  }));
  const r = spawnSync(process.execPath, [path.join(root, 'tools', 'init-harness.cjs'), command, ...args],
    { cwd: sb.project, env: { ...cleanEnv(sb), JNAV_TEST_FAKES: sb.file('fakes.json'), ...env }, encoding: 'utf8', input });
  const calls = fs.existsSync(log) ? read(log).trim().split('\n').map((l) => JSON.parse(l)) : [];
  return { code: r.status, out: (r.stdout || '') + (r.stderr || ''), calls };
}

/**
 * A fake `claude` CLI: a node script that logs its argv as JSON, one call per line; `mcp add` fails if {@code addFails}.
 * On Windows it is reached through a claude.cmd, as npm installs it.
 */
export function fakeClaude(sb, addFails = false, registered = false) {
  const log = sb.file('claude.log');
  const state = sb.file('claude-registered');
  if (registered) write(state, '');
  const script = sb.file('fake-claude.js');
  // like the real CLI: add fails while an entry with the name exists
  write(script, `const fs = require('fs'); const a = process.argv.slice(2);
fs.appendFileSync(${JSON.stringify(log)}, JSON.stringify(a) + '\\n');
const state = ${JSON.stringify(state)};
if (a[1] === 'remove') { const had = fs.existsSync(state); fs.rmSync(state, { force: true }); process.exit(had ? 0 : 1); }
if (a[1] === 'add') { if (${addFails} || fs.existsSync(state)) process.exit(1); fs.writeFileSync(state, ''); }
process.exit(0);`);
  if (WIN) {
    write(path.join(sb.bin, 'claude.cmd'), `@echo off\r\n"${process.execPath}" "${script}" %*\r\n`);
  } else {
    const f = path.join(sb.bin, 'claude');
    write(f, `#!/bin/sh\nexec '${process.execPath}' '${script}' "$@"\n`);
    fs.chmodSync(f, 0o755);
  }
  return () => (fs.existsSync(log) ? read(log).split(/\r?\n/).filter((l) => l.trim()).map((l) => JSON.parse(l)) : []);
}

/**
 * jnav in the npx cache, and an npm whose global directory holds the jnav of this version (null: none); {@code env} names
 * its npm-cli.js as npm does for the programs npx runs.
 */
export function npx(sb, globalVersion, installFails = false) {
  const global = sb.file('global');
  const log = sb.file('npm.log');
  const pkg = path.join(global, '@mswindu', 'jnav');
  const stub = `const fs = require('fs'); const path = require('path'); const a = process.argv.slice(2);
const put = (version) => { fs.mkdirSync(path.join(${JSON.stringify(pkg)}, 'bin'), { recursive: true });
  fs.writeFileSync(path.join(${JSON.stringify(pkg)}, 'package.json'), JSON.stringify({ version }));
  fs.writeFileSync(path.join(${JSON.stringify(pkg)}, 'bin', 'jnav.js'), "console.log('INSTALLED ' + JSON.stringify(process.argv.slice(2))); process.exit(7)"); };
if (a[0] === 'put') put(a[1]);
else if (a[0] === 'root') console.log(${JSON.stringify(global)});
else { fs.appendFileSync(${JSON.stringify(log)}, a.join(' ') + (process.env.npm_config_registry ? ' from ' + process.env.npm_config_registry : '') + '\\n'); if (${installFails}) process.exit(1); put(a[2].split('@').pop()); }`;
  const cli = sb.file('npm', 'bin', 'npm-cli.js');
  write(cli, stub);
  if (globalVersion) spawnSync(process.execPath, [cli, 'put', globalVersion]);
  return {
    env: { npm_execpath: cli },
    fakes: { launcher: sb.file('_npx', 'x', 'node_modules', '@mswindu', 'jnav', 'bin', 'jnav.js'), terminal: true },
    installs: () => (fs.existsSync(log) ? read(log).trim().split('\n') : []),
  };
}

/** Puts a program {@code name} into {@code dir} that only leaves the file {@code PLANTED} next to itself. */
export function plant(dir, name) {
  const mark = path.join(dir, 'PLANTED');
  if (WIN) write(path.join(dir, `${name}.cmd`), `@echo off\r\necho ran> "${mark}"\r\n`);
  else {
    write(path.join(dir, name), `#!/bin/sh\necho ran > '${mark}'\n`);
    fs.chmodSync(path.join(dir, name), 0o755);
  }
  return () => fs.existsSync(mark);
}
