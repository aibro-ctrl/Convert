import React, { useState, useEffect, useRef } from 'react';
import { Room, Message, messagesAPI, roomsAPI, User, usersAPI, botAPI } from '../../utils/api';
import { useAuth } from '../../contexts/AuthContext';
import { useSessionCrypto } from '../../contexts/SessionCryptoContext';
import { useCalls } from '../../contexts/CallContext';
import { useAchievements } from '../../contexts/AchievementsContext';
import { encryptMessageContent, decryptMessageContent } from '../../utils/messageEncryption';
import { MessageBubble } from './MessageBubble';
import { sendRealtimeFrame } from '../../utils/realtime';
import { isUserOnline } from '../../utils/presence';
import { usePresenceVersion } from '../../hooks/usePresence';
import { useE2eeReadyVersion } from '../../hooks/useE2eeReady';
import { useFriendship } from '../../hooks/useFriendship';
import { findUnreadBoundary } from '../../utils/chatUnread';
import { MessageInput } from './MessageInput';
import { MembersModal } from './MembersModal';
import { RoomManagement } from './RoomManagement';
import { BotRoomPanel } from './BotRoomPanel';
import { ForwardMessagesDialog } from './ForwardMessagesDialog';
import { Button } from '../ui/button';
import { Input } from '../ui/input';
import { Badge } from '../ui/badge';
import { Dialog, DialogContent, DialogHeader, DialogTitle, DialogTrigger } from '../ui/dialog';
import { Popover, PopoverContent, PopoverTrigger } from '../ui/popover';
import { toast } from '../ui/sonner';
import { ArrowLeft, Search, Users, Settings, UserPlus, Pin, MoreVertical, LogOut, ArrowDown, AtSign, Heart, MessageCircle, Phone, Video, Star } from '../ui/icons';
import { IconInfo } from '../ui/cv-icons';
import { CvAvatar, CvMenu, formatDayLabel, formatLastSeen } from '../Shell/ui';

function chatMessagesFingerprint(list: Message[]): string {
  return list.map((m) => [
    m.id,
    m.content,
    m.edited_at || m.edited ? '1' : '0',
    m.deleted ? '1' : '0',
    m.reply_to || '',
    JSON.stringify(m.reactions || {}),
    (m.read_by || []).join(','),
    m.sender_avatar_frame || '',
    m.sender_nickname_color || '',
  ].join(':')).join('|');
}

interface ChatRoomProps {
  room: Room;
  onBack: () => void;
  onUserClick?: (userId: string) => void;
  onOpenFriends?: () => void;
  /** Opens the right-hand chat info panel. */
  onToggleInfo?: () => void;
  infoOpen?: boolean;
  /** Called after actions that change conversation data (pin, leave, etc.). */
  onRoomChanged?: () => void;
  /** Message to scroll to and highlight after opening a chat from a notification or search. */
  focusMessageId?: string | null;
  onFocusMessageHandled?: () => void;
}

