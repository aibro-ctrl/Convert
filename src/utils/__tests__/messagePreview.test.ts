import { describe, expect, it } from 'vitest';
import { isAttachmentLike, parseFileLink, previewOf } from '../messagePreview';

describe('messagePreview', () => {
  it('humanizes voice notes, circles and files instead of showing URLs', () => {
    expect(previewOf({ type: 'voice', content: 'http://localhost:8080/api/v1/media/a/b.webm?signature=x' })).toBe('Голосовое сообщение');
    expect(previewOf({ type: 'audio', content: 'https://cdn.example/voice.m4a' })).toBe('Голосовое сообщение');
    expect(previewOf({ type: 'video_note', content: 'https://cdn.example/circle.mp4' })).toBe('Видеосообщение (кружок)');
    expect(previewOf({ type: 'file', content: 'https://cdn.example/a.pdf', attachments: [{ file_name: 'Договор.pdf', content_type: 'application/pdf' }] })).toBe('Файл: Договор.pdf');
    expect(previewOf({ type: 'text', content: '📎 [Отчёт.pdf](https://cdn.example/a.pdf)' })).toBe('Файл: Отчёт.pdf');
    expect(previewOf({ type: 'text', content: '![image](https://cdn.example/a.jpg)' })).toBe('Изображение');
    expect(previewOf({ type: 'text', content: 'https://cdn.example/unknown.bin' })).toBe('Вложение');
    expect(previewOf({ type: 'text', content: 'Привет [ссылка](https://example.com)' })).toBe('Привет ссылка');
    expect(previewOf({ type: 'text', content: '{"c":"convert.e2ee.v1","senderUserId":"u"}' })).toBe('Зашифрованное сообщение');
  });

  it('detects attachment-like messages and parses file markdown links', () => {
    expect(isAttachmentLike({ type: 'text', content: 'https://cdn.example/a.bin' })).toBe(true);
    expect(isAttachmentLike({ type: 'text', content: 'Обычный текст' })).toBe(false);
    expect(parseFileLink('📎 [Договор.pdf](https://cdn.example/a.pdf)')).toEqual({ name: 'Договор.pdf', url: 'https://cdn.example/a.pdf' });
    expect(parseFileLink('просто текст')).toBeNull();
  });
});
