import { describe, expect, it } from 'vitest';
import { newDb } from 'pg-mem';
import { runMigration, deterministicUuidV3, rewriteMediaUrls, isUuid } from '../migrate-legacy.mjs';

const alice = '11111111-1111-4111-8111-111111111111';
const bob = '22222222-2222-4222-8222-222222222222';
const carol = '33333333-3333-4333-8333-333333333333';
const duplicate = '44444444-4444-4444-8444-444444444444';
const room = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa';
const azkaban = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb';
const msg1 = '10000000-0000-4000-8000-000000000001';
const msg2 = '10000000-0000-4000-8000-000000000002';
const msg3 = '10000000-0000-4000-8000-000000000003';
const msgPoll = '10000000-0000-4000-8000-000000000004';
const msgDm = '10000000-0000-4000-8000-000000000005';
const msgDeleted = '10000000-0000-4000-8000-000000000006';
const notificationId = 'notification:1:abc';

function createDatabase() {
  const memory = newDb();
  memory.public.none(`
    create schema if not exists auth;
    create table auth.users (id uuid primary key);
    create table public.profiles (
      id uuid primary key, email text not null, username text not null, display_name text, avatar_url text,
      role text, last_seen_at timestamptz, banned_until timestamptz, muted_until timestamptz, ban_reason text,
      privacy_last_seen text, privacy_read_receipts boolean, privacy_profile text, settings jsonb,
      created_at timestamptz, updated_at timestamptz, deleted_at timestamptz
    );
    create table public.friendships (
      requester_id uuid, addressee_id uuid, status text, created_at timestamptz, updated_at timestamptz,
      primary key (requester_id, addressee_id)
    );
    create table public.blocked_users (blocker_id uuid, blocked_id uuid, created_at timestamptz, primary key (blocker_id, blocked_id));
    create table public.conversations (
      id uuid primary key, type text, name text, description text, created_by uuid, direct_key text,
      is_favorites boolean, last_message_at timestamptz, created_at timestamptz, updated_at timestamptz, deleted_at timestamptz
    );
    create table public.conversation_members (
      conversation_id uuid, user_id uuid, role text, joined_at timestamptz, last_read_at timestamptz,
      last_read_message_id uuid, is_favorites boolean, primary key (conversation_id, user_id)
    );
    create table public.messages (
      id uuid primary key, conversation_id uuid, sender_id uuid, client_id uuid, content text, type text,
      reply_to_id uuid, forwarded_from_id uuid, metadata jsonb, created_at timestamptz, edited_at timestamptz,
      deleted_at timestamptz, deleted_by uuid
    );
    create table public.message_reactions (message_id uuid, user_id uuid, emoji text, created_at timestamptz, primary key (message_id, user_id, emoji));
    create table public.message_reads (message_id uuid, user_id uuid, read_at timestamptz, primary key (message_id, user_id));
    create table public.polls (message_id uuid primary key, question text, anonymous boolean, created_by uuid, created_at timestamptz);
    create table public.poll_options (id uuid primary key, poll_id uuid, option_index integer, text text, unique (poll_id, option_index));
    create table public.poll_votes (poll_id uuid, user_id uuid, voter_key text, option_id uuid, created_at timestamptz, primary key (poll_id, voter_key));
    create table public.notifications (
      id uuid primary key, user_id uuid, type text, actor_id uuid, conversation_id uuid, message_id uuid,
      content text, action_data jsonb, read_at timestamptz, created_at timestamptz, deleted_at timestamptz
    );
    create table public.user_achievements (user_id uuid, achievement_id text, progress integer, unlocked_at timestamptz, primary key (user_id, achievement_id));
    create table public.user_activity_streaks (user_id uuid primary key, current_streak integer, longest_streak integer, last_activity_date date);
    create table public.kv_store_b0f1e6d5 (key text primary key, value jsonb not null);
  `);
  for (const id of [alice, bob, carol, duplicate]) memory.public.none(`insert into auth.users (id) values ('${id}')`);
  return memory;
}

