#!/usr/bin/env node
// Convert 1.x -> 2.0 ETL.
//
// Reads the legacy Supabase KV table `public.kv_store_b0f1e6d5` and imports users,
// friendships, chats, messages, reactions, polls, notifications, achievements and
// activity streaks into the relational 2.0 schema described in MIGRATION.md.
//
// Usage:
//   DATABASE_URL=postgres://... node scripts/migrate-legacy.mjs --dry-run
//   DATABASE_URL=postgres://... node scripts/migrate-legacy.mjs
//
// Media copy is optional and runs when all four variables are set:
//   LEGACY_SUPABASE_URL, LEGACY_SERVICE_ROLE_KEY, TARGET_SUPABASE_URL, TARGET_SERVICE_ROLE_KEY
// Optional overrides: LEGACY_STORAGE_BUCKET (make-b0f1e6d5-uploads), TARGET_STORAGE_BUCKET (convert-media).

import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import pg from 'pg';

export const LEGACY_TABLE = 'public.kv_store_b0f1e6d5';
const LEGACY_BUCKET = 'make-b0f1e6d5-uploads';
const TARGET_BUCKET = 'convert-media';
const uuidRe = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const allowedMessageTypes = new Set(['text', 'audio', 'video', 'voice', 'image', 'file', 'poll', 'system']);

export function isUuid(value) {
  return typeof value === 'string' && uuidRe.test(value);
}

