// Convert 2.0 Web API adapter.
import { fixMediaUrl, setMediaGatewayContext } from './urlFix';
import { sha256 as fallbackSha256 } from '@noble/hashes/sha2.js';
// The React UI keeps using the familiar roomsAPI/dmAPI/messagesAPI interfaces below,
// while every request goes to the unified Kotlin backend (/api/v1).

const env = import.meta.env as unknown as {
  VITE_API_URL?: string;
  VITE_SUPABASE_URL?: string;
  DEV?: boolean;
  PROD?: boolean;
};

export const API_ORIGIN = (
  env.VITE_API_URL ||
  env.VITE_SUPABASE_URL ||
  (env.DEV ? 'http://localhost:8080' : '')
).replace(/\/+$/, '');

// The default build-time origin. At runtime the mesh connection manager may switch the active
// gateway; all REST calls then go to the verified selected server instead of a hardcoded URL.
let runtimeApiOrigin = API_ORIGIN;
let runtimeGatewayHomeId: string | null = null;
let runtimeHomeOrigin: string | null = null;

function syncMediaGatewayContext(): void {
  setMediaGatewayContext(runtimeGatewayHomeId ? {
    apiOrigin: runtimeApiOrigin,
    homeId: runtimeGatewayHomeId,
    homeOrigin: runtimeHomeOrigin,
  } : null);
}

export function getApiOrigin(): string {
  return runtimeApiOrigin;
}

export function setRuntimeApiOrigin(origin: string | null | undefined): void {
  runtimeApiOrigin = (origin || API_ORIGIN).replace(/\/+$/, '');
  syncMediaGatewayContext();
}

/** Gateway-proxy mode: when the selected node is not the account's home server. */
export function setRuntimeGatewayHomeId(homeServerId: string | null | undefined): void {
  runtimeGatewayHomeId = homeServerId?.trim() || null;
  syncMediaGatewayContext();
}

/** Verified directory base URL of the account's home node (used to rewrite old media links). */
export function setRuntimeHomeOrigin(origin: string | null | undefined): void {
  runtimeHomeOrigin = origin?.trim().replace(/\/+$/, '') || null;
  syncMediaGatewayContext();
}

export function getHomeServerId(): string | null {
  return authStorage.get('home_server_id');
}

/** WebSocket URL for live realtime events (reuses gateway-proxy mode when active). */
export function getRealtimeWsUrl(): string | null {
  if (!authStorage.get('access_token')) return null;
  const base = apiBase().replace(/^http:/, 'ws:').replace(/^https:/, 'wss:');
  return `${base}/ws`;
}

type MeshFailureHandler = () => Promise<boolean> | boolean;
let meshFailureHandler: MeshFailureHandler | null = null;
let meshFailureInFlight: Promise<boolean> | null = null;
let lastMeshFailureAt = 0;

/** Registers the mesh runtime callback used to reroute API traffic after a home/gateway loss. */
export function setMeshFailureHandler(handler: MeshFailureHandler | null): void {
  meshFailureHandler = handler;
  lastMeshFailureAt = 0;
}

/** Runs one throttled failover attempt; concurrent callers share it. True when traffic was rerouted. */
export async function requestMeshFailover(): Promise<boolean> {
  if (!meshFailureHandler) return false;
  if (meshFailureInFlight) return meshFailureInFlight;
  const now = Date.now();
  if (now - lastMeshFailureAt < 1_500) return false;
  lastMeshFailureAt = now;
  const attempt = Promise.resolve()
    .then(() => meshFailureHandler!())
    .then((value) => Boolean(value))
    .catch(() => false)
    .finally(() => {
      if (meshFailureInFlight === attempt) meshFailureInFlight = null;
    });
  meshFailureInFlight = attempt;
  return attempt;
}

function rememberHomeServer(homeServerId: unknown): void {
  if (typeof homeServerId === 'string' && homeServerId.trim()) authStorage.set('home_server_id', homeServerId.trim());
}

/** Rewrites the home server's LiveKit URL to the regional gateway media relay path. */
export function resolveLivekitUrl(url: string): string {
  if (!url || !runtimeGatewayHomeId) return url;
  const wsOrigin = runtimeApiOrigin.replace(/^http:/, 'ws:').replace(/^https:/, 'wss:').replace(/\/+$/, '');
  if (!wsOrigin) return url;
  return `${wsOrigin}/api/v1/gateway/${encodeURIComponent(runtimeGatewayHomeId)}/livekit`;
}

function apiBase(): string {
  const gateway = runtimeGatewayHomeId ? `/gateway/${encodeURIComponent(runtimeGatewayHomeId)}` : '';
  return `${runtimeApiOrigin}/api/v1${gateway}`;
}

export interface User {
  id: string;
  email: string;
  username: string;
  display_name?: string;
  role: 'admin' | 'moderator' | 'vip' | 'user';
  avatar_url?: string;
  avatar?: string;
  status: 'online' | 'offline';
  last_activity?: string;
  created_at: string;
  banned?: boolean;
  ban_until?: string;
  muted?: boolean;
  mute_until?: string;
  muted_until?: string;
  friends?: string[];
  blocked_users?: string[];
  public_key?: string;
  gender?: string;
  age?: number;
  interests?: string;
  privacySettings?: {
    showGender?: boolean;
    showAge?: boolean;
    showInterests?: boolean;
  };
  privacy_last_seen?: string;
  privacy_profile?: string;
  status_text?: string;
  privacy_read_receipts?: boolean;
  settings?: Record<string, any>;
  last_seen_at?: string;
  home_server_id?: string;
  server_name?: string;
  address?: string;
  remote?: boolean;
  is_bot?: boolean;
}

export interface RoomFeatures {
  assistant: boolean;
  games: boolean;
  pets: boolean;
  birthdays: boolean;
  captcha: boolean;
  horoscope: boolean;
  secretSanta: boolean;
}

export const DEFAULT_ROOM_FEATURES: RoomFeatures = {
  assistant: true,
  games: true,
  pets: false,
  birthdays: true,
  captcha: false,
  horoscope: true,
  secretSanta: false,
};

export interface Room {
  id: string;
  name: string;
  type: 'public' | 'private' | 'dm';
  created_by: string;
  created_at: string;
  members: string[];
  pinned_message_id?: string;
  pinned_message_ids?: string[];
  is_favorites?: boolean;
  dm_participants?: string[];
  unread_mentions?: Record<string, number>;
  unread_reactions?: Record<string, number>;
  unread_count?: Record<string, number>;
  last_message?: {
    id?: string;
    content: string;
    sender_id?: string;
    sender_username: string;
    created_at: string;
    type?: string;
  };
  last_activity?: string;
  last_read?: Record<string, string>;
  joined?: boolean;
  deleted?: boolean;
  description?: string;
  member_roles?: Record<string, string>;
  avatar_url?: string;
  is_pinned?: boolean;
  is_archived?: boolean;
  is_muted?: boolean;
  pinned_at?: string;
  archived_at?: string;
  draft?: string;
  other_user_id?: string;
  other_user_online?: boolean;
  other_user_last_seen?: string;
  other_user_status?: string;
  other_user?: User;
  federated?: boolean;
  features?: RoomFeatures;
  members_info?: Array<{
    user_id: string;
    username: string;
    display_name?: string;
    avatar_url?: string;
    role: string;
    is_online?: boolean;
  }>;
}

export interface Message {
  id: string;
  room_id: string;
  sender_id: string;
  sender_username: string;
  sender_display_name?: string;
  sender_avatar?: string;
  sender_nickname_color?: string;
  sender_avatar_frame?: string;
  content: string;
  type: 'text' | 'audio' | 'video' | 'video_note' | 'poll' | 'voice' | 'image' | 'file';
  reply_to?: string;
  created_at: string;
  updated_at?: string;
  reactions?: Record<string, string[]>;
  forwarded?: boolean;
  mentions?: string[];
  edited?: boolean;
  edited_at?: string;
  deleted?: boolean;
  read_by?: string[];
  reply_preview?: string;
  forwarded_from?: string;
  forwarded_from_username?: string;
  forwarded_from_display_name?: string;
  attachments?: Array<{
    id: string;
    file_name: string;
    content_type: string;
    size_bytes: number;
    url?: string;
  }>;
}

