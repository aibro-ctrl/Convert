import React, { useEffect, useMemo, useState } from 'react';
import { isAttachmentLike } from '../../utils/messagePreview';
import { Message, Room, messagesAPI, roomsAPI, usersAPI, fetchAPI } from '../../utils/api';
import { useAuth } from '../../contexts/AuthContext';
import { useCalls } from '../../contexts/CallContext';
import { useUiPreferences, formatBytes } from '../../contexts/UiPreferencesContext';
import { toast } from '../ui/sonner';
import { CvAvatar, formatLastSeen } from './ui';
import { fixMediaUrl } from '../../utils/urlFix';
import {
  IconArchive, IconBellOff, IconFileText, IconLink, IconMic, IconStar, IconSmartphone, IconInbox, IconMessageSquare,
} from '../ui/cv-icons';
import { Phone, Video, Pin, Trash2, X, User as UserIcon, UserPlus, Check } from '../ui/icons';
import { useFriendship } from '../../hooks/useFriendship';
import { BotRoomPanel } from '../Chat/BotRoomPanel';
import { ACHIEVEMENTS } from '../../utils/achievements';

interface InfoPanelProps {
  room: Room;
  onClose: () => void;
  onOpenUser?: (userId: string) => void;
  onRefresh: () => void;
  onLeft?: () => void;
  onJumpToMessage?: (messageId: string) => void;
}

type Tab = 'media' | 'files' | 'links' | 'voice';

const IMAGE_RE = /\.(png|jpe?g|gif|webp|bmp|avif)(\?|$)/i;
const URL_RE = /https?:\/\/[^\s<>"']+/gi;

function isImageMessage(m: Message): boolean {
  if (m.attachments?.some((a) => a.content_type.startsWith('image/'))) return true;
  if (/^!\[[^\]]*\]\([^)]+\)/.test(m.content)) return true;
  return IMAGE_RE.test(m.content) && /^(https?:|media:|\/api\/)/.test(m.content.trim());
}

