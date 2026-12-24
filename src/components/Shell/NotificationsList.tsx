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

  const markAll = async () => {
    try {
      await notificationsAPI.markAllAsRead();
      setItems((prev) => prev.map((n) => ({ ...n, read: true })));
      onUnreadChange?.(0);
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось отметить уведомления');
    }
  };

  const dismiss = async (item: Notification) => {
    setPending((p) => ({ ...p, [item.id]: true }));
    try {
      await notificationsAPI.delete(item.id);
      setItems((prev) => prev.filter((n) => n.id !== item.id));
      if (!item.read) onUnreadChange?.(Math.max(0, items.filter((n) => !n.read).length - 1));
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось скрыть уведомление');
    } finally {
      setPending((p) => ({ ...p, [item.id]: false }));
    }
  };

  const open = async (item: Notification) => {
    if (!item.read) {
      notificationsAPI.markAsRead(item.id).catch(() => undefined);
      setItems((prev) => prev.map((n) => (n.id === item.id ? { ...n, read: true } : n)));
      onUnreadChange?.(Math.max(0, items.filter((n) => !n.read && n.id !== item.id).length));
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

  const unread = items.filter((n) => !n.read).length;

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
          items.map((item) => {
            const meta = TYPE_META[item.type] || { icon: <IconBell />, title: 'Событие' };
            const actor = item.fromUsername || 'Пользователь';
            const friendRequest = item.type === 'friend_request' && item.fromUserId;
            return (
              <div
                key={item.id}
                role="button"
                tabIndex={0}
                className={`cv-notification ${item.read ? '' : 'is-unread'}`}
                onClick={() => open(item)}
                onKeyDown={(e) => { if (e.key === 'Enter') open(item); }}
              >
                <span className="cv-notification__icon">{meta.icon}</span>
                <div style={{ flex: 1, minWidth: 0 }}>
                  <div className="cv-notification__title">{meta.title} · {actor}</div>
                  <div className="cv-notification__text">
                    {item.type === 'friend_request' && 'хочет добавить вас в друзья'}
                    {item.type === 'friend_accepted' && 'принял(а) вашу заявку в друзья'}
                    {item.type === 'mention' && `${item.roomName ? `${item.roomName}: ` : ''}${item.content || 'Вас упомянули в сообщении'}`}
                    {item.type === 'reaction' && (item.content || 'Новая реакция на ваше сообщение')}
                    {item.type === 'room_invite' && `приглашает в «${item.roomName || 'чат'}»`}
                    {item.type === 'incoming_call' && `звонил(а) вам${item.roomName ? ` · ${item.roomName}` : ''}`}
                    {!TYPE_META[item.type] && (item.content || 'Новое событие')}
                  </div>
                  <div className="cv-notification__time">{timeLabel(item.createdAt)}</div>
                  {friendRequest && (
                    <div style={{ display: 'flex', gap: 6, marginTop: 8 }} onClick={(e) => e.stopPropagation()}>
                      <button type="button" className="cv-btn cv-btn--primary cv-btn--sm" disabled={Boolean(pending[item.id])} onClick={() => acceptFriend(item)}><Check style={{ width: 14, height: 14 }} /> Принять</button>
                      <button type="button" className="cv-btn cv-btn--soft cv-btn--sm" disabled={Boolean(pending[item.id])} onClick={() => rejectFriend(item)}><XIcon style={{ width: 14, height: 14 }} /> Отклонить</button>
                    </div>
                  )}
                </div>
                <button
                  type="button"
                  className="cv-icon-btn"
                  style={{ width: 28, height: 28 }}
                  aria-label="Скрыть уведомление"
                  disabled={Boolean(pending[item.id])}
                  onClick={(e) => { e.stopPropagation(); dismiss(item); }}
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