interface LegacyPoll {
  id: string;
  message_id: string;
  question: string;
  options: string[];
  votes: Record<string, string[]>;
  anonymous: boolean;
  created_by: string;
  created_at: string;
}

function legacyUser(raw: any): User {
  if (!raw) return raw;
  const settings = raw.settings || {};
  const privacy = settings.privacySettings || {
    showGender: (raw.privacyProfile ?? 'everyone') === 'everyone',
    showAge: (raw.privacyProfile ?? 'everyone') === 'everyone',
    showInterests: (raw.privacyProfile ?? 'everyone') === 'everyone',
  };
  const now = Date.now();
  const banUntil = raw.bannedUntil ?? raw.ban_until;
  const muteUntil = raw.mutedUntil ?? raw.mute_until;
  return {
    id: raw.id,
    email: raw.email || '',
    username: raw.username,
    display_name: raw.displayName ?? raw.display_name ?? raw.username,
    role: raw.role || 'user',
    avatar_url: fixMediaUrl(raw.avatarUrl ?? raw.avatar_url ?? raw.avatar) || undefined,
    avatar: fixMediaUrl(raw.avatarUrl ?? raw.avatar ?? raw.avatar_url) || undefined,
    status: raw.status || 'offline',
    last_activity: raw.lastSeenAt ?? raw.last_activity,
    created_at: raw.createdAt ?? raw.created_at ?? new Date().toISOString(),
    banned: Boolean(banUntil && new Date(banUntil).getTime() > now),
    ban_until: banUntil,
    muted: Boolean(muteUntil && new Date(muteUntil).getTime() > now),
    mute_until: muteUntil,
    muted_until: muteUntil,
    friends: raw.friendIds ?? raw.friends ?? [],
    blocked_users: raw.blockedUserIds ?? raw.blocked_users ?? [],
    public_key: raw.publicKey ?? raw.public_key,
    gender: settings.gender ?? raw.gender,
    age: settings.age ?? raw.age,
    interests: settings.interests ?? raw.interests,
    privacySettings: privacy,
    privacy_last_seen: raw.privacyLastSeen,
    privacy_profile: raw.privacyProfile,
    status_text: raw.statusText ?? raw.status_text,
    privacy_read_receipts: raw.privacyReadReceipts ?? raw.privacy_read_receipts,
    settings: settings,
    last_seen_at: raw.lastSeenAt ?? raw.last_seen_at,
    home_server_id: raw.homeServerId ?? raw.home_server_id,
    server_name: raw.serverName ?? raw.server_name,
    address: raw.address,
    remote: Boolean(raw.remote ?? raw.remote === 'true'),
    is_bot: Boolean(raw.isBot ?? raw.is_bot ?? settings.isBot),
  };
}

function legacyMessage(raw: any, fallbackRoomId?: string): Message {
  if (!raw) return raw;
  const attachments = raw.attachments || [];
  const first = attachments[0];
  let content: string = fixMediaUrl(raw.content ?? '');
  if (!content && first?.url) content = fixMediaUrl(first.url);
  let type: Message['type'] = 'text';
  if (raw.type === 'poll') type = 'poll';
  else if (raw.type === 'voice' || (raw.type === 'audio' && (first?.fileName?.startsWith('voice') || first?.fileName?.startsWith('audio')))) type = 'voice';
  else if (raw.type === 'audio' || first?.contentType?.startsWith('audio/')) type = (first?.fileName?.startsWith('voice') ? 'voice' : 'audio') as Message['type'];
  else if (raw.type === 'video_note') type = 'video_note';
  else if (raw.type === 'video' || first?.contentType?.startsWith('video/')) type = 'video';
  else if (raw.type === 'file') type = 'file';
  else if (raw.type === 'image' || first?.contentType?.startsWith('image/')) type = 'image';
  return {
    id: raw.id,
    room_id: raw.conversationId ?? raw.room_id ?? fallbackRoomId ?? '',
    sender_id: raw.senderId ?? raw.sender_id ?? '',
    sender_username: raw.senderUsername ?? raw.sender_username ?? 'unknown',
    sender_display_name: raw.senderDisplayName ?? raw.sender_display_name,
    sender_avatar: fixMediaUrl(raw.senderAvatarUrl ?? raw.sender_avatar ?? raw.sender_avatar_url) || undefined,
    sender_nickname_color: raw.senderNicknameColor ?? raw.sender_nickname_color,
    sender_avatar_frame: raw.senderAvatarFrame ?? raw.sender_avatar_frame,
    content,
    type,
    reply_to: raw.replyToId ?? raw.reply_to,
    created_at: raw.createdAt ?? raw.created_at ?? new Date().toISOString(),
    updated_at: raw.updatedAt ?? raw.updated_at,
    reactions: raw.reactions || {},
    forwarded: raw.forwarded ?? Boolean(raw.forwardedFromId),
    mentions: raw.mentions || [],
    edited: raw.editedAt != null || raw.edited === true,
    edited_at: raw.editedAt ?? raw.edited_at,
    deleted: raw.deleted === true,
    read_by: raw.readBy || [],
    reply_preview: raw.replyToPreview ?? undefined,
    forwarded_from: raw.forwardedFromId ?? undefined,
    forwarded_from_username: raw.forwardedFromUsername ?? raw.forwarded_from_username ?? undefined,
    forwarded_from_display_name: raw.forwardedFromDisplayName ?? raw.forwarded_from_display_name ?? undefined,
    attachments: (raw.attachments || []).map((a: any) => ({
      id: a.id,
      file_name: a.fileName,
      content_type: a.contentType,
      size_bytes: a.sizeBytes,
      url: fixMediaUrl(a.url),
    })),
  };
}

function roomType(raw: any): Room['type'] {
  if (raw.type === 'direct') return 'dm';
  if (raw.type === 'public') return 'public';
  return 'private';
}

function legacyRoom(raw: any, myId: string): Room {
  const members: string[] = raw.memberIds ?? raw.members ?? [];
  const last = raw.lastMessage ?? raw.last_message;
  return {
    id: raw.id,
    name: (raw.name || (raw.type === 'direct' ? 'Личный чат' : 'Чат')).replace(/^⭐\s*/, ''),
    type: roomType(raw),
    created_by: raw.createdBy ?? raw.created_by ?? '',
    created_at: raw.createdAt ?? raw.created_at ?? new Date().toISOString(),
    members,
    pinned_message_id: raw.pinnedMessageId ?? raw.pinned_message_id,
    pinned_message_ids: raw.pinnedMessageIds ?? raw.pinned_message_ids ?? (raw.pinnedMessageId ? [raw.pinnedMessageId] : []),
    is_favorites: Boolean(raw.isFavorites ?? raw.is_favorites),
    dm_participants: raw.type === 'direct' ? members : undefined,
    unread_mentions: raw.mentionsCount ? { [myId]: raw.mentionsCount } : {},
    unread_reactions: {},
    unread_count: raw.unreadCount ? { [myId]: raw.unreadCount } : {},
    last_message: last
      ? {
          id: last.id,
          content: last.deleted ? '' : (last.content || ''),
          sender_id: last.senderId,
          sender_username: last.senderUsername || 'unknown',
          created_at: last.createdAt,
          type: last.type,
        }
      : undefined,
    last_activity: raw.lastMessageAt ?? raw.last_message_at ?? raw.updatedAt ?? raw.updated_at,
    last_read: raw.lastReadAt ? { [myId]: raw.lastReadAt } : {},
    joined: raw.joined !== false,
    description: raw.description,
    member_roles: raw.members
      ? Object.fromEntries(raw.members.map((m: any) => [m.userId, m.role]))
      : undefined,
    avatar_url: fixMediaUrl(raw.avatarUrl) || undefined,
    is_pinned: Boolean(raw.isPinned),
    is_archived: Boolean(raw.isArchived),
    is_muted: Boolean(raw.isMuted),
    pinned_at: raw.pinnedAt ?? undefined,
    archived_at: raw.archivedAt ?? undefined,
    draft: raw.draft ?? undefined,
    other_user_id: raw.otherUser?.id,
    other_user: raw.otherUser ? legacyUser(raw.otherUser) : undefined,
    federated: Boolean(raw.federated),
    other_user_online: raw.otherUser?.status === 'online' || raw.otherUser?.lastSeenAt
      ? new Date(raw.otherUser?.lastSeenAt ?? 0).getTime() > Date.now() - 3 * 60 * 1000
      : undefined,
    other_user_last_seen: raw.otherUser?.lastSeenAt ?? undefined,
    other_user_status: raw.otherUser?.statusText ?? undefined,
    features: { ...DEFAULT_ROOM_FEATURES, ...(raw.features || {}) },
    members_info: raw.members
      ? raw.members.map((m: any) => ({
          user_id: m.userId,
          username: m.username,
          display_name: m.displayName,
          avatar_url: fixMediaUrl(m.avatarUrl) || undefined,
          role: m.role,
          is_online: m.isOnline,
        }))
      : undefined,
  };
}

