// Утилита для исправления URL файлов, аватаров и медиа.
// 1) Заменяет устаревшие хосты kong на адрес API.
// 2) На HTTPS-странице убирает mixed-content: переводит http-медиа на текущий HTTPS-origin
//    (или на известный TLS-порт того же сервера), иначе браузер блокирует картинки и видео.

import { supabaseUrl } from './supabase/info';

export interface PageLocationHint {
  protocol: string;
  hostname: string;
  port: string;
}

const SECURE_PORT_BY_PLAIN: Record<string, string> = {
  '18080': '18443',
  '28080': '28443',
};

/**
 * Rewrites an insecure absolute media URL so it is not blocked as mixed content on an HTTPS page.
 * Pure helper (usable in tests): only absolute/protocol-relative http(s) URLs are touched.
 */
export function upgradeInsecureMediaUrl(url: string, page: PageLocationHint | null): string {
  if (!url || !page || page.protocol !== 'https:') return url;
  const trimmed = url.trim();
  if (!/^(https?:)?\/\//i.test(trimmed)) return url;
  try {
    const parsed = new URL(trimmed.startsWith('//') ? `https:${trimmed}` : trimmed);
    if (parsed.protocol !== 'http:') return url;
    if (parsed.hostname === page.hostname) {
      parsed.protocol = 'https:';
      parsed.port = page.port || '';
      return parsed.toString();
    }
    const mappedPort = SECURE_PORT_BY_PLAIN[parsed.port] || SECURE_PORT_BY_PLAIN[page.port];
    if (mappedPort) parsed.port = mappedPort;
    parsed.protocol = 'https:';
    return parsed.toString();
  } catch {
    return url;
  }
}

function currentPageLocation(): PageLocationHint | null {
  try {
    if (typeof window === 'undefined' || !window.location) return null;
    return {
      protocol: window.location.protocol,
      hostname: window.location.hostname,
      port: window.location.port,
    };
  } catch {
    return null;
  }
}

/**
 * Исправляет URL, заменяя неправильные хосты на правильный адрес сервера
 * и обновляя протокол на HTTPS при открытии приложения по защищённому адресу.
 */
export function fixFileUrl(url: string | null | undefined): string {
  if (!url) return '';
  let fixed = url;

  if (fixed.includes('kong')) {
    fixed = fixed
      .replace(/https?:\/\/kong:8000/g, supabaseUrl)
      .replace(/https?:\/\/kong\//g, `${supabaseUrl}/`)
      .replace(/https?:\/\/kong/g, supabaseUrl)
      .replace(/kong:8000/g, supabaseUrl.replace(/^https?:\/\//, ''))
      .replace(/\/\/kong\//g, `//${supabaseUrl.replace(/^https?:\/\//, '')}/`)
      .replace(/\/\/kong/g, `//${supabaseUrl.replace(/^https?:\/\//, '')}`);
    if (fixed.includes('kong')) {
      const match = fixed.match(/(https?:\/\/)?kong(:8000)?(\/.*)/);
      if (match) fixed = `${supabaseUrl}${match[3] || ''}`;
    }
  }

  return upgradeInsecureMediaUrl(fixed, currentPageLocation());
}

/**
 * Исправляет URL для изображений, видео, аудио и вложений.
 */
export function fixMediaUrl(url: string | null | undefined): string {
  return fixFileUrl(url);
}
