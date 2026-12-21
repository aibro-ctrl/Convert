import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { authAPI, callsAPI, dmAPI, messagesAPI, pollsAPI, roomsAPI, usersAPI } from '../api';

function storageMock() {
  const data = new Map<string, string>();
  return {
    getItem: (key: string) => data.get(key) ?? null,
    setItem: (key: string, value: string) => { data.set(key, String(value)); },
    removeItem: (key: string) => { data.delete(key); },
    clear: () => data.clear(),
  };
}

function jsonResponse(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });
}

describe('Convert Web API adapter', () => {
  let fetchMock: ReturnType<typeof vi.fn>;

  beforeEach(() => {
    vi.stubGlobal('localStorage', storageMock());
    localStorage.setItem('access_token', 'access-token');
    localStorage.setItem('user', JSON.stringify({ id: 'me-id' }));
    fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('maps login response to the legacy user shape and sends credentials to /api/v1/auth/login', async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse({
      user: {
        id: 'u1', email: 'a@example.com', username: 'alice', displayName: 'Алиса', role: 'user',
        avatarUrl: 'https://cdn/a.png', status: 'online', lastSeenAt: '2026-12-21T10:00:00Z', createdAt: '2026-01-01T00:00:00Z',
      },
      accessToken: 'jwt-access', refreshToken: 'jwt-refresh', expiresIn: 3600,
    }));

    const result = await authAPI.signin('a@example.com', 'password123');

    expect(fetchMock.mock.calls[0][0]).toMatch(/\/api\/v1\/auth\/login$/);
    const body = JSON.parse(fetchMock.mock.calls[0][1].body);
    expect(body).toEqual({ email: 'a@example.com', password: 'password123' });
    expect(result.access_token).toBe('jwt-access');
    expect(result.refresh_token).toBe('jwt-refresh');
    expect(result.user.display_name).toBe('Алиса');
    expect(result.user.avatar).toBe('https://cdn/a.png');
    expect(result.user.email).toBe('a@example.com');
  });

  it('maps conversations to rooms with unread counters and direct-message participants', async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse({
      conversations: [
        {
          id: 'c1', type: 'group', name: 'Команда', createdBy: 'u1', createdAt: '2026-12-20T10:00:00Z', updatedAt: '2026-12-21T10:00:00Z',
          lastMessageAt: '2026-12-21T10:00:00Z', unreadCount: 3, mentionsCount: 1, memberIds: ['u1', 'u2'],
          lastMessage: { id: 'm1', content: 'Привет', senderId: 'u2', senderUsername: 'bob', createdAt: '2026-12-21T10:00:00Z', type: 'text' },
        },
        {
          id: 'c2', type: 'direct', createdAt: '2026-12-20T10:00:00Z', updatedAt: '2026-12-20T10:00:00Z', memberIds: ['me-id', 'u2'], unreadCount: 0,
        },
      ],
    }));
    const { rooms } = await roomsAPI.getAll();
    expect(rooms).toHaveLength(2);
    expect(rooms[0]).toMatchObject({ id: 'c1', type: 'private', name: 'Команда', created_by: 'u1' });
    expect(rooms[0].unread_count).toEqual({ 'me-id': 3 });
    expect(rooms[0].unread_mentions).toEqual({ 'me-id': 1 });
    expect(rooms[0].last_message).toMatchObject({ content: 'Привет', sender_username: 'bob' });
    expect(rooms[1].type).toBe('dm');
    expect(rooms[1].dm_participants).toEqual(['me-id', 'u2']);
  });

  it('sends messages with an idempotent clientId and no client-side encryption', async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse({
      id: 'm1', conversationId: 'c1', senderId: 'me-id', senderUsername: 'alice', content: 'hello', type: 'text', createdAt: '2026-12-21T10:00:00Z', reactions: {},
    }, 201));
    const result = await messagesAPI.send('c1', 'hello', 'text', 'reply-id');
    const [url, options] = fetchMock.mock.calls[0];
    expect(url).toMatch(/\/api\/v1\/conversations\/c1\/messages$/);
    const body = JSON.parse(options.body);
    expect(body.content).toBe('hello');
    expect(body.replyToId).toBe('reply-id');
    expect(body.clientId).toMatch(/^[0-9a-f-]{36}$/);
    expect(result.message).toMatchObject({ id: 'm1', room_id: 'c1', sender_username: 'alice', content: 'hello' });
  });

  it('parses legacy poll text and passes anonymity to the dedicated polls endpoint', async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse({
      id: 'p1', conversationId: 'c1', senderId: 'me-id', senderUsername: 'alice', content: '{"question":"Обед?","options":["Пицца","Суши"],"anonymous":true}',
      type: 'poll', createdAt: '2026-12-21T10:00:00Z', reactions: {},
    }, 201));
    await messagesAPI.send('c1', '📊 Обед? 🔒 [Анонимный]\n\n1. Пицца\n2. Суши', 'poll');
    const [url, options] = fetchMock.mock.calls[0];
    expect(url).toMatch(/\/api\/v1\/conversations\/c1\/polls$/);
    expect(JSON.parse(options.body)).toEqual({ question: 'Обед?', options: ['Пицца', 'Суши'], anonymous: true });
  });

  it('maps anonymous poll results without exposing real voter ids but keeps own vote highlight', async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse({
      poll: {
        messageId: 'p1', question: 'Обед?', anonymous: true, totalVotes: 2, createdBy: null,
        options: [
          { id: 'o1', index: 0, text: 'Пицца', votes: 2, votedByMe: true, voters: [] },
          { id: 'o2', index: 1, text: 'Суши', votes: 0, votedByMe: false, voters: [] },
        ],
      },
    }));
    const { poll } = await pollsAPI.get('p1');
    expect(poll.anonymous).toBe(true);
    expect(poll.options).toEqual(['Пицца', 'Суши']);
    expect(poll.votes['0']).toHaveLength(2);
    expect(poll.votes['0'][0]).toBe('me-id');
    expect(poll.votes['0'][1]).toMatch(/^anon-o1-/);
    expect(poll.votes['1']).toEqual([]);
  });

  it('stores extended profile fields as settings JSON', async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse({
      user: {
        id: 'me-id', email: 'me@example.com', username: 'alice', displayName: 'Алиса', role: 'user', createdAt: '2026-01-01T00:00:00Z',
        privacyProfile: 'everyone', settings: { gender: 'female', age: 30, interests: 'книги', privacySettings: { showGender: true, showAge: false, showInterests: true } },
      },
    }));
    const { user } = await usersAPI.updateProfile({ display_name: 'Алиса', gender: 'female', age: 30, interests: 'книги', privacySettings: { showGender: true, showAge: false, showInterests: true } });
    const [url, options] = fetchMock.mock.calls[0];
    expect(url).toMatch(/\/api\/v1\/users\/me$/);
    expect(options.method).toBe('PATCH');
    const body = JSON.parse(options.body);
    expect(body.displayName).toBe('Алиса');
    expect(body.settings).toMatchObject({ gender: 'female', age: 30, interests: 'книги' });
    expect(user.gender).toBe('female');
    expect(user.privacySettings?.showAge).toBe(false);
  });

  it('uses /auth/recover for password recovery and /conversations for direct messages', async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse({ success: true, message: 'ok' }));
    await authAPI.recover('me@example.com');
    expect(fetchMock.mock.calls[0][0]).toMatch(/\/api\/v1\/auth\/recover$/);
    expect(JSON.parse(fetchMock.mock.calls[0][1].body)).toEqual({ email: 'me@example.com' });

    fetchMock.mockResolvedValueOnce(jsonResponse({ conversation: { id: 'dm1', type: 'direct', createdAt: '2026-12-21T10:00:00Z', updatedAt: '2026-12-21T10:00:00Z', memberIds: ['me-id', 'u2'], unreadCount: 0 } }, 201));
    const dm = await dmAPI.create('u2');
    expect(dm.id).toBe('dm1');
    expect(dm.participants).toEqual(['me-id', 'u2']);
    expect(fetchMock.mock.calls[1][0]).toMatch(/\/api\/v1\/conversations$/);
    expect(JSON.parse(fetchMock.mock.calls[1][1].body)).toEqual({ type: 'direct', memberId: 'u2' });
  });

  it('calls the signaling API for starting and accepting a call', async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse({
      call: { id: 'call1', conversationId: 'c1', startedBy: 'me-id', kind: 'video', status: 'ringing', startedAt: '2026-12-21T10:00:00Z', participants: [] },
      token: { callId: 'call1', token: 'lk-token', livekitUrl: 'wss://livekit.example.com', roomName: 'room', expiresInSeconds: 900 },
    }, 201));
    const started = await callsAPI.start('c1', 'video');
    expect(fetchMock.mock.calls[0][0]).toMatch(/\/api\/v1\/conversations\/c1\/calls$/);
    expect(JSON.parse(fetchMock.mock.calls[0][1].body)).toEqual({ kind: 'video' });
    expect(started.token.token).toBe('lk-token');

    fetchMock.mockResolvedValueOnce(jsonResponse({
      call: { id: 'call1', conversationId: 'c1', startedBy: 'me-id', kind: 'video', status: 'active', startedAt: '2026-12-21T10:00:00Z', participants: [] },
      token: { callId: 'call1', token: 'lk-token-2', livekitUrl: 'wss://livekit.example.com', roomName: 'room', expiresInSeconds: 900 },
    }));
    const accepted = await callsAPI.accept('call1');
    expect(fetchMock.mock.calls[1][0]).toMatch(/\/api\/v1\/calls\/call1\/accept$/);
    expect(accepted.token.token).toBe('lk-token-2');
  });

  it('surfaces backend error messages', async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse({ error: 'Нет доступа к чату', code: 'FORBIDDEN' }, 403));
    await expect(messagesAPI.get('c1')).rejects.toThrow('Нет доступа к чату');
  });
});