function legacyDM(raw: any, myId: string): DirectMessage {
  const members: string[] = raw.memberIds ?? raw.members?.map((m: any) => m.userId) ?? [];
  const other = members.find((id) => id !== myId) || '';
  const participants: [string, string] = myId ? [myId, other] : [members[0] || '', members[1] || ''];
  const last = raw.lastMessage;
  return {
    id: raw.id,
    participants,
    created_at: raw.createdAt ?? new Date().toISOString(),
    last_message: last
      ? {
          content: last.deleted ? '' : (last.content || last.attachments?.[0]?.url || ''),
          sender_id: last.senderId || '',
          sender_username: last.senderUsername || 'unknown',
          created_at: last.createdAt,
        }
      : undefined,
    last_activity: raw.lastMessageAt ?? raw.updatedAt,
    unread_count: raw.unreadCount ? { [myId]: raw.unreadCount } : {},
    last_read: raw.lastReadAt ? { [myId]: raw.lastReadAt } : {},
  };
}

function mapPoll(raw: any, myId: string | null): LegacyPoll {
  const votes: Record<string, string[]> = {};
  for (const opt of raw.options || []) {
    const idx = String(opt.index);
    if (raw.anonymous) {
      const synthetic = Array.from({ length: opt.votes || 0 }, (_, i) => `anon-${opt.id}-${i}`);
      if (opt.votedByMe && myId) {
        if (synthetic.length > 0) synthetic[0] = myId;
        else synthetic.push(myId);
      }
      votes[idx] = synthetic;
    } else {
      votes[idx] = opt.voters?.length ? opt.voters : Array.from({ length: opt.votes || 0 }, (_, i) => `voter-${opt.id}-${i}`);
    }
  }
  return {
    id: raw.messageId ?? raw.id,
    message_id: raw.messageId ?? raw.message_id,
    question: raw.question,
    options: (raw.options || []).slice().sort((a: any, b: any) => a.index - b.index).map((o: any) => o.text),
    votes,
    anonymous: Boolean(raw.anonymous),
    created_by: raw.createdBy ?? raw.created_by ?? '',
    created_at: raw.createdAt ?? new Date().toISOString(),
  };
}

function parseLegacyPollContent(content: string): { question: string; options: string[]; anonymous: boolean } {
  try {
    const parsed = JSON.parse(content);
    if (parsed && typeof parsed.question === 'string' && Array.isArray(parsed.options)) {
      return { question: parsed.question, options: parsed.options.map(String), anonymous: Boolean(parsed.anonymous) };
    }
  } catch {
    // human-readable legacy poll format
  }
  const lines = content.split('\n').map((l) => l.trim()).filter(Boolean);
  const first = lines[0] || '';
  const anonymous = /🔒|анонимн/i.test(first);
  const question = first.replace(/^📊\s*/, '').replace(/\s*🔒.*$/, '').trim() || 'Опрос';
  const options = lines
    .slice(1)
    .map((line) => line.match(/^\d+\.\s*(.+)$/)?.[1]?.trim())
    .filter((v): v is string => Boolean(v));
  return { question, options, anonymous };
}

function uuid(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') return crypto.randomUUID();
  return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => {
    const r = (Math.random() * 16) | 0;
    const v = c === 'x' ? r : (r & 0x3) | 0x8;
    return v.toString(16);
  });
}

/**
 * Session token storage with "Remember me" support.
 * When the user unticks "Запомнить меня" (convert-remember = '0') tokens live in sessionStorage
 * and disappear when the tab is closed; otherwise they persist in localStorage.
 */
export const authStorage = {
  isRemembered(): boolean {
    try { return localStorage.getItem('convert-remember') !== '0'; } catch { return true; }
  },
  setRemembered(remember: boolean) {
    try {
      localStorage.setItem('convert-remember', remember ? '1' : '0');
      const target = remember ? localStorage : sessionStorage;
      const other = remember ? sessionStorage : localStorage;
      ['access_token', 'refresh_token', 'user', 'home_server_id'].forEach((key) => {
        const value = other.getItem(key) ?? target.getItem(key);
        other.removeItem(key);
        if (value !== null) target.setItem(key, value);
      });
    } catch { /* storage can be unavailable in private mode */ }
  },
  get(key: string): string | null {
    try {
      const store = this.isRemembered() || typeof sessionStorage === 'undefined' ? localStorage : sessionStorage;
      return store.getItem(key);
    } catch { return null; }
  },
  set(key: string, value: string) {
    try {
      const store = this.isRemembered() || typeof sessionStorage === 'undefined' ? localStorage : sessionStorage;
      store.setItem(key, value);
    } catch { /* ignore */ }
  },
  remove(key: string) {
    try { localStorage.removeItem(key); } catch { /* ignore */ }
    try { if (typeof sessionStorage !== 'undefined') sessionStorage.removeItem(key); } catch { /* ignore */ }
  },
  clearSession() {
    ['access_token', 'refresh_token', 'user', 'home_server_id'].forEach((key) => this.remove(key));
  },
};

function clearStaleGatewayHome(): void {
  runtimeGatewayHomeId = null;
  authStorage.remove('home_server_id');
}

let refreshPromise: Promise<boolean> | null = null;

async function refreshAccessToken(): Promise<boolean> {
  if (refreshPromise) return refreshPromise;
  refreshPromise = (async () => {
    const refreshToken = authStorage.get('refresh_token');
    if (!refreshToken) return false;
    try {
      const postRefresh = () => fetch(`${apiBase()}/auth/refresh`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ refreshToken, refresh_token: refreshToken }),
      });
      let response = await postRefresh();
      if (response.status === 404 && runtimeGatewayHomeId) {
        clearStaleGatewayHome();
        response = await postRefresh();
      }
      if (!response.ok) return false;
      const data = await response.json();
      if (!data.accessToken) return false;
      authStorage.set('access_token', data.accessToken);
      if (data.refreshToken) authStorage.set('refresh_token', data.refreshToken);
      rememberHomeServer(data.homeServerId);
      return true;
    } catch {
      return false;
    }
  })();
  try {
    return await refreshPromise;
  } finally {
    refreshPromise = null;
  }
}

function networkError(error: unknown): Error {
  const message = error instanceof Error ? error.message : String(error);
  return new Error(`Сервер недоступен. Проверьте подключение к интернету и повторите попытку. ${message}`.trim());
}

