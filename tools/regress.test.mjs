// Tests of the comparison of two versions of jnav (tools/regress.mjs): servers and launchers are fakes, no JVM is started.
// Run: node --test tools/regress.test.mjs (tools/build.mjs runs it).
import { after, test } from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { changedLines, mentions, outline, problems, saysNotFound, showsCode, showsLines, suggestions, unsettled } from './regress/answers.mjs';
import { compare, report } from './regress/compare.mjs';
import { CLASSES, EXISTING, MINIMUM, MUTATIONS, NOT_JAVA, invented } from './regress/questions.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));

// ---- reading the answers ----

const OUTLINE = `public class Shop
Full name: com.acme.Shop
From: com.acme:shop:1.0 (build: app)
Constructors:
  public Shop(String name)
Methods (4):
  public <T> java.util.List<T> orders(Class<T> type, int limit)   [also without the last parameter]
  @Deprecated public void close()
  public static final long plus-LRDsOJo(long arg0, long other)
(public and protected members; private ones with all_members=true)
Next: java_lookup(query="com.acme.Shop.orders") shows the code of a member.
`;

test('outline: names of the methods with a signature, without constructors', () => {
  const o = outline(OUTLINE);
  assert.deepEqual([...o.shown], ['orders', 'close', 'plus-LRDsOJo']);
  assert.equal(o.total, 4);
  assert.equal(o.whole, false);
});

test('outline: methods that are only named', () => {
  const o = outline(`public class Message
Constructors:
  protected Message(Message.MessageBuilder<?, ?> b)
... more members not shown. Look up one directly, e.g. java_lookup(query="new Message")
Methods in the lines not shown (5 names): Message, getEntities, hasSticker, getText, and 1 more
(public and protected members; private ones with all_members=true)
`);
  assert.deepEqual([...o.shown], []);
  assert.deepEqual([...o.named], ['Message', 'getEntities', 'hasSticker', 'getText']);
});

test('outline: inherited methods are grouped by their class', () => {
  const o = outline(`public class Builder extends AbstractBuilder<Builder>
Methods: none of its own, inherited (3):
  From com.acme.AbstractBuilder:
    public B name(String name)
    public B size(int size)
  From com.acme.Base:
    public void check()
Inherited fields and JDK methods are not listed; see the supertypes: com.acme.AbstractBuilder
`);
  assert.deepEqual([...o.shown], ['name', 'size', 'check']);
  assert.equal(o.total, 3);
});

test('outline: a class shown with its whole code', () => {
  const o = outline('public class Pair\nThe whole class, private members too:\n// Pair.java, lines 1-3\npublic class Pair {\n  int a() { return 1; }\n}\n');
  assert.equal(o.whole, true);
  assert.equal(o.shown.size, 0);
});

test('outline: null for an answer that is not one', () => {
  assert.equal(outline("Nothing named 'Foo' was found in the project's dependencies or the JDK.\n"), null);
  assert.equal(outline('Method java.lang.String.trim\nFrom: JDK 25\n\nCode: source (src.zip)\n// java/lang/String.java, lines 1-2\n'), null);
});

const NO_MEMBER = `java.lang.String (JDK 25) has no member 'fomrat', neither declared nor inherited.
Similar members:
  public static String format(String format, Object... args)   [1 more overload]
  public String formatted(Object... args)
  public static String format(java.util.Locale l, String format, Object... args)
Its methods: length, isEmpty, charAt
Full list: java_lookup(query="java.lang.String")
`;

test('suggestions: in order, each once, up to the next heading', () => {
  assert.deepEqual(suggestions(NO_MEMBER), ['format', 'formatted']);
  assert.deepEqual(suggestions(`String has no member 'x', neither declared nor inherited.
Similar members:
  public int length()
Methods that accept these arguments:
  public boolean contains(CharSequence s)
All members: java_lookup(query="java.lang.String")
  public void notASuggestion()
`), ['length', 'contains']);
  assert.deepEqual(suggestions('Nothing here'), []);
});

