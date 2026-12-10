// Prints the CHANGELOG.md section of a version (the GitHub release notes) and fails if the release is not ready:
// no "## [X.Y.Z] - YYYY-MM-DD" heading, or nothing under it.
// Usage: node tools/release-notes.mjs [version]   (default: the version of npm/package.json)
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.join(path.dirname(fileURLToPath(import.meta.url)), '..');
const version = process.argv[2] || JSON.parse(fs.readFileSync(path.join(root, 'npm', 'package.json'), 'utf8')).version;
const lines = fs.readFileSync(path.join(root, 'CHANGELOG.md'), 'utf8').replace(/\r\n/g, '\n').split('\n');

const head = `## [${version}]`;
const start = lines.findIndex((l) => l.startsWith(head));
if (start < 0) fail(`CHANGELOG.md has no "${head} - <date>" section: move the Unreleased entries under it.`);
if (!/^## \[[^\]]+\] - \d{4}-\d{2}-\d{2}\s*$/.test(lines[start])) fail(`CHANGELOG.md: "${lines[start]}" needs a date: "${head} - YYYY-MM-DD".`);

const body = [];
for (const l of lines.slice(start + 1)) {
  if (l.startsWith('## [') || /^\[[^\]]+\]: /.test(l)) break; // next version or the link list at the end
  body.push(l);
}
const notes = body.join('\n').trim();
if (!notes) fail(`CHANGELOG.md: the ${version} section is empty.`);
process.stdout.write(notes + '\n');

function fail(message) {
  console.error(message);
  process.exit(1);
}
