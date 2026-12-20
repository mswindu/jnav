// Builds the core jar (running the unit tests) and packs the npm package into dist/.
// Usage: node tools/build.mjs [--skip-tests]
import { execSync } from 'node:child_process';
import fs from 'node:fs';
import { createRequire } from 'node:module';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.join(path.dirname(fileURLToPath(import.meta.url)), '..');
const npmDir = path.join(root, 'npm');
const run = (cmd, cwd) => execSync(cmd, { cwd, stdio: 'inherit', shell: true });

// The Maven project version is the one source of the version; package.json must match it.
const pom = fs.readFileSync(path.join(root, 'core', 'pom.xml'), 'utf8');
const pomVersion = /<artifactId>jnav-core<\/artifactId>\s*<version>([^<]+)<\/version>/.exec(pom)?.[1];
const pkg = JSON.parse(fs.readFileSync(path.join(npmDir, 'package.json'), 'utf8'));
const pkgVersion = pkg.version;
if (!pomVersion || pomVersion !== pkgVersion) {
  console.error(`Version mismatch: core/pom.xml has ${pomVersion}, npm/package.json has ${pkgVersion}.`);
  process.exit(1);
}

// The setup pages quote the agent instruction block that `jnav mcp-config` prints: they must not drift apart.
const { AGENT_INSTRUCTIONS } = createRequire(import.meta.url)(path.join(npmDir, 'bin', 'jnav.js'));
for (const f of ['docs/setup.md', 'docs/ru/setup.md']) {
  if (!fs.readFileSync(path.join(root, f), 'utf8').replace(/\r\n/g, '\n').includes(AGENT_INSTRUCTIONS)) {
    console.error(`${f} does not quote the agent instruction block of npm/bin/jnav.js (AGENT_INSTRUCTIONS) verbatim.`);
    process.exit(1);
  }
}

const skipTests = process.argv.includes('--skip-tests') ? ' -DskipTests' : '';
if (!skipTests) run('node --test tools/init.test.mjs tools/doctor.test.mjs tools/check.test.mjs tools/launcher.test.mjs tools/docs.test.mjs tools/regress.test.mjs tools/coverage.test.mjs', root); // the launcher, the documentation and the tools
run(`mvn -B -q package${skipTests}`, path.join(root, 'core'));

// Documents shipped in the package live at the repository root.
for (const f of ['README.md', 'LICENSE', 'CHANGELOG.md', 'THIRD-PARTY-NOTICES.md']) {
  fs.copyFileSync(path.join(root, f), path.join(npmDir, f));
}
fs.rmSync(path.join(npmDir, 'docs'), { recursive: true, force: true }); // a page renamed since the last build
fs.cpSync(path.join(root, 'docs'), path.join(npmDir, 'docs'), { recursive: true });

fs.mkdirSync(path.join(root, 'dist'), { recursive: true });
run('npm pack --pack-destination ../dist', npmDir);
// npm names the file of a scoped package "<scope>-<name>-<version>.tgz": keep a stable "jnav-<version>.tgz".
const packed = path.join(root, 'dist', `${pkg.name.replace(/^@/, '').replace('/', '-')}-${pkgVersion}.tgz`);
const tgz = path.join(root, 'dist', `jnav-${pkgVersion}.tgz`);
if (packed !== tgz) fs.renameSync(packed, tgz);
console.log(`\nDone: ${tgz}`);
