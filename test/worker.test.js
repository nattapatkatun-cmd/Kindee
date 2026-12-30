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
  return { store, get: async (k) => (store.has(k) ? store.get(k) : null), put: async (k, v) => { store.set(k, String(v)); }, delete: async (k) => { store.delete(k); } };
}

// Routes fetch() by URL. `gemini` is a queue of Gemini responses, one per call.
function installFetch({ verified = true, allowed = true, allowStatus, gemini = [] }) {
  const calls = { gemini: [], bodies: [] };
  const realFetch = globalThis.fetch;
  globalThis.fetch = async (url, opts) => {
    const u = String(url);
    if (u.includes('identitytoolkit')) {
      const users = [{ localId: 'uid-1', email: 'me@example.com', emailVerified: verified }];
      return new Response(JSON.stringify({ users }), { status: 200 });
    }
    if (u.includes('firestore.googleapis.com')) {
      return new Response('{}', { status: allowStatus || (allowed ? 200 : 404) });
    }
    if (u.includes('generativelanguage')) {
      const key = new URL(u).searchParams.get('key');
      calls.gemini.push(key);
      calls.bodies.push(JSON.parse(opts.body));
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

function aiRequest(extraBody) {
  return new Request('https://worker.test/gemini', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: 'Bearer tok' },
    body: JSON.stringify(Object.assign({ contents: [{ parts: [{ text: 'hi' }] }] }, extraBody || {})),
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

test('Worker: a Gemini 3 request with no thinkingConfig is sent with thinkingLevel low', async () => {
  const worker = await loadWorker();
  const f = installFetch({ gemini: [OK] });
  try {
    await worker.fetch(aiRequest({ generationConfig: { responseMimeType: 'application/json' } }), env(fakeKV(), { GEMINI_MODEL: 'gemini-3.6-flash' }));
    const sent = f.calls.bodies[0];
    assert.deepStrictEqual(sent.generationConfig, { responseMimeType: 'application/json', thinkingConfig: { thinkingLevel: 'low' } });
    assert.deepStrictEqual(sent.contents, [{ parts: [{ text: 'hi' }] }], 'the rest of the body is untouched');
  } finally { f.restore(); }
});

test('Worker: a caller-set thinkingConfig (thinkingBudget) is left alone and never mixed with thinkingLevel', async () => {
  const worker = await loadWorker();
  const f = installFetch({ gemini: [OK] });
  try {
    await worker.fetch(aiRequest({ generationConfig: { thinkingConfig: { thinkingBudget: 1024 } } }), env(fakeKV(), { GEMINI_MODEL: 'gemini-3.6-flash' }));
    assert.deepStrictEqual(f.calls.bodies[0].generationConfig, { thinkingConfig: { thinkingBudget: 1024 } });
  } finally { f.restore(); }
});

test('Worker: thinkingLevel is not added for the 2.5 series, which takes thinkingBudget', async () => {
  const worker = await loadWorker();
  const f = installFetch({ gemini: [OK] });
  try {
    await worker.fetch(aiRequest(), env(fakeKV(), { GEMINI_MODEL: 'gemini-2.5-flash' }));
    assert.strictEqual(f.calls.bodies[0].generationConfig, undefined);
  } finally { f.restore(); }
});

const { load: loadExtract } = require('./helpers/extract');
test('index.html withDefaultThinking mirrors the Worker rule', () => {
  const ctx = loadExtract(['withDefaultThinking']);
  const plain = { contents: [{ parts: [{ text: 'x' }] }] };
  // The sandbox has its own Object prototype, so compare through JSON rather than deepStrictEqual.
  const out = JSON.parse(JSON.stringify(ctx.withDefaultThinking(plain, 'gemini-3.8-flash')));
  assert.deepStrictEqual(out.generationConfig, { thinkingConfig: { thinkingLevel: 'low' } });
  assert.strictEqual(plain.generationConfig, undefined, 'the caller object is not mutated');
  const budget = { generationConfig: { thinkingConfig: { thinkingBudget: 512 } } };
  assert.strictEqual(ctx.withDefaultThinking(budget, 'gemini-3.8-flash'), budget);
  assert.strictEqual(ctx.withDefaultThinking(plain, 'gemini-2.5-flash'), plain);
});

test('geminiResponseText joins every text part and skips thought parts', () => {
  const ctx = loadExtract(['geminiResponseText']);
  const split = { candidates: [{ content: { parts: [{ text: '{"a":' }, { text: '1}', thoughtSignature: 'x' }] } }] };
  assert.strictEqual(ctx.geminiResponseText(split), '{"a":1}');
  const withThought = { candidates: [{ content: { parts: [{ text: 'thinking...', thought: true }, { text: '{}' }] } }] };
  assert.strictEqual(ctx.geminiResponseText(withThought), '{}');
  assert.strictEqual(ctx.geminiResponseText({}), '');
  assert.strictEqual(ctx.geminiResponseText({ candidates: [{ finishReason: 'SAFETY' }] }), '');
});

test('no Gemini reply is read from parts[0] alone', () => {
  const html = fs.readFileSync(path.join(__dirname, '..', 'index.html'), 'utf8');
  const hits = html.split('\n').map((l, i) => [i + 1, l.trim()])
    .filter(([, l]) => /parts\[0\]\s*\??\s*\.?\s*(parts\[0\]\.)?text|content\.parts\[0\]/.test(l) && !l.startsWith('//'));
  assert.deepStrictEqual(hits, [], 'use geminiResponseText(data)');
});

test('every Gemini call allows at least 90 s before the client gives up', () => {
  const html = fs.readFileSync(path.join(__dirname, '..', 'index.html'), 'utf8');
  const short = html.split('\n').map((l, i) => [i + 1, l]).filter(([, l]) => /\b(30000|40000|45000)\b/.test(l));
  assert.deepStrictEqual(short, [], 'raise these Gemini timeouts to 90000');
  assert.match(html, /timeoutMs \|\| 90000/);
});

test('Worker: a Gemini call that never answers ends with an error and the quota back, before the app gives up', async () => {
  const worker = await loadWorker();
  const realFetch = globalThis.fetch;
  const realTimeout = AbortSignal.timeout;
  let geminiCalls = 0;
  // A short budget stands in for the real 60 s: every signal the Worker makes fires at once.
  AbortSignal.timeout = () => AbortSignal.abort(new DOMException('timed out', 'TimeoutError'));
  globalThis.fetch = async (url, opts) => {
    const u = String(url);
    if (u.includes('identitytoolkit')) {
      return new Response(JSON.stringify({ users: [{ localId: 'uid-1', email: 'me@example.com', emailVerified: true }] }), { status: 200 });
    }
    if (u.includes('firestore.googleapis.com')) return new Response('{}', { status: 200 });
    geminiCalls++;
    if (opts.signal && opts.signal.aborted) throw opts.signal.reason;
    throw new Error('the Gemini call was sent without a timeout');
  };
  try {
    const kv = fakeKV();
    const res = await worker.fetch(aiRequest(), env(kv));
    const data = await res.json();
    assert.ok(data.error && /ไม่พร้อมใช้งาน/.test(data.error.message), 'the app gets an error it can show');
    assert.strictEqual(geminiCalls, 1, 'no further keys are tried once time is up');
    assert.strictEqual(kv.store.get('q:uid-1:' + kvDay()), '0', 'the quota is given back');
  } finally {
    globalThis.fetch = realFetch;
    AbortSignal.timeout = realTimeout;
  }
});

// ── Polar AccessLink ──
const polarEnv = (kv, extra) => env(fakeKV(), Object.assign({
  POLAR: kv, POLAR_CLIENT_ID: 'cid', POLAR_CLIENT_SECRET: 'csecret', POLAR_OWNER_EMAIL: 'Me@Example.com',
}, extra || {}));
const polarKV = (initial) => {
  const kv = fakeKV(initial);
  kv.delete = async (k) => { kv.store.delete(k); };
  return kv;
};
const polarReq = (p, body) => new Request('https://worker.test/polar/' + p, {
  method: 'POST',
  headers: { 'Content-Type': 'application/json', Authorization: 'Bearer tok' },
  body: JSON.stringify(body || {}),
});
const LINKED = { 'polar:uid-1': JSON.stringify({ token: 'polar-tok', polarUserId: 7 }) };
const NIGHT = {
  date: '2026-12-24', sleep_start_time: '2026-12-23T23:40:00+07:00', sleep_end_time: '2026-12-24T07:10:00+07:00',
  light_sleep: 14400, deep_sleep: 4500, rem_sleep: 5400, unrecognized_sleep_stage: 0,
};

function installPolar(routes) {
  const real = globalThis.fetch;
  const calls = [];
  globalThis.fetch = async (url, opts) => {
    const u = String(url);
    if (u.includes('identitytoolkit')) {
      return new Response(JSON.stringify({ users: [{ localId: 'uid-1', email: 'me@example.com', emailVerified: true }] }), { status: 200 });
    }
    calls.push({ u, opts });
    for (const [frag, reply] of Object.entries(routes)) {
      if (u.endsWith(frag)) return new Response(reply.body === undefined ? null : JSON.stringify(reply.body), { status: reply.status || 200 });
    }
    throw new Error('unexpected fetch ' + u);
  };
  return { calls, restore: () => { globalThis.fetch = real; } };
}

test('Polar: only the owner account can use it, and it is hidden until configured', async () => {
  const worker = await loadWorker();
  const f = installPolar({});
  try {
    const status = async (e) => (await worker.fetch(polarReq('status'), e)).json();
    assert.deepStrictEqual(await status(polarEnv(polarKV())), { available: true, connected: false });
    assert.strictEqual((await status(polarEnv(polarKV(), { POLAR_OWNER_EMAIL: 'other@example.com' }))).available, false);
    assert.strictEqual((await status(polarEnv(polarKV(), { POLAR_CLIENT_SECRET: '' }))).available, false);
    const res = await worker.fetch(polarReq('sync'), polarEnv(polarKV(LINKED), { POLAR_OWNER_EMAIL: 'other@example.com' }));
    assert.strictEqual(res.status, 403);
    assert.strictEqual(f.calls.length, 0, 'Polar is never called for anyone else');
  } finally { f.restore(); }
});

test('Polar: connect then exchange stores the token server-side; the state works once', async () => {
  const worker = await loadWorker();
  const kv = polarKV();
  const f = installPolar({ '/oauth2/token': { body: { access_token: 'polar-tok', x_user_id: 7 } }, '/v3/users': { status: 409, body: {} } });
  try {
    const url = new URL((await (await worker.fetch(polarReq('connect'), polarEnv(kv))).json()).url);
    const state = url.searchParams.get('state');
    assert.ok(state.startsWith('polar-'), 'initPolar() recognises its own state by this prefix');
    const res = await worker.fetch(polarReq('exchange', { code: 'c', state }), polarEnv(kv));
    const text = await res.text();
    assert.strictEqual(res.status, 200, text);
    assert.ok(!text.includes('polar-tok'), 'the token never reaches the app');
    assert.strictEqual(JSON.parse(kv.store.get('polar:uid-1')).token, 'polar-tok');
    const again = await worker.fetch(polarReq('exchange', { code: 'c', state }), polarEnv(kv));
    assert.strictEqual(again.status, 400);
  } finally { f.restore(); }
});

test("Polar: a state issued to another account is refused", async () => {
  const worker = await loadWorker();
  const f = installPolar({});
  try {
    const res = await worker.fetch(polarReq('exchange', { code: 'c', state: 'polar-x' }), polarEnv(polarKV({ 'state:polar-x': 'uid-2' })));
    assert.strictEqual(res.status, 400);
    assert.strictEqual(f.calls.length, 0);
  } finally { f.restore(); }
});

test('Polar: sync merges the three sources into one night dated by the wake morning', async () => {
  const worker = await loadWorker();
  const f = installPolar({
    '/users/sleep': { body: { nights: [NIGHT] } },
    '/users/nightly-recharge': { body: { recharges: [{ date: '2026-12-24', heart_rate_avg: 52, heart_rate_variability_avg: 48, breathing_rate_avg: 14.26 }] } },
    '/exercises': { body: [{ id: '2AC312F', start_time: '2026-12-24T18:00:00', duration: 'PT1H5M30S', calories: 320, heart_rate: { average: 118 }, sport: 'OTHER', detailed_sport_info: 'STRENGTH_TRAINING' }, { id: 'x', start_time: 'bad', duration: 'PT1H' }] },
    '/users/activities': { body: [{ start_time: '2026-12-24T00:00:00', steps: 8823 }, { start_time: '2026-12-24T12:00:00', steps: 100 }, { start_time: '2026-12-23T00:00:00', steps: 0 }] },
    '/users/cardio-load': { body: [{ date: '2026-12-24', strain: 57.6, tolerance: 46.2 }, { date: '2026-12-23', strain: 0, tolerance: 0 }] },
  });
  try {
    const d = await (await worker.fetch(polarReq('sync'), polarEnv(polarKV(LINKED)))).json();
    assert.deepStrictEqual(d.warnings, []);
    assert.deepStrictEqual(d.steps, [{ date: '2026-12-24', steps: 8823 }]);
    assert.deepStrictEqual(d.exercises, [{ id: '2AC312F', start: '2026-12-24T18:00:00', min: 66, kcal: 320, avgHr: 118, sport: 'OTHER', detail: 'STRENGTH_TRAINING' }]);
    assert.deepStrictEqual(d.nights, [{
      date: '2026-12-24', hours: 6.75, timeInBed: 7.5, deepSleep: 75, remSleep: 90, bedtime: '23:40', wakeTime: '07:10',
      hrv: 48, respRate: 14.3, nightHR: 52, polarStrain: 58, polarTolerance: 46,
    }]);
  } finally { f.restore(); }
});

test('Polar: an unexpected response is reported by field name and writes nothing', async () => {
  const worker = await loadWorker();
  const f = installPolar({
    '/users/sleep': { body: { nights: [{ date: '2026-12-24', deepSleepSecs: 4500 }] } },
    '/users/nightly-recharge': { status: 403 },
    '/users/cardio-load': { status: 204 },
    '/users/activities': { status: 204 },
    '/exercises': { status: 204 },
  });
  try {
    const d = await (await worker.fetch(polarReq('sync'), polarEnv(polarKV(LINKED)))).json();
    assert.deepStrictEqual(d.nights, []);
    assert.deepStrictEqual(d.warnings, [
      { source: 'nightly-recharge', problem: 'http 403' },
      { source: 'sleep', problem: 'fields', fields: ['date', 'deepSleepSecs'] },
    ].sort((a, b) => (a.source === 'sleep' ? -1 : 1)));
  } finally { f.restore(); }
});

test('Polar: a revoked token drops the link so the app asks to reconnect', async () => {
  const worker = await loadWorker();
  const kv = polarKV(LINKED);
  const f = installPolar({ '/users/sleep': { status: 401 }, '/users/nightly-recharge': { status: 401 }, '/users/cardio-load': { status: 401 }, '/users/activities': { status: 401 }, '/exercises': { status: 401 } });
  try {
    const res = await worker.fetch(polarReq('sync'), polarEnv(kv));
    assert.strictEqual(res.status, 409);
    assert.strictEqual((await res.json()).error, 'not_connected');
    assert.ok(!kv.store.has('polar:uid-1'));
  } finally { f.restore(); }
});

test('a Firestore quota error is not "not allowed", and a confirmed account keeps working through it', async () => {
  const worker = await loadWorker(), kv = fakeKV();
  const call = async (opts) => {
    const net = installFetch(Object.assign({ gemini: [OK] }, opts));
    try { const res = await worker.fetch(aiRequest(), env(kv)); return [res.status, (await res.json()).error, net.calls.gemini.length]; } finally { net.restore(); }
  };
  assert.deepStrictEqual(await call({ allowStatus: 429 }), [503, 'allowlist_unavailable', 0], 'never confirmed: no AI, and the real reason');
  assert.deepStrictEqual(await call({}), [200, undefined, 1]);
  assert.deepStrictEqual(await call({ allowStatus: 429 }), [200, undefined, 1]);
  assert.deepStrictEqual(await call({ allowed: false }), [403, 'not_allowed', 0], 'removed from the list');
  assert.deepStrictEqual(await call({ allowStatus: 429 }), [503, 'allowlist_unavailable', 0], 'and forgotten');
});
