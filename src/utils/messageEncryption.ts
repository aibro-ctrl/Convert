/**
 * Утилита для прозрачного шифрования/расшифровки сообщений (сессионное шифрование как в Telegram)
 * 
 * Архитектура:
 * - Один симметричный ключ AES-GCM 256 на сессию
 * - Ключ генерируется при входе, удаляется при выходе
 * - Все сообщения шифруются только при отправке в базу
 * - В приложении сообщения не зашифрованы (в памяти)
 * - В базе - зашифрованы
 * 
 * Использование:
 * 1. При отправке сообщения: const encrypted = await encryptMessageContent(content, sessionCrypto)
 * 2. При получении сообщения: const decrypted = await decryptMessageContent(encrypted, sessionCrypto)
 */

import { SessionCryptoContextType } from '../contexts/SessionCryptoContext';
import { Message } from './api';
import * as sessionCrypto from './sessionCrypto';
import { decryptEnvelope, encryptForConversation, resolveEncryptedMediaUrls } from './e2ee';

export const E2EE_KEY_UNAVAILABLE_MESSAGE = '[Сообщение зашифровано: ключ этого устройства недоступен]';

/**
 * Проверяет, является ли контент URL медиа-файла
 */
function isMediaUrl(content: string): boolean {
  if (!content.startsWith('http://') && !content.startsWith('https://')) {
    return false;
  }
  
  const trimmed = content.trim();
  if (trimmed.length > 500) {
    return false;
  }
  
  const mediaPatterns = [
    /\/storage\/v1\/object\//,
    /\.(mp4|webm|ogg|mp3|wav|m4a|jpg|jpeg|png|gif|webp)(\?|$)/i,
    /\/images\//,
    /\/video\//,
    /\/audio\//,
    /\/voice\//
  ];
  
  return mediaPatterns.some(pattern => pattern.test(trimmed));
}

/**
 * Шифрование контента сообщения перед отправкой в базу
 * @param content - Текст сообщения
 * @param sessionCryptoContext - Контекст сессионного шифрования
 * @returns Зашифрованный контент для сохранения в базу
 */
export class E2eeUnavailableError extends Error {
  constructor(message = 'Не удалось зашифровать сообщение: у всех участников чата должно быть зарегистрировано E2EE-устройство. Отправка без шифрования запрещена.') {
    super(message);
    this.name = 'E2eeUnavailableError';
  }
}

export async function encryptMessageContent(
  content: string,
  _sessionCryptoContext: SessionCryptoContextType | null,
  roomId?: string | null,
  type: string = 'text',
  allowPlaintext: boolean = false
): Promise<string> {
  // Polls are parsed by the server. Federated direct chats don't have cross-node key exchange yet.
  if (!roomId || type === 'poll' || allowPlaintext) return content;
  let lastError: unknown = null;
  for (let attempt = 0; attempt < 2; attempt++) {
    try {
      const envelope = await encryptForConversation(roomId, { kind: 'message', text: content, type });
      if (envelope) return envelope;
      lastError = new E2eeUnavailableError();
    } catch (error) {
      lastError = error;
      console.warn('E2EE: unable to encrypt, retrying', error);
    }
    await new Promise((resolve) => setTimeout(resolve, 250));
  }
  console.warn('E2EE: encryption failed', lastError);
  throw new E2eeUnavailableError('Не удалось зашифровать сообщение. Проверьте соединение и попробуйте снова.');
}

/**
 * Расшифровка контента сообщения при получении из базы
 * @param encryptedContent - Зашифрованный текст из базы
 * @param sessionCryptoContext - Контекст сессионного шифрования
 * @param message - Объект сообщения с метаданными (не используется, но оставлен для совместимости)
 * @returns Расшифрованный контент для отображения в приложении
 */
export async function decryptMessageContent(
  encryptedContent: string,
  sessionCryptoContext: SessionCryptoContextType | null,
  message?: Message
): Promise<string> {
  // New client-side envelope encryption (per-device ECDH/HKDF/AES-GCM envelopes).
  const looksLikeEnvelope = encryptedContent.trimStart().startsWith('{') && encryptedContent.includes('convert.e2ee.v1');
  try {
    const payload = await decryptEnvelope(encryptedContent);
    if (payload) {
      const text = payload.text || '';
      return await resolveEncryptedMediaUrls(text);
    }
  } catch { /* fall through to legacy handling */ }
  if (looksLikeEnvelope) {
    return E2EE_KEY_UNAVAILABLE_MESSAGE;
  }

  // Optimistic encrypted-attachment URL from our own upload keeps its key in the fragment.
  if (encryptedContent.includes('#e2ee=')) {
    return await resolveEncryptedMediaUrls(encryptedContent);
  }

  // Если это URL медиа-файла, возвращаем как есть (не расшифровываем)
  if (isMediaUrl(encryptedContent)) {
    return encryptedContent;
  }
  
  // Проверяем, является ли контент зашифрованным JSON
  let isEncrypted = false;
  try {
    const parsed = JSON.parse(encryptedContent);
    if (parsed && typeof parsed === 'object' && ('ciphertext' in parsed || 'version' in parsed)) {
      isEncrypted = true;
    }
  } catch {
    // Не JSON, значит незашифрованное сообщение
    isEncrypted = false;
  }
  
  // Если не зашифровано, возвращаем как есть
  if (!isEncrypted) {
    return encryptedContent;
  }
  
  // Legacy v1 ciphertext is still readable with the old read-only key; new messages are plaintext.
  if (!sessionCryptoContext || !sessionCryptoContext.isReady) {
    return '[загрузка сообщения...]';
  }

  try {
    // Расшифровываем контент сессионным ключом
    const decrypted = await sessionCryptoContext.decrypt(encryptedContent);
    return decrypted;
  } catch (error) {
    console.error('SessionCrypto: Decryption failed:', error);
    // Если расшифровка не удалась, возвращаем заглушку вместо зашифрованного JSON
    return '[сообщение]';
  }
}

/**
 * Пакетная расшифровка сообщений (для оптимизации)
 */
export async function decryptMessages(
  messages: Message[],
  sessionCryptoContext: SessionCryptoContextType | null
): Promise<Map<string, string>> {
  const decryptedMap = new Map<string, string>();

  if (!sessionCryptoContext || !sessionCryptoContext.isReady) {
    // Если шифрование не готово, возвращаем оригинальный контент
    messages.forEach(message => {
      decryptedMap.set(message.id, message.content);
    });
    return decryptedMap;
  }

  // Расшифровываем все сообщения параллельно
  await Promise.all(
    messages.map(async (message) => {
      try {
        const decrypted = await decryptMessageContent(message.content, sessionCryptoContext, message);
        decryptedMap.set(message.id, decrypted);
      } catch (error) {
        console.error(`SessionCrypto: Failed to decrypt message ${message.id}:`, error);
        decryptedMap.set(message.id, message.content);
      }
    })
  );

  return decryptedMap;
}


/** @deprecated Legacy helper kept for the unmounted CryptoContext; new messages are not encrypted client-side. */
export async function basicDecrypt(content: string): Promise<string> {
  return content;
}
