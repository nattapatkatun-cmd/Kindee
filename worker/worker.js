// กินดี — Cloudflare Worker
// ทำ 2 หน้าที่:
//   1. POST /gemini  — proxy ไป Gemini API โดยเก็บ API keys ไว้ฝั่ง server,
//      ตรวจ Firebase ID token ของผู้ใช้, เช็ค allowedEmails (closed beta)
//      แล้วจำกัดโควตา AI ต่อคนต่อวัน (KV)
//   2. POST /  (มี header x-target-url) — passthrough เดิมสำหรับ Google Sheets
//      webhook (จำกัดปลายทางเฉพาะ script.google.com)
//   3. /polar/*  — เชื่อม Polar AccessLink (การนอน, HRV, Cardio Load, ก้าวเดิน, การออกกำลังกาย) เฉพาะบัญชีเจ้าของ
//      token ของ Polar อยู่ใน KV ฝั่ง server เท่านั้น ไม่เคยส่งไปที่แอป
//
// ── ต้องตั้งค่าใน Cloudflare Dashboard (ดู SETUP_AUTH.md) ──
// Variables & Secrets:
//   GEMINI_KEYS          (secret)  Gemini API keys คั่นด้วย comma เช่น "AIza...,AIza..."
//   FIREBASE_WEB_API_KEY (text)    Web API key ของ Firebase project (ค่า apiKey ใน firebaseConfig)
//   DAILY_LIMIT          (text)    โควตา AI ต่อ user ต่อวัน เช่น "20" (ไม่ตั้ง = 20)
//   GEMINI_MODEL         (text)    โมเดล Gemini ที่ใช้ (ไม่ตั้ง = gemini-2.5-flash)
//   ALLOWED_ORIGIN       (text)    origin ของเว็บ เช่น "https://nattapatkatun-cmd.github.io" (ไม่ตั้ง = *)
//   QUOTA_TZ_OFFSET_HOURS (text)   timezone offset ของผู้ใช้ สำหรับให้ "วัน" ของโควตาตรงกับ
//                                  วันของแอป (localDateStr ตัดวันที่ตี 4) ไม่ตั้ง = 7 (ไทย)
//   POLAR_CLIENT_ID      (text)    จาก admin.polaraccesslink.com (ไม่ตั้ง = ปิดฟีเจอร์ Polar)
//   POLAR_CLIENT_SECRET  (secret)  จาก admin.polaraccesslink.com
//   POLAR_OWNER_EMAIL    (text)    อีเมลบัญชี Kindee ที่ใช้ Polar ได้ (บัญชีเดียว)
//   POLAR_REDIRECT_URL   (text)    ต้องตรงกับที่ลงทะเบียนกับ Polar ทุกตัวอักษร (ไม่ตั้ง = หน้าแอป)
// KV Namespace binding:
//   POLAR  → namespace แยกสำหรับ token ของ Polar
//   QUOTA  → ผูกกับ namespace ที่สร้างไว้ (เก็บตัวนับโควตารายวัน)

