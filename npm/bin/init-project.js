'use strict';
// The project part of `jnav init`: which builds are in the directories, may jnav run them, and their dependencies.
// The core finds and resolves the builds (dev.jnav.ops.InitOps); it answers in JSON lines.
const { spawn, spawnSync } = require('node:child_process');
const path = require('node:path');
const { progress } = require('./progress.js');

const MAX_SHOWN = 10;
const MANY_BUILDS = 4;

function parseLines(text) {
  return text.split('\n').filter((l) => l.trim()).map((l) => JSON.parse(l));
}

function showBuilds(builds, say) {
  for (const b of builds.slice(0, MAX_SHOWN)) say(`    ${b.tool}: ${b.root}${b.trusted ? ' (allowed)' : ''}`);
  if (builds.length > MAX_SHOWN) say(`    ... and ${builds.length - MAX_SHOWN} more`);
}

/**
 * Asks the core about the directories; runs no build.
 * @returns { dirs: [{dir, trusted, tooBroad, builds}], broadTrust: [{path, reason}] }, see InitOps.probe
 */
function probe(core, dirs) {
  const c = core(['init-probe', ...dirs]);
  const r = spawnSync(c.command, c.args, { encoding: 'utf8', windowsHide: true, maxBuffer: 64 * 1024 * 1024 });
  if (r.error || r.status !== 0) {
    throw new Error(`cannot look for builds: ${r.error ? r.error.message : String(r.stderr).trim() || `exit code ${r.status}`}`);
  }
  const lines = parseLines(r.stdout);
  return { dirs: lines.filter((l) => l.dir), broadTrust: lines.flatMap((l) => l.broadTrust || []) };
}

/**
 * Shows the builds of each directory.
 * @param folder the directories themselves are to be allowed (--trust-folder), not the builds found now
 * @returns { dirs: with builds to resolve, builds: how many are in them, pending: [{dir, paths}] to be allowed, refused: directories that cannot be }
 */
function look(core, dirs, folder, say) {
  const result = { dirs: [], builds: 0, pending: [], refused: [] };
  for (const p of probe(core, dirs).dirs) {
    if (p.tooBroad) {
      say(`Project: ${p.dir} cannot be allowed as a whole: ${p.tooBroad}.`);
      if (p.builds.length) say('  Projects in it, for example:');
      showBuilds(p.builds, say);
      say(`  Choose one: jnav init ${p.builds.length ? `"${p.builds[0].root}"` : '<project>'}`);
      result.refused.push(p.dir);
      continue;
    }
    if (p.builds.length === 0) {
      say(`Project: no Gradle or Maven build in ${p.dir}. For a project: jnav init <project>`);
      if (folder && !p.trusted) result.pending.push({ dir: p.dir, paths: [p.dir] });
      if (!folder) result.refused.push(p.dir);
      continue;
    }
    say(`Project: ${p.dir}`);
    showBuilds(p.builds, say);
    result.dirs.push(p.dir);
    result.builds += p.builds.length;
    for (const b of p.builds.filter((x) => x.tooBroad && !x.trusted)) {
      say(`  ${b.root} cannot be allowed here: ${b.tooBroad}. To allow it anyway: jnav trust "${b.root}" --force`);
      result.refused.push(p.dir);
    }
    let paths = p.builds.filter((b) => !b.trusted && !b.tooBroad).map((b) => b.root);
    // in a module the build's root lies above the directory: trusting the module alone would allow nothing
    const inBuild = path.relative(p.dir, p.builds[0].root).startsWith('..');
    if (folder && !inBuild) paths = p.trusted ? [] : [p.dir];
    if (paths.length) result.pending.push({ dir: p.dir, paths });
  }
  return result;
}

/** Says what allowing means; returns the question. */
function question(pending, folder, say) {
  const paths = [...new Set(pending.flatMap((p) => p.paths))];
  if (folder) {
    say('jnav will run Gradle/Maven for every project in there, also for those that appear later: this runs their build code.');
    return `Allow jnav to run everything in ${paths.join(', ')}? [Y/n] `;
  }
  say('jnav runs Gradle/Maven there to read the dependency lists. This runs the project\'s build code; nothing is built.');
  if (paths.length >= MANY_BUILDS) {
    say(`${paths.length} builds are resolved one after another, which can take long. To start with one project: jnav init "${paths[0]}"`);
  }
  return `Allow jnav to run ${paths.length === 1 ? 'this build' : `these ${paths.length} builds`}? [Y/n] `;
}

