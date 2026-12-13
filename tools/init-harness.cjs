// Runs `jnav init` or `jnav doctor` for tools/sandbox.mjs with what it needs from the machine replaced, so that no JVM,
// build tool or network is involved. JNAV_TEST_FAKES is a JSON file:
//   java      what findJava gives (default: a suitable JDK in a standard place)
//   probe     the core's answer to init-probe (array of objects)
//   warm      the core's answer to warm (array of objects); warmExit: its exit code
//   terminal  stdin and stdout count as a terminal
//   problem   what the check of the MCP server finds (default: nothing)
//   launcher  the path jnav runs from (default: npm/bin/jnav.js of this tree)
//   log       a file that gets each call as a JSON line: {core: [args]} or {check: {server, want}}
const fs = require('node:fs');
const path = require('node:path');

const fakes = JSON.parse(fs.readFileSync(process.env.JNAV_TEST_FAKES, 'utf8'));
const log = (o) => fs.appendFileSync(fakes.log, JSON.stringify(o) + '\n');

if (process.argv[2] === 'core') {
  const args = process.argv.slice(3);
  log({ core: args });
  const out = Buffer.from((args[0] === 'warm' ? fakes.warm : fakes.probe).map((o) => JSON.stringify(o) + '\n').join(''));
  // in two pieces, cut inside a character and a line: a pipe does not keep lines together
  const cut = out.findIndex((b) => b > 127) + 1 || Math.floor(out.length / 2);
  process.stdout.write(out.subarray(0, cut), () => setTimeout(() => {
    process.stdout.write(out.subarray(cut), () => process.exit(args[0] === 'warm' ? fakes.warmExit : 0));
  }, 50));
} else {
  const bin = path.join(__dirname, '..', 'npm', 'bin');
  const launcher = path.join(bin, 'jnav.js');
  const { AGENT_INSTRUCTIONS, suitableJavaHome, userPath } = require(launcher);
  const command = process.argv[2];
  require(path.join(bin, `${command}.js`))[command](process.argv.slice(3), {
    launcher: fakes.launcher || launcher,
    instructions: AGENT_INSTRUCTIONS,
    userPath,
    suitableJavaHome,
    terminal: fakes.terminal,
    findJava: () => {
      if (!fakes.java) throw new Error('Java must not be looked for');
      return fakes.java;
    },
    coreCommand: (java, args) => ({ command: process.execPath, args: [__filename, 'core', ...args] }),
    check: async (server, want) => {
      log({ check: { server, want } });
      return fakes.problem;
    },
  }).catch((e) => {
    process.stderr.write(`${e.stack}\n`);
    process.exit(3);
  });
}