// Override ได้ด้วย env var GEMINI_MODEL ใน Cloudflare Dashboard (Variables)
// เพื่อสลับไปรุ่นใหม่กว่า (เช่น flash รุ่นล่าสุด) โดยไม่ต้อง deploy โค้ดใหม่
// gemini-3.8-flash has answered in 30-100 s since late November 2026, and on Dec 14 2026
// gemini-3.6-flash answered the same requests with 503 UNAVAILABLE ("high demand") or not at
// all within the app's 90 s. gemini-2.5-flash answered these exact requests in 2-8 s through
// Dec 11, so use it until the Gemini 3 Flash models are reliable again; switching back needs
// only GEMINI_MODEL in the dashboard.
const DEFAULT_GEMINI_MODEL = 'gemini-2.5-flash';
// The app gives up after 90 s. Stop trying Gemini well before that, so the person gets the
// "AI busy, try again" message instead of a silent timeout, and their quota is given back.
const GEMINI_BUDGET_MS = 60000;
// Public value (also embedded in index.html's firebaseConfig) — not a secret.
const FIREBASE_PROJECT_ID = 'kindee-f0cc1';
// bump ทุกครั้งที่แก้ไฟล์นี้ — เปิด https://kindee.ojo0308.workers.dev/health
// ในเบราว์เซอร์แล้วเทียบเลขนี้ เพื่อเช็คว่าโค้ดบน Cloudflare ตรงกับ repo หรือยัง
const WORKER_VERSION = '2026-12-30.1';

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const cors = {
      'Access-Control-Allow-Origin': env.ALLOWED_ORIGIN || '*',
      'Access-Control-Allow-Methods': 'GET, POST, OPTIONS',
      'Access-Control-Allow-Headers': 'Content-Type, Authorization, x-target-url',
    };

    if (request.method === 'OPTIONS') return new Response(null, { status: 204, headers: cors });

    // เช็คว่า worker ที่ deploy อยู่เป็นเวอร์ชันไหน + ตั้งค่าครบไหม (ไม่เผยค่า secret)
    if (url.pathname === '/health' && request.method === 'GET') {
      return json(
        {
          ok: true,
          version: WORKER_VERSION,
          gemini: !!env.GEMINI_KEYS,
          firebase: !!env.FIREBASE_WEB_API_KEY,
          quotaKV: !!env.QUOTA,
          polar: polarConfigured(env),
          model: env.GEMINI_MODEL || DEFAULT_GEMINI_MODEL,
          allowedOrigin: env.ALLOWED_ORIGIN || '*',
        },
        200,
        cors
      );
    }

    if (url.pathname === '/gemini' && request.method === 'POST') return handleGemini(request, env, cors);
    if (url.pathname.startsWith('/polar/') && request.method === 'POST') return handlePolar(url.pathname, request, env, cors);

    // ── Legacy passthrough: Google Apps Script webhook ──
    // POST = ส่งข้อมูล, GET = ping ทดสอบการเชื่อมต่อ (testSync ในแอปใช้ GET)
    const target = request.headers.get('x-target-url');
    if (target && (request.method === 'POST' || request.method === 'GET')) {
      if (!/^https:\/\/script\.google\.com\//.test(target)) {
        return json({ error: 'target not allowed' }, 403, cors);
      }
      const upstream = await fetch(target, {
        method: request.method,
        headers: request.method === 'POST' ? { 'Content-Type': 'application/json' } : {},
        body: request.method === 'POST' ? await request.text() : undefined,
        redirect: 'follow',
      });
      return new Response(await upstream.text(), { status: upstream.status, headers: cors });
    }

    return json({ error: 'not found' }, 404, cors);
  },
};

