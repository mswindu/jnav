'use strict';
// `jnav init`: registers the jnav MCP server and adds the agent instruction block for the coding agents found on this
// machine, at user level (never in a project). Shows the plan first; writes only with --yes or after a confirmation.
const { spawnSync } = require('node:child_process');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const readline = require('node:readline');
const project = require('./init-project.js');
const install = require('./install.js');

const IS_WIN = process.platform === 'win32';
// Constant text: a version in it would rewrite every agent's file on each release.
const BEGIN = '<!-- jnav:begin (added by `jnav init`; `jnav init --remove` takes it out) -->';
const END = '<!-- jnav:end -->';
const BLOCK = /(?:\r?\n)*<!-- jnav:begin[^\n]*-->[\s\S]*?<!-- jnav:end -->[^\S\r\n]*(?:\r?\n)?/;
const AGENT_IDS = ['claude', 'codex', 'gemini', 'qwen', 'gigacode', 'cursor'];

function usage(msg) {
  process.stderr.write(`jnav: ${msg}\nUsage: jnav init [dir...] [--yes] [--trust <dir>]... [--trust-folder] [--dry-run] [--remove] [--pin <dir>] [--agent ${AGENT_IDS.join('|')}]...\n`);
  process.exit(2);
}

function parse(args, userPath) {
  const o = { yes: false, dryRun: false, remove: false, pin: null, dirs: [], trust: [], trustFolder: false, agents: [] };
  for (let i = 0; i < args.length; i++) {
    const a = args[i];
    if (a === '--yes' || a === '-y') o.yes = true;
    else if (a === '--dry-run') o.dryRun = true;
    else if (a === '--remove') o.remove = true;
    else if (a === '--trust-folder') o.trustFolder = true;
    else if (a === '--pin' || a === '--project' || a === '--trust' || a === '--agent') { // --project: --pin in 0.3.0
      const v = args[++i];
      if (!v || v.startsWith('-')) usage(`${a} needs a value`);
      if (a === '--trust') o.trust.push(path.resolve(userPath(v)));
      else if (a !== '--agent') o.pin = path.resolve(userPath(v));
      else if (AGENT_IDS.includes(v)) o.agents.push(v);
      else usage(`unknown agent: ${v}`);
    } else if (a.startsWith('-')) usage(`unknown option: ${a}`);
    else o.dirs.push(path.resolve(userPath(a)));
  }
  if (o.remove && (o.dirs.length || o.trust.length)) usage('--remove is only about the agents; for a project: jnav untrust <dir>');
  return o;
}

function exists(p) {
  try {
    fs.statSync(p);
    return true;
  } catch (_) {
    return false;
  }
}

/** The file's text; null if it does not exist; {error} if it exists but cannot be read (it must not be replaced). */
function readText(f) {
  try {
    return fs.readFileSync(f, 'utf8');
  } catch (e) {
    return e.code === 'ENOENT' ? null : { error: e.code || e.message };
  }
}

function real(p) {
  try {
    return fs.realpathSync(p);
  } catch (_) {
    return p;
  }
}

/** An executable on PATH (on Windows with the PATHEXT extensions), or null. */
function onPath(name) {
  const exts = IS_WIN ? (process.env.PATHEXT || '.EXE;.CMD;.BAT').split(';').filter(Boolean).map((e) => e.toLowerCase()) : [''];
  for (const dir of (process.env.PATH || '').split(path.delimiter)) {
    if (!dir) continue;
    for (const ext of exts) {
      const f = path.join(dir, name + ext);
      try {
        if (fs.statSync(f).isFile()) return f;
      } catch (_) { /* next */ }
    }
  }
  return null;
}

/**
 * The node to put into the entries: `node` on PATH when it is the same program (a stable link such as
 * /opt/homebrew/bin/node survives upgrades, the versioned path it points to does not), else this one.
 */
function stableNode() {
  const n = onPath('node');
  // fnm puts a per-shell link on PATH that it deletes later
  return n && !n.includes('fnm_multishells') && real(n) === real(process.execPath) ? n : process.execPath;
}