function seedLegacy(memory) {
  const rows = [
    [`user:${alice}`, {
      id: alice, email: 'alice@legacy.test', username: 'alice', role: 'admin',
      created_at: '2025-01-01T10:00:00.000Z', last_activity: '2025-02-01T10:00:00.000Z',
      friends: [bob], blocked_users: [carol],
      privacySettings: { lastSeen: 'contacts', readReceipts: false, profile: 'contacts' },
    }],
    [`user:${bob}`, {
      id: bob, email: 'bob@legacy.test', username: 'bob', role: 'user',
      created_at: '2025-01-02T10:00:00.000Z', last_activity: '2025-02-02T10:00:00.000Z',
      friends: [alice],
    }],
    [`user:${carol}`, {
      id: carol, email: 'carol@legacy.test', username: 'carol', created_at: '2025-01-03T10:00:00.000Z',
    }],
    [`user:${duplicate}`, {
      id: duplicate, email: 'other@legacy.test', username: 'Alice', created_at: '2025-01-04T10:00:00.000Z', deleted: true,
    }],
    [`room:${room}`, {
      id: room, name: 'Общий чат', type: 'private', created_by: alice,
      members: [alice, bob], created_at: '2025-01-05T10:00:00.000Z', last_activity: '2025-01-06T10:00:01.000Z',
      last_read: { [bob]: '2025-01-06T10:00:00.000Z' }, unread_count: { [bob]: 2, [alice]: 0 },
      unread_mentions: {}, unread_reactions: {},
    }],
    [`room:${azkaban}`, {
      id: azkaban, name: '🔒 Азкабан', type: 'public', created_by: alice, members: [alice, carol],
      created_at: '2025-01-05T10:00:00.000Z',
    }],
    [`dm:${alice}:${bob}`, {
      id: `${alice}:${bob}`, participants: [alice, bob],
      created_at: '2025-01-07T10:00:00.000Z', last_activity: '2025-01-08T10:00:00.000Z',
      last_read: { [bob]: '2025-01-08T10:00:00.000Z' }, unread_count: { [alice]: 0 },
    }],
    [`room_messages:${room}`, [msg1, msg2, msg3, msgPoll, msgDeleted]],
    [`dm_messages:${alice}:${bob}`, [msgDm]],
    [`message:${msg1}`, {
      id: msg1, room_id: room, sender_id: alice, content: 'Первое', type: 'text',
      created_at: '2025-01-06T10:00:00.000Z', reactions: { '🔥': [bob] },
      mentions: [bob],
    }],
    [`message:${msg2}`, {
      id: msg2, room_id: room, sender_id: bob, content: 'Ответ', type: 'text',
      created_at: '2025-01-06T10:00:00.000Z', reply_to: msg1, forwarded: true,
    }],
    [`message:${msg3}`, {
      id: msg3, room_id: room, sender_id: bob, content: 'https://old.test/storage/v1/object/sign/make-b0f1e6d5-uploads/' + alice + '/pic.png?token=abc',
      type: 'text', created_at: '2025-01-06T10:00:01.000Z',
    }],
    [`message:${msgPoll}`, {
      id: msgPoll, room_id: room, sender_id: alice, content: '📊 Где поедим? 🔒 [Анонимный]\n\n1. Пицца\n2. Суши',
      type: 'poll', created_at: '2025-01-06T10:00:02.000Z',
    }],
    [`poll_message:${msgPoll}`, msgPoll],
    [`poll:${msgPoll}`, {
      id: msgPoll, message_id: msgPoll, question: 'Где поедим?', options: ['Пицца', 'Суши'],
      votes: { '0': [alice, bob] }, anonymous: true, created_by: alice, created_at: '2025-01-06T10:00:02.000Z',
    }],
    [`message:${msgDeleted}`, {
      id: msgDeleted, room_id: room, sender_id: alice, content: 'Удалено', type: 'text',
      created_at: '2025-01-06T10:00:03.000Z', deleted: true, deleted_at: '2025-01-06T10:05:00.000Z', deleted_by: alice,
    }],
    [`message:${msgDm}`, {
      id: msgDm, room_id: `${alice}:${bob}`, sender_id: bob, content: 'Личное', type: 'text',
      created_at: '2025-01-08T10:00:00.000Z',
    }],
    [`friend_request:${alice}:${carol}`, {
      id: `friend_request:${alice}:${carol}`, fromUserId: alice, toUserId: carol,
      status: 'pending', created_at: '2025-01-09T10:00:00.000Z',
    }],
    [`notification:${notificationId}`, {
      id: notificationId, userId: bob, type: 'mention', fromUserId: alice, roomId: room,
      messageId: msg1, content: 'Упомянул вас', read: false, createdAt: '2025-01-06T10:00:00.100Z',
      actionData: { test: true },
    }],
    ['notification:deleted', {
      id: 'notification:deleted', userId: bob, type: 'mention', content: 'удалённое', deleted: true,
      read: true, createdAt: '2025-01-06T10:00:00.200Z',
    }],
    [`achievements:${alice}`, {
      userId: alice,
      achievements: {
        first_message: { achievementId: 'first_message', progress: 1, isUnlocked: true, unlockedAt: '2025-01-06T10:00:00.000Z' },
        unknown_id: { achievementId: 'unknown_id', progress: 5, isUnlocked: false },
      },
      lastUpdated: '2025-01-06T10:00:00.000Z',
    }],
    [`activity_streak:${alice}`, { currentStreak: 3, longestStreak: 7, lastActivityDate: '2025-01-06' }],
  ];
  for (const [key, value] of rows) {
    memory.public.none(`insert into public.kv_store_b0f1e6d5 (key, value) values ('${key.replace(/'/g, "''")}', '${JSON.stringify(value).replace(/'/g, "''")}'::jsonb)`);
  }
}