export async function request(path: string, options: RequestInit = {}, retryOn401 = true): Promise<any> {
  const token = authStorage.get('access_token');
  const isForm = typeof FormData !== 'undefined' && options.body instanceof FormData;
  const headers: Record<string, string> = {
    ...(isForm ? {} : { 'Content-Type': 'application/json' }),
    ...((options.headers as Record<string, string>) || {}),
  };
  if (token) headers['Authorization'] = `Bearer ${token}`;
  let response!: Response;
  const doFetch = async () => {
    const controller = new AbortController();
    const timeout = setTimeout(() => controller.abort(), 45000);
    try {
      return await fetch(`${apiBase()}${path}`, { ...options, headers, signal: controller.signal });
    } finally {
      clearTimeout(timeout);
    }
  };
  let failoverTried = false;
  const retryAfterFailover = async (): Promise<Response | null> => {
    if (failoverTried) return null;
    failoverTried = true;
    const switched = await requestMeshFailover();
    if (!switched) return null;
    try {
      return await doFetch();
    } catch {
      return null;
    }
  };
  try {
    const viaGateway = Boolean(runtimeGatewayHomeId);
    response = await doFetch();
    if (response.status === 404 && viaGateway) {
      // Stale home-server id from an older server identity: retry directly; /auth/me refreshes it.
      clearStaleGatewayHome();
      response = await doFetch();
    }
    if (response.status === 502 || response.status === 503 || response.status === 504) {
      // The selected gateway could not reach the home node (for example during promotion):
      // reroute through another verified gateway and repeat the same request once.
      const retried = await retryAfterFailover();
      if (retried) response = retried;
    }
  } catch (error) {
    const retried = await retryAfterFailover();
    if (retried) response = retried;
    else throw networkError(error);
  }

  if (response.status === 401 && retryOn401 && !path.startsWith('/auth/login') && !path.startsWith('/auth/register') && !path.startsWith('/auth/refresh')) {
    if (await refreshAccessToken()) return request(path, options, false);
  }

  if (!response.ok) {
    let payload: any = null;
    const contentType = response.headers.get('content-type') || '';
    if (contentType.includes('application/json')) payload = await response.json().catch(() => null);
    else {
      const text = await response.text().catch(() => '');
      payload = { error: text && text.length < 300 ? text : null };
    }
    const friendly = response.status === 429
      ? 'Слишком много запросов. Подождите несколько секунд и повторите.'
      : response.status >= 500
        ? 'Сервер временно недоступен. Попробуйте ещё раз чуть позже.'
        : null;
    const err: any = new Error(friendly || payload?.error || `Ошибка сервера (${response.status})`);
    err.status = response.status;
    err.code = payload?.code;
    throw err;
  }
  if (response.status === 204) return null;
  const text = await response.text();
  return text ? JSON.parse(text) : null;
}

function jsonBody(value: unknown): RequestInit {
  return { method: 'POST', body: JSON.stringify(value) };
}

// fetchAPI is kept for achievements and legacy utility calls used by existing components.
export async function fetchAPI(endpoint: string, options: RequestInit = {}): Promise<any> {
  const method = (options.method || 'GET').toUpperCase();
  const body = options.body && typeof options.body === 'string' ? JSON.parse(options.body) : undefined;
  const achievement = endpoint.match(/^\/achievements\/([^/]+)(?:\/(progress|unlock|stats|activity))?$/);
  if (achievement) {
    const action = achievement[2];
    if (action === 'progress') return request('/achievements/progress', jsonBody({ achievementId: body?.achievementId, increment: body?.increment ?? 1 }));
    if (action === 'unlock') return request('/achievements/unlock', jsonBody({ achievementId: body?.achievementId }));
    if (action === 'stats') return request('/achievements/stats');
    if (action === 'activity') return request('/achievements/activity', { method: 'POST' });
    return request(`/achievements/users/${encodeURIComponent(achievement[1])}`);
  }
  if (endpoint === '/heartbeat') return request('/auth/activity', { method: 'POST' });
  return request(endpoint, options);
}

async function solveRegistrationChallenge(challenge: string, difficulty: number): Promise<string> {
  if (!challenge || difficulty <= 0) return '0';
  const requiredBytes = Math.floor(difficulty / 2);
  const halfNibble = difficulty % 2 === 1;
  const enc = new TextEncoder();
  const limit = 50_000_000;
  for (let nonce = 0; nonce < limit; nonce++) {
    const data = enc.encode(`${challenge}:${nonce}`);
    const digest = globalThis.crypto?.subtle
      ? new Uint8Array(await crypto.subtle.digest('SHA-256', data))
      : fallbackSha256(data);
    let ok = true;
    for (let i = 0; i < requiredBytes; i++) {
      if (digest[i] !== 0) { ok = false; break; }
    }
    if (ok && halfNibble && ((digest[requiredBytes] >> 4) & 0x0f) !== 0) ok = false;
    if (ok) return String(nonce);
  }
  throw new Error('Не удалось пройти проверку регистрации. Попробуйте ещё раз.');
}

// Auth APIs
export const authAPI = {
  signup: async (email: string, password: string, username: string, displayName?: string) => {
    // Anti-bot proof of work: solve the server-issued single-use challenge before registering.
    const issued: any = await request('/auth/register/challenge', jsonBody({}), false);
    const nonce = await solveRegistrationChallenge(issued?.challenge || '', Number(issued?.difficulty || 0));
    const data: any = await request('/auth/register', jsonBody({
      email, password, username,
      displayName: displayName?.trim() || undefined,
      challenge: issued?.challenge,
      nonce,
    }), false);
    rememberHomeServer(data.homeServerId);
    return {
      user: legacyUser(data.user),
      access_token: data.accessToken,
      refresh_token: data.refreshToken,
      home_server_id: data.homeServerId,
      email_confirmation_required: Boolean(data.emailConfirmationRequired),
      error: undefined as string | undefined,
    };
  },

  signin: async (identifier: string, password: string, totpCode?: string) => {
    // The backend accepts an email or a username in `identifier`; `email` is kept for older clients.
    const data: any = await request('/auth/login', jsonBody({ identifier, email: identifier, password, totpCode: totpCode?.trim() || undefined }), false);
    rememberHomeServer(data.homeServerId);
    return { user: legacyUser(data.user), access_token: data.accessToken, refresh_token: data.refreshToken, home_server_id: data.homeServerId };
  },

  qrStart: async () => {
    const data: any = await request('/auth/qr/start', jsonBody({}), false);
    return {
      id: String(data.id || ''),
      secret: String(data.secret || ''),
      payload: String(data.payload || ''),
      expiresIn: Number(data.expiresIn || 0),
      qrPngBase64: String(data.qrPngBase64 || ''),
    };
  },

  qrPoll: async (id: string, secret: string) => {
    const data: any = await request(`/auth/qr/${encodeURIComponent(id)}?secret=${encodeURIComponent(secret)}`, {}, false);
    if (data?.accessToken && data?.user) {
      rememberHomeServer(data.homeServerId);
      return {
        approved: true as const,
        user: legacyUser(data.user),
        access_token: data.accessToken as string,
        refresh_token: data.refreshToken as string | null,
        home_server_id: data.homeServerId as string | undefined,
      };
    }
    return { approved: false as const, status: String(data?.status || 'pending') };
  },

  qrApprove: (id: string, secret: string) => request('/auth/qr/approve', jsonBody({ id, secret })),

  totpStatus: async (): Promise<boolean> => {
    const data: any = await request('/auth/totp/status');
    return Boolean(data?.enabled);
  },
  totpSetup: async () => {
    const data: any = await request('/auth/totp/setup', jsonBody({}));
    return { secret: String(data?.secret || ''), otpauthUri: String(data?.otpauthUri || ''), qrPngBase64: String(data?.qrPngBase64 || '') };
  },
  totpConfirm: (code: string) => request('/auth/totp/confirm', jsonBody({ code })),
  totpDisable: (code: string) => request('/auth/totp/disable', jsonBody({ code })),

  checkUsername: async (username: string): Promise<{ available: boolean; valid: boolean }> => {
    const data: any = await request(`/auth/check-username?username=${encodeURIComponent(username)}`, {}, false);
    return { available: Boolean(data.available), valid: Boolean(data.valid) };
  },

  getMe: async () => {
    const data: any = await request('/auth/me');
    rememberHomeServer(data.homeServerId);
    return { user: legacyUser(data.user), home_server_id: data.homeServerId };
  },

  signout: async () => {
    try {
      return await request('/auth/logout', { method: 'POST' });
    } catch {
      return { success: true };
    }
  },

  updateLastActivity: () => request('/auth/activity', { method: 'POST' }),

  refreshToken: async (refresh_token: string) => {
    const data: any = await request('/auth/refresh', jsonBody({ refreshToken: refresh_token, refresh_token }), false);
    rememberHomeServer(data.homeServerId);
    return { access_token: data.accessToken, refresh_token: data.refreshToken, home_server_id: data.homeServerId };
  },

  recover: (email: string) => request('/auth/recover', jsonBody({ email }), false),

  resetPassword: (accessToken: string, newPassword: string) =>
    request('/auth/reset-password', jsonBody({ accessToken, newPassword }), false),
};