async function handleGemini(request, env, cors) {
  // 1) ตรวจ Firebase ID token
  const authHeader = request.headers.get('Authorization') || '';
  const idToken = authHeader.startsWith('Bearer ') ? authHeader.slice(7) : null;
  if (!idToken) return json({ error: 'auth', message: 'ต้องเข้าสู่ระบบก่อนใช้ฟีเจอร์ AI' }, 401, cors);

  const user = await verifyFirebaseToken(idToken, env);
  if (!user) return json({ error: 'auth', message: 'token ไม่ถูกต้องหรือหมดอายุ — ลอง login ใหม่' }, 401, cors);
  if (!user.emailVerified) {
    return json({ error: 'not_verified', message: 'ต้องยืนยันอีเมลก่อนใช้ฟีเจอร์ AI' }, 403, cors);
  }

  // 1b) Closed-beta allowlist — เช็คผ่าน Firestore REST ด้วย idToken ตัวเดียวกับ
  // ที่ client ส่งมา (Firestore ตรวจ security rules ให้เองตาม auth context ของ
  // token นั้น ไม่ต้องมี service account) allowedEmails/{email} มีแค่เจ้าของ
  // อีเมลนั้นอ่านได้เอง ตรงกับ rules ฝั่ง Firestore พอดี — เจตนาเดียวกัน
  // ป้องกันคนที่มีแค่ลิงก์สมัครใช้ AI ได้โดยไม่ได้รับอนุญาต
  const allowed = await isAllowed(idToken, user, env);
  if (allowed === null) {
    return json(
      { error: 'allowlist_unavailable', message: 'เช็กสิทธิ์กับ Firebase ไม่ได้ชั่วคราว (โควตาอ่านรายวันอาจเต็ม รีเซ็ตประมาณ 15:00 น.) สิทธิ์ของคุณไม่ได้หาย — ลองใหม่ภายหลัง' },
      503,
      cors
    );
  }
  if (!allowed) {
    return json(
      { error: 'not_allowed', message: 'บัญชีนี้ยังไม่ได้รับสิทธิ์ใช้งาน (อยู่ระหว่างช่วงทดสอบปิด) — ติดต่อผู้ดูแลเพื่อขอสิทธิ์' },
      403,
      cors
    );
  }

  // 2) โควตาต่อ user ต่อวัน (KV)
  // วันของโควตาต้องตรงกับ "วัน" ของแอป ไม่ใช่วัน UTC — localDateStr() ในแอปตัดวันที่
  // 04:00 ตามเวลาท้องถิ่น (ไทย = UTC+7) ดังนั้นวันของแอปเริ่มที่ 21:00 UTC ของวันก่อนหน้า
  // = UTC+3 พอดี ถ้าใช้วัน UTC ตรง ๆ ผู้ใช้ไทยจะเจอช่วง 04:00–07:00 น. ที่แอปขึ้นวันใหม่
  // (ตัวนับในหน้าจอรีเซ็ตเป็น 0) แต่ server ยังนับเป็นเมื่อวาน → ยิงครั้งแรกได้ 429 ทันที
  // และโควตาจะไปรีเซ็ตกลางวันตอน 07:00 แทน ปรับ QUOTA_TZ_OFFSET_HOURS ได้ถ้าย้าย timezone
  const tzOffsetH = parseFloat(env.QUOTA_TZ_OFFSET_HOURS || '7');
  const APP_DAY_BOUNDARY_H = 4; // ต้องตรงกับ localDateStr() ใน index.html
  const day = new Date(Date.now() + (tzOffsetH - APP_DAY_BOUNDARY_H) * 3600000)
    .toISOString()
    .slice(0, 10);
  const limit = parseInt(env.DAILY_LIMIT || '20', 10);
  const quotaKey = `q:${user.uid}:${day}`;
  let used = 0;
  if (env.QUOTA) {
    used = parseInt((await env.QUOTA.get(quotaKey)) || '0', 10);
    if (used >= limit) {
      return json(
        { error: 'quota', message: `ใช้ AI ครบ ${limit} ครั้งของวันนี้แล้ว — รีเซ็ตตอนตี 4`, used, limit },
        429,
        cors
      );
    }
    // KV ไม่ atomic แต่สำหรับสเกลนี้ยอมรับได้ (พลาดนับได้แค่ ±1 ตอนยิงพร้อมกัน)
    await env.QUOTA.put(quotaKey, String(used + 1), { expirationTtl: 172800 });
  }

  // 3) เรียก Gemini พร้อม rotate keys: 429/quota → เปลี่ยน key ทันที,
  //    503/overload → รอสั้น ๆ แล้วลองใหม่ ก่อนเปลี่ยน key
  const keys = (env.GEMINI_KEYS || '').split(',').map((k) => k.trim()).filter(Boolean);
  if (!keys.length) return json({ error: 'config', message: 'Worker ยังไม่ได้ตั้งค่า GEMINI_KEYS' }, 500, cors);

  const model = env.GEMINI_MODEL || DEFAULT_GEMINI_MODEL;
  const body = withDefaultThinking(await request.text(), model);
  const startIdx = used % keys.length; // กระจายโหลดข้าม keys
  let lastErr = null;
  const t0 = Date.now();
  // One log line per Gemini reply (model, time, outcome; never the content), so a slow or
  // empty answer can be traced in Workers Logs instead of guessed at.
  const logCall = (fields) => console.log(JSON.stringify({ evt: 'gemini', model, ms: Date.now() - t0, ...fields }));

  keyLoop: for (let attempt = 0; attempt < keys.length; attempt++) {
    const key = keys[(startIdx + attempt) % keys.length];
    for (let retry = 0; retry < 3; retry++) {
      const left = GEMINI_BUDGET_MS - (Date.now() - t0);
      if (left <= 0) {
        lastErr = lastErr || { message: 'Gemini ไม่ตอบภายในเวลา' };
        break keyLoop; // หมดเวลาที่ให้ไว้ → ตอบ error กลับก่อนแอปจะเลิกรอ
      }
      let resp, data;
      try {
        resp = await fetch(
          `https://generativelanguage.googleapis.com/v1beta/models/${model}:generateContent?key=${key}`,
          { method: 'POST', headers: { 'Content-Type': 'application/json' }, body, signal: AbortSignal.timeout(left) }
        );
        data = await resp.json();
      } catch (e) {
        const timedOut = !!e && (e.name === 'TimeoutError' || e.name === 'AbortError');
        logCall({ attempt, retry, outcome: timedOut ? 'timeout' : 'network' });
        lastErr = { message: timedOut ? 'Gemini ไม่ตอบภายในเวลา' : 'เชื่อมต่อ Gemini ไม่ได้: ' + (e && e.message) };
        if (timedOut) break keyLoop;
        break; // network-level → ลอง key ถัดไป
      }

      if (!data.error) {
        const cand = data.candidates && data.candidates[0];
        logCall({ attempt, retry, outcome: 'ok', finishReason: (cand && cand.finishReason) || null });
        return json(data, 200, cors); // สำเร็จ — ส่ง response Gemini กลับตรง ๆ
      }

      // Classify by the structured code/status, not by words in the message: a 400 such as
      // "payload exceeds the limit" must not rotate keys or be read as an exhausted quota.
      const msg = (data.error.message || '').toLowerCase();
      const code = data.error.code;
      const isRateLimit = code === 429 || data.error.status === 'RESOURCE_EXHAUSTED';
      const isOverload = code === 503 || msg.includes('overloaded') || msg.includes('high demand') || msg.includes('unavailable');

      lastErr = data.error;
      logCall({ attempt, retry, outcome: 'error', code: code || null, status: data.error.status || null });
      if (isRateLimit) break; // key นี้หมดโควตา → key ถัดไปเลย
      if (isOverload && retry < 2) {
        await sleep(1500 * (retry + 1));
        continue; // ลอง key เดิมซ้ำ
      }
      if (isOverload) break; // ครบ retry → key ถัดไป
      // error อื่น (เช่น request ผิดรูปแบบ) — ไม่มีประโยชน์ที่จะ rotate และผู้ใช้ไม่ได้ผลลัพธ์
      // จึงคืนโควตาที่หักไปตอนต้นก่อนส่ง error กลับ
      if (env.QUOTA) {
        await env.QUOTA.put(quotaKey, String(used), { expirationTtl: 172800 }).catch(() => {});
      }
      return json({ error: data.error }, 200, cors);
    }
  }

  // ไม่มี key ไหนตอบสำเร็จเลย → คืนโควตาที่หักไปตอนต้น ไม่งั้นตอน Gemini ล่ม ผู้ใช้จะ
  // เสียโควตาครบ 20 ครั้งโดยไม่ได้ผลวิเคราะห์สักครั้ง (หักก่อนยิงเพื่อกันยิงรัว แต่ถ้า
  // ล้มเหลวทั้งหมดก็ไม่ควรคิดเงิน) เขียนกลับเป็นค่าเดิมที่อ่านมา — ไม่ atomic แต่ตรงกับ
  // ที่ตัวนับทำอยู่แล้ว และพลาดได้แค่ ±1 เท่าเดิม
  if (env.QUOTA) {
    await env.QUOTA.put(quotaKey, String(used), { expirationTtl: 172800 }).catch(() => {});
  }
  return json(
    { error: { message: 'AI ไม่พร้อมใช้งานชั่วคราว (ลองครบทุก key แล้ว): ' + ((lastErr && lastErr.message) || '') } },
    200,
    cors
  );
}

