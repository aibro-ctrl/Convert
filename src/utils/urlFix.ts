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

export interface MediaGatewayContext {
  /** Currently selected verified gateway origin (for example https://node2.example). */
  apiOrigin: string;
  /** Account home server id; media is requested through /gateway/<homeId>/ on the selected node. */
  homeId: string;
  /** Verified base URL of the home server recorded in the directory. */
  homeOrigin: string | null;
}

let mediaGatewayContext: MediaGatewayContext | null = null;

/** Set by the Web API runtime whenever the mesh gateway / home server selection changes. */
export function setMediaGatewayContext(context: MediaGatewayContext | null): void {
  const apiOrigin = context?.apiOrigin?.trim().replace(/\/+$/, '') || '';
  const homeId = context?.homeId?.trim() || '';
  if (!context || !apiOrigin || !homeId) {
    mediaGatewayContext = null;
    return;
  }
  mediaGatewayContext = {
    apiOrigin,
    homeId,
    homeOrigin: context.homeOrigin?.trim().replace(/\/+$/, '') || null,
  };
}

/**
 * After home-node failover the selected gateway may be a different node than the one stored in
 * historical media URLs. Relay signed /api/v1/media/... links through the active gateway so old
 * avatars and attachments keep loading from the standby replica.
 */
export function rewriteMediaThroughGateway(url: string, context: MediaGatewayContext | null = mediaGatewayContext): string {
  if (!url || !context) return url;
  const trimmed = url.trim();
  if (!/^(https?:)?\/\//i.test(trimmed)) return url;
  try {
    const parsed = new URL(trimmed.startsWith('//') ? `https:${trimmed}` : trimmed);
    if (!parsed.pathname.startsWith('/api/v1/media/')) return url;
    const gatewayOrigin = new URL(context.apiOrigin);
    const homeOrigin = context.homeOrigin ? new URL(context.homeOrigin) : null;
    // Only rewrite links that belong to the home node (or are already addressed to the gateway
    // host without the gateway prefix). Third-party/federated media URLs are left untouched.
    const matchesHome = homeOrigin != null && parsed.hostname === homeOrigin.hostname;
    const matchesGateway = parsed.hostname === gatewayOrigin.hostname && parsed.port === gatewayOrigin.port;
    if (!matchesHome && !matchesGateway) return url;
    if (parsed.origin === gatewayOrigin.origin && homeOrigin != null && parsed.hostname === homeOrigin.hostname) return url;
    const base = context.apiOrigin.replace(/\/+$/, '');
    // The gateway route is /api/v1/gateway/<homeId>/<path-after-/api/v1>, so /api/v1/media/...
    // becomes /api/v1/gateway/<homeId>/media/... on the selected node.
    const suffix = parsed.pathname.replace(/^\/api\/v1(?=\/)/, '');
    return `${base}/api/v1/gateway/${encodeURIComponent(context.homeId)}${suffix}${parsed.search}`;
  } catch {
    return url;
  }
}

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

  fixed = rewriteMediaThroughGateway(fixed);
  return upgradeInsecureMediaUrl(fixed, currentPageLocation());
}

/**
 * Исправляет URL для изображений, видео, аудио и вложений.
 */
export function fixMediaUrl(url: string | null | undefined): string {
  return fixFileUrl(url);
}
