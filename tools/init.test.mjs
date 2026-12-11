// Tests of `jnav init` (npm/bin/init.js): each runs the launcher with a fake home directory and a fake `claude`.
// Run: node --test tools/init.test.mjs (tools/build.mjs runs it).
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
const WIN = process.platform === 'win32';

function sandbox() {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), 'jnav-init-'));
  const bin = path.join(home, 'fake-bin');
  fs.mkdirSync(bin);
  return { home, bin, file: (...p) => path.join(home, ...p) };
}

function write(f, text) {
  fs.mkdirSync(path.dirname(f), { recursive: true });
  fs.writeFileSync(f, text);
}

const read = (f) => fs.readFileSync(f, 'utf8');

/** Runs `jnav init <args>` with stdin that is not a terminal. */
function init(sb, args, extraEnv = {}) {
  const env = {};
  for (const [k, v] of Object.entries(process.env)) {
    if (!/^(path|home|userprofile|codex_home|claude_config_dir|jnav_project_dir)$/i.test(k)) env[k] = v;
  }
  env.HOME = sb.home;
  env.USERPROFILE = sb.home;
  env.PATH = [sb.bin, path.dirname(process.execPath)].join(path.delimiter);
  Object.assign(env, extraEnv);
  const r = spawnSync(process.execPath, [launcher, 'init', ...args], { env, encoding: 'utf8', input: '' });
  return { code: r.status, out: (r.stdout || '') + (r.stderr || '') };
}

/**
 * A fake `claude` CLI: a node script that logs its argv as JSON, one call per line; `mcp add` fails if {@code addFails}.
 * On Windows it is reached through a claude.cmd, as npm installs it.
 */