// ตรวจ ID token ผ่าน Identity Toolkit accounts:lookup — ง่ายและเชื่อถือได้
// (Google ตรวจลายเซ็น/วันหมดอายุให้เอง) แลกกับ 1 sub-request ต่อ AI call
async function verifyFirebaseToken(idToken, env) {
  if (!env.FIREBASE_WEB_API_KEY) return null;
  try {
    const resp = await fetch(
      `https://identitytoolkit.googleapis.com/v1/accounts:lookup?key=${env.FIREBASE_WEB_API_KEY}`,
      {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ idToken }),
      }
    );
    const data = await resp.json();
    const u = data && data.users && data.users[0];
    if (!u || !u.localId) return null;
    // emailVerified mirrors isAllowed() in firestore.rules: an unverified address is refused.
    return { uid: u.localId, email: u.email || '', emailVerified: u.emailVerified === true };
  } catch (e) {
    return null;
  }
}

// true / false from Firestore; null = it could not answer (daily read quota used up, outage).
async function checkAllowlist(idToken, email) {
  if (!email) return false;
  const docId = encodeURIComponent(email.toLowerCase());
  const url = `https://firestore.googleapis.com/v1/projects/${FIREBASE_PROJECT_ID}/databases/(default)/documents/allowedEmails/${docId}`;
  try {
    const resp = await fetch(url, { headers: { Authorization: `Bearer ${idToken}` } });
    if (resp.ok) return true; // 200 = doc exists + readable per rules · 404/403 = not on the list
    return resp.status === 429 || resp.status >= 500 ? null : false;
  } catch (e) {
    return null;
  }
}

