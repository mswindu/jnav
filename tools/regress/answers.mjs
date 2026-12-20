// Reads jnav's answers for tools/regress.mjs. When the wording of an answer changes on purpose, change it here too and keep the
// old wording: the base still uses it.

/** The limit of one answer: Lookup.HARD_LIMIT in the core. */
const MAX_CHARS = 24_000;

/** An answer that says that something is missing in it. */
export const INCOMPLETE = /results may be incomplete/i;

/**
 * The methods in an outline of a class; null if the text is not one.
 * shown: names with a signature; rows: lines with one; total: how many methods the class has by the heading, null without it;
 * named: names of members that are left out; whole: the code of the whole class is shown instead.
 */
export function outline(text) {
  if (/^The whole class, private members too:/m.test(text)) return { whole: true, shown: new Set(), rows: 0, total: null, named: new Set() };
  if (!/^(Methods( \(\d+\)|: none of its own| in the lines not shown)|Constructors:$)/m.test(text)) return null;
  const shown = new Set();
  const named = new Set();
  let rows = 0;
  let total = null;
  let inMethods = false;
  for (const line of text.split('\n')) {
    const heading = /^Methods(?:: none of its own, inherited)? \((\d+)\):/.exec(line);
    if (heading) total = Number(heading[1]);
    if (!line.startsWith(' ')) inMethods = heading !== null;
    const hidden = /^Methods in the lines not shown \(\d+ names?\): (.*)/.exec(line);
    if (hidden) for (const name of hidden[1].split(', ')) if (/^[\w$-]+$/.test(name)) named.add(name);
    const signature = /^ +[^.\s].*?([\w$-]+)\(/.exec(line);
    if (inMethods && signature) {
      shown.add(signature[1]);
      rows++;
    }
  }
  return { whole: false, shown, rows, total, named };
}

/** Names of the members suggested instead of one that does not exist, best first. */
export function suggestions(text) {
  const names = new Set();
  let heading = null; // its indentation: in an explained compile error it is not at the start of the line
  for (const line of text.split('\n')) {
    const indent = /^ */.exec(line)[0].length;
    if (/^ *(Similar members|Methods that accept these arguments):/.test(line)) {
      heading = indent;
      continue;
    }
    if (heading !== null && indent <= heading) heading = null;
    const name = heading !== null && /([\w$-]+)\(/.exec(line);
    if (name) names.add(name[1]);
  }
  return [...names];
}

/** Lines that repeat the question or only point elsewhere. */
const FRAME = /has no member|none has a member|^None of the |^\[\d+\] |^ *(Full list|All members): /;

/** Whether the answer names the member, not counting {@link FRAME}. */
export function mentions(text, name) {
  const word = new RegExp(`(?<![\\w$-])${name.replaceAll('$', '\\$')}(?![\\w$-])`);
  return text.split('\n').some((line) => word.test(line) && !FRAME.test(line));
}

/** Whether there is no such class or member; only the first line tells: the code in an answer may say anything. */
export const saysNotFound = (text) => /has no member|^Nothing named |none has a member/.test(text.split('\n', 1)[0]);

/** Whether the answer is about a member, not about the lack of it. */
export const findsMember = (text) => /^(Method|Field|Constructors? of) /.test(text);

export const showsCode = (text) => /^\/\/ .+, lines \d+-\d+$/m.test(text);

/** Whether java_source shows numbered lines. */
export const showsLines = (text) => /^\d+\| /m.test(text);

/** Whether the same question may get a better answer a moment later. */
export const unsettled = (text) => /being decompiled|decompiler is busy/.test(text);

/** What is wrong with an answer, whatever it is about. */
export function problems(answer, baseAnswer) {
  const { text, isError } = answer;
  const found = [];
  // a question that both refuse, such as an empty one, is no regression
  if (isError && (!baseAnswer.isError || text.startsWith('jnav internal error'))) found.push(`error: ${text.slice(0, 300)}`);
  if (text.length > MAX_CHARS) found.push(`${text.length} characters, the limit is ${MAX_CHARS}`);
  if (/^\.\.\. answer cut:/m.test(text) && !/^\.\.\. answer cut:/m.test(baseAnswer.text)) found.push('the answer is cut by the hard limit');
  const o = outline(text);
  if (o && !o.whole) {
    if (o.shown.size === 0 && (o.total > 0 || o.named.size > 0)) found.push('the class has methods, but no signature is shown');
    const saysMore = /^ *\.\.\. |\[also /m.test(text);
    if (o.total !== null && o.rows > 0 && o.rows < o.total && !saysMore) found.push(`${o.rows} of ${o.total} methods are listed, and nothing says that there are more`);
  }
  return found;
}

/** Lines only in the old text (-) and only in the new one (+), in order; at most `max` and then the number of the others. */
export function changedLines(oldText, newText, max = Infinity) {
  const a = oldText.split('\n');
  const b = newText.split('\n');
  // length of the longest common subsequence of the rest of both texts
  const common = Array.from({ length: a.length + 1 }, () => new Uint32Array(b.length + 1));
  for (let i = a.length - 1; i >= 0; i--) {
    for (let j = b.length - 1; j >= 0; j--) {
      common[i][j] = a[i] === b[j] ? common[i + 1][j + 1] + 1 : Math.max(common[i + 1][j], common[i][j + 1]);
    }
  }
  const out = [];
  let i = 0;
  let j = 0;
  while (i < a.length || j < b.length) {
    if (i < a.length && j < b.length && a[i] === b[j]) {
      i++;
      j++;
    } else if (i < a.length && (j === b.length || common[i + 1][j] >= common[i][j + 1])) {
      out.push('-' + a[i++]);
    } else {
      out.push('+' + b[j++]);
    }
  }
  return out.length > max ? [...out.slice(0, max), `... and ${out.length - max} more changed lines`] : out;
}
