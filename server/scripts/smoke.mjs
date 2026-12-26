import assert from 'node:assert/strict';

const BASE = process.env.BASE || 'http://127.0.0.1:18080';
const API = `${BASE}/api/v1`;

async function req(method, path, { token, body, headers = {}, raw } = {}) {
  const res = await fetch(API + path, {
    method,
    headers: {
      ...(body !== undefined && !raw ? { 'content-type': 'application/json' } : {}),
      ...(token ? { authorization: `Bearer ${token}` } : {}),
      ...headers,
    },
    body: raw !== undefined ? raw : body !== undefined ? JSON.stringify(body) : undefined,
  });
  const text = await res.text();
  let data = null;
  try { data = text ? JSON.parse(text) : null; } catch { data = text; }
  return { status: res.status, data };
}

async function register(username, password, displayName) {
  const r = await req('POST', '/auth/register', { body: { username, password, displayName } });
  assert.equal(r.status, 201, `register ${username}: ${JSON.stringify(r.data)}`);
  return r.data;
}

const suffix = Date.now().toString(36);
const alice = await register(`alice_${suffix}`, 'password123', 'Alice');
const bob = await register(`bob_${suffix}`, 'password123', 'Bob');
assert.equal(alice.user.isSuperAdmin, true);
assert.equal(bob.user.isSuperAdmin, false);

const login = await req('POST', '/auth/login', { body: { username: `alice_${suffix}`, password: 'password123' } });
assert.equal(login.status, 200);
const A = { token: login.data.token, id: alice.user.id };
const B = { token: bob.token, id: bob.user.id };

// DM + idempotency + edit + versions
let r = await req('POST', '/chats', { token: A.token, body: { kind: 'dm', userId: B.id } });
assert.equal(r.status, 201);
const dmId = r.data.chat.id;

// Bob opens WS before Alice sends
const events = [];
const ws = new WebSocket(`${BASE.replace('http', 'ws')}/api/v1/ws?token=${B.token}`);
await new Promise((resolve, reject) => {
  ws.onopen = resolve;
  ws.onerror = reject;
});
ws.onmessage = (e) => { try { events.push(JSON.parse(e.data)); } catch {} };

const clientMsgId = `c-${suffix}`;
r = await req('POST', `/chats/${dmId}/messages`, { token: A.token, body: { text: 'hello bob', clientMsgId } });
assert.equal(r.status, 201, JSON.stringify(r.data));
const msgId = r.data.id;
r = await req('POST', `/chats/${dmId}/messages`, { token: A.token, body: { text: 'hello bob', clientMsgId } });
assert.equal(r.data.id, msgId, 'idempotent clientMsgId');

r = await req('PATCH', `/messages/${msgId}`, { token: A.token, body: { text: 'hello edited' } });
assert.equal(r.status, 200);
assert.equal(r.data.text, 'hello edited');

r = await req('GET', `/messages/${msgId}/versions`, { token: B.token });
assert.equal(r.status, 403, 'edit history hidden from non-admin by default');
r = await req('GET', `/messages/${msgId}/versions`, { token: A.token });
assert.equal(r.status, 200);
assert.deepEqual(r.data.versions.map(v => v.text), ['hello bob', 'hello edited']);

await new Promise(res => setTimeout(res, 300));
assert.ok(events.some(e => e.type === 'message.new' && e.data.message.id === msgId), 'WS message.new delivered');

r = await req('GET', `/chats/${dmId}/messages`, { token: B.token });
assert.equal(r.status, 200);
assert.equal(r.data.messages.at(-1).text, 'hello edited');

// Delete: hidden from clients, retained for admin
r = await req('DELETE', `/messages/${msgId}`, { token: A.token });
assert.equal(r.status, 200);
r = await req('GET', `/chats/${dmId}/messages`, { token: B.token });
assert.ok(!r.data.messages.some(m => m.id === msgId), 'deleted message hidden from normal history');
await new Promise(res => setTimeout(res, 300));
assert.ok(events.some(e => e.type === 'message.delete' && e.data.messageId === msgId), 'WS message.delete delivered');

