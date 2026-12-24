import React, { useEffect, useMemo, useRef, useState } from 'react';
import { P2PCallSession, P2PSignal, P2PView } from './utils/p2pCall';

interface CallPageParams {
  api: string;
  ws: string;
  token: string;
  callId: string;
  userId: string;
  kind: 'audio' | 'video';
  title: string;
  caller: boolean;
  home: string;
  people: Array<{ userId: string; name: string }>;
  selfName: string;
}

function parseParams(): CallPageParams {
  const hash = window.location.hash.startsWith('#') ? window.location.hash.slice(1) : '';
  const q = new URLSearchParams(hash);
  const api = (q.get('api') || window.location.origin).replace(/\/+$/, '');
  const ws = (q.get('ws') || api.replace(/^http:/, 'ws:').replace(/^https:/, 'wss:')).replace(/\/+$/, '');
  return {
    api,
    ws,
    token: q.get('token') || '',
    callId: q.get('callId') || '',
    userId: q.get('userId') || '',
    kind: q.get('kind') === 'video' ? 'video' : 'audio',
    title: q.get('title') || 'Звонок',
    caller: q.get('caller') === '1',
    home: q.get('home') || '',
    people: (() => {
      const raw = q.get('people') || '';
      if (!raw) return [];
      return raw.split('|').map((entry) => {
        const [userId, ...rest] = entry.split('~');
        return { userId: userId || '', name: rest.join('~') || 'Участник' };
      }).filter((p) => p.userId);
    })(),
    selfName: q.get('selfName') || '',
  };
}

function initials(name: string) {
  return (name || '?').trim().split(/\s+/).map((p) => p[0]).slice(0, 2).join('').toUpperCase();
}

function StreamView({ stream, video, muted, className }: { stream: MediaStream; video: boolean; muted?: boolean; className?: string }) {
  const ref = useRef<HTMLVideoElement & HTMLAudioElement>(null);
  useEffect(() => {
    const el = ref.current;
    if (!el) return;
    el.muted = Boolean(muted);
    if (el.srcObject !== stream) el.srcObject = stream;
    const tryPlay = () => { if (el.paused) void el.play().catch(() => {}); };
    tryPlay();
    el.addEventListener('loadedmetadata', tryPlay);
    el.addEventListener('canplay', tryPlay);
    const timers = [window.setTimeout(tryPlay, 150), window.setTimeout(tryPlay, 800)];
    return () => {
      timers.forEach((t) => window.clearTimeout(t));
      el.removeEventListener('loadedmetadata', tryPlay);
      el.removeEventListener('canplay', tryPlay);
    };
  }, [stream, muted, video]);
  if (video) return <video ref={ref as React.RefObject<HTMLVideoElement>} autoPlay playsInline muted={muted} className={className || 'cv-call__video'} />;
  return <audio ref={ref as React.RefObject<HTMLAudioElement>} autoPlay muted={muted} />;
}

interface CallParticipant { userId: string; username?: string; displayName?: string; state?: string }

