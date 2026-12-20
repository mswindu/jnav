// The user documentation: README.md and docs/ in English, README.ru.md and docs/ru/ in Russian. Links must lead
// somewhere, and the two languages must tell the same.
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

const root = path.join(path.dirname(fileURLToPath(import.meta.url)), '..');
const REPO = 'https://github.com/mswindu/jnav/blob/main/';
const read = (file) => fs.readFileSync(path.join(root, file), 'utf8').replace(/\r\n/g, '\n');
const pages = (dir) => fs.readdirSync(path.join(root, dir)).filter((f) => f.endsWith('.md')).sort();
const english = ['README.md', ...pages('docs').map((f) => `docs/${f}`)];
const russian = (file) => (file === 'README.md' ? 'README.ru.md' : file.replace('docs/', 'docs/ru/'));
const documents = [...english, ...english.map(russian), 'SECURITY.md', 'CONTRIBUTING.md'];

const withoutCode = (text) => text.replace(/^ *```[\s\S]*?^ *```$/gm, '');
const headings = (text) => [...withoutCode(text).matchAll(/^(#+) (.*)$/gm)].map((m) => ({ level: m[1].length, text: m[2] }));

/** The anchors GitHub gives the headings. */
function anchors(text) {
  const seen = new Map();
  return headings(text).map((h) => {
    const slug = h.text.replace(/\[([^\]]*)\]\([^)]*\)/g, '$1').toLowerCase().replace(/[^\p{L}\p{N}\p{M}_ -]/gu, '').replace(/ /g, '-');
    const n = seen.get(slug) || 0;
    seen.set(slug, n + 1);
    return n ? `${slug}-${n}` : slug;
  });
}

const withoutInlineCode = (text) => withoutCode(text).replace(/`[^`]*`/g, '``');
const links = (text) => [...withoutInlineCode(text).matchAll(/\]\(([^)\s]+)(?:\s+"[^"]*")?\)/g)].map((m) => m[1]);

/** The file of this repository a link in {@code from} leads to, and its anchor; null for another site. */
function target(from, link) {
  const [where, anchor] = link.split('#');
  if (where.startsWith(REPO)) return { file: where.slice(REPO.length), anchor };
  assert.doesNotMatch(where, /github\.com\/mswindu\/jnav\/(blob|tree)\//, `${from}: a page of another branch`);
  if (/^[a-z]+:/.test(where)) return null;
  return { file: where === '' ? from : path.posix.join(path.posix.dirname(from), where), anchor };
}

function checkLink(from, link) {
  const t = target(from, link);
  if (!t) return;
  assert.ok(fs.existsSync(path.join(root, t.file)), `${from}: ${link} leads to no file`);
  if (t.anchor) assert.ok(anchors(read(t.file)).includes(decodeURIComponent(t.anchor)), `${from}: ${link}: ${t.file} has no such heading`);
}

test('links lead to existing pages and headings', () => {
  for (const d of documents) for (const link of links(read(d))) checkLink(d, link);
});

test('so do the links the launcher prints: those of a released version stay as they are', () => {
  for (const f of fs.readdirSync(path.join(root, 'npm', 'bin'))) {
    for (const [link] of read(`npm/bin/${f}`).matchAll(/https:\/\/github\.com\/mswindu\/jnav\/blob\/main\/[\w./#-]+\w/g)) checkLink(`npm/bin/${f}`, link);
  }
});

test('the READMEs have no relative links: npm shows README.md without the repository', () => {
  for (const d of ['README.md', 'README.ru.md']) {
    for (const link of links(read(d))) assert.match(link, /^(https:|#)/, `${d}: ${link}`);
  }
});

test('every page can be reached from the README of its language, and leads back and to the other language', () => {
  for (const d of english.slice(1)) {
    for (const [page, readme, twin] of [[d, 'README.md', russian(d)], [russian(d), 'README.ru.md', d]]) {
      const from = (file) => links(read(file)).map((l) => target(file, l)?.file);
      assert.ok(from(readme).includes(page), `${readme} does not link to ${page}`);
      assert.ok(from(page).includes(readme), `${page} does not link to ${readme}`);
      assert.ok(from(page).includes(twin), `${page} does not link to ${twin}`);
    }
  }
});

test('a Russian page leads to Russian pages, except for its English twin', () => {
  for (const d of english) {
    const page = russian(d);
    for (const link of links(read(page))) {
      const file = target(page, link)?.file;
      if (file && file !== d && english.includes(file)) assert.fail(`${page}: ${link} is in English, use ${russian(file)}`);
    }
  }
});

test('both languages have the same pages, outline, examples and options', () => {
  assert.deepEqual(pages('docs/ru'), pages('docs'));
  const count = (text, re) => [...text.matchAll(re)].length;
  // names, paths and options; words in <...> are translated
  const inlineCode = (text) => names(withoutCode(text).replace(/\s+/g, ' '), /`[^`]+`/g).map((c) => c.replace(/<[^>]+>/g, '<>'));
  const names = (text, re) => [...new Set(text.match(re))].sort();
  const shape = (text) => ({
    headings: headings(text).map((h) => h.level),
    codeBlocks: count(text, /^ *```\w*$/gm),
    listItems: count(withoutCode(text), /^ *(-|\d+\.) /gm),
    tableRows: count(withoutCode(text), /^\|/gm),
    inlineCode: [...new Set(inlineCode(text))].sort(),
    options: names(text, /(?<![\w-])--[a-z][a-z-]+/g),
    variables: names(text, /\b(JNAV|MAVEN|XDG|CODEX|CLAUDE)_[A-Z_]+/g),
  });
  for (const d of english) assert.deepEqual(shape(read(russian(d))), shape(read(d)), `${russian(d)} differs from ${d}`);
});

test('the README stays an introduction: details go to docs/', () => {
  for (const d of ['README.md', 'README.ru.md']) assert.ok(read(d).length < 12_000, `${d} has ${read(d).length} characters`);
});
