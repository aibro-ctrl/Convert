#!/usr/bin/env node
// End-to-end smoke test against a running Convert backend.
// Usage: API_URL=https://chat.example.com node scripts/e2e-smoke.mjs
const API = (process.env.API_URL || 'http://localhost:8080').replace(/\/+$/, '');
const suffix = Math.random().toString(36).slice(2, 10);
let passed = 0;
function check(condition, label) {
  if (!condition) throw new Error(`FAILED: ${label}`);
  passed++;
  console.log(`  ok ${passed} - ${label}`);
}
async function call(method, path, { token, body, form } = {}) {
  const headers = {};
  if (token) headers.Authorization = `Bearer ${token}`;
  if (body) headers['Content-Type'] = 'application/json';
  const response = await fetch(`${API}/api/v1${path}`, { method, headers, body: form || (body ? JSON.stringify(body) : undefined) });
  const text = await response.text();
  let data = null;
  try { data = text ? JSON.parse(text) : null; } catch { data = text; }
  return { status: response.status, data };
}
async function register(name) {
  const email = `${name}-${suffix}@example.com`;
  const username = `${name}_${suffix}`;
  const res = await call('POST', '/auth/register', { body: { email, password: 'password123', username } });
  if (res.status !== 201) throw new Error(`register ${name}: ${res.status} ${JSON.stringify(res.data)}`);
  if (res.data.emailConfirmationRequired || !res.data.accessToken) throw new Error('Email confirmation is enabled. Auto-confirm the smoke-test user or disable confirmation for this environment.');
  return { email, username, token: res.data.accessToken, id: res.data.user.id, role: res.data.user.role };
}
const uuid = () => crypto.randomUUID();

console.log(`Convert E2E smoke against ${API}`);
const health = await call('GET', '/health');
check(health.status === 200 && health.data.status === 'ok', 'health endpoint is OK');

const alice = await register('alice');
const bob = await register('bob');
const eve = await register('eve');
check(Boolean(alice.token && bob.token && eve.token), 'three users registered and logged in');

const groupRes = await call('POST', '/conversations', { token: alice.token, body: { type: 'group', name: `E2E ${suffix}`, memberIds: [bob.id] } });
check(groupRes.status === 201, 'Alice created a group with Bob');
const groupId = groupRes.data.conversation.id;

check((await call('GET', `/conversations/${groupId}/messages`, { token: eve.token })).status === 403, 'outsider cannot read group messages');
check((await call('POST', `/conversations/${groupId}/join`, { token: eve.token })).status === 403, 'outsider cannot join a private group');

const clientId = uuid();
const messageBody = { clientId, content: `Hello @${bob.username} from e2e`, type: 'text' };
const msg1 = await call('POST', `/conversations/${groupId}/messages`, { token: alice.token, body: messageBody });
check(msg1.status === 201, 'Alice sent a message');
const msg2 = await call('POST', `/conversations/${groupId}/messages`, { token: alice.token, body: messageBody });
check(msg2.status === 201 && msg2.data.id === msg1.data.id, 'repeat send with the same clientId is idempotent');
const messageId = msg1.data.id;

const bobMessages = await call('GET', `/conversations/${groupId}/messages`, { token: bob.token });
check(bobMessages.status === 200 && bobMessages.data.messages.some((m) => m.id === messageId), 'Bob received the message (cross-device sync API)');
const bobNotifications = await call('GET', '/notifications', { token: bob.token });
check(bobNotifications.data.notifications.some((n) => n.type === 'mention' && n.messageId === messageId), 'Bob received the mention notification');

check((await call('POST', `/messages/${messageId}/reactions`, { token: bob.token, body: { emoji: '👍' } })).status === 200, 'Bob reacted to the message');
check((await call('POST', `/conversations/${groupId}/read`, { token: bob.token, body: { messageId } })).status === 200, 'Bob marked the chat as read');

