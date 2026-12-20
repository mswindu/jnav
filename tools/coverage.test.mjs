// Tests of tools/coverage.mjs: reading the two reports and what the badge says; nothing is measured here.
// Run: node --test tools/coverage.test.mjs (tools/build.mjs runs it).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import { badge, jacoco, lcov, percent, report } from './coverage.mjs';

const XML = `<?xml version="1.0"?><report name="jnav core"><package name="dev/jnav/ops"><class name="dev/jnav/ops/Lookup" sourcefilename="Lookup.java">
<method name="run" desc="()V" line="1"><counter type="LINE" missed="7" covered="7"/></method><counter type="LINE" missed="7" covered="7"/></class>
<sourcefile name="Lookup.java"><line nr="1" mi="0" ci="3" mb="0" cb="0"/><counter type="INSTRUCTION" missed="1" covered="9"/>
<counter type="BRANCH" missed="1" covered="3"/><counter type="LINE" missed="2" covered="8"/></sourcefile>
<sourcefile name="Style.java"><counter type="LINE" missed="0" covered="10"/></sourcefile><counter type="LINE" missed="2" covered="18"/></package>
<package name="dev/jnav"><sourcefile name="Main.java"><counter type="LINE" missed="5" covered="0"/></sourcefile></package></report>`;

const CORE = [
  { name: 'ops/Lookup.java', lines: { covered: 8, total: 10 }, branches: { covered: 3, total: 4 } },
  { name: 'ops/Style.java', lines: { covered: 10, total: 10 }, branches: { covered: 0, total: 0 } },
  { name: 'Main.java', lines: { covered: 0, total: 5 }, branches: { covered: 0, total: 0 } },
];

test('each source file of a JaCoCo report is counted once', () => {
  assert.deepEqual(jacoco(XML), CORE);
});

test('an lcov file is read, with the paths of Windows too', () => {
  const text = 'TN:\nSF:npm\\bin\\check.js\nDA:1,1\nBRF:4\nBRH:3\nLH:8\nLF:10\nend_of_record\nTN:\nSF:npm/bin/jnav.js\nLH:1\nLF:2\nend_of_record\n';
  assert.deepEqual(lcov(text), [
    { name: 'npm/bin/check.js', lines: { covered: 8, total: 10 }, branches: { covered: 3, total: 4 } },
    { name: 'npm/bin/jnav.js', lines: { covered: 1, total: 2 }, branches: { covered: 0, total: 0 } },
  ]);
});

test('percentages are rounded down, and nothing measured is not 0%', () => {
  assert.equal(percent({ covered: 8997, total: 10000 }), '89.9');
  assert.equal(percent({ covered: 1, total: 1 }), '100.0');
  assert.throws(() => percent({ covered: 0, total: 0 }), /nothing was measured/);
});

test('the badge shows the lines of all files', () => {
  assert.deepEqual(badge(CORE), { schemaVersion: 1, label: 'core coverage', message: '72.0%', color: 'yellow' });
  assert.throws(() => badge([]), /nothing was measured/);
});

test('the report starts with the file that has the most lines no test runs', () => {
  const text = report(CORE, [{ name: 'npm/bin/jnav.js', lines: { covered: 1, total: 4 }, branches: { covered: 1, total: 2 } }]);
  assert.match(text, /\| Core \(Java\) \| 72\.0% \| 75\.0% \|/);
  assert.match(text, /\| Launcher \(Node\.js\) \| 25\.0% \| 50\.0% \|/);
  const files = [...text.matchAll(/^\| (\S+\.(?:java|js)) /gm)].map((m) => m[1]);
  assert.deepEqual(files, ['Main.java', 'npm/bin/jnav.js', 'ops/Lookup.java', 'ops/Style.java']);
});

test('the workflow that publishes the badge accepts its form', () => {
  const yml = fs.readFileSync(new URL('../.github/workflows/coverage.yml', import.meta.url), 'utf8');
  const pattern = new RegExp(/=~ (\^.*\$) \]\]/.exec(yml)[1].replaceAll('\\"', '"').replaceAll('\\ ', ' '));
  for (const covered of [0, 85, 100]) assert.match(JSON.stringify(badge([{ lines: { covered, total: 100 } }])), pattern);
  assert.doesNotMatch('{"schemaVersion":1,"label":"core coverage","message":"$(id)%","color":"red"}', pattern);
});
