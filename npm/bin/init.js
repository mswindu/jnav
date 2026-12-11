'use strict';
// `jnav init`: registers the jnav MCP server and adds the agent instruction block for the coding agents found on this
// machine, at user level (never in a project). Shows the plan first; writes only with --yes or after a confirmation.
const { spawnSync } = require('node:child_process');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const readline = require('node:readline');

const IS_WIN = process.platform === 'win32';
// Constant text: a version in it would rewrite every agent's file on each release.
const BEGIN = '<!-- jnav:begin (added by `jnav init`; `jnav init --remove` takes it out) -->';
const END = '<!-- jnav:end -->';
const BLOCK = /(?:\r?\n)*<!-- jnav:begin[^\n]*-->[\s\S]*?<!-- jnav:end -->[^\S\r\n]*(?:\r?\n)?/;
const AGENT_IDS = ['claude', 'codex', 'gemini', 'qwen', 'gigacode', 'cursor'];

function usage(msg) {
  process.stderr.write(`jnav: ${msg}\nUsage: jnav init [--yes] [--dry-run] [--remove] [--project <dir>] [--agent ${AGENT_IDS.join('|')}]...\n`);
  process.exit(2);
}

function parse(args, userPath) {
  const o = { yes: false, dryRun: false, remove: false, project: null, agents: [] };
  for (let i = 0; i < args.length; i++) {
    const a = args[i];
    if (a === '--yes' || a === '-y') o.yes = true;
    else if (a === '--dry-run') o.dryRun = true;
    else if (a === '--remove') o.remove = true;
    else if (a === '--project' || a === '--agent') {
      const v = args[++i];
      if (!v) usage(`${a} needs a value`);
      if (a === '--project') o.project = path.resolve(userPath(v));
      else if (AGENT_IDS.includes(v)) o.agents.push(v);
      else usage(`unknown agent: ${v}`);
    } else usage(`unknown option: ${a}`);
  }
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
      if (line.includes(']')) skipArray = false;
      continue;
    }
    if (table === 'mcp_servers.jnav' && /^\s*(command|args)\s*=/.test(line)) {
      if (/^\s*args\s*=\s*\[/.test(line) && !line.includes(']')) skipArray = true;
      continue;
    }
    // JNAV_PROJECT_DIR is jnav's (--project), the user's other variables are not
    if (table === 'mcp_servers.jnav.env' && /^\s*["']?JNAV_PROJECT_DIR["']?\s*=/.test(line)) continue;
    if (table === 'mcp_servers.jnav' && /^\s*env\s*=\s*\{.*\}\s*$/.test(line)) {
      const cleaned = line.replace(/\s*["']?JNAV_PROJECT_DIR["']?\s*=\s*("(?:[^"\\]|\\.)*"|'[^']*')\s*,?/, ' ')
        .replace(/,\s*\}/, ' }').replace(/\{\s+/, '{ ').replace(/\s+\}/, ' }');
      if (!/^\s*env\s*=\s*\{\s*\}\s*$/.test(cleaned)) own.push(cleaned);
      continue;
    }
    own.push(line);
  }
  if (remove && !found) return { text };
  const rest = out.join(eol).replace(/\s+$/, '');
  if (remove) return { text: bom + (rest ? rest + eol : '') };
  const block = ['[mcp_servers.jnav]', `command = ${tomlString(server.command)}`, `args = [${server.args.map(tomlString).join(', ')}]`];
  if (server.env) {
    // into the user's env where there is one: a second env would make the file invalid
    const pairs = Object.entries(server.env).map(([k, v]) => `${k} = ${tomlString(v)}`);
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
  return { text: bom + (rest ? rest + eol + eol : '') + [...block, ...kept].join(eol) + eol };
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
  if (remove) {
    if (!servers || !('jnav' in servers)) return { text };
    delete servers.jnav;
    if (Object.keys(servers).length === 0) delete obj.mcpServers;
  } else {
    // the user's own keys of the entry (timeout, env) stay; command and args are jnav's, and so is JNAV_PROJECT_DIR
    const old = servers && servers.jnav && typeof servers.jnav === 'object' && !Array.isArray(servers.jnav) ? servers.jnav : {};
    const entry = { ...old, command: server.command, args: server.args };
    const env = { ...(old.env && typeof old.env === 'object' ? old.env : {}) };
    delete env.JNAV_PROJECT_DIR;
    Object.assign(env, server.env || {});
    if (Object.keys(env).length) entry.env = env;
    else delete entry.env;
    if (servers && JSON.stringify(servers.jnav) === JSON.stringify(entry)) return { text };
    obj.mcpServers = servers || {};
    obj.mcpServers.jnav = entry;
  }
  const indent = (/\n([ \t]+)\S/.exec(body) || [null, '  '])[1];
  const eol = eolOf(body);
  return { text: bom + JSON.stringify(obj, null, indent).replace(/\n/g, eol) + eol };
}

// ---- Claude Code: through its CLI, which owns ~/.claude.json (never written here) ----

function quoteForCmd(a) {
  return /[\s&|<>^()",;=]/.test(a) ? `"${a}"` : a;
}

function runClaude(exe, args) {
  if (IS_WIN && /\.(cmd|bat)$/i.test(exe)) {
    // a .cmd runs through cmd.exe, where % cannot be escaped and " ends a quoted argument
    if (args.some((a) => a.includes('"') || a.includes('%'))) return { status: -1, stderr: 'an argument contains " or %' };
    return spawnSync([exe, ...args].map(quoteForCmd).join(' '), { shell: true, encoding: 'utf8', windowsHide: true });
  }
  return spawnSync(exe, args, { encoding: 'utf8', windowsHide: true });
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

function fileStep(agent, file, edit, what, remove, entryForHand) {
  const before = readText(file);
  if (before !== null && typeof before === 'object') {
    return { agent, kind: 'print', text: `${file}: not changed, it cannot be read (${before.error})` };
  }
  const text = before === null ? '' : before;
  const r = edit(text);
  if (r.refuse) {
    return { agent, kind: 'print', text: `${file}: not changed, ${r.refuse}; `
      + (remove ? 'remove the jnav entry yourself' : entryForHand ? `add this yourself:\n${entryForHand.replace(/^/gm, '      ')}` : 'see the README') };
  }
  if (r.same || r.text === text) {
    return { agent, kind: 'same', text: `${file}: ${r.note || (remove ? `no ${what}` : 'up to date')}` };
  }
  const verb = remove ? 'remove' : before && before.includes('jnav') ? 'update' : 'add';
  return { agent, kind: 'write', file, before, after: r.text, text: `${file}: ${verb} the ${what}` };
}

function plan(o, ctx) {
  const server = { command: stableNode(), args: [ctx.launcher, 'mcp'] };
  if (o.project) server.env = { JNAV_PROJECT_DIR: o.project };
  const claudeExe = onPath('claude');
  const found = agents(os.homedir()).filter((a) => (o.agents.length
    ? o.agents.includes(a.id)
    : exists(a.dir) || (a.id === 'claude' && claudeExe)));
  const steps = [];
  for (const a of found) {
    if (a.mcp.kind === 'claude') {
      const args = o.remove ? CLAUDE_REMOVE : claudeAddArgs(server);
      if (claudeExe) steps.push({ agent: a, kind: 'claude', exe: claudeExe, args, text: `run: ${shown(args)}` });
      else steps.push({ agent: a, kind: 'print', text: `the claude command is not on PATH; run this yourself:\n      ${shown(args)}` });
    } else {
      const toml = a.mcp.kind === 'toml';
      const hand = toml ? tomlEdit('', server, false).text : JSON.stringify({ mcpServers: { jnav: server } }, null, 2);
      steps.push(fileStep(a, a.mcp.file, (t) => (toml ? tomlEdit(t, server, o.remove) : jsonEdit(t, server, o.remove)),
        'jnav MCP server', o.remove, hand));
    }
    if (a.instructions) {
      steps.push(fileStep(a, a.instructions, (t) => instructionsEdit(t, ctx.instructions, o.remove), 'jnav instruction block', o.remove, null));
      if (a.id === 'gigacode' && !o.remove) {
        steps.push({ agent: a, kind: 'print', text: 'GigaCode does not document its instruction file: GIGACODE.md is assumed; '
          + 'if the agent does not call jnav, add the block where it reads instructions' });
      }
    } else if (!o.remove) {
      steps.push({ agent: a, kind: 'print', text: 'has no user-level instruction file: if the agent does not call jnav, add the block from `jnav mcp-config` to its rules' });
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

function ask(question) {
  return new Promise((resolve) => {
    const rl = readline.createInterface({ input: process.stdin, output: process.stdout });
    let answered = false;
    rl.on('close', () => answered || resolve(false)); // Ctrl+D, Ctrl+C
    rl.question(question, (answer) => {
      answered = true;
      rl.close();
      resolve(/^\s*(y|yes|)\s*$/i.test(answer));
    });
  });
}

async function init(args, ctx) {
  const o = parse(args, ctx.userPath);
  const say = (s) => process.stdout.write(s + '\n');
  if (!o.remove && !o.dryRun && ctx.launcher.split(/[\\/]/).includes('_npx')) {
    process.stderr.write('jnav: jnav init writes the path of this jnav into the agents\' settings, and this one is in the npx cache, '
      + 'which can be cleared. Install it first: npm install -g @mswindu/jnav\n');
    process.exit(2);
  }
  if (o.project && !exists(o.project)) process.stderr.write(`jnav: warning: not a directory: ${o.project}\n`);
  const { found, steps, server } = plan(o, ctx);
  if (found.length === 0) {
    say('No supported agent found: Claude Code (~/.claude or `claude` on PATH), Codex (~/.codex), Gemini CLI (~/.gemini), '
      + 'Qwen Code (~/.qwen), GigaCode (~/.gigacode), Cursor (~/.cursor).');
    say(`Set one up anyway with \`jnav init --agent <${AGENT_IDS.join('|')}>\`, or use \`jnav mcp-config\` for other clients.`);
    return;
  }
  say(o.remove ? 'jnav init --remove: take jnav out of these agents:' : 'jnav init: register the jnav MCP server and its instructions for these agents:');
  for (const a of found) {
    say(`  ${a.name}`);
    for (const s of steps.filter((x) => x.agent === a)) say(`    ${s.text}`);
  }
  if (!o.remove && o.project) say(`The entries pin ${o.project}: every project of these agents searches there.`);
  if (!o.remove && /[\\/](Cellar|\.nvm|\.volta|\.fnm|fnm_multishells|nodenv|\.asdf|n[\\/]versions)[\\/]/.test(server.command)) {
    say(`Note: ${server.command} belongs to one Node version; run \`jnav init\` again after upgrading Node.`);
  }
  const todo = steps.filter((s) => s.kind === 'write' || s.kind === 'claude');
  if (todo.length === 0) {
    say('Nothing to change.');
    return;
  }
  if (o.dryRun) {
    say('Dry run: nothing was changed.');
    return;
  }
  if (!o.yes) {
    if (!process.stdin.isTTY || !process.stdout.isTTY) {
      say(`Nothing was changed. Run \`jnav init${o.remove ? ' --remove' : ''} --yes\` to apply.`);
      process.exitCode = 1;
      return;
    }
    if (!(await ask('Apply? [Y/n] '))) {
      say('Nothing was changed.');
      return;
    }
  }
  let failed = false;
  for (const s of todo) {
    let r;
    try {
      r = apply(s);
    } catch (e) {
      r = { ok: false, text: `failed: ${e.message}` };
    }
    failed = failed || !r.ok;
    say(`  ${s.agent.name}: ${s.text.split('\n')[0]} - ${r.text}`);
  }
  if (failed) process.exitCode = 1;
  say(o.remove ? 'Done. Restart the agents.' : 'Done. Restart the agents; in a project, `jnav trust` and `jnav status` get the dependencies ready.');
}

module.exports = { init, instructionsEdit, tomlEdit, jsonEdit };
