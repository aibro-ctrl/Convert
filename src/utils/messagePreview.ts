// Human-friendly previews for chat lists, replies, notifications and media tabs.
// Keeps raw URLs / markdown out of the UI: voice notes, circles and files must read as such.

export interface PreviewableMessage {
  type?: string;
  content?: string;
  deleted?: boolean;
  attachments?: Array<{ file_name?: string; content_type?: string }>;
}

const FILE_MARKDOWN_RE = /^📎\s*\[([^\]]+)\]\(([^)]+)\)$/;
const IMAGE_MARKDOWN_RE = /^!\[[^\]]*\]\(([^)]+)\)$/;
const GENERIC_LINK_RE = /^https?:\/\/\S+$/i;

export function isMediaUrl(value: string | undefined | null): boolean {
  if (!value) return false;
  return GENERIC_LINK_RE.test(value.trim());
}

export function previewOf(message: PreviewableMessage | null | undefined): string {
  if (!message) return '';
  if (message.deleted) return 'Сообщение удалено';
  const type = message.type || 'text';
  const raw = (message.content || '').trim();
  const firstAttachment = message.attachments?.[0];
  if (raw.includes('convert.e2ee.v1')) return 'Зашифрованное сообщение';

  switch (type) {
    case 'voice':
    case 'audio':
      return 'Голосовое сообщение';
    case 'video_note':
      return 'Видеосообщение (кружок)';
    case 'video':
      return 'Видео';
    case 'image':
      return 'Изображение';
    case 'file':
      return firstAttachment?.file_name ? `Файл: ${firstAttachment.file_name}` : 'Файл';
    case 'poll':
      return 'Опрос';
    case 'text': {
      const fileMatch = raw.match(FILE_MARKDOWN_RE);
      if (fileMatch) return `Файл: ${fileMatch[1]}`;
      if (IMAGE_MARKDOWN_RE.test(raw)) return 'Изображение';
      if (isMediaUrl(raw)) {
        const ct = firstAttachment?.content_type || '';
        if (ct.startsWith('audio/')) return 'Голосовое сообщение';
        if (ct.startsWith('video/')) return 'Видео';
        if (ct.startsWith('image/')) return 'Изображение';
        return 'Вложение';
      }
      if (!raw) return firstAttachment?.file_name ? `Файл: ${firstAttachment.file_name}` : 'Нет сообщений';
      return raw.replace(/\[([^\]]+)\]\([^)]+\)/g, '$1').replace(/\s+/g, ' ');
    }
    default:
      return raw && !isMediaUrl(raw) ? raw.replace(/\s+/g, ' ') : 'Вложение';
  }
}

/** True when the message is a plain attachment (its content is just a media URL or a markdown file link). */
export function isAttachmentLike(message: PreviewableMessage | null | undefined): boolean {
  if (!message) return false;
  if (['voice', 'audio', 'video', 'video_note', 'image', 'file'].includes(message.type || '')) return true;
  const raw = (message.content || '').trim();
  return FILE_MARKDOWN_RE.test(raw) || IMAGE_MARKDOWN_RE.test(raw) || isMediaUrl(raw);
}

export function parseFileLink(content: string): { name: string; url: string } | null {
  const match = content.trim().match(FILE_MARKDOWN_RE);
  return match ? { name: match[1], url: match[2] } : null;
}

export function formatDuration(seconds: number): string {
  if (!isFinite(seconds) || seconds < 0) return '0:00';
  const mins = Math.floor(seconds / 60);
  const secs = Math.floor(seconds % 60);
  return `${mins}:${secs.toString().padStart(2, '0')}`;
}