// File upload + attachment message
const form = new FormData();
form.append('file', new Blob([`Convert e2e file ${suffix}`], { type: 'text/plain' }), 'e2e.txt');
const upload = await call('POST', '/files', { token: alice.token, form });
check(upload.status === 201 && upload.data.id && upload.data.url, 'Alice uploaded a text file');
const fileMessage = await call('POST', `/conversations/${groupId}/messages`, { token: alice.token, body: { clientId: uuid(), content: '', type: 'file', attachmentIds: [upload.data.id] } });
check(fileMessage.status === 201 && fileMessage.data.attachments?.[0]?.url, 'Alice sent a file message');
const download = await fetch(fileMessage.data.attachments[0].url);
check(download.status === 200 && (await download.text()).includes('Convert e2e file'), 'Bob can download the signed attachment URL');

// Anonymous poll
const poll = await call('POST', `/conversations/${groupId}/polls`, { token: alice.token, body: { question: 'Coffee?', options: ['Yes', 'No'], anonymous: true } });
check(poll.status === 201, 'Alice created an anonymous poll');
const pollId = poll.data.id;
check((await call('POST', `/polls/${pollId}/vote`, { token: bob.token, body: { optionIndex: 0 } })).status === 200, 'Bob voted in the poll');
check((await call('POST', `/polls/${pollId}/vote`, { token: bob.token, body: { optionIndex: 1 } })).status === 409, 'second vote is rejected');
const pollResult = await call('GET', `/polls/${pollId}`, { token: alice.token });
check(pollResult.data.poll.options[0].votes === 1 && pollResult.data.poll.options[0].voters.length === 0, 'anonymous poll hides voter identities');

// Direct conversation + forwarding
const dm = await call('POST', '/conversations', { token: alice.token, body: { type: 'direct', memberId: bob.id } });
check(dm.status === 201, 'Alice opened a direct chat with Bob');
const dmId = dm.data.conversation.id;
const forward = await call('POST', `/messages/${messageId}/forward`, { token: alice.token, body: { conversationIds: [dmId] } });
check(forward.status === 201 && forward.data.messages[0].forwarded, 'Alice forwarded the message to the direct chat');
check((await call('GET', `/conversations/${dmId}/messages`, { token: eve.token })).status === 403, 'outsider cannot read the direct chat');

// Calls (LiveKit token issuance + signaling)
const callStart = await call('POST', `/conversations/${groupId}/calls`, { token: alice.token, body: { kind: 'video' } });
check(callStart.status === 201 && callStart.data.token.token.split('.').length === 3, 'Alice started a video call and received a LiveKit JWT');
const callId = callStart.data.call.id;
const incoming = await call('GET', '/calls/incoming', { token: bob.token });
check(incoming.data.calls.some((c) => c.id === callId), 'Bob received the incoming call (Web/Windows)');
check((await call('POST', `/calls/${callId}/accept`, { token: eve.token })).status === 403, 'outsider cannot accept the call');
const accepted = await call('POST', `/calls/${callId}/accept`, { token: bob.token });
check(accepted.status === 200 && accepted.data.call.status === 'active' && accepted.data.token.token, 'Bob accepted and received a LiveKit token');
const tokenPayload = JSON.parse(Buffer.from(accepted.data.token.token.split('.')[1], 'base64url').toString());
check(tokenPayload.video?.room === accepted.data.token.roomName && tokenPayload.video?.roomJoin === true, 'LiveKit token is scoped to the exact room');
check((await call('POST', `/calls/${callId}/end`, { token: bob.token })).status === 200, 'Bob ended the call');
check(!(await call('GET', '/calls/incoming', { token: bob.token })).data.calls.some((c) => c.id === callId), 'ended call disappears from incoming');

// Authorization checks for admin endpoints
check((await call('GET', '/admin/users', { token: bob.token })).status === 403, 'non-admin cannot list users');
check((await call('POST', '/achievements/progress', { token: bob.token, body: { achievementId: 'fake', increment: 1 } })).status === 400, 'unknown achievement id is rejected');

console.log(`\nAll ${passed} checks passed.`);