r = await req('GET', `/admin/audit/chats/${dmId}/messages`, { token: A.token });
assert.equal(r.status, 200);
const adminMsg = r.data.messages.find(m => m.id === msgId);
assert.ok(adminMsg, 'admin can see deleted message');
assert.equal(adminMsg.isDeleted, true);
assert.equal(adminMsg.text, 'hello edited', 'admin sees original text');
assert.deepEqual(adminMsg.versions.map(v => v.text), ['hello bob', 'hello edited']);

// Audit toggles
r = await req('PUT', '/admin/audit/config', { token: A.token, body: { adminViewDeleted: false } });
assert.equal(r.status, 200);
r = await req('GET', `/admin/audit/chats/${dmId}/messages`, { token: A.token });
assert.ok(!r.data.messages.some(m => m.id === msgId), 'adminViewDeleted=false hides deleted');
await req('PUT', '/admin/audit/config', { token: A.token, body: { adminViewDeleted: true, editHistoryPublic: true } });
r = await req('GET', `/messages/${msgId}/versions`, { token: B.token });
assert.equal(r.status, 200, 'editHistoryPublic=true opens versions to chat members');

// Group + channel
r = await req('POST', '/chats', { token: A.token, body: { kind: 'group', title: 'Test Group', memberIds: [B.id] } });
assert.equal(r.status, 201);
const groupId = r.data.chat.id;
r = await req('POST', `/chats/${groupId}/messages`, { token: B.token, body: { text: 'hi group' } });
assert.equal(r.status, 201);

const chanUsername = `chan_${suffix}`;
r = await req('POST', '/chats', { token: A.token, body: { kind: 'channel', title: 'News', username: chanUsername } });
assert.equal(r.status, 201);
const chanId = r.data.chat.id;
r = await req('POST', '/channels/join', { token: B.token, body: { username: chanUsername } });
assert.equal(r.status, 200);
r = await req('POST', `/chats/${chanId}/messages`, { token: B.token, body: { text: 'not allowed' } });
assert.equal(r.status, 403, 'non-admin cannot post in channel');
r = await req('POST', `/chats/${chanId}/messages`, { token: A.token, body: { text: 'channel post' } });
assert.equal(r.status, 201);

// Read + unread
r = await req('POST', `/chats/${dmId}/read`, { token: B.token, body: {} });
assert.equal(r.status, 200);

// Media upload/download
const payload = Buffer.from('hello voice bytes');
r = await req('POST', '/media', {
  token: B.token,
  raw: payload,
  headers: { 'content-type': 'audio/ogg', 'x-file-name': encodeURIComponent('语音.ogg') },
});
assert.equal(r.status, 200, JSON.stringify(r.data));
const mediaId = r.data.id;
const dl = await fetch(`${API}/media/${mediaId}`);
assert.equal(dl.status, 200);
assert.deepEqual(Buffer.from(await dl.arrayBuffer()), payload);

r = await req('POST', `/chats/${dmId}/messages`, { token: B.token, body: { type: 'voice', mediaId } });
assert.equal(r.status, 201);
assert.equal(r.data.media.filename, '语音.ogg');

// Admin stats + logs
r = await req('GET', '/admin/stats', { token: A.token });
assert.equal(r.status, 200);
assert.ok(r.data.users >= 2 && r.data.deletedMessages >= 1);
r = await req('GET', '/admin/audit/logs', { token: A.token });
assert.equal(r.status, 200);
assert.ok(r.data.logs.some(l => l.action === 'audit.config.update'));
r = await req('GET', '/admin/audit/config', { token: B.token });
assert.equal(r.status, 403, 'non-admin blocked from audit');

ws.close();
console.log('SMOKE PASS: auth, dm, idempotency, edit, versions, delete-retain, admin audit, toggles, group, channel, read, media, ws');