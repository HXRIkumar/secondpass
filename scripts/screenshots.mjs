#!/usr/bin/env node
// Take the screenshots in docs/screens from a running desk.
//
//   scripts/demo.sh --port 8800          (in one terminal)
//   node scripts/screenshots.mjs http://127.0.0.1:8800 docs/screens
//
// Needs Node 22 and Google Chrome; nothing is installed. Chrome runs without a
// window and is driven over its debugging socket. The official wording of the
// rules is switched off before any picture is taken: its publisher does not
// allow it to be passed on, so it must not end up in a committed image.

import { spawn } from 'node:child_process';
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const base = (process.argv[2] || 'http://127.0.0.1:8800').replace(/\/$/, '');
const out = process.argv[3] || 'docs/screens';
const chromePath = process.env.CHROME || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const WIDTH = 1440, HEIGHT = 900;

const profile = mkdtempSync(join(tmpdir(), 'secondpass-shots-'));
const chrome = spawn(chromePath, ['--headless=new', '--remote-debugging-port=0', `--user-data-dir=${profile}`,
  '--hide-scrollbars', '--force-color-profile=srgb', 'about:blank'], { stdio: ['ignore', 'ignore', 'pipe'] });

const socketUrl = await new Promise((resolve, reject) => {
  let seen = '';
  chrome.stderr.on('data', (d) => {
    seen += d;
    const m = seen.match(/DevTools listening on (ws:\/\/\S+)/);
    if (m) resolve(m[1]);
  });
  chrome.on('exit', () => reject(new Error('Chrome stopped before it was ready.')));
});

const ws = new WebSocket(socketUrl);
await new Promise((resolve) => ws.addEventListener('open', resolve, { once: true }));
let nextId = 0;
const waiting = new Map();
ws.addEventListener('message', (e) => {
  const msg = JSON.parse(e.data);
  if (msg.id && waiting.has(msg.id)) {
    const { resolve, reject } = waiting.get(msg.id);
    waiting.delete(msg.id);
    if (msg.error) reject(new Error(msg.error.message)); else resolve(msg.result);
  }
});
const send = (method, params = {}, sessionId) => new Promise((resolve, reject) => {
  const id = ++nextId;
  waiting.set(id, { resolve, reject });
  ws.send(JSON.stringify({ id, method, params, sessionId }));
});

