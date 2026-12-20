'use strict';
// Starts the MCP server the way an agent does, from the entry `jnav init` wrote, and makes one lookup.
const { spawn, spawnSync } = require('node:child_process');
const path = require('node:path');

/** Set in this shell, but not for an agent started from the GUI: only what the entry itself sets may count. */
const SHELL_ONLY = /^(JAVA_HOME|JNAV_JAVA_HOME|JNAV_PROJECT_DIR)$/i;

/**
 * Asks the server for {@code want.query} in {@code want.dir}. Resolves to null if the answer is right ({@code want.from},
 * the jar's coordinates, is in it), else to the reason.
 * @param server {command, args, env} of the agent's entry
 */
function check(server, want, timeoutMs = 90_000) {
  return new Promise((resolve) => {
    const env = {};
    for (const [k, v] of Object.entries(process.env)) if (!SHELL_ONLY.test(k)) env[k] = v;
    Object.assign(env, server.env);
    const child = spawn(server.command, server.args, {
      cwd: want.dir, env, stdio: ['pipe', 'pipe', 'pipe'], windowsHide: true, detached: process.platform !== 'win32',
    });
    let stderr = '';
    let out = '';
    let finished = false;
    const finish = (reason) => {
      if (finished) return;
      finished = true;
      clearTimeout(timer);
      if (reason) {
        stop(child);
        resolve(reason);
        return;
      }
      // ends by itself when its input ends, and stores the JVM archive that makes the agent's first start faster
      const impatient = setTimeout(() => stop(child), 10_000);
      child.on('close', () => {
        clearTimeout(impatient);
        resolve(null);
      });
      child.stdin.end();
    };
    const timer = setTimeout(() => finish(`no answer after ${Math.round(timeoutMs / 1000)} s`), timeoutMs);
    const send = (message) => child.stdin.write(JSON.stringify({ jsonrpc: '2.0', ...message }) + '\n');

    const receive = (line) => {
      let m;
      try {
        m = JSON.parse(line);
      } catch (_) {
        finish(`the server wrote something that is not MCP: ${line.slice(0, 200)}`);
        return;
      }
      if ((m.id === 1 || m.id === 2) && m.error) {
        finish(`the server answered with an error: ${m.error.message}`);
      } else if (m.id === 1) {
        send({ method: 'notifications/initialized' });
        send({ id: 2, method: 'tools/call', params: { name: 'java_lookup', arguments: { query: want.query, project_dir: want.dir } } });
      } else if (m.id === 2) {
        const text = (m.result.content || []).map((c) => c.text || '').join('\n');
        const right = !m.result.isError && text.includes(want.from || want.query);
        finish(right ? null : `unexpected answer to java_lookup "${want.query}": ${text.slice(0, 300)}`);
      }
    };

    child.on('error', (e) => finish(`cannot start ${server.command}: ${e.message}`));
    child.on('close', (code) => finish(`the server stopped with code ${code}${stderr.trim() ? `: ${stderr.trim().slice(-500)}` : ''}`));
    child.stdin.on('error', () => { /* the server stopped: 'close' says why */ });
    child.stderr.setEncoding('utf8').on('data', (d) => { stderr += d; });
    child.stdout.setEncoding('utf8').on('data', (d) => {
      out += d;
      for (let nl; !finished && (nl = out.indexOf('\n')) >= 0;) {
        const line = out.slice(0, nl);
        out = out.slice(nl + 1);
        if (line.trim()) receive(line);
      }
    });
    send({ id: 1, method: 'initialize', params: { protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name: 'jnav-init', version: '1' } } });
  });
}

/** Stops the launcher and the JVM it started: killing the launcher alone would leave the JVM running. */
function stop(child) {
  if (child.pid === undefined || child.exitCode !== null) return;
  if (process.platform === 'win32') {
    // by its full path: a bare name would be looked for in the current directory first, which is the project
    const taskkill = path.join(process.env.SystemRoot || 'C:\\Windows', 'System32', 'taskkill.exe');
    spawnSync(taskkill, ['/T', '/F', '/PID', String(child.pid)], { stdio: 'ignore', windowsHide: true });
    return;
  }
  try {
    process.kill(-child.pid, 'SIGKILL'); // its process group, see detached above
  } catch (_) { /* already gone */ }
}

module.exports = { check };
