import React, { useState, useRef, useEffect } from 'react';
import { Message, storageAPI } from '../../utils/api';
import { Button } from '../ui/button';
import { Textarea } from '../ui/textarea';
import { X, Send, Mic, Video, BarChart3, Circle, Square, Paperclip, Camera, SwitchCamera, Image as ImageIcon, Smile, Mail, Robot } from '../ui/icons';
import { Dialog, DialogContent, DialogHeader, DialogTitle } from '../ui/dialog';
import { Input } from '../ui/input';
import { Label } from '../ui/label';
import { Progress } from '../ui/progress';
import { Checkbox } from '../ui/checkbox';
import { toast } from '../ui/sonner';
import { compressImage, compressAudio, compressVideo } from '../../utils/imageCompression';
import { CustomEmojiPicker } from './CustomEmojiPicker';
import { useSessionCrypto } from '../../contexts/SessionCryptoContext';
import { useUiPreferences } from '../../contexts/UiPreferencesContext';
import { decryptMessageContent } from '../../utils/messageEncryption';
import { usersAPI, User } from '../../utils/api';
import { Avatar, AvatarFallback, AvatarImage } from '../ui/avatar';
import { fixMediaUrl } from '../../utils/urlFix';
import { uploadForConversation } from '../../utils/e2ee';
import { previewOf } from '../../utils/messagePreview';
import { useE2eeReadyVersion } from '../../hooks/useE2eeReady';

interface MessageInputProps {
  onSend: (content: string, type: Message['type'], replyTo?: string, editingMessageId?: string) => void;
  replyingTo: Message | null;
  onCancelReply: () => void;
  disabled?: boolean;
  editingMessage?: Message | null;
  onCancelEdit?: () => void;
  roomId?: string | null;
  allowPlaintext?: boolean;
  /** Reports whether the user is currently composing text (used for typing indicators). */
  onTyping?: (typing: boolean) => void;
  showBotButton?: boolean;
  onOpenBot?: () => void;
}

