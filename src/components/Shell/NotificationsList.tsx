import React, { useEffect, useState } from 'react';
import { Notification, notificationsAPI, usersAPI } from '../../utils/api';
import { toast } from '../ui/sonner';
import { useAuth } from '../../contexts/AuthContext';
import { IconBell, IconCheckCheck, IconInbox, IconMessageSquare } from '../ui/cv-icons';
import { Heart, UserPlus, Phone, Trash2, Check, X as XIcon, AtSign } from '../ui/icons';

const TYPE_META: Record<string, { icon: React.ReactNode; title: string }> = {
  mention: { icon: <AtSign />, title: 'Упоминание' },
  friend_request: { icon: <UserPlus />, title: 'Заявка в друзья' },
  friend_accepted: { icon: <UserPlus />, title: 'Новая дружба' },
  room_invite: { icon: <IconMessageSquare />, title: 'Приглашение в чат' },
  incoming_call: { icon: <Phone />, title: 'Пропущенный звонок' },
  reaction: { icon: <Heart />, title: 'Реакция' },
};

function timeLabel(iso: string): string {
  const date = new Date(iso);
  const diff = Date.now() - date.getTime();
  if (diff < 60_000) return 'только что';
  if (diff < 3_600_000) return `${Math.floor(diff / 60_000)} мин назад`;
  if (diff < 86_400_000) return date.toLocaleTimeString('ru-RU', { hour: '2-digit', minute: '2-digit' });
  return date.toLocaleDateString('ru-RU', { day: 'numeric', month: 'short' });
}

interface NotificationGroup {
  key: string;
  type: string;
  items: Notification[];
  latest: Notification;
  count: number;
}

function pluralCalls(n: number): string {
  const mod10 = n % 10;
  const mod100 = n % 100;
  if (mod10 === 1 && mod100 !== 11) return `${n} звонок`;
  if (mod10 >= 2 && mod10 <= 4 && (mod100 < 12 || mod100 > 14)) return `${n} звонка`;
  return `${n} звонков`;
}

/** Missed/incoming call notifications from the same person are folded into one row. */
function groupNotifications(items: Notification[]): NotificationGroup[] {
  const groups: NotificationGroup[] = [];
  const callIndex = new Map<string, number>();
  for (const item of items) {
    if (item.type === 'incoming_call') {
      const actor = item.fromUserId || item.fromUsername || 'unknown';
      const existing = callIndex.get(actor);
      if (existing != null) {
        const group = groups[existing];
        group.items.push(item);
        group.count += 1;
        if (new Date(item.createdAt).getTime() > new Date(group.latest.createdAt).getTime()) group.latest = item;
        continue;
      }
      callIndex.set(actor, groups.length);
      groups.push({ key: `call:${actor}`, type: item.type, items: [item], latest: item, count: 1 });
    } else {
      groups.push({ key: item.id, type: item.type, items: [item], latest: item, count: 1 });
    }
  }
  return groups;
}