function formatUuid(bytes, version) {
  const hex = Buffer.from(bytes).toString('hex');
  const variant = ((parseInt(hex.slice(16, 18), 16) & 0x3f) | 0x80).toString(16).padStart(2, '0');
  const versionHex = (version & 0x0f).toString(16);
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${versionHex}${hex.slice(13, 16)}-${variant}${hex.slice(18, 20)}-${hex.slice(20, 32)}`;
}

/** Deterministic UUID v5 (SHA-256 based) for values that are not UUIDs in legacy data. */
export function deterministicUuid(name) {
  return formatUuid(crypto.createHash('sha256').update(String(name)).digest(), 5);
}

/** UUID v3 (MD5), matching Java UUID.nameUUIDFromBytes used by the backend for anonymous polls. */
export function deterministicUuidV3(name) {
  return formatUuid(crypto.createHash('md5').update(String(name)).digest(), 3);
}

function uuidOrDerived(value, fallback) {
  return isUuid(String(value ?? '')) ? String(value).toLowerCase() : deterministicUuid(fallback);
}

function asObject(value) {
  if (value === null || value === undefined) return null;
  if (typeof value === 'string') {
    try { return JSON.parse(value); } catch { return null; }
  }
  if (typeof value === 'object' && !Array.isArray(value)) return value;
  return null;
}

function asArray(value) {
  if (Array.isArray(value)) return value;
  if (typeof value === 'string') {
    try { const parsed = JSON.parse(value); return Array.isArray(parsed) ? parsed : []; } catch { return []; }
  }
  return [];
}

function validDate(value, fallback = null) {
  if (!value) return fallback;
  const date = value instanceof Date ? value : new Date(value);
  if (Number.isNaN(date.getTime())) return fallback;
  return date.toISOString();
}

function dateMs(value, fallback = 0) {
  if (!value) return fallback;
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? fallback : date.getTime();
}

function validRole(value) {
  return ['admin', 'moderator', 'vip', 'user'].includes(value) ? value : 'user';
}

function normalizePrivacyLastSeen(value) {
  return ['everyone', 'contacts', 'nobody'].includes(value) ? value : 'everyone';
}

function normalizePrivacyProfile(value) {
  return ['everyone', 'contacts'].includes(value) ? value : 'everyone';
}

function textOrNull(value) {
  if (value === null || value === undefined) return null;
  const text = String(value).trim();
  return text.length ? text : null;
}

function knownAchievementIds() {
  try {
    const here = path.dirname(fileURLToPath(import.meta.url));
    const file = fs.readFileSync(path.join(here, '..', 'src', 'utils', 'achievements.ts'), 'utf8');
    const ids = new Set();
    for (const match of file.matchAll(/\bid:\s*'([^']+)'/g)) ids.add(match[1]);
    return ids;
  } catch {
    return null;
  }
}

function parseLegacyPollContent(content) {
  const lines = String(content ?? '').split('\n').map((line) => line.trim()).filter(Boolean);
  if (lines.length < 3) return null;
  const first = lines[0];
  const anonymous = first.includes('🔒');
  const question = first
    .replace(/^\s*📊\s*/u, '')
    .replace(/🔒\s*\[Анонимный\]/gu, '')
    .trim();
  const options = [];
  for (let i = 1; i < lines.length; i++) {
    const match = lines[i].match(/^\d+\.\s+(.+)$/u);
    if (match) options.push(match[1].trim());
  }
  if (!question || options.length < 2) return null;
  return { question, options, anonymous, votes: {} };
}

function parseLegacyPoll(poll, content) {
  if (poll && Array.isArray(poll.options) && poll.options.length >= 2 && poll.question) {
    return {
      question: String(poll.question),
      options: poll.options.map((option) => String(option)),
      anonymous: Boolean(poll.anonymous),
      votes: asObject(poll.votes) ?? {},
    };
  }
  return parseLegacyPollContent(content);
}

function makeReport() {
  return {
    profiles: 0,
    profilesSkipped: 0,
    friendshipsAccepted: 0,
    friendRequestsPending: 0,
    blockedUsers: 0,
    conversations: 0,
    directConversations: 0,
    members: 0,
    messages: 0,
    messagesSkipped: 0,
    polls: 0,
    pollVotes: 0,
    reactions: 0,
    reads: 0,
    notifications: 0,
    achievements: 0,
    achievementsSkipped: 0,
    streaks: 0,
    mediaCopied: 0,
    mediaFailed: 0,
    warnings: [],
  };
}

function loadLegacyData(rows) {
  const entries = [];
  for (const row of rows) {
    const key = String(row.key ?? '');
    let value = row.value;
    if (typeof value === 'string') {
      try { value = JSON.parse(value); } catch { /* keep raw string */ }
    }
    entries.push({ key, value });
  }
  const users = [];
  const rooms = [];
  const dms = [];
  const messages = [];
  const polls = new Map();
  const pollMessages = new Map();
  const notifications = [];
  const friendRequests = [];
  const achievements = [];
  const streaks = [];
  const orderIndex = new Map();

  for (const entry of entries) {
    const { key, value } = entry;
    if (key.startsWith('user:')) {
      const user = asObject(value);
      if (user) users.push({ key, user: { ...user, id: user.id ?? key.slice(5) } });
    } else if (key.startsWith('room:')) {
      const room = asObject(value);
      if (room) rooms.push({ key, room: { ...room, id: room.id ?? key.slice(5) } });
    } else if (key.startsWith('dm:')) {
      const dm = asObject(value);
      if (dm) dms.push({ key, dm });
    } else if (key.startsWith('message:')) {
      const message = asObject(value);
      if (message) messages.push({ key, message: { ...message, id: message.id ?? key.slice(8) } });
    } else if (key.startsWith('poll:')) {
      const poll = asObject(value);
      if (poll) polls.set(key.slice(5), poll);
    } else if (key.startsWith('poll_message:')) {
      const pollId = typeof value === 'string' ? value : asObject(value)?.id ?? asObject(value)?.pollId;
      if (pollId) pollMessages.set(key.slice(13), String(pollId));
    } else if (key.startsWith('notification:')) {
      const notification = asObject(value);
      if (notification) notifications.push({ key, notification });
    } else if (key.startsWith('friend_request:')) {
      const request = asObject(value);
      if (request) friendRequests.push({ key, request });
    } else if (key.startsWith('achievements:')) {
      const data = asObject(value);
      if (data) achievements.push({ key, data });
    } else if (key.startsWith('activity_streak:')) {
      const data = asObject(value);
      if (data) streaks.push({ key, data });
    } else if (key.startsWith('room_messages:') || key.startsWith('dm_messages:')) {
      const ids = asArray(value);
      ids.forEach((id, index) => {
        if (typeof id === 'string' && !orderIndex.has(id)) orderIndex.set(id, index);
      });
    }
  }
  return { users, rooms, dms, messages, polls, pollMessages, notifications, friendRequests, achievements, streaks, orderIndex };
}

function buildConversations({ users, rooms, dms }) {
  const knownUsers = new Map(users.map(({ user }) => [String(user.id), user]));
  const directByPair = new Map();
  const legacyToConv = new Map();
  const conversations = new Map();

  const pairFrom = (...values) => {
    const ids = [];
    for (const value of values) {
      if (Array.isArray(value)) {
        for (const id of value) if (typeof id === 'string' && knownUsers.has(id)) ids.push(id);
      } else if (typeof value === 'string' && value.includes(':')) {
        for (const id of value.split(':')) if (knownUsers.has(id)) ids.push(id);
      }
    }
    const unique = [...new Set(ids)];
    if (unique.length !== 2) return null;
    return unique.sort();
  };

  const ensureDirect = (pair) => {
    const directKey = `${pair[0]}:${pair[1]}`;
    let conv = directByPair.get(directKey);
    if (!conv) {
      conv = {
        id: deterministicUuid(`direct:${directKey}`),
        type: 'direct',
        directKey,
        name: null,
        createdBy: null,
        createdAt: null,
        lastMessageAt: null,
        deletedAt: null,
        isFavorites: false,
        members: new Map(),
        unreadCount: {},
      };
      directByPair.set(directKey, conv);
      conversations.set(conv.id, conv);
    }
    for (const userId of pair) {
      if (!conv.members.has(userId)) conv.members.set(userId, { role: 'member', joinedAt: conv.createdAt, lastReadAt: null });
    }
    return conv;
  };

  const touchDate = (conv, createdAt, lastActivity) => {
    const created = validDate(createdAt);
    if (created && (!conv.createdAt || dateMs(created) < dateMs(conv.createdAt))) conv.createdAt = created;
    const last = validDate(lastActivity);
    if (last && (!conv.lastMessageAt || dateMs(last) > dateMs(conv.lastMessageAt))) conv.lastMessageAt = last;
  };

  for (const { key, dm } of dms) {
    const keySuffix = key.slice(3);
    const pair = pairFrom(dm.participants, dm.id, keySuffix);
    if (!pair) continue;
    const conv = ensureDirect(pair);
    touchDate(conv, dm.created_at, dm.last_activity || dm.last_message?.created_at);
    if (dm.deleted || dm.deleted_at) conv.deletedAt = validDate(dm.deleted_at) ?? conv.deletedAt;
    const lastRead = asObject(dm.last_read) ?? {};
    for (const [userId, raw] of Object.entries(lastRead)) {
      const member = conv.members.get(userId);
      const at = validDate(raw);
      if (member && at && (!member.lastReadAt || dateMs(at) > dateMs(member.lastReadAt))) member.lastReadAt = at;
    }
    const unread = asObject(dm.unread_count) ?? {};
    for (const [userId, count] of Object.entries(unread)) {
      if (typeof count === 'number') conv.unreadCount[userId] = Math.max(conv.unreadCount[userId] ?? 0, count);
    }
    for (const alias of [keySuffix, dm.id, `${pair[0]}:${pair[1]}`]) {
      if (alias) legacyToConv.set(String(alias), conv.id);
    }
  }

  for (const { key, room } of rooms) {
    const keySuffix = key.slice(5);
    const type = room.type ?? room.kind;
    if (type === 'dm' || Array.isArray(room.dm_participants)) {
      const pair = pairFrom(room.dm_participants, room.members, keySuffix);
      if (!pair) continue;
      const conv = ensureDirect(pair);
      touchDate(conv, room.created_at, room.last_activity || room.last_message?.created_at);
      if (room.deleted || room.deleted_at) conv.deletedAt = validDate(room.deleted_at) ?? conv.deletedAt;
      const lastRead = asObject(room.last_read) ?? {};
      for (const [userId, raw] of Object.entries(lastRead)) {
        const member = conv.members.get(userId);
        const at = validDate(raw);
        if (member && at && (!member.lastReadAt || dateMs(at) > dateMs(member.lastReadAt))) member.lastReadAt = at;
      }
      const unread = asObject(room.unread_count) ?? {};
      for (const [userId, count] of Object.entries(unread)) {
        if (typeof count === 'number') conv.unreadCount[userId] = Math.max(conv.unreadCount[userId] ?? 0, count);
      }
      for (const alias of [keySuffix, room.id, `${pair[0]}:${pair[1]}`]) {
        if (alias) legacyToConv.set(String(alias), conv.id);
      }
      continue;
    }

    // "🔒 Азкабан" was a punishment room in 1.x; bans are represented on profiles in 2.0.
    if (String(room.name ?? '').trim() === '🔒 Азкабан') continue;
    const convId = uuidOrDerived(room.id, `room:${keySuffix}`);
    const conv = {
      id: convId,
      type: type === 'public' ? 'public' : 'private',
      directKey: null,
      name: textOrNull(room.name) ?? 'Чат',
      description: textOrNull(room.description),
      createdBy: knownUsers.has(String(room.created_by)) ? String(room.created_by) : null,
      createdAt: validDate(room.created_at),
      lastMessageAt: validDate(room.last_activity || room.last_message?.created_at || room.created_at),
      deletedAt: room.deleted || room.deleted_at ? validDate(room.deleted_at) ?? validDate(room.created_at) : null,
      isFavorites: Boolean(room.is_favorites),
      members: new Map(),
      unreadCount: {},
    };
    const memberIds = new Set();
    for (const id of asArray(room.members)) if (knownUsers.has(String(id))) memberIds.add(String(id));
    if (conv.createdBy) memberIds.add(conv.createdBy);
    for (const userId of memberIds) {
      conv.members.set(userId, {
        role: userId === conv.createdBy ? 'owner' : 'member',
        joinedAt: conv.createdAt,
        lastReadAt: null,
      });
    }
    const lastRead = asObject(room.last_read) ?? {};
    for (const [userId, raw] of Object.entries(lastRead)) {
      const member = conv.members.get(userId);
      const at = validDate(raw);
      if (member && at) member.lastReadAt = at;
    }
    const unread = asObject(room.unread_count) ?? {};
    for (const [userId, count] of Object.entries(unread)) {
      if (typeof count === 'number') conv.unreadCount[userId] = count;
    }
    conversations.set(convId, conv);
    for (const alias of [keySuffix, room.id]) if (alias) legacyToConv.set(String(alias), convId);
  }

  // Direct messages may reference a direct pair id before the DM row was seen.
  for (const conv of conversations.values()) {
    if (conv.type === 'direct' && conv.directKey) legacyToConv.set(conv.directKey, conv.id);
  }

  const resolveConversation = (rawId) => {
    if (!rawId) return null;
    const raw = String(rawId);
    if (legacyToConv.has(raw)) return legacyToConv.get(raw);
    const pair = raw.split(':').filter((id) => knownUsers.has(id));
    if (pair.length === 2) {
      const directKey = pair.sort().join(':');
      return directByPair.get(directKey)?.id ?? null;
    }
    return null;
  };

  return { knownUsers, conversations, resolveConversation };
}

function collectMediaMap(media) {
  if (!Array.isArray(media) || media.length === 0) return [];
  return media.map((item) => {
    const raw = item.path;
    const encoded = raw.split('/').map((part) => encodeURIComponent(part)).join('/');
    const bucket = item.oldBucket || LEGACY_BUCKET;
    const alternatives = [...new Set([raw, encoded])].map(escapeRegExp).join('|');
    const pattern = `(?:https?:\\/\\/[^\\s"'<>)]+)?\\/storage\\/v1\\/object\\/(?:sign\\/|public\\/)?${escapeRegExp(bucket)}\\/(${alternatives})(?:\\?[^\\s"'<>)]*)?`;
    return { regex: new RegExp(pattern, 'g'), newUrl: item.newUrl, path: raw };
  });
}