/** The core writes its hints for an agent that passes them on; here the user reads them. */
function forUser(message) {
  return message.replace(/(^|[.!?] )Ask the user to (\w)/g, (m, before, c) => before + c.toUpperCase())
    .replace(/\bask the user to /g, '').replace(/\bor to (run|allow|download)\b/g, 'or $1');
}

function describe(e) {
  const jars = `${e.jars} jars, ${e.sources} with sources`;
  switch (e.status) {
    case 'resolving': return `resolving with ${e.tool}...`;
    case 'ready': return `ready: ${jars}`;
    case 'incomplete': return `ready with gaps: ${jars}; ${forUser(e.message)}`;
    case 'untrusted': return `jnav is not allowed to run ${e.tool}${e.jars ? `; an older list is used (${jars})` : ''}`;
    default: return `FAILED: ${forUser(e.message)}`;
  }
}

/**
 * The advice of a build's failure, or a reference to the build that had the same one: in a folder of many repositories
 * they often fail for one reason.
 * @param given the advice printed so far: text without the build's directory -> build
 */
function adviceOf(e, given) {
  const general = e.advice.split(e.root).join('<build>');
  const before = given.get(general);
  if (before === undefined) {
    given.set(general, e.build);
    return forUser(e.advice);
  }
  return `The same as for ${before}${general === e.advice ? '' : `; its directory is "${e.root}"`}.`;
}

/**
 * Allows {@code trust} and resolves the builds of {@code dirs}, showing progress. The core runs as a process of its
 * own, which goes on when the user stops waiting (Ctrl+C) or closes the terminal: its result is needed anyway.
 * @param builds how many builds are in the directories
 * @param terminal where to show the status line, or null
 * @returns { failed: [build], untrusted: [build], check: what to look up, error: why the core stopped early or could not allow a directory }
 */
function warm(core, { dirs, builds }, trust, terminal, print) {
  const c = core(['warm', ...trust.flatMap((t) => ['--trust', t]), ...dirs]);
  return new Promise((resolve) => {
    const child = spawn(c.command, c.args, { detached: true, windowsHide: true, stdio: ['ignore', 'pipe', 'ignore'] });
    const result = { failed: [], untrusted: [], check: null, error: null };
    let done = false;
    let lastDir = null;
    let resolving = false;
    const advice = new Map();
    const bar = progress(builds, terminal, print);
    const { say } = bar;
    const onInterrupt = () => {
      bar.stop();
      print('\nStopped waiting. The dependencies go on resolving in the background; `jnav status` shows the result.');
      process.exit(130);
    };
    process.on('SIGINT', onInterrupt);

    const receive = (e) => {
      if (e.trusted) say(`  Allowed: ${e.trusted}`);
      if (e.error) result.error = e.error;
      if (e.check) result.check = e.check;
      if (e.done) done = true;
      if (!e.status) return;
      if (e.dir !== lastDir) say(`Dependencies of ${e.dir}:`);
      lastDir = e.dir;
      if (e.status === 'resolving') {
        if (!resolving) say('  The first time can take minutes. Ctrl+C stops waiting, not the work.');
        resolving = true;
        bar.start(e.build, e.tool);
        if (bar.live) return;
      } else {
        bar.finish();
      }
      say(`  ${e.build}  ${describe(e)}`);
      if (e.advice) say(`    ${adviceOf(e, advice)}`);
      if (e.status === 'failed' || e.status === 'untrusted') result[e.status].push(e.build);
    };
    let buffered = '';
    child.stdout.setEncoding('utf8').on('data', (d) => {
      buffered += d;
      const end = buffered.lastIndexOf('\n') + 1;
      parseLines(buffered.slice(0, end)).forEach(receive);
      buffered = buffered.slice(end);
    });
    const finish = (stopped) => {
      process.off('SIGINT', onInterrupt);
      bar.stop();
      if (!done) result.error = stopped;
      resolve(result);
    };
    child.on('error', (e) => finish(`cannot start Java: ${e.message}`));
    child.on('close', (code) => finish(`jnav stopped while resolving (exit code ${code}); \`jnav status\` shows more`));
  });
}

module.exports = { probe, look, question, warm };
