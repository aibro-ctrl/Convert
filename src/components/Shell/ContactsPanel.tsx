import React, { useEffect, useMemo, useState } from 'react';
import { Room, User, dmAPI, roomsAPI, usersAPI } from '../../utils/api';
import { toast } from '../ui/sonner';
import { CvAvatar, highlightParts } from './ui';
import { isUserOnline } from '../../utils/presence';
import { usePresenceVersion } from '../../hooks/usePresence';
import { Search as SearchIcon, UserPlus, UserMinus, Check, X as XIcon, MessageCircle, Phone, Video } from '../ui/icons';
import { useCalls } from '../../contexts/CallContext';

type FriendWithKey = User & { requestKey?: string };

export function ContactsPanel({
  onOpenRoom,
  onOpenUser,
}: {
  onOpenRoom: (room: Room) => void;
  onOpenUser: (userId: string) => void;
}) {
  usePresenceVersion();
  const [friends, setFriends] = useState<FriendWithKey[]>([]);
  const [requests, setRequests] = useState<FriendWithKey[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [query, setQuery] = useState('');
  const [hits, setHits] = useState<User[]>([]);
  const [searching, setSearching] = useState(false);
  const [pending, setPending] = useState<Record<string, boolean>>({});
  const [sentRequests, setSentRequests] = useState<Record<string, boolean>>({});
  const { startCall } = useCalls();

  const load = async () => {
    setError(null);
    try {
      const [f, r] = await Promise.all([usersAPI.getFriends(), usersAPI.getFriendRequests()]);
      setFriends(f.friends);
      setRequests(r.requests);
    } catch (err: any) {
      setError(err?.message || 'Не удалось загрузить контакты');
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    load();
    const timer = setInterval(load, 15000);
    const onRealtime = (event: Event) => {
      const type = (event as CustomEvent).detail?.type;
      if (type === 'friend.accepted' || type === 'friend.rejected' || type === 'friend.request' || type === 'notification.created' || type === 'user.blocked') {
        void load();
      }
    };
    window.addEventListener('convert:realtime', onRealtime);
    return () => {
      clearInterval(timer);
      window.removeEventListener('convert:realtime', onRealtime);
    };
  }, []);

  useEffect(() => {
    const q = query.trim();
    if (q.length < 2) { setHits([]); setSearching(false); return; }
    let cancelled = false;
    setSearching(true);
    const timer = setTimeout(async () => {
      try {
        const res = await usersAPI.search(q);
        if (!cancelled) setHits(res.users.slice(0, 20));
      } catch {
        if (!cancelled) setHits([]);
      } finally {
        if (!cancelled) setSearching(false);
      }
    }, 250);
    return () => { cancelled = true; clearTimeout(timer); };
  }, [query]);

  const friendIds = useMemo(() => new Set(friends.map((f) => f.id)), [friends]);
  const requestIds = useMemo(() => new Set(requests.map((r) => r.id)), [requests]);

  const write = async (user: User) => {
    const userId = user.id;
    setPending((p) => ({ ...p, [userId]: true }));
    try {
      const res = user.remote && user.address
        ? await roomsAPI.createFederated(user.address)
        : await dmAPI.create(userId);
      onOpenRoom((res.room || res) as Room);
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось открыть диалог');
    } finally {
      setPending((p) => ({ ...p, [userId]: false }));
    }
  };

  const callUser = async (user: User, kind: 'audio' | 'video') => {
    const userId = user.id;
    setPending((p) => ({ ...p, [userId]: true }));
    try {
      const res = user.remote && user.address
        ? await roomsAPI.createFederated(user.address)
        : await dmAPI.create(userId);
      const room = (res.room || res) as Room;
      onOpenRoom(room);
      await startCall(room.id, user.display_name || user.username, kind);
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось начать звонок');
    } finally {
      setPending((p) => ({ ...p, [userId]: false }));
    }
  };

  const addFriend = async (user: User) => {
    const userId = user.id;
    setPending((p) => ({ ...p, [userId]: true }));
    try {
      await usersAPI.sendFriendRequest(userId, user.address);
      setSentRequests((prev) => ({ ...prev, [userId]: true }));
      toast.success('Заявка отправлена. Пользователь получит уведомление и сможет её подтвердить.');
      await load();
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось отправить заявку');
    } finally {
      setPending((p) => ({ ...p, [userId]: false }));
    }
  };

  const decide = async (request: FriendWithKey, accept: boolean) => {
    setPending((p) => ({ ...p, [request.id]: true }));
    try {
      if (accept) await usersAPI.acceptFriendRequest(request.requestKey || request.id);
      else await usersAPI.rejectFriendRequest(request.requestKey || request.id);
      toast.success(accept ? `${request.display_name || request.username} теперь в друзьях` : 'Заявка отклонена');
      await load();
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось обработать заявку');
    } finally {
      setPending((p) => ({ ...p, [request.id]: false }));
    }
  };

  const removeFriend = async (friend: FriendWithKey) => {
    if (!window.confirm(`Удалить ${friend.display_name || friend.username} из друзей?`)) return;
    try {
      await usersAPI.removeFriend(friend.id);
      setFriends((prev) => prev.filter((f) => f.id !== friend.id));
      toast.success('Пользователь удалён из друзей');
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось удалить из друзей');
    }
  };

  const filteredFriends = friends.filter((f) => {
    const q = query.trim().toLowerCase();
    if (!q) return true;
    return (f.display_name || '').toLowerCase().includes(q) || f.username.toLowerCase().includes(q);
  });

  const searchingMode = query.trim().length >= 2;

  return (
    <>
      <div className="cv-sidebar__header">
        <div style={{ flex: 1, minWidth: 0 }}>
          <div className="cv-sidebar__title">Контакты</div>
          <div className="cv-sidebar__subtitle">{friends.length} друзей{requests.length > 0 ? ` · ${requests.length} заявок` : ''}</div>
        </div>
        <button type="button" className="cv-icon-btn" onClick={load} title="Обновить" aria-label="Обновить контакты">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round"><path d="M21 12a9 9 0 1 1-2.6-6.4" /><path d="M21 3v6h-6" /></svg>
        </button>
      </div>
      <div className="cv-search-wrap">
        <div className="cv-search">
          <SearchIcon />
          <input value={query} onChange={(e) => setQuery(e.target.value)} placeholder="Найти человека по имени или @username" aria-label="Поиск людей" />
          {query && (
            <button type="button" className="cv-search__clear" onClick={() => setQuery('')} aria-label="Очистить поиск">
              <svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round"><path d="M18 6 6 18M6 6l12 12" /></svg>
            </button>
          )}
        </div>
      </div>
      {error && <div className="cv-error-banner" role="alert">{error}</div>}
      <div className="cv-chatlist">
        {loading ? (
          Array.from({ length: 4 }).map((_, i) => (
            <div key={i} className="cv-skeleton-row"><div className="cv-skeleton" /><div style={{ flex: 1, display: 'flex', flexDirection: 'column', gap: 7 }}><div className="cv-skeleton" style={{ height: 12, width: '48%' }} /><div className="cv-skeleton" style={{ height: 11, width: '70%' }} /></div></div>
          ))
        ) : searchingMode ? (
          <>
            <div className="cv-list-label">Глобальный поиск {searching && '· ищем…'}</div>
            {!searching && hits.length === 0 && <div className="cv-empty-inline">Пользователи не найдены</div>}
            {hits.map((hit) => {
              const isFriend = friendIds.has(hit.id);
              const incoming = requestIds.has(hit.id);
              const outgoing = Boolean(sentRequests[hit.id]);
              return (
                <div key={hit.id} className="cv-chat-item" style={{ cursor: 'default' }}>
                  <button type="button" onClick={() => onOpenUser(hit.id)} style={{ border: 0, background: 'transparent', padding: 0, cursor: 'pointer' }} aria-label={`Открыть профиль ${hit.username}`}>
                    <CvAvatar name={hit.display_name || hit.username} src={hit.avatar_url} seed={hit.id} size="sm" frame={(hit as any).settings?.avatarFrame} online={isUserOnline(hit.id, hit.status === 'online')} />
                  </button>
                  <div className="cv-chat-item__body" style={{ cursor: 'pointer' }} onClick={() => onOpenUser(hit.id)}>
                    <div className="cv-chat-item__top"><span className="cv-chat-item__name">{highlightParts(hit.display_name || hit.username, query)}</span></div>
                    <div className="cv-chat-item__bottom"><span className="cv-chat-item__preview">@{highlightParts(hit.username, query)}</span></div>
                  </div>
                  <div style={{ display: 'flex', gap: 2 }}>
                    {!isFriend && !incoming && !outgoing && (
                      <button type="button" className="cv-icon-btn" title="Добавить в друзья" aria-label="Добавить в друзья" disabled={Boolean(pending[hit.id])} onClick={() => addFriend(hit)}>
                        <UserPlus className="w-4 h-4" />
                      </button>
                    )}
                    {!isFriend && outgoing && (
                      <span className="cv-badge-soft" title="Ожидает подтверждения">Заявка отправлена</span>
                    )}
                    <button type="button" className="cv-icon-btn" title="Позвонить" aria-label="Позвонить" disabled={Boolean(pending[hit.id])} onClick={() => void callUser(hit, 'audio')}>
                      <Phone className="w-4 h-4" />
                    </button>
                    <button type="button" className="cv-icon-btn" title="Написать" aria-label="Написать сообщение" disabled={Boolean(pending[hit.id])} onClick={() => write(hit)}>
                      <MessageCircle className="w-4 h-4" />
                    </button>
                  </div>
                </div>
              );
            })}
          </>
        ) : (
          <>
            {requests.length > 0 && (
              <>
                <div className="cv-list-label">Заявки в друзья</div>
                {requests.map((request) => (
                  <div key={request.id} className="cv-chat-item" style={{ cursor: 'default', background: 'var(--cv-accent-soft)' }}>
                    <CvAvatar name={request.display_name || request.username} src={request.avatar_url} seed={request.id} frame={(request as any).settings?.avatarFrame} />
                    <div className="cv-chat-item__body">
                      <div className="cv-chat-item__top"><span className="cv-chat-item__name">{request.display_name || request.username}</span></div>
                      <div className="cv-chat-item__bottom"><span className="cv-chat-item__preview">@{request.username} · хочет добавить вас</span></div>
                    </div>
                    <div style={{ display: 'flex', gap: 4 }}>
                      <button type="button" className="cv-icon-btn is-active" title="Принять" aria-label="Принять заявку" disabled={Boolean(pending[request.id])} onClick={() => decide(request, true)}><Check className="w-4 h-4" /></button>
                      <button type="button" className="cv-icon-btn" title="Отклонить" aria-label="Отклонить заявку" disabled={Boolean(pending[request.id])} onClick={() => decide(request, false)}><XIcon className="w-4 h-4" /></button>
                    </div>
                  </div>
                ))}
              </>
            )}
            <div className="cv-list-label">Друзья · {filteredFriends.length}</div>
            {filteredFriends.length === 0 ? (
              <div className="cv-empty-list">
                <div className="cv-empty-list__icon"><UserPlus /></div>
                <strong>{friends.length === 0 ? 'Друзей пока нет' : 'Никого не нашли'}</strong>
                <span>{friends.length === 0 ? 'Найдите человека через поиск выше и отправьте заявку.' : 'Попробуйте другой запрос.'}</span>
              </div>
            ) : (
              filteredFriends.map((friend) => (
                <div key={friend.id} className="cv-chat-item" style={{ cursor: 'default' }}>
                  <button type="button" onClick={() => onOpenUser(friend.id)} style={{ border: 0, background: 'transparent', padding: 0, cursor: 'pointer' }} aria-label={`Открыть профиль ${friend.username}`}>
                    <CvAvatar name={friend.display_name || friend.username} src={friend.avatar_url} seed={friend.id} frame={(friend as any).settings?.avatarFrame} online={isUserOnline(friend.id, friend.status === 'online')} />
                  </button>
                  <div className="cv-chat-item__body" style={{ cursor: 'pointer' }} onClick={() => onOpenUser(friend.id)}>
                    <div className="cv-chat-item__top">
                      <span className="cv-chat-item__name">{friend.display_name || friend.username}</span>
                      {isUserOnline(friend.id, friend.status === 'online') && <span className="cv-online-dot" title="В сети" />}
                    </div>
                    <div className="cv-chat-item__bottom"><span className="cv-chat-item__preview">@{friend.username}{friend.status_text ? ` · ${friend.status_text}` : ''}</span></div>
                  </div>
                  <div style={{ display: 'flex', gap: 2 }}>
                    <button type="button" className="cv-icon-btn" title="Позвонить" aria-label={`Позвонить ${friend.username}`} disabled={Boolean(pending[friend.id])} onClick={() => void callUser(friend, 'audio')}><Phone className="w-4 h-4" /></button>
                    <button type="button" className="cv-icon-btn" title="Видеозвонок" aria-label={`Видеозвонок ${friend.username}`} disabled={Boolean(pending[friend.id])} onClick={() => void callUser(friend, 'video')}><Video className="w-4 h-4" /></button>
                    <button type="button" className="cv-icon-btn" title="Написать" aria-label={`Написать ${friend.username}`} disabled={Boolean(pending[friend.id])} onClick={() => write(friend)}><MessageCircle className="w-4 h-4" /></button>
                    <button type="button" className="cv-icon-btn" title="Удалить из друзей" aria-label={`Удалить ${friend.username} из друзей`} onClick={() => removeFriend(friend)}><UserMinus className="w-4 h-4" /></button>
                  </div>
                </div>
              ))
            )}
          </>
        )}
      </div>
    </>
  );
}