test('suggestions: in an explained compile error everything is indented', () => {
  assert.deepEqual(suggestions(`[1] App.java:5  cannot find symbol: method addDays(int) in java.time.LocalDate
    java.time.LocalDate (JDK 25) has no member 'addDays', neither declared nor inherited.
    Similar members:
      public LocalDate plusDays(long daysToAdd)
      public static LocalDate ofEpochDay(long epochDay)
    All members: java_lookup(query="java.time.LocalDate")
      public void notASuggestion()
`), ['plusDays', 'ofEpochDay']);
});

test('mentions: a whole word, and not the question repeated in the answer', () => {
  assert.equal(mentions(NO_MEMBER, 'charAt'), true);
  assert.equal(mentions(NO_MEMBER, 'fomrat'), false, 'the line that says there is no such member');
  assert.equal(mentions(NO_MEMBER, 'char'), false);
  assert.equal(mentions('  public static long plus-LRDsOJo(long a)', 'plus-LRDsOJo'), true);
  assert.equal(mentions("Classes named 'Order' were found, but none has a member 'sum':\n- a.Order", 'sum'), false);
  assert.equal(mentions("X has no member 'listFiles'\nFull list: java_lookup(query=\"X\")", 'list'), false, 'words of the frame');
  assert.equal(mentions('[1] App.java:5  cannot find symbol: method body(int) in X\n    All members: java_lookup(query="X")', 'method'), false);
});

test('saysNotFound: only in the first line, not in code that is shown', () => {
  assert.equal(saysNotFound(NO_MEMBER), true);
  assert.equal(saysNotFound("Nothing named 'Foo' was found in the project's dependencies or the JDK.\n"), true);
  assert.equal(saysNotFound("Classes named 'Order' were found, but none has a member 'sum':\n- a.Order"), true);
  assert.equal(saysNotFound('Method a.B.c\nthrow new X("has no member");'), false);
});

test('showsLines', () => {
  assert.equal(showsLines('java/lang/String.java, lines 1-2 of 9\n1| /*\n2|  * Copyright'), true);
  assert.equal(showsLines('No source for x'), false);
});

test('showsCode', () => {
  assert.equal(showsCode('Code: source (src.zip)\n// java/lang/String.java, lines 10-12\npublic int length() {'), true);
  assert.equal(showsCode('(no sources, and decompilation failed: only the signature above is available)'), false);
});

test('unsettled: answers that a repeated call may change', () => {
  assert.equal(unsettled('(no sources; the code is still being decompiled: repeat this call in a minute to see it. ...'), true);
  assert.equal(unsettled('No sources jar for a.B (x); the decompiler is busy with other classes'), true);
  assert.equal(unsettled('No sources jar for a.B (x); its code is being decompiled right now. Repeat this same call in a minute'), true, 'java_source');
  assert.equal(unsettled(NO_MEMBER), false);
});

// ---- what must never be in an answer ----

test('problems: none in a good answer', () => {
  assert.deepEqual(problems({ text: OUTLINE, isError: false }, { text: OUTLINE, isError: false }), []);
});

test('problems: errors and answers over the limit', () => {
  const good = { text: OUTLINE, isError: false };
  assert.match(problems({ text: 'jnav internal error: java.lang.NullPointerException', isError: true }, good)[0], /NullPointerException/);
  assert.match(problems({ text: 'query is missing', isError: true }, good)[0], /error/);
  const asked = { text: "Missing 'query'.", isError: true };
  assert.deepEqual(problems(asked, asked), [], 'a question that both refuse');
  const internal = { text: 'jnav internal error: x', isError: true };
  assert.match(problems(internal, internal)[0], /internal/, 'never acceptable');
  assert.match(problems({ text: 'x'.repeat(24_001), isError: false }, good)[0], /24001/);
  assert.deepEqual(problems({ text: 'x'.repeat(24_000), isError: false }, good), []);
});

test('problems: an answer cut by the hard limit, unless the base cuts it too', () => {
  const cut = { text: 'a\n... answer cut: 23000 of 30000 characters shown. Ask for less', isError: false };
  assert.match(problems(cut, { text: OUTLINE, isError: false })[0], /cut/);
  assert.deepEqual(problems(cut, cut), []);
});