function agents(home) {
  const env = (n) => (process.env[n] && process.env[n].trim()) || null;
  const claude = env('CLAUDE_CONFIG_DIR') || path.join(home, '.claude');
  const codex = env('CODEX_HOME') || path.join(home, '.codex');
  const dir = (d) => path.join(home, d);
  return [
    { id: 'claude', name: 'Claude Code', dir: claude, instructions: path.join(claude, 'CLAUDE.md'), mcp: { kind: 'claude' } },
    { id: 'codex', name: 'Codex', dir: codex, instructions: path.join(codex, 'AGENTS.md'), mcp: { kind: 'toml', file: path.join(codex, 'config.toml') } },
    { id: 'gemini', name: 'Gemini CLI', dir: dir('.gemini'), instructions: path.join(dir('.gemini'), 'GEMINI.md'), mcp: { kind: 'json', file: path.join(dir('.gemini'), 'settings.json') } },
    { id: 'qwen', name: 'Qwen Code', dir: dir('.qwen'), instructions: path.join(dir('.qwen'), 'QWEN.md'), mcp: { kind: 'json', file: path.join(dir('.qwen'), 'settings.json') } },
    // GigaCode CLI (Sber): ~/.gigacode/settings.json with mcpServers is documented (gitverse.ru, GigaCode CLI, MCP);
    // the instruction file name is not, GIGACODE.md follows its Gemini CLI family (GEMINI.md, QWEN.md)
    { id: 'gigacode', name: 'GigaCode', dir: dir('.gigacode'), instructions: path.join(dir('.gigacode'), 'GIGACODE.md'), mcp: { kind: 'json', file: path.join(dir('.gigacode'), 'settings.json') } },
    { id: 'cursor', name: 'Cursor', dir: dir('.cursor'), instructions: null, mcp: { kind: 'json', file: path.join(dir('.cursor'), 'mcp.json') } },
  ];
}

// ---- edits: each returns { text } (the same text when nothing changes) or { refuse: reason } ----

function splitBom(text) {
  return text.startsWith('﻿') ? ['﻿', text.slice(1)] : ['', text];
}

function eolOf(text) {
  return text.includes('\r\n') ? '\r\n' : '\n';
}

/** The instruction block between markers, replaced or appended; removed with {@code remove}. */
function instructionsEdit(text, instructions, remove) {
  const [bom, body] = splitBom(text);
  const begins = (body.match(/<!-- jnav:begin/g) || []).length;
  const ends = (body.match(/<!-- jnav:end -->/g) || []).length;
  if (begins !== ends || begins > 1) {
    return { refuse: 'its jnav block is broken (a <!-- jnav:begin --> without <!-- jnav:end -->, or two blocks): fix it by hand' };
  }
  if (begins === 0 && body.replace(/\r\n/g, '\n').includes(instructions)) {
    return { same: true, note: remove ? 'has the jnav instructions added by hand: remove them yourself'
      : 'already has the jnav instructions (added by hand, not by jnav init)' };
  }
  const eol = eolOf(body);
  const rest = body.replace(BLOCK, eol).replace(/\s+$/, '');
  if (remove) return { text: begins ? bom + (rest ? rest + eol : '') : text };
  const block = [BEGIN, ...instructions.split('\n'), END].join(eol);
  return { text: bom + (rest ? rest + eol + eol : '') + block + eol };
}

function tomlString(s) {
  return JSON.stringify(s); // a JSON string is a valid TOML basic string
}

/** What the present entry is: the user is told when it does not work, belongs to another jnav or pins a directory. */
function oldEntry(command, args, env) {
  return {
    command, launcher: Array.isArray(args) ? args[0] : undefined,
    pin: env && env.JNAV_PROJECT_DIR, java: env && env.JNAV_JAVA_HOME,
  };
}

/** The string values in a piece of TOML, in order. */
function tomlStrings(text) {
  const out = [];
  for (const [m] of text.matchAll(/"(?:[^"\\]|\\.)*"|'[^']*'/g)) {
    try {
      out.push(m[0] === '"' ? JSON.parse(m) : m.slice(1, -1));
    } catch (_) { /* an escape only TOML has */ }
  }
  return out;
}

/** The variables jnav init writes; the user's other variables of the entry stay. */
const JNAV_ENV = ['JNAV_PROJECT_DIR', 'JNAV_JAVA_HOME'];

/** Whether an update takes this variable out of the old entry (and writes its own value, if it has one). */
function replacesEnv(server, name, value) {
  if (name === 'JNAV_PROJECT_DIR') return !server.keepPin;
  // the user may have set it by hand: it stays while it works, unless this shell sets another one
  return server.javaFromShell || !value || !server.suitableJavaHome(value);
}

/**
 * [mcp_servers.jnav] and its subtables, replaced or appended; removed with {@code remove}. On an update the user's own
 * keys and subtables of the entry stay (startup_timeout_sec, [mcp_servers.jnav.env]); command and args are jnav's.
 * Refuses when jnav is written in another form (an inline table, dotted keys, a quoted name): a second definition
 * would make the file invalid, and Codex would not start.
 */