// While Firestore cannot answer, an account it confirmed in the last 30 days keeps working; any
// other is refused. A clear "no" always wins and forgets the account.
async function isAllowed(idToken, user, env) {
  const key = `allowed:${user.uid}`;
  const now = await checkAllowlist(idToken, user.email);
  if (!env.QUOTA) return now;
  const before = await env.QUOTA.get(key).catch(() => null);
  if (now === null) return before === user.email.toLowerCase() ? true : null;
  if (now && !before) await env.QUOTA.put(key, user.email.toLowerCase(), { expirationTtl: 30 * 86400 }).catch(() => {});
  if (!now && before) await env.QUOTA.delete(key).catch(() => {});
  return now;
}

// Gemini 3 defaults thinking to a high level when none is set, which can delay the first token
// past the app's client timeout. Kindee's calls are short structured outputs, so default to
// "low" — but only when the caller set no thinkingConfig (a thinkingBudget is kept as-is;
// thinkingLevel and thinkingBudget are never sent together) and only for Gemini 3 models,
// since the 2.5 series does not take thinkingLevel. Unparseable bodies pass through unchanged.
// Mirrored in index.html (withDefaultThinking) for the direct-call fallback.
function withDefaultThinking(bodyText, model) {
  if (!/^gemini-3/.test(model || '')) return bodyText;
  let obj;
  try { obj = JSON.parse(bodyText); } catch (e) { return bodyText; }
  if (!obj || typeof obj !== 'object') return bodyText;
  const cfg = obj.generationConfig;
  if (cfg !== undefined && (!cfg || typeof cfg !== 'object')) return bodyText;
  if (cfg && cfg.thinkingConfig) return bodyText;
  obj.generationConfig = Object.assign({}, cfg || {}, { thinkingConfig: { thinkingLevel: 'low' } });
  return JSON.stringify(obj);
}

// ── Polar AccessLink v3 ──────────────────────────────────────────
const POLAR_AUTH_URL = 'https://flow.polar.com/oauth2/authorization';
const POLAR_TOKEN_URL = 'https://polarremote.com/v2/oauth2/token';
const POLAR_API = 'https://www.polaraccesslink.com/v3';
const POLAR_DEFAULT_REDIRECT = 'https://nattapatkatun-cmd.github.io/Kindee/';
const POLAR_TIMEOUT_MS = 20000;

function polarConfigured(env) {
  return !!(env.POLAR_CLIENT_ID && env.POLAR_CLIENT_SECRET && env.POLAR_OWNER_EMAIL && env.POLAR);
}