export default function CallPage() {
  const params = useMemo(parseParams, []);
  const [call, setCall] = useState<any | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [ended, setEnded] = useState(false);
  const [tick, setTick] = useState(0);
  const sessionRef = useRef<P2PCallSession | null>(null);
  const wsRef = useRef<WebSocket | null>(null);
  const signalQueueRef = useRef<Array<{ fromUserId: string; data: P2PSignal }>>([]);
  const sessionReadyRef = useRef(false);

  useEffect(() => {
    if (!params.callId || !params.token || !params.userId) {
      setError('Некорректные параметры звонка. Откройте звонок заново из приложения.');
      return;
    }
    let disposed = false;
    let session: P2PCallSession | null = null;
    let ws: WebSocket | null = null;
    let nativePoll: number | null = null;
    const gateway = params.home ? `/gateway/${encodeURIComponent(params.home)}` : '';
    const apiBase = `${params.api}/api/v1${gateway}`;
    const wsUrl = `${params.ws}/api/v1${gateway}/ws`;

    const notifyNativeEnded = () => {
      try {
        const bridge = (window as any).ConvertCall;
        if (bridge?.ended) { bridge.ended(); return; }
      } catch { /* ignore */ }
      try { document.title = 'CONVERT_CALL_ENDED'; } catch { /* ignore */ }
    };

    const finishLocally = () => {
      if (disposed) return;
      setEnded(true);
      session?.destroy();
      sessionRef.current = null;
      try { ws?.close(); } catch { /* ignore */ }
      notifyNativeEnded();
    };

    // Android WebView receives realtime frames on the app's main WebSocket. Signals that arrived
    // while the call was still ringing are queued natively and drained here as soon as the call
    // stage mounts; live frames from the call WebSocket are merged by P2PCallSession.
    const bridge = (window as any).ConvertCall;
    if (bridge && typeof bridge.takeSignals === 'function') {
      nativePoll = window.setInterval(() => {
        if (disposed) return;
        try {
          const raw = bridge.takeSignals();
          if (!raw || raw === '[]') return;
          const list = JSON.parse(String(raw));
          if (!Array.isArray(list)) return;
          for (const item of list) {
            const fromUserId = String(item?.fromUserId || '');
            if (!fromUserId) continue;
            let data: any = item?.dataJson;
            if (typeof data === 'string') {
              try { data = JSON.parse(data); } catch { continue; }
            }
            if (!data?.kind) continue;
            if (sessionReadyRef.current && session) session.handleSignal(fromUserId, data as P2PSignal);
            else signalQueueRef.current.push({ fromUserId, data: data as P2PSignal });
          }
        } catch { /* ignore malformed bridge frames */ }
      }, 80);
    }

    const loadCall = async () => {
      // Compose/Android passes participants in the URL hash so the call screen needs no cross-origin fetch.
      if (params.people.length > 0) {
        return {
          id: params.callId,
          participants: params.people.map((p) => ({ userId: p.userId, displayName: p.name, state: 'joined' })),
        };
      }
      const res = await fetch(`${apiBase}/calls/${encodeURIComponent(params.callId)}`, {
        headers: { Authorization: `Bearer ${params.token}` },
      });
      if (!res.ok) throw new Error('Не удалось получить данные звонка');
      const data = await res.json();
      return data.call || data;
    };

    const openSocket = () => new Promise<WebSocket>((resolve, reject) => {
      try {
        ws = new WebSocket(wsUrl);
        wsRef.current = ws;
        const timeout = window.setTimeout(() => reject(new Error('Таймаут подключения к серверу')), 12000);
        ws.onopen = () => {
          try { ws!.send(JSON.stringify({ type: 'auth', token: params.token })); } catch { /* ignore */ }
        };
        ws.onmessage = (event) => {
          let data: any;
          try { data = JSON.parse(String(event.data)); } catch { return; }
          if (data?.type === 'hello') {
            window.clearTimeout(timeout);
            resolve(ws!);
            return;
          }
          const payload = data?.payload || data;
          if (data?.type === 'call.signal' && payload?.callId === params.callId) {
            const signal = { fromUserId: String(payload.fromUserId || ''), data: payload.data as P2PSignal };
            if (sessionReadyRef.current && session) session.handleSignal(signal.fromUserId, signal.data);
            else signalQueueRef.current.push(signal);
          } else if (data?.type === 'call.ended' || data?.type === 'call.declined' || (data?.type === 'call.updated' && payload?.status === 'ended')) {
            const endedId = String(payload?.id || payload?.callId || '');
            if (endedId === params.callId || !endedId) finishLocally();
          }
        };
        ws.onerror = () => {
          window.clearTimeout(timeout);
          reject(new Error('Не удалось подключиться к серверу сигнализации'));
        };
        ws.onclose = () => { /* handled when the call ends */ };
      } catch (e) {
        reject(e);
      }
    });

    (async () => {
      try {
        const [info, socket] = await Promise.all([loadCall(), openSocket()]);
        if (disposed) return;
        setCall(info);
        const participants: CallParticipant[] = (info.participants || []).filter(
          (p: CallParticipant) => p.state !== 'declined' && p.state !== 'left' && p.state !== 'missed',
        );
        const mapped = participants.map((p) => ({
          userId: p.userId,
          name: p.displayName || p.username || 'Участник',
        }));
        if (!mapped.some((p) => p.userId === params.userId)) mapped.unshift({ userId: params.userId, name: 'Вы' });
        session = new P2PCallSession({
          callId: params.callId,
          selfUserId: params.userId,
          kind: params.kind,
          isCaller: params.caller,
          participants: mapped,
          sendSignal: (toUserId, data) => {
            try {
              if (socket.readyState === WebSocket.OPEN) {
                socket.send(JSON.stringify({ type: 'call.signal', callId: params.callId, toUserId, data }));
              }
            } catch { /* ignore */ }
          },
          onUpdate: () => { if (!disposed) setTick((x) => x + 1); },
          onError: (message) => { if (!disposed) setError(message); },
        });
        sessionRef.current = session;
        sessionReadyRef.current = true;
        for (const sig of signalQueueRef.current.splice(0)) session.handleSignal(sig.fromUserId, sig.data);
        await session.start();
      } catch (e: any) {
        if (!disposed) setError(e?.message || 'Не удалось открыть звонок');
      }
    })();

    return () => {
      disposed = true;
      sessionReadyRef.current = false;
      if (nativePoll != null) window.clearInterval(nativePoll);
      session?.destroy();
      sessionRef.current = null;
      try { ws?.close(); } catch { /* ignore */ }
    };
  }, [params.callId, params.token, params.userId, params.api, params.ws, params.home, params.kind]);

  const session = sessionRef.current;
  const view: P2PView | null = session?.getView() || null;
  const selfId = params.userId;
  const selfName = params.selfName
    || call?.participants?.find((p: CallParticipant) => p.userId === selfId)?.displayName
    || call?.participants?.find((p: CallParticipant) => p.userId === selfId)?.username || 'Вы';
  const others: CallParticipant[] = (call?.participants || []).filter((p: CallParticipant) => p.userId !== selfId);
  const peerById = new Map((view?.peers || []).map((p) => [p.userId, p] as const));
  const localHasVideo = Boolean(params.kind === 'video' && (view?.screenStream || (view?.camOn && view?.localStream?.getVideoTracks().length)));
  const localPreview = view?.screenStream || view?.localStream || null;
  const gateway = params.home ? `/gateway/${encodeURIComponent(params.home)}` : '';
  const apiBase = `${params.api}/api/v1${gateway}`;

  const hangup = async () => {
    try {
      const bridge = (window as any).ConvertCall;
      if (bridge?.end) {
        bridge.end();
        setEnded(true);
        sessionRef.current?.destroy();
        sessionRef.current = null;
        try { wsRef.current?.close(); } catch { /* ignore */ }
        return;
      }
    } catch { /* ignore */ }
    try {
      await fetch(`${apiBase}/calls/${encodeURIComponent(params.callId)}/leave`, {
        method: 'POST', headers: { Authorization: `Bearer ${params.token}`, 'Content-Type': 'application/json' }, body: '{}',
      });
    } catch { /* ignore */ }
    setEnded(true);
    sessionRef.current?.destroy();
    sessionRef.current = null;
    try { wsRef.current?.close(); } catch { /* ignore */ }
  };

  if (ended) {
    return (
      <div className="cv-call" style={{ alignItems: 'center', justifyContent: 'center' }}>
        <div style={{ textAlign: 'center', display: 'flex', flexDirection: 'column', gap: 14, alignItems: 'center' }}>
          <div className="cv-call__avatar">{initials(selfName)}</div>
          <h2 style={{ margin: 0 }}>Звонок завершён</h2>
          <button type="button" className="cv-btn cv-btn--primary" onClick={() => { try { window.close(); } catch { /* ignore */ } }}>Закрыть</button>
        </div>
      </div>
    );
  }

  return (
    <div className="cv-call" role="dialog" aria-modal="true" aria-label="Звонок">
      <div className="cv-call__stage">
        <div className="cv-call__grid" data-count={1 + others.length}>
          <div className={`cv-call__tile${params.kind === 'video' && localHasVideo ? ' is-mirror' : ''}`}>
            {params.kind === 'video' && localHasVideo && localPreview ? (
              <StreamView stream={localPreview} video muted className="cv-call__video" />
            ) : (
              <div className="cv-call__avatar">{initials(selfName)}</div>
            )}
            <span className="cv-call__name">{selfName} · вы</span>
          </div>
          {others.map((p) => {
            const peer = peerById.get(p.userId);
            const stream = peer?.stream || null;
            const hasVideo = Boolean(stream && stream.getVideoTracks().length > 0);
            const name = p.displayName || p.username || 'Участник';
            return (
              <div key={p.userId} className={`cv-call__tile${peer?.connected ? ' is-speaking' : ''}`}>
                {hasVideo && stream ? (
                  <StreamView stream={stream} video className="cv-call__video" />
                ) : (
                  <div className="cv-call__avatar">{initials(name)}</div>
                )}
                {!hasVideo && stream && <StreamView stream={stream} video={false} />}
                <span className="cv-call__name">{name}{peer?.connected ? '' : ' · подключение…'}</span>
              </div>
            );
          })}
        </div>
      </div>
      <div className="cv-call__top">
        <div className="cv-call__meta">
          <span className="cv-call__title">{params.title}</span>
          <span className="cv-call__status">
            <i className={view?.connected ? 'is-on' : ''} aria-hidden="true" />
            {params.kind === 'video' ? 'Видеозвонок' : 'Аудиозвонок'} · {view?.status || (error ? 'Ошибка' : 'Подключение…')}
          </span>
        </div>
        <span className="cv-call__count">{1 + others.length}</span>
      </div>
      {error && (
        <div className="cv-call__error" role="alert">
          <span>{error}</span>
          <button type="button" onClick={() => setError(null)}>Скрыть</button>
        </div>
      )}
      <div className="cv-call__dock">
        <button type="button" onClick={() => sessionRef.current?.setMicEnabled(!(view?.micOn ?? true))} className={`cv-call__round${(view?.micOn ?? true) ? '' : ' is-off'}`} aria-label="Микрофон">
          {view?.micOn ?? true ? '🎤' : '🔇'}
        </button>
        {params.kind === 'video' && (
          <>
            <button type="button" onClick={() => sessionRef.current?.setCamEnabled(!(view?.camOn ?? false))} className={`cv-call__round${(view?.camOn ?? false) ? '' : ' is-off'}`} aria-label="Камера">
              {view?.camOn ?? false ? '📹' : '📷'}
            </button>
            <button type="button" onClick={() => { void sessionRef.current?.switchCamera().catch(() => {}); }} className="cv-call__round" aria-label="Сменить камеру">🔄</button>
            <button type="button" onClick={() => { void sessionRef.current?.toggleScreenShare().catch((e: any) => setError(e?.message || 'Не удалось показать экран')); }} className={`cv-call__round${view?.screenOn ? ' is-active' : ''}`} aria-label="Поделиться экраном">🖥</button>
          </>
        )}
        <button type="button" onClick={() => void hangup()} className="cv-call__round cv-call__round--leave" aria-label="Завершить звонок" title="Завершить звонок">📞</button>
      </div>
    </div>
  );
}
