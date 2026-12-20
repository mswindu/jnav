// Tests of `jnav init` (npm/bin/init.js, init-project.js, install.js), see tools/sandbox.mjs.
// Run: node --test tools/init.test.mjs (tools/build.mjs runs it).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { createRequire } from 'node:module';
import { JAVA, WIN, cleanEnv, fakeClaude, launcher, npx, plant, read, root, run, sandbox, write } from './sandbox.mjs';

const require = createRequire(import.meta.url);
const { line } = require('../npm/bin/progress.js');
const init = (sb, args, options) => run('init', sb, args, options);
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

test('claude does not run programs of the project', { skip: !WIN }, () => {
  // claude.cmd, as npm installs it, calls node by name, and cmd looks in the current directory first
  const sb = sandbox();
  const calls = fakeClaude(sb);
  write(path.join(sb.bin, 'claude.cmd'), `@echo off\r\nnode "${sb.file('fake-claude.js')}" %*\r\n`);
  const ran = plant(sb.project, 'node');
  const r = init(sb, ['--yes']);
  assert.ok(!ran(), r.out);
  assert.deepEqual(calls(), [ADD]);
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
  assert.equal(init(sb, ['--yes'], { env: { CODEX_HOME: codexHome } }).code, 0);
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

test('a launcher in the npx cache refuses without a terminal: its path would not last', () => {
  const sb = sandbox();
  const { env } = npx(sb, null); // an npm without a global jnav
  const cache = sb.file('.npm', '_npx', 'abc', 'node_modules', '@mswindu', 'jnav');
  fs.cpSync(path.join(root, 'npm', 'bin'), path.join(cache, 'bin'), { recursive: true });
  fs.copyFileSync(path.join(root, 'npm', 'package.json'), path.join(cache, 'package.json'));
  fs.mkdirSync(sb.file('.codex'));
  const r = spawnSync(process.execPath, [path.join(cache, 'bin', 'jnav.js'), 'init', '--yes'], { env: { ...cleanEnv(sb), ...env }, encoding: 'utf8', input: '' });
  assert.equal(r.status, 2, r.stdout + r.stderr);
  assert.match(r.stdout + r.stderr, /npm install -g/);
  assert.deepEqual(fs.readdirSync(sb.file('.codex')), []);
});

test('CLAUDE_CONFIG_DIR is used instead of ~/.claude', () => {
  const sb = sandbox();
  const dir = sb.file('cfg', 'claude');
  fs.mkdirSync(dir, { recursive: true });
  assert.equal(init(sb, ['--yes'], { env: { CLAUDE_CONFIG_DIR: dir } }).code, 0);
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
  const r = spawnSync(process.execPath, [path.join(npx, 'bin', 'jnav.js'), 'init', '--remove', '--yes'], { env: cleanEnv(sb), encoding: 'utf8', input: '' });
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

// ---- the project part ----

const buildOf = (dir, more = {}) => ({ root: dir, tool: 'Maven', trusted: false, ...more });
const event = (dir, build, status, more = {}) => ({ dir, build, root: path.join(dir, build), tool: 'Maven', status, jars: 0, sources: 0, ...more });
const DONE = { done: true };

/** Two builds in the project directory, resolved without problems. */
function twoBuilds(sb) {
  const dir = sb.project;
  const roots = [path.join(dir, 'один'), path.join(dir, 'two')];
  return {
    roots,
    probe: [{ dir, trusted: false, builds: roots.map((r) => buildOf(r)) }],
    warm: [
      ...roots.map((r) => ({ trusted: r })),
      event(dir, 'один', 'resolving'), event(dir, 'один', 'ready', { jars: 7, sources: 5 }),
      event(dir, 'two', 'resolving'), event(dir, 'two', 'ready', { jars: 2, sources: 2 }),
      { check: { dir, query: 'org.slf4j.Logger', from: 'org.slf4j:slf4j-api:2.0.9' } },
      DONE,
    ],
  };
}

const warmCall = (r) => r.calls.map((c) => c.core).find((c) => c && c[0] === 'warm');
const checkCall = (r) => r.calls.map((c) => c.check).find(Boolean);

test('yes to both questions: the agents are set up, the builds allowed and resolved, the entry checked', () => {
  const sb = sandbox();
  fs.mkdirSync(sb.file('.codex'));
  const p = twoBuilds(sb);
  const r = init(sb, [], { fakes: { ...p, terminal: true }, input: 'y\n\n' }); // both answers at once; empty is yes
  assert.equal(r.code, 0, r.out);
  assert.match(read(sb.file('.codex', 'config.toml')), /\[mcp_servers\.jnav\]/);
  assert.deepEqual(warmCall(r), ['warm', '--trust', p.roots[0], '--trust', p.roots[1], sb.project]);
  assert.match(r.out, /these 2 builds/);
  assert.match(r.out, /один {2}ready: 7 jars, 5 with sources/);
  assert.match(r.out, /org\.slf4j\.Logger in org\.slf4j:slf4j-api:2\.0\.9: OK/);
  assert.match(r.out, /\nReady\.\nRestart the agents\.\n$/);
  assert.deepEqual(checkCall(r), {
    server: { command: process.execPath, args: [launcher, 'mcp'] },
    want: { dir: sb.project, query: 'org.slf4j.Logger', from: 'org.slf4j:slf4j-api:2.0.9' },
  });
});

test('no to the builds: the agents stay set up, nothing is allowed, and that is not an error', () => {
  const sb = sandbox();
  fs.mkdirSync(sb.file('.codex'));
  const p = twoBuilds(sb);
  const warm = [event(sb.project, 'один', 'untrusted'), event(sb.project, 'two', 'untrusted'), DONE];
  const r = init(sb, [], { fakes: { ...p, warm, terminal: true }, input: 'y\nn\n' });
  assert.equal(r.code, 0, r.out);
  assert.match(read(sb.file('.codex', 'config.toml')), /\[mcp_servers\.jnav\]/);
  assert.deepEqual(warmCall(r), ['warm', sb.project]);
  assert.match(r.out, /not allowed to run Maven/);
  assert.match(r.out, /Ready except: jnav may not run один, two\. /);
});

test('no to the agents: their files are not touched, the builds are still asked about', () => {
  const sb = sandbox();
  fs.mkdirSync(sb.file('.codex'));
  const p = twoBuilds(sb);
  const r = init(sb, [], { fakes: { ...p, terminal: true }, input: 'n\ny\n' });
  assert.equal(r.code, 0, r.out);
  assert.deepEqual(fs.readdirSync(sb.file('.codex')), []);
  assert.ok(warmCall(r).includes('--trust'));
  assert.doesNotMatch(r.out, /Restart the agents/);
  assert.match(r.out, /Ready except: Codex not set up/);
});

test('an entry the user has to add by hand is not reported as ready', () => {
  const sb = sandbox();
  write(sb.file('.cursor', 'mcp.json'), '{ // mine\n}');
  fs.mkdirSync(sb.file('.codex'));
  const r = init(sb, ['--yes']);
  assert.equal(r.code, 0, r.out);
  assert.match(r.out, /Ready except: Cursor not set up/);
  assert.match(r.out, /Restart the agents/); // Codex was set up

  // the user adds what was printed
  write(sb.file('.cursor', 'mcp.json'), `{ // mine\n "mcpServers": { "jnav": { "command": "node", "args": [${JSON.stringify(launcher)}, "mcp"] } } }`);
  assert.match(init(sb, ['--yes']).out, /has an entry for this jnav that cannot be checked[\s\S]*\nReady\.\n/);
});

test('an answer that is neither yes nor no is asked again', () => {
  const sb = sandbox();
  fs.mkdirSync(sb.file('.codex'));
  const r = init(sb, [], { fakes: { ...twoBuilds(sb), terminal: true }, input: 'н\nY\nт\nyep\nNo\n' }); // y and n on a Russian keyboard
  assert.equal(r.out.split('Please answer y (yes) or n (no).').length - 1, 3, r.out);
  assert.match(read(sb.file('.codex', 'config.toml')), /\[mcp_servers\.jnav\]/);
  assert.ok(!warmCall(r).includes('--trust'));
});

test('when the input ends (Ctrl+C, Ctrl+D) nothing more happens', () => {
  const sb = sandbox();
  fs.mkdirSync(sb.file('.codex'));
  const r = init(sb, [], { fakes: { ...twoBuilds(sb), terminal: true }, input: '' });
  assert.deepEqual(fs.readdirSync(sb.file('.codex')), []);
  assert.deepEqual(r.calls, []);
});

test('agents that are up to date, or no agent at all, do not skip the project', () => {
  const sb = sandbox();
  fs.mkdirSync(sb.file('.codex'));
  assert.equal(init(sb, ['--yes']).code, 0);
  const p = twoBuilds(sb);
  let r = init(sb, [], { fakes: { ...p, terminal: true }, input: 'y\n' });
  assert.match(r.out, /Nothing to change/);
  assert.ok(warmCall(r).includes('--trust'), r.out);

  const none = sandbox();
  r = init(none, [], { fakes: { ...twoBuilds(none), terminal: true }, input: 'y\n' });
  assert.match(r.out, /No supported agent found/);
  assert.match(r.out, /Ready except: no agent has jnav yet/);
  assert.ok(warmCall(r).includes('--trust'), r.out);
});

test('builds that are allowed already are resolved without a question', () => {
  const sb = sandbox();
  const p = twoBuilds(sb);
  p.probe[0].builds.forEach((b) => { b.trusted = true; });
  const r = init(sb, [], { fakes: { ...p, terminal: true }, input: '' });
  assert.equal(r.code, 0, r.out);
  assert.deepEqual(warmCall(r), ['warm', sb.project]);
  assert.match(r.out, /\(allowed\)/);
});

test('a directory without builds: no question, the check uses a JDK class', () => {
  const sb = sandbox();
  const r = init(sb, ['--yes']);
  assert.equal(r.code, 0, r.out);
  assert.equal(warmCall(r), undefined);
  assert.match(r.out, /no Gradle or Maven build in/);
  const { dir, query } = checkCall(r).want;
  assert.equal(query, 'java.util.List');
  // an empty directory of its own: jnav init in the home directory must not make the server search all of it
  assert.ok(dir !== sb.project && !fs.existsSync(dir), dir);
});

test('--trust-folder in a module allows the build the module belongs to', () => {
  const sb = sandbox();
  const module = path.join(sb.project, 'module-a');
  fs.mkdirSync(module);
  const probe = [{ dir: module, trusted: true, builds: [buildOf(sb.project)] }];
  const r = init(sb, ['--trust', module, '--trust-folder'], { fakes: { probe, warm: [DONE] } });
  assert.deepEqual(warmCall(r), ['warm', '--trust', sb.project, module]);
});

test('the home directory is not offered as a whole: a project in it is suggested', () => {
  const sb = sandbox();
  const shop = path.join(sb.home, 'shop');
  const probe = [{ dir: sb.home, trusted: false, tooBroad: 'it is your home directory', builds: [buildOf(shop)] }];
  for (const args of [[], ['--trust-folder']]) {
    const r = init(sb, ['--yes', ...args], { fakes: { probe, terminal: true }, input: 'y\ny\n' });
    assert.equal(warmCall(r), undefined, r.out);
    assert.ok(r.out.includes(`jnav init "${shop}"`), r.out);
    assert.equal(r.code, args.length, r.out); // asked for explicitly and refused: an error
  }
});

test('without a terminal only --trust allows builds; --yes alone says what the user has to run', () => {
  const sb = sandbox();
  fs.mkdirSync(sb.file('.codex'));
  const p = twoBuilds(sb);
  let r = init(sb, ['--yes'], { fakes: p });
  assert.equal(r.code, 0, r.out); // scripts that ran it before must not break
  assert.deepEqual(warmCall(r), ['warm', sb.project]);
  assert.ok(r.out.includes(`jnav init "${sb.project}"`), r.out);

  r = init(sb, ['--yes', '--trust', sb.project], { fakes: p });
  assert.deepEqual(warmCall(r), ['warm', '--trust', p.roots[0], '--trust', p.roots[1], sb.project]);

  r = init(sb, ['--yes', '--trust', sb.project, '--trust-folder'], { fakes: p });
  assert.deepEqual(warmCall(r), ['warm', '--trust', sb.project, sb.project]);

  assert.equal(init(sb, ['--yes', '--trust']).code, 2);
  assert.equal(init(sb, ['--trust', '--yes']).code, 2);
});

test('--trust without --yes allows the builds and leaves the agents alone', () => {
  const sb = sandbox();
  fs.mkdirSync(sb.file('.codex'));
  const r = init(sb, ['--trust', sb.project], { fakes: twoBuilds(sb) });
  assert.equal(r.code, 1, r.out); // the agents were not set up
  assert.deepEqual(fs.readdirSync(sb.file('.codex')), []);
  assert.ok(warmCall(r).includes('--trust'));
});

test('a terminal of an agent has no user to answer', () => {
  const sb = sandbox();
  fs.mkdirSync(sb.file('.codex'));
  const r = init(sb, [], { fakes: { ...twoBuilds(sb), terminal: true }, input: '\n\n', env: { CLAUDECODE: '1' } });
  assert.equal(r.code, 1, r.out);
  assert.deepEqual(fs.readdirSync(sb.file('.codex')), []);
  assert.equal(warmCall(r), undefined);
});

test('--dry-run looks at the builds but allows and resolves nothing', () => {
  const sb = sandbox();
  const r = init(sb, ['--dry-run'], { fakes: { ...twoBuilds(sb), terminal: true } });
  assert.equal(r.code, 0, r.out);
  assert.deepEqual(r.calls.map((c) => c.core && c.core[0]), ['init-probe']);
  assert.match(r.out, /Dry run/);
});

test('a build that fails is named with its reason, the exit code is 1; gaps are not a failure', () => {
  const sb = sandbox();
  const p = twoBuilds(sb);
  const check = { check: { dir: sb.project, query: 'java.util.List' } };
  let r = init(sb, ['--yes'], { fakes: { ...p, warm: [event(sb.project, 'one', 'ready'),
    event(sb.project, 'two', 'failed', { message: 'Maven failed: no route to repo.corp. Ask the user to run x, or ask the user to run y' }), check, DONE] } });
  assert.equal(r.code, 1, r.out);
  assert.match(r.out, /two {2}FAILED: Maven failed: no route to repo\.corp\. Run x, or run y/);
  assert.match(r.out, /Ready except: two failed/);

  r = init(sb, ['--yes'], { fakes: { ...p, warm: [event(sb.project, 'two', 'incomplete', { jars: 3, message: '1 configuration(s) not resolved' }), check, DONE] } });
  assert.equal(r.code, 0, r.out);
  assert.match(r.out, /ready with gaps: 3 jars.*1 configuration/);
});

test('the advice that many builds share is printed once', () => {
  const sb = sandbox();
  const p = twoBuilds(sb);
  const failed = (build, what) => {
    const e = event(sb.project, build, 'failed', { message: 'Maven failed' });
    return { ...e, advice: `${what}. Ask the user to set X, or to run: jnav maven "${e.root}" --settings <path>` };
  };
  const r = init(sb, ['--yes'], { fakes: { ...p, warm: [failed('один', 'no access'), failed('two', 'no access'), failed('three', 'bad certificate'), DONE] } });
  assert.equal(r.out.split('no access').length, 2, r.out);
  assert.ok(r.out.includes(`один  FAILED: Maven failed\n    no access. Set X, or run: jnav maven "${path.join(sb.project, 'один')}" --settings <path>\n`), r.out);
  assert.ok(r.out.includes(`two  FAILED: Maven failed\n    The same as for один; its directory is "${path.join(sb.project, 'two')}".\n`), r.out);
  assert.match(r.out, /bad certificate/);
  assert.match(r.out, /jnav status` shows what the build tool said/);
});

test('a terminal gets a status line with the number of builds, other output does not', () => {
  const sb = sandbox();
  const p = twoBuilds(sb);
  let r = init(sb, ['--yes', '--trust', sb.project], { fakes: { ...p, terminal: true } });
  assert.match(r.out, /\[\.{20}\] 0\/2 {2}0:0\d {2}один: Maven is running, 0:0\d/);
  assert.match(r.out, /\[#{10}\.{10}\] 1\/2/);
  assert.match(r.out, /\[#{20}\] 2\/2/);
  assert.doesNotMatch(r.out, /resolving with/);
  assert.match(r.out, /\r\x1b\[KCheck: /, 'the status line is erased at the end');
  r = init(sb, ['--yes', '--trust', sb.project], { fakes: p });
  assert.match(r.out, /один {2}resolving with Maven\.\.\./);
  assert.doesNotMatch(r.out, /\x1b|0\/2/);
});

test('the status line shows hours, and is cut to the width of the terminal', () => {
  assert.equal(line({ done: 3, total: 12, running: { name: 'billing', tool: 'Maven', ms: 62_000 }, ms: 3_725_000 }, 80),
    '[#####...............] 3/12  1:02:05  billing: Maven is running, 1:02');
  assert.equal(line({ done: 0, total: 0, running: null, ms: 0 }, 80), '[....................] 0/0  0:00  working...');
  assert.equal(line({ done: 3, total: 12, running: null, ms: 0 }, 30).length, 29);
  const wide = line({ done: 0, total: 1, running: { name: '支付'.repeat(20), tool: 'Maven', ms: 0 }, ms: 0 }, 50);
  assert.ok(wide.length + (wide.match(/[支付]/g) || []).length < 50, wide);
});

test('a core that stops before it is done is an error', () => {
  const sb = sandbox();
  const r = init(sb, ['--yes'], { fakes: { ...twoBuilds(sb), warm: [event(sb.project, 'two', 'resolving')], warmExit: 1 } });
  assert.equal(r.code, 1, r.out);
  assert.match(r.out, /stopped while resolving \(exit code 1\)/);
  assert.match(r.out, /Ready except: the dependencies were not resolved completely/);
});

test('an agent that could not start jnav is an error with the reason', () => {
  const sb = sandbox();
  fakeClaude(sb);
  let r = init(sb, ['--yes'], { fakes: { problem: 'cannot start /old/node' } });
  assert.equal(r.code, 1, r.out);
  assert.match(r.out, /jnav does not work: cannot start \/old\/node/);
  assert.doesNotMatch(r.out, /\nReady/);

  r = init(sb, ['--yes']);
  assert.match(r.out, /\/mcp in Claude Code/);
});

test('several directories go to the core together', () => {
  const sb = sandbox();
  const dirs = ['a', 'b'].map((n) => sb.file(n));
  dirs.forEach((d) => fs.mkdirSync(d));
  const probe = dirs.map((dir) => ({ dir, trusted: false, builds: [buildOf(dir)] }));
  const r = init(sb, dirs, { fakes: { probe, warm: [DONE], terminal: true }, input: 'y\n' });
  assert.deepEqual(r.calls[0].core, ['init-probe', ...dirs]);
  assert.deepEqual(warmCall(r), ['warm', '--trust', dirs[0], '--trust', dirs[1], ...dirs]);
  assert.equal(init(sb, [sb.file('no-such-dir')]).code, 2);
});

// ---- Java ----

test('without a suitable Java nothing is registered', () => {
  const sb = sandbox();
  fs.mkdirSync(sb.file('.codex'));
  const r = init(sb, ['--yes'], { fakes: { java: { error: 'needs Java 21+, found: Java 17' } } });
  assert.equal(r.code, 2, r.out);
  assert.match(r.out, /needs Java 21\+, found: Java 17/);
  assert.deepEqual(fs.readdirSync(sb.file('.codex')), []);
});

/** A directory that looks like a JDK of this release. */
function fakeJdk(sb, name, major = 21) {
  write(sb.file(name, 'bin', WIN ? 'java.exe' : 'java'), '');
  write(sb.file(name, 'release'), `JAVA_VERSION="${major}.0.1"\n`);
  return sb.file(name);
}

test('a Java known only from this shell goes into the entries', () => {
  const sb = sandbox();
  for (const d of ['.codex', '.cursor']) fs.mkdirSync(sb.file(d));
  const calls = fakeClaude(sb);
  const home = fakeJdk(sb, 'my-jdk');
  const r = init(sb, ['--yes'], { fakes: { java: { ...JAVA, home, from: 'JAVA_HOME', standard: false } } });
  assert.equal(r.code, 0, r.out);
  assert.ok(read(sb.file('.codex', 'config.toml')).includes(`env = { JNAV_JAVA_HOME = ${JSON.stringify(home)} }`));
  assert.deepEqual(JSON.parse(read(sb.file('.cursor', 'mcp.json'))).mcpServers.jnav.env, { JNAV_JAVA_HOME: home });
  assert.ok(calls()[0].includes(`JNAV_JAVA_HOME=${home}`), JSON.stringify(calls()));
  assert.deepEqual(checkCall(r).server.env, { JNAV_JAVA_HOME: home });
});

test("the user's JNAV_JAVA_HOME in an entry stays while it works", () => {
  for (const [value, from, expected] of [
    ['mine', 'JAVA_HOME', 'mine'], // works: kept, and not written twice
    ['gone', 'JAVA_HOME', 'shell'], // no JDK there any more
    ['old', 'JAVA_HOME', 'shell'], // Java 17
    ['mine', 'JNAV_JAVA_HOME', 'shell'], // this shell names another one on purpose
    ['gone', null, undefined], // not needed any more: Java is in a standard place
  ]) {
    const sb = sandbox();
    fakeJdk(sb, 'mine');
    fakeJdk(sb, 'old', 17);
    const shell = fakeJdk(sb, 'shell');
    const home = sb.file(value);
    write(sb.file('.codex', 'config.toml'), `[mcp_servers.jnav]\ncommand = "x"\nenv = { A = "1", JNAV_JAVA_HOME = ${JSON.stringify(home)} }\n`);
    write(sb.file('.qwen', 'settings.json'), JSON.stringify({ mcpServers: { jnav: { command: 'x', env: { A: '1', JNAV_JAVA_HOME: home } } } }));
    const java = from ? { ...JAVA, home: shell, from, standard: false } : JAVA;
    const r = init(sb, ['--yes'], { fakes: { java } });
    assert.equal(r.code, 0, r.out);
    const toml = read(sb.file('.codex', 'config.toml'));
    const json = JSON.parse(read(sb.file('.qwen', 'settings.json'))).mcpServers.jnav.env;
    assert.equal(json.JNAV_JAVA_HOME, expected && sb.file(expected), `${value} ${from}`);
    assert.equal(json.A, '1');
    assert.equal(toml.split('JNAV_JAVA_HOME').length - 1, expected ? 1 : 0, toml);
    if (expected) assert.ok(toml.includes(JSON.stringify(sb.file(expected))), toml);
    assert.ok(toml.includes('A = "1"') && toml.split('env =').length === 2, toml);
  }
});

// ---- what the user is told about an old entry ----

test('an old entry that points nowhere or pinned a directory is explained', () => {
  const sb = sandbox();
  write(sb.file('.codex', 'config.toml'), '[mcp_servers.jnav]\ncommand = "/old/node"\nargs = [\n  "/old/jnav.js",\n  "mcp",\n]\nenv = { JNAV_PROJECT_DIR = "/old/project" }\n');
  write(sb.file('.cursor', 'mcp.json'), JSON.stringify({ mcpServers: { jnav: { command: process.execPath, args: ['/old/jnav.js', 'mcp'] } } }));
  const r = init(sb, ['--yes']);
  const line = (file) => r.out.split('\n').find((l) => l.includes(file));
  assert.match(line('config.toml'), /it started \/old\/node \(missing\); it ran \/old\/jnav\.js \(missing\); no longer pinned to \/old\/project/);
  assert.match(line('mcp.json'), /\(it ran \/old\/jnav\.js \(missing\)\)/);
  assert.doesNotMatch(init(sb, ['--yes']).out, /missing|pinned/);
});

test('--pin is --project; the pinned directory is also the one to prepare', () => {
  const sb = sandbox();
  fs.mkdirSync(sb.file('.cursor'));
  const pinned = sb.file('work');
  fs.mkdirSync(pinned);
  for (const flag of ['--pin', '--project']) {
    const r = init(sb, ['--yes', flag, pinned]);
    assert.equal(r.code, 0, r.out);
    assert.equal(JSON.parse(read(sb.file('.cursor', 'mcp.json'))).mcpServers.jnav.env.JNAV_PROJECT_DIR, pinned);
    assert.deepEqual(r.calls[0].core, ['init-probe', pinned]);
  }
});

test('--remove needs no Java and does not ask about the project', () => {
  const sb = sandbox();
  fs.mkdirSync(sb.file('.codex'));
  assert.equal(init(sb, ['--yes']).code, 0);
  const r = init(sb, ['--remove', '--yes'], { fakes: { java: null } });
  assert.equal(r.code, 0, r.out);
  assert.deepEqual(r.calls, []);
  assert.equal(init(sb, ['--remove', sb.project]).code, 2);
});

test('a Claude Code entry that is right already is not registered again; another one is explained', () => {
  const sb = sandbox();
  const calls = fakeClaude(sb, false, true);
  const claudeJson = (entry) => write(sb.file('.claude.json'), JSON.stringify({ projects: {}, mcpServers: { jnav: entry } }));
  claudeJson({ type: 'stdio', command: process.execPath, args: [launcher, 'mcp'], env: {} });
  let r = init(sb, ['--yes']); // adds the instructions
  assert.deepEqual(calls(), [], r.out);
  r = init(sb, ['--trust', sb.project], { fakes: { probe: [{ dir: sb.project, trusted: false, builds: [buildOf(sb.project)] }], warm: [DONE] } });
  assert.equal(r.code, 0, r.out); // nothing to change for the agents: --yes is not needed
  assert.match(r.out, /Nothing to change/);

  claudeJson({ type: 'stdio', command: '/old/node', args: [launcher, 'mcp'], env: { JNAV_PROJECT_DIR: '/old/project' } });
  r = init(sb, ['--yes']);
  assert.deepEqual(calls(), [ADD, REMOVE, ADD]);
  assert.match(r.out, /it started \/old\/node \(missing\); no longer pinned to \/old\/project/);
});

test('an env table with a comment keeps one value of each variable', () => {
  const sb = sandbox();
  const pinned = sb.file('work');
  fs.mkdirSync(pinned);
  write(sb.file('.codex', 'config.toml'), '[mcp_servers.jnav]\ncommand = "x"\nenv = { JNAV_PROJECT_DIR = "/x", A = "1" } # note\n');
  assert.equal(init(sb, ['--yes', '--pin', pinned]).code, 0);
  let toml = read(sb.file('.codex', 'config.toml'));
  assert.ok(toml.includes(`env = { JNAV_PROJECT_DIR = ${JSON.stringify(pinned)}, A = "1" } # note`), toml);
  assert.equal(init(sb, ['--yes']).code, 0);
  toml = read(sb.file('.codex', 'config.toml'));
  assert.ok(toml.includes('env = { A = "1" } # note') && !toml.includes('JNAV_PROJECT_DIR'), toml);
});

test('quoted and dotted keys in the jnav table are left alone, but can be removed', () => {
  for (const line of ['env.FOO = "bar"', '"command" = "y"', "'env' = { A = \"1\" }"]) {
    const sb = sandbox();
    const text = `[mcp_servers.jnav]\n${line}\n`;
    write(sb.file('.codex', 'config.toml'), text);
    const r = init(sb, ['--yes']);
    assert.equal(read(sb.file('.codex', 'config.toml')), text, r.out);
    assert.match(r.out, /add this yourself/);
    assert.equal(init(sb, ['--remove', '--yes']).code, 0);
    assert.equal(read(sb.file('.codex', 'config.toml')), '');
  }
});

// ---- through npx ----

const { version } = require(path.join(root, 'npm', 'package.json'));

test('npx: jnav is installed after a question, and the installed one goes on', () => {
  for (const before of [null, '0.0.1']) {
    const sb = sandbox();
    fs.mkdirSync(sb.file('.codex'));
    const n = npx(sb, before);
    const r = init(sb, ['--agent', 'codex', sb.project], { env: n.env, fakes: n.fakes, input: 'y\n' });
    assert.deepEqual(n.installs(), [`install -g @mswindu/jnav@${version}`], r.out);
    assert.ok(r.out.includes(`INSTALLED ${JSON.stringify(['init', '--agent', 'codex', sb.project])}`), r.out);
    assert.equal(r.code, 7); // of the installed one
    assert.deepEqual(fs.readdirSync(sb.file('.codex')), []);
  }
});

test('npx: an installed jnav that is not older is used without a question', () => {
  for (const v of [version, '99.0.0']) {
    const sb = sandbox();
    const n = npx(sb, v);
    const r = init(sb, [], { env: n.env, fakes: { ...n.fakes, terminal: v === version } }); // also in a script
    assert.deepEqual(n.installs(), []);
    assert.match(r.out, /INSTALLED \["init"\]/);
  }
});

test('npx: no, or an npm that fails, changes nothing', () => {
  let sb = sandbox();
  let n = npx(sb, null);
  let r = init(sb, [], { env: n.env, fakes: n.fakes, input: 'n\n' });
  assert.equal(r.code, 1, r.out);
  assert.deepEqual(n.installs(), []);
  sb = sandbox();
  n = npx(sb, null, true);
  r = init(sb, [], { env: n.env, fakes: n.fakes, input: 'y\n' });
  assert.equal(r.code, 1, r.out);
  assert.match(r.out, /npm could not install jnav/);
  assert.doesNotMatch(r.out, /INSTALLED/);
});

test('npx: programs of the project are not run', () => {
  // npx puts node_modules/.bin of the project first on PATH, and Windows looks in the current directory before PATH
  const sb = sandbox();
  const n = npx(sb, null);
  const bin = path.join(sb.project, 'node_modules', '.bin');
  const ran = [plant(sb.project, 'npm'), plant(bin, 'npm')];
  const env = { ...n.env, PATH: [bin, cleanEnv(sb).PATH].join(path.delimiter) };
  const r = init(sb, ['--agent', 'codex'], { env, fakes: n.fakes, input: 'y\n' });
  assert.deepEqual(n.installs(), [`install -g @mswindu/jnav@${version}`], r.out);
  assert.deepEqual(ran.map((f) => f()), [false, false], r.out);
});

test('npx: the npm settings of the project do not apply to the installation', () => {
  // npm gives them to the programs it runs as npm_config_*: the registry of a project could send another jnav
  const sb = sandbox();
  const n = npx(sb, null);
  const r = init(sb, ['--agent', 'codex'], { env: { ...n.env, npm_config_registry: 'http://localhost:1/' }, fakes: n.fakes, input: 'y\n' });
  assert.deepEqual(n.installs(), [`install -g @mswindu/jnav@${version}`], r.out);
});

test('npx: without npm the user gets the command', () => {
  const sb = sandbox();
  const n = npx(sb, null);
  const r = init(sb, [], { env: { npm_execpath: sb.file('pnpm.cjs') }, fakes: { ...n.fakes, terminal: false } });
  assert.equal(r.code, 2, r.out);
  assert.match(r.out, /npm install -g @mswindu\/jnav@/);
});
