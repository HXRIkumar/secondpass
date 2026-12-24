#!/usr/bin/env node
// Turn one of the animation pages in docs/demo into a GIF.
//
//   node scripts/record-gif.mjs docs/demo/same-invoice.html docs/images/same-invoice.gif
//
// The page exposes window.length (seconds) and window.show(t). Chrome runs
// without a window, each frame is photographed over the debugging socket, and
// ffmpeg joins them. Needs Node 22, Google Chrome and ffmpeg; nothing is installed.

import { spawn, spawnSync } from 'node:child_process';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const [source, target] = process.argv.slice(2);
if (!source || !target) {
  console.error('usage: record-gif.mjs <page.html> <out.gif>');
  process.exit(2);
}
const chromePath = process.env.CHROME || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const WIDTH = 1120, HEIGHT = 690, FPS = 10;

const work = mkdtempSync(join(tmpdir(), 'secondpass-gif-'));
const chrome = spawn(chromePath, ['--headless=new', '--remote-debugging-port=0', `--user-data-dir=${join(work, 'profile')}`,
  '--hide-scrollbars', '--force-color-profile=srgb', 'about:blank'], { stdio: ['ignore', 'ignore', 'pipe'] });

const socketUrl = await new Promise((done, fail) => {
  let seen = '';
  chrome.stderr.on('data', (d) => {
    seen += d;
    const m = seen.match(/DevTools listening on (ws:\/\/\S+)/);
    if (m) done(m[1]);
  });
  chrome.on('exit', () => fail(new Error('Chrome stopped before it was ready.')));
});

const ws = new WebSocket(socketUrl);
await new Promise((done) => ws.addEventListener('open', done, { once: true }));
let nextId = 0;
const waiting = new Map();
ws.addEventListener('message', (e) => {
  const msg = JSON.parse(e.data);
  if (msg.id && waiting.has(msg.id)) {
    const { done, fail } = waiting.get(msg.id);
    waiting.delete(msg.id);
    if (msg.error) fail(new Error(msg.error.message)); else done(msg.result);
  }
});
const send = (method, params = {}, sessionId) => new Promise((done, fail) => {
  const id = ++nextId;
  waiting.set(id, { done, fail });
  ws.send(JSON.stringify({ id, method, params, sessionId }));
});

let frames = 0;
try {
  const { targetId } = await send('Target.createTarget', { url: 'about:blank' });
  const { sessionId } = await send('Target.attachToTarget', { targetId, flatten: true });
  const page = (method, params) => send(method, params, sessionId);
  await page('Page.enable');
  await page('Emulation.setDeviceMetricsOverride', { width: WIDTH, height: HEIGHT, deviceScaleFactor: 1, mobile: false });
  const loaded = new Promise((done) => {
    const onMessage = (e) => {
      if (JSON.parse(e.data).method === 'Page.loadEventFired') { ws.removeEventListener('message', onMessage); done(); }
    };
    ws.addEventListener('message', onMessage);
  });
  await page('Page.navigate', { url: pathToFileURL(resolve(source)).href });
  await loaded;
  const evaluate = async (expression) => {
    const r = await page('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true });
    if (r.exceptionDetails) throw new Error(r.exceptionDetails.exception?.description || r.exceptionDetails.text);
    return r.result.value;
  };
  await evaluate('document.fonts.ready.then(() => true)');
  const seconds = await evaluate('window.length');
  frames = Math.round(seconds * FPS);
  for (let i = 0; i < frames; i++) {
    // Draw the moment, then wait for the browser to paint it before the photograph.
    await evaluate(`new Promise((done) => { window.show(${i / FPS}); requestAnimationFrame(() => requestAnimationFrame(() => done(true))); })`);
    const { data } = await page('Page.captureScreenshot', { format: 'png' });
    writeFileSync(join(work, `f${String(i).padStart(4, '0')}.png`), Buffer.from(data, 'base64'));
  }
} finally {
  ws.close();
  chrome.kill();
}

const made = spawnSync('ffmpeg', ['-y', '-loglevel', 'error', '-framerate', String(FPS), '-i', join(work, 'f%04d.png'),
  '-vf', 'split[a][b];[a]palettegen=max_colors=96:stats_mode=diff[p];[b][p]paletteuse=dither=none:diff_mode=rectangle',
  '-loop', '0', target], { stdio: 'inherit' });
rmSync(work, { recursive: true, force: true });
if (made.status !== 0) process.exit(made.status ?? 1);
console.log(`${target}: ${frames} frames at ${FPS} a second`);
// Chrome can take a while to let go of its pipe; the work is done, so leave.
process.exit(0);