test('problems: a list of methods that ends without saying so', () => {
  const good = { text: OUTLINE, isError: false };
  const silent = OUTLINE.replace(/   \[also.*\]/, ''); // 3 of 4 and not a word about the other one
  assert.match(problems({ text: silent, isError: false }, good)[0], /3 of 4/);
  const said = silent.replace('(public and', '... more members not shown.\n(public and');
  assert.deepEqual(problems({ text: said, isError: false }, good), []);
  assert.deepEqual(problems({ text: silent.replace('(4)', '(3)'), isError: false }, good), []);
});

test('problems: a class with methods but without a single signature (0.5.0 and Message of telegrambots)', () => {
  const none = 'public class Message\nConstructors:\n  protected Message(int b)\n... more members not shown.\nMethods in the lines not shown (3 names): Message, getText, getChat\n';
  assert.match(problems({ text: none, isError: false }, { text: none, isError: false })[0], /no signature/);
});

test('changedLines: what is gone and what is new, with a limit', () => {
  assert.deepEqual(changedLines('a\nb\nc\nd', 'a\nx\nc\nd'), ['-b', '+x']);
  assert.deepEqual(changedLines('a', 'a\nb'), ['+b']);
  assert.deepEqual(changedLines('a\nb', 'a\nb'), []);
  const many = changedLines(Array(50).fill('old').join('\n'), 'new', 10);
  assert.equal(many.length, 11);
  assert.match(many[10], /41 more/);
});

// ---- the questions ----

test('mutations change the name or say that they do not apply', () => {
  const m = (kind, name) => MUTATIONS[kind](name);
  assert.equal(m('drop a letter', 'format'), 'forat');
  assert.equal(m('drop a letter', 'copy'), null);
  assert.equal(m('swap letters', 'format'), 'fomrat');
  assert.equal(m('swap letters', 'ballot'), null, 'two equal letters');
  assert.equal(m('double letter', 'format'), 'formatt');
  assert.equal(m('double letter', 'get'), null);
  assert.equal(m('last word cut', 'readValue'), 'read');
  assert.equal(m('last word cut', 'format'), null);
  assert.equal(m('first word cut', 'writeValueAsString'), 'valueAsString');
  assert.equal(m('first word cut', 'format'), null);
  assert.equal(m('plural / singular', 'values'), 'value');
  assert.equal(m('plural / singular', 'value'), 'values');
  assert.equal(m('get added', 'name'), 'getName');
  assert.equal(m('get added', 'isEmpty'), null);
  for (const [kind, f] of Object.entries(MUTATIONS)) {
    for (const name of ['format', 'readValue', 'of', 'x', 'toURL', 'getURLs']) assert.notEqual(f(name), name, `${kind}: ${name}`);
    assert.ok(MINIMUM.misspelled[kind] > 0, `${kind} has a minimum`);
  }
});

test('the list of invented methods is well-formed', () => {
  const rows = invented();
  const count = (set) => rows.filter((r) => r.set === set).length;
  assert.deepEqual([count('dev'), count('test'), count('blind'), count('none')], [22, 22, 40, 18]);
  for (const r of rows) {
    assert.match(r.type, /^[a-z][\w.]*\.[A-Z][\w.]*$/, r.type);
    assert.match(r.name, /^\w+$/);
    assert.equal(r.right.length === 0, r.set === 'none', `${r.type}.${r.name}`);
    assert.ok(!r.right.includes(r.name), `${r.type}.${r.name} is not invented`);
  }
  const simple = rows.find((r) => r.type.endsWith('RestClient.Builder'));
  assert.equal(simple.simpleType, 'RestClient.Builder');
});

test('the questions name each class and query once, and cover every tool', () => {
  const all = [...CLASSES, ...NOT_JAVA];
  assert.equal(new Set(all).size, all.length);
  const keys = EXISTING.map((q) => JSON.stringify([q.tool, q.args]));
  assert.equal(new Set(keys).size, keys.length);
  assert.deepEqual([...new Set(EXISTING.map((q) => q.tool))].sort(), ['java_explain_error', 'java_lookup', 'java_source']);
});