// Users APIs
export const usersAPI = {
  search: async (query: string, localOnly: boolean = false) => {
    const data: any = await request(`/users/search?q=${encodeURIComponent(query)}${localOnly ? '&localOnly=true' : ''}`);
    return { users: (data.users || []).map(legacyUser) };
  },

  getById: async (userId: string) => {
    const data: any = await request(`/users/${encodeURIComponent(userId)}`);
    return { user: legacyUser(data.user) };
  },

  updateRole: async (userId: string, role: User['role']) => {
    const data: any = await request(`/admin/users/${encodeURIComponent(userId)}/role`, { method: 'PATCH', body: JSON.stringify({ role }) });
    return { user: legacyUser(data.user) };
  },

  ban: async (userId: string, hours?: number) => {
    const data: any = await request(`/admin/users/${encodeURIComponent(userId)}/ban`, jsonBody({ hours: hours ?? null }));
    return { user: legacyUser(data.user) };
  },

  unban: async (userId: string) => {
    const data: any = await request(`/admin/users/${encodeURIComponent(userId)}/unban`, { method: 'POST' });
    return { user: legacyUser(data.user) };
  },

  mute: async (userId: string, hours?: number) => {
    const data: any = await request(`/admin/users/${encodeURIComponent(userId)}/mute`, jsonBody({ hours: hours ?? 24 }));
    return { user: legacyUser(data.user) };
  },

  unmute: async (userId: string) => {
    const data: any = await request(`/admin/users/${encodeURIComponent(userId)}/unmute`, { method: 'POST' });
    return { user: legacyUser(data.user) };
  },

  addFriend: (userId: string) => request(`/friends/requests/${encodeURIComponent(userId)}`, { method: 'POST' }),

  removeFriend: (userId: string) => request(`/users/friends/${encodeURIComponent(userId)}`, { method: 'DELETE' }),

  getFriends: async () => {
    const data: any = await request('/users/friends');
    return { friends: (data.friends || []).map(legacyUser) };
  },

  getFriendRequests: async () => {
    const data: any = await request('/friends/requests');
    return { requests: (data.requests || []).map((u: any) => ({ ...legacyUser(u), requestKey: `${u.id}:${JSON.parse(authStorage.get('user') || 'null')?.id || ''}` })) as Array<User & { requestKey: string }> };
  },

  sendFriendRequest: (userId: string, address?: string) => request(`/friends/requests/${encodeURIComponent(userId)}`, jsonBody({ address: address || undefined })),

  checkFriendRequest: async (userId: string) => {
    const me = JSON.parse(authStorage.get('user') || 'null');
    const data: any = await request('/friends/requests');
    const pending = (data.requests || []).some((u: any) => u.id === userId);
    return { pending, requestKey: pending ? `${userId}:${me?.id || ''}` : null };
  },

  acceptFriendRequest: (requestKey: string) => {
    const requester = requestKey.split(':')[0];
    return request(`/friends/requests/${encodeURIComponent(requester)}/accept`, { method: 'POST' });
  },

  rejectFriendRequest: (requestKey: string) => {
    const requester = requestKey.split(':')[0];
    return request(`/friends/requests/${encodeURIComponent(requester)}/reject`, { method: 'POST' });
  },

  changePassword: (oldPassword: string, newPassword: string) =>
    request('/auth/change-password', jsonBody({ currentPassword: oldPassword, newPassword })),

  changeEmail: async (newEmail: string, password: string) => {
    const data: any = await request('/auth/change-email', jsonBody({ newEmail, password }));
    return { user: legacyUser(data.user) };
  },

  updateProfile: async (updates: {
    display_name?: string;
    gender?: string;
    age?: number;
    interests?: string;
    privacySettings?: any;
  }) => {
    const payload: any = { displayName: updates.display_name };
    const settings: any = {};
    if (updates.gender !== undefined) settings.gender = updates.gender;
    if (updates.age !== undefined) settings.age = updates.age;
    if (updates.interests !== undefined) settings.interests = updates.interests;
    if (updates.privacySettings !== undefined) settings.privacySettings = updates.privacySettings;
    if (Object.keys(settings).length > 0) payload.settings = settings;
    const data: any = await request('/users/me', { method: 'PATCH', body: JSON.stringify(payload) });
    return { user: legacyUser(data.user) };
  },

  /** Merges nickname colour and avatar frame into profile settings without touching other keys. */
  updateAppearance: async (updates: { nicknameColor?: string | null; avatarFrame?: string | null }) => {
    const me = JSON.parse(authStorage.get('user') || 'null');
    const settings: Record<string, any> = { ...(me?.settings || {}) };
    if (updates.nicknameColor !== undefined) {
      if (updates.nicknameColor) settings.nicknameColor = updates.nicknameColor; else delete settings.nicknameColor;
    }
    if (updates.avatarFrame !== undefined) {
      if (updates.avatarFrame && updates.avatarFrame !== 'none') settings.avatarFrame = updates.avatarFrame; else delete settings.avatarFrame;
    }
    const data: any = await request('/users/me', { method: 'PATCH', body: JSON.stringify({ settings }) });
    return { user: legacyUser(data.user) };
  },

  uploadAvatar: async (file: File): Promise<{ user: User; avatarUrl: string }> => {
    const formData = new FormData();
    formData.append('file', file);
    const data: any = await request('/users/me/avatar', { method: 'POST', body: formData });
    return { user: legacyUser(data.user), avatarUrl: fixMediaUrl(data.avatarUrl) };
  },

  deleteUser: (userId: string) => request(`/admin/users/${encodeURIComponent(userId)}`, { method: 'DELETE' }),

  blockUser: (userId: string) => request(`/users/${encodeURIComponent(userId)}/block`, { method: 'POST' }),

  unblockUser: (userId: string) => request(`/users/${encodeURIComponent(userId)}/block`, { method: 'DELETE' }),

  getDevices: async () => {
    const data: any = await request('/devices');
    return {
      devices: (data.devices || []) as Array<{
        id: string; platform: string; deviceName?: string; hasPushToken: boolean; lastSeenAt: string; createdAt: string;
      }>,
    };
  },

  removeDevice: (deviceId: string) => request(`/devices/${encodeURIComponent(deviceId)}`, { method: 'DELETE' }),

  registerDevice: (platform: 'android' | 'windows' | 'web' | 'unknown', deviceName?: string, pushToken?: string) =>
    request('/devices', jsonBody({ platform, deviceName, pushToken })),

  // Legacy E2EE endpoints are not part of the new architecture (documented in SECURITY.md).
  updatePublicKey: async (_publicKey: string) => ({ success: true }),
  getRoomKey: async (_roomId: string) => ({ data: null }),
  saveRoomKeys: async (_roomId: string, _encryptedKeys: { [userId: string]: string }) => ({ success: true }),
};