async function adapterClient(memory) {
  const adapter = memory.adapters.createPg();
  const client = new adapter.Client();
  await client.connect();
  return client;
}

describe('migrate-legacy ETL', () => {
  it('imports users, chats, messages, polls, friendships, notifications and achievements', async () => {
    const memory = createDatabase();
    seedLegacy(memory);
    const client = await adapterClient(memory);
    const mediaPath = `${alice}/pic.png`;
    const mediaUrl = 'https://new.test/storage/v1/object/sign/convert-media/encoded?token=new';
    const report = await runMigration(client, {
      achievementIds: new Set(['first_message']),
      media: [{ path: mediaPath, oldBucket: 'make-b0f1e6d5-uploads', newUrl: mediaUrl }],
    });
    await client.end();

    expect(report.profiles).toBe(4);
    expect(report.conversations).toBe(2);
    expect(report.directConversations).toBe(1);
    expect(report.messages).toBe(6);
    expect(report.polls).toBe(1);
    expect(report.reactions).toBe(1);
    expect(report.notifications).toBe(1);
    expect(report.achievements).toBe(1);
    expect(report.achievementsSkipped).toBe(1);
    expect(report.streaks).toBe(1);
    expect(report.warnings.some((w) => w.type === 'username_conflict' && w.assigned === 'alice_legacy_1')).toBe(true);

    const profiles = memory.public.many('select id, username, email, role, privacy_last_seen, privacy_read_receipts, privacy_profile from public.profiles order by username');
    expect(profiles).toHaveLength(4);
    const aliceProfile = profiles.find((p) => p.id === alice);
    expect(aliceProfile.role).toBe('admin');
    expect(aliceProfile.privacy_last_seen).toBe('contacts');
    expect(aliceProfile.privacy_read_receipts).toBe(false);
    expect(aliceProfile.privacy_profile).toBe('contacts');
    expect(profiles.find((p) => p.username === 'alice_legacy_1').email).toBe('other@legacy.test');

    const conversations = memory.public.many('select id, type, name, direct_key from public.conversations');
    expect(conversations).toHaveLength(2);
    expect(conversations.some((c) => c.name === '🔒 Азкабан')).toBe(false);
    const direct = conversations.find((c) => c.type === 'direct');
    expect(direct.direct_key).toBe(`${alice}:${bob}`);

    const messages = memory.public.many('select id, conversation_id, content, type, reply_to_id, metadata, created_at, deleted_at from public.messages order by created_at');
    expect(messages).toHaveLength(6);
    const first = messages.find((m) => m.id === msg1);
    const second = messages.find((m) => m.id === msg2);
    // Equal legacy timestamps are shifted to keep list order stable.
    expect(new Date(second.created_at).getTime()).toBeGreaterThan(new Date(first.created_at).getTime());
    expect(second.reply_to_id).toBe(msg1);
    const secondMetadata = typeof second.metadata === 'string' ? JSON.parse(second.metadata) : second.metadata;
    expect(secondMetadata.legacy_forwarded).toBe(true);
    expect(messages.find((m) => m.id === msg3).content).toBe(mediaUrl);
    expect(messages.find((m) => m.id === msgPoll).content).toBe(JSON.stringify({ question: 'Где поедим?', options: ['Пицца', 'Суши'], anonymous: true }));
    expect(messages.find((m) => m.id === msgDeleted).deleted_at).not.toBeNull();
    expect(messages.find((m) => m.id === msgDm).conversation_id).toBe(direct.id);

    const poll = memory.public.one('select message_id, question, anonymous, created_by from public.polls');
    expect(poll.message_id).toBe(msgPoll);
    expect(poll.question).toBe('Где поедим?');
    expect(Boolean(poll.anonymous)).toBe(true);
    const options = memory.public.many('select option_index, text from public.poll_options order by option_index');
    expect(options.map((o) => o.text)).toEqual(['Пицца', 'Суши']);
    const votes = memory.public.many('select poll_id, user_id, voter_key from public.poll_votes order by voter_key');
    expect(votes).toHaveLength(2);
    expect(votes.every((v) => v.user_id === null)).toBe(true);
    const expectedKeys = [alice, bob].map((id) => deterministicUuidV3(`convert-anon-poll:${msgPoll}:${id}`)).sort();
    expect(votes.map((v) => v.voter_key).sort()).toEqual(expectedKeys);
    expect(isUuid(expectedKeys[0])).toBe(true);

    const reactions = memory.public.many('select message_id, user_id, emoji from public.message_reactions');
    expect(reactions).toEqual([{ message_id: msg1, user_id: bob, emoji: '🔥' }]);

    // Bob had read only up to msg1 (before msg2 with same 10:00:00 timestamp shifted by +1 ms).
    const reads = memory.public.many('select message_id, user_id from public.message_reads order by message_id');
    const bobReads = reads.filter((r) => r.user_id === bob).map((r) => r.message_id);
    expect(bobReads).toContain(msg1);
    expect(bobReads).not.toContain(msg2);
    // Alice had unread_count 0 for the room and DM, so her messages are marked read.
    expect(reads.filter((r) => r.user_id === alice).map((r) => r.message_id)).toContain(msgPoll);

    const friendships = memory.public.many('select requester_id, addressee_id, status from public.friendships');
    expect(friendships).toHaveLength(2);
    expect(friendships.find((f) => f.status === 'accepted')).toBeTruthy();
    const pending = friendships.find((f) => f.status === 'pending');
    expect(pending.requester_id).toBe(alice);
    expect(pending.addressee_id).toBe(carol);

    const blocks = memory.public.many('select blocker_id, blocked_id from public.blocked_users');
    expect(blocks).toEqual([{ blocker_id: alice, blocked_id: carol }]);

    const notifications = memory.public.many('select id, user_id, type, actor_id, conversation_id, message_id, content, action_data, read_at from public.notifications');
    expect(notifications).toHaveLength(1);
    expect(notifications[0].user_id).toBe(bob);
    expect(notifications[0].actor_id).toBe(alice);
    expect(notifications[0].conversation_id).toBe(room);
    expect(notifications[0].message_id).toBe(msg1);
    expect(notifications[0].content).toBe('Упомянул вас');
    expect(notifications[0].read_at).toBeNull();
    const actionData = typeof notifications[0].action_data === 'string' ? JSON.parse(notifications[0].action_data) : notifications[0].action_data;
    expect(actionData.test).toBe(true);

    const achievements = memory.public.many('select user_id, achievement_id, progress, unlocked_at from public.user_achievements');
    expect(achievements).toHaveLength(1);
    expect(achievements[0].achievement_id).toBe('first_message');
    expect(achievements[0].progress).toBe(1);
    expect(achievements[0].unlocked_at).not.toBeNull();
    const streak = memory.public.one('select user_id, current_streak, longest_streak, last_activity_date from public.user_activity_streaks');
    expect(streak.current_streak).toBe(3);
    expect(streak.longest_streak).toBe(7);
  });

  it('issues rollback in dry-run mode', async () => {
    const memory = createDatabase();
    seedLegacy(memory);
    const real = await adapterClient(memory);
    const statements = [];
    const spy = {
      query: (sql, params) => {
        statements.push(sql.trim().split(/\s+/)[0].toLowerCase());
        return real.query(sql, params);
      },
    };
    const dryReport = await runMigration(spy, { dryRun: true, achievementIds: new Set(['first_message']) });
    expect(dryReport.profiles).toBe(4);
    expect(statements[0]).toBe('begin');
    expect(statements).toContain('rollback');
    expect(statements).not.toContain('commit');
    await real.end();
  });

  it('is idempotent on repeated runs', async () => {
    const memory = createDatabase();
    seedLegacy(memory);
    const client = await adapterClient(memory);
    await runMigration(client, { achievementIds: new Set(['first_message']) });
    await runMigration(client, { achievementIds: new Set(['first_message']) });
    await client.end();
    expect(memory.public.many('select id from public.profiles')).toHaveLength(4);
    expect(memory.public.many('select id from public.conversations')).toHaveLength(2);
    expect(memory.public.many('select id from public.messages')).toHaveLength(6);
    expect(memory.public.many('select requester_id from public.friendships')).toHaveLength(2);
    expect(memory.public.many('select id from public.notifications')).toHaveLength(1);
    expect(memory.public.many('select message_id from public.polls')).toHaveLength(1);
  });

  it('rewrites legacy storage URLs only for copied media paths', () => {
    const map = [{ path: 'user/file name.png', oldBucket: 'make-b0f1e6d5-uploads', newUrl: 'https://new.test/signed?token=1' }];
    // collectMediaMap is internal; emulate the matching behavior through the exported helper with prepared regexes.
    const prepared = [{ regex: /(?:https?:\/\/[^\s"'<>)]+)?\/storage\/v1\/object\/(?:sign\/|public\/)?make-b0f1e6d5-uploads\/user\/file(?:%20| )name\.png(?:\?[^\s"'<>)]*)?/g, newUrl: map[0].newUrl }];
    expect(rewriteMediaUrls('look https://old.test/storage/v1/object/sign/make-b0f1e6d5-uploads/user/file%20name.png?token=old here', prepared))
      .toBe('look https://new.test/signed?token=1 here');
    expect(rewriteMediaUrls('https://old.test/storage/v1/object/sign/make-b0f1e6d5-uploads/user/other.png', prepared))
      .toBe('https://old.test/storage/v1/object/sign/make-b0f1e6d5-uploads/user/other.png');
  });
});