export function ChatRoom({ room, onBack, onUserClick: onUserClickProp, onOpenFriends, onToggleInfo, infoOpen, onRoomChanged, focusMessageId, onFocusMessageHandled }: ChatRoomProps) {
  const { user } = useAuth();
  const { tracker } = useAchievements();
  const sessionCrypto = useSessionCrypto();
  const e2eeReady = useE2eeReadyVersion();
  const dmFriendshipId = room.type === 'dm' && !room.is_favorites ? (room.other_user_id || room.other_user?.id || null) : null;
  const dmFriendship = useFriendship(dmFriendshipId, room.other_user?.address);
  const { startCall } = useCalls();
  usePresenceVersion();
  const [messages, setMessages] = useState<Message[]>([]);
  const lastMessagesFingerprintRef = useRef('');
  const readBoundaryRoomRef = useRef<string | null>(null);
  const lastMarkedReadIdRef = useRef<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [hasMoreMessages, setHasMoreMessages] = useState(false);
  const [olderCursor, setOlderCursor] = useState<string | null>(null);
  const [loadingOlder, setLoadingOlder] = useState(false);
  const [replyingTo, setReplyingTo] = useState<Message | null>(null);
  const [searchQuery, setSearchQuery] = useState('');
  const [showSearch, setShowSearch] = useState(false);
  const [showInvite, setShowInvite] = useState(false);
  const [inviteQuery, setInviteQuery] = useState('');
  const [searchResults, setSearchResults] = useState<User[]>([]);
  const [currentRoom, setCurrentRoom] = useState<Room>(room);
  const [showUserProfile, setShowUserProfile] = useState<string | null>(null);
  const [showMembersModal, setShowMembersModal] = useState(false);
  const [roomMembers, setRoomMembers] = useState<User[]>([]);
  const [showRoomManagement, setShowRoomManagement] = useState(false);
  const [showBotPanel, setShowBotPanel] = useState(false);
  const [showRoomOptions, setShowRoomOptions] = useState(false);
  const [showScrollButton, setShowScrollButton] = useState(false);
  const [unreadMentions, setUnreadMentions] = useState(0);
  const [unreadReactions, setUnreadReactions] = useState(0);
  const [typingUsers, setTypingUsers] = useState<Record<string, { name: string; expiresAt: number }>>({});
  const [dmOtherUser, setDmOtherUser] = useState<User | null>(null);
  const [selectedMessages, setSelectedMessages] = useState<Set<string>>(new Set());
  const [selectionMode, setSelectionMode] = useState(false);
  const [showForwardDialog, setShowForwardDialog] = useState(false);
  const [forwardingMessages, setForwardingMessages] = useState<Message[]>([]);
  const [editingMessage, setEditingMessage] = useState<Message | null>(null);
  const [lastReadMessageId, setLastReadMessageId] = useState<string | null>(null);
  const [showNewMessagesDivider, setShowNewMessagesDivider] = useState(false);
  const [captchaChallenge, setCaptchaChallenge] = useState<string | null>(null);
  const [captchaAnswer, setCaptchaAnswer] = useState('');
  const [captchaBusy, setCaptchaBusy] = useState(false);
  const [moreMenu, setMoreMenu] = useState<{ x: number; y: number } | null>(null);
  const searchInputRef = useRef<HTMLInputElement>(null);

  // Ctrl/Cmd+F opens in-chat search; Escape closes the search bar.
  useEffect(() => {
    const openSearch = () => {
      setShowSearch(true);
      setTimeout(() => searchInputRef.current?.focus(), 30);
    };
    window.addEventListener('convert:find-in-chat', openSearch);
    return () => window.removeEventListener('convert:find-in-chat', openSearch);
  }, []);

  useEffect(() => {
    if (showSearch) setTimeout(() => searchInputRef.current?.focus(), 30);
  }, [showSearch]);

  const handleForwardMessages = (message: Message) => {
    setForwardingMessages([message]);
    setShowForwardDialog(true);
  };
  const startSelection = (messageId: string) => {
    setSelectionMode(true);
    setSelectedMessages(new Set([messageId]));
  };
  const toggleSelected = (messageId: string) => {
    setSelectedMessages((prev) => {
      const next = new Set(prev);
      if (next.has(messageId)) next.delete(messageId); else next.add(messageId);
      return next;
    });
  };
  const exitSelection = () => {
    setSelectionMode(false);
    setSelectedMessages(new Set());
  };
  const messagesEndRef = useRef<HTMLDivElement>(null);
  const messagesContainerRef = useRef<HTMLDivElement>(null);
  const focusLoadingRef = useRef(false);
  const focusLoadedRef = useRef<string | null>(null);
  const typingSentRef = useRef(false);
  const typingStopRef = useRef<number | null>(null);
  const notifyTyping = React.useCallback((typing: boolean) => {
    const send = (value: boolean) => sendRealtimeFrame({ type: 'typing', conversationId: room.id, typing: value });
    if (typingStopRef.current) { window.clearTimeout(typingStopRef.current); typingStopRef.current = null; }
    if (typing) {
      if (!typingSentRef.current) {
        send(true);
        typingSentRef.current = true;
      }
      typingStopRef.current = window.setTimeout(() => {
        typingSentRef.current = false;
        send(false);
      }, 3500);
    } else if (typingSentRef.current) {
      typingSentRef.current = false;
      send(false);
    }
  }, [room.id]);
  useEffect(() => () => {
    if (typingStopRef.current) window.clearTimeout(typingStopRef.current);
    if (typingSentRef.current) {
      typingSentRef.current = false;
      sendRealtimeFrame({ type: 'typing', conversationId: room.id, typing: false });
    }
  }, [room.id]);
  const canModerate = user && ['admin', 'moderator'].includes(user.role);
  const isCreator = room.created_by === user?.id;

  useEffect(() => {
    const onRealtime = (event: Event) => {
      const data = (event as CustomEvent).detail;
      if (!data) return;
      const convId = data.conversationId || data.payload?.conversationId;
      if (convId && convId !== room.id) return;
      if (data.type === 'message.created' || data.type === 'message.updated' || data.type === 'message.deleted' || data.type === 'message.reaction' || data.type === 'conversation.updated') {
        void loadMessages();
        if (data.type === 'conversation.updated' || data.type === 'message.created') void updateUnreadCounts();
      }
      if (data.type === 'typing') {
        const payload = data.payload || {};
        const typingConversation = payload.conversationId || data.conversationId;
        if (typingConversation !== room.id) return;
        const typingUserId = String(payload.userId || '');
        if (!typingUserId || typingUserId === user?.id) return;
        if (payload.typing === false || payload.typing === 'false') {
          setTypingUsers((prev) => {
            if (!(typingUserId in prev)) return prev;
            const next = { ...prev };
            delete next[typingUserId];
            return next;
          });
          return;
        }
        const known = room.members_info?.find((member: any) => member.user_id === typingUserId);
        const name = payload.displayName || payload.display_name || payload.username || known?.display_name || known?.username || 'Кто-то';
        setTypingUsers((prev) => ({ ...prev, [typingUserId]: { name, expiresAt: Date.now() + 5000 } }));
      }
    };
    window.addEventListener('convert:realtime', onRealtime);
    return () => window.removeEventListener('convert:realtime', onRealtime);
  }, [room.id, user?.id, room.members_info]);

  // Expire stale typing indicators even if the peer never sends an explicit stop frame.
  useEffect(() => {
    if (Object.keys(typingUsers).length === 0) return;
    const timer = window.setInterval(() => {
      const now = Date.now();
      setTypingUsers((prev) => {
        const next: Record<string, { name: string; expiresAt: number }> = {};
        let changed = false;
        for (const [id, entry] of Object.entries(prev)) {
          if (entry.expiresAt > now) next[id] = entry;
          else changed = true;
        }
        return changed ? next : prev;
      });
    }, 1000);
    return () => window.clearInterval(timer);
  }, [typingUsers]);

  useEffect(() => {
    // Инициализируем счетчики меншенов и реакций из данных комнаты
    if (user && room.unread_mentions) {
      setUnreadMentions(room.unread_mentions[user.id] || 0);
    }
    if (user && room.unread_reactions) {
      setUnreadReactions(room.unread_reactions[user.id] || 0);
    }
    
    loadMessages();
    updateUnreadCounts();
    
    // Загружаем информацию о собеседнике для DM
    if (room.type === 'dm' && room.other_user) {
      setDmOtherUser(room.other_user);
    } else if (room.type === 'dm' && room.dm_participants && user) {
      const otherId = room.dm_participants.find(id => id !== user.id);
      if (otherId) {
        usersAPI.getById(otherId).then(data => setDmOtherUser(data.user)).catch(console.error);
      }
    }
    
    // Real-time обновление сообщений - как в Telegram (3 секунды)
    const interval = setInterval(() => {
      loadMessages();
      updateUnreadCounts();
    }, 2000); // Fallback polling; WebSocket events arrive immediately
    return () => clearInterval(interval);
  }, [room.id, room.unread_mentions, room.unread_reactions, user]);

  useEffect(() => {
    if (room.type === 'dm' || room.is_favorites) { setCaptchaChallenge(null); return; }
    let cancelled = false;
    botAPI.captchaStatus(room.id).then((res: any) => {
      if (!cancelled) setCaptchaChallenge(res?.required ? String(res.challenge || '') : null);
    }).catch(() => undefined);
    return () => { cancelled = true; };
  }, [room.id, room.features?.captcha]);

  // Обновление счетчиков упоминаний и реакций
  const updateUnreadCounts = async () => {
    try {
      const data = await roomsAPI.getAll();
      const currentRoomData = data.rooms.find((r: Room) => r.id === room.id);
      if (currentRoomData && user) {
        setUnreadMentions(currentRoomData.unread_mentions?.[user.id] || 0);
        setUnreadReactions(currentRoomData.unread_reactions?.[user.id] || 0);
        setCurrentRoom(currentRoomData);
      }
    } catch (error) {
      console.error('Failed to update unread counts:', error);
    }
  };

  // Отслеживание скролла для показа кнопки
  useEffect(() => {
    const container = messagesContainerRef.current;
    if (!container) return;

    const handleScroll = () => {
      const { scrollTop, scrollHeight, clientHeight } = container;
      const isNearBottom = scrollHeight - scrollTop - clientHeight < 200;
      setShowScrollButton(!isNearBottom);
      
      // Скрываем разделитель "Новые сообщения", когда пользователь дошёл до конца чата
      // или прокрутил последнее прочитанное сообщение выше видимой области.
      if (showNewMessagesDivider) {
        const distanceToBottom = scrollHeight - scrollTop - clientHeight;
        if (distanceToBottom <= 8) {
          setShowNewMessagesDivider(false);
          setLastReadMessageId(null);
        } else if (lastReadMessageId) {
          const lastReadElement = document.getElementById(`message-${lastReadMessageId}`);
          if (lastReadElement) {
            const containerRect = container.getBoundingClientRect();
            const messageRect = lastReadElement.getBoundingClientRect();
            if (messageRect.bottom < containerRect.top) {
              setShowNewMessagesDivider(false);
            }
          } else {
            setShowNewMessagesDivider(false);
          }
        }
      }
    };

    container.addEventListener('scroll', handleScroll);
    return () => container.removeEventListener('scroll', handleScroll);
  }, [showNewMessagesDivider, lastReadMessageId]);

  const scrollToBottom = () => {
    setShowNewMessagesDivider(false);
    setLastReadMessageId(null);
    messagesEndRef.current?.scrollIntoView({ behavior: 'smooth' });
  };

  const loadRoomMembers = async () => {
    try {
      if (room.members_info && room.members_info.length > 0) {
        setRoomMembers(room.members_info.map((m: any) => ({
          id: m.user_id,
          username: m.username,
          display_name: m.display_name,
          avatar_url: m.avatar_url,
          role: m.role || 'user',
          status: m.is_online ? 'online' : 'offline',
          created_at: new Date().toISOString(),
          email: '',
        })) as User[]);
        return;
      }
      const memberPromises = room.members.map((memberId: string) => usersAPI.getById(memberId));
      const memberData = await Promise.all(memberPromises);
      const members = memberData.map((data) => data.user).filter(Boolean);
      setRoomMembers(members);
    } catch (error) {
      console.error('Failed to load room members:', error);
    }
  };

  const loadMessages = async (retryCount = 0) => {
    try {
      const data = await messagesAPI.get(room.id, 100);
      // Фильтруем null и undefined сообщения
      const newMessages = data.messages.filter((msg: Message | null) => msg !== null && msg !== undefined);
      setHasMoreMessages(data.hasMore);
      setOlderCursor(data.nextBefore || null);
      
      // Проверяем новые упоминания
      if (messages.length > 0 && user) {
        const latestMessageId = messages[messages.length - 1]?.id;
        const newMessagesAfterLatest = newMessages.filter(
          (msg: Message) => msg && msg.created_at > (messages[messages.length - 1]?.created_at || '')
        );
        
        newMessagesAfterLatest.forEach((msg: Message) => {
          if (msg && msg.mentions?.includes(user.id) && msg.sender_id !== user.id) {
            const senderName = msg.sender_display_name || msg.sender_username;
            toast.info(`${senderName} упомянул вас`, {
              description: msg.content.substring(0, 50) + (msg.content.length > 50 ? '...' : ''),
            });
          }
        });
      }
      
      // Сохраняем позицию скролла перед обновлением
      const container = messagesContainerRef.current;
      const wasAtBottom = container ? 
        container.scrollHeight - container.scrollTop - container.clientHeight < 150 : false;
      
      // Обновляем при любых изменениях: новые/удалённые/отредактированные сообщения, реакции, прочтения, оформление.
      const fingerprint = chatMessagesFingerprint(newMessages);
      const messagesChanged = fingerprint !== lastMessagesFingerprintRef.current;
      if (messagesChanged) {
        lastMessagesFingerprintRef.current = fingerprint;
        // Keep already loaded older pages when the newest page is refreshed.
        const firstNew = newMessages[0]?.created_at || '';
        setMessages((prev) => {
          const older = prev.filter((m) => !String(m.id).startsWith('temp-') && firstNew && m.created_at < firstNew);
          return [...older, ...newMessages];
        });
        
        // Если были внизу, плавно прокручиваем к новым сообщениям
        if (wasAtBottom && container) {
          // Используем requestAnimationFrame для плавной прокрутки
          requestAnimationFrame(() => {
            container.scrollTop = container.scrollHeight;
          });
        }
      }
      
      // Успешная загрузка - отключаем loading
      setLoading(false);
    } catch (error: any) {
      console.error('Failed to load messages:', error);
      
      // Если ошибка "не являетесь участником" и это первая попытка, попробуем еще раз через секунду
      if (retryCount === 0 && error.message?.includes('участником')) {
        console.log('Retrying message load after 1 second...');
        setTimeout(() => loadMessages(1), 1000);
        // Не устанавливаем loading в false при retry
        return;
      }
      
      // После всех попыток или других ошибок - отключаем loading
      setLoading(false);
    }
  };

  const loadOlderMessages = async () => {
    if (loadingOlder || !hasMoreMessages || !olderCursor) return;
    setLoadingOlder(true);
    const container = messagesContainerRef.current;
    const previousHeight = container?.scrollHeight || 0;
    try {
      const data = await messagesAPI.get(room.id, 100, olderCursor);
      const older = data.messages.filter((msg: Message | null) => msg !== null && msg !== undefined);
      setMessages((prev) => {
        const seen = new Set(prev.map((m) => m.id));
        return [...older.filter((m) => !seen.has(m.id)), ...prev];
      });
      setHasMoreMessages(data.hasMore);
      setOlderCursor(data.nextBefore || null);
      if (container) {
        requestAnimationFrame(() => { container.scrollTop = container.scrollHeight - previousHeight; });
      }
    } catch (error: any) {
      toast.error(error?.message || 'Не удалось загрузить более ранние сообщения');
    } finally {
      setLoadingOlder(false);
    }
  };

  // Jump to a specific message when opened from a notification: scroll, highlight, and
  // fetch older pages when the target is outside the initial 100-message window.
  useEffect(() => {
    if (!focusMessageId) {
      focusLoadedRef.current = null;
      return;
    }
    let cancelled = false;
    const highlight = (element: HTMLElement) => {
      element.scrollIntoView({ behavior: 'smooth', block: 'center' });
      element.classList.add('highlight-message');
      setTimeout(() => element.classList.remove('highlight-message'), 2200);
      onFocusMessageHandled?.();
    };
    const existing = document.getElementById(`message-${focusMessageId}`);
    if (existing && !loading) {
      requestAnimationFrame(() => { if (!cancelled) highlight(existing); });
      return () => { cancelled = true; };
    }
    if (loading || focusLoadingRef.current || focusLoadedRef.current === focusMessageId) return () => { cancelled = true; };
    focusLoadingRef.current = true;
    void (async () => {
      try {
        let before = olderCursor;
        let more = hasMoreMessages;
        let found = false;
        const olderPages: Message[] = [];
        let pages = 0;
        while (!cancelled && !found && more && before && pages < 10) {
          pages += 1;
          const data = await messagesAPI.get(room.id, 100, before);
          const page = data.messages.filter((msg: Message | null) => msg !== null && msg !== undefined);
          if (page.some((msg) => msg.id === focusMessageId)) found = true;
          olderPages.unshift(...page);
          more = data.hasMore;
          before = data.nextBefore || null;
        }
        focusLoadedRef.current = focusMessageId;
        if (cancelled) return;
        if (olderPages.length) {
          setMessages((prev) => {
            const seen = new Set(prev.map((m) => m.id));
            return [...olderPages.filter((m) => !seen.has(m.id)), ...prev];
          });
          setHasMoreMessages(more);
          setOlderCursor(before);
        }
        if (!found) {
          const element = document.getElementById(`message-${focusMessageId}`);
          if (element) highlight(element);
          else {
            toast.info('Сообщение не найдено — возможно, оно удалено');
            onFocusMessageHandled?.();
          }
        }
      } catch {
        toast.error('Не удалось открыть сообщение');
        onFocusMessageHandled?.();
      } finally {
        focusLoadingRef.current = false;
      }
    })();
    return () => { cancelled = true; };
  }, [focusMessageId, loading, messages, hasMoreMessages, olderCursor, room.id, onFocusMessageHandled]);

  const handleSendMessage = async (content: string, type: Message['type'], replyTo?: string, editingMessageId?: string) => {
    try {
      // Если редактируем сообщение
      if (editingMessageId) {
        // Шифруем отредактированное сообщение
        const encryptedContent = await encryptMessageContent(content, sessionCrypto, room.id, type, false, () => toast.info('Отправлено без E2EE: у одного из участников нет зарегистрированного устройства'));
        await messagesAPI.edit(editingMessageId, encryptedContent);
        setEditingMessage(null);
        // Обновляем сообщения после редактирования
        loadMessages();
        return;
      }

      // Show the outgoing message immediately; encryption and network delivery happen in the background.
      const tempId = `temp-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
      const optimistic: Message = {
        id: tempId,
        room_id: room.id,
        sender_id: user?.id || '',
        sender_username: user?.username || '',
        sender_display_name: user?.display_name,
        sender_avatar: user?.avatar_url,
        content,
        type,
        reply_to: replyTo,
        created_at: new Date().toISOString(),
      };
      setMessages((prev) => [...prev, optimistic]);
      setTimeout(scrollToBottom, 0);

      // Шифрование (не блокируем отправку, если не готово - используется базовое шифрование)
      let encryptedContent: string;

      // Опросы не шифруются, так как их нужно парсить на сервере
      if (type === 'poll') {
        encryptedContent = content;
      } else {
        // Шифруем сообщение перед отправкой в базу
        encryptedContent = await encryptMessageContent(content, sessionCrypto, room.id, type, false, () => toast.info('Сообщение отправлено без E2EE: у одного из участников нет зарегистрированного устройства'));
        console.log('SessionCrypto: Message encrypted for database');
      }
      
      // Отправляем сообщение (зашифрованное или опрос)
      const sent = await messagesAPI.send(room.id, encryptedContent, type, replyTo);
      setMessages((prev) => prev.map((m) => (m.id === tempId ? sent.message : m)));
      setReplyingTo(null);
      
      // Трекинг достижений
      if (tracker) {
        // Первое сообщение (общее)
        tracker.checkFirstMessage();
        
        // Общее количество сообщений
        tracker.checkTotalMessages();
        
        // Ночное сообщение
        tracker.checkNightMessage();
        
        // Скорострел (10 сообщений за 15 секунд)
        tracker.checkSpeedShooter();
        
        // Новогоднее чудо
        tracker.checkNewYearMessage();
        
        // Ежедневная активность
        tracker.checkDailyActivity();
        
        // Проверка на парадокс
        tracker.checkParadoxMessage(content, new Date().toISOString());
        
        // Проверка упоминаний (5+ человек в одном сообщении)
        tracker.checkMentions(content);
        
        // Голосовое сообщение
        if (type === 'voice') {
          tracker.checkVoiceMessage();
        }
        
        // Фото
        if (type === 'image') {
          tracker.checkPhotoSent();
        }
        
        // Файл
        if (type === 'file') {
          tracker.checkFileSent();
        }
        
        // Видео кружочек
        if (type === 'video') {
          tracker.checkVideoCircleSent();
        }
        
        // Ответ на сообщение
        if (replyTo) {
          tracker.checkReply();
        }
      }
      
      // Reconcile with the durable list in the background (WebSocket events may already have arrived).
      void loadMessages();
      setTimeout(scrollToBottom, 100);
    } catch (error: any) {
      // Remove the optimistic bubble if the server rejected the message.
      setMessages((prev) => prev.filter((m) => !String(m.id).startsWith('temp-')));
      if (error?.code === 'CAPTCHA_REQUIRED') {
        const res = await botAPI.captchaStatus(room.id).catch(() => null);
        if (res?.required) setCaptchaChallenge(String(res.challenge || ''));
      }
      toast.error(error.message || 'Ошибка отправки сообщения');
    }
  };

  const handleDeleteMessage = async (messageId: string) => {
    try {
      await messagesAPI.delete(messageId);
      // Немедленно обновляем список сообщений
      await loadMessages();
    } catch (error: any) {
      console.error('Ошибка удаления:', error);
    }
  };

  const handlePinMessage = async (messageId: string) => {
    try {
      await roomsAPI.pinMessage(room.id, messageId);
      const roomsData = await roomsAPI.getAll();
      const updatedRoom = roomsData.rooms.find((r: Room) => r.id === room.id);
      if (updatedRoom) {
        setCurrentRoom(updatedRoom);
      }
    } catch (error: any) {
      console.error('Ошибка закрепления:', error);
    }
  };

  const handleUnpinMessage = async () => {
    try {
      await roomsAPI.unpinMessage(room.id);
      const roomsData = await roomsAPI.getAll();
      const updatedRoom = roomsData.rooms.find((r: Room) => r.id === room.id);
      if (updatedRoom) {
        setCurrentRoom(updatedRoom);
      }
    } catch (error: any) {
      console.error('Ошибка открепления:', error);
    }
  };

  const handleSearchUsers = async () => {
    if (!inviteQuery.trim()) return;

    try {
      const data = await usersAPI.search(inviteQuery, true);
      setSearchResults(data.users);
    } catch (error: any) {
      console.error('Ошибка поиска:', error);
    }
  };

  const handleInviteUser = async (userId: string) => {
    try {
      await roomsAPI.invite(room.id, userId);
      setShowInvite(false);
      setInviteQuery('');
      setSearchResults([]);
    } catch (error: any) {
      console.error('Ошибка приглашения:', error);
    }
  };

  const handleLeaveRoom = async () => {
    // parent list is refreshed after leaving through onRoomChanged
    try {
      // Проверяем, это Азкабан и пользователь забанен
      const isAzkaban = room.name === '🔒 Азкабан';
      if (isAzkaban && user?.banned) {
        toast.error('Забаненные пользователи не могут покинуть Азкабан');
        return;
      }
      
      await roomsAPI.leave(room.id);
      onRoomChanged?.();
      onBack();
    } catch (error: any) {
      console.error('Ошибка выхода:', error);
      toast.error(error.message || 'Не удалось покинуть комнату');
    }
  };

  const handleUserClick = (userId: string) => {
    if (onUserClickProp) {
      onUserClickProp(userId);
    }
  };

  // Прокрутка к следующему упоминанию
  const scrollToNextMention = async () => {
    if (!user) return;
    
    const mentionedMessages = messages.filter(m => 
      m && m.mentions && m.mentions.includes(user.id) && m.sender_id !== user.id
    );
    
    if (mentionedMessages.length > 0) {
      const firstMention = mentionedMessages[0];
      const element = document.getElementById(`message-${firstMention.id}`);
      if (element) {
        element.scrollIntoView({ behavior: 'smooth', block: 'center' });
        element.classList.add('highlight-message');
        setTimeout(() => element.classList.remove('highlight-message'), 2000);
      }
    } else {
      toast.info('Нет новых упоминаний');
    }

    try {
      await roomsAPI.markAsRead(room.id, true, false);
      setUnreadMentions(0);
    } catch (error: any) {
      console.error('Ошибка при отметке упоминаний как прочитанных:', error);
    }
  };

  // Прокрутка к сообщениям с реакциями
  const scrollToNextReaction = async () => {
    const reactedMessages = messages.filter(m => 
      m.sender_id === user!.id && 
      m.reactions && 
      Object.values(m.reactions).some(userIds => userIds.length > 0)
    );
    
    if (reactedMessages.length > 0) {
      const firstReaction = reactedMessages[reactedMessages.length - 1]; // Последнее сообщение с реакциями
      const element = document.getElementById(`message-${firstReaction.id}`);
      if (element) {
        element.scrollIntoView({ behavior: 'smooth', block: 'center' });
        element.classList.add('highlight-message');
        setTimeout(() => element.classList.remove('highlight-message'), 2000);
      }
    }

    await roomsAPI.markAsRead(room.id, false, true);
    setUnreadReactions(0);
  };

  // Инициализируем разделитель "Новые сообщения" и отмечаем чат прочитанным один раз при входе.
  // Важно не перезапускать это на каждом polling-обновлении списка сообщений, иначе плашка
  // возвращается, а скролл постоянно прыгает обратно к последнему прочитанному сообщению.
  useEffect(() => {
    if (!user || loading || messages.length === 0) return;
    if (readBoundaryRoomRef.current === room.id) return;
    readBoundaryRoomRef.current = room.id;

    const boundary = findUnreadBoundary(messages, room.last_read?.[user.id], user.id);
    if (boundary.hasUnread && boundary.lastReadMessageId) {
      setLastReadMessageId(boundary.lastReadMessageId);
      setShowNewMessagesDivider(true);
      setTimeout(() => {
        const messageElement = document.getElementById(`message-${boundary.lastReadMessageId}`);
        if (messageElement) messageElement.scrollIntoView({ behavior: 'smooth', block: 'center' });
        else scrollToBottom();
      }, 300);
    } else {
      setLastReadMessageId(null);
      setShowNewMessagesDivider(false);
      setTimeout(() => scrollToBottom(), 300);
    }

    // Открытый и видимый пользователю чат считается прочитанным на всех устройствах.
    if (document.visibilityState === 'visible') {
      const newestId = messages[messages.length - 1]?.id || null;
      if (newestId && lastMarkedReadIdRef.current !== newestId) {
        lastMarkedReadIdRef.current = newestId;
        roomsAPI.markAsRead(room.id, true, true).catch((error) => console.error('markAsRead failed:', error));
      }
    }
  }, [room.id, user, loading, messages, room.last_read]);

  // Новые входящие сообщения, пока пользователь находится внизу открытого чата, сразу считаются
  // прочитанными и не возвращают разделитель "Новые сообщения".
  useEffect(() => {
    if (!user || loading || messages.length === 0) return;
    if (document.visibilityState !== 'visible') return;
    const last = messages[messages.length - 1];
    if (!last || String(last.id).startsWith('temp-')) return;
    if (lastMarkedReadIdRef.current === last.id) return;
    const container = messagesContainerRef.current;
    const atBottom = !container || container.scrollHeight - container.scrollTop - container.clientHeight < 120;
    if (!atBottom) return;
    const hasUnread = last.sender_id !== user.id ||
      (room.unread_count?.[user.id] || 0) > 0 ||
      (room.unread_mentions?.[user.id] || 0) > 0 ||
      (room.unread_reactions?.[user.id] || 0) > 0;
    if (!hasUnread) {
      lastMarkedReadIdRef.current = last.id;
      return;
    }
    lastMarkedReadIdRef.current = last.id;
    roomsAPI.markAsRead(room.id, true, true).catch((error) => console.error('markAsRead failed:', error));
    setShowNewMessagesDivider(false);
    setLastReadMessageId(null);
    setUnreadMentions(0);
    setUnreadReactions(0);
  }, [messages, room.id, room.unread_count, room.unread_mentions, room.unread_reactions, user, loading]);

  const pinnedMessage = currentRoom.pinned_message_id
    ? messages.find(m => m.id === currentRoom.pinned_message_id)
    : null;
  
  const [pinnedMessageDecrypted, setPinnedMessageDecrypted] = useState<string | null>(null);
  
  // Расшифровка закрепленного сообщения
  useEffect(() => {
    const decryptPinned = async () => {
      if (!pinnedMessage) {
        setPinnedMessageDecrypted(null);
        return;
      }
      
      try {
        const decrypted = await decryptMessageContent(pinnedMessage.content, sessionCrypto, pinnedMessage);
        setPinnedMessageDecrypted(decrypted);
      } catch (error) {
        console.error('SessionCrypto: Failed to decrypt pinned message:', error);
        setPinnedMessageDecrypted('[🔒 Не удалось расшифровать]');
      }
    };
    
    decryptPinned();
  }, [pinnedMessage, sessionCrypto, e2eeReady]);

  const isMuted = user?.muted;
  const isBanned = user?.banned;
  const isAzkaban = room.name === '🔒 Азкабан';
  // В Азкабане забаненные могут писать, но мут действует
  const canSend = (isAzkaban ? !isMuted : (!isMuted && !isBanned)) && !captchaChallenge;
  const canLeaveRoom = !(isAzkaban && isBanned); // Нельзя покинуть Азкабан, если забанен
  const myRoomRole = currentRoom.member_roles?.[user?.id || ''] || currentRoom.members_info?.find((m: any) => m.user_id === user?.id)?.role;
  const canManageRoom = (canModerate || isCreator || myRoomRole === 'owner' || myRoomRole === 'admin' || myRoomRole === 'moderator') && !isAzkaban;
  const roomHelperVisible = currentRoom.type !== 'dm' && !currentRoom.is_favorites;

  // Показываем компонент управления комнатой, если он открыт
  if (showRoomManagement) {
    return <RoomManagement room={currentRoom} onBack={() => setShowRoomManagement(false)} />;
  }

  const filteredCount = searchQuery.trim()
    ? messages.filter((msg) => msg && (
        msg.content.toLowerCase().includes(searchQuery.toLowerCase()) ||
        msg.sender_username.toLowerCase().includes(searchQuery.toLowerCase()) ||
        (msg.sender_display_name || '').toLowerCase().includes(searchQuery.toLowerCase())
      )).length
    : messages.length;

  const chatTitle = room.type === 'dm' && dmOtherUser
    ? ((dmOtherUser as any).display_name || dmOtherUser.username)
    : (currentRoom.name || room.name);
  const dmOtherId = dmOtherUser?.id || room.other_user_id;
  const dmOnline = room.type === 'dm' && isUserOnline(dmOtherId, Boolean(dmOtherUser && (dmOtherUser as any).status === 'online'));
  const typingNames = Object.values(typingUsers).map((entry) => entry.name);
  const typingLabel = typingNames.length === 0
    ? ''
    : typingNames.length === 1
      ? `${typingNames[0]} печатает…`
      : `${typingNames[0]} и ещё ${typingNames.length - 1} печатают…`;

  return (
    <div className="cv-chat h-full flex flex-col">
      {/* Header */}
      <div className="cv-chat__header sticky top-0 z-30 flex items-center justify-between gap-2">
        <Button
          variant="ghost"
          size="icon"
          onClick={onBack}
          disabled={isAzkaban && isBanned}
          className="cv-mobile-back cv-icon-btn"
          title={isAzkaban && isBanned ? 'Вы не можете покинуть Азкабан, пока забанены' : 'Назад'}
          aria-label="Назад к списку чатов"
        >
          <ArrowLeft className="w-5 h-5" />
        </Button>
        <button
          type="button"
          className="cv-chat__identity"
          onClick={() => onToggleInfo?.()}
          title="Информация о чате"
          aria-label="Открыть информацию о чате"
        >
          <CvAvatar
            name={chatTitle}
            src={room.type === 'dm' ? dmOtherUser?.avatar_url : currentRoom.avatar_url}
            seed={room.type === 'dm' ? (dmOtherUser?.id || room.id) : room.id}
            frame={room.type === 'dm' ? (dmOtherUser as any)?.settings?.avatarFrame : undefined}
            group={room.type !== 'dm'}
            online={dmOnline}
          />
          <span className="cv-chat__identity-text">
            <h2 className="flex items-center gap-2 text-lg font-semibold tracking-tight">
              <span style={{ whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis' }}>{chatTitle}</span>
              {unreadMentions > 0 && (
                <Badge variant="default" className="flex items-center gap-1 text-xs"><AtSign className="w-3 h-3" />{unreadMentions}</Badge>
              )}
            </h2>
            <span className={`cv-chat__sub ${typingLabel || (room.type === 'dm' && dmOnline) ? 'is-online' : ''}`}>
              {typingLabel ? (
                <span>{typingLabel}</span>
              ) : room.type === 'dm' ? (
                <>
                  {dmOnline && <span className="cv-online-dot" />}
                  {dmOtherUser ? formatLastSeen((dmOtherUser as any).last_activity || (dmOtherUser as any).last_seen_at, dmOnline) : (dmOnline ? 'в сети' : 'Личные сообщения')}
                </>
              ) : (
                <button
                  type="button"
                  onClick={(event) => { event.stopPropagation(); loadRoomMembers(); setShowMembersModal(true); }}
                  className="hover:text-foreground transition-colors cursor-pointer bg-transparent border-0 p-0 font-inherit"
                  style={{ color: 'inherit', font: 'inherit' }}
                >
                  {room.members.length} участников · {room.type === 'public' ? 'публичный чат' : room.is_favorites ? 'избранное' : 'приватный чат'}
                </button>
              )}
            </span>
          </span>
        </button>

        <div className="cv-chat__actions flex gap-1">
          {room.type === 'private' && (
            <Dialog open={showInvite} onOpenChange={setShowInvite}>
              <DialogTrigger asChild>
                <button type="button" className="cv-header-btn" title="Пригласить участника" aria-label="Пригласить участника"><UserPlus className="w-4 h-4" /></button>
              </DialogTrigger>
              <DialogContent>
                <DialogHeader>
                  <DialogTitle>Пригласить пользователя</DialogTitle>
                </DialogHeader>
                <div className="space-y-4">
                  <div className="flex gap-2">
                    <Input
                      value={inviteQuery}
                      onChange={(e) => setInviteQuery(e.target.value)}
                      placeholder="Поиск пользователя..."
                      onKeyDown={(e) => e.key === 'Enter' && handleSearchUsers()}
                    />
                    <Button onClick={handleSearchUsers}>Найти</Button>
                  </div>
                  <div className="space-y-2">
                    {searchResults.map((searchUser) => (
                      <div key={searchUser.id} className="flex items-center justify-between p-2 border rounded">
                        <div>
                          <p>{searchUser.username}</p>
                          <p className="text-sm text-muted-foreground">{searchUser.display_name || ''}</p>
                        </div>
                        <Button size="sm" onClick={() => handleInviteUser(searchUser.id)} disabled={room.members.includes(searchUser.id)}>
                          {room.members.includes(searchUser.id) ? 'В комнате' : 'Пригласить'}
                        </Button>
                      </div>
                    ))}
                  </div>
                </div>
              </DialogContent>
            </Dialog>
          )}

          {room.type === 'dm' && dmFriendshipId && !room.is_favorites && dmFriendship.status === 'none' && (
            <button
              type="button"
              className="cv-header-btn"
              title="Добавить в друзья"
              aria-label="Добавить в друзья"
              disabled={dmFriendship.busy}
              onClick={() => void dmFriendship.sendRequest()}
            >
              <UserPlus className="w-4 h-4" />
            </button>
          )}
          {room.type === 'dm' && dmFriendshipId && !room.is_favorites && dmFriendship.status === 'incoming' && (
            <button
              type="button"
              className="cv-header-btn"
              title="Принять заявку в друзья"
              aria-label="Принять заявку в друзья"
              disabled={dmFriendship.busy}
              onClick={() => void dmFriendship.acceptRequest()}
            >
              <UserPlus className="w-4 h-4" />
            </button>
          )}
          {roomHelperVisible && (
            <button
              type="button"
              className={`cv-header-btn ${showBotPanel ? 'is-active' : ''}`}
              title="Помощник комнаты"
              aria-label="Помощник комнаты"
              onClick={() => setShowBotPanel(true)}
            >
              <Star className="w-4 h-4" />
            </button>
          )}
          {canManageRoom && (
            <button
              type="button"
              className="cv-header-btn"
              title="Управление чатом"
              aria-label="Управление чатом"
              onClick={() => setShowRoomManagement(true)}
            >
              <Settings className="w-4 h-4" />
            </button>
          )}
          <button
            type="button"
            className="cv-header-btn"
            title="Аудиозвонок"
            aria-label="Начать аудиозвонок"
            onClick={() => startCall(room.id, currentRoom.name || room.name, 'audio')}
            disabled={Boolean(user?.banned)}
          >
            <Phone className="w-4 h-4" />
          </button>
          <button
            type="button"
            className="cv-header-btn"
            title="Видеозвонок"
            aria-label="Начать видеозвонок"
            onClick={() => startCall(room.id, currentRoom.name || room.name, 'video')}
            disabled={Boolean(user?.banned)}
          >
            <Video className="w-4 h-4" />
          </button>
          <button
            type="button"
            className={`cv-header-btn ${showSearch ? 'is-active' : ''}`}
            title="Поиск в чате (Ctrl+F)"
            aria-label="Поиск в чате"
            onClick={() => setShowSearch(!showSearch)}
          >
            <Search className="w-4 h-4" />
          </button>
          <>
              <button
                type="button"
                className="cv-header-btn"
                title="Ещё"
                aria-label="Дополнительные действия"
                aria-haspopup="menu"
                onClick={(event) => {
                  const rect = (event.currentTarget as HTMLElement).getBoundingClientRect();
                  setMoreMenu({ x: rect.right - 220, y: rect.bottom + 6 });
                }}
              >
                <MoreVertical className="w-4 h-4" />
              </button>
              {moreMenu && (
                <CvMenu
                  x={moreMenu.x}
                  y={moreMenu.y}
                  onClose={() => setMoreMenu(null)}
                  items={[
                    ...(room.type === 'dm' && dmFriendshipId && !room.is_favorites && dmFriendship.status === 'none' ? [{ label: 'Добавить в друзья', icon: <UserPlus className="w-4 h-4" />, onClick: () => void dmFriendship.sendRequest() }] : []),
                    ...(room.type === 'dm' && dmFriendshipId && !room.is_favorites && dmFriendship.status === 'incoming' ? [{ label: 'Принять заявку в друзья', icon: <UserPlus className="w-4 h-4" />, onClick: () => void dmFriendship.acceptRequest() }] : []),
                    ...(onOpenFriends ? [{ label: 'Друзья и контакты', icon: <MessageCircle className="w-4 h-4" />, onClick: onOpenFriends }] : []),
                    ...(roomHelperVisible ? [{ label: 'Помощник комнаты', icon: <Star className="w-4 h-4" />, onClick: () => setShowBotPanel(true) }] : []),
                    ...(canManageRoom ? [{ label: 'Управление чатом', icon: <Settings className="w-4 h-4" />, onClick: () => setShowRoomManagement(true) }] : []),
                    ...(onToggleInfo ? [{ label: infoOpen ? 'Скрыть информацию' : 'Информация о чате', icon: <IconInfo className="w-4 h-4" />, onClick: () => onToggleInfo() }] : []),
                    ...(canLeaveRoom ? [{ label: room.type === 'dm' ? 'Удалить чат из списка' : 'Покинуть чат', icon: <LogOut className="w-4 h-4" />, danger: true, separatorBefore: true, onClick: handleLeaveRoom }] : []),
                  ]}
                />
              )}
          </>
          {onToggleInfo && (
            <button
              type="button"
              className={`cv-header-btn ${infoOpen ? 'is-active' : ''}`}
              title="Информация о чате"
              aria-label="Информация о чате"
              onClick={() => onToggleInfo()}
            >
              <IconInfo className="w-4 h-4" />
            </button>
          )}
        </div>
      </div>

      {/* Pinned Message - Sticky */}
      {pinnedMessage && (
        <div className="cv-pinned sticky top-[64px] z-20" onClick={() => {
          const el = document.getElementById(`message-${pinnedMessage.id}`);
          el?.scrollIntoView({ behavior: 'smooth', block: 'center' });
          el?.classList.add('highlight-message');
          setTimeout(() => el?.classList.remove('highlight-message'), 1700);
        }}>
          <span className="cv-pinned__bar" />
          <div className="flex items-center gap-2 flex-1 min-w-0">
            <Pin className="w-3.5 h-3.5 text-primary flex-shrink-0" />
            <div className="flex-1 min-w-0">
              <p className="text-sm truncate">
                <span className="text-muted-foreground">{pinnedMessage.sender_display_name || pinnedMessage.sender_username}: </span>
                {(() => {
                  const messageType = pinnedMessage.type;
                  
                  // Проверка типа сообщения (приоритет)
                  if (messageType === 'video') {
                    return '🎥 Видео';
                  }
                  if (messageType === 'voice' || messageType === 'audio') {
                    return '🎤 Голосовое';
                  }
                  
                  // Используем расшифрованное содержимое
                  const content = pinnedMessageDecrypted || pinnedMessage.content;
                  
                  // Проверка на markdown изображение
                  if (content && content.startsWith('![') && content.includes('](')) {
                    return '🖼️ Изображение';
                  }
                  
                  // Проверка на URL медиа (любой хост)
                  if (content && (content.startsWith('http://') || content.startsWith('https://'))) {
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
                  
                  // Обычный текст (расшифрованный)
                  if (content) {
                    return content.length > 50 ? content.substring(0, 50) + '...' : content;
                  }
                  
                  return '[🔒 Зашифровано]';
                })()}
              </p>
            </div>
          </div>
          {user && ['admin', 'moderator', 'vip'].includes(user.role) && (
            <button type="button" className="cv-btn cv-btn--ghost cv-btn--sm" onClick={(event) => { event.stopPropagation(); handleUnpinMessage(); }}>
              Открепить
            </button>
          )}
        </div>
      )}

      {/* Search Bar - Sticky */}
      {showSearch && (
        <div className="cv-searchbar sticky top-[64px] z-20">
          <Search className="w-4 h-4 text-muted-foreground" />
          <input
            ref={searchInputRef}
            value={searchQuery}
            onChange={(e) => setSearchQuery(e.target.value)}
            placeholder="Поиск по сообщениям в этом чате…"
            aria-label="Поиск по сообщениям"
            onKeyDown={(e) => { if (e.key === 'Escape') { setShowSearch(false); setSearchQuery(''); } }}
          />
          {searchQuery && <span className="text-xs text-muted-foreground whitespace-nowrap">{filteredCount} совп.</span>}
          <button type="button" className="cv-icon-btn" style={{ width: 30, height: 30 }} onClick={() => { setShowSearch(false); setSearchQuery(''); }} aria-label="Закрыть поиск">
            <svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round"><path d="M18 6 6 18M6 6l12 12" /></svg>
          </button>
        </div>
      )}

      {/* Messages Container with scroll button */}
      <div className="flex-1 relative">
        {selectionMode && (
          <div className="cv-selection-bar" role="toolbar" aria-label="Выбранные сообщения">
            <span>Выбрано: {selectedMessages.size}</span>
            <button type="button" onClick={exitSelection}>Отмена</button>
            <button
              type="button"
              className="is-primary"
              disabled={selectedMessages.size === 0}
              onClick={() => {
                const selected = messages.filter((m) => selectedMessages.has(m.id));
                if (selected.length) { setForwardingMessages(selected); setShowForwardDialog(true); }
              }}
            >Переслать</button>
          </div>
        )}
        <div
          ref={messagesContainerRef}
          className="cv-messages absolute inset-0 overflow-y-auto p-4 space-y-1 lg:space-y-1.5"
        >
          {loading ? (
            <div className="mx-auto w-full max-w-2xl flex flex-col gap-3 pt-4">
              {[0, 1, 2, 3, 4].map((i) => (
                <div key={i} className={`flex ${i % 2 ? 'justify-end' : 'justify-start'}`}>
                  <div className="cv-skeleton" style={{ height: i % 3 === 0 ? 54 : 38, width: `${38 + ((i * 13) % 28)}%`, borderRadius: 16 }} />
                </div>
              ))}
            </div>
          ) : messages.length === 0 ? (
            <div className="flex flex-col items-center justify-center h-full text-muted-foreground gap-2 text-center">
              <div className="cv-empty-list__icon"><MessageCircle /></div>
              <strong className="text-foreground">Пока пусто</strong>
              <span className="text-sm">Напишите первое сообщение — оно появится здесь.</span>
            </div>
          ) : (
            <>
              {hasMoreMessages && !searchQuery && (
                <div className="flex justify-center py-2">
                  <button type="button" className="cv-btn cv-btn--ghost cv-btn--sm" disabled={loadingOlder} onClick={() => void loadOlderMessages()}>
                    {loadingOlder ? 'Загружаем…' : 'Загрузить более ранние сообщения'}
                  </button>
                </div>
              )}
              {messages
                .filter(msg => msg !== null && msg !== undefined)
                .filter(msg =>
                  !searchQuery ||
                  msg.content.toLowerCase().includes(searchQuery.toLowerCase()) ||
                  msg.sender_username.toLowerCase().includes(searchQuery.toLowerCase()) ||
                  (msg.sender_display_name && msg.sender_display_name.toLowerCase().includes(searchQuery.toLowerCase()))
                )
                .map((message, index) => {
                  const replyToMsg = message.reply_to 
                    ? messages.find(m => m && m.id === message.reply_to)
                    : null;
                  
                  // Показываем разделитель "Новые сообщения" ПЕРЕД первым непрочитанным сообщением
                  // Первое непрочитанное сообщение - это первое сообщение после lastReadMessageId
                  const prevMessage = index > 0 ? messages[index - 1] : null;
                  const isFirstUnread = showNewMessagesDivider && 
                                       lastReadMessageId && 
                                       prevMessage?.id === lastReadMessageId;
                  
                  const prevForDay = index > 0 ? messages[index - 1] : null;
                  const showDayDivider = !searchQuery && (!prevForDay || new Date(prevForDay.created_at).toDateString() !== new Date(message.created_at).toDateString());

                  return (
                    <React.Fragment key={message.id}>
                      {showDayDivider && (
                        <div className="cv-day-divider"><span>{formatDayLabel(message.created_at)}</span></div>
                      )}
                      {isFirstUnread && (
                        <div className="sticky top-0 z-10 flex items-center gap-2 my-2 py-2 bg-background/95 backdrop-blur-sm border-y border-primary/30">
                          <div className="flex-1 h-px bg-primary/30"></div>
                          <span className="text-xs font-semibold text-primary px-3 py-1 bg-primary/10 rounded-full">
                            Новые сообщения
                          </span>
                          <div className="flex-1 h-px bg-primary/30"></div>
                        </div>
                      )}
                      <div
                        id={`message-${message.id}`}
                        className="animate-message-in transition-transform duration-200 ease-out hover:-translate-y-0.5"
                      >
                        <MessageBubble
                          message={message}
                          onReply={setReplyingTo}
                          onPin={handlePinMessage}
                          onDelete={handleDeleteMessage}
                          onUserClick={handleUserClick}
                          isPinned={message.id === currentRoom.pinned_message_id}
                          replyToMessage={replyToMsg}
                          onEdit={loadMessages}
                          onForward={handleForwardMessages}
                          selectionMode={selectionMode}
                          selected={selectedMessages.has(message.id)}
                          onToggleSelect={toggleSelected}
                          onStartSelection={startSelection}
                          onStartEdit={(msg) => {
                            setEditingMessage(msg);
                            setReplyingTo(null); // Отменяем ответ при начале редактирования
                          }}
                        />
                      </div>
                    </React.Fragment>
                  );
                })}
              <div ref={messagesEndRef} />
            </>
          )}
        </div>
        
        {/* Кнопки управления - зафиксированы в правом нижнем углу контейнера */}
        <div className="absolute bottom-4 right-4 z-20 flex flex-col gap-2">
          {/* Кнопка упоминаний */}
          {unreadMentions > 0 && (
            <Button
              onClick={scrollToNextMention}
              size="icon"
              className="rounded-full shadow-lg hover:shadow-xl transition-shadow bg-destructive hover:bg-destructive/90"
              variant="default"
            >
              <AtSign className="w-5 h-5" />
              {unreadMentions > 1 && (
                <span className="absolute -top-1 -right-1 w-5 h-5 bg-destructive-foreground text-destructive text-xs rounded-full flex items-center justify-center">
                  {unreadMentions}
                </span>
              )}
            </Button>
          )}
          
          {/* Кнопка реакций */}
          {unreadReactions > 0 && (
            <Button
              onClick={scrollToNextReaction}
              size="icon"
              className="rounded-full shadow-lg hover:shadow-xl transition-shadow bg-pink-500 hover:bg-pink-600"
              variant="default"
            >
              <Heart className="w-5 h-5" />
              {unreadReactions > 1 && (
                <span className="absolute -top-1 -right-1 w-5 h-5 bg-white text-pink-500 text-xs rounded-full flex items-center justify-center">
                  {unreadReactions}
                </span>
              )}
            </Button>
          )}
          
          {/* Кнопка прокрутки вниз */}
          {showScrollButton && (
            <Button
              onClick={scrollToBottom}
              size="icon"
              className="rounded-full shadow-lg hover:shadow-xl transition-shadow bg-primary text-primary-foreground z-30"
              variant="default"
            >
              <ArrowDown className="w-5 h-5" />
            </Button>
          )}
        </div>
      </div>

      {captchaChallenge && (
        <div className="border-t bg-primary/10 px-4 py-2 flex flex-wrap items-center gap-2 text-sm">
          <span>🛡 Подтвердите, что вы не робот: <b>{captchaChallenge}</b> =</span>
          <input
            value={captchaAnswer}
            onChange={(e) => setCaptchaAnswer(e.target.value)}
            inputMode="numeric"
            className="w-24 rounded-md border bg-background px-2 py-1 text-sm"
            placeholder="Ответ"
            onKeyDown={(e) => { if (e.key === 'Enter') { void (async () => {
              setCaptchaBusy(true);
              try {
                await botAPI.solveCaptcha(room.id, captchaAnswer);
                setCaptchaChallenge(null);
                setCaptchaAnswer('');
                toast.success('Проверка пройдена');
              } catch (err: any) { toast.error(err?.message || 'Неверный ответ'); }
              finally { setCaptchaBusy(false); }
            })(); } }}
          />
          <button
            type="button"
            disabled={captchaBusy || !captchaAnswer.trim()}
            className="cv-btn cv-btn--primary cv-btn--sm"
            onClick={() => {
              setCaptchaBusy(true);
              void botAPI.solveCaptcha(room.id, captchaAnswer).then(() => {
                setCaptchaChallenge(null);
                setCaptchaAnswer('');
                toast.success('Проверка пройдена');
              }).catch((err: any) => toast.error(err?.message || 'Неверный ответ')).finally(() => setCaptchaBusy(false));
            }}
          >
            Проверить
          </button>
        </div>
      )}

      {/* Composer */}
      <div className="cv-composer sticky bottom-0 z-20 border-t">
        {isBanned && !isAzkaban ? (
          <div className="p-4 bg-destructive/10 text-center">
            <p className="text-destructive">Вы заблокированы и находитесь в Азкабане</p>
          </div>
        ) : isMuted ? (
          <div className="p-4 bg-warning/10 text-center">
            <p className="text-warning">Вы в муте и не можете отправлять сообщения</p>
          </div>
        ) : (
          <>
            <MessageInput
              onSend={handleSendMessage}
              replyingTo={replyingTo}
              onCancelReply={() => setReplyingTo(null)}
              disabled={!canSend}
              roomId={room.id}
              allowPlaintext={true}
              editingMessage={editingMessage}
              onCancelEdit={() => setEditingMessage(null)}
              onTyping={notifyTyping}
            />
          </>
        )}
      </div>

      {/* Members Modal */}
      <MembersModal
        isOpen={showMembersModal}
        onClose={() => setShowMembersModal(false)}
        members={roomMembers}
        roomId={room.id}
        canModerate={canModerate || false}
        onUserClick={handleUserClick}
      />

      <Dialog open={showBotPanel} onOpenChange={setShowBotPanel}>
        <DialogContent className="max-w-lg max-h-[85vh] overflow-y-auto">
          <DialogHeader>
            <DialogTitle>Помощник комнаты</DialogTitle>
          </DialogHeader>
          <BotRoomPanel room={currentRoom} />
        </DialogContent>
      </Dialog>

      {/* Диалог пересылки сообщений */}
      {forwardingMessages.length > 0 && (
        <ForwardMessagesDialog
          open={showForwardDialog}
          onOpenChange={(open) => { setShowForwardDialog(open); if (!open) setForwardingMessages([]); }}
          messages={forwardingMessages}
          onForwardComplete={() => {
            setForwardingMessages([]);
            exitSelection();
          }}
        />
      )}
    </div>
  );
}