// Calls API (LiveKit signaling)
export interface BackendCallParticipant {
  userId: string;
  username: string;
  displayName?: string;
  avatarUrl?: string;
  state: 'invited' | 'joined' | 'declined' | 'left' | 'missed' | string;
}

export interface BackendCall {
  id: string;
  conversationId: string;
  conversationName?: string;
  startedBy: string;
  startedByName?: string;
  kind: 'audio' | 'video';
  status: 'ringing' | 'active' | 'ended' | string;
  startedAt: string;
  answeredAt?: string;
  endedAt?: string;
  endedReason?: string;
  durationSeconds?: number;
  participants: BackendCallParticipant[];
  livekitUrl?: string;
}

export interface BackendCallToken {
  callId: string;
  token: string;
  livekitUrl: string;
  roomName: string;
  expiresInSeconds: number;
}

function rewriteCallToken(token: BackendCallToken): BackendCallToken {
  return { ...token, livekitUrl: resolveLivekitUrl(token.livekitUrl) };
}
function rewriteCall(call: BackendCall): BackendCall {
  return call.livekitUrl ? { ...call, livekitUrl: resolveLivekitUrl(call.livekitUrl) } : call;
}
function rewriteCallStart(result: { call: BackendCall; token: BackendCallToken }) {
  return { call: rewriteCall(result.call), token: rewriteCallToken(result.token) };
}

export const callsAPI = {
  start: async (conversationId: string, kind: 'audio' | 'video') =>
    rewriteCallStart(await request(`/conversations/${encodeURIComponent(conversationId)}/calls`, jsonBody({ kind }))),
  incoming: async () => {
    const data = (await request('/calls/incoming')) as { calls: BackendCall[] };
    return { calls: (data.calls || []).map(rewriteCall) };
  },
  history: async () => {
    const data = (await request('/calls/history')) as { calls: BackendCall[] };
    return { calls: (data.calls || []).map(rewriteCall) };
  },
  get: async (callId: string) => {
    const data: any = await request(`/calls/${encodeURIComponent(callId)}`);
    return rewriteCall(data.call || data);
  },
  accept: async (callId: string) =>
    rewriteCallStart(await request(`/calls/${encodeURIComponent(callId)}/accept`, { method: 'POST' })),
  decline: (callId: string) => request(`/calls/${encodeURIComponent(callId)}/decline`, { method: 'POST' }),
  end: (callId: string) => request(`/calls/${encodeURIComponent(callId)}/end`, { method: 'POST' }),
  leave: (callId: string) => request(`/calls/${encodeURIComponent(callId)}/leave`, { method: 'POST' }),
  token: async (callId: string) => rewriteCallToken(await request(`/calls/${encodeURIComponent(callId)}/token`, { method: 'POST' })),
  putE2ee: (callId: string, envelopes: any[]) =>
    request(`/calls/${encodeURIComponent(callId)}/e2ee`, { method: 'PUT', body: JSON.stringify({ envelopes }) }),
  getE2ee: (callId: string) =>
    request(`/calls/${encodeURIComponent(callId)}/e2ee`, { method: 'POST' }) as Promise<{ callId: string; envelopes: any[] }>,
};

// Admin APIs
export const adminAPI = {
  clearData: () => request('/admin/maintenance/clear-messages', jsonBody({ confirm: true })),
  meshStatus: () => request('/admin/mesh'),
  meshSync: () => request('/admin/mesh/sync', { method: 'POST', body: '{}' }),
  listUsers: async () => {
    const data: any = await request('/admin/users');
    return { users: (data.users || []).map(legacyUser) };
  },
};

// Rooms APIs
export const roomsAPI = {
  create: async (name: string, type: 'public' | 'private') => {
    const data: any = await request('/conversations', jsonBody({ type: type === 'public' ? 'public' : 'group', name }));
    const me = JSON.parse(authStorage.get('user') || 'null')?.id || '';
    const room = legacyRoom(data.conversation, me);
    return { ...room, room, roomId: room.id } as any;
  },

  getAll: async () => {
    const me = JSON.parse(authStorage.get('user') || 'null')?.id || '';
    const data: any = await request('/conversations');
    return { rooms: (data.conversations || []).map((c: any) => legacyRoom(c, me)) };
  },

  join: async (roomId: string) => {
    const me = JSON.parse(authStorage.get('user') || 'null')?.id || '';
    const data: any = await request(`/conversations/${encodeURIComponent(roomId)}/join`, { method: 'POST' });
    const room = legacyRoom(data.conversation, me);
    return { ...room, room, success: true } as any;
  },

  leave: (roomId: string) => request(`/conversations/${encodeURIComponent(roomId)}/leave`, { method: 'POST' }),

  invite: (roomId: string, userId: string, address?: string) =>
    request(`/conversations/${encodeURIComponent(roomId)}/members`, jsonBody({ userIds: [userId], addresses: address ? [address] : [] })),

  pinMessage: async (roomId: string, messageId: string) => {
    const me = JSON.parse(authStorage.get('user') || 'null')?.id || '';
    const data: any = await request(`/conversations/${encodeURIComponent(roomId)}/pin`, jsonBody({ messageId }));
    return { room: legacyRoom(data.conversation, me), success: true };
  },

  unpinMessage: async (roomId: string, messageId?: string) => {
    const me = JSON.parse(authStorage.get('user') || 'null')?.id || '';
    const data: any = await request(`/conversations/${encodeURIComponent(roomId)}/pin${messageId ? `/${encodeURIComponent(messageId)}` : ''}`, { method: 'DELETE' });
    return { room: legacyRoom(data.conversation, me), success: true };
  },

  createFederated: async (address: string) => {
    const data: any = await request('/conversations/federated', jsonBody({ address }));
    const me = JSON.parse(authStorage.get('user') || 'null')?.id || '';
    const room = legacyRoom(data.conversation, me);
    return { ...room, room, roomId: room.id } as any;
  },

  createFederatedGroup: async (name: string, memberIds: string[], memberAddresses: string[], description?: string) => {
    const data: any = await request('/conversations/federated', jsonBody({ type: 'group', name, memberIds, memberAddresses, description }));
    const me = JSON.parse(authStorage.get('user') || 'null')?.id || '';
    const room = legacyRoom(data.conversation, me);
    return { ...room, room, roomId: room.id } as any;
  },

  getOrCreateDM: async (userId: string) => {
    const me = JSON.parse(authStorage.get('user') || 'null')?.id || '';
    const data: any = await request('/conversations', jsonBody({ type: 'direct', memberId: userId }));
    return { room: legacyRoom(data.conversation, me) };
  },

  markAsRead: (roomId: string, _clearMentions?: boolean, _clearReactions?: boolean) =>
    request(`/conversations/${encodeURIComponent(roomId)}/read`, jsonBody({})),

  delete: (roomId: string) => request(`/conversations/${encodeURIComponent(roomId)}`, { method: 'DELETE' }),

  cleanupAzkaban: async () => ({ success: true }),

  getOrCreateFavorites: async () => {
    const me = JSON.parse(authStorage.get('user') || 'null')?.id || '';
    const data: any = await request('/conversations/favorites', { method: 'POST' });
    const room = legacyRoom(data.conversation, me);
    return { ...room, room } as any;
  },

  update: async (roomId: string, updates: { name?: string; description?: string }) => {
    const me = JSON.parse(authStorage.get('user') || 'null')?.id || '';
    const data: any = await request(`/conversations/${encodeURIComponent(roomId)}`, { method: 'PATCH', body: JSON.stringify(updates) });
    return { room: legacyRoom(data.conversation, me) };
  },

  removeMember: (roomId: string, userId: string) =>
    request(`/conversations/${encodeURIComponent(roomId)}/members/${encodeURIComponent(userId)}`, { method: 'DELETE' }),

  changeMemberRole: (roomId: string, userId: string, role: string) =>
    request(`/conversations/${encodeURIComponent(roomId)}/members/${encodeURIComponent(userId)}`, { method: 'PATCH', body: JSON.stringify({ role }) }),

  updateFeatures: async (roomId: string, patch: Partial<RoomFeatures>) => {
    const me = JSON.parse(authStorage.get('user') || 'null')?.id || '';
    const data: any = await request(`/conversations/${encodeURIComponent(roomId)}/features`, {
      method: 'PATCH',
      body: JSON.stringify(patch),
    });
    return { room: legacyRoom(data.conversation, me) };
  },

  mute: (roomId: string, muted: boolean) =>
    request(`/conversations/${encodeURIComponent(roomId)}/mute`, jsonBody({ muted })),

  clearHistory: (roomId: string) =>
    request(`/conversations/${encodeURIComponent(roomId)}/messages`, { method: 'DELETE' }),

  setPreferences: async (
    roomId: string,
    prefs: { pinned?: boolean; archived?: boolean; draft?: string },
  ) => {
    const me = JSON.parse(authStorage.get('user') || 'null')?.id || '';
    const data: any = await request(`/conversations/${encodeURIComponent(roomId)}/preferences`, {
      method: 'PATCH',
      body: JSON.stringify(prefs),
    });
    return { room: legacyRoom(data.conversation, me) };
  },

  createGroup: async (name: string, memberIds: string[], description?: string) => {
    const me = JSON.parse(authStorage.get('user') || 'null')?.id || '';
    const data: any = await request('/conversations', jsonBody({ type: 'group', name, memberIds, description }));
    return { room: legacyRoom(data.conversation, me) };
  },

  updateMe: async (updates: {
    displayName?: string;
    statusText?: string;
    avatarUrl?: string;
    privacyLastSeen?: 'everyone' | 'contacts' | 'nobody';
    privacyReadReceipts?: boolean;
    privacyProfile?: 'everyone' | 'contacts' | 'nobody';
    settings?: Record<string, unknown>;
  }) => {
    const data: any = await request('/users/me', { method: 'PATCH', body: JSON.stringify(updates) });
    return { user: legacyUser(data.user) };
  },
};

