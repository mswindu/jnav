// Asks two versions of jnav the same questions and judges the answers of the newer one by those of the other, the base.
import { setTimeout as sleep } from 'node:timers/promises';
import { INCOMPLETE, changedLines, findsMember, mentions, outline, problems, saysNotFound, showsCode, showsLines, suggestions, unsettled } from './answers.mjs';
import { MUTATIONS } from './questions.mjs';

/** The answers cannot be compared: neither a success nor a regression. */
export class CannotCompare extends Error {}

/** How often an answer that is not final is asked for again. */
const REPEATS = 20;

const isJavaName = (name) => /^[a-z][\w$]*$/.test(name);
const shortName = (type) => type.split('.').filter((part) => /^[A-Z]/.test(part)).join('.');
const compileError = (type, name, args) => `[ERROR] /w/App.java:[5,9] cannot find symbol\n  symbol:   method ${name}(${args})\n  location: class ${type}\n`;

/** @param questions see {@link Comparison}; `base` and `current` have ask(tool, args) -> {text, isError} */
export async function compare(base, current, questions, { pause = 1500 } = {}) {
  return new Comparison(base, current, questions, pause).run();
}

/**
 * questions: classes and notJava (full names), existing ({tool, args}), invented (rows of invented.txt),
 * minimum ({members, misspelled: {kind: n}}): with fewer questions nothing is proved.
 */
class Comparison {
  constructor(base, current, questions, pause) {
    Object.assign(this, { base, current, questions, pause });
    this.metrics = new Map();
    this.failures = []; // what makes the current version worse
    this.lost = []; // single names behind a worse number
    this.changed = []; // answers about existing things that differ
    this.size = { base: 0, current: 0 };
    this.time = { base: 0, current: 0 };
    this.asked = 0;
    this.existingAsked = 0;
  }

  async run() {
    const { classes, notJava, existing, invented, minimum } = this.questions;
    const members = new Map();
    for (const type of [...classes, ...notJava]) members.set(type, await this.outlines(type));
    for (const question of existing) await this.existing(question.tool, question.args);
    for (const [type, names] of members) for (const name of names) await this.member(type, name);
    this.atLeast('existing members', this.questionsOf('existing members found'), minimum.members);
    for (const type of classes) await this.misspelled(type, members.get(type));
    for (const [kind, least] of Object.entries(minimum.misspelled)) {
      this.atLeast(kind, this.questionsOf(`${kind}: right name in the first 3`), least);
    }
    for (const row of invented) await this.invented(row);

    for (const m of this.metrics.values()) {
      // nothing is worse than 0: such a number checks nothing
      if (m.judged && m.base === 0) throw new CannotCompare(`${m.name}: the base has 0: are its answers still understood by tools/regress/answers.mjs?`);
      if (isWorse(m)) this.failures.push(`${m.name}: ${m.current} of ${m.questions}, the base has ${m.base}`);
    }
    return {
      verdict: this.failures.length === 0 ? 'not worse' : 'worse',
      failures: this.failures, metrics: [...this.metrics.values()], lost: this.lost, changed: this.changed,
      size: this.size, time: this.time, asked: this.asked, existingAsked: this.existingAsked,
    };
  }

  // ---- asking ----

  /** The answers of both; what is wrong with the current one by itself is noted. */
  async ask(tool, args) {
    const question = `${tool} ${JSON.stringify(args)}`;
    const [base, current] = await Promise.all([this.settled('base', question, tool, args), this.settled('current', question, tool, args)]);
    this.asked++;
    for (const problem of problems(current, base)) this.failures.push(`${question}: ${problem}`);
    if (findsMember(base.text) && saysNotFound(current.text)) this.failures.push(`${question}: not found any more`);
    return { question, base: base.text, current: current.text };
  }

  async settled(side, question, tool, args) {
    for (let i = 0; i < REPEATS; i++) {
      const start = performance.now();
      const answer = await this[side].ask(tool, args);
      this.time[side] += performance.now() - start;
      if (INCOMPLETE.test(answer.text)) throw new CannotCompare(`${side}: ${question}: the answer says that results may be incomplete`);
      if (!unsettled(answer.text)) return answer;
      await sleep(this.pause);
    }
    throw new CannotCompare(`${side}: ${question}: the class is still not decompiled after ${REPEATS} calls`);
  }