async function handlePolar(path, request, env, cors) {
  const authHeader = request.headers.get('Authorization') || '';
  const idToken = authHeader.startsWith('Bearer ') ? authHeader.slice(7) : null;
  const user = idToken ? await verifyFirebaseToken(idToken, env) : null;
  if (!user) return json({ error: 'auth', message: 'session หมดอายุ — ลอง login ใหม่' }, 401, cors);

  const isOwner = polarConfigured(env) && user.emailVerified &&
    user.email.toLowerCase() === String(env.POLAR_OWNER_EMAIL).trim().toLowerCase();
  // Everyone else just sees the feature as absent.
  if (path === '/polar/status' && !isOwner) return json({ available: false, connected: false }, 200, cors);
  if (!isOwner) return json({ error: 'not_allowed', message: 'บัญชีนี้ไม่ได้เปิดใช้ Polar' }, 403, cors);

  const linkKey = `polar:${user.uid}`;
  const link = JSON.parse((await env.POLAR.get(linkKey)) || 'null');

  try {
    if (path === '/polar/status') return json({ available: true, connected: !!link }, 200, cors);

    if (path === '/polar/connect') {
      // The state is tied to this uid and checked again in /polar/exchange, which also needs
      // the same signed-in account, so a link made by someone else cannot attach here.
      const state = 'polar-' + crypto.randomUUID();
      await env.POLAR.put(`state:${state}`, user.uid, { expirationTtl: 900 });
      const q = new URLSearchParams({
        response_type: 'code',
        client_id: env.POLAR_CLIENT_ID,
        redirect_uri: env.POLAR_REDIRECT_URL || POLAR_DEFAULT_REDIRECT,
        scope: 'accesslink.read_all',
        state,
      });
      return json({ url: `${POLAR_AUTH_URL}?${q}` }, 200, cors);
    }

    if (path === '/polar/exchange') {
      const { code, state } = await request.json().catch(() => ({}));
      const stateUid = state ? await env.POLAR.get(`state:${state}`) : null;
      if (!code || stateUid !== user.uid) {
        return json({ error: 'state', message: 'ลิงก์เชื่อมต่อหมดอายุ — กดเชื่อมต่อ Polar ใหม่' }, 400, cors);
      }
      await env.POLAR.delete(`state:${state}`); // single use
      return await polarExchange(code, user, linkKey, env, cors);
    }

    if (path === '/polar/disconnect') {
      if (link) {
        // Forget the token first: the app must be disconnected even if Polar is down.
        await env.POLAR.delete(linkKey);
        if (link.polarUserId) {
          await polarFetch(`${POLAR_API}/users/${encodeURIComponent(link.polarUserId)}`, {
            method: 'DELETE', headers: { Authorization: `Bearer ${link.token}` },
          }).catch(() => {});
        }
      }
      return json({ ok: true, connected: false }, 200, cors);
    }

    if (path === '/polar/sync') {
      if (!link) return json({ error: 'not_connected', message: 'ยังไม่ได้เชื่อมต่อ Polar' }, 409, cors);
      return await polarSync(link, linkKey, env, cors);
    }
  } catch (e) {
    console.log(JSON.stringify({ evt: 'polar', path, outcome: 'exception', name: e && e.name }));
    return json({ error: 'polar_unreachable', message: 'เชื่อมต่อ Polar ไม่ได้ชั่วคราว — ลองใหม่อีกครั้ง' }, 502, cors);
  }
  return json({ error: 'not found' }, 404, cors);
}

function polarFetch(url, opts) {
  return fetch(url, { ...opts, signal: AbortSignal.timeout(POLAR_TIMEOUT_MS) });
}

