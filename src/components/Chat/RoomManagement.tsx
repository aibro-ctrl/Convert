import React, { useState, useEffect } from 'react';
import { Room, User, usersAPI, roomsAPI, messagesAPI, Message, RoomFeatures, DEFAULT_ROOM_FEATURES } from '../../utils/api';
import { useAuth } from '../../contexts/AuthContext';
import { Button } from '../ui/button';
import { Input } from '../ui/input';
import { Label } from '../ui/label';
import { Card, CardContent, CardHeader, CardTitle } from '../ui/card';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '../ui/dialog';
import { toast } from '../ui/sonner';
import { ArrowLeft, UserPlus, UserMinus, Pin, X, Trash2 } from '../ui/icons';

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
      <div className="h-full flex flex-col items-center justify-center">
        <p className="text-muted-foreground mb-4">У вас нет прав для управления этой комнатой</p>
        <Button onClick={onBack}>Назад</Button>
      </div>
    );
  }

  if (loading) {
    return (
      <div className="h-full flex items-center justify-center">
        <p>Загрузка...</p>
      </div>
    );
  }

  return (
    <div className="h-full flex flex-col">
      {/* Header */}
      <div className="border-b p-4 flex items-center gap-3 bg-background">
        <Button variant="ghost" size="icon" onClick={onBack}>
          <ArrowLeft className="w-5 h-5" />
        </Button>
        <h2>Управление комнатой</h2>
      </div>

      {/* Content */}
      <div className="flex-1 overflow-y-auto p-4 space-y-6">
        {/* Room Name */}
        <Card>
          <CardHeader>
            <CardTitle>Название комнаты</CardTitle>
          </CardHeader>
          <CardContent className="space-y-3">
            <div className="flex gap-2">
              <Input
                value={roomName}
                onChange={(e) => setRoomName(e.target.value)}
                placeholder="Название комнаты"
              />
              <Button onClick={handleUpdateRoomName} disabled={!roomName.trim() || roomName === room.name}>
                Сохранить
              </Button>
            </div>
          </CardContent>
        </Card>

        {/* Native room helper modules (formerly Telegram bot features) */}
        {room.type !== 'dm' && !room.is_favorites && (
          <Card>
            <CardHeader>
              <CardTitle>Помощник комнаты</CardTitle>
            </CardHeader>
            <CardContent className="space-y-3">
              <p className="text-sm text-muted-foreground">
                {canConfigure
                  ? 'Включите нужные возможности. Создатель комнаты и назначенные помощники управляют ими в любой момент.'
                  : 'Опции включает создатель комнаты или его помощники.'}
              </p>
              {([
                ['games', 'Игры', 'Анаграммы, викторина и «Крокодил» прямо в чате'],
                ['pets', 'Тамагочи', 'Питомец в профиле и питомцы в этом чате'],
                ['birthdays', 'Дни рождения', 'Поздравления участников в день рождения'],
                ['captcha', 'Капча', 'Новые участники подтверждают, что они не робот'],
                ['horoscope', 'Гороскоп', 'Ежедневный гороскоп по дате рождения'],
                ['secretSanta', 'Тайный Санта', 'Жеребьёвка и обмен пожеланиями'],
              ] as Array<[keyof RoomFeatures, string, string]>).map(([key, label, hint]) => (
                <div key={key} className="flex items-center justify-between gap-3 rounded-lg border p-3">
                  <div className="min-w-0">
                    <p className="font-medium">{label}</p>
                    <p className="text-xs text-muted-foreground">{hint}</p>
                  </div>
                  <button
                    type="button"
                    role="switch"
                    aria-checked={features[key]}
                    disabled={!canConfigure}
                    onClick={() => void toggleFeature(key)}
                    className={`relative h-6 w-11 shrink-0 rounded-full transition-colors disabled:opacity-50 ${features[key] ? 'bg-primary' : 'bg-muted'}`}
                  >
                    <span className={`absolute top-0.5 h-5 w-5 rounded-full bg-background shadow transition-transform ${features[key] ? 'translate-x-5' : 'translate-x-0.5'}`} />
                  </button>
                </div>
              ))}
            </CardContent>
          </Card>
        )}

        {/* Members Management */}
        <Card>
          <CardHeader>
            <CardTitle>Участники ({members.length})</CardTitle>
          </CardHeader>
          <CardContent className="space-y-3">
            {/* Search and add - скрываем для комнаты "Избранное" */}
            {!room.is_favorites && (
              <div className="space-y-2">
                <Label>Добавить участника</Label>
                <div className="flex gap-2">
                  <Input
                    value={searchQuery}
                    onChange={(e) => handleSearchChange(e.target.value)}
                    placeholder="Поиск пользователя..."
                    onKeyDown={(e) => e.key === 'Enter' && handleSearchUsers()}
                  />
                  <Button onClick={() => handleSearchUsers()}>
                    <UserPlus className="w-4 h-4" />
                  </Button>
                </div>
                
                {searchResults.length > 0 && (
                  <div className="border rounded-lg divide-y">
                    {searchResults.map((searchUser) => (
                      <div key={searchUser.id} className="flex items-center justify-between p-2">
                        <div>
                          <p>{searchUser.username}</p>
                          <p className="text-sm text-muted-foreground">{searchUser.email}</p>
                        </div>
                        <Button size="sm" onClick={() => handleAddMember(searchUser.id)}>
                          Добавить
                        </Button>
                      </div>
                    ))}
                  </div>
                )}
              </div>
            )}

            {/* Current members */}
            <div className="space-y-2">
              <Label>Текущие участники</Label>
              <div className="border rounded-lg divide-y max-h-64 overflow-y-auto">
                {members.map((member) => (
                  <div key={member.id} className="flex items-center justify-between p-2">
                    <div>
                      <p>{member.username}</p>
                      <p className="text-xs text-muted-foreground">
                        {memberRoles[member.id] === 'owner' && '👑 Создатель'}
                        {memberRoles[member.id] === 'admin' && '🤝 Помощник'}
                        {memberRoles[member.id] === 'moderator' && '🛡️ Модератор'}
                        {(!memberRoles[member.id] || memberRoles[member.id] === 'member') && (member.role === 'admin' ? '👑 Админ' : member.role === 'moderator' ? '🛡️ Модератор' : member.role === 'vip' ? '⭐ VIP' : '👤 Участник')}
                      </p>
                    </div>
                    <div className="flex items-center gap-1">
                      {canConfigure && member.id !== room.created_by && member.id !== user?.id && memberRoles[member.id] !== 'owner' && (
                        memberRoles[member.id] === 'admin' ? (
                          <Button size="sm" variant="outline" onClick={() => void changeMemberRole(member.id, 'member')}>Снять помощника</Button>
                        ) : (
                          <Button size="sm" variant="outline" onClick={() => void changeMemberRole(member.id, 'admin')}>Назначить помощником</Button>
                        )
                      )}
                      {member.id !== room.created_by && member.id !== user?.id && (
                        <Button
                          size="sm"
                          variant="outline"
                          onClick={() => handleRemoveMember(member.id)}
                        >
                          <UserMinus className="w-4 h-4" />
                        </Button>
                      )}
                    </div>
                  </div>
                ))}
              </div>
            </div>
          </CardContent>
        </Card>

        {/* Pinned Messages */}
        <Card>
          <CardHeader>
            <CardTitle>Закрепленные сообщения</CardTitle>
          </CardHeader>
          <CardContent>
            {pinnedMessages.length > 0 ? (
              <div className="space-y-2">
                {pinnedMessages.map((msg) => {
                  // Функция для форматирования контента закрепленного сообщения
                  const formatPinnedContent = (message: Message): string => {
                    const messageType = message.type;
                    
                    // Проверка типа сообщения (приоритет)
                    if (messageType === 'video') {
                      return '🎥 Видео';
                    }
                    if (messageType === 'voice' || messageType === 'audio') {
                      return '🎤 Голосовое';
                    }
                    
                    const content = message.content;
                    
                    // Проверка на markdown изображение
                    if (content.startsWith('![') && content.includes('](')) {
                      return '🖼️ Изображение';
                    }
                    
                    // Проверка на URL медиа (любой хост)
                    if (content.startsWith('http://') || content.startsWith('https://')) {
                      // Проверяем по пути в URL
                      if (content.includes('/voice/') || content.includes('/audio/') || content.includes('voice') || content.includes('audio')) {
                        return '🎤 Голосовое';
                      }
                      if (content.includes('/video/') || content.includes('video')) {
                        return '🎥 Видео';
                      }
                      if (content.includes('/images/') || content.includes('/image/') || content.includes('images') || content.includes('image')) {
                        return '🖼️ Изображение';
                      }
                      // Если это просто URL без явного типа, показываем как файл
                      if (content.includes('/storage/v1/object/')) {
                        return '📎 Файл';
                      }
                    }
                    
                    // Обычный текст - обрезаем до 100 символов
                    return content.length > 100 ? content.substring(0, 100) + '...' : content;
                  };

                  return (
                    <div key={msg.id} className="border rounded-lg p-3 flex items-start justify-between">
                      <div className="flex-1">
                        <p className="text-sm text-muted-foreground">{msg.sender_username}</p>
                        <p className="text-sm">{formatPinnedContent(msg)}</p>
                      </div>
                      <Button 
                        size="sm" 
                        variant="ghost" 
                        onClick={async () => {
                          try {
                            await roomsAPI.unpinMessage(room.id, msg.id);
                            toast.success('Сообщение откреплено');
                            loadRoomData();
                          } catch (error: any) {
                            toast.error(error.message || 'Ошибка открепления');
                          }
                        }}
                      >
                        <X className="w-4 h-4" />
                      </Button>
                    </div>
                  );
                })}
              </div>
            ) : (
              <p className="text-sm text-muted-foreground">Нет закрепленных сообщений</p>
            )}
          </CardContent>
        </Card>

        {/* Danger Zone */}
        <Card className="border-destructive">
          <CardHeader>
            <CardTitle className="text-destructive">Опасная зона</CardTitle>
          </CardHeader>
          <CardContent className="space-y-3">
            <Button
              variant="outline"
              className="w-full justify-start text-destructive border-destructive hover:bg-destructive/10"
              onClick={handleClearHistory}
            >
              <Trash2 className="w-4 h-4 mr-2" />
              Очистить историю чата
            </Button>
          </CardContent>
        </Card>
      </div>

      {/* Диалог подтверждения очистки истории */}
      <Dialog open={clearHistoryDialogOpen} onOpenChange={setClearHistoryDialogOpen}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>Очистить историю чата?</DialogTitle>
            <DialogDescription>
              Вы уверены, что хотите очистить всю историю чата "{room.name}"? 
              <br />
              Это действие необратимо. Все сообщения будут удалены.
            </DialogDescription>
          </DialogHeader>
          <div className="flex justify-end gap-2 mt-4">
            <Button variant="outline" onClick={() => setClearHistoryDialogOpen(false)}>
              Отмена
            </Button>
            <Button variant="destructive" onClick={confirmClearHistory}>
              Очистить
            </Button>
          </div>
        </DialogContent>
      </Dialog>
    </div>
  );
}