function escapeRegExp(text) {
  return String(text).replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

export function rewriteMediaUrls(value, mediaMap) {
  if (typeof value !== 'string' || !value || !mediaMap.length) return value;
  let result = value;
  for (const { regex, newUrl } of mediaMap) {
    regex.lastIndex = 0;
    result = result.replace(regex, newUrl);
  }
  return result;
}

function rewriteJsonMedia(value, mediaMap) {
  if (!mediaMap.length) return value;
  if (typeof value === 'string') return rewriteMediaUrls(value, mediaMap);
  if (Array.isArray(value)) return value.map((item) => rewriteJsonMedia(item, mediaMap));
  if (value && typeof value === 'object') {
    const out = {};
    for (const [key, item] of Object.entries(value)) out[key] = rewriteJsonMedia(item, mediaMap);
    return out;
  }
  return value;
}

async function query(client, sql, params = []) {
  return client.query(sql, params);
}

async function upsertProfile(client, p) {
  await query(client, `
    insert into public.profiles
      (id, email, username, display_name, avatar_url, role, last_seen_at, banned_until, muted_until,
       ban_reason, privacy_last_seen, privacy_read_receipts, privacy_profile, settings, created_at, updated_at, deleted_at)
    values ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13,$14,$15,$16,$17)
    on conflict (id) do update set
      email = excluded.email,
      username = excluded.username,
      display_name = excluded.display_name,
      avatar_url = excluded.avatar_url,
      role = excluded.role,
      last_seen_at = excluded.last_seen_at,
      banned_until = excluded.banned_until,
      muted_until = excluded.muted_until,
      ban_reason = excluded.ban_reason,
      privacy_last_seen = excluded.privacy_last_seen,
      privacy_read_receipts = excluded.privacy_read_receipts,
      privacy_profile = excluded.privacy_profile,
      settings = excluded.settings,
      created_at = excluded.created_at,
      updated_at = excluded.updated_at,
      deleted_at = excluded.deleted_at
  `, [
    p.id, p.email, p.username, p.displayName, p.avatarUrl, p.role, p.lastSeenAt, p.bannedUntil, p.mutedUntil,
    p.banReason, p.privacyLastSeen, p.privacyReadReceipts, p.privacyProfile, JSON.stringify(p.settings),
    p.createdAt, p.updatedAt, p.deletedAt,
  ]);
}

async function upsertConversation(client, conv) {
  await query(client, `
    insert into public.conversations
      (id, type, name, description, created_by, direct_key, is_favorites, last_message_at, created_at, updated_at, deleted_at)
    values ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11)
    on conflict (id) do update set
      type = excluded.type,
      name = excluded.name,
      description = excluded.description,
      created_by = excluded.created_by,
      direct_key = excluded.direct_key,
      is_favorites = excluded.is_favorites,
      last_message_at = excluded.last_message_at,
      created_at = excluded.created_at,
      updated_at = excluded.updated_at,
      deleted_at = excluded.deleted_at
  `, [
    conv.id, conv.type, conv.name, conv.description ?? null, conv.createdBy, conv.directKey,
    Boolean(conv.isFavorites), conv.lastMessageAt ?? conv.createdAt ?? new Date().toISOString(),
    conv.createdAt ?? new Date().toISOString(), conv.lastMessageAt ?? conv.createdAt ?? new Date().toISOString(), conv.deletedAt ?? null,
  ]);
}

async function upsertMember(client, convId, userId, member, isFavorites) {
  await query(client, `
    insert into public.conversation_members
      (conversation_id, user_id, role, joined_at, last_read_at, is_favorites)
    values ($1,$2,$3,$4,$5,$6)
    on conflict (conversation_id, user_id) do update set
      role = excluded.role,
      joined_at = excluded.joined_at,
      last_read_at = coalesce(excluded.last_read_at, public.conversation_members.last_read_at),
      is_favorites = excluded.is_favorites
  `, [convId, userId, member.role ?? 'member', member.joinedAt ?? new Date().toISOString(), member.lastReadAt ?? null, Boolean(isFavorites)]);
}

async function upsertFriendship(client, requesterId, addresseeId, status, createdAt, updatedAt) {
  await query(client, `
    insert into public.friendships (requester_id, addressee_id, status, created_at, updated_at)
    values ($1,$2,$3,$4,$5)
    on conflict (requester_id, addressee_id) do update set
      status = case
        when public.friendships.status = 'accepted' or excluded.status = 'accepted' then 'accepted'
        else excluded.status
      end,
      updated_at = excluded.updated_at
  `, [requesterId, addresseeId, status, createdAt, updatedAt]);
}

async function insertNotification(client, n) {
  await query(client, `
    insert into public.notifications
      (id, user_id, type, actor_id, conversation_id, message_id, content, action_data, read_at, created_at)
    values ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10)
    on conflict (id) do update set
      user_id = excluded.user_id,
      type = excluded.type,
      actor_id = excluded.actor_id,
      conversation_id = excluded.conversation_id,
      message_id = excluded.message_id,
      content = excluded.content,
      action_data = excluded.action_data,
      read_at = excluded.read_at,
      created_at = excluded.created_at
  `, [
    n.id, n.userId, n.type, n.actorId, n.conversationId, n.messageId, n.content,
    JSON.stringify(n.actionData), n.readAt, n.createdAt,
  ]);
}

export async function runMigration(client, options = {}) {
  const dryRun = Boolean(options.dryRun);
  const now = () => validDate(options.now) ?? new Date().toISOString();
  const report = makeReport();
  const log = options.log ?? (() => {});
  const mediaMap = collectMediaMap(options.media ?? []);
  const allowedAchievements = options.achievementIds ?? knownAchievementIds();

  await query(client, 'begin');
  try {
    const kvResult = await query(client, `select key, value from ${LEGACY_TABLE}`);
    const data = loadLegacyData(kvResult.rows);
    const { knownUsers, conversations, resolveConversation } = buildConversations(data);

    // ---- profiles ----
    const authResult = await query(client, 'select id from auth.users');
    const authIds = new Set(authResult.rows.map((row) => String(row.id).toLowerCase()));
    const existingProfiles = await query(client, 'select id, lower(username) as uname, lower(email) as email from public.profiles');
    const usernameOwners = new Map();
    const emailOwners = new Map();
    for (const row of existingProfiles.rows) {
      if (row.uname) usernameOwners.set(String(row.uname), String(row.id));
      if (row.email) emailOwners.set(String(row.email), String(row.id));
    }

    const importedUserIds = new Set();
    const sortedUsers = [...data.users].sort((a, b) => {
      const delta = dateMs(a.user.created_at) - dateMs(b.user.created_at);
      return delta !== 0 ? delta : String(a.user.id).localeCompare(String(b.user.id));
    });
    for (const { user } of sortedUsers) {
      const id = String(user.id);
      if (!isUuid(id)) {
        report.profilesSkipped++;
        report.warnings.push({ type: 'profile_invalid_id', id });
        continue;
      }
      if (!authIds.has(id.toLowerCase())) {
        if (user.deleted) {
          report.profilesSkipped++;
          report.warnings.push({ type: 'profile_deleted_without_auth_user', id });
          continue;
        }
        throw new Error(`Legacy user ${id} is missing from auth.users; restore auth users before running ETL`);
      }
      const usernameBase = (textOrNull(user.username) ?? `user_${id.slice(0, 8)}`).toLowerCase();
      let username = usernameBase;
      if (usernameOwners.has(username) && usernameOwners.get(username) !== id) {
        let suffix = 1;
        while (usernameOwners.has(`${usernameBase}_legacy_${suffix}`) && usernameOwners.get(`${usernameBase}_legacy_${suffix}`) !== id) suffix++;
        username = `${usernameBase}_legacy_${suffix}`;
        report.warnings.push({ type: 'username_conflict', id, original: usernameBase, assigned: username });
      }
      let email = textOrNull(user.email) ?? `legacy-${id}@invalid.local`;
      let emailLower = email.toLowerCase();
      if (emailOwners.has(emailLower) && emailOwners.get(emailLower) !== id) {
        const at = emailLower.lastIndexOf('@');
        const local = at > 0 ? emailLower.slice(0, at) : emailLower;
        const domain = at > 0 ? emailLower.slice(at) : '@invalid.local';
        let suffix = 1;
        while (emailOwners.has(`${local}+legacy_${suffix}${domain}`) && emailOwners.get(`${local}+legacy_${suffix}${domain}`) !== id) suffix++;
        email = `${local}+legacy_${suffix}${domain}`;
        emailLower = email.toLowerCase();
        report.warnings.push({ type: 'email_conflict', id, original: textOrNull(user.email), assigned: email });
      }

      const privacy = asObject(user.privacySettings) ?? asObject(user.privacy) ?? {};
      const createdAt = validDate(user.created_at, now());
      const lastActivity = validDate(user.last_activity || user.updated_at, createdAt);
      const deletedAt = user.deleted ? validDate(user.deleted_at, validDate(user.updated_at, createdAt)) : null;
      const bannedUntil = validDate(user.ban_until, user.banned ? '9999-12-31T23:59:59.000Z' : null);
      const mutedUntil = validDate(user.muted_until || user.mute_until, null);
      const settings = asObject(user.settings) ?? {};
      const profile = {
        id,
        email,
        username,
        displayName: textOrNull(user.display_name),
        avatarUrl: textOrNull(user.avatar_url || user.avatar),
        role: validRole(user.role),
        lastSeenAt: lastActivity,
        bannedUntil,
        mutedUntil,
        banReason: textOrNull(user.ban_reason),
        privacyLastSeen: normalizePrivacyLastSeen(privacy.lastSeen ?? privacy.privacy_last_seen ?? user.privacy_last_seen),
        privacyReadReceipts: privacy.readReceipts ?? privacy.privacy_read_receipts ?? user.privacy_read_receipts ?? true,
        privacyProfile: normalizePrivacyProfile(privacy.profile ?? privacy.privacy_profile ?? user.privacy_profile),
        settings,
        createdAt,
        updatedAt: lastActivity,
        deletedAt,
      };
      profile.privacyReadReceipts = Boolean(profile.privacyReadReceipts);
      await upsertProfile(client, profile);
      usernameOwners.set(username, id);
      emailOwners.set(emailLower, id);
      importedUserIds.add(id);
      report.profiles++;
    }

    // ---- conversations ----
    for (const conv of conversations.values()) {
      await upsertConversation(client, conv);
      report.conversations++;
      if (conv.type === 'direct') report.directConversations++;
      for (const [userId, member] of conv.members.entries()) {
        if (!importedUserIds.has(userId)) continue;
        await upsertMember(client, conv.id, userId, member, conv.isFavorites);
        report.members++;
      }
    }

    // ---- messages ----
    const messageRows = [...data.messages].sort((a, b) => {
      const delta = dateMs(a.message.created_at) - dateMs(b.message.created_at);
      return delta !== 0 ? delta : String(a.message.id).localeCompare(String(b.message.id));
    });
    const migratedMessages = new Map(); // legacy message id -> { id, convId, createdAt, senderId, deleted }
    const pendingReplies = [];
    const messageRecords = [];
    const pollRecords = [];
    const reactionRecords = [];
    const readCandidates = [];

    for (const { key, message } of messageRows) {
      const legacyId = String(message.id ?? key.slice(8));
      const convId = resolveConversation(message.room_id);
      if (!convId) {
        report.messagesSkipped++;
        report.warnings.push({ type: 'message_without_conversation', messageId: legacyId, roomId: message.room_id });
        continue;
      }
      const conv = conversations.get(convId);
      const id = uuidOrDerived(legacyId, `message:${legacyId}`);
      const senderId = importedUserIds.has(String(message.sender_id)) ? String(message.sender_id) : null;
      let type = String(message.type ?? 'text');
      let content = message.content === null || message.content === undefined ? '' : String(message.content);
      let pollPayload = null;
      let legacyType = null;
      if (type === 'poll') {
        const pollId = data.pollMessages.get(legacyId) ?? legacyId;
        const legacyPoll = data.polls.get(String(pollId)) ?? data.polls.get(legacyId);
        const parsed = parseLegacyPoll(legacyPoll, content);
        if (parsed && senderId) {
          content = JSON.stringify({ question: parsed.question, options: parsed.options, anonymous: parsed.anonymous });
          pollPayload = {
            id,
            messageId: id,
            createdBy: senderId,
            question: parsed.question,
            options: parsed.options,
            anonymous: parsed.anonymous,
            votes: parsed.votes,
          };
        } else {
          type = 'text';
          legacyType = 'poll';
          report.warnings.push({ type: 'poll_not_migrated', messageId: legacyId });
        }
      } else if (!allowedMessageTypes.has(type)) {
        legacyType = type;
        type = 'text';
      }
      const metadata = asObject(message.metadata) ?? {};
      if (message.forwarded) metadata.legacy_forwarded = true;
      if (legacyType) metadata.legacy_type = legacyType;
      if (Array.isArray(message.mentions)) {
        const mentions = message.mentions.map((value) => String(value)).filter((value) => importedUserIds.has(value));
        if (mentions.length) metadata.mentions = mentions;
      }
      if (message.imageUrl) metadata.legacy_image_url = message.imageUrl;
      if (message.videoUrl) metadata.legacy_video_url = message.videoUrl;
      if (message.voiceUrl) metadata.legacy_voice_url = message.voiceUrl;
      if (message.fileUrl) metadata.legacy_file_url = message.fileUrl;
      const rewrittenContent = rewriteMediaUrls(content, mediaMap);
      const rewrittenMetadata = rewriteJsonMedia(metadata, mediaMap);

      const createdAt = validDate(message.created_at, validDate(conv.createdAt, now()));
      const deletedAt = message.deleted || message.deleted_at
        ? validDate(message.deleted_at, validDate(message.edited_at, createdAt))
        : null;
      const deletedBy = message.deleted_by && importedUserIds.has(String(message.deleted_by)) ? String(message.deleted_by) : null;
      const editedAt = message.edited_at ? validDate(message.edited_at, null) : null;
      const record = {
        id,
        legacyId,
        conversationId: convId,
        senderId,
        content: rewrittenContent,
        type,
        replyToLegacy: message.reply_to ? String(message.reply_to) : null,
        metadata: rewrittenMetadata,
        createdAt,
        editedAt,
        deletedAt,
        deletedBy,
        orderIndex: data.orderIndex.has(legacyId) ? data.orderIndex.get(legacyId) : Number.MAX_SAFE_INTEGER,
        reactions: asObject(message.reactions) ?? {},
      };
      messageRecords.push(record);
      if (pollPayload) pollRecords.push({ ...pollPayload, createdAt, deleted: Boolean(deletedAt) });
      if (record.replyToLegacy) pendingReplies.push(record);
    }

    // Preserve legacy list order for equal timestamps by assigning strictly increasing milliseconds.
    const byConversation = new Map();
    for (const record of messageRecords) {
      if (!byConversation.has(record.conversationId)) byConversation.set(record.conversationId, []);
      byConversation.get(record.conversationId).push(record);
    }
    for (const records of byConversation.values()) {
      records.sort((a, b) => {
        const delta = dateMs(a.createdAt) - dateMs(b.createdAt);
        if (delta !== 0) return delta;
        if (a.orderIndex !== b.orderIndex) return a.orderIndex - b.orderIndex;
        return a.legacyId.localeCompare(b.legacyId);
      });
      let previous = null;
      for (const record of records) {
        if (previous && dateMs(record.createdAt) <= dateMs(previous)) {
          previous = Date.parse(previous) + 1;
          record.createdAt = new Date(previous).toISOString();
        } else {
          previous = record.createdAt;
        }
      }
    }

    for (const record of messageRecords) {
      await query(client, `
        insert into public.messages
          (id, conversation_id, sender_id, content, type, reply_to_id, metadata, created_at, edited_at, deleted_at, deleted_by)
        values ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11)
        on conflict (id) do update set
          conversation_id = excluded.conversation_id,
          sender_id = excluded.sender_id,
          content = excluded.content,
          type = excluded.type,
          reply_to_id = excluded.reply_to_id,
          metadata = excluded.metadata,
          created_at = excluded.created_at,
          edited_at = excluded.edited_at,
          deleted_at = excluded.deleted_at,
          deleted_by = excluded.deleted_by
      `, [
        record.id, record.conversationId, record.senderId, record.content, record.type, null,
        JSON.stringify(record.metadata), record.createdAt, record.editedAt, record.deletedAt, record.deletedBy,
      ]);
      report.messages++;
      migratedMessages.set(record.legacyId, record);

      for (const [emoji, userIds] of Object.entries(record.reactions)) {
        if ([...emoji].length < 1 || [...emoji].length > 32) continue;
        for (const userId of Array.isArray(userIds) ? userIds : []) {
          const uid = String(userId);
          if (!importedUserIds.has(uid)) continue;
          reactionRecords.push({ messageId: record.id, userId: uid, emoji });
        }
      }
      readCandidates.push(record);
    }

    for (const record of pendingReplies) {
      const target = migratedMessages.get(record.replyToLegacy);
      if (!target) continue;
      await query(client, 'update public.messages set reply_to_id = $1 where id = $2', [target.id, record.id]);
    }

    for (const reaction of reactionRecords) {
      const result = await query(client, `
        insert into public.message_reactions (message_id, user_id, emoji)
        values ($1,$2,$3)
        on conflict (message_id, user_id, emoji) do nothing
      `, [reaction.messageId, reaction.userId, reaction.emoji]);
      report.reactions += result.rowCount ?? 1;
    }

    // ---- polls ----
    for (const poll of pollRecords) {
      await query(client, `
        insert into public.polls (message_id, question, anonymous, created_by, created_at)
        values ($1,$2,$3,$4,$5)
        on conflict (message_id) do update set
          question = excluded.question,
          anonymous = excluded.anonymous,
          created_by = excluded.created_by,
          created_at = excluded.created_at
      `, [poll.messageId, poll.question, poll.anonymous, poll.createdBy, poll.createdAt]);
      report.polls++;
      const optionIds = [];
      for (let index = 0; index < poll.options.length; index++) {
        const optionId = deterministicUuid(`poll-option:${poll.messageId}:${index}`);
        optionIds.push(optionId);
        await query(client, `
          insert into public.poll_options (id, poll_id, option_index, text)
          values ($1,$2,$3,$4)
          on conflict (poll_id, option_index) do update set text = excluded.text
        `, [optionId, poll.messageId, index, poll.options[index]]);
      }
      for (const [optionKey, voters] of Object.entries(poll.votes)) {
        const optionIndex = Number(optionKey);
        if (!Number.isInteger(optionIndex) || optionIndex < 0 || optionIndex >= optionIds.length) continue;
        for (const voter of Array.isArray(voters) ? voters : []) {
          const userId = String(voter);
          const known = importedUserIds.has(userId);
          if (poll.anonymous) {
            const voterKey = deterministicUuidV3(`convert-anon-poll:${poll.messageId}:${userId}`);
            const result = await query(client, `
              insert into public.poll_votes (poll_id, user_id, voter_key, option_id)
              values ($1, null, $2, $3)
              on conflict (poll_id, voter_key) do nothing
            `, [poll.messageId, voterKey, optionIds[optionIndex]]);
            report.pollVotes += result.rowCount ?? 0;
          } else if (known) {
            const result = await query(client, `
              insert into public.poll_votes (poll_id, user_id, voter_key, option_id)
              values ($1,$2,$2,$3)
              on conflict (poll_id, voter_key) do nothing
            `, [poll.messageId, userId, optionIds[optionIndex]]);
            report.pollVotes += result.rowCount ?? 0;
          }
        }
      }
    }

    // ---- reads ----
    for (const conv of conversations.values()) {
      const records = (byConversation.get(conv.id) ?? []).slice().sort((a, b) => dateMs(a.createdAt) - dateMs(b.createdAt));
      if (!records.length) continue;
      for (const [userId, member] of conv.members.entries()) {
        if (!importedUserIds.has(userId)) continue;
        let readAt = member.lastReadAt;
        if (!readAt && conv.unreadCount?.[userId] === 0) {
          readAt = records[records.length - 1].createdAt;
        }
        if (!readAt) continue;
        let lastReadRecord = null;
        for (const record of records) {
          if (dateMs(record.createdAt) <= dateMs(readAt)) {
            lastReadRecord = record;
            const result = await query(client, `
              insert into public.message_reads (message_id, user_id, read_at)
              values ($1,$2,$3)
              on conflict (message_id, user_id) do nothing
            `, [record.id, userId, readAt]);
            report.reads += result.rowCount ?? 0;
          }
        }
        await query(client, `
          update public.conversation_members
          set last_read_at = $1, last_read_message_id = $2
          where conversation_id = $3 and user_id = $4
        `, [readAt, lastReadRecord?.id ?? null, conv.id, userId]);
      }
    }

    // ---- friendships ----
    const acceptedPairs = new Map();
    const pairKey = (a, b) => [a, b].sort().join(':');
    for (const { user } of sortedUsers) {
      const from = String(user.id);
      if (!importedUserIds.has(from)) continue;
      for (const friend of asArray(user.friends)) {
        const to = String(friend);
        if (to === from || !importedUserIds.has(to)) continue;
        const other = knownUsers.get(to);
        if (!other || !asArray(other.friends).map(String).includes(from)) continue;
        acceptedPairs.set(pairKey(from, to), [from, to].sort());
      }
    }
    for (const pair of acceptedPairs.values()) {
      await upsertFriendship(client, pair[0], pair[1], 'accepted', now(), now());
      report.friendshipsAccepted++;
    }

    const pendingRequests = [];
    for (const { key, request } of data.friendRequests) {
      const parts = key.split(':');
      const from = String(request.fromUserId ?? parts[1] ?? '');
      const to = String(request.toUserId ?? parts[2] ?? '');
      if (!importedUserIds.has(from) || !importedUserIds.has(to) || from === to) continue;
      if (request.status && request.status !== 'pending') continue;
      pendingRequests.push({ from, to, createdAt: validDate(request.created_at, now()) });
    }
    const pendingDirections = new Set(pendingRequests.map((request) => `${request.from}:${request.to}`));
    const handledPending = new Set();
    for (const request of pendingRequests) {
      const keyBoth = pairKey(request.from, request.to);
      if (handledPending.has(keyBoth)) continue;
      const reverse = pendingDirections.has(`${request.to}:${request.from}`);
      if (reverse) {
        handledPending.add(keyBoth);
        if (acceptedPairs.has(keyBoth)) continue;
        const [a, b] = [request.from, request.to].sort();
        await upsertFriendship(client, a, b, 'accepted', request.createdAt, now());
        report.friendshipsAccepted++;
      } else {
        await upsertFriendship(client, request.from, request.to, 'pending', request.createdAt, request.createdAt);
        report.friendRequestsPending++;
      }
    }

    // ---- blocks ----
    for (const { user } of sortedUsers) {
      const blocker = String(user.id);
      if (!importedUserIds.has(blocker)) continue;
      for (const blocked of asArray(user.blocked_users)) {
        const target = String(blocked);
        if (target === blocker || !importedUserIds.has(target)) continue;
        await query(client, `
          insert into public.blocked_users (blocker_id, blocked_id) values ($1,$2)
          on conflict (blocker_id, blocked_id) do nothing
        `, [blocker, target]);
        report.blockedUsers++;
      }
    }

    // ---- notifications ----
    const notificationsByUser = new Map();
    for (const { key, notification } of data.notifications) {
      if (notification.deleted) continue;
      const userId = String(notification.userId ?? notification.user_id ?? '');
      if (!importedUserIds.has(userId)) continue;
      const legacyId = String(notification.id ?? key);
      const id = uuidOrDerived(legacyId, `notification:${legacyId}`);
      const actionData = asObject(notification.actionData) ?? {};
      const legacyRoomId = notification.roomId ?? notification.room_id ?? notification.dm_id ?? actionData.roomId ?? actionData.dmId;
      const conversationId = legacyRoomId ? resolveConversation(legacyRoomId) : null;
      if (legacyRoomId) actionData.legacyRoomId = String(legacyRoomId);
      const legacyMessageId = notification.messageId ?? notification.message_id ?? actionData.messageId;
      const messageId = legacyMessageId && migratedMessages.has(String(legacyMessageId))
        ? migratedMessages.get(String(legacyMessageId)).id
        : null;
      const actorId = notification.fromUserId && importedUserIds.has(String(notification.fromUserId))
        ? String(notification.fromUserId)
        : null;
      const createdAt = validDate(notification.createdAt ?? notification.created_at, now());
      const readAt = notification.read
        ? validDate(notification.readAt ?? notification.read_at, createdAt)
        : validDate(notification.readAt ?? notification.read_at, null);
      const item = {
        id,
        userId,
        type: String(notification.type ?? 'system'),
        actorId,
        conversationId,
        messageId,
        content: textOrNull(notification.content),
        actionData,
        readAt,
        createdAt,
      };
      if (!notificationsByUser.has(userId)) notificationsByUser.set(userId, []);
      notificationsByUser.get(userId).push(item);
    }
    for (const items of notificationsByUser.values()) {
      items.sort((a, b) => dateMs(b.createdAt) - dateMs(a.createdAt));
      for (const item of items.slice(0, 100).reverse()) {
        await insertNotification(client, item);
        report.notifications++;
      }
    }

    // ---- achievements ----
    for (const { key, data: legacyData } of data.achievements) {
      const userId = String(legacyData.userId ?? key.slice('achievements:'.length));
      if (!importedUserIds.has(userId)) continue;
      const items = asObject(legacyData.achievements) ?? {};
      for (const [achievementId, raw] of Object.entries(items)) {
        if (allowedAchievements && !allowedAchievements.has(achievementId)) {
          report.achievementsSkipped++;
          report.warnings.push({ type: 'unknown_achievement', userId, achievementId });
          continue;
        }
        const item = asObject(raw) ?? {};
        const progress = Math.max(0, Math.trunc(Number(item.progress ?? 0)) || 0);
        const unlockedAt = item.isUnlocked ? validDate(item.unlockedAt ?? item.unlocked_at ?? legacyData.lastUpdated, now()) : null;
        await query(client, `
          insert into public.user_achievements (user_id, achievement_id, progress, unlocked_at)
          values ($1,$2,$3,$4)
          on conflict (user_id, achievement_id) do update set
            progress = excluded.progress,
            unlocked_at = excluded.unlocked_at
        `, [userId, achievementId, progress, unlockedAt]);
        report.achievements++;
      }
    }

    // ---- activity streaks ----
    for (const { key, data: streak } of data.streaks) {
      const userId = String(streak.userId ?? key.slice('activity_streak:'.length));
      if (!importedUserIds.has(userId)) continue;
      const current = Math.max(0, Math.trunc(Number(streak.currentStreak ?? 0)) || 0);
      const longest = Math.max(current, Math.trunc(Number(streak.longestStreak ?? 0)) || 0);
      const rawDate = streak.lastActivityDate ?? streak.last_activity_date ?? null;
      const lastDate = validDate(rawDate, null)?.slice(0, 10) ?? null;
      await query(client, `
        insert into public.user_activity_streaks (user_id, current_streak, longest_streak, last_activity_date)
        values ($1,$2,$3,$4)
        on conflict (user_id) do update set
          current_streak = excluded.current_streak,
          longest_streak = excluded.longest_streak,
          last_activity_date = excluded.last_activity_date
      `, [userId, current, longest, lastDate]);
      report.streaks++;
    }

    if (dryRun) {
      await query(client, 'rollback');
      log('ETL dry-run completed; transaction rolled back.');
    } else {
      await query(client, 'commit');
      log('ETL committed.');
    }
    return report;
  } catch (error) {
    try { await query(client, 'rollback'); } catch { /* ignore rollback errors */ }
    throw error;
  }
}

// ---------------------------------------------------------------------------
// Optional media migration (Supabase Storage REST API)
// ---------------------------------------------------------------------------

function joinUrl(base, path) {
  return `${String(base).replace(/\/+$/, '')}/${String(path).replace(/^\/+/, '')}`;
}

async function listStorageObjects({ baseUrl, key, bucket, fetchImpl = fetch }) {
  const result = [];
  const walk = async (prefix) => {
    let offset = 0;
    while (true) {
      const response = await fetchImpl(joinUrl(baseUrl, `/storage/v1/object/list/${encodeURIComponent(bucket)}`), {
        method: 'POST',
        headers: { authorization: `Bearer ${key}`, apikey: key, 'content-type': 'application/json' },
        body: JSON.stringify({ prefix, limit: 1000, offset, sortBy: { column: 'name', order: 'asc' } }),
      });
      if (!response.ok) throw new Error(`Storage list failed (${response.status}): ${await response.text()}`);
      const items = await response.json();
      if (!Array.isArray(items) || items.length === 0) break;
      for (const item of items) {
        if (!item || typeof item.name !== 'string') continue;
        const full = prefix ? `${prefix}/${item.name}` : item.name;
        // Folders have no id/metadata; recurse into them.
        if (!item.id && !item.metadata) await walk(full);
        else result.push({ path: full, mimetype: item.metadata?.mimetype || 'application/octet-stream' });
      }
      if (items.length < 1000) break;
      offset += items.length;
    }
  };
  await walk('');
  return result;
}

export async function copyLegacyMedia(options = {}) {
  const env = options.env ?? process.env;
  const legacyUrl = env.LEGACY_SUPABASE_URL;
  const legacyKey = env.LEGACY_SERVICE_ROLE_KEY;
  const targetUrl = env.TARGET_SUPABASE_URL;
  const targetKey = env.TARGET_SERVICE_ROLE_KEY;
  if (!legacyUrl || !legacyKey || !targetUrl || !targetKey) return { copied: [], failed: [], skipped: true };
  const oldBucket = env.LEGACY_STORAGE_BUCKET || LEGACY_BUCKET;
  const newBucket = env.TARGET_STORAGE_BUCKET || TARGET_BUCKET;
  const fetchImpl = options.fetchImpl ?? fetch;
  const log = options.log ?? (() => {});
  const copied = [];
  const failed = [];

  const objects = await listStorageObjects({ baseUrl: legacyUrl, key: legacyKey, bucket: oldBucket, fetchImpl });
  for (const object of objects) {
    try {
      const encodedPath = object.path.split('/').map((part) => encodeURIComponent(part)).join('/');
      const download = await fetchImpl(joinUrl(legacyUrl, `/storage/v1/object/${encodeURIComponent(oldBucket)}/${encodedPath}`), {
        headers: { authorization: `Bearer ${legacyKey}`, apikey: legacyKey },
      });
      if (!download.ok) throw new Error(`download HTTP ${download.status}`);
      const bytes = Buffer.from(await download.arrayBuffer());
      const upload = await fetchImpl(joinUrl(targetUrl, `/storage/v1/object/${encodeURIComponent(newBucket)}/${encodedPath}`), {
        method: 'POST',
        headers: {
          authorization: `Bearer ${targetKey}`,
          apikey: targetKey,
          'content-type': object.mimetype,
          'x-upsert': 'true',
        },
        body: bytes,
      });
      if (!upload.ok) throw new Error(`upload HTTP ${upload.status}: ${await upload.text()}`);
      const sign = await fetchImpl(joinUrl(targetUrl, `/storage/v1/object/sign/${encodeURIComponent(newBucket)}/${encodedPath}`), {
        method: 'POST',
        headers: { authorization: `Bearer ${targetKey}`, apikey: targetKey, 'content-type': 'application/json' },
        body: JSON.stringify({ expiresIn: 31536000 }),
      });
      if (!sign.ok) throw new Error(`sign HTTP ${sign.status}: ${await sign.text()}`);
      const signed = await sign.json();
      const signedPath = signed.signedURL || signed.signedUrl;
      if (!signedPath) throw new Error('sign response has no signedURL');
      const newUrl = signedPath.startsWith('http') ? signedPath : `${String(targetUrl).replace(/\/+$/, '')}/storage/v1${signedPath.startsWith('/') ? '' : '/'}${signedPath}`;
      copied.push({ path: object.path, oldBucket, newUrl });
      log(`media copied: ${object.path}`);
    } catch (error) {
      failed.push({ path: object.path, error: error?.message || String(error) });
      log(`media failed: ${object.path}: ${error?.message || error}`);
    }
  }
  return { copied, failed, skipped: false };
}

function parseArgs(argv) {
  const args = { dryRun: false, help: false, skipMedia: false };
  for (const arg of argv) {
    if (arg === '--dry-run') args.dryRun = true;
    else if (arg === '--skip-media') args.skipMedia = true;
    else if (arg === '--help' || arg === '-h') args.help = true;
    else throw new Error(`Unknown argument: ${arg}`);
  }
  return args;
}

function printHelp() {
  console.log(`Usage: node scripts/migrate-legacy.mjs [--dry-run] [--skip-media]

Environment:
  DATABASE_URL                 PostgreSQL connection string (or standard PGHOST/PGUSER/PGPASSWORD/PGDATABASE)
  LEGACY_SUPABASE_URL          legacy Supabase URL for media copy (optional)
  LEGACY_SERVICE_ROLE_KEY      legacy service role key for media copy (optional)
  TARGET_SUPABASE_URL          target Supabase URL for media copy (optional)
  TARGET_SERVICE_ROLE_KEY      target service role key for media copy (optional)
  LEGACY_STORAGE_BUCKET        default: ${LEGACY_BUCKET}
  TARGET_STORAGE_BUCKET        default: ${TARGET_BUCKET}`);
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  if (args.help) { printHelp(); return; }
  const client = new pg.Client(process.env.DATABASE_URL ? { connectionString: process.env.DATABASE_URL } : undefined);
  await client.connect();
  try {
    let media = [];
    let mediaReport = { copied: [], failed: [], skipped: true };
    if (!args.dryRun && !args.skipMedia) {
      mediaReport = await copyLegacyMedia({ log: (message) => console.log(message) });
      media = mediaReport.copied;
    } else if (args.dryRun) {
      console.log('Dry run: media copy is skipped.');
    }
    const report = await runMigration(client, {
      dryRun: args.dryRun,
      media,
      log: (message) => console.log(message),
    });
    report.mediaCopied = mediaReport.copied.length;
    report.mediaFailed = mediaReport.failed.length;
    if (mediaReport.failed.length) {
      report.warnings.push({ type: 'media_failed', items: mediaReport.failed });
    }
    console.log(JSON.stringify(report, null, 2));
  } finally {
    await client.end();
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  main().catch((error) => {
    console.error(`Migration failed: ${error?.stack || error}`);
    process.exitCode = 1;
  });
}