// ---- comparing ----

const METHODS = ['readValue', 'writeValue', 'format', 'orders', 'close'];
const line = (n) => `  public void ${n}(int a)`;

/** A server with one class, com.acme.Shop, that suggests well. `over` replaces answers: (tool, args, answer) -> answer. */
function server(over = (tool, args, answer) => answer) {
  const answer = (tool, args) => {
    if (tool === 'java_source') return `1| // ${args.name}`;
    const asked = args.query ?? /method (\w+)/.exec(args.compiler_output)?.[1] ?? '';
    const name = asked.split('.').at(-1);
    if (name === 'Shop') return `public class Shop\nFull name: com.acme.Shop\nMethods (${METHODS.length}):\n${METHODS.map(line).join('\n')}\n(public)\n`;
    if (METHODS.includes(name)) return `Method com.acme.Shop.${name}\nFrom: shop\n\n// com/acme/Shop.java, lines 1-2\nvoid ${name}() {}\n`;
    return `com.acme.Shop (shop) has no member '${name}', neither declared nor inherited.\nSimilar members:\n${METHODS.toSorted((a, b) => score(b, name) - score(a, name)).map(line).join('\n')}\nFull list: x\n`;
  };
  return { ask: async (tool, args) => ({ isError: false, text: over(tool, args, answer(tool, args)) }) };
}
/** 1 if the name is a misspelling of the method. */
const score = (method, name) => Object.values(MUTATIONS).some((f) => f(method) === name) ? 1 : 0;

const QUESTIONS = {
  classes: ['com.acme.Shop'],
  notJava: [],
  existing: [{ tool: 'java_lookup', args: { query: 'Shop' } }],
  invented: [
    { set: 'dev', type: 'com.acme.Shop', simpleType: 'Shop', name: 'fromJson', args: 'int', right: ['readValue'] },
    { set: 'blind', type: 'com.acme.Shop', simpleType: 'Shop', name: 'bestellungen', args: '', right: METHODS },
    { set: 'none', type: 'com.acme.Shop', simpleType: 'Shop', name: 'encrypt', args: '', right: [] },
  ],
  minimum: { members: 5, misspelled: {} },
};
const metric = (result, name) => result.metrics.find((m) => m.name === name);

test('compare: the same answers are fine', async () => {
  const r = await compare(server(), server(), QUESTIONS);
  assert.equal(r.verdict, 'not worse', JSON.stringify(r.failures));
  assert.equal(r.changed.length, 0);
  assert.equal(r.existingAsked, 3 + METHODS.length + QUESTIONS.existing.length);
  assert.equal(metric(r, 'existing members found').base, METHODS.length);
  assert.ok(metric(r, 'swap letters: right name in the first 3').questions > 0);
});

test('compare: swapped letters no longer recognised', async () => {
  const swapped = METHODS.slice(1).map(MUTATIONS['swap letters']);
  const bad = server((tool, args, a) => swapped.some((s) => args.query?.endsWith('.' + s)) ? "com.acme.Shop has no member 'x'\nFull list: x\n" : a);
  const r = await compare(server(), bad, QUESTIONS);
  assert.equal(r.verdict, 'worse');
  assert.deepEqual(r.failures.filter((f) => /first 3/.test(f)).length, 1);
  assert.match(r.failures.join('\n'), /swap letters: right name in the first 3/);
  assert.ok(r.lost.some((l) => /fomrat/.test(l)), r.lost.join('\n'));
  const better = await compare(bad, server(), QUESTIONS);
  assert.equal(better.verdict, 'not worse');
});

test('compare: an existing member is no longer found', async () => {
  const bad = server((tool, args, a) => args.query === 'com.acme.Shop.format' ? "com.acme.Shop has no member 'format', neither declared nor inherited.\n" : a);
  const r = await compare(server(), bad, QUESTIONS);
  assert.equal(r.verdict, 'worse');
  assert.match(r.failures.join('\n'), /existing members found/);
  assert.match(r.lost.join('\n'), /com\.acme\.Shop\.format/);
});

