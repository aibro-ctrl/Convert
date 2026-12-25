import { authStorage, getRealtimeWsUrl, requestMeshFailover } from './api';
import { applyPresenceEvent, resetPresence } from './presence';

let socket: WebSocket | null = null;
let timer: ReturnType<typeof setTimeout> | null = null;
let stopped = true;
let attempt = 0;
let pendingCallFrames: string[] = [];

export function startRealtime(): void {
  if (!stopped && (socket?.readyState === WebSocket.OPEN || socket?.readyState === WebSocket.CONNECTING)) return;
  stopped = false;
  connect();
}

export function stopRealtime(): void {
  stopped = true;
  pendingCallFrames = [];
  if (timer) { clearTimeout(timer); timer = null; }
  try { socket?.close(); } catch { /* ignore */ }
  socket = null;
  resetPresence();
}

function connect(): void {
  if (stopped) return;
  const url = getRealtimeWsUrl();
  if (!url) {
    timer = setTimeout(connect, 1000);
    return;
  }
  try {
    const ws = new WebSocket(url);
    socket = ws;
    ws.onopen = () => {
      attempt = 0;
      const token = authStorage.get('access_token');
      if (token) ws.send(JSON.stringify({ type: 'auth', token }));
    };
    ws.onmessage = (event) => {
      try {
        const data = JSON.parse(String(event.data));
        if (!data || data.type === 'pong') return;
        if (data.type === 'hello' || data.type === 'presence') applyPresenceEvent(data);
        if (data.type === 'hello') {
          // Flush signaling frames that were produced while the socket was reconnecting.
          for (const frame of pendingCallFrames.splice(0)) {
            try { ws.send(frame); } catch { /* will be re-queued by the next session retry */ }
          }
          return;
        }
        window.dispatchEvent(new CustomEvent('convert:realtime', { detail: data }));
      } catch { /* ignore malformed frames */ }
    };
    ws.onclose = () => {
      if (socket === ws) socket = null;
      if (stopped) return;
      attempt += 1;
      // A dropped realtime channel is the earliest sign of a lost home node; ask mesh to reroute.
      void requestMeshFailover();
      timer = setTimeout(connect, Math.min(5000, 300 * attempt));
    };
    ws.onerror = () => { try { ws.close(); } catch { /* ignore */ } };
  } catch {
    attempt += 1;
    timer = setTimeout(connect, Math.min(5000, 300 * attempt));
  }
}

/** Sends a raw realtime frame when the socket is connected (typing/presence hints are best-effort). */
export function sendRealtimeFrame(payload: Record<string, unknown>): boolean {
  const text = JSON.stringify(payload);
  if (socket && socket.readyState === WebSocket.OPEN) {
    try {
      socket.send(text);
      return true;
    } catch {
      // Fall through to the signaling queue.
    }
  }
  if (payload.type === 'call.signal') {
    pendingCallFrames.push(text);
    if (pendingCallFrames.length > 180) pendingCallFrames.shift();
  }
  return false;
}