async function sendNewMessage(roomId: string, content: string, type: Message['type'], replyTo?: string, metadata?: Record<string, unknown>) {
  if (type === 'poll') {
    const poll = parseLegacyPollContent(content);
    if (poll.options.length < 2) throw new Error('Опрос должен содержать минимум два варианта');
    const data: any = await request(`/conversations/${encodeURIComponent(roomId)}/polls`, jsonBody(poll));
    return { message: legacyMessage(data, roomId) };
  }
  const data: any = await request(`/conversations/${encodeURIComponent(roomId)}/messages`, jsonBody({
    clientId: uuid(),
    content,
    type,
    replyToId: replyTo || null,
    ...(metadata ? { metadata } : {}),
  }));
  return { message: legacyMessage(data, roomId) };
}

// Messages APIs
export const messagesAPI = {
  send: (roomId: string, content: string, type: Message['type'] = 'text', replyTo?: string, metadata?: Record<string, unknown>) =>
    sendNewMessage(roomId, content, type, replyTo, metadata),

  get: async (roomId: string, limit: number = 100, before?: string | null) => {
    const beforeQuery = before ? `&before=${encodeURIComponent(before)}` : '';
    const data: any = await request(`/conversations/${encodeURIComponent(roomId)}/messages?limit=${Math.min(Math.max(limit, 1), 100)}${beforeQuery}`);
    return { messages: (data.messages || []).map((m: any) => legacyMessage(m, roomId)), hasMore: Boolean(data.hasMore), nextBefore: data.nextBefore };
  },

  edit: async (messageId: string, content: string) => {
    const data: any = await request(`/messages/${encodeURIComponent(messageId)}`, { method: 'PATCH', body: JSON.stringify({ content }) });
    return { message: legacyMessage(data) };
  },

  delete: (messageId: string) => request(`/messages/${encodeURIComponent(messageId)}`, { method: 'DELETE' }),

  addReaction: (messageId: string, emoji: string) =>
    request(`/messages/${encodeURIComponent(messageId)}/reactions`, jsonBody({ emoji })),

  removeReaction: (messageId: string, emoji: string) =>
    request(`/messages/${encodeURIComponent(messageId)}/reactions/${encodeURIComponent(emoji)}`, { method: 'DELETE' }),

  search: async (roomId: string, query: string) => {
    const data: any = await request(`/conversations/${encodeURIComponent(roomId)}/messages/search?q=${encodeURIComponent(query)}`);
    return { messages: (data.messages || []).map((m: any) => legacyMessage(m, roomId)) };
  },

  forward: async (messageId: string, conversationIds: string[]) => {
    const data: any = await request(`/messages/${encodeURIComponent(messageId)}/forward`, jsonBody({ conversationIds }));
    return { messages: (data.messages || []).map((m: any) => legacyMessage(m)) };
  },
};

// Polls APIs
export const pollsAPI = {
  create: async (roomId: string, question: string, options: string[], anonymous: boolean = false) => {
    const data: any = await request(`/conversations/${encodeURIComponent(roomId)}/polls`, jsonBody({ question, options, anonymous }));
    const me = JSON.parse(authStorage.get('user') || 'null')?.id || null;
    return { message: legacyMessage(data, roomId), poll: data.poll ? mapPoll(data.poll, me) : null };
  },

  get: async (pollId: string) => {
    const me = JSON.parse(authStorage.get('user') || 'null')?.id || null;
    const data: any = await request(`/polls/${encodeURIComponent(pollId)}`);
    return { poll: mapPoll(data.poll, me) };
  },

  vote: async (pollId: string, optionIndex: number) => {
    const me = JSON.parse(authStorage.get('user') || 'null')?.id || null;
    const data: any = await request(`/polls/${encodeURIComponent(pollId)}/vote`, jsonBody({ optionIndex }));
    return { poll: mapPoll(data.poll, me) };
  },
};

export interface Notification {
  id: string;
  userId?: string;
  type: 'friend_request' | 'friend_accepted' | 'mention' | 'reaction' | 'room_invite' | 'incoming_call' | string;
  fromUserId?: string;
  fromUsername?: string;
  roomId?: string;
  roomName?: string;
  messageId?: string;
  content?: string;
  read: boolean;
  createdAt: string;
  actionData?: any;
}

export const notificationsAPI = {
  getAll: async () => {
    const data: any = await request('/notifications');
    const me = JSON.parse(authStorage.get('user') || 'null')?.id || '';
    const notifications: Notification[] = (data.notifications || []).map((n: any) => ({
      id: n.id,
      userId: me,
      type: n.type,
      fromUserId: n.actorId,
      fromUsername: n.actorDisplayName || n.actorUsername || 'Пользователь',
      roomId: n.conversationId,
      roomName: n.conversationName || 'Чат',
      messageId: n.messageId,
      content: n.content,
      read: Boolean(n.read),
      createdAt: n.createdAt,
      actionData: n.actionData,
    }));
    return { notifications, unread: data.unread ?? notifications.filter((n) => !n.read).length };
  },

  markAsRead: (notificationId: string) => request(`/notifications/${encodeURIComponent(notificationId)}/read`, { method: 'POST' }),

  markAllAsRead: () => request('/notifications/read-all', { method: 'POST' }),

  delete: (notificationId: string) => request(`/notifications/${encodeURIComponent(notificationId)}`, { method: 'DELETE' }),
};

