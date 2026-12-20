// Compares the answers of two versions of jnav on real libraries: run it before calling a change of the answers done.
// Usage: node tools/regress.mjs [--report <file>] [base] [current]
// base, current: a git ref (cloned and built in core/target/regress, kept there for the next run) or the path of a jnav.js.
// Default: the commit where this branch left origin/main, and this source tree, which is built first (without tests).
// --report: write the complete report to this file; the one on stdout lists only the first changes.
// Exit code: 0 not worse, 1 worse, 2 the versions could not be compared.
// Both run on the same JDK (JNAV_JAVA_HOME chooses it) and the libraries of testprojects/libraries, each with an empty cache.
import { spawn, spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import { CannotCompare, compare, report } from './regress/compare.mjs';
import { CLASSES, EXISTING, MINIMUM, NOT_JAVA, RESOLVED, invented } from './regress/questions.mjs';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const project = path.join(root, 'testprojects', 'libraries');
const ANSWER_TIMEOUT_MS = 120_000;
/** Between attempts to resolve the project: a repository may be unreachable for a moment. */
const RETRY_MS = Number(process.env.JNAV_REGRESS_RETRY_MS ?? 10_000);
/** What decides about the answers, and what asks for them. */
const COMPARED = ['core', 'npm', 'testprojects/libraries', 'tools/regress.mjs', 'tools/regress'];

function remove(dir) {
  try {
    fs.rmSync(dir, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
  } catch (e) {
    console.error(`Could not delete ${dir}: ${e.message}`);
  }
}

// ---- versions ----

const git = (...args) => spawnSync('git', ['-C', root, ...args], { encoding: 'utf8' });

function commitOf(ref) {
  const r = git('rev-parse', '--verify', '--quiet', '--end-of-options', `${ref}^{commit}`);
  if (r.status !== 0) throw new CannotCompare(`${ref} is neither a jnav.js nor a commit of this repository`);
  return r.stdout.trim();
}

function defaultBase() {
  const r = git('merge-base', 'HEAD', 'origin/main');
  if (r.status !== 0) throw new CannotCompare('no common commit with origin/main: name the base, e.g. a tag');
  return r.stdout.trim();
}

const describe = (commit) => git('show', '-s', '--format=%h %s (%cs)', commit).stdout.trim();

/** Whether the files that matter are those of the commit. */
function sameAs(commit) {
  return git('diff', '--quiet', commit, '--', ...COMPARED).status === 0
    && git('ls-files', '--others', '--exclude-standard', '--', ...COMPARED).stdout.trim() === '';
}

function must(what, command, args, cwd) {
  console.error(`${what}...`);
  const r = spawnSync(command, args, { cwd, encoding: 'utf8', maxBuffer: 1 << 28 });
  if (r.status !== 0) {
    const output = `${r.error ?? ''}${r.stdout ?? ''}${r.stderr ?? ''}`.trim().split('\n').slice(-30).join('\n');
    throw new CannotCompare(`${what}: failed\n${output}`);
  }
}

/** The jnav.js of a commit, built if it is not there from an earlier run. */
function build(commit) {
  const builds = path.join(root, 'core', 'target', 'regress');
  const done = path.join(builds, commit);
  if (!fs.existsSync(done)) {
    fs.mkdirSync(builds, { recursive: true });
    // under another name until it is complete: an interrupted build must not be taken for this version
    const dir = fs.mkdtempSync(path.join(builds, 'unfinished-'));
    try {
      must(`Getting ${commit}`, 'git', ['clone', '--quiet', '--no-checkout', root, dir]);
      must(`Checking out ${commit}`, 'git', ['-C', dir, 'checkout', '--quiet', '--detach', commit]);
      must(`Building ${describe(commit)}`, process.execPath, [path.join(dir, 'tools', 'build.mjs'), '--skip-tests'], dir);
      fs.renameSync(dir, done);
    } catch (e) {
      remove(dir);
      if (!fs.existsSync(done)) throw e; // else another run has built it meanwhile
    }
  }
  return path.join(done, 'npm', 'bin', 'jnav.js');
}

function version(arg) {
  if (arg.endsWith('.js') && fs.existsSync(arg)) return { name: path.resolve(arg), launcher: path.resolve(arg) };
  const commit = commitOf(arg);
  return { name: describe(commit), launcher: build(commit) };
}

function thisTree() {
  // always: with the jar of an older build the comparison would praise code that was not run
  must('Building this tree', process.execPath, [path.join(root, 'tools', 'build.mjs'), '--skip-tests'], root);
  return { name: `this source tree, on ${describe('HEAD')}`, launcher: path.join(root, 'npm', 'bin', 'jnav.js') };
}

// ---- servers ----

/** One version of jnav with its own cache: the code that one version decompiled must not be shown by the other. */
class Side {
  constructor(role, launcher) {
    this.role = role;
    this.launcher = launcher;
    this.env = { ...process.env, JNAV_NO_CDS: '1' };
    delete this.env.JNAV_CACHE_DIR;
    delete this.env.JNAV_PROJECT_DIR;
    this.newHome();
    this.waiting = new Map();
    this.lastId = 0;
    this.closed = null;
  }

  newHome() {
    if (this.home) remove(this.home);
    this.home = fs.mkdtempSync(path.join(os.tmpdir(), 'jnav-regress-'));
    this.env.JNAV_HOME = this.home;
  }

  run(...args) {
    const r = spawnSync(process.execPath, [this.launcher, ...args], { env: this.env, encoding: 'utf8' });
    return `${r.stdout ?? ''}${r.stderr ?? ''}`;
  }

  /** Has the libraries resolved. Returns the JDK that answers. */
  async resolve() {
    console.error(`Resolving the libraries for the ${this.role}...`);
    let status;
    for (let i = 0; i < 3; i++) {
      if (i > 0) {
        await sleep(RETRY_MS);
        this.newHome(); // jnav keeps a list without the sources that could not be downloaded: that is normal for it
      }
      this.run('trust', project);
      status = this.run('status', '--project', project);
      if (/^- .*: ready$/m.test(status) && status.includes(RESOLVED)) return /^JDK: .*/m.exec(status)?.[0];
    }
    throw new CannotCompare(`${this.role}: the libraries are not resolved ("ready" and "${RESOLVED}" expected):\n${status}`);
  }

  async start() {
    this.child = spawn(process.execPath, [this.launcher, 'mcp', '--project', project], { env: this.env, stdio: ['pipe', 'pipe', 'pipe'] });
    let errors = '';
    this.child.stderr.setEncoding('utf8').on('data', (d) => { errors = (errors + d).slice(-2000); });
    this.child.stdin.on('error', () => {}); // the server is gone: 'close' says so
    this.exit = new Promise((resolve) => this.child.on('close', (code) => {
      this.fail(`the server exited with code ${code}: ${errors}`);
      resolve();
    }));
    let buffer = '';
    this.child.stdout.setEncoding('utf8').on('data', (d) => {
      const lines = (buffer + d).split('\n');
      buffer = lines.pop();
      for (const line of lines) if (line.trim()) this.receive(line);
    });
    await this.request('initialize', { protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name: 'regress', version: '1' } });
    this.send({ method: 'notifications/initialized' });
  }

  receive(line) {
    let message;
    try {
      message = JSON.parse(line);
    } catch {
      this.fail(`not JSON on stdout: ${line.slice(0, 200)}`);
      return;
    }
    this.waiting.get(message.id)?.resolve(message);
  }

  /** Ends all calls, those to come too. */
  fail(reason) {
    this.closed ??= reason;
    for (const { reject } of this.waiting.values()) reject(new CannotCompare(`${this.role}: ${this.closed}`));
  }

  send(message) {
    this.child.stdin.write(JSON.stringify({ jsonrpc: '2.0', ...message }) + '\n');
  }

  async request(method, params) {
    if (this.closed) throw new CannotCompare(`${this.role}: ${this.closed}`);
    const id = ++this.lastId;
    const what = JSON.stringify(params).slice(0, 300);
    const timer = setTimeout(() => this.fail(`no answer in ${ANSWER_TIMEOUT_MS / 1000} s: ${what}`), ANSWER_TIMEOUT_MS);
    try {
      const message = await new Promise((resolve, reject) => {
        this.waiting.set(id, { resolve, reject });
        this.send({ id, method, params });
      });
      if (message.error) throw new CannotCompare(`${this.role}: ${message.error.message}: ${what}`);
      return message.result;
    } finally {
      clearTimeout(timer);
      this.waiting.delete(id);
    }
  }

  async ask(tool, args) {
    const result = await this.request('tools/call', { name: tool, arguments: args });
    // the directory of the cache is another one on each side
    const text = result.content[0].text.replaceAll(this.home, '<home>').replaceAll(this.home.replaceAll('\\', '/'), '<home>');
    return { text, isError: result.isError === true };
  }

  /** Stops the server and deletes its cache. */
  async close() {
    if (this.child && this.child.exitCode === null) {
      this.child.stdin.end();
      const ended = await Promise.race([this.exit.then(() => true), sleep(10_000, false, { ref: false })]);
      // on Windows killing the launcher alone would leave the JVM running
      if (!ended && process.platform === 'win32') spawnSync('taskkill', ['/T', '/F', '/PID', String(this.child.pid)], { stdio: 'ignore', windowsHide: true });
      else if (!ended) this.child.kill();
    }
    remove(this.home);
  }
}

// ---- the command ----

function parseArguments(argv) {
  const args = { report: null, versions: [] };
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === '--report' && argv[i + 1] !== undefined) args.report = argv[++i];
    else if (argv[i].startsWith('-')) throw new CannotCompare(`unknown or incomplete option ${argv[i]}`);
    else args.versions.push(argv[i]);
  }
  if (args.versions.length > 2) throw new CannotCompare('at most two versions: the base and the current one');
  return args;
}