function fakeClaude(sb, addFails = false, registered = false) {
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

const quotedNode = JSON.stringify(process.execPath);
const quotedLauncher = JSON.stringify(launcher);

test('dry run shows the plan and writes nothing', () => {
  const sb = sandbox();
  for (const d of ['.codex', '.gemini', '.claude']) fs.mkdirSync(sb.file(d));
  const r = init(sb, ['--dry-run']);
  assert.equal(r.code, 0, r.out);
  assert.match(r.out, /config\.toml/);
  assert.match(r.out, /settings\.json/);
  assert.match(r.out, /CLAUDE\.md/);
  assert.deepEqual(fs.readdirSync(sb.file('.codex')), []);
  assert.deepEqual(fs.readdirSync(sb.file('.gemini')), []);
  assert.deepEqual(fs.readdirSync(sb.file('.claude')), []);
});

test('--yes adds jnav and keeps everything else; a second run changes nothing', () => {
  const sb = sandbox();
  write(sb.file('.codex', 'config.toml'), 'model = "o4"\n\n[mcp_servers.other]\ncommand = "x"\n');
  write(sb.file('.gemini', 'settings.json'), JSON.stringify({ theme: 'dark', mcpServers: { other: { command: 'y' } } }, null, 2));
  write(sb.file('.codex', 'AGENTS.md'), '# My rules\n\nBe brief.\n');
  const r = init(sb, ['--yes']);
  assert.equal(r.code, 0, r.out);

  const toml = read(sb.file('.codex', 'config.toml'));
  assert.match(toml, /model = "o4"/);
  assert.match(toml, /\[mcp_servers\.other\]\ncommand = "x"/);
  assert.ok(toml.includes('[mcp_servers.jnav]'), toml);
  assert.ok(toml.includes(`command = ${quotedNode}`), toml);
  assert.ok(toml.includes(quotedLauncher), toml);

  const json = JSON.parse(read(sb.file('.gemini', 'settings.json')));
  assert.equal(json.theme, 'dark');
  assert.deepEqual(json.mcpServers.other, { command: 'y' });
  assert.deepEqual(json.mcpServers.jnav, { command: process.execPath, args: [launcher, 'mcp'] });

  const agents = read(sb.file('.codex', 'AGENTS.md'));
  assert.match(agents, /^# My rules\n\nBe brief\.\n/);
  assert.match(agents, /<!-- jnav:begin[^\n]*-->\n## Java libraries\n[\s\S]*java_lookup[\s\S]*<!-- jnav:end -->/);
  assert.match(read(sb.file('.gemini', 'GEMINI.md')), /java_explain_error/);

  const before = ['.codex/config.toml', '.codex/AGENTS.md', '.gemini/settings.json', '.gemini/GEMINI.md'].map((f) => read(sb.file(f)));
  const again = init(sb, ['--yes']);
  assert.equal(again.code, 0, again.out);
  const after = ['.codex/config.toml', '.codex/AGENTS.md', '.gemini/settings.json', '.gemini/GEMINI.md'].map((f) => read(sb.file(f)));
  assert.deepEqual(after, before);
  assert.equal(after[1].split('jnav:begin').length, 2, 'one block only');
});

test('an old jnav entry with another path is replaced', () => {
  const sb = sandbox();
  write(sb.file('.codex', 'config.toml'),
    '[mcp_servers.jnav]\ncommand = "/old/node"\nargs = ["/old/jnav.js", "mcp"]\n\n[mcp_servers.jnav.env]\nX = "1"\n\n[other]\na = 1\n');
  write(sb.file('.qwen', 'settings.json'), JSON.stringify({ mcpServers: { jnav: { command: '/old/node', args: ['/old/jnav.js', 'mcp'] } } }));
  assert.equal(init(sb, ['--yes']).code, 0);
  const toml = read(sb.file('.codex', 'config.toml'));
  assert.ok(!toml.includes('/old/'), toml);
  assert.match(toml, /\[mcp_servers\.jnav\.env\]\nX = "1"/); // the user's own subtable stays
  assert.match(toml, /\[other\]\na = 1/);
  assert.equal(toml.split('[mcp_servers.jnav]').length, 2, toml);
  assert.equal(JSON.parse(read(sb.file('.qwen', 'settings.json'))).mcpServers.jnav.command, process.execPath);
});

test('--remove takes out only what jnav added', () => {
  const sb = sandbox();
  write(sb.file('.codex', 'config.toml'), 'model = "o4"\n');
  write(sb.file('.codex', 'AGENTS.md'), '# Mine\n');
  write(sb.file('.cursor', 'mcp.json'), JSON.stringify({ mcpServers: { other: { command: 'z' } } }));
  assert.equal(init(sb, ['--yes']).code, 0);
  const r = init(sb, ['--remove', '--yes']);
  assert.equal(r.code, 0, r.out);
  assert.equal(read(sb.file('.codex', 'config.toml')).trim(), 'model = "o4"');
  assert.equal(read(sb.file('.codex', 'AGENTS.md')).trim(), '# Mine');
  assert.deepEqual(JSON.parse(read(sb.file('.cursor', 'mcp.json'))), { mcpServers: { other: { command: 'z' } } });
});

test('a settings file with comments is not touched', () => {
  const sb = sandbox();
  const text = '{\n  // my theme\n  "theme": "dark"\n}\n';
  write(sb.file('.gemini', 'settings.json'), text);
  const r = init(sb, ['--yes']);
  assert.equal(r.code, 0, r.out);
  assert.equal(read(sb.file('.gemini', 'settings.json')), text);
  assert.match(r.out, /settings\.json/);
  assert.match(r.out, /mcpServers/);
});

const ADD = ['mcp', 'add', '--scope', 'user', 'jnav', '--', process.execPath, launcher, 'mcp'];
const REMOVE = ['mcp', 'remove', '--scope', 'user', 'jnav'];

test('claude: registered through the CLI, which gets each argument intact', () => {
  const sb = sandbox();
  const calls = fakeClaude(sb);
  const r = init(sb, ['--yes']);
  assert.equal(r.code, 0, r.out);
  assert.deepEqual(calls(), [ADD]);
  assert.match(read(sb.file('.claude', 'CLAUDE.md')), /java_lookup/);
});

test('claude: an existing entry is replaced, removed only after add said it exists', () => {
  const sb = sandbox();
  const calls = fakeClaude(sb, false, true);
  const r = init(sb, ['--yes']);
  assert.equal(r.code, 0, r.out);
  assert.deepEqual(calls(), [ADD, REMOVE, ADD]);
});

test('claude: a failed add is reported, the other agents are still set up, the exit code is 1', () => {
  const sb = sandbox();
  fakeClaude(sb, true);
  fs.mkdirSync(sb.file('.codex'));
  const r = init(sb, ['--yes']);
  assert.equal(r.code, 1, r.out);
  assert.match(r.out, /failed/);
  assert.ok(read(sb.file('.codex', 'config.toml')).includes('[mcp_servers.jnav]'));
});

test('without a terminal and without --yes nothing is written', () => {
  const sb = sandbox();
  fs.mkdirSync(sb.file('.codex'));
  const r = init(sb, []);
  assert.equal(r.code, 1, r.out);
  assert.deepEqual(fs.readdirSync(sb.file('.codex')), []);
  assert.match(r.out, /--yes/);
});

test('--project pins the directory in every entry', () => {
  const sb = sandbox();
  const project = fs.mkdtempSync(path.join(os.tmpdir(), 'jnav-init-project-'));
  fs.mkdirSync(sb.file('.codex'));
  fs.mkdirSync(sb.file('.cursor'));
  const calls = fakeClaude(sb, false);
  assert.equal(init(sb, ['--yes', '--project', project]).code, 0);
  assert.ok(read(sb.file('.codex', 'config.toml')).includes(`JNAV_PROJECT_DIR = ${JSON.stringify(project)}`));
  assert.equal(JSON.parse(read(sb.file('.cursor', 'mcp.json'))).mcpServers.jnav.env.JNAV_PROJECT_DIR, project);
  const add = calls().find((c) => c[1] === 'add');
  assert.deepEqual(add.slice(0, 7), ['mcp', 'add', '--scope', 'user', 'jnav', '-e', `JNAV_PROJECT_DIR=${project}`], add.join(' '));
  assert.equal(add[7], '--');
});

test('no agent found: says which are supported and points to mcp-config', () => {
  const sb = sandbox();
  const r = init(sb, ['--yes']);
  assert.equal(r.code, 0, r.out);
  assert.match(r.out, /Claude Code/);
  assert.match(r.out, /Codex/);
  assert.match(r.out, /GigaCode/);
  assert.match(r.out, /mcp-config/);
});

test('a backup is made once, before the first change', () => {
  const sb = sandbox();
  write(sb.file('.codex', 'config.toml'), 'model = "o4"\n');
  assert.equal(init(sb, ['--yes']).code, 0);
  assert.equal(read(sb.file('.codex', 'config.toml.jnav-backup')), 'model = "o4"\n');
  assert.equal(init(sb, ['--remove', '--yes']).code, 0);
  assert.equal(init(sb, ['--yes']).code, 0);
  assert.equal(read(sb.file('.codex', 'config.toml.jnav-backup')), 'model = "o4"\n');
});

test('CODEX_HOME is used instead of ~/.codex', () => {
  const sb = sandbox();
  const codexHome = sb.file('elsewhere', 'codex');
  fs.mkdirSync(codexHome, { recursive: true });
  assert.equal(init(sb, ['--yes'], { CODEX_HOME: codexHome }).code, 0);
  assert.ok(read(path.join(codexHome, 'config.toml')).includes('[mcp_servers.jnav]'));
  assert.ok(!fs.existsSync(sb.file('.codex')));
});

test('--agent sets up an agent that was not found', () => {
  const sb = sandbox();
  assert.equal(init(sb, ['--yes', '--agent', 'cursor']).code, 0);
  assert.equal(JSON.parse(read(sb.file('.cursor', 'mcp.json'))).mcpServers.jnav.command, process.execPath);
});

test('claude without the CLI: instructions are written and the command is printed', () => {
  const sb = sandbox();
  fs.mkdirSync(sb.file('.claude'));
  const r = init(sb, ['--yes']);
  assert.equal(r.code, 0, r.out);
  assert.match(read(sb.file('.claude', 'CLAUDE.md')), /java_lookup/);
  assert.match(r.out, /claude mcp add --scope user jnav/);
});

test('line endings, a BOM and an empty settings file are handled', () => {
  const sb = sandbox();
  write(sb.file('.codex', 'config.toml'), '\uFEFFmodel = "o4"\r\n[x]\r\na = 1');
  write(sb.file('.codex', 'AGENTS.md'), '# Mine\r\n');
  write(sb.file('.gemini', 'settings.json'), '');
  write(sb.file('.qwen', 'settings.json'), '\uFEFF{\r\n    "theme": "dark"\r\n}\r\n');
  assert.equal(init(sb, ['--yes']).code, 0);
  const toml = read(sb.file('.codex', 'config.toml'));
  assert.ok(toml.startsWith('\uFEFFmodel = "o4"\r\n[x]\r\na = 1\r\n\r\n[mcp_servers.jnav]\r\n'), JSON.stringify(toml));
  assert.ok(!/[^\r]\n/.test(toml), 'LF without CR');
  assert.ok(!/[^\r]\n/.test(read(sb.file('.codex', 'AGENTS.md'))));
  assert.ok(JSON.parse(read(sb.file('.gemini', 'settings.json'))).mcpServers.jnav);
  const qwen = read(sb.file('.qwen', 'settings.json'));
  assert.ok(qwen.startsWith('\uFEFF{\r\n    "theme": "dark",\r\n    "mcpServers": {'), JSON.stringify(qwen));
});

test('jnav written in another TOML form is left alone', () => {
  for (const text of [
    '[mcp_servers]\njnav = { command = "x" }\n',
    'mcp_servers.jnav.command = "x"\n',
    '[mcp_servers."jnav"]\ncommand = "x"\n',
  ]) {
    const sb = sandbox();
    write(sb.file('.codex', 'config.toml'), text);
    const r = init(sb, ['--yes']);
    assert.equal(read(sb.file('.codex', 'config.toml')), text, r.out);
    assert.match(r.out, /yourself/);
  }
});

test('a header inside a multi-line string is not a table', () => {
  const sb = sandbox();
  const text = "prompt = \'\'\'\n[mcp_servers.jnav]\nnot a table\n\'\'\'\n";
  write(sb.file('.codex', 'config.toml'), text);
  assert.equal(init(sb, ['--yes']).code, 0);
  const toml = read(sb.file('.codex', 'config.toml'));
  assert.ok(toml.startsWith(text), toml);
  assert.equal(toml.split('[mcp_servers.jnav]').length, 3, toml);
});

test('comments above the next table stay with it', () => {
  const sb = sandbox();
  write(sb.file('.codex', 'config.toml'), '[mcp_servers.jnav]\ncommand = "old"\n\n# the other server\n[mcp_servers.other]\ncommand = "y"\n');
  assert.equal(init(sb, ['--remove', '--yes']).code, 0);
  assert.equal(read(sb.file('.codex', 'config.toml')), '# the other server\n[mcp_servers.other]\ncommand = "y"\n');
});

test('file modes are kept', { skip: WIN }, () => {
  const sb = sandbox();
  write(sb.file('.codex', 'config.toml'), 'token = "secret"\n');
  fs.chmodSync(sb.file('.codex', 'config.toml'), 0o600);
  assert.equal(init(sb, ['--yes']).code, 0);
  assert.equal(fs.statSync(sb.file('.codex', 'config.toml')).mode & 0o777, 0o600);
  assert.equal(fs.statSync(sb.file('.codex', 'config.toml.jnav-backup')).mode & 0o777, 0o600);
});

test('instructions pasted by hand or a broken block are not touched', () => {
  const sb = sandbox();
  const { AGENT_INSTRUCTIONS } = require(launcher);
  const pasted = '# Mine\n\n' + AGENT_INSTRUCTIONS + '\n';
  write(sb.file('.codex', 'AGENTS.md'), pasted);
  write(sb.file('.gemini', 'GEMINI.md'), '<!-- jnav:begin -->\nhalf a block\n');
  const r = init(sb, ['--yes']);
  assert.equal(r.code, 0, r.out);
  assert.equal(read(sb.file('.codex', 'AGENTS.md')), pasted);
  assert.equal(read(sb.file('.gemini', 'GEMINI.md')), '<!-- jnav:begin -->\nhalf a block\n');
  assert.match(r.out, /already/);
  assert.match(r.out, /jnav:end/);
});

test('--remove without jnav changes nothing and makes no backup', () => {
  const sb = sandbox();
  write(sb.file('.codex', 'config.toml'), 'model = "o4"\n');
  const r = init(sb, ['--remove', '--yes']);
  assert.equal(r.code, 0, r.out);
  assert.equal(read(sb.file('.codex', 'config.toml')), 'model = "o4"\n');
  assert.ok(!fs.existsSync(sb.file('.codex', 'config.toml.jnav-backup')));
});

test('bad arguments exit with 2', () => {
  const sb = sandbox();
  assert.equal(init(sb, ['--agent', 'vim']).code, 2);
  assert.equal(init(sb, ['--what']).code, 2);
});

test('a launcher in the npx cache refuses: its path would not last', () => {
  const sb = sandbox();
  const npx = sb.file('.npm', '_npx', 'abc', 'node_modules', '@mswindu', 'jnav');
  fs.cpSync(path.join(root, 'npm', 'bin'), path.join(npx, 'bin'), { recursive: true });
  fs.copyFileSync(path.join(root, 'npm', 'package.json'), path.join(npx, 'package.json'));
  fs.mkdirSync(sb.file('.codex'));
  const env = {};
  for (const [k, v] of Object.entries(process.env)) if (!/^(home|userprofile|codex_home)$/i.test(k)) env[k] = v;
  env.HOME = sb.home;
  env.USERPROFILE = sb.home;
  const r = spawnSync(process.execPath, [path.join(npx, 'bin', 'jnav.js'), 'init', '--yes'], { env, encoding: 'utf8', input: '' });
  assert.equal(r.status, 2, r.stdout + r.stderr);
  assert.match(r.stdout + r.stderr, /npm install -g/);
  assert.deepEqual(fs.readdirSync(sb.file('.codex')), []);
});

test('CLAUDE_CONFIG_DIR is used instead of ~/.claude', () => {
  const sb = sandbox();
  const dir = sb.file('cfg', 'claude');
  fs.mkdirSync(dir, { recursive: true });
  assert.equal(init(sb, ['--yes'], { CLAUDE_CONFIG_DIR: dir }).code, 0);
  assert.match(read(path.join(dir, 'CLAUDE.md')), /java_lookup/);
  assert.ok(!fs.existsSync(sb.file('.claude')));
});

test('an array of tables after jnav stays', () => {
  const sb = sandbox();
  write(sb.file('.codex', 'config.toml'), '[mcp_servers.jnav]\ncommand = "old"\n\n[[hooks]]\nname = "a"\n');
  assert.equal(init(sb, ['--yes']).code, 0);
  assert.match(read(sb.file('.codex', 'config.toml')), /\[\[hooks\]\]\nname = "a"/);
  assert.equal(init(sb, ['--remove', '--yes']).code, 0);
  assert.equal(read(sb.file('.codex', 'config.toml')), '[[hooks]]\nname = "a"\n');
});

test('a file that cannot be read is not replaced', () => {
  const sb = sandbox();
  fs.mkdirSync(sb.file('.codex', 'config.toml'), { recursive: true }); // reading it fails, and not with "no such file"
  const r = init(sb, ['--yes']);
  assert.ok(fs.statSync(sb.file('.codex', 'config.toml')).isDirectory(), r.out);
  assert.match(r.out, /cannot be read/);
});

test('a linked settings file is written through the link', () => {
  const sb = sandbox();
  const target = sb.file('dotfiles', 'config.toml');
  write(target, 'model = "o4"\n');
  fs.mkdirSync(sb.file('.codex'));
  try {
    fs.symlinkSync(target, sb.file('.codex', 'config.toml'));
  } catch (e) {
    return; // no right to create links here (Windows without developer mode)
  }
  assert.equal(init(sb, ['--yes']).code, 0);
  assert.ok(fs.lstatSync(sb.file('.codex', 'config.toml')).isSymbolicLink());
  assert.match(read(target), /\[mcp_servers\.jnav\]/);
});

test("the user's own settings of the jnav entry are kept on a rerun", () => {
  const sb = sandbox();
  write(sb.file('.codex', 'config.toml'),
    '[mcp_servers.jnav]\ncommand = "/old/node"\nargs = [\n  "/old/jnav.js",\n  "mcp",\n]\nstartup_timeout_sec = 30\n\n[mcp_servers.jnav.env]\nJAVA_HOME = "/jdk"\n');
  write(sb.file('.cursor', 'mcp.json'), JSON.stringify({ mcpServers: { jnav: { command: '/old/node', args: ['/old/jnav.js', 'mcp'], timeout: 60, env: { JAVA_HOME: '/jdk' } } } }));
  assert.equal(init(sb, ['--yes']).code, 0);
  const toml = read(sb.file('.codex', 'config.toml'));
  assert.ok(!toml.includes('/old/'), toml);
  assert.match(toml, /startup_timeout_sec = 30/);
  assert.match(toml, /\[mcp_servers\.jnav\.env\]\nJAVA_HOME = "\/jdk"/);
  const jnav = JSON.parse(read(sb.file('.cursor', 'mcp.json'))).mcpServers.jnav;
  assert.deepEqual(jnav, { command: process.execPath, args: [launcher, 'mcp'], timeout: 60, env: { JAVA_HOME: '/jdk' } });
});

test('a quoted table name for jnav is left alone', () => {
  const sb = sandbox();
  const text = '["mcp_servers".jnav]\ncommand = "x"\n';
  write(sb.file('.codex', 'config.toml'), text);
  init(sb, ['--yes']);
  assert.equal(read(sb.file('.codex', 'config.toml')), text);
});

test('--remove leaves no comment of the jnav table behind', () => {
  const sb = sandbox();
  write(sb.file('.codex', 'config.toml'), 'a = 1\n\n[mcp_servers.jnav]\n# my note\ncommand = "x"\n# args = []\n');
  assert.equal(init(sb, ['--remove', '--yes']).code, 0);
  assert.equal(read(sb.file('.codex', 'config.toml')), 'a = 1\n');
});

test('from the npx cache, --remove and --dry-run still work', () => {
  const sb = sandbox();
  const npx = sb.file('.npm', '_npx', 'abc', 'node_modules', '@mswindu', 'jnav');
  fs.cpSync(path.join(root, 'npm', 'bin'), path.join(npx, 'bin'), { recursive: true });
  fs.copyFileSync(path.join(root, 'npm', 'package.json'), path.join(npx, 'package.json'));
  write(sb.file('.codex', 'AGENTS.md'), '# Mine\n\n<!-- jnav:begin x -->\nold\n<!-- jnav:end -->\n');
  const env = {};
  for (const [k, v] of Object.entries(process.env)) if (!/^(home|userprofile|codex_home|claude_config_dir)$/i.test(k)) env[k] = v;
  env.HOME = sb.home;
  env.USERPROFILE = sb.home;
  const r = spawnSync(process.execPath, [path.join(npx, 'bin', 'jnav.js'), 'init', '--remove', '--yes'], { env, encoding: 'utf8', input: '' });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.equal(read(sb.file('.codex', 'AGENTS.md')), '# Mine\n');
});

test('the pinned directory follows --project on a rerun, next to the user\'s own variables', () => {
  const sb = sandbox();
  const a = fs.mkdtempSync(path.join(os.tmpdir(), 'jnav-init-a-'));
  const b = fs.mkdtempSync(path.join(os.tmpdir(), 'jnav-init-b-'));
  write(sb.file('.codex', 'config.toml'), '');
  assert.equal(init(sb, ['--yes', '--project', a]).code, 0);
  assert.equal(init(sb, ['--yes', '--project', b]).code, 0);
  let toml = read(sb.file('.codex', 'config.toml'));
  assert.ok(toml.includes(`JNAV_PROJECT_DIR = ${JSON.stringify(b)}`) && !toml.includes(JSON.stringify(a)), toml);
  assert.equal(init(sb, ['--yes']).code, 0);
  toml = read(sb.file('.codex', 'config.toml'));
  assert.ok(!toml.includes('JNAV_PROJECT_DIR'), toml);

  write(sb.file('.codex', 'config.toml'), '[mcp_servers.jnav]\ncommand = "x"\nenv = { JAVA_HOME = "/jdk", JNAV_PROJECT_DIR = "/old" }\n');
  assert.equal(init(sb, ['--yes', '--project', b]).code, 0);
  toml = read(sb.file('.codex', 'config.toml'));
  assert.ok(toml.includes('JAVA_HOME = "/jdk"') && toml.includes(JSON.stringify(b)) && !toml.includes('/old'), toml);
  assert.equal(toml.split('env =').length, 2, toml);

  write(sb.file('.codex', 'config.toml'), '[mcp_servers.jnav]\ncommand = "x"\n\n[mcp_servers.jnav.env]\nJAVA_HOME = "/jdk"\n');
  assert.equal(init(sb, ['--yes', '--project', b]).code, 0);
  toml = read(sb.file('.codex', 'config.toml'));
  assert.match(toml, /\[mcp_servers\.jnav\.env\]\nJNAV_PROJECT_DIR = [^\n]+\nJAVA_HOME = "\/jdk"/);
  assert.ok(!/^env =/m.test(toml), toml);
});

test('GigaCode: settings.json and GIGACODE.md in ~/.gigacode, like the other Gemini CLI family agents', () => {
  const sb = sandbox();
  write(sb.file('.gigacode', 'settings.json'), JSON.stringify({ mcpServers: { other: { command: 'z' } } }, null, 2));
  const r = init(sb, ['--yes']);
  assert.equal(r.code, 0, r.out);
  assert.match(r.out, /GigaCode/);
  assert.match(r.out, /GIGACODE\.md is assumed/);
  const json = JSON.parse(read(sb.file('.gigacode', 'settings.json')));
  assert.deepEqual(json.mcpServers.other, { command: 'z' });
  assert.deepEqual(json.mcpServers.jnav, { command: process.execPath, args: [launcher, 'mcp'] });
  assert.match(read(sb.file('.gigacode', 'GIGACODE.md')), /java_lookup/);

  assert.equal(init(sb, ['--remove', '--yes']).code, 0);
  assert.deepEqual(JSON.parse(read(sb.file('.gigacode', 'settings.json'))), { mcpServers: { other: { command: 'z' } } });
});

test('--agent gigacode sets it up when it was not found', () => {
  const sb = sandbox();
  assert.equal(init(sb, ['--yes', '--agent', 'gigacode']).code, 0);
  assert.equal(JSON.parse(read(sb.file('.gigacode', 'settings.json'))).mcpServers.jnav.command, process.execPath);
});