export function NotificationsList({
  onOpenRoom,
  onOpenUser,
  onUnreadChange,
}: {
  onOpenRoom: (roomId: string, messageId?: string) => void;
  onOpenUser: (userId: string) => void;
  onUnreadChange?: (count: number) => void;
}) {
  const { user } = useAuth();
  const [items, setItems] = useState<Notification[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [pending, setPending] = useState<Record<string, boolean>>({});

  const load = async (silent = false) => {
    if (!silent) setLoading(true);
    try {
      const res = await notificationsAPI.getAll();
      setItems(res.notifications);
      onUnreadChange?.(res.notifications.filter((n) => !n.read).length);
      setError(null);
    } catch (err: any) {
      setError(err?.message || 'Не удалось загрузить уведомления');
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    load();
    const timer = setInterval(() => load(true), 10000);
    const onRealtime = (event: Event) => {
      const type = (event as CustomEvent).detail?.type;
      if (type === 'notification.created' || type === 'friend.accepted' || type === 'friend.rejected' || type === 'user.blocked') {
        void load(true);
      }
    };
    window.addEventListener('convert:realtime', onRealtime);
    return () => {
      clearInterval(timer);
      window.removeEventListener('convert:realtime', onRealtime);
    };
  }, []);

  const groups = groupNotifications(items);

  const markAll = async () => {
    try {
      await notificationsAPI.markAllAsRead();
      setItems((prev) => prev.map((n) => ({ ...n, read: true })));
      onUnreadChange?.(0);
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось отметить уведомления');
    }
  };

  const dismissGroup = async (group: NotificationGroup) => {
    setPending((p) => ({ ...p, [group.key]: true }));
    try {
      await Promise.all(group.items.map((n) => notificationsAPI.delete(n.id).catch(() => undefined)));
      const removed = new Set(group.items.map((n) => n.id));
      const next = items.filter((n) => !removed.has(n.id));
      setItems(next);
      onUnreadChange?.(groupNotifications(next).filter((g) => g.items.some((n) => !n.read)).length);
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось скрыть уведомление');
    } finally {
      setPending((p) => ({ ...p, [group.key]: false }));
    }
  };

  const openGroup = async (group: NotificationGroup) => {
    const item = group.latest;
    const unreadItems = group.items.filter((n) => !n.read);
    if (unreadItems.length > 0) {
      void Promise.all(unreadItems.map((n) => notificationsAPI.markAsRead(n.id).catch(() => undefined)));
      const readIds = new Set(unreadItems.map((n) => n.id));
      const next = items.map((n) => (readIds.has(n.id) ? { ...n, read: true } : n));
      setItems(next);
      onUnreadChange?.(groupNotifications(next).filter((g) => g.items.some((n) => !n.read)).length);
    }
    if (item.type === 'friend_request' && item.fromUserId) { onOpenUser(item.fromUserId); return; }
    if (item.roomId) { onOpenRoom(item.roomId, item.messageId); return; }
    if (item.fromUserId) onOpenUser(item.fromUserId);
  };

  const acceptFriend = async (item: Notification) => {
    if (!item.fromUserId) return;
    setPending((p) => ({ ...p, [item.id]: true }));
    try {
      await usersAPI.acceptFriendRequest(`${item.fromUserId}:${user?.id || ''}`);
      toast.success('Заявка принята');
      onOpenUser(item.fromUserId);
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось принять заявку');
    } finally {
      setPending((p) => ({ ...p, [item.id]: false }));
    }
  };

  const rejectFriend = async (item: Notification) => {
    if (!item.fromUserId) return;
    setPending((p) => ({ ...p, [item.id]: true }));
    try {
      await usersAPI.rejectFriendRequest(`${item.fromUserId}:${user?.id || ''}`);
      await notificationsAPI.delete(item.id).catch(() => undefined);
      setItems((prev) => prev.filter((n) => n.id !== item.id));
      toast.success('Заявка отклонена');
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось отклонить заявку');
    } finally {
      setPending((p) => ({ ...p, [item.id]: false }));
    }
  };

  const unread = groups.filter((g) => g.items.some((n) => !n.read)).length;

  return (
    <>
      <div className="cv-sidebar__header">
        <div style={{ flex: 1, minWidth: 0 }}>
          <div className="cv-sidebar__title">Уведомления</div>
          <div className="cv-sidebar__subtitle">{unread > 0 ? `${unread} новых` : 'Вы всё прочитали'}</div>
        </div>
        <button type="button" className="cv-icon-btn" onClick={markAll} disabled={unread === 0} title="Отметить все прочитанными" aria-label="Отметить все прочитанными">
          <IconCheckCheck />
        </button>
      </div>
      {error && <div className="cv-error-banner" role="alert">{error}<button type="button" className="cv-btn cv-btn--ghost cv-btn--sm" onClick={() => load()}>Повторить</button></div>}
      <div className="cv-chatlist" style={{ paddingTop: 6 }}>
        {loading ? (
          Array.from({ length: 5 }).map((_, i) => (
            <div key={i} className="cv-skeleton-row"><div className="cv-skeleton" style={{ width: 38, height: 38, borderRadius: 12 }} /><div style={{ flex: 1, display: 'flex', flexDirection: 'column', gap: 7 }}><div className="cv-skeleton" style={{ height: 12, width: '58%' }} /><div className="cv-skeleton" style={{ height: 11, width: '86%' }} /></div></div>
          ))
        ) : items.length === 0 ? (
          <div className="cv-empty-list">
            <div className="cv-empty-list__icon"><IconInbox /></div>
            <strong>Уведомлений нет</strong>
            <span>Здесь появятся упоминания, заявки в друзья, приглашения в чаты и пропущенные звонки.</span>
          </div>
        ) : (
          groups.map((group) => {
            const item = group.latest;
            const meta = item.type === 'incoming_call' && group.count > 1
              ? { icon: <Phone />, title: group.count > 1 ? 'Пропущенные звонки' : 'Пропущенный звонок' }
              : (TYPE_META[item.type] || { icon: <IconBell />, title: 'Событие' });
            const actor = item.fromUsername || 'Пользователь';
            const friendRequest = group.type === 'friend_request' && item.fromUserId;
            const unreadGroup = group.items.some((n) => !n.read);
            return (
              <div
                key={group.key}
                role="button"
                tabIndex={0}
                className={`cv-notification ${unreadGroup ? 'is-unread' : ''}`}
                onClick={() => void openGroup(group)}
                onKeyDown={(e) => { if (e.key === 'Enter') void openGroup(group); }}
              >
                <span className="cv-notification__icon">{meta.icon}</span>
                <div style={{ flex: 1, minWidth: 0 }}>
                  <div className="cv-notification__title">
                    {meta.title} · {actor}
                    {group.type === 'incoming_call' && group.count > 1 && (
                      <span className="cv-badge-soft" style={{ marginLeft: 8 }}>{group.count}</span>
                    )}
                  </div>
                  <div className="cv-notification__text">
                    {group.type === 'friend_request' && 'хочет добавить вас в друзья'}
                    {group.type === 'friend_accepted' && 'принял(а) вашу заявку в друзья'}
                    {group.type === 'mention' && `${item.roomName ? `${item.roomName}: ` : ''}${item.content || 'Вас упомянули в сообщении'}`}
                    {group.type === 'reaction' && (item.content || 'Новая реакция на ваше сообщение')}
                    {group.type === 'room_invite' && `приглашает в «${item.roomName || 'чат'}»`}
                    {group.type === 'incoming_call' && (group.count > 1
                      ? `${pluralCalls(group.count)}${item.roomName ? ` · ${item.roomName}` : ''}`
                      : `звонил(а) вам${item.roomName ? ` · ${item.roomName}` : ''}`)}
                    {!TYPE_META[group.type] && (item.content || 'Новое событие')}
                  </div>
                  <div className="cv-notification__time">{timeLabel(item.createdAt)}</div>
                  {friendRequest && (
                    <div style={{ display: 'flex', gap: 6, marginTop: 8 }} onClick={(e) => e.stopPropagation()}>
                      <button type="button" className="cv-btn cv-btn--primary cv-btn--sm" disabled={Boolean(pending[group.key])} onClick={() => acceptFriend(item)}><Check style={{ width: 14, height: 14 }} /> Принять</button>
                      <button type="button" className="cv-btn cv-btn--soft cv-btn--sm" disabled={Boolean(pending[group.key])} onClick={() => rejectFriend(item)}><XIcon style={{ width: 14, height: 14 }} /> Отклонить</button>
                    </div>
                  )}
                </div>
                <button
                  type="button"
                  className="cv-icon-btn"
                  style={{ width: 28, height: 28 }}
                  aria-label="Скрыть уведомление"
                  disabled={Boolean(pending[group.key])}
                  onClick={(e) => { e.stopPropagation(); void dismissGroup(group); }}
                >
                  <Trash2 style={{ width: 14, height: 14 }} />
                </button>
              </div>
            );
          })
        )}
      </div>
    </>
  );
}