  /** A question about something that exists, or surely does not: the answers should be the same, or the change explained. */
  async existing(tool, args) {
    const answers = await this.ask(tool, args);
    this.existingAsked++;
    this.size.base += answers.base.length;
    this.size.current += answers.current.length;
    if (answers.base !== answers.current) this.changed.push({ question: answers.question, lines: changedLines(answers.base, answers.current) });
    return answers;
  }

  // ---- the kinds of questions ----

  /** Asks for the class as a whole. Returns the names of its methods that either side knows. */
  async outlines(type) {
    // first, and long enough to have the class decompiled: the outline of a class that is not depends on the time that takes
    const source = await this.existing('java_source', { name: type, from_line: 1, to_line: 60 });
    this.count('classes with source', showsLines(source.base), showsLines(source.current), source.question);
    const names = new Set();
    for (const args of [{ query: type }, { query: type, all_members: true }]) {
      const answers = await this.existing('java_lookup', args);
      const base = outline(answers.base);
      const current = outline(answers.current);
      // private methods are not collected: they need not be found or suggested
      if (!args.all_members) for (const o of [base, current]) for (const name of [...(o?.shown ?? []), ...(o?.named ?? [])]) names.add(name);
      if (base && !current) this.failures.push(`${answers.question}: no outline any more`);
      if (base && current && !current.whole && current.shown.size < base.shown.size / 2) {
        this.failures.push(`${answers.question}: methods with a signature: ${current.shown.size}, the base has ${base.shown.size}`);
      }
    }
    names.delete(shortName(type).split('.').at(-1)); // the constructor
    if (names.size === 0) throw new CannotCompare(`${type}: no methods found in the outlines: are they still understood by tools/regress/answers.mjs?`);
    return names;
  }

  async member(type, name) {
    const { question, base, current } = await this.existing('java_lookup', { query: `${type}.${name}` });
    this.count('existing members found', findsMember(base), findsMember(current), question);
    this.count('existing members with code', showsCode(base), showsCode(current), question);
  }

  async misspelled(type, names) {
    for (const right of names) {
      if (!isJavaName(right)) continue;
      for (const [kind, misspell] of Object.entries(MUTATIONS)) {
        const wrong = misspell(right);
        if (wrong === null || names.has(wrong)) continue;
        const { base, current } = await this.ask('java_lookup', { query: `${type}.${wrong}` });
        // the wrong name may exist too: a private or an inherited method; ask() has seen to it that it is still found
        if (findsMember(base) || findsMember(current)) continue;
        if (!saysNotFound(base) && !saysNotFound(current)) continue; // the name of something else, such as a nested class
        this.suggested(kind, `${type}.${wrong}`, [right], base, current);
      }
    }
  }

  async invented({ set, type, simpleType, name, args, right }) {
    const forms = {
      'compile error': ['java_explain_error', { compiler_output: compileError(type, name, args) }],
      'full class name': ['java_lookup', { query: `${type}.${name}` }],
      'simple class name': ['java_lookup', { query: `${simpleType}.${name}` }],
    };
    for (const [form, question] of Object.entries(forms)) {
      const { base, current } = await this.ask(...question);
      if (set === 'none') {
        // more suggestions here are the price of better ones elsewhere: shown, for a person to weigh
        this.count(`no counterpart, ${form}: something suggested`, suggestions(base).length > 0, suggestions(current).length > 0, null, false);
      } else {
        this.suggested(`invented (${set === 'blind' ? 'blind' : 'tuned'}), ${form}`, `${type}.${name}`, right, base, current);
      }
    }
  }

  // ---- counting ----