test('compare: the outline of a class is lost', async () => {
  const bad = server((tool, args, a) => a.startsWith('public class Shop') ? 'Cannot read the class: boom' : a);
  const r = await compare(server(), bad, QUESTIONS);
  assert.equal(r.verdict, 'worse');
  assert.match(r.failures.join('\n'), /com\.acme\.Shop.*no outline/);
});

test('compare: the source of a class is lost', async () => {
  const r = await compare(server(), server((tool, args, a) => tool === 'java_source' ? 'No source for x' : a), QUESTIONS);
  assert.match(r.failures.join('\n'), /classes with source/);
});

test('compare: an inherited or private member, which no outline lists, is no longer found', async () => {
  const wrong = MUTATIONS['double letter']('close'); // taken for a misspelling, but the class has it
  const finds = server((tool, args, a) => args.query?.endsWith('.' + wrong) ? `Method com.acme.Base.${wrong}\nvoid x() {}` : a);
  const r = await compare(finds, server(), QUESTIONS);
  assert.equal(r.verdict, 'worse');
  assert.match(r.failures.join('\n'), /closee.*not found/);
  const other = { ...QUESTIONS, existing: [{ tool: 'java_lookup', args: { query: 'Shop.stream' } }] };
  const stream = server((tool, args, a) => args.query === 'Shop.stream' ? 'Method com.acme.Shop.stream\n' : a);
  assert.match((await compare(stream, server(), other)).failures.join('\n'), /Shop\.stream.*not found/);
  assert.equal((await compare(server(), finds, QUESTIONS)).verdict, 'not worse', 'found now');
});

test('compare: an answer that says neither yes nor no loses the suggestion', async () => {
  const odd = server((tool, args, a) => args.query === 'com.acme.Shop.fomrat' ? 'Hm.' : a);
  const r = await compare(server(), odd, QUESTIONS);
  assert.match(r.failures.join('\n'), /swap letters: right name in the first 3/);
});

