import React, { useState, useEffect, useRef } from 'react';
import { useAuth } from '../../contexts/AuthContext';
import { User, usersAPI, Room, DirectMessage, roomsAPI, dmAPI, notificationsAPI, authStorage, botAPI } from '../../utils/api';
import { Button } from '../ui/button';
import { Input } from '../ui/input';
import { Label } from '../ui/label';
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '../ui/card';
import { Badge } from '../ui/badge';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '../ui/select';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '../ui/tabs';
import { Dialog, DialogContent, DialogHeader, DialogTitle } from '../ui/dialog';
import { toast } from '../ui/sonner';
import { User as UserIcon, Shield, Crown, Star, Ban, Volume2, VolumeX, ArrowLeft, MessageCircle, UserPlus, UserMinus, Users as UsersIcon, Bell, Settings, Eye, Upload, Image as ImageIcon, Trash2, Check, Phone, Video } from '../ui/icons';
import { ProfileSettings } from './ProfileSettings';
import { NotificationsPanel } from './NotificationsPanel';
import { compressImage } from '../../utils/imageCompression';
import { AchievementsPanel } from './AchievementsPanel';
import { ACHIEVEMENTS, UserAchievementData } from '../../utils/achievements';
import { fetchAPI } from '../../utils/api';
import { fixMediaUrl } from '../../utils/urlFix';
import { useAchievements } from '../../contexts/AchievementsContext';
import { useCalls } from '../../contexts/CallContext';

interface UserProfileProps {
  userId?: string; // Если указан, показываем профиль другого пользователя
  onBack?: () => void;
  onOpenChat?: (room: Room) => void;
  onOpenDM?: (dm: DirectMessage) => void;
  onViewUser?: (userId: string) => void;
  onNavigateToRoom?: (roomId: string, messageId?: string) => void;
  showFriendsTab?: boolean; // Показать вкладку друзей
}

