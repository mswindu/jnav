// How much of the code the tests run: the core by JaCoCo, the launcher by Node. A report, never a threshold.
// Needs Node.js 22.5+. Usage: node tools/coverage.mjs [--badge <file>] [--report <file>]
//   --badge    write the number of the core for https://img.shields.io/endpoint (.github/workflows/coverage.yml checks its form)
//   --report   write the whole table there too (in GitHub Actions it also goes to the summary of the run)
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');

/** Files of a JaCoCo XML report: {name, lines: {covered, total}, branches: {covered, total}}. */
export function jacoco(xml) {
  const files = [];
  for (const [, pkg, body] of xml.matchAll(/<package name="([^"]*)">(.*?)<\/package>/gs)) {
    for (const [, file, counters] of body.matchAll(/<sourcefile name="([^"]*)">(.*?)<\/sourcefile>/gs)) {
      const counter = (type) => {
        const m = new RegExp(`<counter type="${type}" missed="(\\d+)" covered="(\\d+)"/>`).exec(counters);
        return m ? { covered: Number(m[2]), total: Number(m[1]) + Number(m[2]) } : { covered: 0, total: 0 };
      };
      files.push({ name: `${pkg}/${file}`.replace(/^dev\/jnav\//, ''), lines: counter('LINE'), branches: counter('BRANCH') });
    }
  }
  return files;
}

/** The same from an lcov file, as Node's test runner writes it. */
export function lcov(text) {
  return text.split('end_of_record').filter((r) => r.includes('SF:')).map((record) => {
    const value = (key) => Number(new RegExp(`^${key}:(\\d+)`, 'm').exec(record)?.[1] ?? 0);
    return {
      name: /^SF:(.*)$/m.exec(record)[1].trim().replaceAll('\\', '/'),
      lines: { covered: value('LH'), total: value('LF') },
      branches: { covered: value('BRH'), total: value('BRF') },
    };
  });
}

/** Rounded down: 89.97% is not 90%. */
export function percent({ covered, total }) {
  if (total === 0) throw new Error('nothing was measured');
  return (Math.floor((covered * 1000) / total) / 10).toFixed(1);
}

export const sum = (files, what) => files.reduce((a, f) => ({ covered: a.covered + f[what].covered, total: a.total + f[what].total }), { covered: 0, total: 0 });

/** See https://shields.io/badges/endpoint-badge. */
export function badge(files) {
  const lines = percent(sum(files, 'lines'));
  const color = lines >= 90 ? 'brightgreen' : lines >= 80 ? 'green' : lines >= 60 ? 'yellow' : 'red';
  return { schemaVersion: 1, label: 'core coverage', message: `${lines}%`, color };
}

/** Markdown: the totals, then each file, the one with the most lines that no test runs first. */
export function report(core, launcher) {
  const cell = (c) => (c.total === 0 ? '-' : `${percent(c)}%`);
  const total = (title, files) => `| ${title} | ${cell(sum(files, 'lines'))} | ${cell(sum(files, 'branches'))} |`;
  const missed = (f) => f.lines.total - f.lines.covered;
  const files = [...core, ...launcher].sort((a, b) => missed(b) - missed(a) || a.name.localeCompare(b.name));
  return ['## Test coverage', '', '| | Lines | Branches |', '|---|---|---|', total('Core (Java)', core), total('Launcher (Node.js)', launcher), '',
    '<details><summary>By file</summary>', '', '| File | Lines not run | Lines | Branches |', '|---|---|---|---|',
    ...files.map((f) => `| ${f.name} | ${missed(f)} | ${cell(f.lines)} | ${cell(f.branches)} |`), '', '</details>', ''].join('\n');
}

function run(command, args, options) {
  const r = spawnSync(command, args, { stdio: 'inherit', ...options });
  if (r.error) throw r.error;
  if (r.status !== 0) throw new Error(`${command} exited with code ${r.status}`);
}

function main(args) {
  const option = (name) => (args.includes(name) ? args[args.indexOf(name) + 1] : null);
  // mvn is a .cmd on Windows, which only a shell starts
  run('mvn -B -q test -Pcoverage', [], { cwd: path.join(root, 'core'), shell: true });
  const core = jacoco(fs.readFileSync(path.join(root, 'core', 'target', 'site', 'jacoco', 'jacoco.xml'), 'utf8'));

  const out = path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'jnav-coverage-')), 'lcov.info');
  const tests = fs.readdirSync(path.join(root, 'tools')).filter((f) => f.endsWith('.test.mjs')).map((f) => `tools/${f}`);
  run(process.execPath, ['--test', '--experimental-test-coverage', '--test-coverage-include=npm/bin/*.js',
    '--test-reporter=dot', '--test-reporter-destination=stdout', '--test-reporter=lcov', `--test-reporter-destination=${out}`, ...tests], { cwd: root });
  const launcher = lcov(fs.readFileSync(out, 'utf8'));
  fs.rmSync(out);
  fs.rmdirSync(path.dirname(out));

  const text = report(core, launcher);
  console.log(`\n${text}`);
  if (option('--report')) fs.writeFileSync(option('--report'), text);
  if (option('--badge')) fs.writeFileSync(option('--badge'), `${JSON.stringify(badge(core))}\n`);
  if (process.env.GITHUB_STEP_SUMMARY) fs.appendFileSync(process.env.GITHUB_STEP_SUMMARY, text);
}

if (process.argv[1] && fs.realpathSync(process.argv[1]) === fileURLToPath(import.meta.url)) main(process.argv.slice(2));
