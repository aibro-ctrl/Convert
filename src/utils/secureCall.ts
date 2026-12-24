import { authStorage } from './api';

const SECURE_PORTS: Record<string, string> = {
  '18080': '18443',
  '28080': '28443',
};

function encodeBase64(text: string): string {
  const bytes = new TextEncoder().encode(text);
  let binary = '';
  for (const b of bytes) binary += String.fromCharCode(b);
  return btoa(binary);
}

function decodeBase64(encoded: string): string {
  const binary = atob(encoded);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
  return new TextDecoder().decode(bytes);
}

/** HTTPS URL on the same server (with a one-time token handoff) when the page is opened over plain HTTP. */
export function getSecureCallUrl(): string | null {
  if (typeof window === 'undefined') return null;
  if (window.isSecureContext && window.location.protocol === 'https:') return null;
  if (window.location.protocol !== 'http:') return null;
  const host = window.location.hostname;
  if (host === 'localhost' || host === '127.0.0.1' || host === '10.0.2.2') return null;
  const securePort = SECURE_PORTS[window.location.port];
  if (!securePort) return null;
  const url = new URL(window.location.href);
  url.protocol = 'https:';
  url.port = securePort;
  url.pathname = '/';
  url.search = '';
  const payload = {
    access_token: authStorage.get('access_token'),
    refresh_token: authStorage.get('refresh_token'),
    user: authStorage.get('user'),
    home_server_id: authStorage.get('home_server_id'),
  };
  try {
    url.hash = `handoff=${encodeBase64(JSON.stringify(payload))}`;
  } catch {
    url.hash = '';
  }
  return url.toString();
}

/** Moves a session handed over from the HTTP origin into this HTTPS origin's storage. */
export function consumeAuthHandoff(): void {
  if (typeof window === 'undefined') return;
  const hash = window.location.hash || '';
  if (!hash.startsWith('#handoff=')) return;
  try {
    const raw = decodeBase64(hash.slice('#handoff='.length));
    const payload = JSON.parse(raw) as Record<string, string | null>;
    if (payload.access_token) authStorage.set('access_token', payload.access_token);
    if (payload.refresh_token) authStorage.set('refresh_token', payload.refresh_token);
    if (payload.user) authStorage.set('user', payload.user);
    if (payload.home_server_id) authStorage.set('home_server_id', payload.home_server_id);
  } catch {
    // Broken handoff link: just continue with the existing session if any.
  }
  try {
    window.history.replaceState(null, '', window.location.pathname);
  } catch { /* ignore */ }
}