export function InfoPanel({ room, onClose, onOpenUser, onRefresh, onLeft, onJumpToMessage }: InfoPanelProps) {
  const { user } = useAuth();
  const { startCall } = useCalls();
  const { prefs } = useUiPreferences();
  const [tab, setTab] = useState<Tab>('media');
  const [directAchievements, setDirectAchievements] = useState<Record<string, any>>({});
  const [messages, setMessages] = useState<Message[]>([]);
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState(false);

  const isDirect = room.type === 'dm';
  const isPublic = room.type === 'public';
  const isFavorites = Boolean(room.is_favorites);
  const members = room.members_info || [];
  const directUsername = isDirect ? members.find((m) => m.user_id === room.other_user_id)?.username : undefined;
  const directUserId = isDirect ? (room.other_user_id || room.other_user?.id || null) : null;
  const [directAddress, setDirectAddress] = useState<string | null>(room.other_user?.address || null);
  useEffect(() => {
    setDirectAddress(room.other_user?.address || null);
    if (!isDirect || !directUserId || room.other_user?.address) return;
    let cancelled = false;
    usersAPI.getById(directUserId)
      .then((res) => { if (!cancelled) setDirectAddress(res.user?.address || null); })
      .catch(() => undefined);
    return () => { cancelled = true; };
  }, [isDirect, directUserId, room.other_user?.address]);
  const friendship = useFriendship(directUserId, directAddress);
  const canModerate = user && ['admin', 'moderator'].includes(user.role);
  const myRole = room.member_roles?.[user?.id || ''];
  const canManage = canModerate || myRole === 'owner' || myRole === 'admin';

  useEffect(() => {
    let cancelled = false;
    setLoading(true);
    messagesAPI
      .get(room.id, 100)
      .then((res) => { if (!cancelled) setMessages((res.messages || []).filter((m) => !m.deleted)); })
      .catch(() => { if (!cancelled) setMessages([]); })
      .finally(() => { if (!cancelled) setLoading(false); });
    return () => { cancelled = true; };
  }, [room.id]);

  const media = useMemo(() => {
    const items: { url: string; messageId?: string }[] = [];
    for (const m of messages) {
      if (isImageMessage(m)) {
        const md = m.content.match(/^!\[[^\]]*\]\(([^)]+)\)/);
        items.push({ url: fixMediaUrl(m.attachments?.[0]?.url || md?.[1] || m.content), messageId: m.id });
      }
      for (const a of m.attachments || []) {
        if (a.content_type.startsWith('image/') && a.url) items.push({ url: fixMediaUrl(a.url), messageId: m.id });
      }
    }
    return items.filter((item, index, arr) => item.url && arr.findIndex((x) => x.url === item.url) === index);
  }, [messages]);

  const files = useMemo(() => {
    const items: Array<{ name: string; url: string; size?: number; type?: string }> = [];
    for (const m of messages) {
      for (const a of m.attachments || []) {
        if (!a.content_type.startsWith('image/') && !a.content_type.startsWith('video/') && !a.content_type.startsWith('audio/')) {
          items.push({ name: a.file_name, url: fixMediaUrl(a.url || ''), size: a.size_bytes, type: a.content_type });
        }
      }
    }
    return items.filter((item, index, arr) => item.url && arr.findIndex((x) => x.url === item.url) === index);
  }, [messages]);

  const links = useMemo(() => {
    const found = new Map<string, { url: string; messageId: string; sender: string; at: string }>();
    for (const m of messages) {
      if (isAttachmentLike(m)) continue;
      for (const match of m.content.matchAll(URL_RE)) {
        const url = match[0].replace(/[).,;!]+$/, '');
        if (!found.has(url)) found.set(url, { url, messageId: m.id, sender: m.sender_display_name || m.sender_username, at: m.created_at });
      }
    }
    return [...found.values()];
  }, [messages]);

  const voices = useMemo(
    () => messages.filter((m) => m.type === 'voice' || m.type === 'audio' || m.attachments?.some((a) => a.content_type.startsWith('audio/'))),
    [messages],
  );

  const runAction = async (action: () => Promise<unknown>, successMessage: string) => {
    setBusy(true);
    try {
      await action();
      toast.success(successMessage);
      onRefresh();
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось выполнить действие');
    } finally {
      setBusy(false);
    }
  };

  const toggleMute = () => runAction(() => roomsAPI.mute(room.id, !room.is_muted), room.is_muted ? 'Уведомления включены' : 'Уведомления отключены');
  const togglePin = () => runAction(() => roomsAPI.setPreferences(room.id, { pinned: !room.is_pinned }), room.is_pinned ? 'Чат откреплён' : 'Чат закреплён');
  const toggleArchive = () => runAction(() => roomsAPI.setPreferences(room.id, { archived: !room.is_archived }), room.is_archived ? 'Чат возвращён из архива' : 'Чат в архиве');

  const leaveOrDelete = async () => {
    const text = isDirect
      ? 'Удалить чат из списка? История сохранится, и диалог можно будет открыть снова.'
      : isPublic
        ? 'Покинуть этот чат?'
        : 'Удалить чат для всех участников? Это действие необратимо.';
    if (!window.confirm(text)) return;
    setBusy(true);
    try {
      await roomsAPI.delete(room.id);
      toast.success(isDirect ? 'Чат удалён из списка' : 'Чат удалён');
      onRefresh();
      onLeft?.();
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось выполнить действие');
    } finally {
      setBusy(false);
    }
  };

  useEffect(() => {
    if (!isDirect || !directUserId) { setDirectAchievements({}); return; }
    let cancelled = false;
    fetchAPI(`/achievements/users/${directUserId}`)
      .then((data: any) => { if (!cancelled) setDirectAchievements(data?.achievements || {}); })
      .catch(() => { if (!cancelled) setDirectAchievements({}); });
    return () => { cancelled = true; };
  }, [isDirect, directUserId]);

  const title = isFavorites ? 'Избранное' : room.name;
  const subtitle = isDirect
    ? formatLastSeen(room.other_user_last_seen, room.other_user_online, prefs.showOnlineStatus)
    : isFavorites
      ? 'Личные заметки и сохранённые сообщения'
      : `${members.length || room.members.length} участников · ${isPublic ? 'публичный чат' : 'приватный чат'}`;

  return (
    <aside className="cv-info" aria-label="Информация о чате">
      <div className="cv-info__header">
        <div className="cv-info__title">Информация</div>
        <button type="button" className="cv-icon-btn" onClick={onClose} aria-label="Закрыть панель" title="Закрыть (Esc)">
          <X />
        </button>
      </div>
      <div className="cv-info__scroll">
        <div className="cv-info__hero">
          <CvAvatar
            name={title}
            src={isFavorites ? undefined : room.avatar_url}
            seed={isDirect ? room.other_user_id || room.id : room.id}
            size="xl"
            group={!isDirect && !isFavorites}
            online={isDirect && room.other_user_online}
          />
          <div className="cv-info__name">{title}{room.is_favorites && <IconStar style={{ display: 'inline', width: 15, height: 15, marginLeft: 6, color: 'var(--cv-accent)' }} />}</div>
          <div className={`cv-info__status ${isDirect && room.other_user_online ? 'is-online' : ''}`}>{subtitle}</div>
          {directUsername && <div className="cv-info__status" style={{ color: 'var(--cv-text-3)' }}>@{directUsername}</div>}
          {isDirect && room.other_user_status && <div className="cv-info__status">«{room.other_user_status}»</div>}
          {room.description && <div className="cv-info__status" style={{ maxWidth: 280 }}>{room.description}</div>}

          {!isFavorites && (
            <div className="cv-info__actions">
              {isDirect && room.other_user_id && (
                <button type="button" className="cv-action-tile" onClick={() => onOpenUser?.(room.other_user_id!)}>
                  <UserIcon /> Профиль
                </button>
              )}
              <button type="button" className="cv-action-tile" disabled={busy || Boolean(user?.banned)} onClick={() => startCall(room.id, room.name, 'audio')}>
                <Phone /> Звонок
              </button>
              <button type="button" className="cv-action-tile" disabled={busy || Boolean(user?.banned)} onClick={() => startCall(room.id, room.name, 'video')}>
                <Video /> Видео
              </button>
              <button type="button" className="cv-action-tile" onClick={toggleMute} disabled={busy}>
                {room.is_muted ? <IconBellOff /> : <IconBellOff />} {room.is_muted ? 'Вкл. звук' : 'Без звука'}
              </button>
            </div>
          )}
          {isDirect && directUserId && friendship.status !== 'friend' && friendship.status !== 'loading' && (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 8, width: '100%', maxWidth: 280, marginTop: 12 }}>
              {friendship.status === 'none' && (
                <button type="button" className="cv-btn cv-btn--primary cv-btn--block" disabled={friendship.busy} onClick={() => void friendship.sendRequest()}>
                  <UserPlus className="w-4 h-4" /> Добавить в друзья
                </button>
              )}
              {friendship.status === 'outgoing' && (
                <button type="button" className="cv-btn cv-btn--soft cv-btn--block" disabled>
                  <Check className="w-4 h-4" /> Заявка отправлена
                </button>
              )}
              {friendship.status === 'incoming' && (
                <>
                  <button type="button" className="cv-btn cv-btn--primary cv-btn--block" disabled={friendship.busy} onClick={() => void friendship.acceptRequest()}>
                    <Check className="w-4 h-4" /> Принять заявку в друзья
                  </button>
                  <button type="button" className="cv-btn cv-btn--ghost cv-btn--block" disabled={friendship.busy} onClick={() => void friendship.rejectRequest()}>
                    Отклонить
                  </button>
                </>
              )}
            </div>
          )}
          {isDirect && directUserId && friendship.status === 'friend' && (
            <div className="cv-badge-soft is-ok" style={{ marginTop: 10 }}>В друзьях</div>
          )}
        </div>

        {isDirect && directUserId && (
          <div className="cv-info__section">
            {(() => {
              const unlocked = ACHIEVEMENTS.filter((a) => directAchievements[a.id]?.isUnlocked);
              const rarityColor: Record<string, string> = {
                common: '#4f8ff7', rare: '#9b6cf6', epic: '#f0a92e', legendary: '#f05a7a',
              };
              return (
                <>
                  <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 8 }}>
                    <div className="cv-info__section-title" style={{ marginBottom: 0 }}>Достижения</div>
                    <span className="cv-role-pill">{unlocked.length} / {ACHIEVEMENTS.length}</span>
                  </div>
                  {unlocked.length === 0 ? (
                    <div className="cv-empty-inline" style={{ padding: '8px 0' }}>Пока нет открытых достижений</div>
                  ) : (
                    <div style={{ display: 'grid', gap: 6 }}>
                      {unlocked.slice(0, 6).map((a) => {
                        const color = rarityColor[a.rarity] || rarityColor.common;
                        return (
                          <div key={a.id} style={{ display: 'flex', alignItems: 'center', gap: 10, padding: '7px 9px', borderRadius: 13, background: 'var(--cv-surface-2, var(--cv-hover))', border: '1px solid var(--cv-border)' }}>
                            <div style={{ width: 36, height: 36, borderRadius: 11, display: 'grid', placeItems: 'center', fontSize: 18, flexShrink: 0, background: `color-mix(in srgb, ${color} 18%, transparent)`, boxShadow: `inset 0 0 0 1px color-mix(in srgb, ${color} 32%, transparent)` }}>
                              {a.icon}
                            </div>
                            <div style={{ minWidth: 0, flex: 1 }}>
                              <div style={{ fontSize: 13.5, fontWeight: 650, color: 'var(--cv-text)', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{a.name}</div>
                              <div style={{ fontSize: 11.5, color: 'var(--cv-text-3)', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{a.description}</div>
                            </div>
                          </div>
                        );
                      })}
                      {unlocked.length > 6 && (
                        <button type="button" className="cv-profile-link" style={{ alignSelf: 'flex-start', marginTop: 2 }} onClick={() => onOpenUser?.(directUserId)}>
                          Ещё {unlocked.length - 6} достижений — открыть профиль
                        </button>
                      )}
                    </div>
                  )}
                </>
              );
            })()}
          </div>
        )}

        {!isFavorites && (
          <div className="cv-info__section">
            <div className="cv-info__section-title">Чат</div>
            <button type="button" className="cv-row is-clickable" style={{ padding: '9px 6px', width: '100%', background: 'transparent', border: 0, color: 'inherit', font: 'inherit', textAlign: 'left', borderRadius: 10 }} onClick={togglePin} disabled={busy}>
              <Pin style={{ width: 17, height: 17, color: 'var(--cv-text-2)' }} />
              <span className="cv-row__main" style={{ fontSize: 13.5, fontWeight: 550 }}>{room.is_pinned ? 'Открепить чат' : 'Закрепить чат'}</span>
            </button>
            <button type="button" className="cv-row is-clickable" style={{ padding: '9px 6px', width: '100%', background: 'transparent', border: 0, color: 'inherit', font: 'inherit', textAlign: 'left', borderRadius: 10 }} onClick={toggleArchive} disabled={busy}>
              <IconArchive style={{ width: 17, height: 17, color: 'var(--cv-text-2)' }} />
              <span className="cv-row__main" style={{ fontSize: 13.5, fontWeight: 550 }}>{room.is_archived ? 'Вернуть из архива' : 'Архивировать'}</span>
            </button>
            {!isDirect && canManage && (
              <button type="button" className="cv-row is-clickable" style={{ padding: '9px 6px', width: '100%', background: 'transparent', border: 0, color: 'var(--cv-danger)', font: 'inherit', textAlign: 'left', borderRadius: 10 }} onClick={leaveOrDelete} disabled={busy}>
                <Trash2 style={{ width: 17, height: 17 }} />
                <span className="cv-row__main" style={{ fontSize: 13.5, fontWeight: 550 }}>Удалить чат</span>
              </button>
            )}
          </div>
        )}

        {!isFavorites && (
          <div className="cv-info__section">
            <div className="cv-info__section-title">Общее содержимое</div>
            <div className="cv-tabs" role="tablist">
              {([
                ['media', 'Медиа', media.length],
                ['files', 'Файлы', files.length],
                ['links', 'Ссылки', links.length],
                ['voice', 'Голос', voices.length],
              ] as [Tab, string, number][]).map(([key, label, count]) => (
                <button key={key} type="button" role="tab" aria-selected={tab === key} className={`cv-tab ${tab === key ? 'is-active' : ''}`} onClick={() => setTab(key)}>
                  {label}{count > 0 ? ` ${count}` : ''}
                </button>
              ))}
            </div>

            {loading ? (
              <div className="cv-media-grid">{Array.from({ length: 6 }).map((_, i) => <div key={i} className="cv-skeleton" style={{ aspectRatio: '1', borderRadius: 9 }} />)}</div>
            ) : tab === 'media' ? (
              media.length === 0 ? <div className="cv-empty-inline"><IconInbox style={{ width: 22, height: 22, display: 'block', margin: '0 auto 6px' }} />В этом чате пока нет изображений</div> : (
                <div className="cv-media-grid">
                  {media.map((item) => (
                    <a key={item.url} href={item.url} target="_blank" rel="noreferrer" title="Открыть изображение" onClick={(e) => { if (item.messageId && onJumpToMessage) { e.preventDefault(); onJumpToMessage(item.messageId); } }}>
                      <img src={item.url} alt="" loading="lazy" />
                    </a>
                  ))}
                </div>
              )
            ) : tab === 'files' ? (
              files.length === 0 ? <div className="cv-empty-inline"><IconFileText style={{ width: 22, height: 22, display: 'block', margin: '0 auto 6px' }} />Файлов нет</div> : (
                files.map((file) => (
                  <a key={file.url} className="cv-file-row" href={file.url} target="_blank" rel="noreferrer">
                    <span className="cv-file-row__icon"><IconFileText /></span>
                    <span style={{ flex: 1, minWidth: 0 }}>
                      <span className="cv-file-row__name" style={{ display: 'block' }}>{file.name}</span>
                      <span className="cv-file-row__meta">{formatBytes(file.size)}{file.size ? ' · ' : ''}{file.type?.split('/').pop()}</span>
                    </span>
                  </a>
                ))
              )
            ) : tab === 'links' ? (
              links.length === 0 ? <div className="cv-empty-inline"><IconLink style={{ width: 22, height: 22, display: 'block', margin: '0 auto 6px' }} />Ссылок нет</div> : (
                links.map((link) => (
                  <a key={link.url} className="cv-file-row" href={link.url} target="_blank" rel="noreferrer">
                    <span className="cv-file-row__icon"><IconLink /></span>
                    <span style={{ flex: 1, minWidth: 0 }}>
                      <span className="cv-file-row__name" style={{ display: 'block' }}>{link.url.replace(/^https?:\/\//, '')}</span>
                      <span className="cv-file-row__meta">{link.sender}</span>
                    </span>
                  </a>
                ))
              )
            ) : (
              voices.length === 0 ? <div className="cv-empty-inline"><IconMic style={{ width: 22, height: 22, display: 'block', margin: '0 auto 6px' }} />Голосовых сообщений нет</div> : (
                voices.map((message) => (
                  <button key={message.id} type="button" className="cv-file-row" style={{ width: '100%', border: 0, background: 'transparent', font: 'inherit', textAlign: 'left' }} onClick={() => { if (onJumpToMessage) onJumpToMessage(message.id); else onClose(); }}>
                    <span className="cv-file-row__icon"><IconMic /></span>
                    <span style={{ flex: 1, minWidth: 0 }}>
                      <span className="cv-file-row__name" style={{ display: 'block' }}>{message.sender_display_name || message.sender_username}</span>
                      <span className="cv-file-row__meta">{new Date(message.created_at).toLocaleString('ru-RU', { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' })}</span>
                    </span>
                  </button>
                ))
              )
            )}
          </div>
        )}

        {!isDirect && !isFavorites && members.length > 0 && (
          <div className="cv-info__section">
            <div className="cv-info__section-title">Участники · {members.length}</div>
            {members.map((member) => (
              <button key={member.user_id} type="button" className="cv-member-row" onClick={() => onOpenUser?.(member.user_id)}>
                <CvAvatar name={member.display_name || member.username} src={member.avatar_url} size="sm" seed={member.user_id} online={prefs.showOnlineStatus && member.is_online} />
                <span style={{ flex: 1, minWidth: 0 }}>
                  <span className="cv-member-row__name" style={{ display: 'block', whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis' }}>
                    {member.display_name || member.username}{member.user_id === user?.id ? ' (вы)' : ''}
                  </span>
                  <span className="cv-member-row__role">@{member.username}</span>
                </span>
                {member.role !== 'member' && (
                  <span className="cv-role-pill">{member.role === 'owner' ? 'Владелец' : member.role === 'admin' ? 'Админ' : 'Модератор'}</span>
                )}
              </button>
            ))}
          </div>
        )}

        <BotRoomPanel room={room} />

        {isFavorites && (
          <div className="cv-info__section">
            <div className="cv-empty-inline" style={{ textAlign: 'left', padding: '4px 2px' }}>
              <IconMessageSquare style={{ width: 18, height: 18, display: 'inline', verticalAlign: '-3px', marginRight: 6 }} />
              «Избранное» — это личный чат с самим собой: удобно сохранять заметки, ссылки и файлы. Другие пользователи его не видят.
            </div>
          </div>
        )}
      </div>
    </aside>
  );
}
