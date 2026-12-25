import React, { useState, useEffect } from 'react';
import { Room, User, usersAPI, roomsAPI, messagesAPI, Message, RoomFeatures, DEFAULT_ROOM_FEATURES } from '../../utils/api';
import { useAuth } from '../../contexts/AuthContext';
import { Button } from '../ui/button';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '../ui/dialog';
import { toast } from '../ui/sonner';
import { ArrowLeft, UserPlus, UserMinus, X, Trash2 } from '../ui/icons';

interface RoomManagementProps {
  room: Room;
  onBack: () => void;
}

export function RoomManagement({ room, onBack }: RoomManagementProps) {
  const { user } = useAuth();
  const [clearHistoryDialogOpen, setClearHistoryDialogOpen] = useState(false);
  const [roomName, setRoomName] = useState(room.name);
  const [members, setMembers] = useState<User[]>([]);
  const [pinnedMessages, setPinnedMessages] = useState<Message[]>([]);
  const [searchQuery, setSearchQuery] = useState('');
  const [searchResults, setSearchResults] = useState<User[]>([]);
  const [loading, setLoading] = useState(true);
  const [features, setFeatures] = useState<RoomFeatures>({ ...DEFAULT_ROOM_FEATURES, ...(room.features || {}) });
  const [memberRoles, setMemberRoles] = useState<Record<string, string>>(room.member_roles || {});
  const searchTimeoutRef = React.useRef<NodeJS.Timeout | null>(null);

  const isAdmin = user?.role === 'admin';
  const isModerator = user?.role === 'moderator';
  const isCreator = room.created_by === user?.id;
  const myRoomRole = memberRoles[user?.id || ''] || (room.members_info || []).find((m) => m.user_id === user?.id)?.role;
  const canConfigure = myRoomRole === 'owner' || myRoomRole === 'admin' || isCreator;
  const canManage = canConfigure || isAdmin || isModerator;

  useEffect(() => {
    setFeatures({ ...DEFAULT_ROOM_FEATURES, ...(room.features || {}) });
    setMemberRoles(room.member_roles || {});
    loadRoomData();
  }, [room.id, room.features]);

  const toggleFeature = async (key: keyof RoomFeatures) => {
    try {
      const result = await roomsAPI.updateFeatures(room.id, { [key]: !features[key] });
      const next = { ...DEFAULT_ROOM_FEATURES, ...(result.room?.features || {}) };
      setFeatures(next);
      room.features = next;
      toast.success('Настройки помощника сохранены');
    } catch (error: any) {
      toast.error(error?.message || 'Не удалось изменить опции комнаты');
    }
  };

  const changeMemberRole = async (userId: string, role: string) => {
    try {
      await roomsAPI.changeMemberRole(room.id, userId, role);
      setMemberRoles((prev) => ({ ...prev, [userId]: role }));
      toast.success(role === 'admin' ? 'Назначен помощник' : 'Роль обновлена');
    } catch (error: any) {
      toast.error(error?.message || 'Не удалось изменить роль');
    }
  };

  const loadRoomData = async () => {
    try {
      // Загружаем участников: сначала используем members_info (работает и для федеративных),
      // затем добираем профили по id, не роняя весь список из-за одного недоступного пользователя.
      if (room.members_info && room.members_info.length > 0) {
        setMembers(room.members_info.map((m: any) => ({
          id: m.user_id,
          username: m.username,
          display_name: m.display_name,
          avatar_url: m.avatar_url,
          role: m.role || 'user',
          status: m.is_online ? 'online' : 'offline',
          created_at: new Date().toISOString(),
          email: '',
        })) as User[]);
      } else {
        const memberData = await Promise.all(
          room.members.map((memberId: string) => usersAPI.getById(memberId).catch(() => null)),
        );
        const loadedMembers = memberData.map((data) => data?.user).filter(Boolean) as User[];
        setMembers(loadedMembers);
      }

      // Загружаем историю закрепленных сообщений
      const pinnedIds = room.pinned_message_ids || (room.pinned_message_id ? [room.pinned_message_id] : []);
      if (pinnedIds.length > 0) {
        const messagesData = await messagesAPI.get(room.id);
        // Загружаем все закрепленные сообщения из истории
        const pinned = messagesData.messages.filter((msg: Message) => pinnedIds.includes(msg.id));
        // Сортируем по порядку в истории (последнее закрепленное - первое)
        const sortedPinned = pinnedIds
          .map(id => pinned.find(msg => msg.id === id))
          .filter(Boolean) as Message[];
        setPinnedMessages(sortedPinned);
      }
    } catch (error) {
      console.error('Failed to load room data:', error);
    } finally {
      setLoading(false);
    }
  };

  const handleUpdateRoomName = async () => {
    if (!roomName.trim() || roomName === room.name) return;

    try {
      const result = await roomsAPI.update(room.id, { name: roomName.trim() });
      room.name = result.room?.name || roomName.trim();
      setRoomName(room.name);
      toast.success('Название комнаты обновлено');
    } catch (error: any) {
      toast.error(error.message || 'Ошибка обновления названия');
    }
  };

  const handleSearchUsers = async (query?: string) => {
    const searchText = query ?? searchQuery;
    if (!searchText.trim() || searchText.length < 2) {
      setSearchResults([]);
      return;
    }

    try {
      const data = await usersAPI.search(searchText);
      // Фильтруем: исключаем себя и уже добавленных участников
      const users = data.users || [];
      setSearchResults(users.filter((u: User) => 
        u.id !== user?.id && !room.members.includes(u.id)
      ));
    } catch (error: any) {
      console.error('Ошибка поиска:', error);
      toast.error('Ошибка поиска');
      setSearchResults([]);
    }
  };

  // Debounce для поиска
  const handleSearchChange = (value: string) => {
    setSearchQuery(value);
    
    // Очищаем предыдущий таймер
    if (searchTimeoutRef.current) {
      clearTimeout(searchTimeoutRef.current);
    }
    
    // Устанавливаем новый таймер
    searchTimeoutRef.current = setTimeout(() => {
      if (value.trim().length >= 2) {
        handleSearchUsers(value);
      } else {
        setSearchResults([]);
      }
    }, 300);
  };

  const handleAddMember = async (userId: string) => {
    try {
      await roomsAPI.invite(room.id, userId);
      toast.success('Участник добавлен');
      setSearchQuery('');
      setSearchResults([]);
      loadRoomData();
    } catch (error: any) {
      toast.error(error.message || 'Ошибка добавления участника');
    }
  };

  const handleRemoveMember = async (userId: string) => {
    if (!confirm('Удалить участника из комнаты?')) return;

    try {
      await roomsAPI.removeMember(room.id, userId);
      setMembers(prev => prev.filter(m => m.id !== userId));
      toast.success('Участник удалён');
    } catch (error: any) {
      toast.error(error.message || 'Ошибка удаления участника');
    }
  };

  const handleUnpinMessage = async () => {
    try {
      await roomsAPI.unpinMessage(room.id);
      toast.success('Сообщение откреплено');
      setPinnedMessages([]);
    } catch (error: any) {
      toast.error(error.message || 'Ошибка открепления');
    }
  };

  const handleClearHistory = () => {
    setClearHistoryDialogOpen(true);
  };

  const confirmClearHistory = async () => {
    try {
      await roomsAPI.clearHistory(room.id);
      setPinnedMessages([]);
      toast.success('История чата очищена');
      setClearHistoryDialogOpen(false);
    } catch (error: any) {
      toast.error(error.message || 'Ошибка очистки истории');
      setClearHistoryDialogOpen(false);
    }
  };

  if (!canManage) {
    return (
      <div className="cv-settings is-mobile-detail">
        <div className="cv-settings__content">
          <div className="cv-settings__topbar">
            <button type="button" className="cv-settings__back" onClick={onBack} aria-label="Назад">
              <ArrowLeft className="w-5 h-5" />
            </button>
            <span className="cv-settings__topbar-title">Управление комнатой</span>
          </div>
          <div className="cv-settings__inner">
            <div className="cv-card"><div className="cv-card__pad">У вас нет прав для управления этой комнатой.</div></div>
          </div>
        </div>
      </div>
    );
  }

  if (loading) {
    return (
      <div className="cv-settings is-mobile-detail">
        <div className="cv-settings__content">
          <div className="cv-settings__topbar">
            <button type="button" className="cv-settings__back" onClick={onBack} aria-label="Назад">
              <ArrowLeft className="w-5 h-5" />
            </button>
            <span className="cv-settings__topbar-title">Управление комнатой</span>
          </div>
          <div className="cv-settings__inner"><div className="cv-card"><div className="cv-card__pad">Загрузка…</div></div></div>
        </div>
      </div>
    );
  }

  const modules: Array<[keyof RoomFeatures, string, string, string]> = [
    ['assistant', '🤖', 'Помощник комнаты', 'Полное отключение всех функций помощника в этом чате'],
    ['games', '🎮', 'Игры', 'Анаграммы, викторина и «Крокодил» прямо в чате'],
    ['pets', '🐾', 'Тамагочи', 'Питомец в профиле'],
    ['birthdays', '🎂', 'Дни рождения', 'Поздравления участников в день рождения'],
    ['captcha', '🛡️', 'Капча', 'Новые участники подтверждают, что они не робот'],
    ['horoscope', '🔮', 'Гороскоп', 'Ежедневный гороскоп по дате рождения'],
    ['secretSanta', '🎅', 'Тайный Санта', 'Жеребьёвка и обмен пожеланиями'],
  ];

  const formatPinnedContent = (message: Message): string => {
    if (message.type === 'video') return '🎥 Видео';
    if (message.type === 'voice' || message.type === 'audio') return '🎤 Голосовое';
    const content = message.content || '';
    if (content.startsWith('![') && content.includes('](')) return '🖼️ Изображение';
    if (content.startsWith('http://') || content.startsWith('https://')) {
      if (content.includes('/voice/') || content.includes('/audio/')) return '🎤 Голосовое';
      if (content.includes('/video/')) return '🎥 Видео';
      if (content.includes('/image/') || content.includes('/images/')) return '🖼️ Изображение';
      return '📎 Файл';
    }
    return content.length > 100 ? content.substring(0, 100) + '…' : content;
  };

  return (
    <div className="cv-settings is-mobile-detail">
      <div className="cv-settings__content">
        <div className="cv-settings__topbar">
          <button type="button" className="cv-settings__back" onClick={onBack} aria-label="Назад">
            <ArrowLeft className="w-5 h-5" />
          </button>
          <span className="cv-settings__topbar-title">Управление комнатой</span>
        </div>
        <div className="cv-settings__inner">
          <div className="cv-settings__heading">
            <div>
              <h2>{room.name || 'Комната'}</h2>
              <p>Название, помощник комнаты, участники и оформление</p>
            </div>
          </div>

          <div className="cv-card">
            <div className="cv-card__header">Название комнаты</div>
            <div className="cv-card__pad" style={{ display: 'flex', gap: 10, alignItems: 'center' }}>
              <input
                className="cv-input"
                value={roomName}
                onChange={(e) => setRoomName(e.target.value)}
                placeholder="Название комнаты"
                onKeyDown={(e) => e.key === 'Enter' && void handleUpdateRoomName()}
              />
              <button type="button" className="cv-btn cv-btn--primary" onClick={() => void handleUpdateRoomName()} disabled={!roomName.trim() || roomName === room.name}>
                Сохранить
              </button>
            </div>
          </div>

          {room.type !== 'dm' && !room.is_favorites && (
            <div className="cv-card">
              <div className="cv-card__header">Помощник комнаты</div>
              <div className="cv-card__pad">
                <p className="cv-field__hint" style={{ marginBottom: 8 }}>
                  {canConfigure
                    ? 'Включайте нужные возможности. Создатель комнаты и назначенные помощники управляют ими в любой момент.'
                    : 'Опции включает создатель комнаты или его помощники.'}
                </p>
                <div>
                  {modules.map(([key, icon, label, hint]) => (
                    <div key={key} className="cv-row" style={{ paddingTop: 11, paddingBottom: 11 }}>
                      <div style={{ width: 38, height: 38, borderRadius: 12, background: 'var(--cv-surface-2, var(--cv-hover))', display: 'grid', placeItems: 'center', fontSize: 18, flexShrink: 0 }}>{icon}</div>
                      <div className="cv-row__main" style={{ marginLeft: 12, opacity: key !== 'assistant' && !features.assistant ? 0.45 : 1 }}>
                        <div className="cv-row__title">{label}</div>
                        <div className="cv-row__desc">{hint}</div>
                      </div>
                      <div className="cv-row__control">
                        <button
                          type="button"
                          role="switch"
                          aria-label={label}
                          aria-checked={features[key]}
                          disabled={!canConfigure || (key !== 'assistant' && !features.assistant)}
                          onClick={() => void toggleFeature(key)}
                          className="cv-switch"
                          title={features[key] ? 'Включено' : 'Выключено'}
                        />
                      </div>
                    </div>
                  ))}
                </div>
              </div>
            </div>
          )}

          <div className="cv-card">
            <div className="cv-card__header">Участники ({members.length})</div>
            <div className="cv-card__pad" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              {!room.is_favorites && (
                <>
                  <div style={{ display: 'flex', gap: 8 }}>
                    <input
                      className="cv-input"
                      value={searchQuery}
                      onChange={(e) => handleSearchChange(e.target.value)}
                      placeholder="Найти пользователя для приглашения…"
                      onKeyDown={(e) => e.key === 'Enter' && void handleSearchUsers()}
                    />
                    <button type="button" className="cv-btn cv-btn--soft" onClick={() => void handleSearchUsers()} aria-label="Найти пользователя">
                      <UserPlus className="w-4 h-4" />
                    </button>
                  </div>
                  {searchResults.length > 0 && (
                    <div className="cv-card" style={{ boxShadow: 'none' }}>
                      {searchResults.map((searchUser) => (
                        <div key={searchUser.id} className="cv-row" style={{ padding: '8px 12px' }}>
                          <div className="cv-row__main">
                            <div className="cv-row__title">{searchUser.display_name || searchUser.username}</div>
                            <div className="cv-row__desc">@{searchUser.username}</div>
                          </div>
                          <div className="cv-row__control">
                            <button type="button" className="cv-btn cv-btn--primary cv-btn--sm" onClick={() => void handleAddMember(searchUser.id)}>Добавить</button>
                          </div>
                        </div>
                      ))}
                    </div>
                  )}
                </>
              )}

              <div style={{ maxHeight: 320, overflowY: 'auto' }}>
                {members.map((member) => {
                  const role = memberRoles[member.id] || 'member';
                  const roleText = role === 'owner' ? '👑 Создатель' : role === 'admin' ? '🤝 Помощник' : role === 'moderator' ? '🛡️ Модератор' : (member.role === 'admin' ? '👑 Админ' : member.role === 'moderator' ? '🛡️ Модератор' : member.role === 'vip' ? '⭐ VIP' : '👤 Участник');
                  const isBot = member.is_bot || member.username === 'convert_bot';
                  return (
                    <div key={member.id} className="cv-row" style={{ paddingTop: 8, paddingBottom: 8 }}>
                      <div className="cv-row__main">
                        <div className="cv-row__title">{member.display_name || member.username}{isBot ? ' · 🤖 Бот' : ''}</div>
                        <div className="cv-row__desc">@{member.username} · {roleText}</div>
                      </div>
                      <div className="cv-row__control" style={{ gap: 6 }}>
                        {canConfigure && !isBot && member.id !== room.created_by && member.id !== user?.id && role !== 'owner' && (
                          role === 'admin'
                            ? <button type="button" className="cv-btn cv-btn--soft cv-btn--sm" onClick={() => void changeMemberRole(member.id, 'member')}>Снять помощника</button>
                            : <button type="button" className="cv-btn cv-btn--soft cv-btn--sm" onClick={() => void changeMemberRole(member.id, 'admin')}>Назначить помощником</button>
                        )}
                        {!isBot && member.id !== room.created_by && member.id !== user?.id && (
                          <button type="button" className="cv-btn cv-btn--danger cv-btn--sm" onClick={() => void handleRemoveMember(member.id)} aria-label="Удалить участника">
                            <UserMinus className="w-4 h-4" />
                          </button>
                        )}
                      </div>
                    </div>
                  );
                })}
              </div>
            </div>
          </div>

          <div className="cv-card">
            <div className="cv-card__header">Закреплённые сообщения</div>
            <div className="cv-card__pad">
              {pinnedMessages.length > 0 ? pinnedMessages.map((msg) => (
                <div key={msg.id} className="cv-row" style={{ paddingTop: 8, paddingBottom: 8 }}>
                  <div className="cv-row__main">
                    <div className="cv-row__title">{msg.sender_username}</div>
                    <div className="cv-row__desc">{formatPinnedContent(msg)}</div>
                  </div>
                  <div className="cv-row__control">
                    <button type="button" className="cv-btn cv-btn--ghost cv-btn--sm" onClick={async () => {
                      try {
                        await roomsAPI.unpinMessage(room.id, msg.id);
                        toast.success('Сообщение откреплено');
                        loadRoomData();
                      } catch (error: any) {
                        toast.error(error?.message || 'Ошибка открепления');
                      }
                    }} aria-label="Открепить"><X className="w-4 h-4" /></button>
                  </div>
                </div>
              )) : <p className="cv-field__hint">Нет закреплённых сообщений</p>}
            </div>
          </div>

          <div className="cv-card" style={{ borderColor: 'color-mix(in srgb, var(--cv-danger) 40%, var(--cv-border))' }}>
            <div className="cv-card__header" style={{ color: 'var(--cv-danger)' }}>Опасная зона</div>
            <div className="cv-card__pad">
              <button type="button" className="cv-btn cv-btn--danger cv-btn--block" onClick={handleClearHistory}>
                <Trash2 className="w-4 h-4" /> Очистить историю чата
              </button>
            </div>
          </div>
        </div>
      </div>

      <Dialog open={clearHistoryDialogOpen} onOpenChange={setClearHistoryDialogOpen}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>Очистить историю чата?</DialogTitle>
            <DialogDescription>
              Вы уверены, что хотите очистить всю историю чата "{room.name}"? Это действие необратимо.
            </DialogDescription>
          </DialogHeader>
          <div className="flex justify-end gap-2 mt-4">
            <Button variant="outline" onClick={() => setClearHistoryDialogOpen(false)}>Отмена</Button>
            <Button variant="destructive" onClick={confirmClearHistory}>Очистить</Button>
          </div>
        </DialogContent>
      </Dialog>
    </div>
  );
}
