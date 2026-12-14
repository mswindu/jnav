'use strict';
// The last line of the terminal while builds are resolved: how many are ready, what runs now and for how long.

const WIDTH = 20;
const TICK_MS = 1000;

function clock(ms) {
  const s = Math.floor(ms / 1000);
  const two = (n) => String(n).padStart(2, '0');
  const h = Math.floor(s / 3600);
  return h ? `${h}:${two(Math.floor(s / 60) % 60)}:${two(s % 60)}` : `${Math.floor(s / 60)}:${two(s % 60)}`;
}

/** @param running { name, tool, ms } or null; @param columns the line is cut to fit: a wrapped one could not be erased */
function line({ done, total, running, ms }, columns) {
  const filled = total ? Math.floor((WIDTH * Math.min(done, total)) / total) : 0;
  const bar = `[${'#'.repeat(filled)}${'.'.repeat(WIDTH - filled)}] ${done}/${total}`;
  const text = `${bar}  ${clock(ms)}  ${running ? `${running.name}: ${running.tool} is running, ${clock(running.ms)}` : 'working...'}`;
  let width = 0;
  let cut = '';
  for (const c of text) {
    width += c.codePointAt(0) >= 0x1100 ? 2 : 1; // Chinese, Korean, emoji: two columns
    if (width >= columns) break;
    cut += c;
  }
  return cut;
}

/**
 * Keeps the status line below everything printed through {@code say}.
 * @param out a terminal, or null: then nothing but the printed lines appears
 */
function progress(total, out, print) {
  if (!out) return { say: print, live: false, start() {}, finish() {}, stop() {} };
  const began = Date.now();
  let done = 0;
  let running = null;
  let stopped = false;
  const erase = () => out.write('\r\x1b[K');
  const draw = () => {
    const now = Date.now();
    const current = running && { ...running, ms: now - running.since };
    out.write(`\r\x1b[K${line({ done, total, running: current, ms: now - began }, out.columns || 80)}`);
  };
  const timer = setInterval(draw, TICK_MS);
  draw();
  return {
    live: true,
    say(text) {
      erase();
      print(text);
      draw();
    },
    start(name, tool) {
      running = { name, tool, since: Date.now() };
      draw();
    },
    finish() {
      done++;
      running = null;
      draw();
    },
    stop() {
      if (stopped) return;
      stopped = true;
      clearInterval(timer);
      erase();
    },
  };
}

module.exports = { progress, line, clock };
