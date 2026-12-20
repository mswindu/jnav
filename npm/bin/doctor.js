'use strict';
// `jnav doctor`: what keeps the agents from using jnav, and the command that fixes it. Changes nothing, runs no build.
const fs = require('node:fs');
const path = require('node:path');
const { version } = require('../package.json');
const { plan, checkServer, showJava, say } = require('./init.js');
const { probe } = require('./init-project.js');
const install = require('./install.js');

function usage(msg) {
  process.stderr.write(`jnav: ${msg}\nUsage: jnav doctor [dir]\n`);
  process.exit(2);
}

async function doctor(args, ctx) {
  if (args.length > 1 || (args[0] || '').startsWith('-')) usage(`unexpected argument: ${args[args.length - 1]}`);
  const dir = args.length ? path.resolve(ctx.userPath(args[0])) : process.cwd();
  if (!fs.existsSync(dir) || !fs.statSync(dir).isDirectory()) usage(`not a directory: ${dir}`);
  if (install.inNpxCache(ctx.launcher)) {
    const jnav = install.installed();
    if (jnav && !install.older(jnav.version, version)) {
      process.exitCode = install.run(jnav, ['doctor', dir]);
      return;
    }
    say(jnav ? `The installed jnav is ${jnav.version}, this is ${version}. Update it: npm install -g @mswindu/jnav@latest, then jnav doctor`
      : 'jnav is not installed, so no agent can start it. Fix: npx -y @mswindu/jnav@latest init');
    process.exitCode = 1;
    return;
  }

  let problems = 0;
  const ok = (text) => say(`  ok       ${text}`);
  const problem = (text, fix) => {
    problems++;
    say(`  PROBLEM  ${text}`);
    if (fix) say(`           Fix: ${fix}`);
  };

  say(`jnav ${version}: ${ctx.launcher}`);
  const java = ctx.findJava();
  if (java.error) problem(java.error, process.env.JNAV_JAVA_HOME ? 'correct or unset JNAV_JAVA_HOME, then jnav init' : 'install a JDK, then jnav init');
  else showJava(java);

  const { found, steps, server } = plan({ agents: [], remove: false, pin: null, keepPin: true }, ctx, java.error ? null : java);
  say('Agents:');
  if (found.length === 0) say('  none of those jnav init knows; for another client compare its entry with `jnav mcp-config`');
  const without = steps.filter((s) => s.mcp && !s.old && !s.foreign && s.kind !== 'same').map((s) => s.agent);
  const chosen = without.length < found.length; // jnav is set up in some agents: the user may not want it in the others
  for (const a of chosen ? without : []) say(`  -        ${a.name}: without jnav; to set it up: jnav init --agent ${a.id}`);
  for (const s of steps) {
    if (s.kind === 'note' || (chosen && without.includes(s.agent))) continue;
    const text = `${s.agent.name}: ${s.problem || s.text}`;
    if (s.kind === 'same') ok(text);
    else if (s.kind === 'print') problem(text); // the text says what to do by hand
    else problem(text, 'jnav init');
    const pin = s.old && s.old.pin;
    if (pin && !fs.existsSync(pin)) problem(`${s.agent.name}: pinned to ${pin}, which does not exist`, 'jnav init (without a pin jnav searches the open project)');
    else if (pin) say(`           pinned to ${pin}: calls without project_dir search there, not in the open project; \`jnav init\` removes the pin`);
  }

  if (!java.error) {
    say(`Project ${dir}:`);
    const { dirs: [project], broadTrust } = probe((a) => ctx.coreCommand(java, a), [dir]);
    if (project.tooBroad) say(`  ${project.tooBroad}: run jnav doctor in a project`);
    else if (project.builds.length === 0) say('  no Gradle or Maven build here');
    else for (const b of project.builds) showBuild(b, ok, problem);
    for (const t of broadTrust) {
      problem(`${t.path} is trusted, ${t.reason}: every project in it may run its build code`, `jnav untrust ${quoted(t.path)}`);
    }

    say('MCP server:');
    const reason = await checkServer(ctx, server, null);
    if (reason) problem(`started as an agent starts it, it does not work: ${reason}`);
  }
  say(problems ? `${problems} problem(s) found.` : 'No problems found. If an agent still has no jnav tools, restart it.');
  if (problems) process.exitCode = 1;
}

/** A path in a command to copy: in cmd the backslash of "C:\\" would escape the quote. */
function quoted(p) {
  return `"${p.replace(/\\$/, '/')}"`;
}

function showBuild(b, ok, problem) {
  const text = `${b.tool} build ${b.root}`;
  const fix = `jnav init "${b.root}"`;
  // no problem to fix for sure: a task of the build may make them, or a build file names a jar that nobody needs
  const missing = b.missingJars && b.missingJars.length ? `; jars it names do not exist (yet): ${b.missingJars.join(', ')}` : '';
  if (b.list === 'ready') ok(`${text}: dependencies resolved${b.trusted ? '' : '; jnav may not run it, so after a change of the build files they go out of date'}${missing}`);
  else if (!b.trusted && b.tooBroad) {
    problem(`${text}: jnav may not run it, and ${b.tooBroad}`, `remove its build files if they are there by mistake, else jnav trust ${quoted(b.root)} --force`);
  } else if (!b.trusted) problem(`${text}: jnav may not run it`, fix);
  else if (b.list === 'gaps') problem(`${text}: some dependencies were not resolved`, `${fix} (tries again and shows why)`);
  else problem(`${text}: the dependencies are not resolved yet, or that failed`, `${fix} (shows why)`);
}

module.exports = { doctor };