export function UserProfile({ userId, onBack, onOpenChat, onOpenDM, onViewUser, onNavigateToRoom, showFriendsTab }: UserProfileProps) {
  const { user, signout, refreshUser } = useAuth();
  const { tracker } = useAchievements();
  const { startCall } = useCalls();
  const [viewedUser, setViewedUser] = useState<User | null>(null);
  const [friends, setFriends] = useState<User[]>([]);
  const [favoriteRoom, setFavoriteRoom] = useState<Room | null>(null);
  const [loading, setLoading] = useState(false);
  const [notificationCount, setNotificationCount] = useState(0);
  const [activeTab, setActiveTab] = useState('profile');
  const [pendingRequests, setPendingRequests] = useState<Record<string, boolean>>({});
  const [searchQuery, setSearchQuery] = useState('');
  const [searchResults, setSearchResults] = useState<User[]>([]);
  const [uploadingAvatar, setUploadingAvatar] = useState(false);
  const avatarInputRef = useRef<HTMLInputElement>(null);
  const [dmRooms, setDmRooms] = useState<Room[]>([]);
  const [dmUsers, setDmUsers] = useState<Record<string, User>>({});
  const [showAvatarModal, setShowAvatarModal] = useState(false);
  const [avatarModalUrl, setAvatarModalUrl] = useState<string | null>(null);
  const [showAvatarMenu, setShowAvatarMenu] = useState(false);
  const [achievementData, setAchievementData] = useState<UserAchievementData | null>(null);
  const [showAllAchievements, setShowAllAchievements] = useState(false);
  
  // Moderation states
  const [showMuteDialog, setShowMuteDialog] = useState(false);
  const [muteHours, setMuteHours] = useState(1);
  const [showBanDialog, setShowBanDialog] = useState(false);
  const [banHours, setBanHours] = useState(24);
  const [banRoomId, setBanRoomId] = useState('');
  const [showBlockDialog, setShowBlockDialog] = useState(false);
  const [showDeleteUserDialog, setShowDeleteUserDialog] = useState(false);
  const [showRemoveFriendDialog, setShowRemoveFriendDialog] = useState(false);
  const [callingKind, setCallingKind] = useState<'audio' | 'video' | null>(null);
  const [selectedFriendId, setSelectedFriendId] = useState<string | null>(null);
  const [botProfile, setBotProfile] = useState<any>(null);
  const [birthdayInput, setBirthdayInput] = useState('');
  const [horoscope, setHoroscope] = useState<any>(null);
  const [pet, setPet] = useState<any>(null);
  const [petName, setPetName] = useState('');
  const [petSpecies, setPetSpecies] = useState('cat');

  const isViewingOtherUser = !!userId && userId !== user?.id;
  const isAdmin = user?.role === 'admin';
  const isModerator = user?.role === 'moderator' || isAdmin;

  useEffect(() => {
    if (!user || (userId && userId !== user.id)) return;
    botAPI.profile().then((p) => {
      setBotProfile(p);
      setBirthdayInput(p?.birthday || '');
      return botAPI.horoscope(p?.zodiac || undefined);
    }).then((h) => setHoroscope(h)).catch(() => undefined);
    botAPI.pet().then((p) => setPet(p || null)).catch(() => undefined);
  }, [userId, user?.id]);

  useEffect(() => {
    if (userId && userId !== user?.id) {
      loadUserProfile(userId);
      loadAchievements(userId);
      
      // Обновляем профиль каждые 2 секунды для real-time статуса друзей
      const interval = setInterval(() => {
        loadUserProfile(userId);
      }, 2000);
      
      return () => clearInterval(interval);
    } else if (user && !userId) {
      // Загружаем достижения для своего профиля
      console.log('UserProfile: Loading achievements for own profile, userId:', user.id);
      loadAchievements(user.id);
    }
  }, [userId, user?.id]);

  // Закрыть меню аватара при клике вне его
  useEffect(() => {
    const handleClickOutside = (event: MouseEvent) => {
      if (showAvatarMenu) {
        const target = event.target as HTMLElement;
        if (!target.closest('.relative')) {
          setShowAvatarMenu(false);
        }
      }
    };

    document.addEventListener('mousedown', handleClickOutside);
    return () => document.removeEventListener('mousedown', handleClickOutside);
  }, [showAvatarMenu]);

  useEffect(() => {
    if (showFriendsTab) {
      loadFriends();
      loadDMRooms();
      loadFavorites();
      
      // Обновляем каждые 2 секунды для real-time эффекта
      const interval = setInterval(() => {
        loadFriends(); // Добавляем обновление списка друзей
        loadDMRooms();
        loadFavorites();
      }, 2000);
      
      return () => clearInterval(interval);
    }
  }, [showFriendsTab]);

  useEffect(() => {
    if (user && !showFriendsTab && !userId) {
      loadNotificationCount();
      // Refresh notification count every 30 seconds
      const interval = setInterval(loadNotificationCount, 30000);
      return () => clearInterval(interval);
    }
  }, [user, showFriendsTab, userId]);

  const loadNotificationCount = async () => {
    // Проверяем наличие токена перед запросом
    const token = authStorage.get('access_token');
    if (!token) {
      console.log('loadNotificationCount: No token available, skipping');
      return;
    }
    
    try {
      const data = await notificationsAPI.getAll();
      const unread = data.notifications?.filter((n: any) => !n.read).length || 0;
      setNotificationCount(unread);
    } catch (error: any) {
      console.error('Failed to load notification count:', error);
      // Не показываем ошибку пользователю, если это просто отсутствие токена
      if (error.message !== 'Request failed') {
        console.error('Notification error details:', error);
      }
    }
  };

  const loadAchievements = async (targetUserId: string) => {
    try {
      console.log('UserProfile: loadAchievements called for userId:', targetUserId);
      const data = await fetchAPI(`/achievements/${targetUserId}`);
      console.log('UserProfile: Achievements data received:', data);
      setAchievementData(data);
    } catch (error: any) {
      console.error('UserProfile: Error loading achievements:', error);
      // Устанавливаем пустые данные при ошибке
      setAchievementData({
        userId: targetUserId,
        achievements: {},
        lastUpdated: new Date().toISOString(),
      });
    }
  };

  const loadUserProfile = async (id: string) => {
    const isInitialLoad = !viewedUser; // Первая загрузка
    if (isInitialLoad) {
      setLoading(true);
    }
    
    try {
      const data = await usersAPI.getById(id);
      console.log('Loaded user profile:', {
        id: data.user.id,
        username: data.user.username,
        hasAvatar: !!(data.user as any).avatar,
        avatarUrl: (data.user as any).avatar?.substring(0, 80) + '...' || 'none'
      });
      setViewedUser(data.user);
      
      // Обновляем информацию о дружбе
      await refreshUser(); // Обновляем данные текущего пользователя
      
      // Проверяем наличие активного запроса в друзья
      if (user) {
        const isFriendNow = user.friends?.includes(id) || false;
        if (!isFriendNow) {
          try {
            const requestCheck = await usersAPI.checkFriendRequest(id);
            if (requestCheck.pending) {
              setPendingRequests(prev => ({ ...prev, [id]: true }));
            } else {
              // Убираем статус pending, если запрос больше не активен
              setPendingRequests(prev => {
                const updated = { ...prev };
                delete updated[id];
                return updated;
              });
            }
          } catch (error) {
            console.log('Error checking friend request:', error);
          }
        } else {
          // Если стали друзьями, убираем pending статус
          setPendingRequests(prev => {
            const updated = { ...prev };
            delete updated[id];
            return updated;
          });
        }
      }
    } catch (error: any) {
      if (isInitialLoad) {
        toast.error('Ошибка загрузки профиля');
        if (onBack) onBack();
      }
    } finally {
      if (isInitialLoad) {
        setLoading(false);
      }
    }
  };

  const loadFriends = async () => {
    try {
      const data = await usersAPI.getFriends();
      const friendsCount = data.friends?.length || 0;
      console.log('Loaded friends:', friendsCount, 'friends');
      if (data.friends && data.friends.length > 0) {
        console.log('Friends with avatars:', data.friends.filter((f: any) => f.avatar).length);
      }
      setFriends(data.friends || []);
      
      // Проверяем достижение "Чипс-крендель" при загрузке друзей (только для своего профиля)
      if (tracker && !userId) {
        await tracker.checkFriendsCount(friendsCount);
      }
    } catch (error: any) {
      console.error('Failed to load friends:', error);
    }
  };

  const loadDMRooms = async () => {
    try {
      const data = await roomsAPI.getAll();
      const dms = data.rooms.filter((room: Room) => room.type === 'dm');
      setDmRooms(dms);
      
      // Загружаем информацию о пользователях для каждого DM
      const userCache: Record<string, User> = {};
      for (const dm of dms) {
        if (dm.dm_participants && user) {
          const otherId = dm.dm_participants.find(id => id !== user.id);
          if (otherId && !userCache[otherId]) {
            try {
              const userData = await usersAPI.getById(otherId);
              userCache[otherId] = userData.user;
            } catch (error) {
              console.error(`Failed to load user ${otherId}:`, error);
            }
          }
        }
      }
      setDmUsers(userCache);
    } catch (error: any) {
      console.error('Failed to load DM rooms:', error);
    }
  };

  const loadFavorites = async () => {
    try {
      const data = await roomsAPI.getAll();
      const favorite = data.rooms.find((room: Room) => 
        room.name.includes('⭐ Избранное') || room.name.includes('Избранное')
      );
      setFavoriteRoom(favorite || null);
    } catch (error: any) {
      console.error('Failed to load favorites:', error);
    }
  };

  const getRoleIcon = (role: User['role']) => {
    switch (role) {
      case 'admin':
        return <Shield className="w-4 h-4 text-red-500" />;
      case 'moderator':
        return <Shield className="w-4 h-4 text-blue-500" />;
      case 'vip':
        return <Crown className="w-4 h-4 text-yellow-500" />;
      default:
        return <UserIcon className="w-4 h-4 text-gray-500" />;
    }
  };

  const getRoleLabel = (role: User['role']) => {
    switch (role) {
      case 'admin':
        return 'Администратор';
      case 'moderator':
        return 'Модератор';
      case 'vip':
        return 'VIP';
      default:
        return 'Пользователь';
    }
  };

  const handleUpdateRole = async (userId: string, newRole: User['role']) => {
    try {
      await usersAPI.updateRole(userId, newRole);
      toast.success('Роль изменена');
      await refreshUser();
      if (isViewingOtherUser) {
        loadUserProfile(userId);
      }
    } catch (error: any) {
      toast.error(error.message || 'Ошибка изменения роли');
    }
  };

  const handleMuteUser = async () => {
    if (!viewedUser) return;

    try {
      await usersAPI.mute(viewedUser.id, muteHours);
      toast.success(`Пользователь замучен на ${muteHours} ч.`);
      setShowMuteDialog(false);
      loadUserProfile(viewedUser.id);
    } catch (error: any) {
      toast.error(error.message || 'Ошибка мута');
    }
  };

  const handleUnmuteUser = async () => {
    if (!viewedUser) return;

    try {
      await usersAPI.unmute(viewedUser.id);
      toast.success('Мут снят');
      loadUserProfile(viewedUser.id);
    } catch (error: any) {
      toast.error(error.message || 'Ошибка размута');
    }
  };

  const handleBanUser = async () => {
    if (!viewedUser) return;

    try {
      await usersAPI.ban(viewedUser.id, banHours);
      toast.success(`Пользователь отправлен в Азкабан на ${banHours} ч.`);
      setShowBanDialog(false);
      loadUserProfile(viewedUser.id);
    } catch (error: any) {
      toast.error(error.message || 'Ошибка отправки в Азкабан');
    }
  };

  const handleUnbanUser = async () => {
    if (!viewedUser) return;

    try {
      await usersAPI.unban(viewedUser.id);
      toast.success('Пользователь освобожден из Азкабана');
      loadUserProfile(viewedUser.id);
    } catch (error: any) {
      toast.error(error.message || 'Ошибка освобождения');
    }
  };

  const handleAddFriend = async (friendId: string) => {
    try {
      await usersAPI.sendFriendRequest(friendId, viewedUser?.address);
      // Mark request as pending
      setPendingRequests(prev => ({ ...prev, [friendId]: true }));
      toast.success('Запрос в друзья отправлен');
      await refreshUser();
      if (showFriendsTab) {
        loadFriends();
      }
      if (isViewingOtherUser) {
        loadUserProfile(friendId);
      }
    } catch (error: any) {
      console.error('Ошибка отправки запроса:', error);
      toast.error(error.message || 'Не удалось отправить запрос');
    }
  };

  const handleCallUser = async (target: User, kind: 'audio' | 'video') => {
    if (callingKind) return;
    setCallingKind(kind);
    try {
      const dm: any = target.remote && target.address
        ? await roomsAPI.createFederated(target.address)
        : await dmAPI.create(target.id);
      const roomId = dm?.id || dm?.room?.id;
      if (!roomId) throw new Error('Не удалось открыть диалог для звонка');
      if (onOpenDM) onOpenDM(dm);
      await startCall(roomId, target.display_name || target.username, kind);
    } catch (error: any) {
      toast.error(error?.message || 'Не удалось начать звонок');
    } finally {
      setCallingKind(null);
    }
  };

  const handleSendMessage = async (friendId: string) => {
    try {
      // Создаем или открываем DM чат с пользователем
      const dm = await dmAPI.create(friendId);
      if (onOpenDM) {
        onOpenDM(dm);
      }
    } catch (error: any) {
      toast.error('Не удалось открыть чат: ' + error.message);
    }
  };

  const handleRemoveFriend = async (friendId: string) => {
    try {
      await usersAPI.removeFriend(friendId);
      // Clear pending request status
      setPendingRequests(prev => {
        const updated = { ...prev };
        delete updated[friendId];
        return updated;
      });
      toast.success('Пользователь удален из друзей');
      setShowRemoveFriendDialog(false);
      await refreshUser();
      if (showFriendsTab) {
        loadFriends();
      }
      if (isViewingOtherUser) {
        loadUserProfile(friendId);
      }
    } catch (error: any) {
      console.error('Ошибка удаления из друзей:', error);
      toast.error(error.message || 'Не удалось удалить из друзей');
    }
  };

  const handleBlockUser = async () => {
    if (!viewedUser) return;

    try {
      await usersAPI.blockUser(viewedUser.id);
      toast.success('Пользователь заблокирован');
      setShowBlockDialog(false);
      await refreshUser();
      if (onBack) onBack();
    } catch (error: any) {
      toast.error(error.message || 'Ошибка блокировки');
    }
  };

  const handleUnblockUser = async () => {
    if (!viewedUser) return;

    try {
      await usersAPI.unblockUser(viewedUser.id);
      toast.success('Пользователь разблокирован');
      await refreshUser();
      loadUserProfile(viewedUser.id);
    } catch (error: any) {
      toast.error(error.message || 'Ошибка разблокировки');
    }
  };

  const handleDeleteUser = async () => {
    if (!viewedUser) return;

    try {
      await usersAPI.deleteUser(viewedUser.id);
      toast.success('Пользователь удален');
      setShowDeleteUserDialog(false);
      if (onBack) onBack();
    } catch (error: any) {
      toast.error(error.message || 'Ошибка удаления');
    }
  };

  const handleDeleteDM = async (roomId: string) => {
    try {
      await dmAPI.delete(roomId);
      toast.success('Чат удален');
      loadDMRooms();
    } catch (error: any) {
      toast.error(error.message || 'Ошибка удаления чата');
    }
  };

  const isUserBlocked = (userId: string) => {
    return user?.blocked_users?.includes(userId) || false;
  };

  const isFriend = (friendId: string) => {
    return user?.friends?.includes(friendId) || false;
  };

  // Поиск пользователей
  const handleSearch = async (query: string) => {
    setSearchQuery(query);
    
    if (query.length < 2) {
      setSearchResults([]);
      return;
    }

    try {
      const data = await usersAPI.search(query);
      // Фильтруем себя из результатов
      const users = data.users || [];
      setSearchResults(users.filter((u: User) => u.id !== user?.id));
    } catch (error) {
      console.error('Ошибка поиска:', error);
      setSearchResults([]);
    }
  };

  const getOtherParticipant = (room: Room): string => {
    if (!room.dm_participants || !user) return 'Неизвестно';
    const otherId = room.dm_participants.find(id => id !== user.id);
    return otherId || 'Неизвестно';
  };

  const getOtherParticipantName = (room: Room): string => {
    const otherId = getOtherParticipant(room);
    // Сначала проверяем кеш пользователей DM
    const dmUser = dmUsers[otherId];
    if (dmUser) {
      return (dmUser as any)?.display_name || dmUser?.username;
    }
    // Затем проверяем друзей
    const friend = friends.find(f => f.id === otherId);
    if (friend) {
      return (friend as any)?.display_name || friend?.username;
    }
    return 'Загрузка...';
  };

  const getOtherParticipantAvatar = (room: Room): string | undefined => {
    const otherId = getOtherParticipant(room);
    // Сначала проверяем кеш пользователей DM
    const dmUser = dmUsers[otherId];
    if (dmUser) {
      return (dmUser as any)?.avatar;
    }
    // Затем проверяем друзей
    const friend = friends.find(f => f.id === otherId);
    return (friend as any)?.avatar;
  };

  // Получить последние 5 разблокированных достижений
  const getLatestAchievements = () => {
    if (!achievementData) return [];
    
    const unlockedAchievements = Object.values(achievementData.achievements)
      .filter(a => a.isUnlocked && a.unlockedAt)
      .sort((a, b) => new Date(b.unlockedAt!).getTime() - new Date(a.unlockedAt!).getTime())
      .slice(0, 5);

    return unlockedAchievements.map(ua => {
      const achievement = ACHIEVEMENTS.find(a => a.id === ua.achievementId);
      return achievement;
    }).filter(Boolean);
  };

  const handleAvatarChange = async (event: React.ChangeEvent<HTMLInputElement>) => {
    const file = event.target.files?.[0];
    if (!file) return;

    // Проверка типа файла
    if (!file.type.startsWith('image/')) {
      toast.error('Можно загружать только изображения');
      return;
    }

    // Проверка размера (5 МБ)
    if (file.size > 5 * 1024 * 1024) {
      toast.error('Файл слишком большой. Максимальный размер: 5 МБ');
      return;
    }

    try {
      setUploadingAvatar(true);
      
      // Сжимаем изображение
      const compressedFile = await compressImage(file, 512, 512, 0.85);
      
      // Загружае�� на сервер
      await usersAPI.uploadAvatar(compressedFile);
      
      toast.success('Аватар успешно обновлен!');
      
      // Обновляем профиль
      await refreshUser();
    } catch (error: any) {
      console.error('Avatar upload error:', error);
      toast.error(error.message || 'Ошибка загрузки аватара');
    } finally {
      setUploadingAvatar(false);
      // Clear input
      if (avatarInputRef.current) {
        avatarInputRef.current.value = '';
      }
    }
  };

  const handleViewAvatar = (url: string) => {
    setAvatarModalUrl(url);
    setShowAvatarModal(true);
  };

  const handleChangeAvatar = () => {
    setShowAvatarMenu(false);
    avatarInputRef.current?.click();
  };

  // Если просмотр профиля другого пользователя
  if (isViewingOtherUser && viewedUser) {
    const canShowEmail = isModerator;
    const displayName = viewedUser.display_name || viewedUser.username;
    const avatarUrl = (viewedUser as any).avatar_url || (viewedUser as any).avatar;
    const lastActivity = viewedUser.last_activity;
    const lastSeenLabel = (() => {
      if (viewedUser.status === 'online') return 'В сети';
      if (!lastActivity) return 'Не в сети';
      const diff = Date.now() - new Date(lastActivity).getTime();
      if (diff < 3 * 60 * 1000) return 'В сети';
      if (diff < 3_600_000) return `Был(а) ${Math.max(1, Math.floor(diff / 60_000))} мин назад`;
      if (diff < 86_400_000) return `Был(а) ${Math.floor(diff / 3_600_000)} ч назад`;
      return `Был(а) ${new Date(lastActivity).toLocaleDateString('ru-RU', { day: 'numeric', month: 'short' })}`;
    })();
    const latestAchievements = getLatestAchievements();
    const friend = isFriend(viewedUser.id);
    const blocked = isUserBlocked(viewedUser.id);
    return (
      <div className="h-full flex flex-col">
        <div className="cv-profile-topbar">
          {onBack && (
            <button type="button" className="cv-icon-btn" onClick={onBack} aria-label="Назад">
              <ArrowLeft className="w-5 h-5" />
            </button>
          )}
          <div>
            <div className="cv-profile-topbar__title">Профиль</div>
            <div className="cv-profile-topbar__sub">@{viewedUser.username}</div>
          </div>
        </div>

        <div className="flex-1 overflow-y-auto">
          <div className="cv-profile-shell">
            <div className="cv-profile-hero">
              <div className="cv-profile-hero__cover" />
              <div className="cv-profile-hero__main">
                <button
                  type="button"
                  className="cv-profile-avatar"
                  onClick={() => { if (avatarUrl) handleViewAvatar(fixMediaUrl(avatarUrl)); }}
                  title={avatarUrl ? 'Открыть аватар' : ''}
                >
                  {avatarUrl ? (
                    <img src={fixMediaUrl(avatarUrl)} alt={viewedUser.username} />
                  ) : (
                    <span>{(displayName || '?').slice(0, 2).toUpperCase()}</span>
                  )}
                  {viewedUser.status === 'online' && <span className="cv-profile-avatar__online" />}
                </button>
                <div className="cv-profile-hero__identity">
                  <h1>{displayName}</h1>
                  <div className="cv-profile-hero__handle">@{viewedUser.username}{viewedUser.status_text ? ` · ${viewedUser.status_text}` : ''}</div>
                  <div className="cv-profile-hero__badges">
                    <span className={`cv-profile-pill cv-profile-pill--role-${viewedUser.role}`}>
                      {getRoleIcon(viewedUser.role)}{getRoleLabel(viewedUser.role)}
                    </span>
                    <span className="cv-profile-pill">{lastSeenLabel}</span>
                  </div>
                </div>
                <div className="cv-profile-actions">
                  <button type="button" className="cv-profile-action cv-profile-action--primary" disabled={callingKind !== null} onClick={() => void handleCallUser(viewedUser, 'audio')}>
                    <Phone className="w-4 h-4" />{callingKind === 'audio' ? 'Соединение…' : 'Позвонить'}
                  </button>
                  <button type="button" className="cv-profile-action" disabled={callingKind !== null} onClick={() => void handleCallUser(viewedUser, 'video')}>
                    <Video className="w-4 h-4" />Видео
                  </button>
                  <button type="button" className="cv-profile-action" onClick={() => handleSendMessage(viewedUser.id)}>
                    <MessageCircle className="w-4 h-4" />Написать
                  </button>
                </div>
              </div>
            </div>

            {(viewedUser.banned || viewedUser.muted) && (
              <div className="cv-profile-alert">
                {viewedUser.banned && <span><Ban className="w-4 h-4" /> Пользователь заблокирован</span>}
                {viewedUser.muted && <span><VolumeX className="w-4 h-4" /> Пользователь в муте</span>}
              </div>
            )}

            <div className="cv-profile-grid">
              <div className="cv-profile-card">
                <div className="cv-profile-card__title">О пользователе</div>
                <div className="cv-profile-info">
                  <div><span>Имя</span><strong>{displayName}</strong></div>
                  <div><span>Логин</span><strong>@{viewedUser.username}</strong></div>
                  <div><span>Статус</span><strong>{lastSeenLabel}</strong></div>
                  {(viewedUser as any).settings?.birthday && <div><span>День рождения</span><strong>{(viewedUser as any).settings.birthday}</strong></div>}
                  {canShowEmail && viewedUser.email && <div><span>Email</span><strong>{viewedUser.email}</strong></div>}
                  {viewedUser.address && <div><span>Адрес</span><strong>{viewedUser.address}</strong></div>}
                  {((viewedUser as any).gender || (viewedUser as any).age || (viewedUser as any).interests) && (
                    <>
                      {(viewedUser as any).gender && (viewedUser as any).privacySettings?.showGender && <div><span>Пол</span><strong>{(viewedUser as any).gender === 'male' ? 'Мужской' : (viewedUser as any).gender === 'female' ? 'Женский' : 'Другой'}</strong></div>}
                      {(viewedUser as any).age && (viewedUser as any).privacySettings?.showAge && <div><span>Возраст</span><strong>{(viewedUser as any).age}</strong></div>}
                      {(viewedUser as any).interests && (viewedUser as any).privacySettings?.showInterests && <div><span>Интересы</span><strong>{(viewedUser as any).interests}</strong></div>}
                    </>
                  )}
                </div>
              </div>

              <div className="cv-profile-card">
                <div className="cv-profile-card__title">Достижения</div>
                <div className="cv-profile-empty" style={{ marginBottom: 8 }}>
                  Открыто {Math.min(ACHIEVEMENTS.length, Object.values(achievementData?.achievements || {}).filter((a: any) => a?.isUnlocked).length)} из {ACHIEVEMENTS.length}
                </div>
                {latestAchievements.length > 0 ? (
                  <>
                    <div className="cv-profile-achievements">
                      {latestAchievements.map((achievement: any) => (
                        <button key={achievement.id} type="button" className="cv-profile-achievement" title={achievement.name} onClick={() => setShowAllAchievements(true)}>
                          <span>{achievement.icon}</span>
                          <span>{achievement.name}</span>
                        </button>
                      ))}
                    </div>
                    <button type="button" className="cv-profile-link" onClick={() => setShowAllAchievements(true)}>Все достижения</button>
                  </>
                ) : (
                  <button type="button" className="cv-profile-link" onClick={() => setShowAllAchievements(true)}>Посмотреть все достижения</button>
                )}
              </div>
            </div>

            {isModerator && viewedUser.id !== user?.id && (
              <div className="cv-profile-card">
                <div className="cv-profile-card__title">Управление пользователем</div>
                <div className="cv-profile-moderation">
                  {!viewedUser.muted ? (
                    <button type="button" className="cv-profile-action" disabled={!isAdmin && viewedUser.role === 'admin'} onClick={() => setShowMuteDialog(true)}><VolumeX className="w-4 h-4" />Мут</button>
                  ) : (
                    <button type="button" className="cv-profile-action" disabled={!isAdmin && viewedUser.role === 'admin'} onClick={handleUnmuteUser}><Volume2 className="w-4 h-4" />Размутить</button>
                  )}
                  {!viewedUser.banned ? (
                    <button type="button" className="cv-profile-action" disabled={viewedUser.role === 'vip' || (!isAdmin && viewedUser.role === 'admin')} onClick={() => setShowBanDialog(true)}><Ban className="w-4 h-4" />Азкабан</button>
                  ) : (
                    <button type="button" className="cv-profile-action" disabled={!isAdmin && viewedUser.role === 'admin'} onClick={handleUnbanUser}><Ban className="w-4 h-4" />Освободить</button>
                  )}
                </div>
                {isAdmin && (
                  <div className="cv-profile-role">
                    <Label>Роль</Label>
                    <Select value={viewedUser.role} onValueChange={(value: User['role']) => handleUpdateRole(viewedUser.id, value)}>
                      <SelectTrigger><SelectValue /></SelectTrigger>
                      <SelectContent>
                        <SelectItem value="user">Пользователь</SelectItem>
                        <SelectItem value="vip">VIP</SelectItem>
                        <SelectItem value="moderator">Модератор</SelectItem>
                        <SelectItem value="admin">Администратор</SelectItem>
                      </SelectContent>
                    </Select>
                  </div>
                )}
              </div>
            )}

            <div className="cv-profile-card cv-profile-card--actions">
              <div className="cv-profile-card__title">Действия</div>
              <div className="cv-profile-secondary-actions">
                {friend ? (
                  <button type="button" className="cv-profile-action cv-profile-action--danger" onClick={() => { setSelectedFriendId(null); setShowRemoveFriendDialog(true); }}><UserMinus className="w-4 h-4" />Удалить из друзей</button>
                ) : pendingRequests[viewedUser.id] ? (
                  <button type="button" className="cv-profile-action" disabled><UserPlus className="w-4 h-4" />Запрос отправлен</button>
                ) : (
                  <button type="button" className="cv-profile-action" disabled={pendingRequests[viewedUser.id]} onClick={() => handleAddFriend(viewedUser.id)}><UserPlus className="w-4 h-4" />Добавить в друзья</button>
                )}
                {blocked ? (
                  <button type="button" className="cv-profile-action" onClick={handleUnblockUser}><UserMinus className="w-4 h-4" />Разблокировать</button>
                ) : (
                  <button type="button" className="cv-profile-action cv-profile-action--danger" onClick={() => setShowBlockDialog(true)}><Ban className="w-4 h-4" />Заблокировать</button>
                )}
                {isAdmin && viewedUser.id !== user?.id && (
                  <button type="button" className="cv-profile-action cv-profile-action--danger" onClick={() => setShowDeleteUserDialog(true)}><Trash2 className="w-4 h-4" />Удалить пользователя</button>
                )}
              </div>
            </div>
          </div>
        </div>

        {/* Block user confirmation */}
        <Dialog open={showBlockDialog} onOpenChange={setShowBlockDialog}>
          <DialogContent>
            <DialogHeader>
              <DialogTitle>Заблокировать пользователя?</DialogTitle>
            </DialogHeader>
            <p className="text-sm text-muted-foreground">
              Пользователь не сможет писать вам, а существующая дружба будет удалена.
            </p>
            <div className="flex gap-2 pt-2">
              <Button variant="outline" className="flex-1" onClick={() => setShowBlockDialog(false)}>Отмена</Button>
              <Button variant="destructive" className="flex-1" onClick={handleBlockUser}>Заблокировать</Button>
            </div>
          </DialogContent>
        </Dialog>

        {/* Delete user confirmation (admin only) */}
        <Dialog open={showDeleteUserDialog} onOpenChange={setShowDeleteUserDialog}>
          <DialogContent>
            <DialogHeader>
              <DialogTitle>Удалить пользователя?</DialogTitle>
            </DialogHeader>
            <p className="text-sm text-muted-foreground">
              Аккаунт будет деактивирован, а вход — заблокирован. Это действие доступно только администратору.
            </p>
            <div className="flex gap-2 pt-2">
              <Button variant="outline" className="flex-1" onClick={() => setShowDeleteUserDialog(false)}>Отмена</Button>
              <Button variant="destructive" className="flex-1" onClick={handleDeleteUser}>Удалить</Button>
            </div>
          </DialogContent>
        </Dialog>

        {/* Mute Dialog */}
        <Dialog open={showMuteDialog} onOpenChange={setShowMuteDialog}>
          <DialogContent>
            <DialogHeader>
              <DialogTitle>Мут пользователя</DialogTitle>
            </DialogHeader>
            <div className="space-y-4">
              <div className="space-y-2">
                <Label>Время мута (часов)</Label>
                <Input
                  type="number"
                  min="1"
                  max="24"
                  value={muteHours}
                  onChange={(e) => setMuteHours(Math.min(24, Math.max(1, parseInt(e.target.value) || 1)))}
                />
                <p className="text-sm text-muted-foreground">
                  Максимум: 24 часа. Пользователь сможет читать сообщения, но не сможет отправлять.
                </p>
              </div>
              <div className="flex gap-2">
                <Button variant="outline" onClick={() => setShowMuteDialog(false)} className="flex-1">
                  Отмена
                </Button>
                <Button onClick={handleMuteUser} className="flex-1">
                  Применить мут
                </Button>
              </div>
            </div>
          </DialogContent>
        </Dialog>

        {/* Azkaban Dialog */}
        <Dialog open={showBanDialog} onOpenChange={setShowBanDialog}>
          <DialogContent>
            <DialogHeader>
              <DialogTitle>Отправить в Азкабан</DialogTitle>
            </DialogHeader>
            <div className="space-y-4">
              <p className="text-sm text-muted-foreground">
                Пользователь будет отправлен в специальную комнату Азкабан и не сможет её покинуть до окончания срока наказания. Видеть эту комнату могут только администраторы и модераторы.
              </p>
              <div className="space-y-2">
                <Label>Время бана (часов)</Label>
                <Input
                  type="number"
                  min="1"
                  max="24"
                  value={banHours}
                  onChange={(e) => setBanHours(Math.min(24, Math.max(1, parseInt(e.target.value) || 1)))}
                />
                <p className="text-sm text-muted-foreground">
                  Максимум: 24 часа. Пользователь не сможет покинуть Азкабан и видеть другие комнаты.
                </p>
              </div>
              <div className="flex gap-2">
                <Button variant="outline" onClick={() => setShowBanDialog(false)} className="flex-1">
                  Отмена
                </Button>
                <Button variant="destructive" onClick={handleBanUser} className="flex-1">
                  В Азкабан
                </Button>
              </div>
            </div>
          </DialogContent>
        </Dialog>

        {/* Remove Friend Dialog */}
        <Dialog open={showRemoveFriendDialog} onOpenChange={(open) => {
          setShowRemoveFriendDialog(open);
          if (!open) setSelectedFriendId(null);
        }}>
          <DialogContent>
            <DialogHeader>
              <DialogTitle>Удалить из друзей?</DialogTitle>
            </DialogHeader>
            <div className="space-y-4">
              <p className="text-sm text-muted-foreground">
                Вы уверены, что хотите удалить {(() => {
                  const friendToRemove = selectedFriendId 
                    ? friends.find(f => f.id === selectedFriendId) 
                    : viewedUser;
                  return (friendToRemove as any)?.display_name || friendToRemove?.username || 'этого пользователя';
                })()} из друзей? 
                После удаления вам нужно будет снова отправить запрос в друзья для восстановления.
              </p>
              <div className="flex gap-2">
                <Button 
                  variant="outline" 
                  onClick={() => {
                    setShowRemoveFriendDialog(false);
                    setSelectedFriendId(null);
                  }} 
                  className="flex-1"
                >
                  Отмена
                </Button>
                <Button 
                  variant="destructive" 
                  onClick={() => {
                    const idToRemove = selectedFriendId || viewedUser?.id;
                    if (idToRemove) {
                      handleRemoveFriend(idToRemove);
                    }
                  }} 
                  className="flex-1"
                >
                  Удалить
                </Button>
              </div>
            </div>
          </DialogContent>
        </Dialog>

        {/* Модальное окно просмотра аватара */}
        <Dialog open={showAvatarModal} onOpenChange={setShowAvatarModal}>
          <DialogContent className="max-w-2xl">
            <DialogHeader>
              <DialogTitle>Просмотр аватара</DialogTitle>
            </DialogHeader>
            <div className="flex items-center justify-center p-4">
              {avatarModalUrl && (
                <img 
                  src={avatarModalUrl} 
                  alt="Avatar" 
                  className="max-w-full max-h-[70vh] rounded-lg object-contain"
                />
              )}
            </div>
          </DialogContent>
        </Dialog>
        
        {/* Модальное окно всех достижений */}
        <Dialog open={showAllAchievements} onOpenChange={setShowAllAchievements}>
          <DialogContent className="max-w-4xl max-h-[80vh] overflow-y-auto">
            <DialogHeader>
              <DialogTitle>Достижения пользователя</DialogTitle>
            </DialogHeader>
            <div className="py-4">
              <AchievementsPanel userId={viewedUser.id} />
            </div>
          </DialogContent>
        </Dialog>
      </div>
    );
  }

  // Если показываем вкладку друзей
  if (showFriendsTab) {
    return (
      <div className="h-full flex flex-col">
        <div className="sticky top-0 z-30 bg-background border-b p-4">
          <h2 className="text-xl">Друзья и Уведомления</h2>
        </div>

          <div className="flex-1 overflow-y-auto space-y-4 p-6">
            {/* Уведомления */}
            <div className="space-y-2">
              <NotificationsPanel 
                onClose={() => {}} 
                onFriendRequestHandled={() => {
                  loadFriends();
                  loadNotificationCount();
                }}
                hideHeader
                onNavigateToRoom={(roomId, messageId) => {
                  if (onNavigateToRoom) onNavigateToRoom(roomId, messageId);
                  else if (onOpenChat) {
                    roomsAPI.getAll().then((data) => {
                      const target = (data.rooms || []).find((room) => room.id === roomId);
                      if (target) onOpenChat(target);
                    }).catch(() => undefined);
                  }
                }}
              />
            </div>

            {/* Поиск пользователей */}
            <div className="space-y-4">
              <div>
                <Label htmlFor="search">Поиск пользователей</Label>
                <Input
                  id="search"
                  type="text"
                  placeholder="Введите имя пользователя..."
                  value={searchQuery}
                  onChange={(e) => handleSearch(e.target.value)}
                />
              </div>

                {/* Результаты поиска */}
                {searchQuery.length >= 2 && searchResults.length > 0 && (
                  <div className="space-y-2">
                    <h4 className="text-sm font-semibold">Результаты поиска</h4>
                    {searchResults.map((result) => (
                      <Card key={result.id}>
                        <CardContent className="p-4">
                          <div className="flex items-center gap-3">
                            <div 
                              className={`w-10 h-10 rounded-full bg-primary/10 flex items-center justify-center overflow-hidden ${(result as any).avatar ? 'cursor-pointer hover:opacity-80 transition-opacity' : ''}`}
                              onClick={(e) => {
                                e.stopPropagation();
                                if ((result as any).avatar) {
                                  handleViewAvatar((result as any).avatar);
                                }
                              }}
                              title={(result as any).avatar ? 'Нажмите для просмотра' : ''}
                            >
                              {(result as any).avatar ? (
                                <img src={(result as any).avatar} alt={result.username} className="w-full h-full object-cover" />
                              ) : (
                                <UserIcon className="w-5 h-5" />
                              )}
                            </div>
                            <div 
                              className="flex-1 min-w-0 cursor-pointer"
                              onClick={() => onViewUser && onViewUser(result.id)}
                            >
                              <p className="mb-1">{result.display_name || result.username}</p>
                              <p className="text-xs text-muted-foreground">@{result.username}</p>
                              <Badge variant="outline" className="flex items-center gap-1 w-fit mt-1">
                                {getRoleIcon(result.role)}
                                {getRoleLabel(result.role)}
                              </Badge>
                            </div>
                            {!isFriend(result.id) && !pendingRequests[result.id] ? (
                              <Button
                                size="sm"
                                variant="secondary"
                                onClick={() => handleAddFriend(result.id)}
                                disabled={pendingRequests[result.id]}
                              >
                                <UserPlus className="w-4 h-4" />
                              </Button>
                            ) : isFriend(result.id) ? (
                              <Badge variant="default">Друг</Badge>
                            ) : (
                              <Button
                                size="sm"
                                variant="outline"
                                disabled
                              >
                                <UserPlus className="w-4 h-4 mr-1" />
                                Отправлен
                              </Button>
                            )}
                          </div>
                        </CardContent>
                      </Card>
                    ))}
                  </div>
                )}

              {searchQuery.length >= 2 && searchResults.length === 0 && (
                <Card>
                  <CardContent className="py-4 text-center text-muted-foreground text-sm">
                    Пользователи не найдены
                  </CardContent>
                </Card>
              )}
            </div>

            {/* Список друзей */}
            <div className="space-y-2">
                <h4 className="text-sm font-semibold">Мои друзья</h4>
                {friends.length === 0 ? (
                  <Card>
                    <CardContent className="py-8 text-center text-muted-foreground">
                      У вас пока нет друзей. Найдите пользователей через поиск и добавьте их!
                    </CardContent>
                  </Card>
                ) : (
                  friends.map((friend) => (
                <Card 
                  key={friend.id} 
                  className="cursor-pointer hover:bg-accent transition-colors"
                >
                  <CardContent className="p-4">
                    <div 
                      className="flex items-center gap-3 mb-3"
                    >
                      <div 
                        className={`w-10 h-10 rounded-full bg-primary/10 flex items-center justify-center overflow-hidden ${(friend as any).avatar ? 'cursor-pointer hover:opacity-80 transition-opacity' : ''}`}
                        onClick={(e) => {
                          e.stopPropagation();
                          if ((friend as any).avatar) {
                            handleViewAvatar((friend as any).avatar);
                          }
                        }}
                        title={(friend as any).avatar ? 'Нажмите для просмотра' : ''}
                      >
                        {(friend as any).avatar ? (
                          <img src={fixMediaUrl((friend as any).avatar)} alt={friend.username} className="w-full h-full object-cover" onError={(e) => console.error('Friend avatar load error:', e)} />
                        ) : (
                          <UserIcon className="w-5 h-5" />
                        )}
                      </div>
                      <div 
                        className="flex-1 min-w-0 cursor-pointer"
                        onClick={() => onViewUser && onViewUser(friend.id)}
                      >
                        <p className="mb-1">{(friend as any).display_name || friend.username}</p>
                        {(friend as any).display_name && (
                          <p className="text-xs text-muted-foreground">@{friend.username}</p>
                        )}
                        <div className="flex items-center gap-2 mb-1 flex-wrap">
                          <Badge variant="outline" className="flex items-center gap-1">
                            {getRoleIcon(friend.role)}
                            {getRoleLabel(friend.role)}
                          </Badge>
                          {(() => {
                            const lastActivity = friend.last_activity;
                            if (!lastActivity) return null;
                            
                            const diff = new Date().getTime() - new Date(lastActivity).getTime();
                            if (diff < 5 * 60 * 1000) {
                              return <Badge variant="default" className="text-xs">онлайн</Badge>;
                            }
                            return null;
                          })()}
                        </div>
                      </div>
                    </div>

                    <div className="flex gap-2">
                      <Button
                        size="sm"
                        variant="secondary"
                        onClick={(e) => {
                          e.stopPropagation();
                          handleSendMessage(friend.id);
                        }}
                        className="flex-1"
                      >
                        <MessageCircle className="w-4 h-4 mr-1" />
                        Написать
                      </Button>
                      <Button
                        size="sm"
                        variant="outline"
                        onClick={(e) => {
                          e.stopPropagation();
                          setSelectedFriendId(friend.id);
                          setShowRemoveFriendDialog(true);
                        }}
                      >
                        <UserMinus className="w-4 h-4" />
                      </Button>
                    </div>
                  </CardContent>
                </Card>
              ))
              )}
            </div>
          </div>

          {/* Модальное окно просмотра аватара */}
          <Dialog open={showAvatarModal} onOpenChange={setShowAvatarModal}>
            <DialogContent className="max-w-2xl">
              <DialogHeader>
                <DialogTitle>Просмотр аватара</DialogTitle>
              </DialogHeader>
              <div className="flex items-center justify-center p-4">
                {avatarModalUrl && (
                  <img 
                    src={avatarModalUrl} 
                    alt="Avatar" 
                    className="max-w-full max-h-[70vh] rounded-lg object-contain"
                  />
                )}
              </div>
            </DialogContent>
          </Dialog>

          {/* Remove Friend Dialog */}
          <Dialog open={showRemoveFriendDialog} onOpenChange={(open) => {
            setShowRemoveFriendDialog(open);
            if (!open) setSelectedFriendId(null);
          }}>
            <DialogContent>
              <DialogHeader>
                <DialogTitle>Удалить из друзей?</DialogTitle>
              </DialogHeader>
              <div className="space-y-4">
                <p className="text-sm text-muted-foreground">
                  Вы уверены, что хотите удалить {(() => {
                    const friendToRemove = friends.find(f => f.id === selectedFriendId);
                    return (friendToRemove as any)?.display_name || friendToRemove?.username || 'этого пользователя';
                  })()} из друзей? 
                  После удаления вам нужно будет снова отправить запрос в друзья для восстановления.
                </p>
                <div className="flex gap-2">
                  <Button 
                    variant="outline" 
                    onClick={() => {
                      setShowRemoveFriendDialog(false);
                      setSelectedFriendId(null);
                    }} 
                    className="flex-1"
                  >
                    Отмена
                  </Button>
                  <Button 
                    variant="destructive" 
                    onClick={() => {
                      if (selectedFriendId) {
                        handleRemoveFriend(selectedFriendId);
                      }
                    }} 
                    className="flex-1"
                  >
                    Удалить
                  </Button>
                </div>
              </div>
            </DialogContent>
          </Dialog>
      </div>
    );
  }

  // Обычный профиль текущего пользователя
  return (
    <div className="h-full flex flex-col">
      {/* Header с кнопкой "Назад" если профиль открыт из чата */}
      {onBack && (
        <div className="border-b p-4 flex items-center gap-3">
          <Button variant="ghost" size="icon" onClick={onBack}>
            <ArrowLeft className="w-5 h-5" />
          </Button>
          <h2 className="text-xl">Мой профиль</h2>
        </div>
      )}
      <Tabs value={activeTab} onValueChange={setActiveTab} className="h-full flex flex-col">
        <TabsList className="w-full grid grid-cols-3">
          <TabsTrigger value="profile">
            <UserIcon className="w-4 h-4 mr-2" />
            Профиль
          </TabsTrigger>
          <TabsTrigger value="achievements">
            <Star className="w-4 h-4 mr-2" />
            Достижения
          </TabsTrigger>
          <TabsTrigger value="settings">
            <Settings className="w-4 h-4 mr-2" />
            Настройки
          </TabsTrigger>
        </TabsList>

        <div className="flex-1 overflow-y-auto">
          <TabsContent value="profile" className="m-0 p-6 space-y-6">
            <Card>
              <CardHeader>
                <div className="flex flex-col items-center gap-4">
                  <div className="relative">
                    <div 
                      className="w-32 h-32 rounded-full bg-primary/10 flex items-center justify-center overflow-hidden cursor-pointer hover:opacity-80 transition-opacity"
                      onClick={() => setShowAvatarMenu(!showAvatarMenu)}
                    >
                      {(user as any).avatar ? (
                        <img src={fixMediaUrl((user as any).avatar)} alt={user.username} className="w-full h-full object-cover" onError={(e) => console.error('Avatar load error:', e)} />
                      ) : (
                        <UserIcon className="w-16 h-16" />
                      )}
                    </div>
                    {/* Меню выбора */}
                    {showAvatarMenu && (
                      <div className="absolute top-full mt-2 left-1/2 -translate-x-1/2 bg-background border rounded-lg shadow-lg z-50 min-w-[150px] overflow-hidden">
                        {(user as any).avatar && (
                          <button
                            onClick={() => {
                              setShowAvatarMenu(false);
                              handleViewAvatar(fixMediaUrl((user as any).avatar));
                            }}
                            className="w-full px-4 py-2 text-left hover:bg-accent transition-colors flex items-center gap-2"
                          >
                            <Eye className="w-4 h-4" />
                            Просмотреть
                          </button>
                        )}
                        <button
                          onClick={handleChangeAvatar}
                          disabled={uploadingAvatar}
                          className="w-full px-4 py-2 text-left hover:bg-accent transition-colors flex items-center gap-2 disabled:opacity-50"
                        >
                          {uploadingAvatar ? (
                            <>
                              <div className="w-4 h-4 border-2 border-current border-t-transparent rounded-full animate-spin" />
                              Загрузка...
                            </>
                          ) : (
                            <>
                              <Upload className="w-4 h-4" />
                              Изменить
                            </>
                          )}
                        </button>
                      </div>
                    )}
                    <input
                      ref={avatarInputRef}
                      type="file"
                      accept="image/*"
                      className="hidden"
                      onChange={handleAvatarChange}
                    />
                  </div>
                  <div className="text-center">
                    <CardTitle className="text-2xl mb-2">
                      {(user as any)?.display_name || user?.username}
                    </CardTitle>
                    {(user as any)?.display_name && (
                      <p className="text-sm text-muted-foreground mb-2">@{user?.username}</p>
                    )}
                    <CardDescription>{user?.email}</CardDescription>
                  </div>
                  <Badge variant="outline" className="flex items-center gap-2">
                    {getRoleIcon(user.role)}
                    {getRoleLabel(user.role)}
                  </Badge>

                  <div className="w-full max-w-sm mt-2 rounded-lg border p-3 space-y-2 text-left">
                    <Label htmlFor="birthday-input-top">День рождения</Label>
                    <div className="flex gap-2">
                      <Input
                        id="birthday-input-top"
                        value={birthdayInput}
                        onChange={(e) => setBirthdayInput(e.target.value)}
                        placeholder="ДД.ММ"
                        maxLength={5}
                      />
                      <Button
                        type="button"
                        onClick={async () => {
                          try {
                            const updated = await botAPI.updateProfile({ birthday: birthdayInput });
                            setBotProfile(updated);
                            setHoroscope(await botAPI.horoscope(updated?.zodiac || undefined));
                            toast.success(updated?.birthday ? 'День рождения сохранён' : 'День рождения очищен');
                          } catch (e: any) {
                            toast.error(e?.message || 'Не удалось сохранить дату');
                          }
                        }}
                      >
                        Сохранить
                      </Button>
                    </div>
                    <label className="flex items-center gap-2 text-xs text-muted-foreground">
                      <input
                        type="checkbox"
                        checked={botProfile?.birthdayGreetings !== false}
                        onChange={async (e) => {
                          const next = e.target.checked;
                          setBotProfile((prev: any) => ({ ...prev, birthdayGreetings: next }));
                          try {
                            setBotProfile(await botAPI.updateProfile({ birthdayGreetings: next }));
                          } catch (err: any) {
                            setBotProfile((prev: any) => ({ ...prev, birthdayGreetings: !next }));
                            toast.error(err?.message || 'Не удалось сохранить настройку');
                          }
                        }}
                      />
                      Поздравлять в групповых чатах
                    </label>
                  </div>

                  <div className="mt-2 w-full">
                    <div className="flex items-center justify-between mb-2">
                      <span className="text-sm font-medium">Достижения</span>
                      <span className="text-xs text-muted-foreground">
                        {Math.min(ACHIEVEMENTS.length, Object.values(achievementData?.achievements || {}).filter((a: any) => a?.isUnlocked).length)} из {ACHIEVEMENTS.length}
                      </span>
                    </div>
                    {getLatestAchievements().length > 0 ? (
                      <button
                        type="button"
                        className="flex flex-wrap items-center justify-center gap-2 hover:opacity-80 transition-opacity mx-auto"
                        onClick={() => setShowAllAchievements(true)}
                        title="Нажмите, чтобы увидеть все достижения"
                      >
                        {getLatestAchievements().map((achievement: any) => (
                          <span key={achievement.id} className="text-2xl" title={achievement.name}>
                            {achievement.icon}
                          </span>
                        ))}
                      </button>
                    ) : (
                      <p className="text-xs text-muted-foreground text-center">Пока нет открытых достижений</p>
                    )}
                    <button type="button" className="cv-profile-link mx-auto block mt-1" onClick={() => setShowAllAchievements(true)}>
                      Все достижения
                    </button>
                  </div>
                </div>
              </CardHeader>
            </Card>

            {/* Нативный «Помощник Конверта»: дни рождения, гороскоп и тамагочи */}
            <Card>
              <CardHeader>
                <CardTitle>Помощник Конверта</CardTitle>
                <CardDescription>Дни рождения, гороскоп и тамагочи — без команд, прямо в профиле</CardDescription>
              </CardHeader>
              <CardContent className="space-y-4">
                <div className="rounded-lg border p-3 space-y-2">
                  <div className="flex items-center justify-between gap-2">
                    <p className="font-medium">Гороскоп{horoscope?.sign ? ` · ${horoscope.sign}` : ''}</p>
                    <select
                      className="text-sm bg-transparent border rounded-md px-2 py-1"
                      value={horoscope?.sign || ''}
                      onChange={async (e) => {
                        try { setHoroscope(await botAPI.horoscope(e.target.value)); } catch { /* ignore */ }
                      }}
                    >
                      {(horoscope?.availableSigns || ['Овен', 'Телец', 'Близнецы', 'Рак', 'Лев', 'Дева', 'Весы', 'Скорпион', 'Стрелец', 'Козерог', 'Водолей', 'Рыбы']).map((s: string) => (
                        <option key={s} value={s}>{s}</option>
                      ))}
                    </select>
                  </div>
                  <p className="text-sm text-muted-foreground">{horoscope?.text || 'Загрузка гороскопа…'}</p>
                </div>

                <div className="rounded-lg border p-3 space-y-2">
                  <p className="font-medium">Тамагочи</p>
                  {pet?.name ? (
                    <>
                      <p className="text-sm">
                        {pet.name} · уровень {pet.level} · настроение: {pet.mood}
                      </p>
                      <p className="text-xs text-muted-foreground">
                        🍖 {pet.hunger}% · 🎾 {pet.happiness}% · ⚡ {pet.energy}% · ❤️ {pet.health}% · 🪙 {pet.coins}
                      </p>
                      <div className="flex flex-wrap gap-2">
                        {([['feed', 'Покормить'], ['play', 'Поиграть'], ['walk', 'Погулять'], ['sleep', 'Спать'], ['clean', 'Убрать'], ['heal', 'Лечить']] as Array<[string, string]>).map(([action, label]) => (
                          <Button
                            key={action}
                            size="sm"
                            variant="outline"
                            onClick={async () => {
                              try {
                                const res = await botAPI.petAction(action);
                                setPet(res);
                                toast.success(res?.message || 'Готово');
                              } catch (e: any) {
                                toast.error(e?.message || 'Не удалось выполнить действие');
                              }
                            }}
                          >
                            {label}
                          </Button>
                        ))}
                      </div>
                    </>
                  ) : (
                    <div className="flex flex-wrap gap-2 items-center">
                      <select
                        className="text-sm bg-transparent border rounded-md px-2 py-1.5"
                        value={petSpecies}
                        onChange={(e) => setPetSpecies(e.target.value)}
                      >
                        <option value="cat">Котик</option>
                        <option value="dog">Собачка</option>
                        <option value="fox">Лисёнок</option>
                        <option value="panda">Панда</option>
                        <option value="dragon">Дракончик</option>
                        <option value="rabbit">Зайчик</option>
                        <option value="penguin">Пингвин</option>
                        <option value="turtle">Черепашка</option>
                        <option value="parrot">Попугай</option>
                        <option value="snake">Змейка</option>
                      </select>
                      <Input value={petName} onChange={(e) => setPetName(e.target.value)} placeholder="Имя питомца" className="max-w-[180px]" />
                      <Button
                        size="sm"
                        onClick={async () => {
                          try {
                            const res = await botAPI.adoptPet(petSpecies, petName);
                            setPet(res);
                            setPetName('');
                            toast.success('Питомец заведён!');
                          } catch (e: any) {
                            toast.error(e?.message || 'Не удалось завести питомца');
                          }
                        }}
                      >
                        Завести питомца
                      </Button>
                    </div>
                  )}
                </div>
              </CardContent>
            </Card>

            {/* Дополнительная информация */}
            {((user as any)?.gender || (user as any)?.age || (user as any)?.interests) && (
              <Card>
                <CardHeader>
                  <CardTitle>Дополнительная информация</CardTitle>
                </CardHeader>
                <CardContent className="space-y-3">
                  {(user as any)?.gender && (
                    <div>
                      <p className="text-sm text-muted-foreground">Пол</p>
                      <p>
                        {(user as any).gender === 'male' ? 'Мужской' : 
                         (user as any).gender === 'female' ? 'Женский' : 'Другой'}
                      </p>
                    </div>
                  )}
                  {(user as any)?.age && (
                    <div>
                      <p className="text-sm text-muted-foreground">Возраст</p>
                      <p>{(user as any).age} лет</p>
                    </div>
                  )}
                  {(user as any)?.interests && (
                    <div>
                      <p className="text-sm text-muted-foreground">Интересы</p>
                      <p>{(user as any).interests}</p>
                    </div>
                  )}
                </CardContent>
              </Card>
            )}
            
            {/* Кнопка выхода */}
            <Card>
              <CardContent className="pt-6">
                <Button 
                  variant="destructive" 
                  onClick={signout}
                  className="w-full"
                >
                  Выйти из аккаунта
                </Button>
              </CardContent>
            </Card>
          </TabsContent>

          <TabsContent value="achievements" className="m-0 p-6">
            <AchievementsPanel userId={user.id} />
          </TabsContent>

          <TabsContent value="settings" className="m-0 h-full">
            <ProfileSettings />
          </TabsContent>
        </div>
      </Tabs>

      {/* Модальное окно просмотра аватара */}
      <Dialog open={showAvatarModal} onOpenChange={setShowAvatarModal}>
        <DialogContent className="max-w-2xl">
          <DialogHeader>
            <DialogTitle>Просмотр аватара</DialogTitle>
          </DialogHeader>
          <div className="flex items-center justify-center p-4">
            {avatarModalUrl && (
              <img 
                src={avatarModalUrl} 
                alt="Avatar" 
                className="max-w-full max-h-[70vh] rounded-lg object-contain"
              />
            )}
          </div>
        </DialogContent>
      </Dialog>
      
      {/* Модальное окно всех достижений */}
      {user && (
        <Dialog open={showAllAchievements} onOpenChange={setShowAllAchievements}>
          <DialogContent className="max-w-4xl max-h-[80vh] overflow-y-auto">
            <DialogHeader>
              <DialogTitle>Мои достижения</DialogTitle>
            </DialogHeader>
            <div className="py-4">
              <AchievementsPanel userId={user.id} />
            </div>
          </DialogContent>
        </Dialog>
      )}
    </div>
  );
}
