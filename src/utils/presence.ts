// Shared presence store fed by WebSocket hello/presence events. Components read isUserOnline()
// and subscribe through usePresenceVersion() to re-render when someone connects or disconnects.
type Listener = () => void;

let knownOnline: Set<string> | null = null;
const listeners = new Set<Listener>();

function notify(): void {
  for (const listener of listeners) {
    try { listener(); } catch { /* ignore listener errors */ }
  }
}

export function applyPresenceEvent(data: any): void {
  if (!data || typeof data !== 'object') return;
  if (data.type === 'hello') {
    const online = data.payload?.online;
    if (Array.isArray(online)) {
      knownOnline = new Set(online.map((id: unknown) => String(id)));
      notify();
    }
    return;
  }
  if (data.type === 'presence') {
    const userId = data.payload?.userId ?? data.payload?.user_id;
    if (!userId) return;
    if (!knownOnline) knownOnline = new Set();
    if (data.payload?.online === true || data.payload?.online === 'true') knownOnline.add(String(userId));
    else knownOnline.delete(String(userId));
    notify();
  }
}

export function isUserOnline(userId: string | null | undefined, fallback = false): boolean {
  if (!userId) return false;
  return knownOnline ? knownOnline.has(String(userId)) : fallback;
}

export function resetPresence(): void {
  if (knownOnline === null) return;
  knownOnline = null;
  notify();
}

export function subscribePresence(listener: Listener): () => void {
  listeners.add(listener);
  return () => { listeners.delete(listener); };
}
