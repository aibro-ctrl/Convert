import React, { useEffect, useMemo, useRef, useState } from 'react';
import { Room, User, dmAPI, roomsAPI, usersAPI, messagesAPI } from '../../utils/api';
import { useAuth } from '../../contexts/AuthContext';
import { useUiPreferences } from '../../contexts/UiPreferencesContext';
import { toast } from '../ui/sonner';
import { CvAvatar, CvMenu, MenuItem, formatListTime, highlightParts } from './ui';
import { IconArchive, IconBellOff, IconCheckCheck, IconInbox, IconStar, IconMessageSquare, IconSearch } from '../ui/cv-icons';
import { MoreHorizontal, Pin, Plus, Search as SearchIcon, Trash2, Reply, Check } from '../ui/icons';
import { previewOf } from '../../utils/messagePreview';
import { decryptMessageContent, E2EE_KEY_UNAVAILABLE_MESSAGE } from '../../utils/messageEncryption';
import { unlockKeyHistory } from '../../utils/e2ee';
import { Dialog, DialogContent, DialogHeader, DialogTitle } from '../ui/dialog';
import { isUserOnline } from '../../utils/presence';
import { usePresenceVersion } from '../../hooks/usePresence';
import { useE2eeReadyVersion } from '../../hooks/useE2eeReady';

type FilterKey = 'all' | 'direct' | 'groups' | 'channels' | 'favorites' | 'archive';

interface ChatListPanelProps {
  conversations: Room[];
  loading: boolean;
  error: string | null;
  activeId: string | null;
  onSelect: (room: Room, messageId?: string | null) => void;
  onRefresh: () => void;
  onOpenSettings: () => void;
  onOpenArchive?: () => void;
}

function previewText(room: Room, userId: string | undefined, decrypted: Record<string, string>): string {
  const last = room.last_message;
  if (!last) return room.type === 'public' && room.joined === false ? 'Публичный чат — нажмите, чтобы присоединиться' : 'Нет сообщений';
  const looksEncrypted = (last.content || '').includes('convert.e2ee.v1');
  const readable = decrypted[room.id];
  const text = readable !== undefined
    ? previewOf({ ...last, content: readable })
    : looksEncrypted ? 'Зашифрованное сообщение' : previewOf(last);
  if (text === 'Сообщение удалено') return text;
  const author = last.sender_id === userId ? '' : room.type === 'dm' ? '' : `${last.sender_username}: `;
  return `${author}${text}`;
}

function sortRooms(rooms: Room[]): Room[] {
  return [...rooms].sort((a, b) => {
    const ap = a.is_pinned ? 1 : 0;
    const bp = b.is_pinned ? 1 : 0;
    if (ap !== bp) return bp - ap;
    if (a.is_pinned && b.is_pinned) {
      return (b.pinned_at || '').localeCompare(a.pinned_at || '');
    }
    return (b.last_activity || b.created_at || '').localeCompare(a.last_activity || a.created_at || '');
  });
}

