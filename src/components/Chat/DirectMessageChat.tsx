import React, { useState, useEffect, useRef } from 'react';
import { DirectMessage, Message, dmAPI, messagesAPI, usersAPI, User } from '../../utils/api';
import { useAuth } from '../../contexts/AuthContext';
import { useSessionCrypto } from '../../contexts/SessionCryptoContext';
import { useCalls } from '../../contexts/CallContext';
import { useAchievements } from '../../contexts/AchievementsContext';
import { encryptMessageContent } from '../../utils/messageEncryption';
import { MessageBubble } from './MessageBubble';
import { MessageInput } from './MessageInput';
import { ForwardMessagesDialog } from './ForwardMessagesDialog';
import { Button } from '../ui/button';
import { Avatar, AvatarImage, AvatarFallback } from '../ui/avatar';
import { toast } from '../ui/sonner';
import { ArrowLeft, ArrowDown, Phone, Video } from '../ui/icons';
import { fixMediaUrl } from '../../utils/urlFix';

interface DirectMessageChatProps {
  dm: DirectMessage;
  onBack: () => void;
  onUserClick?: (userId: string) => void;
}

export function DirectMessageChat({ dm, onBack, onUserClick: onUserClickProp }: DirectMessageChatProps) {
  const { user } = useAuth();
  const sessionCrypto = useSessionCrypto();
  const { startCall } = useCalls();
  const { tracker } = useAchievements();
  const [messages, setMessages] = useState<Message[]>([]);
  const [loading, setLoading] = useState(true);
  const [replyingTo, setReplyingTo] = useState<Message | null>(null);
  const [selectionMode, setSelectionMode] = useState(false);
  const [selectedMessages, setSelectedMessages] = useState<Set<string>>(new Set());
  const [forwardingMessages, setForwardingMessages] = useState<Message[]>([]);
  const [showForwardDialog, setShowForwardDialog] = useState(false);
  const [otherUser, setOtherUser] = useState<User | null>(null);
  const [showScrollButton, setShowScrollButton] = useState(false);
  const [hasSentFirstMessage, setHasSentFirstMessage] = useState(false);
  const messagesEndRef = useRef<HTMLDivElement>(null);
  const messagesContainerRef = useRef<HTMLDivElement>(null);
  const lastFingerprintRef = useRef('');

  const messagesFingerprint = (list: Message[]) => list.map((m) => [
    m.id,
    m.content,
    m.edited_at || m.edited ? '1' : '0',
    m.deleted ? '1' : '0',
    m.reply_to || '',
    JSON.stringify(m.reactions || {}),
    (m.read_by || []).join(','),
  ].join(':')).join('|');

  useEffect(() => {
    loadMessages();
    loadOtherUser();
    
    // Real-time обновление сообщений - как в Telegram (3 секунды)
    const interval = setInterval(() => {
      loadMessages();
    }, 3000); // Real-time: обновление каждые 3 секунды
    
    return () => clearInterval(interval);
  }, [dm.id]);

  // Отслеживание скролла для показа кнопки
  useEffect(() => {
    const container = messagesContainerRef.current;
    if (!container) return;

    const handleScroll = () => {
      const { scrollTop, scrollHeight, clientHeight } = container;
      const isNearBottom = scrollHeight - scrollTop - clientHeight < 200;
      setShowScrollButton(!isNearBottom);
    };

    container.addEventListener('scroll', handleScroll);
    return () => container.removeEventListener('scroll', handleScroll);
  }, []);

  const loadOtherUser = async () => {
    const otherId = dm.participants.find(id => id !== user!.id);
    if (otherId) {
      try {
        const data = await usersAPI.getById(otherId);
        setOtherUser(data.user);
      } catch (error) {
        console.error('Failed to load user:', error);
      }
    }
  };

  const loadMessages = async () => {
    try {
      const data = await dmAPI.getMessages(dm.id, 100);
      const newMessages = data.messages.filter((msg: Message | null) => msg !== null && msg !== undefined);
      
      // Сохраняем позицию скролла перед обновлением
      const container = messagesContainerRef.current;
      const wasAtBottom = container ? 
        container.scrollHeight - container.scrollTop - container.clientHeight < 150 : false;
      
      // Обновляем при любых изменениях: новые/удалённые/отредактированные сообщения, реакции и прочтения.
      const fingerprint = messagesFingerprint(newMessages);
      const messagesChanged = fingerprint !== lastFingerprintRef.current;
      if (messagesChanged) {
        lastFingerprintRef.current = fingerprint;
        setMessages(newMessages);
        
        // Если были внизу, плавно прокручиваем к новым сообщениям
        if (wasAtBottom && container) {
          requestAnimationFrame(() => {
            container.scrollTop = container.scrollHeight;
          });
        }
      }
      
      setLoading(false);
    } catch (error: any) {
      console.error('Failed to load messages:', error);
      setLoading(false);
    }
  };

  const scrollToBottom = () => {
    messagesEndRef.current?.scrollIntoView({ behavior: 'smooth' });
  };

  const handleSendMessage = async (content: string, type: Message['type'], replyTo?: string) => {
    try {
      // Шифрование (не блокируем отправку, если не готово - используется базовое шифрование)
      let encryptedContent: string;

      // Определяем ID получателя (другой участник DM)
      const recipientId = dm.participants?.find(id => id !== user?.id);
      
      if (!recipientId) {
        console.error('E2EE: No recipient ID found for DM');
        toast.error('Не удалось определить получателя сообщения.');
        return;
      }

      // Шифруем сообщение перед отправкой в базу
      encryptedContent = await encryptMessageContent(content, sessionCrypto, dm.id, type);
      console.log('SessionCrypto: Direct message encrypted for database');
      
      // Отправляем ТОЛЬКО зашифрованное сообщение
      await dmAPI.sendMessage(dm.id, encryptedContent, type, replyTo);
      setReplyingTo(null);
      
      // Проверка на первое сообщение в ЛС
      if (!hasSentFirstMessage && tracker) {
        await tracker.checkFirstMessage();
        setHasSentFirstMessage(true);
      }
      
      // Проверка на голосовое сообщение
      if (type === 'voice' && tracker) {
        await tracker.checkVoiceMessage();
      }
      
      // Проверка на видео кружочек
      if ((type === 'video' || type === 'video_note') && tracker) {
        await tracker.checkVideoCircleSent();
      }
      
      // Проверка на ответ
      if (replyTo && tracker) {
        await tracker.checkReply();
      }
      
      // Дополнительные проверки
      if (tracker) {
        // Общее количество сообщений
        await tracker.checkTotalMessages();
        
        // Ночное сообщение
        await tracker.checkNightMessage();
        
        // Скорострел
        await tracker.checkSpeedShooter();
        
        // Упоминания
        await tracker.checkMentions(content);
        
        // Новогоднее чудо
        await tracker.checkNewYearMessage();
        
        // Парадокс
        await tracker.checkParadoxMessage(content, new Date().toISOString());
        
        // Ежедневная активность
        await tracker.checkDailyActivity();
      }
      
      await loadMessages();
      setTimeout(scrollToBottom, 100);
    } catch (error: any) {
      toast.error(error.message || 'Ошибка отправки сообщения');
    }
  };

  const handleDeleteMessage = async (messageId: string) => {
    try {
      await messagesAPI.delete(messageId);
      await loadMessages();
    } catch (error: any) {
      console.error('Ошибка удаления:', error);
      toast.error('Не удалось удалить сообщение');
    }
  };

  const handleUserClick = (userId: string) => {
    if (onUserClickProp) {
      onUserClickProp(userId);
    }
  };

  // Отмечать прочитанным при входе и при каждом новом входящем сообщении, пока чат открыт.
  useEffect(() => {
    if (document.visibilityState !== 'visible') return;
    const markAsRead = async () => {
      try {
        await dmAPI.markAsRead(dm.id);
      } catch (error) {
        console.error('Failed to mark as read:', error);
      }
    };
    markAsRead();
  }, [dm.id, messages.length]);

  const isMuted = user?.muted;
  const isBanned = user?.banned;
  const canSend = !isMuted && !isBanned;
  const startSelection = (messageId: string) => { setSelectionMode(true); setSelectedMessages(new Set([messageId])); };
  const toggleSelected = (messageId: string) => setSelectedMessages((prev) => {
    const next = new Set(prev);
    if (next.has(messageId)) next.delete(messageId); else next.add(messageId);
    return next;
  });
  const exitSelection = () => { setSelectionMode(false); setSelectedMessages(new Set()); };

  return (
    <div className="h-full flex flex-col">
      {/* Header */}
      <div className="sticky top-0 z-30 border-b p-4 pt-6 flex items-center justify-between bg-background">
        <div className="flex items-center gap-3">
          <Button 
            variant="ghost" 
            size="icon" 
            onClick={onBack}
          >
            <ArrowLeft className="w-5 h-5" />
          </Button>
          {otherUser && (
            <div className="flex items-center gap-3">
              <Avatar className="w-10 h-10">
                {(otherUser as any).avatar ? (
                  <AvatarImage src={fixMediaUrl((otherUser as any).avatar)} alt={otherUser.username} />
                ) : (
                  <AvatarFallback className="bg-primary/10 text-primary">
                    {((otherUser as any).display_name || otherUser.username).charAt(0).toUpperCase()}
                  </AvatarFallback>
                )}
              </Avatar>
              <div>
                <h2 className="font-semibold">
                  {(otherUser as any).display_name || otherUser.username}
                </h2>
                <p className="text-sm text-muted-foreground">
                  @{otherUser.username}
                </p>
              </div>
            </div>
          )}
        </div>
        <div className="flex items-center gap-2">
          <Button
            variant="outline"
            size="icon"
            title="Аудиозвонок"
            disabled={Boolean(user?.banned)}
            onClick={() => startCall(dm.id, (otherUser as any)?.display_name || otherUser?.username || 'Личный чат', 'audio')}
          >
            <Phone className="w-4 h-4" />
          </Button>
          <Button
            variant="outline"
            size="icon"
            title="Видеозвонок"
            disabled={Boolean(user?.banned)}
            onClick={() => startCall(dm.id, (otherUser as any)?.display_name || otherUser?.username || 'Личный чат', 'video')}
          >
            <Video className="w-4 h-4" />
          </Button>
        </div>
      </div>

      {/* Messages Container */}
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
        <div ref={messagesContainerRef} className="absolute inset-0 overflow-y-auto p-4">
          {loading ? (
            <div className="flex items-center justify-center h-full">
              Загрузка сообщений...
            </div>
          ) : messages.length === 0 ? (
            <div className="flex items-center justify-center h-full text-muted-foreground">
              Нет сообщений. Начните общение!
            </div>
          ) : (
            <>
              {messages
                .filter(msg => msg !== null && msg !== undefined)
                .map((message) => {
                  const replyToMsg = message.reply_to 
                    ? messages.find(m => m && m.id === message.reply_to)
                    : null;
                  
                  return (
                    <MessageBubble
                      key={message.id}
                      message={message}
                      onReply={setReplyingTo}
                      onPin={() => {}} // DM не поддерживает закрепление
                      onDelete={handleDeleteMessage}
                      onUserClick={handleUserClick}
                      isPinned={false}
                      replyToMessage={replyToMsg}
                      onEdit={loadMessages}
                      onForward={(msg) => { setForwardingMessages([msg]); setShowForwardDialog(true); }}
                      allowPin={false}
                      selectionMode={selectionMode}
                      selected={selectedMessages.has(message.id)}
                      onToggleSelect={toggleSelected}
                      onStartSelection={startSelection}
                    />
                  );
                })}
              <div ref={messagesEndRef} />
            </>
          )}
        </div>
        
        {/* Кнопка прокрутки вниз */}
        {showScrollButton && (
          <div className="absolute bottom-4 right-4 z-20">
            <Button
              onClick={scrollToBottom}
              size="icon"
              className="rounded-full shadow-lg hover:shadow-xl transition-shadow"
              variant="secondary"
            >
              <ArrowDown className="w-5 h-5" />
            </Button>
          </div>
        )}
      </div>

      {/* Input */}
      <div className="sticky bottom-0 z-20 bg-background border-t">
        {isBanned ? (
          <div className="p-4 bg-destructive/10 text-center">
            <p className="text-destructive">Вы заблокированы и не можете отправлять сообщения</p>
          </div>
        ) : isMuted ? (
          <div className="p-4 bg-warning/10 text-center">
            <p className="text-warning">Вы в муте и не можете отправлять сообщения</p>
          </div>
        ) : (
          <MessageInput
            onSend={handleSendMessage}
            replyingTo={replyingTo}
            onCancelReply={() => setReplyingTo(null)}
            disabled={!canSend}
            roomId={dm.id}
          />
        )}
      </div>
      {forwardingMessages.length > 0 && (
        <ForwardMessagesDialog
          open={showForwardDialog}
          onOpenChange={(open) => { setShowForwardDialog(open); if (!open) setForwardingMessages([]); }}
          messages={forwardingMessages}
          onForwardComplete={() => { setForwardingMessages([]); exitSelection(); }}
        />
      )}
    </div>
  );
}