const { targetId } = await send('Target.createTarget', { url: 'about:blank' });
const { sessionId } = await send('Target.attachToTarget', { targetId, flatten: true });
const page = (method, params) => send(method, params, sessionId);
await page('Page.enable');
await page('Emulation.setDeviceMetricsOverride', { width: WIDTH, height: HEIGHT, deviceScaleFactor: 2, mobile: false });

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function run(expression) {
  const r = await page('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true });
  if (r.exceptionDetails) throw new Error(r.exceptionDetails.exception?.description || r.exceptionDetails.text);
  return r.result.value;
}
const call = (path, body) => run(`fetch(${JSON.stringify(path)}, ${body === undefined ? '{}' :
  `{ method: 'POST', headers: { 'Content-Type': 'application/json' }, body: ${JSON.stringify(JSON.stringify(body))} }`}).then((r) => r.json())`);

async function open(hash) {
  await page('Page.navigate', { url: `${base}/?shot=${Date.now()}#${hash}` });
  // The desk redraws when its data arrives; wait until the page has stopped changing.
  let last = '';
  for (let i = 0; i < 40; i++) {
    await sleep(250);
    const now = await run('document.body.innerText.length + ":" + document.querySelectorAll("*").length');
    if (now === last && i > 3) break;
    last = now;
  }
}

async function shot(name, { full = false, scrollTo = null } = {}) {
  if (scrollTo) await run(`(() => { const e = [...document.querySelectorAll('h2')].find((h) => h.textContent.startsWith(${JSON.stringify(scrollTo)})); if (e) window.scrollTo(0, e.getBoundingClientRect().top + window.scrollY - 90); })()`);
  await sleep(200);
  const params = { format: 'png' };
  if (full) {
    const height = await run('Math.ceil(document.documentElement.scrollHeight)');
    params.clip = { x: 0, y: 0, width: WIDTH, height: Math.min(height, 6000), scale: 1 };
    params.captureBeyondViewport = true;
  }
  const { data } = await page('Page.captureScreenshot', params);
  writeFileSync(join(out, name + '.png'), Buffer.from(data, 'base64'));
  console.log('wrote', join(out, name + '.png'));
}

async function signIn(tenant) {
  await call('/api/logout', {}).catch(() => {});
  const r = await call('/api/login', { tenant, name: 'Asha' });
  if (r.error) throw new Error(`Could not sign in to ${tenant}: ${r.error}`);
}

try {
  mkdirSync(out, { recursive: true });
  await open('/');
  await run(`localStorage.setItem('sp.wording', 'off')`);
  await call('/api/logout', {}).catch(() => {});
  await open('/');
  await shot('01-sign-in');

  const { companies } = await call('/api/companies');
  const stats = [];
  for (const c of companies) {
    await signIn(c.id);
    const view = await call(`/api/t/${c.id}/cases`);
    const causes = await call(`/api/t/${c.id}/causes`).catch(() => ({}));
    stats.push({ company: c, cases: view.cases, shared: (causes.causes || []).filter((x) => (x.cases || x.invoices || []).length > 1).length });
  }
  const own = stats.filter((s) => s.company.rule_pack === 'pint-ae');

  // The desk: the company whose desk shows the most kinds of work.
  const mixed = own.slice().sort((a, b) => new Set(b.cases.map((c) => c.stage)).size - new Set(a.cases.map((c) => c.stage)).size
    || b.cases.filter((c) => c.stage === 'ready').length - a.cases.filter((c) => c.stage === 'ready').length)[0];
  await signIn(mixed.company.id);
  await open('/');
  await shot('02-desk');

  // Single cases: the company with the most corrections proved from a document, because those
  // show the most of what the checker does. Of its cases, the one with the most kinds of proof.
  let best = null;
  for (const s of own) {
    await signIn(s.company.id);
    const proved = [];
    for (const c of s.cases.filter((c) => c.stage === 'ready')) {
      const full = await call(`/api/t/${s.company.id}/cases/${c.case_id}`);
      const kinds = new Set(((full.versions || []).at(-1)?.changes || []).map((x) => String(x.strength || '').split(':')[0]));
      if (kinds.has('document')) proved.push({ id: c.case_id, kinds: kinds.size });
    }
    if (!best || proved.length > best.proved.length) best = { stat: s, proved };
  }
  const single = best.proved.length ? best.stat : mixed;
  await signIn(single.company.id);
  const ready = best.proved.sort((a, b) => b.kinds - a.kinds)[0]?.id
    || mixed.cases.filter((c) => c.stage === 'ready').sort((a, b) => b.changes - a.changes)[0]?.case_id;
  if (ready) {
    await open('/case/' + ready);
    await shot('03-case-corrected');
    await shot('04-case-proofs', { scrollTo: 'What was changed' });
    await shot('05-case-steps', { scrollTo: 'How it got here' });
    await shot('06-case-whole-page', { full: true });
  }
  // A question: prefer a case where part was proved and the rest was asked, and one the rules reject
  // for a missing fact, not for a broken format.
  const asks = single.cases.filter((c) => c.stage === 'needs_answer')
    .sort((a, b) => a.failed_rules.includes('SP-XSD') - b.failed_rules.includes('SP-XSD') || b.changes - a.changes)[0];
  if (asks) {
    await open('/case/' + asks.case_id);
    await shot('07-case-question');
    await shot('07b-case-question-asked', { scrollTo: 'Questions for you' });
  }
  await signIn(mixed.company.id);
  await open('/record');
  await shot('08-record');

  // One cause behind many rejections: the company with the most invoices sharing a cause.
  const batch = own.slice().sort((a, b) => b.shared - a.shared || b.cases.length - a.cases.length)[0];
  await signIn(batch.company.id);
  await open('/causes');
  await shot('09-causes');

  // Rule changes ahead: the room that holds invoices valid under the rules of today.
  const ahead = stats.find((s) => s.company.rule_pack !== 'pint-ae');
  if (ahead) {
    await signIn(ahead.company.id);
    await open('/ahead');
    await shot('10-rule-changes-ahead');
  }
} finally {
  ws.close();
  chrome.kill();
  await sleep(300);
  rmSync(profile, { recursive: true, force: true });
}