export function ChatListPanel({
  conversations,
  loading,
  error,
  activeId,
  onSelect,
  onRefresh,
  onOpenSettings,
}: ChatListPanelProps) {
  const { user } = useAuth();
  const { prefs, reduceMotion } = useUiPreferences();
  usePresenceVersion();
  const e2eeReady = useE2eeReadyVersion();
  const [filter, setFilter] = useState<FilterKey>('all');
  const [query, setQuery] = useState('');
  const [menu, setMenu] = useState<{ x: number; y: number; room: Room } | null>(null);
  const [showNewChat, setShowNewChat] = useState(false);
  const [drafting, setDrafting] = useState<Room | null>(null);
  const [userHits, setUserHits] = useState<User[]>([]);
  const [searchingUsers, setSearchingUsers] = useState(false);
  const [searchingMessages, setSearchingMessages] = useState(false);
  const [messageHits, setMessageHits] = useState<Array<{ room: Room; id: string; content: string; sender: string; createdAt: string }>>([]);
  const [decryptedPreviews, setDecryptedPreviews] = useState<Record<string, string>>({});
  const [unlockOpen, setUnlockOpen] = useState(false);
  const [unlockPassword, setUnlockPassword] = useState('');
  const [unlockBusy, setUnlockBusy] = useState(false);
  const searchRef = useRef<HTMLInputElement>(null);
  const hasLockedPreviews = Object.values(decryptedPreviews).some((text) => text === E2EE_KEY_UNAVAILABLE_MESSAGE);

  const submitHistoryUnlock = async (event: React.FormEvent) => {
    event.preventDefault();
    if (!unlockPassword) return;
    setUnlockBusy(true);
    try {
      const synced = await unlockKeyHistory(unlockPassword);
      if (!synced) {
        toast.error('Не удалось расшифровать резервную копию ключей');
        return;
      }
      setUnlockPassword('');
      setUnlockOpen(false);
      toast.success('История сообщений расшифрована');
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось проверить пароль');
    } finally {
      setUnlockBusy(false);
    }
  };

  // E2EE envelopes are opaque on the server: decrypt the last-message preview locally for the chat list.
  useEffect(() => {
    let cancelled = false;
    const encrypted = conversations.filter((room) => (room.last_message?.content || '').includes('convert.e2ee.v1'));
    if (encrypted.length === 0) { setDecryptedPreviews({}); return; }
    void Promise.all(encrypted.map(async (room) => {
      try {
        return [room.id, await decryptMessageContent(room.last_message!.content, null)] as const;
      } catch {
        return [room.id, ''] as const;
      }
    })).then((entries) => {
      if (!cancelled) setDecryptedPreviews(Object.fromEntries(entries));
    });
    return () => { cancelled = true; };
  }, [conversations, e2eeReady]);
  const searchSeq = useRef(0);

  // Ctrl/Cmd+K focuses the sidebar search (global handler lives in App).
  useEffect(() => {
    const focus = () => searchRef.current?.focus();
    const newChat = () => setShowNewChat(true);
    window.addEventListener('convert:focus-search', focus);
    window.addEventListener('convert:new-chat', newChat);
    return () => {
      window.removeEventListener('convert:focus-search', focus);
      window.removeEventListener('convert:new-chat', newChat);
    };
  }, []);

  const counts = useMemo(() => {
    const joined = conversations.filter((c) => !c.is_archived && c.joined !== false);
    return {
      all: joined.length,
      direct: joined.filter((c) => c.type === 'dm').length,
      groups: joined.filter((c) => c.type === 'private' && !c.is_favorites).length,
      channels: joined.filter((c) => c.type === 'public').length,
      favorites: joined.filter((c) => c.is_favorites).length,
      archive: conversations.filter((c) => c.is_archived).length,
    };
  }, [conversations]);

  const filters: { key: FilterKey; label: string; count: number }[] = [
    { key: 'all', label: 'Все', count: counts.all },
    { key: 'direct', label: 'Личные', count: counts.direct },
    { key: 'groups', label: 'Группы', count: counts.groups },
    { key: 'archive', label: 'Архив', count: counts.archive },
    { key: 'favorites', label: 'Избранное', count: counts.favorites },
    { key: 'channels', label: 'Каналы', count: counts.channels },
  ];

  const visible = useMemo(() => {
    const q = query.trim().toLowerCase();
    let list = conversations.filter((room) => {
      const archived = Boolean(room.is_archived);
      if (filter === 'archive') return archived;
      if (archived) return false;
      if (room.joined === false) return filter === 'all' || filter === 'channels' || q.length > 0;
      if (filter === 'direct') return room.type === 'dm';
      if (filter === 'groups') return room.type === 'private' && !room.is_favorites;
      if (filter === 'channels') return room.type === 'public';
      if (filter === 'favorites') return Boolean(room.is_favorites);
      return true;
    });
    if (q) {
      list = list.filter((room) =>
        room.name.toLowerCase().includes(q) ||
        (room.last_message?.content || '').toLowerCase().includes(q) ||
        (room.draft || '').toLowerCase().includes(q),
      );
    }
    if (filter === 'archive') {
      return [...list].sort((a, b) => (b.archived_at || '').localeCompare(a.archived_at || ''));
    }
    return sortRooms(list);
  }, [conversations, filter, query]);

  const pinned = useMemo(() => (filter === 'all' && !query.trim() ? visible.filter((r) => r.is_pinned && r.joined !== false) : []), [visible, filter, query]);
  const regular = useMemo(() => visible.filter((r) => !pinned.includes(r)), [visible, pinned]);
  const publicRooms = useMemo(() => (filter === 'all' && !query.trim() ? regular.filter((r) => r.joined === false) : []), [regular, filter, query]);
  const owned = useMemo(() => regular.filter((r) => r.joined !== false), [regular]);

  // Live search: users across trusted nodes + messages decrypted locally. The server cannot
  // search E2EE envelopes, so the Web client fetches recent pages and decrypts them on demand.
  useEffect(() => {
    const q = query.trim();
    const seq = ++searchSeq.current;
    if (q.length < 2) {
      setUserHits([]);
      setMessageHits([]);
      setSearchingUsers(false);
      setSearchingMessages(false);
      return;
    }
    const timer = setTimeout(async () => {
      setSearchingUsers(true);
      setSearchingMessages(true);
      const needle = q.toLowerCase();
      try {
        const usersPromise = usersAPI.search(q).then((r) => r.users.slice(0, 6)).catch(() => []);
        const chatPool = sortRooms(conversations.filter((c) => c.joined !== false && !c.is_archived)).slice(0, 40);
        const hits: Array<{ room: Room; id: string; content: string; sender: string; createdAt: string }> = [];
        let nextIndex = 0;
        const worker = async () => {
          while (seq === searchSeq.current) {
            const index = nextIndex++;
            if (index >= chatPool.length) return;
            const room = chatPool[index];
            try {
              const res = await messagesAPI.get(room.id, 100);
              let roomHits = 0;
              for (let i = res.messages.length - 1; i >= 0 && roomHits < 4; i--) {
                const m = res.messages[i];
                if (!m || m.deleted) continue;
                let readable = m.content || '';
                if (readable.includes('convert.e2ee.v1')) {
                  try {
                    readable = await decryptMessageContent(readable, null, m);
                  } catch {
                    continue;
                  }
                }
                if (!readable.toLowerCase().includes(needle)) continue;
                hits.push({ room, id: m.id, content: readable, sender: m.sender_display_name || m.sender_username, createdAt: m.created_at });
                roomHits += 1;
              }
            } catch {
              // Skip chats that failed to load; the search remains best-effort.
            }
          }
        };
        const workerCount = Math.min(4, Math.max(1, chatPool.length));
        const messagesPromise = Promise.all(Array.from({ length: workerCount }, () => worker()))
          .then(() => hits.sort((a, b) => b.createdAt.localeCompare(a.createdAt)).slice(0, 20));
        const [users, msgs] = await Promise.all([usersPromise, messagesPromise]);
        if (seq !== searchSeq.current) return;
        setUserHits(users.filter((u) => u.id !== user?.id));
        setMessageHits(msgs);
      } finally {
        if (seq === searchSeq.current) {
          setSearchingUsers(false);
          setSearchingMessages(false);
        }
      }
    }, 300);
    return () => { clearTimeout(timer); };
  }, [query, conversations, user?.id]);

  const setPrefs = async (room: Room, prefsPatch: { pinned?: boolean; archived?: boolean; draft?: string }, successMessage?: string) => {
    try {
      await roomsAPI.setPreferences(room.id, prefsPatch);
      if (successMessage) toast.success(successMessage);
      onRefresh();
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось сохранить настройки чата');
    }
  };

  const toggleMute = async (room: Room) => {
    try {
      await roomsAPI.mute(room.id, !room.is_muted);
      toast.success(room.is_muted ? 'Уведомления включены' : 'Чат без звука');
      onRefresh();
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось изменить уведомления');
    }
  };

  const markRead = async (room: Room) => {
    try {
      await roomsAPI.markAsRead(room.id);
      onRefresh();
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось отметить прочитанным');
    }
  };

  const removeChat = async (room: Room) => {
    const isDirect = room.type === 'dm';
    const isPublic = room.type === 'public';
    const text = isDirect
      ? 'Удалить чат из списка? История сохранится, и диалог можно будет открыть снова.'
      : isPublic
        ? 'Покинуть публичный чат?'
        : 'Удалить чат для всех участников? Это действие необратимо.';
    if (!window.confirm(text)) return;
    try {
      if (room.joined === false) return;
      await roomsAPI.delete(room.id);
      toast.success(isDirect ? 'Чат удалён из списка' : isPublic ? 'Вы покинули чат' : 'Чат удалён');
      onRefresh();
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось удалить чат');
    }
  };

  const openMenu = (event: React.MouseEvent, room: Room) => {
    event.preventDefault();
    event.stopPropagation();
    setMenu({ x: event.clientX, y: event.clientY, room });
  };

  const menuItems = (room: Room): MenuItem[] => {
    const joined = room.joined !== false;
    if (!joined) {
      return [{ label: 'Присоединиться к чату', icon: <Reply />, onClick: () => joinPublic(room) }];
    }
    const items: MenuItem[] = [];
    if (room.is_archived) {
      items.push({ label: 'Вернуть из архива', icon: <IconArchive />, onClick: () => setPrefs(room, { archived: false }, 'Чат возвращён из архива') });
    } else {
      items.push({ label: room.is_pinned ? 'Открепить' : 'Закрепить', icon: <Pin />, onClick: () => setPrefs(room, { pinned: !room.is_pinned }, room.is_pinned ? 'Чат откреплён' : 'Чат закреплён') });
      items.push({ label: 'В архив', icon: <IconArchive />, onClick: () => setPrefs(room, { archived: true }, 'Чат в архиве') });
    }
    items.push({ label: room.is_muted ? 'Включить уведомления' : 'Отключить уведомления', icon: <IconBellOff />, onClick: () => toggleMute(room) });
    if ((room.unread_count?.[user?.id || ''] || 0) > 0) {
      items.push({ label: 'Отметить прочитанным', icon: <IconCheckCheck />, onClick: () => markRead(room) });
    }
    items.push({ label: room.type === 'dm' || room.type === 'public' ? 'Удалить из списка' : 'Удалить чат', icon: <Trash2 />, danger: true, separatorBefore: true, onClick: () => removeChat(room) });
    return items;
  };

  const joinPublic = async (room: Room) => {
    try {
      await roomsAPI.join(room.id);
      toast.success(`Вы присоединились к «${room.name}»`);
      onRefresh();
      onSelect({ ...room, joined: true });
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось присоединиться');
    }
  };

  const saveDraft = async () => {
    if (!drafting) return;
    await setPrefs(drafting, { draft: drafting.draft || '' }, drafting.draft ? 'Черновик сохранён' : 'Черновик удалён');
    setDrafting(null);
  };

  // ---- Swipe actions (touch and mouse drag) ----
  // Swipe left reveals pin / archive / delete on the right, swipe right reveals read / mute on the left.
  const SWIPE_RIGHT_ACTIONS = 64 * 3;
  const [swiped, setSwiped] = useState<{ id: string; side: 'left' | 'right' } | null>(null);
  const [drag, setDrag] = useState<{ id: string; dx: number } | null>(null);
  const gesture = useRef<{ id: string; x: number; y: number; base: number; axis: 'h' | 'v' | null; moved: boolean; leftW: number; dx: number } | null>(null);
  const suppressClick = useRef<string | null>(null);
  const listRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    // Close an open swipe row when the user clicks/taps anywhere outside it or starts scrolling the list.
    const onDocDown = (event: MouseEvent | TouchEvent) => {
      const target = event.target as HTMLElement | null;
      if (!target?.closest('.cv-swipe')) setSwiped(null);
    };
    const onScroll = () => { if (!gesture.current) setSwiped(null); };
    document.addEventListener('mousedown', onDocDown);
    document.addEventListener('touchstart', onDocDown, { passive: true });
    const list = listRef.current;
    list?.addEventListener('scroll', onScroll, { passive: true });
    return () => {
      document.removeEventListener('mousedown', onDocDown);
      document.removeEventListener('touchstart', onDocDown);
      list?.removeEventListener('scroll', onScroll);
    };
  }, []);

  const swipeOnPointerDown = (event: React.PointerEvent, room: Room, unread: number) => {
    if (room.joined === false) return;
    if (event.pointerType === 'mouse' && event.button !== 0) return;
    const leftW = 64 * ((unread > 0 ? 1 : 0) + 1);
    const base = swiped?.id === room.id ? (swiped.side === 'left' ? leftW : -SWIPE_RIGHT_ACTIONS) : 0;
    gesture.current = { id: room.id, x: event.clientX, y: event.clientY, base, axis: null, moved: false, leftW, dx: base };
  };

  const swipeOnPointerMove = (event: React.PointerEvent, room: Room) => {
    const g = gesture.current;
    if (!g || g.id !== room.id) return;
    const dx = event.clientX - g.x;
    const dy = event.clientY - g.y;
    if (!g.axis) {
      if (Math.abs(dx) < 7 && Math.abs(dy) < 7) return;
      g.axis = Math.abs(dx) > Math.abs(dy) * 1.25 ? 'h' : 'v';
    }
    if (g.axis !== 'h') return;
    g.moved = true;
    const next = Math.max(-SWIPE_RIGHT_ACTIONS - 20, Math.min(g.leftW + 20, g.base + dx));
    g.dx = next;
    setDrag({ id: room.id, dx: next });
  };

  const swipeOnPointerEnd = (event: React.PointerEvent, room: Room) => {
    const g = gesture.current;
    gesture.current = null;
    if (!g || g.id !== room.id) return;
    if (!g.moved) { setDrag(null); return; }
    const dx = g.dx;
    if (dx <= -SWIPE_RIGHT_ACTIONS * 0.28) setSwiped({ id: room.id, side: 'right' });
    else if (dx >= g.leftW * 0.36) setSwiped({ id: room.id, side: 'left' });
    else setSwiped(null);
    setDrag(null);
    suppressClick.current = room.id;
    setTimeout(() => { if (suppressClick.current === room.id) suppressClick.current = null; }, 120);
    try { (event.currentTarget as HTMLElement).releasePointerCapture?.(event.pointerId); } catch { /* not captured */ }
  };

  const runSwipeAction = (action: () => void) => {
    setSwiped(null);
    setDrag(null);
    action();
  };

  const renderItem = (room: Room, index: number) => {
    const unread = room.unread_count?.[user?.id || ''] || 0;
    const mentions = room.unread_mentions?.[user?.id || ''] || 0;
    const ownLast = room.last_message?.sender_id === user?.id;
    const draft = room.draft?.trim();
    const preview = draft ? draft : previewText(room, user?.id, decryptedPreviews);
    const isGroup = room.type === 'private' && !room.is_favorites;
    const isPublic = room.type === 'public';
    const seed = room.type === 'dm' ? room.other_user_id || room.id : room.id;
    const joined = room.joined !== false;
    const leftW = 64 * ((unread > 0 ? 1 : 0) + 1);
    const isLeftOpen = swiped?.id === room.id && swiped.side === 'left';
    const isRightOpen = swiped?.id === room.id && swiped.side === 'right';
    const dx = drag?.id === room.id ? drag.dx : isLeftOpen ? leftW : isRightOpen ? -SWIPE_RIGHT_ACTIONS : 0;
    const dragging = drag?.id === room.id;

    const item = (
      <div
        className={`cv-chat-item ${room.id === activeId ? 'is-active' : ''} ${unread > 0 ? 'is-unread' : ''}`}
        style={reduceMotion ? undefined : { animationDelay: `${Math.min(index, 8) * 14}ms` }}
        role="button"
        tabIndex={0}
        onClick={() => {
          if (suppressClick.current === room.id) return;
          if (swiped) { setSwiped(null); if (swiped.id === room.id) return; }
          onSelect(room);
        }}
        onKeyDown={(event) => { if (event.key === 'Enter' || event.key === ' ') { event.preventDefault(); onSelect(room); } }}
        onContextMenu={(event) => openMenu(event, room)}
        aria-label={`${room.name}${unread > 0 ? `, ${unread} непрочитанных` : ''}`}
      >
        <CvAvatar
          name={room.name}
          src={room.avatar_url}
          seed={seed}
          frame={room.type === 'dm' ? (room.other_user as any)?.settings?.avatarFrame : undefined}
          group={isGroup || isPublic || room.is_favorites}
          online={room.type === 'dm' && prefs.showOnlineStatus && isUserOnline(room.other_user_id || room.other_user?.id, Boolean(room.other_user_online))}
        />
        <div className="cv-chat-item__body">
          <div className="cv-chat-item__top">
            {room.is_favorites && <IconStar className="cv-mini-icon is-accent" />}
            {isPublic && <span className="cv-mini-icon" title="Публичный чат">{joined === false ? '◎' : '#'}</span>}
            <span className="cv-chat-item__name">{highlightParts(room.name, query)}</span>
            {room.is_muted && <IconBellOff className="cv-mini-icon" />}
            <span className="cv-chat-item__time">{formatListTime(room.last_activity)}</span>
          </div>
          <div className="cv-chat-item__bottom">
            {room.is_pinned && <Pin className="cv-mini-icon is-accent" />}
            {draft ? (
              <span className="cv-chat-item__preview"><span className="cv-preview-draft">Черновик: </span>{highlightParts(draft, query)}</span>
            ) : (
              <span className="cv-chat-item__preview">
                {ownLast && room.last_message && <Check className="cv-mini-icon" style={{ display: 'inline', width: 13, height: 13, marginRight: 3, verticalAlign: '-2px' }} />}
                {highlightParts(preview, query)}
              </span>
            )}
            {joined ? unread > 0 ? (
              <span className={`cv-unread ${mentions > 0 ? 'is-mention' : ''} ${room.is_muted ? 'is-muted' : ''}`} aria-label={`${unread} непрочитанных`}>
                {unread > 99 ? '99+' : unread}
              </span>
            ) : null : null}
          </div>
        </div>
        {joined && (
          <button
            type="button"
            className="cv-chat-item__more"
            aria-label={`Действия с чатом ${room.name}`}
            onPointerDown={(event) => event.stopPropagation()}
            onClick={(event) => { setSwiped(null); openMenu(event, room); }}
          >
            <MoreHorizontal />
          </button>
        )}
      </div>
    );

    if (!joined) {
      return <div key={room.id} role="listitem">{item}</div>;
    }

    return (
      <div key={room.id} className={`cv-swipe ${dragging || swiped?.id === room.id ? 'is-open' : ''}`} role="listitem">
        <div className="cv-swipe__actions cv-swipe__actions--left" aria-hidden={!isLeftOpen}>
          {unread > 0 && (
            <button type="button" className="cv-swipe__action cv-swipe__action--read" tabIndex={isLeftOpen ? 0 : -1} onClick={() => runSwipeAction(() => markRead(room))}>
              <IconCheckCheck /><span>Прочитано</span>
            </button>
          )}
          <button type="button" className="cv-swipe__action cv-swipe__action--mute" tabIndex={isLeftOpen ? 0 : -1} onClick={() => runSwipeAction(() => toggleMute(room))}>
            <IconBellOff /><span>{room.is_muted ? 'Звук вкл.' : 'Без звука'}</span>
          </button>
        </div>
        <div className="cv-swipe__actions cv-swipe__actions--right" aria-hidden={!isRightOpen}>
          <button type="button" className={`cv-swipe__action ${room.is_pinned ? 'cv-swipe__action--unpin' : 'cv-swipe__action--pin'}`} tabIndex={isRightOpen ? 0 : -1} onClick={() => runSwipeAction(() => setPrefs(room, { pinned: !room.is_pinned }, room.is_pinned ? 'Чат откреплён' : 'Чат закреплён'))}>
            <Pin /><span>{room.is_pinned ? 'Открепить' : 'Закрепить'}</span>
          </button>
          <button type="button" className="cv-swipe__action cv-swipe__action--archive" tabIndex={isRightOpen ? 0 : -1} onClick={() => runSwipeAction(() => setPrefs(room, { archived: !room.is_archived }, room.is_archived ? 'Чат возвращён из архива' : 'Чат в архиве'))}>
            <IconArchive /><span>{room.is_archived ? 'Вернуть' : 'В архив'}</span>
          </button>
          <button type="button" className="cv-swipe__action cv-swipe__action--delete" tabIndex={isRightOpen ? 0 : -1} onClick={() => runSwipeAction(() => removeChat(room))}>
            <Trash2 /><span>Удалить</span>
          </button>
        </div>
        <div
          className={`cv-swipe__item ${dragging ? 'is-dragging' : ''}`}
          style={{ transform: `translate3d(${dx}px, 0, 0)` }}
          onPointerDown={(event) => swipeOnPointerDown(event, room, unread)}
          onPointerMove={(event) => swipeOnPointerMove(event, room)}
          onPointerUp={(event) => swipeOnPointerEnd(event, room)}
          onPointerCancel={(event) => swipeOnPointerEnd(event, room)}
        >
          {item}
        </div>
      </div>
    );
  };

  return (
    <>
      <div className="cv-sidebar__header">
        <div style={{ flex: 1, minWidth: 0 }}>
          <div className="cv-sidebar__title">Чаты</div>
        </div>
        <button type="button" className="cv-icon-btn" onClick={onRefresh} title="Обновить" aria-label="Обновить список чатов">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round"><path d="M21 12a9 9 0 1 1-2.6-6.4" /><path d="M21 3v6h-6" /></svg>
        </button>
        <button type="button" className="cv-icon-btn is-active" onClick={() => setShowNewChat(true)} title="Новый чат (Ctrl+N)" aria-label="Новый чат">
          <Plus />
        </button>
      </div>

      <div className="cv-search-wrap">
        <div className="cv-search">
          <SearchIcon />
          <input
            ref={searchRef}
            value={query}
            onChange={(event) => setQuery(event.target.value)}
            placeholder="Поиск чатов, людей и сообщений"
            aria-label="Поиск"
            onKeyDown={(event) => { if (event.key === 'Escape') { setQuery(''); searchRef.current?.blur(); } }}
          />
          {query && (
            <button type="button" className="cv-search__clear" onClick={() => setQuery('')} aria-label="Очистить поиск">
              <svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round"><path d="M18 6 6 18M6 6l12 12" /></svg>
            </button>
          )}
        </div>
      </div>

      <div className="cv-chips" role="tablist" aria-label="Фильтры чатов">
        {filters.map((item) => (
          <button
            key={item.key}
            type="button"
            role="tab"
            aria-selected={filter === item.key}
            className={`cv-chip ${filter === item.key ? 'is-active' : ''}`}
            onClick={() => setFilter(item.key)}
          >
            {item.label}
            {item.count > 0 && <span className="cv-chip__count">{item.count}</span>}
          </button>
        ))}
      </div>

      {error && <div className="cv-error-banner" role="alert">{error}</div>}

      {hasLockedPreviews && (
        <div className="cv-error-banner" role="status" style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
          <span style={{ flex: 1, minWidth: 140 }}>Часть истории зашифрована на других устройствах.</span>
          <button type="button" className="cv-btn cv-btn--primary cv-btn--sm" onClick={() => setUnlockOpen(true)}>
            Расшифровать
          </button>
        </div>
      )}

      <div className="cv-chatlist" role="list" ref={listRef}>
        {loading && conversations.length === 0 ? (
          Array.from({ length: 6 }).map((_, index) => (
            <div key={index} className="cv-skeleton-row">
              <div className="cv-skeleton" />
              <div style={{ flex: 1, display: 'flex', flexDirection: 'column', gap: 7 }}>
                <div className="cv-skeleton" style={{ height: 12, width: '52%' }} />
                <div className="cv-skeleton" style={{ height: 11, width: '82%' }} />
              </div>
            </div>
          ))
        ) : visible.length === 0 && !query.trim() ? (
          <div className="cv-empty-list">
            <div className="cv-empty-list__icon"><IconInbox /></div>
            <strong>{filter === 'archive' ? 'Архив пуст' : filter === 'favorites' ? 'В избранном пока пусто' : 'Пока нет чатов'}</strong>
            <span>{filter === 'archive' ? 'Сюда попадают чаты, которые вы убрали из списка.' : 'Начните личный диалог или создайте группу.'}</span>
            <button type="button" className="cv-btn cv-btn--primary cv-btn--sm" style={{ marginTop: 6 }} onClick={() => setShowNewChat(true)}>
              <Plus /> Новый чат
            </button>
          </div>
        ) : (
          <>
            {query.trim().length >= 2 && (
              <div className="cv-result-group">
                <div className="cv-list-label">Люди {searchingUsers && '· поиск…'}</div>
                {userHits.length === 0 && !searchingUsers && <div className="cv-empty-inline">Пользователи не найдены</div>}
                {userHits.map((hit) => (
                  <div
                    key={hit.id}
                    role="button"
                    tabIndex={0}
                    className="cv-chat-item"
                    onClick={async () => {
                      try {
                        const res = hit.remote && hit.address ? await roomsAPI.createFederated(hit.address) : await dmAPI.create(hit.id);
                        const room = (res.room || res) as Room;
                        onRefresh();
                        onSelect(room);
                        setQuery('');
                      } catch (err: any) {
                        toast.error(err?.message || 'Не удалось открыть диалог');
                      }
                    }}
                  >
                    <CvAvatar name={hit.display_name || hit.username} src={hit.avatar_url} size="sm" seed={hit.id} />
                    <div className="cv-chat-item__body">
                      <div className="cv-chat-item__top"><span className="cv-chat-item__name">{hit.display_name || hit.username}</span></div>
                      <div className="cv-chat-item__bottom"><span className="cv-chat-item__preview">@{hit.username} · {hit.remote ? `сервер ${hit.server_name || hit.home_server_id || 'другого узла'}` : 'этот сервер'}</span></div>
                    </div>
                    <IconMessageSquare className="cv-mini-icon" />
                  </div>
                ))}

                <div className="cv-list-label">Сообщения {searchingMessages && '· поиск…'}</div>
                {messageHits.length === 0 && !searchingMessages && <div className="cv-empty-inline">Совпадений в чатах нет</div>}
                {messageHits.map((hit) => (
                  <button
                    key={`${hit.room.id}-${hit.id}`}
                    type="button"
                    className="cv-search-hit"
                    onClick={() => { onSelect(hit.room, hit.id); setQuery(''); }}
                  >
                    <span className="cv-search-hit__title">{hit.room.name} <span style={{ color: 'var(--cv-text-3)', fontWeight: 500 }}>· {hit.sender}</span></span>
                    <span className="cv-search-hit__text">{highlightParts(hit.content, query)}</span>
                  </button>
                ))}
              </div>
            )}

            {query.trim().length >= 2 || filter !== 'all' ? (
              visible.length === 0 ? (
                <div className="cv-empty-list">
                  <div className="cv-empty-list__icon"><IconSearch /></div>
                  <strong>{query.trim() ? 'Ничего не найдено' : 'Нет чатов в этом разделе'}</strong>
                  <span>{query.trim() ? 'Попробуйте изменить запрос.' : 'Выберите другой фильтр.'}</span>
                </div>
              ) : (
                visible.map((room, index) => renderItem(room, index))
              )
            ) : (
              <>
                {pinned.length > 0 && (
                  <>
                    <div className="cv-list-label">Закреплённые</div>
                    {pinned.map((room, index) => renderItem(room, index))}
                  </>
                )}
                {owned.length > 0 && (
                  <>
                    {pinned.length > 0 && <div className="cv-list-label">Все чаты</div>}
                    {owned.map((room, index) => renderItem(room, index + pinned.length))}
                  </>
                )}
                {publicRooms.length > 0 && (
                  <>
                    <div className="cv-list-label">Открытые чаты</div>
                    {publicRooms.map((room, index) => renderItem(room, index))}
                  </>
                )}
              </>
            )}
          </>
        )}
      </div>

      {menu && <CvMenu x={menu.x} y={menu.y} items={menuItems(menu.room)} onClose={() => setMenu(null)} />}

      {showNewChat && (
        <NewChatDialog
          onClose={() => setShowNewChat(false)}
          onCreated={(room) => {
            setShowNewChat(false);
            onRefresh();
            onSelect(room);
          }}
        />
      )}

      {drafting && (
        <div className="cv-overlay" onMouseDown={(e) => { if (e.target === e.currentTarget) setDrafting(null); }}>
          <div className="cv-dialog" role="dialog" aria-modal="true" aria-label="Черновик">
            <div className="cv-dialog__header">
              <div className="cv-dialog__title">Черновик · {drafting.name}</div>
              <button type="button" className="cv-icon-btn" onClick={() => setDrafting(null)} aria-label="Закрыть">
                <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round"><path d="M18 6 6 18M6 6l12 12" /></svg>
              </button>
            </div>
            <div className="cv-dialog__body">
              <textarea
                className="cv-textarea"
                autoFocus
                maxLength={4000}
                value={drafting.draft || ''}
                placeholder="Текст черновика — он сохранится на сервере и будет виден только вам"
                onChange={(e) => setDrafting({ ...drafting, draft: e.target.value })}
              />
            </div>
            <div className="cv-dialog__footer">
              <button type="button" className="cv-btn cv-btn--ghost" onClick={() => setDrafting(null)}>Отмена</button>
              <button type="button" className="cv-btn cv-btn--primary" onClick={saveDraft}>Сохранить</button>
            </div>
          </div>
        </div>
      )}
      <Dialog open={unlockOpen} onOpenChange={setUnlockOpen}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>Расшифровать историю</DialogTitle>
          </DialogHeader>
          <form onSubmit={submitHistoryUnlock} style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
            <div className="cv-field__hint">
              Введите пароль от аккаунта. Он нужен только для расшифровки резервной копии ключей на этом
              устройстве и не сохраняется в браузере.
            </div>
            <div className="cv-field">
              <label className="cv-field__label" htmlFor="unlock-history-password">Пароль от аккаунта</label>
              <input id="unlock-history-password" type="password" className="cv-input" value={unlockPassword}
                onChange={(e) => setUnlockPassword(e.target.value)} autoComplete="current-password" required autoFocus />
            </div>
            <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
              <button type="button" className="cv-btn cv-btn--ghost" onClick={() => setUnlockOpen(false)} disabled={unlockBusy}>Отмена</button>
              <button type="submit" className="cv-btn cv-btn--primary" disabled={unlockBusy || !unlockPassword}>
                {unlockBusy ? 'Расшифровываем…' : 'Расшифровать'}
              </button>
            </div>
          </form>
        </DialogContent>
      </Dialog>
    </>
  );
}