async function polarExchange(code, user, linkKey, env, cors) {
  const tokenResp = await polarFetch(POLAR_TOKEN_URL, {
    method: 'POST',
    headers: {
      Authorization: 'Basic ' + btoa(`${env.POLAR_CLIENT_ID}:${env.POLAR_CLIENT_SECRET}`),
      'Content-Type': 'application/x-www-form-urlencoded',
      Accept: 'application/json',
    },
    body: new URLSearchParams({
      grant_type: 'authorization_code',
      code,
      redirect_uri: env.POLAR_REDIRECT_URL || POLAR_DEFAULT_REDIRECT,
    }).toString(),
  });
  const token = await tokenResp.json().catch(() => null);
  if (!tokenResp.ok || !token || !token.access_token) {
    console.log(JSON.stringify({ evt: 'polar', step: 'token', status: tokenResp.status, error: (token && token.error) || null }));
    return json({ error: 'polar_token', message: `Polar ไม่ออก token ให้ (HTTP ${tokenResp.status}) — ตรวจ Client ID/Secret และ Redirect URL` }, 502, cors);
  }
  // AccessLink serves no data until the user is registered to this client. 409 = already is.
  const reg = await polarFetch(`${POLAR_API}/users`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${token.access_token}`, 'Content-Type': 'application/json', Accept: 'application/json' },
    body: JSON.stringify({ 'member-id': user.uid }),
  });
  if (!reg.ok && reg.status !== 409) {
    console.log(JSON.stringify({ evt: 'polar', step: 'register', status: reg.status }));
    return json({ error: 'polar_register', message: `ลงทะเบียนกับ Polar ไม่สำเร็จ (HTTP ${reg.status})` }, 502, cors);
  }
  await env.POLAR.put(linkKey, JSON.stringify({ token: token.access_token, polarUserId: token.x_user_id || null }));
  return json({ ok: true, connected: true }, 200, cors);
}

async function polarSync(link, linkKey, env, cors) {
  const get = async (path) => {
    const r = await polarFetch(POLAR_API + path, { headers: { Authorization: `Bearer ${link.token}`, Accept: 'application/json' } });
    return { status: r.status, body: r.status === 200 ? await r.json().catch(() => undefined) : null };
  };
  const [sleepRes, rechargeRes, loadRes, activityRes, exerciseRes] = await Promise.all([
    get('/users/sleep'), get('/users/nightly-recharge'), get('/users/cardio-load'), get('/users/activities'),
    get('/exercises'),
  ]);
  if ([sleepRes, rechargeRes, loadRes, activityRes, exerciseRes].some((r) => r.status === 401)) {
    await env.POLAR.delete(linkKey);
    return json({ error: 'not_connected', message: 'Polar ยกเลิกสิทธิ์แล้ว — เชื่อมต่อใหม่อีกครั้ง' }, 409, cors);
  }
  const { nights, warnings } = polarNights(sleepRes, rechargeRes, loadRes);
  const steps = polarSteps(activityRes, warnings);
  const exercises = polarExercises(exerciseRes, warnings);
  console.log(JSON.stringify({ evt: 'polar', step: 'sync', nights: nights.length, stepDays: steps.length, exercises: exercises.length, warnings }));
  return json({ nights, steps, exercises, warnings }, 200, cors);
}

// Training sessions: only what the app stores. `start` is the watch's local wall time.
function polarExercises(res, warnings) {
  if (res.status === 204) return [];
  if (res.status !== 200 || !Array.isArray(res.body)) {
    warnings.push({ source: 'exercise', problem: res.status !== 200 ? 'http ' + res.status : 'shape' });
    return [];
  }
  const out = [];
  res.body.forEach((x) => {
    const id = String((x && x.id) || '');
    const start = String((x && x.start_time) || '').slice(0, 19);
    const d = String((x && x.duration) || '').match(/^PT(?:(\d+)H)?(?:(\d+)M)?(?:([\d.]+)S)?$/);
    const min = d ? Math.round((+d[1] || 0) * 60 + (+d[2] || 0) + (+d[3] || 0) / 60) : 0;
    if (!/^[\w-]{1,40}$/.test(id) || !/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}/.test(start) || !(min > 0 && min <= 1440)) return;
    const hr = (x.heart_rate && x.heart_rate.average) || 0;
    out.push({
      id, start, min,
      kcal: x.calories > 0 && x.calories < 20000 ? Math.round(x.calories) : 0,
      avgHr: hr >= 30 && hr <= 250 ? Math.round(hr) : 0,
      sport: String(x.sport || '').slice(0, 60), detail: String(x.detailed_sport_info || '').slice(0, 60),
    });
  });
  if (res.body.length && !out.length) {
    warnings.push({ source: 'exercise', problem: 'fields', fields: Object.keys(res.body[0] || {}).slice(0, 30) });
  }
  return out;
}

// Daily step totals, one per calendar date (the largest, should Polar split a day).
function polarSteps(res, warnings) {
  if (res.status === 204) return [];
  if (res.status !== 200 || !Array.isArray(res.body)) {
    warnings.push({ source: 'activity', problem: res.status !== 200 ? 'http ' + res.status : 'shape' });
    return [];
  }
  const byDate = {};
  res.body.forEach((x) => {
    const date = String((x && x.start_time) || '').slice(0, 10);
    const n = x && x.steps;
    if (!/^\d{4}-\d{2}-\d{2}$/.test(date) || !Number.isInteger(n) || n <= 0 || n > 100000) return;
    byDate[date] = Math.max(byDate[date] || 0, n);
  });
  if (res.body.length && !Object.keys(byDate).length) {
    warnings.push({ source: 'activity', problem: 'fields', fields: Object.keys(res.body[0] || {}).slice(0, 30) });
  }
  return Object.keys(byDate).sort().map((date) => ({ date, steps: byDate[date] }));
}

// Merge the three AccessLink lists into one row per night, in Kindee's sleep-log units.
// Anything not in the expected shape is dropped and reported by field NAME (never value), so
// a change on Polar's side shows up as a warning rather than as a wrong number in the log.
function polarNights(sleepRes, rechargeRes, loadRes) {
  const warnings = [];
  const list = (source, res, key) => {
    if (res.status === 204) return [];
    if (res.status !== 200) { warnings.push({ source, problem: 'http ' + res.status }); return []; }
    const rows = Array.isArray(res.body) ? res.body : res.body && res.body[key];
    if (Array.isArray(rows)) return rows.filter((x) => x && typeof x === 'object');
    warnings.push({ source, problem: 'shape', fields: Object.keys(res.body || {}).slice(0, 20) });
    return [];
  };
  const num = (v) => (typeof v === 'number' && Number.isFinite(v) ? v : null);
  const inRange = (v, lo, hi) => (num(v) !== null && v >= lo && v <= hi ? v : null);
  const isDate = (v) => /^\d{4}-\d{2}-\d{2}$/.test(v || '');
  const byDate = {};
  const row = (date) => (byDate[date] = byDate[date] || { date });
  const used = (source, rows, count) => {
    if (rows.length && !count) warnings.push({ source, problem: 'fields', fields: Object.keys(rows[0]).slice(0, 30) });
  };

  const sleeps = list('sleep', sleepRes, 'nights');
  const wakeDateOf = {};
  let n = 0;
  sleeps.forEach((s) => {
    const start = Date.parse(s.sleep_start_time), end = Date.parse(s.sleep_end_time);
    const light = num(s.light_sleep), deep = num(s.deep_sleep), rem = num(s.rem_sleep);
    if (!(end > start) || light === null || deep === null || rem === null) return;
    const bedMin = (end - start) / 60000;
    const asleepMin = (light + deep + rem + (num(s.unrecognized_sleep_stage) || 0)) / 60;
    // Stages are seconds; more sleep than time in bed means they are not what we think.
    if (asleepMin < 60 || asleepMin > 14 * 60 || asleepMin > bedMin + 1) return;
    // A Kindee record is dated by the morning it ended. The timestamps carry the wearer's own
    // offset, so the clock time is read from the text, not converted to the Worker's zone.
    const date = String(s.sleep_end_time).slice(0, 10);
    if (isDate(s.date)) wakeDateOf[s.date] = date;
    const hours = Math.round((asleepMin / 60) * 100) / 100;
    if (byDate[date] && byDate[date].hours >= hours) return;
    Object.assign(row(date), {
      hours,
      timeInBed: Math.max(hours, Math.round((bedMin / 60) * 100) / 100),
      deepSleep: Math.floor(deep / 60),
      remSleep: Math.floor(rem / 60),
      bedtime: String(s.sleep_start_time).slice(11, 16),
      wakeTime: String(s.sleep_end_time).slice(11, 16),
    });
    n++;
  });
  used('sleep', sleeps, n);

  const recharges = list('nightly-recharge', rechargeRes, 'recharges');
  n = 0;
  recharges.forEach((x) => {
    if (!isDate(x.date)) return;
    const hrv = inRange(x.heart_rate_variability_avg, 10, 200);
    const resp = inRange(x.breathing_rate_avg, 5, 40);
    // An average over the first hours of sleep, NOT a resting heart rate: kept as its own
    // field so it never reaches the RHR-based scoring.
    const nightHR = inRange(x.heart_rate_avg, 25, 150);
    if (hrv === null && resp === null && nightHR === null) return;
    const out = row(wakeDateOf[x.date] || x.date);
    if (hrv !== null) out.hrv = Math.round(hrv);
    if (resp !== null) out.respRate = Math.round(resp * 10) / 10;
    if (nightHR !== null) out.nightHR = Math.round(nightHR);
    n++;
  });
  used('nightly-recharge', recharges, n);

  const loads = list('cardio-load', loadRes, 'cardio_loads');
  n = 0;
  loads.forEach((x) => {
    if (!isDate(x.date) || num(x.strain) === null || num(x.tolerance) === null) return;
    n++; // recognised, even when Polar has no tolerance yet (new device) and sends 0
    if (x.strain <= 0 || x.tolerance <= 0) return;
    Object.assign(row(x.date), { polarStrain: Math.round(x.strain), polarTolerance: Math.round(x.tolerance) });
  });
  used('cardio-load', loads, n);

  return { nights: Object.values(byDate).sort((a, b) => (a.date < b.date ? -1 : 1)), warnings };
}

function json(obj, status, cors) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: { 'Content-Type': 'application/json', ...cors },
  });
}

function sleep(ms) {
  return new Promise((r) => setTimeout(r, ms));
}