export function MessageInput({ onSend, replyingTo, onCancelReply, disabled, editingMessage, onCancelEdit, roomId, allowPlaintext = false, onTyping, showBotButton = false, onOpenBot }: MessageInputProps) {
  const { prefs: uiPrefs } = useUiPreferences();
  const [content, setContent] = useState('');
  const sessionCrypto = useSessionCrypto();
  const e2eeReady = useE2eeReadyVersion();
  const [replyPreview, setReplyPreview] = useState('');

  useEffect(() => {
    let cancelled = false;
    if (!replyingTo) { setReplyPreview(''); return; }
    const raw = replyingTo.content || '';
    if (!raw.includes('convert.e2ee.v1')) {
      setReplyPreview(previewOf(replyingTo));
      return;
    }
    setReplyPreview('Зашифрованное сообщение');
    void decryptMessageContent(raw, sessionCrypto, replyingTo).then((text) => {
      if (cancelled) return;
      const readable = text.includes('convert.e2ee.v1') ? 'Зашифрованное сообщение' : text;
      setReplyPreview(previewOf({ ...replyingTo, content: readable }));
    }).catch(() => { if (!cancelled) setReplyPreview('Зашифрованное сообщение'); });
    return () => { cancelled = true; };
  }, [replyingTo?.id, replyingTo?.content, sessionCrypto, e2eeReady]);
  
  // Устанавливаем текст редактируемого сообщения в поле ввода
  useEffect(() => {
    if (editingMessage) {
      // Расшифровываем сообщение для редактирования
      const decryptAndSetContent = async () => {
        try {
          const decrypted = await decryptMessageContent(editingMessage.content, sessionCrypto, editingMessage);
          setContent(decrypted);
          // Фокусируемся на поле ввода после небольшой задержки
          setTimeout(() => {
            textareaRef.current?.focus();
            // Устанавливаем курсор в конец текста
            if (textareaRef.current) {
              const length = textareaRef.current.value.length;
              textareaRef.current.setSelectionRange(length, length);
            }
          }, 100);
        } catch (error) {
          // Если не удалось расшифровать, используем оригинальный контент
          setContent(editingMessage.content);
          setTimeout(() => {
            textareaRef.current?.focus();
            if (textareaRef.current) {
              const length = textareaRef.current.value.length;
              textareaRef.current.setSelectionRange(length, length);
            }
          }, 100);
        }
      };
      decryptAndSetContent();
    } else {
      setContent('');
    }
  }, [editingMessage, sessionCrypto]);

  // Все состояния и ref'ы должны быть объявлены ДО useEffect
  const [showPollDialog, setShowPollDialog] = useState(false);
  const [pollQuestion, setPollQuestion] = useState('');
  const [pollOptions, setPollOptions] = useState(['', '']);
  const [isAnonymousPoll, setIsAnonymousPoll] = useState(false);
  const [uploadProgress, setUploadProgress] = useState<{ show: boolean; message: string; percent?: number }>({ show: false, message: '' });
  const [showAttachMenu, setShowAttachMenu] = useState(false);
  const [showAdvancedAttachMenu, setShowAdvancedAttachMenu] = useState(false);

  // Логирование для отладки
  useEffect(() => {
    console.log('Menu state changed:', { showAttachMenu, showAdvancedAttachMenu });
  }, [showAttachMenu, showAdvancedAttachMenu]);
  const [showEmojiMenu, setShowEmojiMenu] = useState(false);
  const [emojiPickerPosition, setEmojiPickerPosition] = useState({ x: 0, y: 0 });
  const [showMentionSuggestions, setShowMentionSuggestions] = useState(false);
  const [mentionQuery, setMentionQuery] = useState('');
  const [mentionSuggestions, setMentionSuggestions] = useState<User[]>([]);
  const [mentionIndex, setMentionIndex] = useState(0);
  const [mentionPosition, setMentionPosition] = useState({ start: 0, end: 0 });
  const textareaRef = useRef<HTMLTextAreaElement>(null);
  const attachButtonRef = useRef<HTMLButtonElement>(null);
  const attachMenuRef = useRef<HTMLDivElement>(null);
  const attachAdvancedMenuRef = useRef<HTMLDivElement>(null);
  const fileInputRef = useRef<HTMLInputElement>(null);
  const cameraInputRef = useRef<HTMLInputElement>(null);
  const emojiButtonRef = useRef<HTMLButtonElement>(null);
  const longPressTimerRef = useRef<NodeJS.Timeout | null>(null);
  const longPressTriggeredRef = useRef(false);

  // Закрытие меню по клику/тачу вне
  useEffect(() => {
    const handleOutside = (e: MouseEvent | TouchEvent) => {
      const target = e.target as Node;
      if (
        attachMenuRef.current?.contains(target) ||
        attachAdvancedMenuRef.current?.contains(target) ||
        attachButtonRef.current?.contains(target)
      ) {
        return;
      }
      setShowAttachMenu(false);
      setShowAdvancedAttachMenu(false);
    };
    if (showAttachMenu || showAdvancedAttachMenu) {
      document.addEventListener('mousedown', handleOutside);
      document.addEventListener('touchstart', handleOutside);
    }
    return () => {
      document.removeEventListener('mousedown', handleOutside);
      document.removeEventListener('touchstart', handleOutside);
    };
  }, [showAttachMenu, showAdvancedAttachMenu]);

  // Состояния для записи аудио
  const [isRecordingAudio, setIsRecordingAudio] = useState(false);
  const [audioRecordingTime, setAudioRecordingTime] = useState(0);
  const audioRecorderRef = useRef<MediaRecorder | null>(null);
  const audioStreamRef = useRef<MediaStream | null>(null);
  const audioChunksRef = useRef<Blob[]>([]);
  const audioTimerRef = useRef<NodeJS.Timeout | null>(null);
  const isAudioCancelledRef = useRef<boolean>(false);
  // One mic button: hold to record a voice note; holding for 3 seconds switches the same gesture to a circle.
  const holdTimerRef = useRef<NodeJS.Timeout | null>(null);
  const holdTriggeredRef = useRef(false);
  const pressStartRef = useRef(0);

  // Состояния для записи видео - ДОЛЖНЫ быть ДО useEffect, который их использует
  const [isRecordingVideo, setIsRecordingVideo] = useState(false);
  const [videoRecordingTime, setVideoRecordingTime] = useState(0);
  const [showVideoDialog, setShowVideoDialog] = useState(false);
  const [facingMode, setFacingMode] = useState<'user' | 'environment'>('user');
  const videoRecorderRef = useRef<MediaRecorder | null>(null);
  const videoChunksRef = useRef<Blob[]>([]);
  const videoTimerRef = useRef<NodeJS.Timeout | null>(null);
  const videoRef = useRef<HTMLVideoElement>(null);
  const streamRef = useRef<MediaStream | null>(null);
  const isVideoCancelledRef = useRef<boolean>(false);
  const uploadAbortRef = useRef<AbortController | null>(null);

  // Обновляем превью видео когда диалог открывается и поток готов
  useEffect(() => {
    if (showVideoDialog && streamRef.current) {
      // Небольшая задержка для того, чтобы video элемент успел отрендериться в DOM
      const timer = setTimeout(() => {
        if (videoRef.current && streamRef.current) {
          console.log('Setting video srcObject for preview in useEffect');
          try {
            videoRef.current.srcObject = streamRef.current;
            // Убеждаемся, что видео воспроизводится
            const playPromise = videoRef.current.play();
            if (playPromise !== undefined) {
              playPromise.catch((err) => {
                console.error('Error playing video preview:', err);
              });
            }
          } catch (err) {
            console.error('Error setting video srcObject:', err);
          }
        } else {
          console.warn('videoRef or streamRef is null in useEffect');
        }
      }, 200);
      
      return () => clearTimeout(timer);
    } else if (!showVideoDialog && videoRef.current) {
      // Очищаем поток когда диалог закрывается
      videoRef.current.srcObject = null;
    }
  }, [showVideoDialog]);

  // Закрываем меню прикрепления по клику вне его
  useEffect(() => {
    if (!showAttachMenu && !showAdvancedAttachMenu) return;

    const handleClickOutside = (e: MouseEvent | TouchEvent) => {
      const target = e.target as Node;
      
      // Проверяем, что клик был не по кнопке скрепки и не внутри меню
      if (
        attachButtonRef.current?.contains(target) ||
        attachMenuRef.current?.contains(target) ||
        attachAdvancedMenuRef.current?.contains(target)
      ) {
        return;
      }
      
      // Закрываем меню
      setShowAttachMenu(false);
      setShowAdvancedAttachMenu(false);
    };

    // Добавляем обработчики
    document.addEventListener('mousedown', handleClickOutside);
    document.addEventListener('touchstart', handleClickOutside);
    
    return () => {
      document.removeEventListener('mousedown', handleClickOutside);
      document.removeEventListener('touchstart', handleClickOutside);
    };
  }, [showAttachMenu, showAdvancedAttachMenu]);

  const handleSend = () => {
    if (!content.trim() || disabled) return;

    // Если редактируем сообщение, передаем его ID
    const editingMessageId = editingMessage?.id;
    onSend(content, 'text', replyingTo?.id, editingMessageId);
    onTyping?.(false);
    setContent('');
    if (textareaRef.current) {
      textareaRef.current.style.height = 'auto';
    }
    // Отменяем редактирование после отправки
    if (onCancelEdit) {
      onCancelEdit();
    }
  };

  const handleKeyDown = (e: React.KeyboardEvent) => {
    // Если открыты подсказки меншенов, обрабатываем навигацию
    if (showMentionSuggestions && mentionSuggestions.length > 0) {
      if (e.key === 'ArrowDown') {
        e.preventDefault();
        setMentionIndex((index) => (index + 1) % mentionSuggestions.length);
        return;
      }
      if (e.key === 'ArrowUp') {
        e.preventDefault();
        setMentionIndex((index) => (index - 1 + mentionSuggestions.length) % mentionSuggestions.length);
        return;
      }
      if (e.key === 'Enter' || e.key === 'Tab') {
        e.preventDefault();
        handleSelectMention(mentionSuggestions[Math.min(mentionIndex, mentionSuggestions.length - 1)]);
        return;
      }
      if (e.key === 'Escape') {
        setShowMentionSuggestions(false);
        setMentionIndex(0);
        return;
      }
    }

    if (e.key === 'Enter' && !e.shiftKey) {
      // Enter sends by default; when disabled in Settings, Ctrl/Cmd+Enter sends instead.
      const sendNow = uiPrefs.enterToSend
        ? !e.ctrlKey && !e.metaKey && !e.altKey
        : (e.ctrlKey || e.metaKey);
      if (sendNow) {
        e.preventDefault();
        handleSend();
      }
    }
  };

  const handleTextareaChange = (e: React.ChangeEvent<HTMLTextAreaElement>) => {
    const newContent = e.target.value;
    setContent(newContent);
    onTyping?.(newContent.trim().length > 0);
    
    // Автоматическое изменение высоты
    if (textareaRef.current) {
      textareaRef.current.style.height = 'auto';
      textareaRef.current.style.height = `${textareaRef.current.scrollHeight}px`;
    }

    // Поиск меншенов при вводе @
    const cursorPosition = textareaRef.current?.selectionStart || 0;
    const textBeforeCursor = newContent.substring(0, cursorPosition);
    const lastAtIndex = textBeforeCursor.lastIndexOf('@');
    
    if (lastAtIndex !== -1) {
      // Проверяем, что после @ нет пробела (значит это начало меншена)
      const textAfterAt = textBeforeCursor.substring(lastAtIndex + 1);
      if (!textAfterAt.includes(' ') && !textAfterAt.includes('\n')) {
        // Ищем совпадающих пользователей
        const query = textAfterAt.toLowerCase();
        setMentionQuery(query);
        setMentionPosition({ start: lastAtIndex, end: cursorPosition });
        setMentionIndex(0);
        searchMentionUsers(query);
        setShowMentionSuggestions(true);
      } else {
        setShowMentionSuggestions(false);
        setMentionIndex(0);
      }
    } else {
      setShowMentionSuggestions(false);
      setMentionIndex(0);
    }
  };

  const searchMentionUsers = async (query: string) => {
    if (!query.trim()) {
      setMentionSuggestions([]);
      return;
    }

    try {
      const data = await usersAPI.search(query, true);
      // Фильтруем по query и сортируем по display_name или username
      const filtered = (data.users || []).filter((user: User) => {
        const username = user.username?.toLowerCase() || '';
        const displayName = user.display_name?.toLowerCase() || '';
        return username.includes(query) || displayName.includes(query);
      });
      setMentionSuggestions(filtered.slice(0, 10)); // Ограничиваем до 10 результатов
    } catch (error) {
      console.error('Ошибка поиска пользователей для меншена:', error);
      setMentionSuggestions([]);
    }
  };

  // Вычисляем позицию меню относительно кнопки скрепки (одинаковая для обоих меню)
  const computeMenuPosition = () => {
    if (!attachButtonRef.current) return {};
    
    const buttonRect = attachButtonRef.current.getBoundingClientRect();
    const menuWidth = 256;
    const measured = attachMenuRef.current?.offsetHeight || 292;
    const menuHeight = Math.max(measured, 120);
    // Open above the composer when there is room, otherwise clamp to the viewport.
    let top = buttonRect.top - menuHeight - 10;
    let left = buttonRect.left;
    if (top < 10) top = Math.max(10, Math.min(buttonRect.bottom + 8, window.innerHeight - menuHeight - 10));
    if (left + menuWidth > window.innerWidth - 10) left = window.innerWidth - menuWidth - 10;
    if (left < 10) left = 10;
    
    return {
      top: `${top}px`,
      left: `${left}px`,
      width: `${menuWidth}px`,
    };
  };

  const handleSelectMention = (user: User) => {
    if (!textareaRef.current) return;
    setMentionIndex(0);

    // В сообщение всегда подставляем username (логин), а не display_name
    const username = user.username || '';
    const mentionText = `@${username} `;
    
    // Заменяем @query на @username
    const beforeMention = content.substring(0, mentionPosition.start);
    const afterMention = content.substring(mentionPosition.end);
    const newContent = beforeMention + mentionText + afterMention;
    
    setContent(newContent);
    setShowMentionSuggestions(false);
    
    // Устанавливаем курсор после меншена
    setTimeout(() => {
      if (textareaRef.current) {
        const newCursorPos = beforeMention.length + mentionText.length;
        textareaRef.current.focus();
        textareaRef.current.setSelectionRange(newCursorPos, newCursorPos);
      }
    }, 0);
  };

  const handlePaste = async (e: React.ClipboardEvent<HTMLTextAreaElement>) => {
    const items = e.clipboardData?.items;
    if (!items) return;

    // Проверяем наличие изображений в буфере обмена
    for (let i = 0; i < items.length; i++) {
      const item = items[i];
      
      if (item.type.startsWith('image/')) {
        e.preventDefault(); // Предотвращаем стандартную вставку
        
        const file = item.getAsFile();
        if (!file) continue;

        try {
          // Сжимаем изображение
          setUploadProgress({ show: true, message: 'Сжатие изображения...' });
          const compressedFile = await compressImage(file);

          // Загружаем в Supabase Storage с прогрессом
          const { url } = await uploadWithProgress(compressedFile, 'изображения');

          // Отправляем изображение
          onSend(`![image](${url})`, 'text', replyingTo?.id);
          setUploadProgress({ show: false, message: '' });
          toast.success('Изображение из буфера обмена отправлено');
        } catch (error: any) {
          console.error('Error uploading pasted image:', error);
          setUploadProgress({ show: false, message: '' });
          if (!isUploadAborted(error)) toast.error(error.message || 'Ошибка загрузки изображения');
        }
        
        return; // Обрабатываем только первое изображение
      }
    }
    
    // Если изображений нет, текст вставится автоматически
  };

  const uploadWithProgress = async (file: File, label: string) => {
    uploadAbortRef.current?.abort();
    const controller = new AbortController();
    uploadAbortRef.current = controller;
    setUploadProgress({ show: true, message: `Загрузка: ${label}`, percent: 0 });
    try {
      return await uploadForConversation(
        file,
        roomId,
        allowPlaintext,
        (percent) => {
          if (!controller.signal.aborted) setUploadProgress({ show: true, message: `Загрузка: ${label} — ${percent}%`, percent });
        },
        controller.signal,
      );
    } finally {
      if (uploadAbortRef.current === controller) uploadAbortRef.current = null;
    }
  };

  const cancelUpload = () => {
    uploadAbortRef.current?.abort();
    uploadAbortRef.current = null;
    setUploadProgress({ show: false, message: '' });
  };

  const isUploadAborted = (error: any) => error?.name === 'AbortError';

  const formatPollText = (question: string, options: string[], isAnonymous: boolean) => {
    const anonymousTag = isAnonymous ? ' 🔒 [Анонимный]' : '';
    return `📊 ${question}${anonymousTag}\n\n${options.map((opt, i) => `${i + 1}. ${opt}`).join('\n')}`;
  };

  const handleCreatePoll = () => {
    if (!pollQuestion.trim()) return;
    
    const validOptions = pollOptions.filter(opt => opt.trim());
    if (validOptions.length < 2) return;

    const anonymousTag = isAnonymousPoll ? ' 🔒 [Анонимный]' : '';
    const pollText = `📊 ${pollQuestion}${anonymousTag}\n\n${validOptions.map((opt, i) => `${i + 1}. ${opt}`).join('\n')}`;
    onSend(pollText, 'poll', replyingTo?.id);
    
    setShowPollDialog(false);
    setPollQuestion('');
    setPollOptions(['', '']);
    setIsAnonymousPoll(false);
  };

  const addPollOption = () => {
    setPollOptions([...pollOptions, '']);
  };

  const updatePollOption = (index: number, value: string) => {
    const newOptions = [...pollOptions];
    newOptions[index] = value;
    setPollOptions(newOptions);
  };

  const removePollOption = (index: number) => {
    if (pollOptions.length > 2) {
      setPollOptions(pollOptions.filter((_, i) => i !== index));
    }
  };

  // Функции для записи аудио
  const startAudioRecording = async () => {
    try {
      const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
      audioStreamRef.current = stream;
      const preferredMimes = ['audio/webm;codecs=opus', 'audio/webm', 'audio/mp4', 'audio/ogg'];
      const mimeType = preferredMimes.find((m) => typeof MediaRecorder !== 'undefined' && MediaRecorder.isTypeSupported?.(m)) || '';
      const mediaRecorder = mimeType ? new MediaRecorder(stream, { mimeType }) : new MediaRecorder(stream);
      audioRecorderRef.current = mediaRecorder;
      audioChunksRef.current = [];

      mediaRecorder.ondataavailable = (event) => {
        if (event.data.size > 0) {
          audioChunksRef.current.push(event.data);
        }
      };

      mediaRecorder.onstop = async () => {
        // Если запись была отменена, не отправляем
        if (isAudioCancelledRef.current) {
          isAudioCancelledRef.current = false;
          return;
        }
        
        const recordedType = (mediaRecorder.mimeType || mimeType || 'audio/webm').split(';')[0];
        const audioBlob = new Blob(audioChunksRef.current, { type: recordedType });
        const ext = recordedType.includes('mp4') ? 'm4a' : recordedType.includes('ogg') ? 'ogg' : 'webm';
        
        try {
          // Создаем файл из blob
          const audioFile = new File([audioBlob], `voice-${Date.now()}.${ext}`, { type: recordedType });
          
          // Загружаем в Supabase Storage с прогрессом
          const { url } = await uploadWithProgress(audioFile, 'голосового сообщения');
          
          // Отправляем голосовое сообщение
          onSend(url, 'voice', replyingTo?.id);
          setUploadProgress({ show: false, message: '' });
          toast.success('Голосовое сообщение отправлено');
        } catch (error: any) {
          console.error('Error uploading audio:', error);
          setUploadProgress({ show: false, message: '' });
          if (!isUploadAborted(error)) toast.error(error.message || 'Ошибка загрузки аудио');
        } finally {
          // Останавливаем все треки
          if (audioStreamRef.current) {
            audioStreamRef.current.getTracks().forEach(track => track.stop());
            audioStreamRef.current = null;
          }
          
          // Сбрасываем таймер
          setAudioRecordingTime(0);
          if (audioTimerRef.current) {
            clearInterval(audioTimerRef.current);
            audioTimerRef.current = null;
          }
        }
      };

      mediaRecorder.start();
      setIsRecordingAudio(true);
      setShowAttachMenu(false);
      setShowAdvancedAttachMenu(false);
      
      // Запускаем таймер
      audioTimerRef.current = setInterval(() => {
        setAudioRecordingTime(prev => prev + 1);
      }, 1000);

    } catch (error: any) {
      console.error('Ошибка при записи аудио:', error);
      
      let errorMessage = 'Не удалось получить доступ к микрофону.\n\n';
      
      if (error.name === 'NotAllowedError') {
        errorMessage += 'Необходимо разрешить доступ к микрофону:\n\n';
        
        // Определяем тип устройства
        const isMobile = /iPhone|iPad|iPod|Android/i.test(navigator.userAgent);
        
        if (isMobile) {
          errorMessage += '📱 На мобильном устройстве:\n';
          errorMessage += '1. В диалоге браузера нажмите "Разрешить"\n';
          errorMessage += '2. Если диалог не появился, проверьте настройки сайта в браузере\n';
          errorMessage += '3. iOS: Настройки > Safari > Камера и Микрофон\n';
          errorMessage += '4. Android: Настройки приложения браузера > Разрешения';
        } else {
          errorMessage += '💻 На компьютере:\n';
          errorMessage += '1. Нажмите на иконку 🔒 в адресной строке\n';
          errorMessage += '2. Найдите "Микрофон" и выберите "Разрешить"\n';
          errorMessage += '3. Обновите страницу';
        }
      } else if (error.name === 'NotFoundError') {
        errorMessage += 'Микрофон не обнаружен. Проверьте подключение микрофона.';
      } else if (error.name === 'NotReadableError') {
        errorMessage += 'Микрофон занят другим приложением. Закройте другие приложения, использующие микрофон.';
      } else {
        errorMessage += 'Убедитесь, что:\n';
        errorMessage += '• Микрофон подключен и работает\n';
        errorMessage += '• Разрешения для микрофона включены\n';
        errorMessage += '• Сайт открыт по HTTPS';
      }
      
      if (holdTimerRef.current) { clearTimeout(holdTimerRef.current); holdTimerRef.current = null; }
      toast.error(errorMessage, { duration: 8000 });
    }
  };

  const stopAudioRecording = () => {
    if (audioRecorderRef.current && isRecordingAudio) {
      audioRecorderRef.current.stop();
      setIsRecordingAudio(false);
    }
  };

  const cancelAudioRecording = () => {
    // Устанавливаем флаг отмены
    isAudioCancelledRef.current = true;
    
    if (audioRecorderRef.current && isRecordingAudio) {
      audioRecorderRef.current.stop();
      audioRecorderRef.current = null;
    }
    
    // Останавливаем все треки медиа-потока
    if (audioStreamRef.current) {
      audioStreamRef.current.getTracks().forEach(track => track.stop());
      audioStreamRef.current = null;
    }
    
      setIsRecordingAudio(false);
      audioChunksRef.current = [];
      setAudioRecordingTime(0);
      if (audioTimerRef.current) {
        clearInterval(audioTimerRef.current);
      audioTimerRef.current = null;
    }
  };

  const beginMicHold = () => {
    if (disabled || isRecordingVideo || isRecordingAudio) return;
    holdTriggeredRef.current = false;
    pressStartRef.current = Date.now();
    void startAudioRecording();
    if (holdTimerRef.current) clearTimeout(holdTimerRef.current);
    holdTimerRef.current = setTimeout(() => {
      holdTimerRef.current = null;
      if (!holdTriggeredRef.current) {
        holdTriggeredRef.current = true;
        cancelAudioRecording();
        setShowAttachMenu(false);
        void startVideoRecording();
      }
    }, 3000);
  };

  const endMicHold = () => {
    if (holdTimerRef.current) {
      clearTimeout(holdTimerRef.current);
      holdTimerRef.current = null;
    }
    if (holdTriggeredRef.current) {
      holdTriggeredRef.current = false;
      return;
    }
    const elapsed = Date.now() - pressStartRef.current;
    // Quick tap locks the voice recording so the user can send/cancel from the recording bar.
    // Pressing and holding at least 250 ms sends the voice note on release.
    if (elapsed >= 250) stopAudioRecording();
  };

  // Функции для записи видео
  const startVideoRecording = async () => {
    try {
      const stream = await navigator.mediaDevices.getUserMedia({ 
        video: { facingMode }, 
        audio: true 
      });
      
      streamRef.current = stream;
      
      // Открываем диалог ПЕРЕД установкой потока, чтобы video элемент был в DOM
      setShowVideoDialog(true);
      
      // Небольшая задержка для того, чтобы диалог успел отрендериться
      // useEffect также установит поток, но здесь делаем дополнительную установку для надежности
      await new Promise(resolve => setTimeout(resolve, 200));
      
      // Устанавливаем поток в video элемент для превью в реальном времени
      if (videoRef.current && streamRef.current) {
        console.log('Setting video srcObject in startVideoRecording');
        videoRef.current.srcObject = streamRef.current;
        // Убеждаемся, что видео воспроизводится
        videoRef.current.play().catch((err) => {
          console.error('Error playing video preview:', err);
        });
      }

      const preferredVideoMimes = [
        'video/webm;codecs=vp9,opus', 'video/webm;codecs=vp8,opus', 'video/webm', 'video/mp4',
      ];
      const mimeType = preferredVideoMimes.find((m) => typeof MediaRecorder !== 'undefined' && MediaRecorder.isTypeSupported?.(m)) || '';
      const mediaRecorder = mimeType ? new MediaRecorder(stream, { mimeType }) : new MediaRecorder(stream);
      videoRecorderRef.current = mediaRecorder;
      videoChunksRef.current = [];

      mediaRecorder.ondataavailable = (event) => {
        if (event.data.size > 0) {
          videoChunksRef.current.push(event.data);
        }
      };

      mediaRecorder.onstop = async () => {
        // Если запись была отменена, не отправляем
        if (isVideoCancelledRef.current) {
          isVideoCancelledRef.current = false;
          return;
        }

        const recordedType = (mediaRecorder.mimeType || mimeType || 'video/webm').split(';')[0];
        const ext = recordedType.includes('mp4') ? 'mp4' : 'webm';
        const videoBlob = new Blob(videoChunksRef.current, { type: recordedType });
        videoChunksRef.current = [];
        if (videoBlob.size === 0) {
          setUploadProgress({ show: false, message: '' });
          toast.error('Не удалось записать кружок — попробуйте ещё раз');
          return;
        }

        try {
          const videoFile = new File([videoBlob], `circle-${Date.now()}.${ext}`, { type: recordedType });
          const { url } = await uploadWithProgress(videoFile, 'кружка');
          onSend(url, 'video_note', replyingTo?.id);
          setUploadProgress({ show: false, message: '' });
          toast.success('Кружок отправлен');
        } catch (error: any) {
          console.error('Error uploading video:', error);
          setUploadProgress({ show: false, message: '' });
          if (!isUploadAborted(error)) toast.error(error.message || 'Ошибка загрузки видео');
        }
      };

      // Диалог уже открыт выше, просто запускаем запись
      setShowAttachMenu(false);
      setShowAdvancedAttachMenu(false);
      setIsRecordingVideo(true);
      mediaRecorder.start();
      
      // Запускаем таймер
      let seconds = 0;
      videoTimerRef.current = setInterval(() => {
        seconds += 1;
        setVideoRecordingTime(seconds);
        if (seconds >= 60) {
          stopVideoRecording();
        }
      }, 1000);

    } catch (error: any) {
      console.error('Ошибка при записи видео:', error);
      
      let errorMessage = 'Не удалось получить доступ к камере.\n\n';
      
      if (error.name === 'NotAllowedError') {
        errorMessage += 'Необходимо разрешить доступ к камере и микрофону:\n\n';
        
        // Определяем тип устройства
        const isMobile = /iPhone|iPad|iPod|Android/i.test(navigator.userAgent);
        
        if (isMobile) {
          errorMessage += '📱 На мобильном устройстве:\n';
          errorMessage += '1. В диалоге браузера нажмите "Разрешить"\n';
          errorMessage += '2. Если диалог не появился, проверьте настройки сайта\n';
          errorMessage += '3. iOS: Настройки > Safari > Камера и Микрофон\n';
          errorMessage += '4. Android: Настройки приложения браузера > Разрешения';
        } else {
          errorMessage += '💻 На компьютере:\n';
          errorMessage += '1. Нажмите на иконку 🔒 в адресной строке\n';
          errorMessage += '2. Найдите "Камера" и "Микрофон"\n';
          errorMessage += '3. Выберите "Разрешить" для обоих\n';
          errorMessage += '4. Обновите страницу';
        }
      } else if (error.name === 'NotFoundError') {
        errorMessage += 'Камера не обнаружена. Проверьте подключение камеры.';
      } else if (error.name === 'NotReadableError') {
        errorMessage += 'Камера занята другим приложением. Закройте другие приложения, использующие камеру.';
      } else {
        errorMessage += 'Убедитесь, что:\n';
        errorMessage += '• Камера подключена и работает\n';
        errorMessage += '• Разрешения для камеры включены\n';
        errorMessage += '• Сайт открыт по HTTPS';
      }
      
      toast.error(errorMessage, { duration: 8000 });
    }
  };

  const stopVideoRecording = () => {
    const recorder = videoRecorderRef.current;
    if (!recorder || recorder.state === 'inactive') return;
    // Stop recording and release camera/microphone immediately; otherwise the preview keeps
    // recording while the upload is running and the timer keeps growing.
    if (videoTimerRef.current) {
      clearInterval(videoTimerRef.current);
      videoTimerRef.current = null;
    }
    setIsRecordingVideo(false);
    setShowVideoDialog(false);
    setVideoRecordingTime(0);
    if (videoRef.current) videoRef.current.srcObject = null;
    try { recorder.stop(); } catch { /* already stopped */ }
    if (streamRef.current) {
      streamRef.current.getTracks().forEach((track) => track.stop());
      streamRef.current = null;
    }
  };

  const cancelVideoRecording = () => {
    // Устанавливаем флаг отмены
    isVideoCancelledRef.current = true;
    
    if (videoRecorderRef.current && isRecordingVideo) {
      videoRecorderRef.current.stop();
      videoRecorderRef.current = null;
    }
    
    // Останавливаем все треки медиа-потока
    if (streamRef.current) {
      streamRef.current.getTracks().forEach(track => track.stop());
      streamRef.current = null;
    }
    
    // Останавливаем видео элемент
    if (videoRef.current) {
      videoRef.current.srcObject = null;
    }
    
    setIsRecordingVideo(false);
    videoChunksRef.current = [];
    setShowVideoDialog(false);
    setVideoRecordingTime(0);
    if (videoTimerRef.current) {
      clearInterval(videoTimerRef.current);
      videoTimerRef.current = null;
    }
  };

  const switchCamera = async () => {
    if (!isRecordingVideo) return;
    const newFacingMode = facingMode === 'user' ? 'environment' : 'user';
    const track = streamRef.current?.getVideoTracks()[0];
    if (!track) return;
    let switched = false;
    // Change the active camera on the SAME track so MediaRecorder keeps recording without
    // interruption (stopping the track used to break video-note recording).
    try {
      await track.applyConstraints({ facingMode: { exact: newFacingMode } } as MediaTrackConstraints);
      const applied = track.getSettings().facingMode;
      switched = !applied || applied === newFacingMode;
    } catch { /* try ideal/deviceId fallbacks below */ }
    if (!switched) {
      try {
        await track.applyConstraints({ facingMode: { ideal: newFacingMode } } as MediaTrackConstraints);
        const applied = track.getSettings().facingMode;
        switched = !applied || applied === newFacingMode;
      } catch { /* try deviceId fallback below */ }
    }
    if (!switched) {
      try {
        const devices = (await navigator.mediaDevices.enumerateDevices()).filter((d) => d.kind === 'videoinput' && d.deviceId);
        const currentId = track.getSettings().deviceId;
        if (devices.length > 1) {
          const index = Math.max(0, devices.findIndex((d) => d.deviceId === currentId));
          const next = devices[(index + 1) % devices.length];
          if (next && next.deviceId !== currentId) {
            await track.applyConstraints({ deviceId: { exact: next.deviceId } } as MediaTrackConstraints);
            const afterId = track.getSettings().deviceId;
            switched = !afterId || afterId === next.deviceId;
          }
        }
      } catch { /* handled below */ }
    }
    if (switched) {
      setFacingMode(newFacingMode);
    } else {
      toast.error('Не удалось переключить камеру на этом устройстве');
    }
  };

  // Очистка при размонтировании
  useEffect(() => {
    return () => {
      if (audioTimerRef.current) clearInterval(audioTimerRef.current);
      if (videoTimerRef.current) clearInterval(videoTimerRef.current);
      if (streamRef.current) {
        streamRef.current.getTracks().forEach(track => track.stop());
      }
    };
  }, []);

  const formatTime = (seconds: number) => {
    const mins = Math.floor(seconds / 60);
    const secs = seconds % 60;
    return `${mins}:${secs.toString().padStart(2, '0')}`;
  };

  const handleFileSelect = (type: 'file' | 'camera') => {
    if (type === 'camera') {
      // Запускаем камеру для съемки фото
      startCameraCapture();
    } else {
      fileInputRef.current?.click();
    }
    setShowAttachMenu(false);
    setShowAdvancedAttachMenu(false);
  };

  // Функция для захвата фото с камеры
  const startCameraCapture = async () => {
    try {
      let currentFacingMode: 'user' | 'environment' = 'user';
      
      // Запрашиваем доступ к камере
      let stream = await navigator.mediaDevices.getUserMedia({ 
        video: { facingMode: currentFacingMode },
        audio: false 
      });
      
      // Создаем элемент video для превью
      const video = document.createElement('video');
      video.srcObject = stream;
      video.autoplay = true;
      video.playsInline = true;
      
      // Создаем canvas для захвата кадра
      const canvas = document.createElement('canvas');
      
      // Ждем пока видео загрузится
      await new Promise((resolve) => {
        video.onloadedmetadata = () => {
          canvas.width = video.videoWidth;
          canvas.height = video.videoHeight;
          resolve(null);
        };
      });
      
      // Функция переключения камеры
      const switchCamera = async () => {
        try {
          // Останавливаем текущий поток
          stream.getTracks().forEach(track => track.stop());
          
          // Переключаем режим
          currentFacingMode = currentFacingMode === 'user' ? 'environment' : 'user';
          
          // Запрашиваем новый поток
          stream = await navigator.mediaDevices.getUserMedia({ 
            video: { facingMode: currentFacingMode },
            audio: false 
          });
          
          video.srcObject = stream;
          
          // Обновляем размеры canvas
          await new Promise((resolve) => {
            video.onloadedmetadata = () => {
              canvas.width = video.videoWidth;
              canvas.height = video.videoHeight;
              resolve(null);
            };
          });
        } catch (error) {
          console.error('Error switching camera:', error);
          toast.error('Не удалось переключить камеру');
        }
      };
      
      // Показываем превью с кнопками
      const capturePhoto = () => {
        return new Promise<Blob>((resolve, reject) => {
          // Рисуем текущий кадр на canvas
          const context = canvas.getContext('2d');
          if (!context) {
            reject(new Error('Не удалось создать context'));
            return;
          }
          context.drawImage(video, 0, 0, canvas.width, canvas.height);
          
          // Конвертируем canvas в blob
          canvas.toBlob((blob) => {
            if (blob) {
              resolve(blob);
            } else {
              reject(new Error('Не удалось создать изображение'));
            }
          }, 'image/jpeg', 0.9);
        });
      };
      
      // Создаем временное модальное окно для превью
      const modal = document.createElement('div');
      modal.style.cssText = 'position: fixed; inset: 0; z-index: 9999; background: rgba(0,0,0,0.9); display: flex; flex-direction: column; align-items: center; justify-content: center;';
      
      video.style.cssText = 'max-width: 90vw; max-height: 70vh; border-radius: 12px;';
      modal.appendChild(video);
      
      const buttonContainer = document.createElement('div');
      buttonContainer.style.cssText = 'display: flex; gap: 16px; margin-top: 24px;';
      
      const switchBtn = document.createElement('button');
      switchBtn.textContent = '🔄 Переключить';
      switchBtn.style.cssText = 'padding: 12px 24px; background: #8b5cf6; color: white; border: none; border-radius: 8px; cursor: pointer; font-size: 16px;';
      switchBtn.onclick = switchCamera;
      
      const captureBtn = document.createElement('button');
      captureBtn.textContent = '📸 Сделать фото';
      captureBtn.style.cssText = 'padding: 12px 24px; background: #3b82f6; color: white; border: none; border-radius: 8px; cursor: pointer; font-size: 16px;';
      
      const cancelBtn = document.createElement('button');
      cancelBtn.textContent = '✖️ Отмена';
      cancelBtn.style.cssText = 'padding: 12px 24px; background: #ef4444; color: white; border: none; border-radius: 8px; cursor: pointer; font-size: 16px;';
      
      buttonContainer.appendChild(switchBtn);
      buttonContainer.appendChild(captureBtn);
      buttonContainer.appendChild(cancelBtn);
      modal.appendChild(buttonContainer);
      
      document.body.appendChild(modal);
      
      // Обработчики кнопок
      captureBtn.onclick = async () => {
        try {
          const photoBlob = await capturePhoto();
          
          // Останавливаем поток
          stream.getTracks().forEach(track => track.stop());
          document.body.removeChild(modal);
          
          // Загружаем фото
          const photoFile = new File([photoBlob], `photo-${Date.now()}.jpg`, { type: 'image/jpeg' });
          
          setUploadProgress({ show: true, message: 'Сжатие изображения...' });
          const compressedFile = await compressImage(photoFile);
          
          const { url } = await uploadWithProgress(compressedFile, 'фото');
          
          onSend(`![image](${url})`, 'text', replyingTo?.id);
          setUploadProgress({ show: false, message: '' });
          toast.success('Фото отправлено');
        } catch (error: any) {
          console.error('Error capturing photo:', error);
          toast.error(error.message || 'Ошибка захвата фото');
          setUploadProgress({ show: false, message: '' });
        }
      };
      
      cancelBtn.onclick = () => {
        stream.getTracks().forEach(track => track.stop());
        document.body.removeChild(modal);
      };
      
    } catch (error: any) {
      console.error('Error accessing camera:', error);
      toast.error(error.message || 'Не удалось получить доступ к камере');
    }
  };

  const handleAddEmoji = (emoji: any) => {
    // Поддержка как объекта emoji-mart, так и строки
    const native = typeof emoji === 'string' ? emoji : (emoji.native || emoji.shortcodes || '');
    if (!native) return;
    setContent((prev) => prev + native);
    setShowEmojiMenu(false);
    textareaRef.current?.focus();
  };

  // Вычисляем позицию emoji picker при открытии - убрано, позиция устанавливается в onClick

  const handleFileChange = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    if (!file) return;

    // Сбрасываем input сразу
    if (fileInputRef.current) {
      fileInputRef.current.value = '';
    }
    if (cameraInputRef.current) {
      cameraInputRef.current.value = '';
    }

    try {
      let processedFile = file;
      const fileType = file.type;

      // Сжимаем изображения
      if (fileType.startsWith('image/')) {
        setUploadProgress({ show: true, message: 'Сжатие изображения...' });
        processedFile = await compressImage(file);
      }

      // Проверка размера после сжатия
      const maxSize = 50 * 1024 * 1024; // 50 МБ
      if (processedFile.size > maxSize) {
        setUploadProgress({ show: false, message: '' });
        toast.error('Файл слишком большой. Максимальный размер: 50 МБ');
        return;
      }

      // Загружаем файл в Supabase Storage с прогрессом
      const { url } = await uploadWithProgress(processedFile, 'файла');

      // Определяем тип сообщения и отправляем
      let messageType: Message['type'] = 'text';
      if (fileType.startsWith('image/')) {
        messageType = 'text';
        onSend(`![image](${url})`, messageType, replyingTo?.id);
      } else if (fileType.startsWith('video/')) {
        messageType = 'video';
        onSend(url, messageType, replyingTo?.id);
      } else if (fileType.startsWith('audio/')) {
        messageType = 'voice';
        onSend(url, messageType, replyingTo?.id);
      } else {
        messageType = 'text';
        onSend(`📎 [${file.name}](${url})`, messageType, replyingTo?.id);
      }

      setUploadProgress({ show: false, message: '' });
      toast.success('Файл отправлен');
    } catch (error: any) {
      console.error('Error uploading file:', error);
      setUploadProgress({ show: false, message: '' });
      if (!isUploadAborted(error)) toast.error(error.message || 'Ошибка загрузки файла');
    }
  };

  const menuStyle = computeMenuPosition();
  const waveHeights = [10, 17, 24, 14, 21, 11, 19, 25, 15, 22, 12, 18, 23, 13, 20];

  return (
    <div className="cv-composer relative">
      <input ref={fileInputRef} type="file" className="hidden" onChange={handleFileChange} accept="image/*,video/*,audio/*,.pdf,.doc,.docx,.txt,.zip" />
      <input ref={cameraInputRef} type="file" className="hidden" onChange={handleFileChange} accept="image/*" capture="environment" />

      {uploadProgress.show && (
        <div className="cv-upload" role="status" aria-live="polite" style={{ flexDirection: 'column', alignItems: 'stretch', gap: 6 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
            <span className="cv-upload__spinner" />
            <span className="cv-upload__text" style={{ flex: 1 }}>{uploadProgress.message}</span>
            {uploadProgress.percent !== undefined && (
              <button type="button" className="cv-upload__cancel" onClick={cancelUpload}>Отмена</button>
            )}
          </div>
          <span className="cv-upload__bar" aria-hidden="true">
            <i style={{ width: `${Math.max(4, Math.min(100, uploadProgress.percent ?? 8))}%` }} />
          </span>
        </div>
      )}

      {replyingTo && (
        <div className="cv-composer-reply">
          <span className="cv-composer-reply__bar" />
          <div className="cv-composer-reply__body">
            <span className="cv-composer-reply__title">Ответ · {replyingTo.sender_display_name || replyingTo.sender_username}</span>
            <span className="cv-composer-reply__text">{replyPreview || previewOf(replyingTo)}</span>
          </div>
          <button type="button" className="cv-icon-btn" onClick={onCancelReply} aria-label="Отменить ответ"><X /></button>
        </div>
      )}

      {isRecordingAudio && (
        <div className="cv-recbar" role="status" aria-live="polite">
          <span className="cv-recbar__pulse" aria-hidden="true" />
          <span className="cv-recbar__timer">{formatTime(audioRecordingTime)}</span>
          <span className="cv-recbar__label">Запись голосового…</span>
          <span className="cv-recbar__wave" aria-hidden="true">
            {waveHeights.map((h, i) => <i key={i} style={{ height: h, animationDelay: `${i * 70}ms` }} />)}
          </span>
          <button type="button" className="cv-recbar__btn cv-recbar__btn--cancel" onClick={cancelAudioRecording} aria-label="Отменить запись" title="Отменить"><X /></button>
          <button type="button" className="cv-recbar__btn cv-recbar__btn--send" onClick={stopAudioRecording} aria-label="Отправить голосовое сообщение" title="Отправить"><Send /></button>
        </div>
      )}

      <div className="cv-composer-row">
        <div className="cv-composer-field">
          <button
            ref={attachButtonRef}
            type="button"
            onClick={(e) => {
              e.stopPropagation();
              setShowAttachMenu((v) => !v);
            }}
            disabled={disabled || isRecordingAudio || isRecordingVideo}
            title="Прикрепить"
            aria-label="Прикрепить"
            aria-expanded={showAttachMenu}
            className="cv-composer-btn"
          >
            <Paperclip />
          </button>

          {showBotButton && (
            <button
              type="button"
              onClick={(e) => { e.stopPropagation(); onOpenBot?.(); }}
              disabled={isRecordingAudio || isRecordingVideo}
              title="Помощник комнаты"
              aria-label="Помощник комнаты"
              className="cv-composer-btn"
              style={{ marginLeft: 4 }}
            >
              <Robot />
            </button>
          )}

          {isRecordingAudio ? (
            <div className="cv-composer-recording" aria-hidden="true">
              Идёт запись голосового сообщения — нажмите <Send style={{ width: 13, height: 13, display: 'inline', verticalAlign: '-2px', margin: '0 2px' }} />, чтобы отправить
            </div>
          ) : (
            <Textarea
              ref={textareaRef}
              value={content}
              onChange={handleTextareaChange}
              onKeyDown={handleKeyDown}
              onPaste={handlePaste}
              placeholder={disabled ? 'Вы не можете отправлять сообщения' : 'Написать сообщение…'}
              disabled={disabled}
              className="scrollbar-thin"
              rows={1}
            />
          )}

          <div className="cv-composer-actions">
            <button
              ref={emojiButtonRef}
              type="button"
              onClick={(e) => {
                e.stopPropagation();
                if (emojiButtonRef.current) {
                  const rect = emojiButtonRef.current.getBoundingClientRect();
                  setEmojiPickerPosition({ x: rect.right, y: rect.bottom });
                }
                setShowAttachMenu(false);
                setShowEmojiMenu((v) => !v);
              }}
              disabled={disabled || isRecordingAudio || isRecordingVideo}
              title="Эмодзи"
              aria-label="Эмодзи"
              aria-expanded={showEmojiMenu}
              className="cv-composer-btn"
            >
              <Smile />
            </button>

            {isRecordingAudio ? (
              <button type="button" onClick={stopAudioRecording} className="cv-send-btn" aria-label="Отправить голосовое сообщение" title="Отправить голосовое">
                <Send />
              </button>
            ) : content.trim() ? (
              <button type="button" onClick={handleSend} disabled={disabled} className="cv-send-btn" aria-label="Отправить сообщение" title="Отправить">
                <Send />
              </button>
            ) : (
              <button
                type="button"
                className="cv-composer-btn cv-composer-btn--mic cv-hold-mic"
                disabled={disabled || isRecordingVideo}
                title="Удерживайте — голосовое, 3 сек — кружок"
                aria-label="Записать голосовое сообщение или кружок: удерживайте 3 секунды для кружка"
                onPointerDown={(e) => {
                  if (e.pointerType === 'mouse' && e.button !== 0) return;
                  e.preventDefault();
                  try { e.currentTarget.setPointerCapture(e.pointerId); } catch { /* ignore */ }
                  beginMicHold();
                }}
                onPointerUp={(e) => {
                  e.preventDefault();
                  endMicHold();
                }}
                onPointerCancel={() => endMicHold()}
                onContextMenu={(e) => e.preventDefault()}
              >
                <Mic />
              </button>
            )}
          </div>
        </div>
      </div>

      {showEmojiMenu && (
        <CustomEmojiPicker
          onEmojiSelect={(emoji) => {
            handleAddEmoji(emoji);
            setShowEmojiMenu(false);
          }}
          onClose={() => setShowEmojiMenu(false)}
          position={emojiPickerPosition}
        />
      )}

      {showAttachMenu && attachButtonRef.current && (
        <div ref={attachMenuRef} className="cv-attach" style={menuStyle} role="menu" aria-label="Прикрепить">
          <button type="button" role="menuitem" className="cv-attach__item" onClick={() => { setShowAttachMenu(false); startVideoRecording(); }}>
            <span className="cv-attach__icon cv-attach__icon--violet"><Video /></span>
            <span className="cv-attach__label">Кружок<span className="cv-attach__hint">Видеосообщение до 60 секунд</span></span>
          </button>
          <button type="button" role="menuitem" className="cv-attach__item" onClick={() => { setShowAttachMenu(false); handleFileSelect('file'); }}>
            <span className="cv-attach__icon cv-attach__icon--blue"><ImageIcon /></span>
            <span className="cv-attach__label">Фото и видео<span className="cv-attach__hint">Из галереи или проводника</span></span>
          </button>
          <button type="button" role="menuitem" className="cv-attach__item" onClick={() => { setShowAttachMenu(false); handleFileSelect('camera'); }}>
            <span className="cv-attach__icon cv-attach__icon--green"><Camera /></span>
            <span className="cv-attach__label">Камера<span className="cv-attach__hint">Сделать снимок</span></span>
          </button>
          <button type="button" role="menuitem" className="cv-attach__item" onClick={() => { setShowAttachMenu(false); handleFileSelect('file'); }}>
            <span className="cv-attach__icon cv-attach__icon--amber"><Paperclip /></span>
            <span className="cv-attach__label">Файл<span className="cv-attach__hint">Документ до 50 МБ</span></span>
          </button>
          <button type="button" role="menuitem" className="cv-attach__item" onClick={() => { setShowAttachMenu(false); setShowPollDialog(true); }}>
            <span className="cv-attach__icon cv-attach__icon--pink"><BarChart3 /></span>
            <span className="cv-attach__label">Опрос<span className="cv-attach__hint">Спросите мнение участников</span></span>
          </button>
        </div>
      )}

      {showMentionSuggestions && mentionSuggestions.length > 0 && textareaRef.current && (
        <div className="cv-mentions" style={{ bottom: `${textareaRef.current.offsetHeight + 56}px` }}>
          {mentionSuggestions.map((user, index) => (
            <button
              key={user.id}
              type="button"
              className={`cv-mentions__item${index === mentionIndex ? ' is-active' : ''}`}
              onMouseEnter={() => setMentionIndex(index)}
              onClick={() => handleSelectMention(user)}
            >
              <Avatar className="h-8 w-8">
                <AvatarImage src={fixMediaUrl(user.avatar_url || user.avatar)} />
                <AvatarFallback>{(user.display_name || user.username || 'U').charAt(0).toUpperCase()}</AvatarFallback>
              </Avatar>
              <span className="cv-mentions__text">
                <span className="cv-mentions__name">{user.display_name || user.username}</span>
                {user.display_name && <span className="cv-mentions__login">@{user.username}</span>}
              </span>
            </button>
          ))}
        </div>
      )}

      {showVideoDialog && (
        <div className="cv-vnote-overlay" role="dialog" aria-modal="true" aria-label="Запись кружка">
          <div className="cv-vnote">
            <video ref={videoRef} autoPlay muted playsInline style={{ transform: facingMode === 'user' ? 'scaleX(-1)' : 'none' }} />
            {isRecordingVideo && (
              <span className="cv-vnote__timer"><i aria-hidden="true" />{formatTime(videoRecordingTime)} / 1:00</span>
            )}
            <button type="button" className="cv-vnote__flip" onClick={switchCamera} disabled={!isRecordingVideo} aria-label="Переключить камеру" title="Переключить камеру">
              <SwitchCamera />
            </button>
          </div>
          <div className="cv-vnote__progress" aria-hidden="true"><i style={{ width: `${Math.min(100, (videoRecordingTime / 60) * 100)}%` }} /></div>
          <div className="cv-vnote__hint">Кружок · до 60 секунд. Нажмите «Отправить», когда закончите.</div>
          <div className="cv-vnote__actions">
            <button type="button" className="cv-vnote__btn cv-vnote__btn--cancel" onClick={cancelVideoRecording} aria-label="Отменить запись" title="Отмена"><X /></button>
            <button type="button" className="cv-vnote__btn cv-vnote__btn--send" onClick={stopVideoRecording} disabled={!isRecordingVideo || videoRecordingTime < 1} aria-label="Отправить кружок" title="Отправить"><Send /></button>
          </div>
        </div>
      )}

      <Dialog open={showPollDialog} onOpenChange={setShowPollDialog}>
        <DialogContent className="cv-dialog">
          <DialogHeader>
            <DialogTitle>Создать опрос</DialogTitle>
          </DialogHeader>
          <div className="space-y-4">
            <div className="space-y-2">
              <Label htmlFor="pollQuestion">Вопрос опроса</Label>
              <Input id="pollQuestion" value={pollQuestion} onChange={(e) => setPollQuestion(e.target.value)} placeholder="Что вы думаете о…?" />
            </div>
            <div className="space-y-2">
              <Label>Варианты ответов</Label>
              {pollOptions.map((option, index) => (
                <div key={index} className="flex gap-2">
                  <Input value={option} onChange={(e) => updatePollOption(index, e.target.value)} placeholder={`Вариант ${index + 1}`} />
                  {pollOptions.length > 2 && (
                    <button type="button" className="cv-icon-btn" onClick={() => removePollOption(index)} aria-label="Удалить вариант"><X /></button>
                  )}
                </div>
              ))}
              <button type="button" className="cv-btn cv-btn--soft cv-btn--block" onClick={addPollOption}>Добавить вариант</button>
            </div>
            <label className="cv-check-row">
              <Checkbox checked={isAnonymousPoll} onCheckedChange={(checked) => setIsAnonymousPoll(checked as boolean)} />
              <span>Анонимный опрос — голоса не будут видны другим</span>
            </label>
            <button
              type="button"
              className="cv-btn cv-btn--primary cv-btn--block"
              onClick={handleCreatePoll}
              disabled={!pollQuestion.trim() || pollOptions.filter(o => o.trim()).length < 2}
            >
              Создать опрос
            </button>
          </div>
        </DialogContent>
      </Dialog>
    </div>
  );
}