test('compare: the right name in the fourth place is not in the first 3', async () => {
  const fourth = server((tool, args, a) => args.query === 'com.acme.Shop.fomrat'
    ? `X has no member 'fomrat'\nSimilar members:\n${['a', 'b', 'c', 'format'].map(line).join('\n')}\n` : a);
  const r = await compare(server(), fourth, QUESTIONS);
  assert.deepEqual(r.failures, [`swap letters: right name in the first 3: ${METHODS.length - 1} of ${METHODS.length}, the base has ${METHODS.length}`]);
  assert.match(r.lost[0], /#1 -> #4/);
});

test('compare: the code of a member is no longer shown', async () => {
  const bad = server((tool, args, a) => args.query === 'com.acme.Shop.format' ? a.replace(/^\/\/.*\n/m, '(not present in the source code)\n') : a);
  const r = await compare(server(), bad, QUESTIONS);
  assert.equal(r.verdict, 'worse');
  assert.match(r.failures.join('\n'), /existing members with code/);
});

test('compare: a method that only one side lists is asked about', async () => {
  const bad = server((tool, args, a) => a.startsWith('public class Shop') ? a.replace('(5)', '(4)').replace(line('format') + '\n', '') : a);
  const r = await compare(server(), bad, QUESTIONS);
  assert.equal(metric(r, 'existing members found').questions, METHODS.length);
  const reverse = await compare(bad, server(), QUESTIONS);
  assert.equal(metric(reverse, 'existing members found').questions, METHODS.length);
});

test('compare: an outline with fewer than half of the signatures of the base', async () => {
  const keep = (n) => server((tool, args, a) => !a.startsWith('public class Shop') ? a
    : `public class Shop\nMethods (5):\n${METHODS.slice(0, n).map(line).join('\n')}\n... more members not shown.\nMethods in the lines not shown (${5 - n} names): ${METHODS.slice(n).join(', ')}\n`);
  const worse = await compare(server(), keep(2), QUESTIONS);
  assert.equal(worse.verdict, 'worse');
  assert.match(worse.failures.join('\n'), /com\.acme\.Shop.*2.*5/);
  const limited = await compare(server(), keep(3), QUESTIONS);
  assert.equal(limited.verdict, 'not worse', limited.failures.join('\n'));
  assert.equal(limited.changed.length > 0, true, 'a shorter list is shown all the same');
});

test('compare: the whole code of a class counts as all its methods', async () => {
  const whole = server((tool, args, a) => a.startsWith('public class Shop') ? `public class Shop\nThe whole class, private members too:\n// Shop.java, lines 1-9\nclass Shop {}\n` : a);
  const r = await compare(server(), whole, QUESTIONS);
  assert.equal(r.verdict, 'not worse', r.failures.join('\n'));
});

test('compare: a changed answer about something existing is shown and does not fail', async () => {
  const r = await compare(server(), server((tool, args, a) => a.replace('void format() {}', 'void format() { /* new */ }')), QUESTIONS);
  assert.equal(r.verdict, 'not worse');
  assert.equal(r.changed.length, 1);
  assert.match(r.changed[0].question, /com\.acme\.Shop\.format/);
  assert.match(r.changed[0].lines.join('\n'), /\+.*new/);
});

test('compare: an internal error fails wherever it comes', async () => {
  const broken = server();
  const askWell = broken.ask;
  broken.ask = async (tool, args) => args.query === 'com.acme.Shop.encrypt' ? { isError: true, text: 'jnav internal error: java.lang.IllegalStateException' } : askWell(tool, args);
  const r = await compare(server(), broken, QUESTIONS);
  assert.equal(r.verdict, 'worse');
  assert.match(r.failures.join('\n'), /encrypt.*IllegalStateException/);
});

test('compare: suggestions for names without a counterpart are counted, not judged', async () => {
  const silent = server((tool, args, a) => /encrypt/.test(args.query ?? args.compiler_output) ? "has no member 'encrypt'\n" : a);
  const r = await compare(silent, server(), QUESTIONS);
  assert.equal(r.verdict, 'not worse', r.failures.join('\n'));
  assert.ok(r.metrics.some((m) => /no counterpart/.test(m.name) && m.current > m.base && !m.judged));
});

test('compare: not possible when results may be incomplete', async () => {
  const incomplete = server((tool, args, a) => a + '\nresults may be incomplete: ...\n');
  await assert.rejects(compare(server(), incomplete, QUESTIONS), /current.*incomplete/);
  await assert.rejects(compare(incomplete, server(), QUESTIONS), /base.*incomplete/);
});

test('compare: not possible when too few questions are left', async () => {
  const mute = server((tool, args, a) => a.startsWith('public class Shop') ? 'another format of outlines\n' : a);
  await assert.rejects(compare(mute, mute, QUESTIONS), /com\.acme\.Shop.*no methods/);
  await assert.rejects(compare(server(), server(), { ...QUESTIONS, minimum: { members: 6, misspelled: {} } }), /5.*at least 6/);
  const noHeading = server((tool, args, a) => a.replace('Similar members:', 'Perhaps:'));
  await assert.rejects(compare(noHeading, noHeading, QUESTIONS), /first 3.*the base has 0/);
  await assert.rejects(compare(noHeading, server(), QUESTIONS), /first 3.*the base has 0/, 'anything is better than a base that is not understood');
  const reworded = server((tool, args, a) => a.replace('has no member', 'lacks'));
  await assert.rejects(compare(reworded, reworded, { ...QUESTIONS, minimum: { members: 5, misspelled: { 'swap letters': 1 } } }), /swap letters.*at least 1/);
});

test('compare: an answer that is not final yet is asked for again', async () => {
  let calls = 0;
  const slow = server((tool, args, a) => args.query === 'com.acme.Shop.format' && calls++ < 2 ? '(no sources; the code is still being decompiled: repeat this call)' : a);
  const r = await compare(server(), slow, QUESTIONS, { pause: 1 });
  assert.equal(r.verdict, 'not worse', r.failures.join('\n'));
  const never = server((tool, args, a) => args.query === 'com.acme.Shop.format' ? 'the decompiler is busy with other classes' : a);
  await assert.rejects(compare(server(), never, QUESTIONS, { pause: 1 }), /com\.acme\.Shop\.format.*decompil/);
});

test('report: says what is worse first, limits what it lists, keeps code fences closed', async () => {
  const bad = server((tool, args, a) => a.replace(/\(int a\)/g, '(long a)').replace(/^Similar[^]*/m, 'Full list: x\n').replace(/void (\w+)\(\) \{\}/, '```$1'));
  const r = await compare(server(), bad, QUESTIONS);
  const text = report(r, { base: 'v1', current: 'this tree' }, { changed: 2, lines: 5, lost: 3 });
  assert.match(text.split('\n')[0], /WORSE/);
  assert.match(text, /v1/);
  assert.match(text, /\| \*\*swap letters: right name in the first 3\*\* \|/);
  assert.match(text, /and \d+ more/);
  assert.equal((text.match(/^ *```+/gm) ?? []).length % 2, 0);
  const full = report(r, { base: 'v1', current: 'this tree' });
  assert.ok(full.length > text.length);
  assert.doesNotMatch(full, /and \d+ more (answers|names)/);
});

test('report: without a worse number it still asks to look through the changes', async () => {
  const r = await compare(server(), server((tool, args, a) => a.replace('void format() {}', 'void format() { }')), QUESTIONS);
  assert.match(report(r, { base: 'v1', current: 'v2' }).split('\n')[0], /not worse.*1 changed/);
});

// ---- the command, with fake launchers ----

/** A jnav.js that knows the questions: 70 methods in every class, and the right suggestion for every wrong name. */
const FAKE = `
const line = (n) => '  public void ' + n + '(int a)';
const command = process.argv[2];
if (command === 'status') {
  console.log('- libraries (Maven, x): ' + (MODE === 'not ready' ? 'failed' : 'ready'));
  console.log('    jars: 23, with sources from the build: ' + (MODE === 'no sources' ? '21' : '22') + ', resolved: now');
  console.log('JDK: ' + (MODE === 'other JDK' ? '21' : '25') + ' at /jdk');
}
if (command === 'mcp') (async () => {
  if (process.env.JNAV_CACHE_DIR || process.env.JNAV_PROJECT_DIR) process.exit(3);
  const { CLASSES, NOT_JAVA, MUTATIONS, invented } = await import(QUESTIONS_URL);
  const methods = ['read', 'write', 'find', 'count', 'merge', 'split', 'close']
    .flatMap((v) => ['Order', 'Value', 'Client', 'Header', 'Stream', 'Token', 'Branch', 'Result', 'Folder', 'Ticket'].map((n) => v + n));
  const right = new Map(methods.flatMap((m) => Object.values(MUTATIONS).map((f) => [f(m), m])));
  for (const row of invented()) right.set(row.name, row.right[0]);
  const answer = (args) => {
    if (args.name) return '1| ' + process.env.JNAV_HOME;
    if ([...CLASSES, ...NOT_JAVA].includes(args.query)) return 'public class X\\nMethods (70):\\n' + methods.map(line).join('\\n') + '\\n';
    const name = args.compiler_output ? /method (\\w+)\\(/.exec(args.compiler_output)?.[1] : args.query.split('.').at(-1);
    if (methods.includes(name) && !(MODE === 'worse' && name === 'readOrder')) return 'Method X.' + name + '\\n// X.java, lines 1-2\\n';
    return 'X has no member ' + name + '\\nSimilar members:\\n' + line(right.get(name) ?? 'nothing') + '\\n';
  };
  require('node:readline').createInterface({ input: process.stdin }).on('line', (l) => {
    const m = JSON.parse(l);
    if (m.id === undefined) return;
    const reply = (body) => console.log(JSON.stringify({ jsonrpc: '2.0', id: m.id, ...body }));
    if (m.method === 'initialize') return reply({ result: {} });
    if (MODE === 'dies') process.exit(1);
    if (MODE === 'garbage') return console.log('Picked up JAVA_TOOL_OPTIONS');
    if (MODE === 'protocol error') return reply({ error: { code: -32603, message: 'boom' } });
    const isError = MODE === 'one error' && m.params.arguments.query === 'TimeUnit';
    reply({ result: { isError, content: [{ type: 'text', text: MODE === 'hello' ? 'hello' : answer(m.params.arguments) }] } });
  });
})();
`;

/** Runs the command without the summary of the CI run that this test may be part of. */
function regress(args, dir) {
  const env = { ...process.env, TMPDIR: dir, TEMP: dir, TMP: dir, JNAV_CACHE_DIR: 'must not be used', JNAV_PROJECT_DIR: 'neither', JNAV_REGRESS_RETRY_MS: '1' };
  delete env.GITHUB_STEP_SUMMARY;
  const r = spawnSync(process.execPath, [path.join(here, 'regress.mjs'), ...args], { encoding: 'utf8', env, timeout: 120_000 });
  return { code: r.status, out: r.stdout + r.stderr, err: r.stderr };
}

const directories = [];
after(() => directories.forEach((dir) => fs.rmSync(dir, { recursive: true, force: true })));

function temporary() {
  directories.push(fs.mkdtempSync(path.join(os.tmpdir(), 'jnav regress test-'))); // with spaces, as in many home directories
  return directories.at(-1);
}

function compareFakes(baseMode, currentMode, dir = temporary()) {
  const launchers = [baseMode, currentMode].map((mode, i) => {
    const f = path.join(dir, `fake${i}.js`);
    const questions = pathToFileURL(path.join(here, 'regress', 'questions.mjs')).href;
    fs.writeFileSync(f, `const MODE = ${JSON.stringify(mode)}, QUESTIONS_URL = ${JSON.stringify(questions)};${FAKE}`);
    return f;
  });
  const r = regress(['--report', path.join(dir, 'report.md'), ...launchers], dir);
  assert.deepEqual(fs.readdirSync(dir).filter((f) => f.startsWith('jnav-regress-')), [], 'the caches are deleted');
  return r;
}

test('command: 0 for equal answers, and the report', () => {
  const dir = temporary();
  const r = compareFakes('good', 'good', dir);
  assert.equal(r.code, 0, r.out);
  assert.match(r.out, /## Answers of jnav: not worse/);
  assert.match(r.out, /Changed answers about existing things: 0 of/, 'the directory of the cache is no difference');
  assert.match(fs.readFileSync(path.join(dir, 'report.md'), 'utf8'), /not worse/);
});

test('command: 1 for a worse answer', () => {
  const worse = compareFakes('good', 'worse');
  assert.equal(worse.code, 1, worse.out);
  assert.match(worse.out, /WORSE[^]*readOrder/);
  const error = compareFakes('good', 'one error');
  assert.equal(error.code, 1, error.out);
  assert.match(error.out, /TimeUnit.*error/);
});

test('command: an unusable side is "cannot compare" (2), never a success and never a hang', () => {
  for (const [base, current, message] of [
    ['good', 'not ready', /current: the libraries are not resolved/],
    ['not ready', 'good', /base: the libraries are not resolved/],
    ['good', 'no sources', /not resolved/],
    ['good', 'other JDK', /JNAV_JAVA_HOME/],
    ['good', 'dies', /exited/],
    ['good', 'garbage', /JAVA_TOOL_OPTIONS/],
    ['good', 'protocol error', /boom/],
    ['hello', 'hello', /no methods/], // nothing was checked
  ]) {
    const r = compareFakes(base, current);
    assert.equal(r.code, 2, `${base}|${current}: ${r.out}`);
    assert.match(r.out, message);
  }
});

test('command: usage errors', () => {
  for (const args of [['--nonsense'], ['a', 'b', 'c'], ['--report'], ['no-such-ref-anywhere']]) {
    const r = regress(args, temporary());
    assert.equal(r.code, 2, args.join(' ') + r.out);
    assert.match(r.err, /Cannot compare/);
  }
});