  suggested(kind, wrong, right, base, current) {
    const rank = (text) => suggestions(text).findIndex((name) => right.includes(name));
    const inFirst3 = (text) => rank(text) >= 0 && rank(text) < 3;
    const anywhere = (text) => right.some((name) => mentions(text, name));
    const where = (text) => rank(text) >= 0 ? `#${rank(text) + 1}` : anywhere(text) ? 'only named' : 'missing';
    const detail = `${kind}: ${wrong} (${right.join(' or ')}): ${where(base)} -> ${where(current)}; suggested now: ${suggestions(current).slice(0, 3).join(', ') || 'nothing'}`;
    const before = this.lost.length;
    this.count(`${kind}: right name in the first 3`, inFirst3(base), inFirst3(current), detail);
    this.count(`${kind}: right name in the answer`, anywhere(base), anywhere(current), this.lost.length > before ? null : detail);
  }

  count(name, base, current, lost, judged = true) {
    if (!this.metrics.has(name)) this.metrics.set(name, { name, judged, questions: 0, base: 0, current: 0 });
    const m = this.metrics.get(name);
    m.questions++;
    m.base += base;
    m.current += current;
    if (base && !current && lost) this.lost.push(lost);
  }

  questionsOf(metric) {
    return this.metrics.get(metric)?.questions ?? 0;
  }

  atLeast(what, count, least) {
    if (count < least) throw new CannotCompare(`${what}: only ${count} questions, at least ${least} expected: are the answers still understood by tools/regress/answers.mjs?`);
  }
}

const isWorse = (m) => m.judged && m.current < m.base;

// ---- the report ----

/** Markdown. names: {base, current}; limits: how much to list, everything without them. */
export function report(result, names, { changed = Infinity, lines = Infinity, lost = Infinity } = {}) {
  const { verdict, failures, metrics } = result;
  const out = [
    `## Answers of jnav: ${verdict === 'worse' ? 'WORSE than the base' : 'not worse than the base'}${result.changed.length > 0 ? `, ${result.changed.length} changed: look through them` : ''}`,
    '',
    `Base: ${names.base}  `,
    `Current: ${names.current}`,
    '',
  ];
  if (failures.length > 0) out.push('### Worse', '', ...some(failures, lost, 'failures').map((f) => `- ${inCode(f)}`), '');

  out.push('| | questions | base | current |', '|---|---|---|---|');
  for (const m of metrics) {
    const name = isWorse(m) ? `**${m.name}**` : m.name;
    const current = isWorse(m) ? `**${m.current}**` : m.current;
    out.push(`| ${name}${m.judged ? '' : ' (not judged)'} | ${m.questions} | ${m.base} | ${current} |`);
  }
  const perCall = (side) => (result.time[side] / result.asked).toFixed(1);
  out.push('', `${result.asked} questions, ${perCall('base')} -> ${perCall('current')} ms per answer. `
    + `Answers about existing things: ${result.size.base} -> ${result.size.current} characters.`, '');

  if (result.lost.length > 0) out.push(`### Names that the base does better (${result.lost.length})`, '', ...some(result.lost, lost, 'names').map((l) => `- ${inCode(l)}`), '');

  out.push(`### Changed answers about existing things: ${result.changed.length} of ${result.existingAsked}`, '');
  for (const { question, lines: diff } of result.changed.slice(0, changed)) {
    // longer than any fence in the code that is shown
    const fence = '`'.repeat(Math.max(3, ...[...diff.join('\n').matchAll(/`+/g)].map((m) => m[0].length + 1)));
    const shown = some(diff, lines, 'lines').map((l) => l.length > 300 && lines !== Infinity ? l.slice(0, 300) + '...' : l);
    out.push(inCode(question), '', `${fence}diff`, ...shown, fence, '');
  }
  if (result.changed.length > changed) out.push(`... and ${result.changed.length - changed} more answers`, '');
  return out.join('\n');
}

const some = (items, max, what) => items.length > max ? [...items.slice(0, max), `... and ${items.length - max} more ${what}`] : items;

const inCode = (text) => {
  const line = text.replace(/\s*\n\s*/g, ' ');
  return line.includes('`') ? '`` ' + line + ' ``' : '`' + line + '`';
};
