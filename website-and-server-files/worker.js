// ════════════════════════════════════════════════════════════
// BharatChat Push Server  (Cloudflare Worker — FREE plan)
// Sends real phone notifications for: messages, incoming calls,
// missed calls and a one-time "notifications are ON" welcome.
// Secret needed (Cloudflare → Settings → Variables and Secrets):
//   FIREBASE_SA  = the whole service-account JSON file
// ════════════════════════════════════════════════════════════

const DB_URL  = 'https://bharatchat-d37fa-default-rtdb.asia-southeast1.firebasedatabase.app';
const PROJECT = 'bharatchat-d37fa';
const SITE_URL = 'https://bharatchatind.netlify.app';   // your Netlify site
const MAX_AGE_MS = 10 * 60 * 1000;   // ignore messages older than 10 minutes
const MAX_CALL_AGE_MS = 60 * 1000;   // ignore calls older than 60 seconds
const MAX_RECIPIENTS = 12;           // free plan allows 50 sub-requests per call

const CORS = {
  'Access-Control-Allow-Origin': '*',
  'Access-Control-Allow-Methods': 'POST, OPTIONS',
  'Access-Control-Allow-Headers': 'Content-Type',
};
const reply = (obj, status = 200) =>
  new Response(JSON.stringify(obj), { status, headers: { ...CORS, 'Content-Type': 'application/json' } });