function NewChatDialog({ onClose, onCreated }: { onClose: () => void; onCreated: (room: Room) => void }) {
  const [mode, setMode] = useState<'direct' | 'group'>('direct');
  const [query, setQuery] = useState('');
  const [hits, setHits] = useState<User[]>([]);
  const [loading, setLoading] = useState(false);
  const [groupName, setGroupName] = useState('');
  const [selected, setSelected] = useState<User[]>([]);
  const [creating, setCreating] = useState(false);
  const seq = useRef(0);

  useEffect(() => {
    const q = query.trim();
    if (q.length < 1) { setHits([]); return; }
    const timer = setTimeout(async () => {
      const current = ++seq.current;
      setLoading(true);
      try {
        const res = await usersAPI.search(q);
        if (current === seq.current) setHits(res.users.slice(0, 30));
      } catch {
        if (current === seq.current) setHits([]);
      } finally {
        if (current === seq.current) setLoading(false);
      }
    }, 220);
    return () => clearTimeout(timer);
  }, [query]);

  const startDirect = async (target: User) => {
    setCreating(true);
    try {
      const res = target.remote && target.address
        ? await roomsAPI.createFederated(target.address)
        : await dmAPI.create(target.id);
      onCreated((res.room || res) as Room);
    } catch (err: any) {
      toast.error(err?.message || (target.remote ? 'Не удалось начать федеративный чат' : 'Не удалось создать диалог'));
    } finally {
      setCreating(false);
    }
  };

  const serverLabel = (u: User) => u.remote
    ? `сервер ${u.server_name || u.home_server_id || 'другого узла'}`
    : (u.server_name ? `этот сервер · ${u.server_name}` : 'этот сервер');

  const createGroup = async () => {
    const name = groupName.trim();
    if (!name) { toast.error('Введите название группы'); return; }
    setCreating(true);
    try {
      const localIds = selected.filter((u) => !u.remote).map((u) => u.id);
      const remoteAddresses = selected.filter((u) => u.remote && u.address).map((u) => u.address as string);
      const res = remoteAddresses.length > 0
        ? await roomsAPI.createFederatedGroup(name, localIds, remoteAddresses)
        : await roomsAPI.createGroup(name, localIds);
      toast.success(remoteAddresses.length > 0 ? 'Федеративная группа создана' : 'Группа создана');
      onCreated(res.room);
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось создать группу');
    } finally {
      setCreating(false);
    }
  };

  return (
    <div className="cv-overlay" onMouseDown={(e) => { if (e.target === e.currentTarget) onClose(); }}>
      <div className="cv-dialog cv-dialog--wide" role="dialog" aria-modal="true" aria-label="Новый чат">
        <div className="cv-dialog__header">
          <div className="cv-dialog__title">Новый чат</div>
          <button type="button" className="cv-icon-btn" onClick={onClose} aria-label="Закрыть">
            <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round"><path d="M18 6 6 18M6 6l12 12" /></svg>
          </button>
        </div>
        <div className="cv-dialog__body">
          <div className="cv-tabs" role="tablist">
            <button type="button" role="tab" aria-selected={mode === 'direct'} className={`cv-tab ${mode === 'direct' ? 'is-active' : ''}`} onClick={() => setMode('direct')}>Личный диалог</button>
            <button type="button" role="tab" aria-selected={mode === 'group'} className={`cv-tab ${mode === 'group' ? 'is-active' : ''}`} onClick={() => setMode('group')}>Группа</button>
          </div>
          {mode === 'group' && (
            <div className="cv-field">
              <label className="cv-field__label" htmlFor="cv-group-name">Название группы</label>
              <input id="cv-group-name" className="cv-input" value={groupName} maxLength={100} onChange={(e) => setGroupName(e.target.value)} placeholder="Например, «Команда дизайна»" autoFocus />
            </div>
          )}
          {mode === 'group' && selected.length > 0 && (
            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
              {selected.map((u) => (
                <button key={u.id} type="button" className="cv-chip is-active" onClick={() => setSelected(selected.filter((s) => s.id !== u.id))} title="Убрать из группы">
                  {u.display_name || u.username} ×
                </button>
              ))}
            </div>
          )}
          <div className="cv-search" style={{ background: 'var(--cv-surface-2)' }}>
            <SearchIcon />
            <input value={query} onChange={(e) => setQuery(e.target.value)} placeholder="Имя или @username" aria-label="Поиск пользователей" autoFocus={mode === 'direct'} />
          </div>
          <div style={{ maxHeight: 300, overflowY: 'auto', margin: '0 -8px' }}>
            {query.trim().length === 0 && <div className="cv-empty-inline">Введите имя или @username — поиск идёт по этому и всем известным серверам</div>}
            {query.trim().length > 0 && loading && <div className="cv-empty-inline">Ищем на серверах…</div>}
            {query.trim().length > 0 && !loading && hits.length === 0 && <div className="cv-empty-inline">Никого не нашли ни на одном сервере</div>}
            {hits.map((hit) => {
              const picked = selected.some((s) => s.id === hit.id);
              return (
                <div key={hit.id} className="cv-chat-item" style={{ cursor: 'pointer' }} onClick={() => mode === 'direct' ? !creating && startDirect(hit) : setSelected(picked ? selected.filter((s) => s.id !== hit.id) : [...selected, hit])}>
                  <CvAvatar name={hit.display_name || hit.username} src={hit.avatar_url} size="sm" seed={hit.id} online={isUserOnline(hit.id, hit.status === 'online')} />
                  <div className="cv-chat-item__body">
                    <div className="cv-chat-item__top"><span className="cv-chat-item__name">{hit.display_name || hit.username}</span></div>
                    <div className="cv-chat-item__bottom"><span className="cv-chat-item__preview">@{hit.username} · {serverLabel(hit)}{hit.status_text ? ` · ${hit.status_text}` : ''}</span></div>
                  </div>
                  <span className={`cv-btn cv-btn--sm ${picked ? 'cv-btn--primary' : 'cv-btn--soft'}`}>{mode === 'group' ? (picked ? 'Добавлен' : 'Добавить') : hit.remote ? 'Написать на сервере' : 'Написать'}</span>
                </div>
              );
            })}
          </div>
        </div>
        {mode === 'group' && (
          <div className="cv-dialog__footer">
            <button type="button" className="cv-btn cv-btn--ghost" onClick={onClose}>Отмена</button>
            <button type="button" className="cv-btn cv-btn--primary" disabled={creating || !groupName.trim()} onClick={createGroup}>
              {creating ? 'Создаём…' : `Создать группу${selected.length ? ` · ${selected.length + 1}` : ''}`}
            </button>
          </div>
        )}
      </div>
    </div>

  );
}
