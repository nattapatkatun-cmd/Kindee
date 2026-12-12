'use strict';
// Unit tests for worker/worker.js (the Cloudflare Worker that proxies Gemini).
// The Worker is an ES module in a package without "type": "module", so it is copied to a
// temp .mjs file and imported there. fetch() and the QUOTA KV are replaced with fakes; no
// network is touched.

const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { pathToFileURL } = require('url');

const SRC = path.join(__dirname, '..', 'worker', 'worker.js');
let workerPromise;
function loadWorker() {
  if (!workerPromise) {
    workerPromise = (async () => {
      const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'kindee-worker-'));
      const file = path.join(dir, 'worker.mjs');
      fs.copyFileSync(SRC, file);
      return (await import(pathToFileURL(file).href)).default;
    })();
  }
  return workerPromise;
}

function fakeKV(initial) {
  const store = new Map(Object.entries(initial || {}));
  return { store, get: async (k) => (store.has(k) ? store.get(k) : null), put: async (k, v) => { store.set(k, String(v)); } };
}

// Routes fetch() by URL. `gemini` is a queue of Gemini responses, one per call.
function installFetch({ verified = true, allowed = true, gemini = [] }) {
  const calls = { gemini: [] };
  const realFetch = globalThis.fetch;
  globalThis.fetch = async (url, opts) => {
    const u = String(url);
    if (u.includes('identitytoolkit')) {
      const users = [{ localId: 'uid-1', email: 'me@example.com', emailVerified: verified }];
      return new Response(JSON.stringify({ users }), { status: 200 });
    }
    if (u.includes('firestore.googleapis.com')) {
      return new Response('{}', { status: allowed ? 200 : 404 });
    }
    if (u.includes('generativelanguage')) {
      const key = new URL(u).searchParams.get('key');
      calls.gemini.push(key);
      const next = gemini.shift();
      return new Response(JSON.stringify(next), { status: 200 });
    }
    throw new Error('unexpected fetch ' + u);
  };
  return { calls, restore: () => { globalThis.fetch = realFetch; } };
}

const env = (kv, extra) => Object.assign({
  GEMINI_KEYS: 'key-a,key-b',
  FIREBASE_WEB_API_KEY: 'web',
  DAILY_LIMIT: '20',
  QUOTA: kv,
}, extra || {});

function aiRequest() {
  return new Request('https://worker.test/gemini', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: 'Bearer tok' },
    body: JSON.stringify({ contents: [{ parts: [{ text: 'hi' }] }] }),
  });
}

const OK = { candidates: [{ content: { parts: [{ text: 'ok' }] } }] };
const ERR_LIMIT_WORD = { error: { code: 400, status: 'INVALID_ARGUMENT', message: 'Request payload size exceeds the limit: 20000 bytes.' } };
const ERR_BAD_JSON = { error: { code: 400, status: 'INVALID_ARGUMENT', message: 'Invalid JSON payload received.' } };
const ERR_RATE = { error: { code: 429, status: 'RESOURCE_EXHAUSTED', message: 'Resource has been exhausted (e.g. check quota).' } };

test('/health reports a version newer than the one deployed before this change', async () => {
  const worker = await loadWorker();
  const res = await worker.fetch(new Request('https://worker.test/health'), env(fakeKV()));
  const body = await res.json();
  assert.notStrictEqual(body.version, '2026-07-25.1', 'WORKER_VERSION must be bumped with every change to this file');
  assert.match(body.version, /^\d{4}-\d{2}-\d{2}\.\d+$/);
});

test('an account whose email is not verified is refused before any AI call', async () => {
  const worker = await loadWorker();
  const f = installFetch({ verified: false, gemini: [OK] });
  try {
    const res = await worker.fetch(aiRequest(), env(fakeKV()));
    assert.strictEqual(res.status, 403);
    assert.strictEqual((await res.json()).error, 'not_verified');
    assert.strictEqual(f.calls.gemini.length, 0, 'Gemini must not be called');
  } finally { f.restore(); }
});

test('a verified account gets the Gemini response through', async () => {
  const worker = await loadWorker();
  const f = installFetch({ verified: true, gemini: [OK] });
  try {
    const kv = fakeKV();
    const res = await worker.fetch(aiRequest(), env(kv));
    assert.strictEqual(res.status, 200);
    assert.deepStrictEqual(await res.json(), OK);
  } finally { f.restore(); }
});

test('a 400 whose message merely contains "limit" is returned as-is, without rotating keys', async () => {
  const worker = await loadWorker();
  const f = installFetch({ gemini: [ERR_LIMIT_WORD, OK] });
  try {
    const res = await worker.fetch(aiRequest(), env(fakeKV()));
    const body = await res.json();
    assert.deepStrictEqual(body, { error: ERR_LIMIT_WORD.error }, 'the real error reaches the app');
    assert.strictEqual(f.calls.gemini.length, 1, 'no second key is tried for a non-rate-limit error');
  } finally { f.restore(); }
});

test('a non-rate-limit error gives the daily quota back', async () => {
  const worker = await loadWorker();
  const f = installFetch({ gemini: [ERR_BAD_JSON] });
  try {
    const kv = fakeKV({ [`q:uid-1:${kvDay()}`]: '3' });
    const res = await worker.fetch(aiRequest(), env(kv));
    assert.deepStrictEqual(await res.json(), { error: ERR_BAD_JSON.error });
    assert.strictEqual(kv.store.get(`q:uid-1:${kvDay()}`), '3', 'the failed call must not cost a quota slot');
  } finally { f.restore(); }
});

test('a real rate limit (429 RESOURCE_EXHAUSTED) still moves on to the next key', async () => {
  const worker = await loadWorker();
  const f = installFetch({ gemini: [ERR_RATE, OK] });
  try {
    const res = await worker.fetch(aiRequest(), env(fakeKV()));
    assert.deepStrictEqual(await res.json(), OK);
    assert.deepStrictEqual(f.calls.gemini, ['key-a', 'key-b']);
  } finally { f.restore(); }
});

// Same day computation as worker.js (QUOTA_TZ_OFFSET_HOURS default 7, app boundary 04:00).
function kvDay() {
  return new Date(Date.now() + (7 - 4) * 3600000).toISOString().slice(0, 10);
}

test('the Worker default model and the frontend direct-call model are the same', async () => {
  const worker = await loadWorker();
  const res = await worker.fetch(new Request('https://worker.test/health'), env(fakeKV(), { GEMINI_MODEL: undefined }));
  const { model } = await res.json();
  const html = fs.readFileSync(path.join(__dirname, '..', 'index.html'), 'utf8');
  const m = /models\/([a-z0-9.\-]+):generateContent/.exec(html);
  assert.ok(m, 'index.html calls a Gemini model directly');
  assert.strictEqual(m[1], model, 'bump both places together');
});

test('no Gemini request sets temperature: the model default (1.0) is used everywhere', () => {
  const html = fs.readFileSync(path.join(__dirname, '..', 'index.html'), 'utf8');
  const hits = html.split('\n').filter((l) => /\btemperature\s*:/.test(l));
  assert.deepStrictEqual(hits, [], 'remove temperature from generationConfig (Gemini 3 default is 1.0)');
});
