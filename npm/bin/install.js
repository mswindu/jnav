'use strict';
// jnav started through npx: the agents need a path that lasts, so the commands about them run from a global install.
const { spawnSync } = require('node:child_process');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { name, version } = require('../package.json');

/** A launcher in the npx cache, which npm clears. */
function inNpxCache(launcher) {
  return launcher.split(/[\\/]/).includes('_npx');
}

/**
 * Runs the npm that started this jnav: npm names its own script for the programs npx runs. Never `npm` by name: npx puts
 * node_modules/.bin of the current project first on PATH, so a project could bring an npm of its own. Nor do the settings
 * of the project apply (its .npmrc could name a registry with another jnav): npm runs in the home directory, without the
 * npm_config_* variables in which the npm before handed them on. It reads the user's own settings again.
 */
function npm(args, stdio) {
  const cli = process.env.npm_execpath ? path.join(path.dirname(process.env.npm_execpath), 'npm-cli.js') : '';
  if (!path.isAbsolute(cli) || !fs.existsSync(cli)) return { status: 1, stdout: '' };
  const env = Object.fromEntries(Object.entries(process.env).filter(([k]) => !k.startsWith('npm_config_')));
  return spawnSync(process.execPath, [cli, ...args], { cwd: os.homedir(), env, encoding: 'utf8', windowsHide: true, stdio });
}

/** The globally installed jnav: { launcher, version }, or null. */
function installed() {
  const r = npm(['root', '-g'], ['ignore', 'pipe', 'ignore']);
  if (r.status !== 0 || !r.stdout.trim()) return null;
  const dir = path.join(r.stdout.trim(), ...name.split('/'));
  try {
    return { launcher: path.join(dir, 'bin', 'jnav.js'), version: JSON.parse(fs.readFileSync(path.join(dir, 'package.json'), 'utf8')).version };
  } catch (_) {
    return null;
  }
}

/** Whether version {@code a} is older than {@code b}; a pre-release is not told apart from its release. */
function older(a, b) {
  const numbers = (v) => v.split('-')[0].split('.').map(Number);
  const [x, y] = [numbers(a), numbers(b)];
  const i = [0, 1, 2].find((n) => x[n] !== y[n]);
  return i !== undefined && x[i] < y[i];
}

/** Runs a command of the installed jnav in this terminal; returns its exit code. */
function run(jnav, args) {
  const r = spawnSync(process.execPath, [jnav.launcher, ...args], { stdio: 'inherit' });
  return r.status === null ? 1 : r.status;
}

/**
 * {@code jnav init} of the global install, installed first if the user agrees (or updated, if it is older than this one).
 * @param user asks the questions, see questions() in init.js; null without a terminal
 * @returns the exit code
 */
async function initInstalled(args, user) {
  const command = `npm install -g ${name}@${version}`;
  let jnav = installed();
  if (!jnav || older(jnav.version, version)) {
    if (!user) {
      process.stderr.write(`jnav: agents need a jnav at a path that lasts, and npx keeps this one in a cache. ${jnav
        ? `The installed one is older (${jnav.version}). Update it` : 'Install it'} first: ${command}\n`);
      return 2;
    }
    process.stdout.write(jnav ? `jnav ${jnav.version} is installed, this is ${version}.\n`
      : 'The agents start jnav themselves, so it has to be installed, not only run through npx.\n');
    if (!(await user.ask(`Run \`${command}\`? [Y/n] `))) {
      process.stdout.write('Nothing was changed.\n');
      return 1;
    }
    user.close(); // npm and the installed jnav read the terminal from here on
    const r = npm(['install', '-g', `${name}@${version}`], 'inherit');
    jnav = r.status === 0 ? installed() : null;
    if (!jnav) {
      process.stderr.write(`jnav: npm could not install jnav: see its message above, if any, or run it yourself: ${command}\n`
        + 'With EACCES: npm may not write to the system directory of Node.js; see "npm install -g fails" in\nhttps://github.com/mswindu/jnav/blob/main/docs/troubleshooting.md\n');
      return 1;
    }
  }
  if (user) user.close();
  return run(jnav, ['init', ...args]);
}

module.exports = { inNpxCache, installed, older, run, initInstalled };