async function main() {
  const args = parseArguments(process.argv.slice(2));
  const [baseArg = defaultBase(), currentArg] = args.versions;
  if (currentArg === undefined && !baseArg.endsWith('.js') && sameAs(commitOf(baseArg))) {
    publish(`## Answers of jnav: nothing to compare\n\nThis tree has the same code and questions as the base, ${describe(commitOf(baseArg))}.\n`);
    return 0;
  }
  const base = version(baseArg);
  const current = currentArg === undefined ? thisTree() : version(currentArg);
  const sides = [new Side('base', base.launcher), new Side('current', current.launcher)];
  try {
    const jdks = [];
    for (const side of sides) jdks.push(await side.resolve()); // one after the other: they share ~/.m2
    if (jdks[0] !== jdks[1]) throw new CannotCompare(`different JDKs, set JNAV_JAVA_HOME:\n${jdks.join('\n')}`);
    for (const side of sides) await side.start();
    console.error('Comparing...');
    const result = await compare(...sides, { classes: CLASSES, notJava: NOT_JAVA, existing: EXISTING, invented: invented(), minimum: MINIMUM });
    const names = { base: base.name, current: current.name };
    if (args.report) fs.writeFileSync(args.report, report(result, names));
    publish(report(result, names, { changed: 30, lines: 20, lost: 30 }));
    return result.verdict === 'worse' ? 1 : 0;
  } finally {
    await Promise.all(sides.map((side) => side.close()));
  }
}

/** To stdout and, in GitHub Actions, to the summary of the run. */
function publish(markdown) {
  console.log(markdown);
  if (process.env.GITHUB_STEP_SUMMARY) fs.appendFileSync(process.env.GITHUB_STEP_SUMMARY, markdown + '\n');
}

try {
  process.exitCode = await main();
} catch (e) {
  const message = e instanceof CannotCompare ? e.message : e.stack;
  console.error(`Cannot compare: ${message}`);
  if (process.env.GITHUB_STEP_SUMMARY) fs.appendFileSync(process.env.GITHUB_STEP_SUMMARY, `## Answers of jnav: could not be compared\n\n\`\`\`\`\n${message}\n\`\`\`\`\n`);
  process.exitCode = 2;
}