function tomlEdit(text, server, remove) {
  const [bom, body] = splitBom(text);
  const eol = eolOf(body);
  const out = []; // everything that is not jnav's
  const own = []; // the jnav table: its header line is dropped, the rest kept in order (subtable headers included)
  let inJnav = false;
  let table = '';
  let multiline = null; // the delimiter of an open multi-line string
  let found = false;
  let skipArray = false; // inside a multi-line `args = [` of jnav's table
  const old = { command: undefined, args: '', env: {} };
  const commentsBack = () => {
    // comments right above the next table belong to it
    const kept = [];
    while (own.length && /^\s*#/.test(own[own.length - 1])) kept.unshift(own.pop());
    out.push(...kept);
  };
  for (const line of body.split(/\r?\n/)) {
    if (multiline) {
      if (line.includes(multiline)) multiline = null;
      (inJnav ? own : out).push(line);
      continue;
    }
    const header = /^\s*(\[\[?)\s*([^\]]+?)\s*\]\]?\s*(#.*)?$/.exec(line);
    if (header) {
      const raw = header[2];
      const name = raw.replace(/\s+/g, '').replace(/["']/g, '');
      const jnav = name === 'mcp_servers.jnav' || name.startsWith('mcp_servers.jnav.');
      if (jnav && (/["']/.test(raw) || header[1] === '[[')) return { refuse: 'jnav is written with a quoted or array table name' };
      if (inJnav && !jnav) commentsBack();
      table = name;
      inJnav = jnav;
      if (jnav) {
        found = true;
        if (name !== 'mcp_servers.jnav') own.push(line.trim()); // a subtable: kept with its header
        continue;
      }
      out.push(line);
      continue;
    }
    if (!inJnav && ((table === 'mcp_servers' && /^\s*["']?jnav["']?\s*[.=]/.test(line))
        || (table === '' && /^\s*["']?mcp_servers["']?\s*\.\s*["']?jnav/.test(line)))) {
      return { refuse: 'jnav is written as an inline table or with dotted keys' };
    }
    const open = /=\s*('''|""")/.exec(line);
    if (open && line.split(open[1]).length === 2) multiline = open[1];
    if (!inJnav) {
      out.push(line);
      continue;
    }
    if (skipArray) {
      old.args += line;
      if (line.includes(']')) skipArray = false;
      continue;
    }
    if (!remove && table === 'mcp_servers.jnav' && (/^\s*["'](command|args|env)["']/.test(line) || /^\s*env\s*(\.|=(?!.*\}))/.test(line))) {
      return { refuse: 'jnav is written with quoted or dotted keys' }; // a second command or env would make the file invalid
    }
    if (table === 'mcp_servers.jnav' && /^\s*(command|args)\s*=/.test(line)) {
      if (/^\s*args/.test(line)) old.args = line;
      else old.command = tomlStrings(line)[0];
      if (/^\s*args\s*=\s*\[/.test(line) && !line.includes(']')) skipArray = true;
      continue;
    }
    const variable = table === 'mcp_servers.jnav.env' && /^\s*["']?(\w+)["']?\s*=(.*)$/.exec(line);
    if (variable && JNAV_ENV.includes(variable[1])) {
      old.env[variable[1]] = tomlStrings(variable[2])[0];
      if (replacesEnv(server, variable[1], old.env[variable[1]])) continue;
    }
    if (table === 'mcp_servers.jnav' && /^\s*env\s*=\s*\{/.test(line)) {
      let cleaned = line;
      for (const name of JNAV_ENV) {
        const pair = new RegExp(`\\s*["']?${name}["']?\\s*=\\s*("(?:[^"\\\\]|\\\\.)*"|'[^']*')\\s*,?`);
        const m = pair.exec(cleaned);
        if (!m) continue;
        old.env[name] = tomlStrings(m[1])[0];
        if (replacesEnv(server, name, old.env[name])) cleaned = cleaned.replace(pair, ' ');
      }
      cleaned = cleaned.replace(/,\s*\}/, ' }').replace(/\{\s+/, '{ ').replace(/\s+\}/, ' }');
      if (!/^\s*env\s*=\s*\{\s*\}/.test(cleaned)) own.push(cleaned);
      continue;
    }
    own.push(line);
  }
  if (remove && !found) return { text };
  const rest = out.join(eol).replace(/\s+$/, '');
  if (remove) return { text: bom + (rest ? rest + eol : '') };
  const block = ['[mcp_servers.jnav]', `command = ${tomlString(server.command)}`, `args = [${server.args.map(tomlString).join(', ')}]`];
  // a variable the old entry keeps is not written again: a duplicate would make the file invalid
  const pairs = Object.entries(server.env || {}).filter(([k]) => !(k in old.env) || replacesEnv(server, k, old.env[k]))
    .map(([k, v]) => `${k} = ${tomlString(v)}`);
  if (pairs.length) {
    // into the user's env where there is one: so would a second env
    const sub = own.findIndex((l) => /^\[\s*mcp_servers\s*\.\s*jnav\s*\.\s*env\s*\]/.test(l));
    const inline = own.findIndex((l) => /^\s*env\s*=\s*\{/.test(l));
    if (sub >= 0) own.splice(sub + 1, 0, ...pairs);
    else if (inline >= 0) own[inline] = own[inline].replace(/\{\s*/, `{ ${pairs.join(', ')}, `);
    else block.push(`env = { ${pairs.join(', ')} }`);
  }
  // the user's keys, then the subtables, each separated by one blank line
  const kept = [];
  for (const l of own) {
    if (/^\[/.test(l)) {
      while (kept.length && kept[kept.length - 1].trim() === '') kept.pop();
      kept.push('', l);
    } else if (l.trim() !== '' || (kept.length && kept[kept.length - 1].trim() !== '')) {
      kept.push(l);
    }
  }
  while (kept.length && kept[kept.length - 1].trim() === '') kept.pop();
  return {
    text: bom + (rest ? rest + eol + eol : '') + [...block, ...kept].join(eol) + eol,
    old: found ? oldEntry(old.command, tomlStrings(old.args), old.env) : undefined,
  };
}

/** mcpServers.jnav set or removed, keeping the BOM, indentation and line endings; refuses what is not plain JSON. */
function jsonEdit(text, server, remove) {
  const [bom, body] = splitBom(text);
  let obj;
  try {
    obj = body.trim() ? JSON.parse(body) : {};
  } catch (_) {
    return { refuse: 'it is not plain JSON (comments?)' };
  }
  if (obj === null || typeof obj !== 'object' || Array.isArray(obj)) return { refuse: 'it is not a JSON object' };
  if ('mcpServers' in obj && (obj.mcpServers === null || typeof obj.mcpServers !== 'object' || Array.isArray(obj.mcpServers))) {
    return { refuse: '"mcpServers" is not an object' };
  }
  const servers = obj.mcpServers || null;
  let replaced;
  if (remove) {
    if (!servers || !('jnav' in servers)) return { text };
    delete servers.jnav;
    if (Object.keys(servers).length === 0) delete obj.mcpServers;
  } else {
    // the user's own keys of the entry (timeout, env) stay; command and args are jnav's
    const old = servers && servers.jnav && typeof servers.jnav === 'object' && !Array.isArray(servers.jnav) ? servers.jnav : {};
    const entry = { ...old, command: server.command, args: server.args };
    const env = { ...(old.env && typeof old.env === 'object' ? old.env : {}) };
    for (const name of JNAV_ENV) if (name in env && replacesEnv(server, name, env[name])) delete env[name];
    for (const [k, v] of Object.entries(server.env || {})) if (!(k in env)) env[k] = v;
    if (Object.keys(env).length) entry.env = env;
    else delete entry.env;
    if (old.command) replaced = oldEntry(old.command, old.args, old.env);
    if (servers && JSON.stringify(servers.jnav) === JSON.stringify(entry)) return { text, old: replaced };
    obj.mcpServers = servers || {};
    obj.mcpServers.jnav = entry;
  }
  const indent = (/\n([ \t]+)\S/.exec(body) || [null, '  '])[1];
  const eol = eolOf(body);
  return { text: bom + JSON.stringify(obj, null, indent).replace(/\n/g, eol) + eol, old: replaced };
}

// ---- Claude Code: through its CLI, which owns ~/.claude.json (never written here) ----

function quoteForCmd(a) {
  return /[\s&|<>^()",;=]/.test(a) ? `"${a}"` : a;
}

/**
 * Runs the claude command in the home directory, not in the project: the claude.cmd of npm calls `node` by name, and
 * Windows looks for it in the current directory first.
 */
function runClaude(exe, args) {
  const options = { cwd: os.homedir(), encoding: 'utf8', windowsHide: true };
  if (IS_WIN && /\.(cmd|bat)$/i.test(exe)) {
    // a .cmd runs through cmd.exe, where % cannot be escaped and " ends a quoted argument
    if (args.some((a) => a.includes('"') || a.includes('%'))) return { status: -1, stderr: 'an argument contains " or %' };
    return spawnSync([exe, ...args].map(quoteForCmd).join(' '), { ...options, shell: true });
  }
  return spawnSync(exe, args, options);
}

function claudeAddArgs(server) {
  // -e takes several values: after the name, or it would take the name too
  const env = server.env ? Object.entries(server.env).flatMap(([k, v]) => ['-e', `${k}=${v}`]) : [];
  return ['mcp', 'add', '--scope', 'user', 'jnav', ...env, '--', server.command, ...server.args];
}

const CLAUDE_REMOVE = ['mcp', 'remove', '--scope', 'user', 'jnav'];

/** The command as a user would type it in this platform's shell. */
function shown(args) {
  const quote = IS_WIN ? (a) => `"${a}"` : (a) => `'${a.replace(/'/g, `'\\''`)}'`;
  return ['claude', ...args].map((a) => (/[\s"'$`\\&|<>();]/.test(a) ? quote(a) : a)).join(' ');
}

// ---- the plan ----

function fileStep(agent, file, edit, what, remove, entryForHand, server) {
  const before = readText(file);
  if (before !== null && typeof before === 'object') {
    return { agent, kind: 'print', text: `${file}: not changed, it cannot be read (${before.error})` };
  }
  const text = before === null ? '' : before;
  const r = edit(text);
  if (r.refuse) {
    // the entry may have been added by hand, as told: it cannot be read, but it names this jnav
    const byHand = !remove && entryForHand !== null && [server.args[0], JSON.stringify(server.args[0]).slice(1, -1)].some((l) => text.includes(l));
    if (byHand) return { agent, kind: 'same', text: `${file}: has an entry for this jnav that cannot be checked, ${r.refuse}` };
    return { agent, kind: 'print', foreign: text.includes('jnav'), text: `${file}: not changed, ${r.refuse}; `
      + (remove ? 'remove the jnav entry yourself' : entryForHand ? `add this yourself:\n${entryForHand.replace(/^/gm, '      ')}` : 'see https://github.com/mswindu/jnav/blob/main/docs/setup.md#tell-the-agent-when-to-use-it') };
  }
  if (r.same || r.text === text) {
    return { agent, kind: 'same', old: r.old, text: `${file}: ${r.note || (remove ? `no ${what}` : 'up to date')}` };
  }
  const verb = remove ? 'remove' : before && before.includes('jnav') ? 'update' : 'add';
  return { agent, kind: 'write', old: r.old, file, before, after: r.text, text: `${file}: ${verb} the ${what}${r.old ? changes(r.old, server) : ''}` };
}

/** What an update changes for the user, see oldEntry. */
function changes(old, server) {
  const notes = [];
  const missing = (p) => (path.isAbsolute(p) && !exists(p) ? ' (missing)' : '');
  if (old.command && old.command !== server.command) notes.push(`it started ${old.command}${missing(old.command)}`);
  if (old.launcher && old.launcher !== server.args[0]) notes.push(`it ran ${old.launcher}${missing(old.launcher)}`);
  const pin = server.env && server.env.JNAV_PROJECT_DIR;
  if (old.pin && !pin) notes.push(`no longer pinned to ${old.pin}: jnav searches the project the agent works in`);
  else if (old.pin && old.pin !== pin) notes.push(`pinned to ${pin} instead of ${old.pin}`);
  const java = server.env && server.env.JNAV_JAVA_HOME;
  if (java && old.java !== java && (!old.java || replacesEnv(server, 'JNAV_JAVA_HOME', old.java))) notes.push(old.java ? `its Java was ${old.java}${missing(old.java)}` : 'it did not say where Java is');
  return notes.length ? ` (${notes.join('; ')})` : '';
}

/** The entry the agents get; {@code java} is null for --remove. */
function serverEntry(o, ctx, java) {
  const env = {};
  if (o.pin) env.JNAV_PROJECT_DIR = o.pin;
  // an agent started from the GUI may not have this shell's JAVA_HOME or PATH
  if (java && !java.standard) env.JNAV_JAVA_HOME = java.home;
  const server = { command: stableNode(), args: [ctx.launcher, 'mcp'] };
  if (Object.keys(env).length) server.env = env;
  return server;
}

/** The jnav entry of Claude Code at user scope, or null. Only read: the file belongs to the claude command. */
function claudeEntry() {
  const dir = (process.env.CLAUDE_CONFIG_DIR && process.env.CLAUDE_CONFIG_DIR.trim()) || os.homedir();
  try {
    const entry = JSON.parse(fs.readFileSync(path.join(dir, '.claude.json'), 'utf8')).mcpServers.jnav;
    return entry && typeof entry === 'object' ? entry : null;
  } catch (_) {
    return null; // no file, no servers or another format: registering again does no harm
  }
}

function claudeStep(agent, exe, server, updated, remove) {
  const args = remove ? CLAUDE_REMOVE : claudeAddArgs(server);
  const entry = remove ? null : claudeEntry();
  let changed = '';
  if (entry) {
    if (entry.env && Object.keys(entry.env).length === 0) delete entry.env;
    const text = JSON.stringify({ mcpServers: { jnav: entry } });
    const r = jsonEdit(text, updated, false);
    if (r.text === text) return { agent, kind: 'same', old: r.old, text: 'MCP server: up to date' };
    if (r.old) changed = changes(r.old, updated);
  }
  if (!exe) return { agent, kind: 'print', text: `the claude command is not on PATH; run this yourself:\n      ${shown(args)}` };
  return { agent, kind: 'claude', old: entry ? oldEntry(entry.command, entry.args, entry.env) : undefined, exe, args,
    text: `run: ${shown(args)}${changed}`, problem: `MCP server: ${entry ? 'update' : 'add'} the entry${changed}` };
}

function plan(o, ctx, java) {
  const server = serverEntry(o, ctx, java);
  const updated = { ...server, javaFromShell: java !== null && java.from === 'JNAV_JAVA_HOME', suitableJavaHome: ctx.suitableJavaHome, keepPin: o.keepPin };
  const claudeExe = onPath('claude');
  const found = agents(os.homedir()).filter((a) => (o.agents.length
    ? o.agents.includes(a.id)
    : exists(a.dir) || (a.id === 'claude' && claudeExe)));
  const steps = [];
  for (const a of found) {
    if (a.mcp.kind === 'claude') {
      steps.push({ ...claudeStep(a, claudeExe, server, updated, o.remove), mcp: true });
    } else {
      const toml = a.mcp.kind === 'toml';
      const hand = toml ? tomlEdit('', server, false).text : JSON.stringify({ mcpServers: { jnav: server } }, null, 2);
      const step = fileStep(a, a.mcp.file, (t) => (toml ? tomlEdit(t, updated, o.remove) : jsonEdit(t, updated, o.remove)),
        'jnav MCP server', o.remove, hand, updated);
      steps.push({ ...step, mcp: true });
    }
    if (a.instructions) {
      steps.push(fileStep(a, a.instructions, (t) => instructionsEdit(t, ctx.instructions, o.remove), 'jnav instruction block', o.remove, null, updated));
      if (a.id === 'gigacode' && !o.remove) {
        steps.push({ agent: a, kind: 'note', text: 'GigaCode does not document its instruction file: GIGACODE.md is assumed; '
          + 'if the agent does not call jnav, add the block where it reads instructions' });
      }
    } else if (!o.remove) {
      steps.push({ agent: a, kind: 'note', text: 'has no user-level instruction file: if the agent does not call jnav, add the block from `jnav mcp-config` to its rules' });
    }
  }
  return { found, steps, server };
}

/** Writes through a temporary file, keeping the mode of the file it replaces (config.toml may hold secrets). */
function writeKeepingMode(file, text, mode) {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  const tmp = `${file}.jnav-${process.pid}.tmp`;
  fs.writeFileSync(tmp, text, mode === undefined ? undefined : { mode });
  if (mode !== undefined) fs.chmodSync(tmp, mode);
  try {
    fs.renameSync(tmp, file);
  } catch (e) {
    // Windows: the target may be open in an editor
    fs.rmSync(tmp, { force: true });
    fs.writeFileSync(file, text);
  }
}

function apply(step) {
  if (step.kind === 'write') {
    let mode;
    // a linked file (dotfiles kept in a repository) is written where the link points, and stays a link
    const target = step.before !== null ? real(step.file) : step.file;
    if (step.before !== null) {
      mode = fs.statSync(target).mode & 0o7777;
      const backup = step.file + '.jnav-backup';
      if (!exists(backup)) {
        fs.copyFileSync(target, backup);
        fs.chmodSync(backup, mode);
      }
    }
    writeKeepingMode(target, step.after, mode);
    return { ok: true, text: 'done' };
  }
  if (step.kind === 'claude') {
    if (step.args === CLAUDE_REMOVE) {
      const removed = runClaude(step.exe, CLAUDE_REMOVE);
      return { ok: true, text: removed.status === 0 ? 'done' : 'not registered at user scope' };
    }
    // add first: the old entry is removed only when add says one exists, so a failing add keeps it
    let r = runClaude(step.exe, step.args);
    if (r.status !== 0) {
      runClaude(step.exe, CLAUDE_REMOVE);
      r = runClaude(step.exe, step.args);
    }
    if (r.status === 0) return { ok: true, text: 'done' };
    const why = String(r.stderr || r.stdout || (r.error && r.error.message) || `exit code ${r.status}`).trim();
    return { ok: false, text: `failed (${why}); run it yourself: ${shown(step.args)}` };
  }
  return { ok: true, text: '' };
}

/**
 * Asks questions in the terminal. One interface for all of them: a second one would lose the lines typed ahead.
 * An empty answer is yes; null when the input ends (Ctrl+C, Ctrl+D). Anything but yes or no is asked again: a letter typed
 * in another keyboard layout must not decide.
 */
function questions() {
  let rl = null;
  let closed = false;
  let waiting = null;
  const lines = [];
  const deliver = () => {
    if (!waiting || (lines.length === 0 && !closed)) return;
    const answer = waiting;
    waiting = null;
    answer(lines.length ? lines.shift().trim().toLowerCase() : null);
  };
  const user = {
    async ask(question) {
      if (!rl) {
        rl = readline.createInterface({ input: process.stdin, output: process.stdout });
        rl.on('line', (l) => { lines.push(l); deliver(); });
        rl.on('close', () => { closed = true; deliver(); });
      }
      if (process.stdin.isTTY) {
        // Enter pressed while the steps before ran must not answer a question the user has not seen
        await new Promise((resolve) => setTimeout(resolve, 100));
        lines.length = 0;
      }
      if (closed) {
        process.stdout.write(question);
      } else {
        rl.setPrompt(question);
        rl.prompt();
      }
      const answer = await new Promise((resolve) => { waiting = resolve; deliver(); });
      if (answer === null) return null;
      if (['', 'y', 'yes'].includes(answer)) return true;
      if (['n', 'no'].includes(answer)) return false;
      say('Please answer y (yes) or n (no).');
      return user.ask(question);
    },
    close() {
      if (rl && !closed) rl.close();
    },
  };
  return user;
}

/** Set by agents for the commands they run: no user answers there, even if it is a terminal. */
const AGENT_SHELL = ['CLAUDECODE', 'CODEX_SANDBOX', 'CODEX_SANDBOX_NETWORK_DISABLED', 'GEMINI_CLI', 'QWEN_CODE', 'CURSOR_AGENT'];

function say(s) {
  process.stdout.write(s + '\n');
}

async function init(args, ctx) {
  const o = parse(args, ctx.userPath);
  if (o.pin && !exists(o.pin)) process.stderr.write(`jnav: warning: not a directory: ${o.pin}\n`);
  const named = [...new Set([...o.dirs, ...o.trust])];
  for (const d of named) {
    if (!exists(d) || !fs.statSync(d).isDirectory()) usage(`not a directory: ${d}`);
  }
  const user = questions();
  const terminal = ctx.terminal && !AGENT_SHELL.some((n) => process.env[n]);
  try {
    if (!o.remove && !o.dryRun && install.inNpxCache(ctx.launcher)) {
      process.exitCode = await install.initInstalled(args, terminal ? user : null);
      return;
    }
    if (o.remove) {
      await setUpAgents(o, ctx, { java: null, terminal, user });
      return;
    }
    const java = ctx.findJava();
    if (java.error) {
      process.stderr.write(`jnav: ${java.error}\nNothing was changed: the agents could not start jnav.\n`);
      process.exitCode = 2;
      return;
    }
    showJava(java);
    const agents = await setUpAgents(o, ctx, { java, terminal, user });
    if (agents.stop) return;
    const dirs = named.length ? named : [o.pin && exists(o.pin) ? o.pin : process.cwd()];
    await setUpProjects(o, ctx, { java, agents, dirs, terminal, user });
  } finally {
    user.close();
  }
}

function showJava(java) {
  say(`Java: ${java.exe} (Java ${java.major}, from ${java.from}). Only jnav runs on it, your project keeps its own.`);
  if (!java.full) say('  It is a JRE without lib/ct.sym: JDK methods newer than your project\'s Java release will not be marked. A full JDK is better.');
  if (!java.standard) {
    say(`  It is known only from ${java.from} of this shell, which an agent may not have: the entries get JNAV_JAVA_HOME. `
      + 'Run `jnav init` again if this Java moves.');
  }
}

/**
 * Registers jnav with the agents found, or takes it out (--remove).
 * @returns { stop: the user gave no answer, changed: agents to restart, missing: names of agents without jnav, none: no agent
 *   found, server }
 */
async function setUpAgents(o, ctx, { java, terminal, user }) {
  const { found, steps, server } = plan(o, ctx, java);
  const result = { stop: false, changed: [], missing: [], none: found.length === 0, server };
  if (found.length === 0) {
    say('No supported agent found: Claude Code (~/.claude or `claude` on PATH), Codex (~/.codex), Gemini CLI (~/.gemini), '
      + 'Qwen Code (~/.qwen), GigaCode (~/.gigacode), Cursor (~/.cursor).');
    say(`Set one up anyway with \`jnav init --agent <${AGENT_IDS.join('|')}>\`, or use \`jnav mcp-config\` for other clients.`);
    return result;
  }
  say(o.remove ? 'jnav init --remove: take jnav out of these agents:' : 'Agents: register the jnav MCP server and its instructions:');
  for (const a of found) {
    say(`  ${a.name}`);
    for (const s of steps.filter((x) => x.agent === a)) say(`    ${s.text}`);
  }
  if (!o.remove && o.pin) say(`The entries pin ${o.pin}: every project of these agents searches there.`);
  if (!o.remove && /[\\/](Cellar|\.nvm|\.volta|\.fnm|fnm_multishells|nodenv|\.asdf|n[\\/]versions)[\\/]/.test(server.command)) {
    say(`Note: ${server.command} belongs to one Node version; run \`jnav init\` again after upgrading Node.`);
  }
  const todo = steps.filter((s) => s.kind === 'write' || s.kind === 'claude');
  const byHand = steps.filter((s) => s.mcp && s.kind === 'print').map((s) => s.agent.name);
  result.missing = byHand;
  if (todo.length === 0) {
    say('Nothing to change.');
    return result;
  }
  if (o.dryRun) {
    if (o.remove) say('Dry run: nothing was changed.');
    return result;
  }
  if (!o.yes && !terminal) {
    say(`Nothing was changed for the agents. Run \`jnav init${o.remove ? ' --remove' : ''} --yes\` to apply.`);
    process.exitCode = 1;
    return { ...result, missing: namesOf(todo, byHand), stop: o.trust.length === 0 };
  }
  if (!o.yes) {
    const answer = await user.ask('Apply? [Y/n] ');
    if (!answer) {
      say('Nothing was changed for the agents.');
      return { ...result, missing: namesOf(todo, byHand), stop: answer === null };
    }
  }
  const failed = [];
  for (const s of todo) {
    let r;
    try {
      r = apply(s);
    } catch (e) {
      r = { ok: false, text: `failed: ${e.message}` };
    }
    if (r.ok) result.changed.push(s.agent.id);
    else failed.push(s);
    say(`  ${s.agent.name}: ${s.text.split('\n')[0]} - ${r.text}`);
  }
  if (failed.length) process.exitCode = 1;
  result.missing = namesOf(failed, byHand);
  if (o.remove) say('Done. Restart the agents.');
  return result;
}

function namesOf(steps, names) {
  return [...new Set([...names, ...steps.map((s) => s.agent.name)])];
}

/** Allows and resolves the builds of {@code dirs}, then checks that the agents can use jnav. */
async function setUpProjects(o, ctx, { java, agents, dirs, terminal, user }) {
  const core = (args) => ctx.coreCommand(java, args);
  const found = project.look(core, dirs, o.trustFolder, say);
  if (o.dryRun) {
    if (found.pending.length) say('jnav would ask whether it may run the builds that are not allowed yet.');
    say('Dry run: nothing was changed.');
    return;
  }
  if (found.refused.some((d) => o.trustFolder || o.trust.includes(d))) process.exitCode = 1;
  const allowed = found.pending.filter((p) => o.trust.includes(p.dir));
  const open = found.pending.filter((p) => !o.trust.includes(p.dir));
  if (open.length && terminal) {
    const answer = await user.ask(project.question(open, o.trustFolder, say));
    if (answer === null) return;
    if (answer) allowed.push(...open);
  } else if (open.length) {
    say('jnav may not run these builds yet, only the user can allow it. Ask them to run in a terminal:');
    say(`  jnav init ${open.map((p) => `"${p.dir}"`).join(' ')}${o.trustFolder ? ' --trust-folder' : ''}`);
  }
  user.close(); // from here on Ctrl+C ends the program, not a question

  const trust = [...new Set(allowed.flatMap((p) => p.paths))];
  const resolved = found.dirs.length || trust.length
    ? await project.warm(core, found, trust, terminal ? process.stdout : null, say)
    : { failed: [], untrusted: [], check: null, error: null };
  if (resolved.error) say(resolved.error);
  if (resolved.failed.length || resolved.error) process.exitCode = 1;

  const problem = await checkServer(ctx, agents.server, resolved.check);
  if (problem) {
    say(`Check: started as an agent starts it, jnav does not work: ${problem}`);
    process.exitCode = 1;
    return;
  }
  const except = [];
  if (resolved.error) except.push('the dependencies were not resolved completely');
  if (resolved.failed.length) except.push(`${resolved.failed.join(', ')} failed`);
  if (resolved.untrusted.length) except.push(`jnav may not run ${resolved.untrusted.join(', ')}`);
  if (agents.missing.length) except.push(`${agents.missing.join(', ')} not set up`);
  if (agents.none) except.push('no agent has jnav yet (`jnav mcp-config` prints the entry)');
  if (resolved.failed.length) say('`jnav status` shows what the build tool said.');
  if (except.length) say(`Ready except: ${except.join('; ')}. See above, then run \`jnav init\` again.`);
  else say('Ready.');
  if (agents.changed.length) {
    say(`Restart the agents${agents.changed.includes('claude') ? ' (then /mcp in Claude Code shows jnav)' : ''}.`);
  }
}

/** Starts the server as the agents will; {@code want} is null when there is no project to look in. */
async function checkServer(ctx, server, want) {
  const empty = want ? null : fs.mkdtempSync(path.join(os.tmpdir(), 'jnav-init-'));
  const wanted = want || { dir: empty, query: 'java.util.List' }; // never the home directory: the server would search all of it
  try {
    const problem = await ctx.check(server, wanted);
    if (!problem) say(`Check: started as an agent starts it, jnav finds ${wanted.query} in ${wanted.from || 'the JDK'}: OK`);
    return problem;
  } finally {
    if (empty) fs.rmSync(empty, { recursive: true, force: true, maxRetries: 5 });
  }
}

module.exports = { init, plan, checkServer, showJava, say };