// Firebase keys cannot contain  . # $ [ ] /
const safe = (s) => typeof s === 'string' && /^[^.#$\[\]\/]{1,120}$/.test(s);

// ── Google access token (signed with the service account) ──
let cached = { token: null, exp: 0 };
const b64u = (buf) =>
  btoa(String.fromCharCode(...new Uint8Array(buf))).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
const b64uStr = (s) => b64u(new TextEncoder().encode(s));

async function getAccessToken(sa) {
  if (cached.token && Date.now() < cached.exp - 60000) return cached.token;
  const now = Math.floor(Date.now() / 1000);
  const unsigned =
    b64uStr(JSON.stringify({ alg: 'RS256', typ: 'JWT' })) + '.' +
    b64uStr(JSON.stringify({
      iss: sa.client_email,
      scope: 'https://www.googleapis.com/auth/firebase.messaging https://www.googleapis.com/auth/firebase.database https://www.googleapis.com/auth/userinfo.email',
      aud: 'https://oauth2.googleapis.com/token',
      iat: now,
      exp: now + 3600,
    }));
  const pem = sa.private_key.replace(/-----[^-]+-----/g, '').replace(/\s+/g, '');
  const der = Uint8Array.from(atob(pem), (c) => c.charCodeAt(0));
  const key = await crypto.subtle.importKey('pkcs8', der, { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['sign']);
  const sig = await crypto.subtle.sign('RSASSA-PKCS1-v1_5', key, new TextEncoder().encode(unsigned));
  const res = await fetch('https://oauth2.googleapis.com/token', {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({
      grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
      assertion: unsigned + '.' + b64u(sig),
    }),
  });
  const data = await res.json();
  if (!res.ok) throw new Error('Google rejected the key: ' + (data.error_description || data.error));
  cached = { token: data.access_token, exp: Date.now() + data.expires_in * 1000 };
  return cached.token;
}

// ── Realtime Database helpers (REST) ──
async function dbGet(path, token) {
  const r = await fetch(`${DB_URL}/${path}.json?access_token=${token}`);
  if (!r.ok) return null;
  return r.json();
}
async function dbPut(path, value, token) {
  await fetch(`${DB_URL}/${path}.json?access_token=${token}`, { method: 'PUT', body: JSON.stringify(value) });
}
async function dbDelete(path, token) {
  await fetch(`${DB_URL}/${path}.json?access_token=${token}`, { method: 'DELETE' });
}
// the phone's token + which kind of app it belongs to ('web' = Chrome/PWA, 'android' = the native BharatChat app)
async function target(uid, at) {
  const [token, platform] = await Promise.all([
    dbGet(`users/${uid}/fcmToken`, at),
    dbGet(`users/${uid}/fcmPlatform`, at),
  ]);
  return { token, platform: platform === 'android' ? 'android' : 'web' };
}
const nameOf = async (uid, at) => (await dbGet(`users/${uid}/profileName`, at)) || uid;

// ── Send one push ──  returns { ok, err }
// opts.ttl  = how long Google keeps it if the phone is off (seconds, as text)
// opts.link = page opened when the notification is tapped
// opts.webNotification = extra notification options (buttons, vibration…)
async function sendPush(token, accessToken, uid, data, opts = {}) {
  const link = opts.link ||
    (SITE_URL + '/mainapp.html' + (data.friendId ? '#chat=' + encodeURIComponent(data.friendId) : ''));
  const message = opts.platform === 'android'
    ? {
        token,
        data,                                   // data only → the native app builds the notification / full-screen call itself
        android: { priority: 'HIGH', ttl: (opts.ttl || '86400') + 's' },
      }
    : {
        token,
        // "notification" part → shown by Firebase/Chrome even when the site is closed
        notification: { title: data.title, body: data.body },
        data,                                   // extra info for the app (never use the key "from" — Google reserves it)
        webpush: {
          headers: { Urgency: 'high', TTL: opts.ttl || '86400' },
          notification: {
            icon: SITE_URL + '/icon-192.png',
            badge: SITE_URL + '/icon-192.png',
            tag: data.cid || 'bharatchat',
            renotify: true,
            ...(opts.webNotification || {}),
          },
          fcm_options: { link },
        },
        android: { priority: 'HIGH' },
      };
  const res = await fetch(`https://fcm.googleapis.com/v1/projects/${PROJECT}/messages:send`, {
    method: 'POST',
    headers: { Authorization: 'Bearer ' + accessToken, 'Content-Type': 'application/json' },
    body: JSON.stringify({ message }),
  });
  if (!res.ok) {
    const j = await res.json().catch(() => ({}));
    const code = JSON.stringify(j);
    // Token is dead (app uninstalled / permission removed) → clean it up
    if (code.includes('UNREGISTERED') || code.includes('NOT_FOUND')) {
      await dbDelete(`users/${uid}/fcmToken`, accessToken);
    }
    return { ok: false, err: (j.error && j.error.message) || ('FCM error ' + res.status) };
  }
  return { ok: true };
}

// ════════ 1) "Notifications are ON" welcome (once per phone) ════════
async function handleWelcome(body, at) {
  const uid = body.uid;
  if (!safe(uid)) return { ok: false, error: 'bad request' };
  const tg = await target(uid, at);
  const token = tg.token;
  if (!token) return { ok: false, error: 'No phone token saved for this account yet' };
  if ((await dbGet(`users/${uid}/welcomeFor`, at)) === token) return { ok: true, skipped: 'already sent' };
  const name = await nameOf(uid, at);
  const text = `Hi ${name}! You will get your messages and calls here.`;
  const data = {
    title: '🔔 Notifications are ON', body: text, senderName: 'BharatChat', preview: text,
    friendId: '', cid: 'welcome', msgKey: 'welcome_' + Date.now(), senderId: 'server', type: 'chat',
  };
  const r = await sendPush(token, at, uid, data, { platform: tg.platform, webNotification: { tag: 'bc-welcome' } });
  if (r.ok) await dbPut(`users/${uid}/welcomeFor`, token, at);
  return { ok: r.ok, sent: r.ok ? 1 : 0, error: r.err };
}

// ════════ 2) Incoming call (heads-up with Answer / Decline) ════════
async function handleCall(body, at) {
  const kind = body.kind === 'video' ? 'video' : 'voice';
  const to = body.to;
  if (!safe(to)) return { ok: false, error: 'bad request' };

  let callerId, callerName, callId = '', callKey;
  if (kind === 'video') {
    const inc = await dbGet(`incomingVideoCall/${to}`, at);
    if (!inc || !inc.callId || inc.callId !== body.callId) return { ok: false, error: 'call not found' };
    const t = inc.sts || null;                    // server-clock time (the caller's own clock can be wrong)
    if (t && Date.now() - t > MAX_CALL_AGE_MS) return { ok: false, error: 'call too old' };
    callerId = inc.callerId; callerName = inc.callerName; callId = inc.callId; callKey = 'call_' + callId;
  } else {
    const c = await dbGet(`calls/${to}`, at);
    if (!c || c.type !== 'offer' || !c.from) return { ok: false, error: 'call not found' };
    const t = c.sts || null;                      // server-clock time (the caller's own clock can be wrong)
    if (t && Date.now() - t > MAX_CALL_AGE_MS) return { ok: false, error: 'call too old' };
    callerId = c.from; callKey = `call_${c.from}_${c.sts || c.ts || 0}`;
    callerName = await nameOf(callerId, at);
  }
  if (!safe(callKey) || !safe(callerId)) return { ok: false, error: 'bad request' };
  callerName = String(callerName || callerId);

  if (await dbGet(`pushLog/${callKey}`, at)) return { ok: true, skipped: 'already sent' };
  await dbPut(`pushLog/${callKey}`, Date.now(), at);

  const tg = await target(to, at);
  const token = tg.token;
  if (!token) return { ok: false, error: 'no phone token' };

  const title = kind === 'video' ? '📹 Incoming video call' : '📞 Incoming voice call';
  const text = `${callerName} is calling you`;
  const data = {
    title, body: text, senderName: callerName, preview: text,
    friendId: '', cid: 'bc-call', msgKey: callKey,
    senderId: String(callerId), calleeId: String(to), callId: String(callId), kind, type: 'call',
  };
  const r = await sendPush(token, at, to, data, {
    platform: tg.platform,
    ttl: '60',                                   // a call that is 60 s old is no longer ringing
    link: SITE_URL + '/mainapp.html#call',
    webNotification: {
      requireInteraction: true,                  // stays on screen until you answer or decline
      vibrate: [500, 250, 500, 250, 500, 250, 500, 250, 500],
      actions: [
        { action: 'answer',  title: '✅ Answer'  },
        { action: 'decline', title: '❌ Decline' },
      ],
    },
  });
  await dbPut(`pushLog/lastCall_${to}`, { from: callerId, kind, ts: Date.now(), missed: false }, at);
  return { ok: r.ok, error: r.err };
}

// ════════ 3) Caller hung up before it was answered → "Missed call" ════════
async function handleMissed(body, at) {
  const to = body.to;
  if (!safe(to)) return { ok: false, error: 'bad request' };
  const last = await dbGet(`pushLog/lastCall_${to}`, at);
  if (!last || last.missed || Date.now() - (last.ts || 0) > 120000) return { ok: true, skipped: 'nothing to update' };
  await dbPut(`pushLog/lastCall_${to}/missed`, true, at);

  const tg = await target(to, at);
  const token = tg.token;
  if (!token) return { ok: false, error: 'no phone token' };
  const name = String(await nameOf(last.from, at));
  const text = `${name} tried to call you`;
  const data = {
    title: '📵 Missed call', body: text, senderName: name, preview: text,
    friendId: safe(last.from) ? String(last.from) : '', cid: 'bc-call', msgKey: 'missed_' + Date.now(),
    senderId: String(last.from), calleeId: String(to), callId: '', kind: String(last.kind || 'voice'), type: 'call_missed',
  };
  // same tag as the ringing notification → this REPLACES it
  const r = await sendPush(token, at, to, data, {
    platform: tg.platform,
    webNotification: { requireInteraction: false, vibrate: [200, 100, 200], actions: [] },
  });
  return { ok: r.ok, error: r.err };
}

// ════════ 4) Chat messages (text, photo, voice…, groups) ════════
async function handleMessage(body, at) {
  const isGroup = body.type === 'group';
  const msgKey = body.msgKey;
  const chatKey = isGroup ? body.gid : body.cid;
  if (!safe(msgKey) || !safe(chatKey)) return { ok: false, error: 'bad request' };

  // The message must really exist in your database and be fresh
  const msgPath = isGroup ? `groups/${chatKey}/messages/${msgKey}` : `chats/${chatKey}/${msgKey}`;
  const msg = await dbGet(msgPath, at);
  if (!msg || !msg.from) return { ok: false, error: 'message not found' };
  if (typeof msg.ts === 'number' && Math.abs(Date.now() - msg.ts) > MAX_AGE_MS)
    return { ok: false, error: 'message too old' };

  // Never push the same message twice
  if (await dbGet(`pushLog/${msgKey}`, at)) return { ok: true, skipped: 'already sent' };
  await dbPut(`pushLog/${msgKey}`, Date.now(), at);

  // Who should receive it?
  let recipients = [];
  let title = msg.fromName || 'BharatChat';
  let friendId = msg.from;                       // tapping opens the chat with the sender
  if (isGroup) {
    const group = (await dbGet(`groups/${chatKey}`, at)) || {};
    recipients = Object.keys(group.members || {}).filter((id) => id !== msg.from);
    title = `${msg.fromName || 'Member'} · ${group.name || 'Group'}`;
    friendId = chatKey;                          // tapping opens the group
  } else {
    const to = msg.to || chatKey.split('_').find((id) => id !== msg.from);
    if (to) recipients = [to];
  }
  recipients = recipients.filter(safe).slice(0, MAX_RECIPIENTS);

  const preview = (typeof body.preview === 'string' && body.preview.trim())
    ? body.preview.trim().slice(0, 100)
    : 'New message';
  const data = {
    title: String(title).slice(0, 80),
    body: preview,
    senderName: String(title).slice(0, 80),
    preview,
    friendId: String(friendId),
    cid: String(chatKey),
    msgKey: String(msgKey),
    senderId: String(msg.from),                  // (not "from" — reserved by Google)
    type: 'chat',
  };

  let sent = 0;
  await Promise.all(recipients.map(async (uid) => {
    const tg = await target(uid, at);
    if (tg.token && (await sendPush(tg.token, at, uid, data, { platform: tg.platform })).ok) sent++;
  }));
  return { ok: true, recipients: recipients.length, sent };
}

export default {
  async fetch(request, env, ctx) {
    if (request.method === 'OPTIONS') return new Response(null, { headers: CORS });
    if (request.method !== 'POST') return new Response('BharatChat push server is running ✅', { headers: CORS });
    try {
      if (!env.FIREBASE_SA) return reply({ ok: false, error: 'FIREBASE_SA secret missing' }, 500);
      const body = await request.json();
      const at = await getAccessToken(JSON.parse(env.FIREBASE_SA));
      switch (body.type) {
        case 'welcome':     return reply(await handleWelcome(body, at));
        case 'call': {
          const res = await handleCall(body, at);
          console.log('CALL', body.kind, 'to', body.to, JSON.stringify(res));
          return reply(res);
        }
        case 'call_missed': return reply(await handleMissed(body, at));
        default:            return reply(await handleMessage(body, at));
      }
    } catch (e) {
      return reply({ ok: false, error: String(e.message || e) }, 500);
    }
  },
};
