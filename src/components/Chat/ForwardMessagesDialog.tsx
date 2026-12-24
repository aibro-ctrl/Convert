import React, { useState, useEffect } from 'react';
import { fixMediaUrl } from '../../utils/urlFix';
import { Room, Message, roomsAPI, messagesAPI } from '../../utils/api';
import { useAuth } from '../../contexts/AuthContext';
import { Dialog, DialogContent, DialogHeader, DialogTitle } from '../ui/dialog';
import { Button } from '../ui/button';
import { Input } from '../ui/input';
import { Card, CardContent } from '../ui/card';
import { Badge } from '../ui/badge';
import { toast } from '../ui/sonner';
import { Search, ArrowRight, Check, X as XIcon, Users, MessageCircle } from '../ui/icons';
import { useSessionCrypto } from '../../contexts/SessionCryptoContext';
import { encryptMessageContent, decryptMessageContent } from '../../utils/messageEncryption';
import { useE2eeReadyVersion } from '../../hooks/useE2eeReady';
import { previewOf } from '../../utils/messagePreview';

interface ForwardMessagesDialogProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  messages: Message[];
  onForwardComplete?: () => void;
}

export function ForwardMessagesDialog({ 
  open, 
  onOpenChange, 
  messages,
  onForwardComplete 
}: ForwardMessagesDialogProps) {
  const { user } = useAuth();
  const sessionCrypto = useSessionCrypto();
  const e2eeReady = useE2eeReadyVersion();
  const [rooms, setRooms] = useState<Room[]>([]);
  const [selectedRooms, setSelectedRooms] = useState<Set<string>>(new Set());
  const [searchQuery, setSearchQuery] = useState('');
  const [loading, setLoading] = useState(false);
  const [forwarding, setForwarding] = useState(false);
  const [decryptedPreviews, setDecryptedPreviews] = useState<Map<string, string>>(new Map());

  useEffect(() => {
    if (open) {
      loadRooms();
    }
  }, [open]);

  // Расшифровка превью сообщений для списка чатов (независимо от legacy sessionCrypto)
  useEffect(() => {
    if (rooms.length === 0) { setDecryptedPreviews(new Map()); return; }
    let cancelled = false;
    const decryptPreviews = async () => {
      const previewMap = new Map<string, string>();
      for (const room of rooms) {
        const originalContent = room.last_message?.content || '';
        if (!originalContent) continue;
        const looksEncrypted = originalContent.includes('convert.e2ee.v1');
        if (!looksEncrypted) {
          previewMap.set(room.id, originalContent);
          continue;
        }
        try {
          const decrypted = await decryptMessageContent(originalContent, sessionCrypto, room.last_message as any);
          previewMap.set(room.id, decrypted.includes('convert.e2ee.v1') ? 'Зашифрованное сообщение' : decrypted);
        } catch {
          previewMap.set(room.id, 'Зашифрованное сообщение');
        }
      }
      if (!cancelled) setDecryptedPreviews(previewMap);
    };
    void decryptPreviews();
    return () => { cancelled = true; };
  }, [rooms, sessionCrypto, e2eeReady]);

  const loadRooms = async () => {
    try {
      setLoading(true);
      const data = await roomsAPI.getAll();
      // Фильтруем комнаты: показываем только те, в которые можно переслать
      // Исключаем комнаты "Избранное" и системные комнаты
      const availableRooms = data.rooms.filter((room: Room) => 
        !room.is_favorites && 
        !room.deleted &&
        room.name !== '🔒 Азкабан' &&
        (room.type === 'public' || room.members.includes(user?.id || ''))
      );
      setRooms(availableRooms);
    } catch (error: any) {
      console.error('Ошибка загрузки комнат:', error);
      toast.error('Не удалось загрузить список чатов');
    } finally {
      setLoading(false);
    }
  };

  const toggleRoomSelection = (roomId: string) => {
    const newSelection = new Set(selectedRooms);
    if (newSelection.has(roomId)) {
      newSelection.delete(roomId);
    } else {
      newSelection.add(roomId);
    }
    setSelectedRooms(newSelection);
  };

  const handleForward = async () => {
    if (selectedRooms.size === 0) {
      toast.error('Выберите хотя бы один чат');
      return;
    }

    if (messages.length === 0) {
      toast.error('Нет сообщений для пересылки');
      return;
    }

    try {
      setForwarding(true);
      
      // Пересылаем каждое сообщение в каждый выбранный чат
      for (const roomId of selectedRooms) {
        for (const message of messages) {
          try {
            // Расшифровываем сообщение для пересылки. Опросы сервер парсит сам, поэтому их
            // содержимое остаётся открытым JSON и не проходит повторное E2EE-шифрование.
            let content = message.content;
            if (message.type === 'poll') {
              content = await decryptMessageContent(message.content, sessionCrypto, message);
            } else if (message.type === 'text') {
              try {
                const decrypted = await decryptMessageContent(message.content, sessionCrypto, message);
                if (decrypted.includes('convert.e2ee.v1')) throw new Error('Нет ключа для расшифровки сообщения');
                // Шифруем заново для нового чата
                content = await encryptMessageContent(decrypted, sessionCrypto, roomId, message.type);
              } catch (error) {
                console.error('Ошибка расшифровки/шифрования при пересылке:', error);
                toast.error('Не удалось расшифровать сообщение для пересылки');
                continue;
              }
            }
            
            // Для медиа-файлов используем оригинальный URL
            if (message.type === 'video' || message.type === 'voice' || message.type === 'audio') {
              content = message.content;
            }

            // Отправляем сообщение в новый чат
            await messagesAPI.send(
              roomId,
              content,
              message.type,
              undefined,
              { forwardedFromId: message.id },
            );
          } catch (error: any) {
            console.error(`Ошибка пересылки сообщения ${message.id} в комнату ${roomId}:`, error);
          }
        }
      }

      toast.success(`Сообщения пересланы в ${selectedRooms.size} ${selectedRooms.size === 1 ? 'чат' : selectedRooms.size < 5 ? 'чата' : 'чатов'}`);
      setSelectedRooms(new Set());
      setSearchQuery('');
      onOpenChange(false);
      if (onForwardComplete) {
        onForwardComplete();
      }
    } catch (error: any) {
      console.error('Ошибка пересылки:', error);
      toast.error('Не удалось переслать сообщения');
    } finally {
      setForwarding(false);
    }
  };

  const filteredRooms = rooms.filter((room) =>
    room.name.toLowerCase().includes(searchQuery.toLowerCase())
  );

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="cv-forward-dialog">
        <div className="cv-forward-head">
          <span className="cv-forward-head__icon"><ArrowRight /></span>
          <div className="cv-forward-head__text">
            <h2>Переслать {messages.length} {messages.length === 1 ? 'сообщение' : messages.length < 5 ? 'сообщения' : 'сообщений'}</h2>
            <p>Выберите один или несколько чатов</p>
          </div>
          <button type="button" className="cv-icon-btn" onClick={() => onOpenChange(false)} aria-label="Закрыть">
            <XIcon />
          </button>
        </div>

        <div className="cv-forward-search">
          <Search />
          <input
            value={searchQuery}
            onChange={(e) => setSearchQuery(e.target.value)}
            placeholder="Поиск чатов…"
            aria-label="Поиск чатов для пересылки"
            autoFocus
          />
          {searchQuery && (
            <button type="button" onClick={() => setSearchQuery('')} aria-label="Очистить поиск"><XIcon /></button>
          )}
        </div>

        <div className="cv-forward-list">
          {loading ? (
            Array.from({ length: 4 }).map((_, i) => (
              <div key={i} className="cv-forward-room cv-forward-room--skeleton">
                <span className="cv-forward-room__avatar cv-skeleton" />
                <span className="cv-forward-room__body">
                  <span className="cv-skeleton" style={{ width: '42%', height: 13 }} />
                  <span className="cv-skeleton" style={{ width: '70%', height: 11 }} />
                </span>
              </div>
            ))
          ) : filteredRooms.length === 0 ? (
            <div className="cv-forward-empty">
              <MessageCircle />
              <span>{searchQuery ? 'Чаты не найдены' : 'Нет доступных чатов'}</span>
            </div>
          ) : (
            filteredRooms.map((room) => {
              const selected = selectedRooms.has(room.id);
              const isDm = room.type === 'dm';
              const preview = decryptedPreviews.get(room.id) || room.last_message?.content || '';
              const safePreview = preview.includes('convert.e2ee.v1') ? 'Зашифрованное сообщение' : preview;
              const name = room.name || 'Чат';
              const initials = name.trim().split(/\s+/).map((p) => p[0]).slice(0, 2).join('').toUpperCase();
              return (
                <button
                  key={room.id}
                  type="button"
                  className={`cv-forward-room${selected ? ' is-selected' : ''}`}
                  onClick={() => toggleRoomSelection(room.id)}
                  aria-pressed={selected}
                >
                  <span className="cv-forward-room__avatar">
                    {room.avatar_url ? <img src={fixMediaUrl(room.avatar_url)} alt="" /> : isDm ? initials : <Users />}
                  </span>
                  <span className="cv-forward-room__body">
                    <span className="cv-forward-room__title-row">
                      <span className="cv-forward-room__name">{name}</span>
                      <span className="cv-forward-room__tag">{room.type === 'public' ? 'Канал' : room.type === 'dm' ? 'Личный' : 'Группа'}</span>
                    </span>
                    <span className="cv-forward-room__preview">
                      {room.last_message?.sender_username ? `${(room.last_message as any).sender_display_name || room.last_message.sender_username}: ` : ''}
                      {(previewOf({ ...(room.last_message || {} as any), content: safePreview }) || 'Нет сообщений').slice(0, 90)}
                    </span>
                  </span>
                  <span className={`cv-forward-room__check${selected ? ' is-selected' : ''}`}>
                    {selected && <Check />}
                  </span>
                </button>
              );
            })
          )}
        </div>

        <div className="cv-forward-foot">
          <span className="cv-forward-foot__hint">
            {selectedRooms.size > 0 ? `Выбрано чатов: ${selectedRooms.size}` : 'Можно выбрать несколько чатов'}
          </span>
          <button
            type="button"
            className="cv-btn cv-btn--soft"
            onClick={() => { onOpenChange(false); setSelectedRooms(new Set()); setSearchQuery(''); }}
            disabled={forwarding}
          >
            Отмена
          </button>
          <button
            type="button"
            className="cv-btn cv-btn--primary cv-forward-submit"
            onClick={() => void handleForward()}
            disabled={selectedRooms.size === 0 || forwarding}
          >
            {forwarding ? 'Пересылаем…' : <><ArrowRight /> {selectedRooms.size === 0 ? 'Выберите чат' : `Переслать · ${selectedRooms.size}`}</>}
          </button>
        </div>
      </DialogContent>
    </Dialog>
  );
}