export const botAPI = {
  profile: () => request('/bot/profile'),
  updateProfile: (patch: { birthday?: string; birthdayGreetings?: boolean }) =>
    request('/bot/profile', { method: 'PATCH', body: JSON.stringify(patch) }),
  horoscope: (sign?: string) => request(`/bot/horoscope${sign ? `?sign=${encodeURIComponent(sign)}` : ''}`),
  pet: () => request('/bot/pet'),
  adoptPet: (species: string, name: string) =>
    request('/bot/pet/adopt', { method: 'POST', body: JSON.stringify({ species, name }) }),
  petAction: (action: string) =>
    request('/bot/pet/action', { method: 'POST', body: JSON.stringify({ action }) }),
  renamePet: (name: string) =>
    request('/bot/pet/rename', { method: 'POST', body: JSON.stringify({ name }) }),
  userPet: (userId: string) => request(`/users/${encodeURIComponent(userId)}/pet`),
  battlePet: (target: string) =>
    request('/bot/pet/battle', { method: 'POST', body: JSON.stringify({ target }) }),
  rankedPetBattle: () =>
    request('/bot/pet/ranked', { method: 'POST' }),
  petLeaderboard: () => request('/bot/pet/leaderboard'),
  postPet: (roomId: string) =>
    request(`/conversations/${encodeURIComponent(roomId)}/bot/pet`, { method: 'POST' }),
  postPetRating: (roomId: string) =>
    request(`/conversations/${encodeURIComponent(roomId)}/bot/pet/rating`, { method: 'POST' }),
  petRoomBattle: (roomId: string, target = '') =>
    request(`/conversations/${encodeURIComponent(roomId)}/bot/pet/battle`, { method: 'POST', body: JSON.stringify({ target }) }),
  captchaStatus: (roomId: string) => request(`/conversations/${encodeURIComponent(roomId)}/captcha`),
  solveCaptcha: (roomId: string, answer: string) =>
    request(`/conversations/${encodeURIComponent(roomId)}/captcha`, { method: 'POST', body: JSON.stringify({ answer }) }),
  postHoroscope: (roomId: string) =>
    request(`/conversations/${encodeURIComponent(roomId)}/bot/horoscope`, { method: 'POST' }),
  gameState: (roomId: string) => request(`/conversations/${encodeURIComponent(roomId)}/bot/game`),
  startGame: (roomId: string, kind: string, difficulty?: string) =>
    request(`/conversations/${encodeURIComponent(roomId)}/bot/game/start`, { method: 'POST', body: JSON.stringify({ kind, difficulty }) }),
  gameAction: (roomId: string, action: string, text = '') =>
    request(`/conversations/${encodeURIComponent(roomId)}/bot/game/action`, { method: 'POST', body: JSON.stringify({ action, text }) }),
  santaState: (roomId: string) => request(`/conversations/${encodeURIComponent(roomId)}/bot/santa`),
  santaAction: (roomId: string, action: string, wish?: string) =>
    request(`/conversations/${encodeURIComponent(roomId)}/bot/santa`, { method: 'POST', body: JSON.stringify({ action, wish }) }),
};

export const storageAPI = {
  uploadFile: async (
    file: File,
    onProgress?: (percent: number) => void,
    signal?: AbortSignal,
  ): Promise<{ url: string; path: string; id?: string; attachmentId?: string }> => {
    const formData = new FormData();
    formData.append('file', file);
    const uploadOnce = (): Promise<any> => new Promise((resolve, reject) => {
      if (signal?.aborted) {
        const cancelled: any = new Error('Загрузка отменена');
        cancelled.name = 'AbortError';
        reject(cancelled);
        return;
      }
      const xhr = new XMLHttpRequest();
      xhr.open('POST', `${apiBase()}/files`);
      xhr.timeout = 120_000;
      const token = authStorage.get('access_token');
      if (token) xhr.setRequestHeader('Authorization', `Bearer ${token}`);
      const onAbort = () => xhr.abort();
      signal?.addEventListener('abort', onAbort, { once: true });
      const cleanup = () => signal?.removeEventListener('abort', onAbort);
      xhr.upload.onprogress = (event) => {
        if (event.lengthComputable && event.total > 0) {
          onProgress?.(Math.max(0, Math.min(100, Math.round((event.loaded / event.total) * 100))));
        }
      };
      xhr.onload = () => {
        cleanup();
        let payload: any = null;
        try { payload = xhr.responseText ? JSON.parse(xhr.responseText) : null; } catch { /* ignore */ }
        if (xhr.status >= 200 && xhr.status < 300) {
          onProgress?.(100);
          resolve(payload);
        } else {
          const payloadError = payload?.error;
          const message = typeof payloadError === 'string' ? payloadError : payloadError?.message;
          const err: any = new Error(
            xhr.status === 413 ? 'Файл слишком большой'
              : xhr.status >= 500 ? 'Сервер временно недоступен. Попробуйте ещё раз чуть позже.'
                : message || `Ошибка загрузки файла (${xhr.status})`,
          );
          err.status = xhr.status;
          err.code = payload?.code;
          reject(err);
        }
      };
      xhr.onerror = () => { cleanup(); reject(new Error('Сервер недоступен. Проверьте подключение к интернету и повторите попытку.')); };
      xhr.ontimeout = () => { cleanup(); reject(new Error('Загрузка заняла слишком много времени. Попробуйте ещё раз.')); };
      xhr.onabort = () => {
        cleanup();
        const cancelled: any = new Error('Загрузка отменена');
        cancelled.name = 'AbortError';
        reject(cancelled);
      };
      xhr.send(formData);
    });

    let data: any;
    try {
      data = await uploadOnce();
    } catch (error: any) {
      if (error?.name === 'AbortError' || signal?.aborted) throw error;
      if (error?.status === 401 && await refreshAccessToken()) {
        data = await uploadOnce();
      } else if (error?.status && error.status >= 500 && await requestMeshFailover()) {
        data = await uploadOnce();
      } else {
        throw error;
      }
    }
    return { url: fixMediaUrl(data.url), path: data.path, id: data.id, attachmentId: data.id };
  },
};

// Direct Messages APIs (backed by conversations of type "direct")
export interface DirectMessage {
  id: string;
  participants: [string, string];
  created_at: string;
  last_message?: {
    id?: string;
    content: string;
    sender_id: string;
    sender_username: string;
    created_at: string;
    type?: string;
  };
  last_activity?: string;
  unread_count?: Record<string, number>;
  last_read?: Record<string, string>;
}

export const dmAPI = {
  create: async (userId: string) => {
    const me = JSON.parse(authStorage.get('user') || 'null')?.id || '';
    const data: any = await request('/conversations', jsonBody({ type: 'direct', memberId: userId }));
    const dm = legacyDM(data.conversation, me);
    return { ...dm, dm } as any;
  },

  getAll: async () => {
    const me = JSON.parse(authStorage.get('user') || 'null')?.id || '';
    const data: any = await request('/conversations?type=direct');
    return { dms: (data.conversations || []).map((c: any) => legacyDM(c, me)) };
  },

  sendMessage: (dmId: string, content: string, type: Message['type'] = 'text', replyTo?: string) =>
    sendNewMessage(dmId, content, type, replyTo),

  getMessages: async (dmId: string, limit: number = 100) => {
    const data: any = await request(`/conversations/${encodeURIComponent(dmId)}/messages?limit=${Math.min(Math.max(limit, 1), 100)}`);
    return { messages: (data.messages || []).map((m: any) => legacyMessage(m, dmId)) };
  },

  markAsRead: (dmId: string) => request(`/conversations/${encodeURIComponent(dmId)}/read`, jsonBody({})),

  delete: (dmId: string) => request(`/conversations/${encodeURIComponent(dmId)}`, { method: 'DELETE' }),
};
