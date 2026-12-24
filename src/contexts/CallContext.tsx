import React, { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState } from 'react';
import { callsAPI, BackendCall, BackendCallToken, getApiOrigin } from '../utils/api';
import { useAuth } from './AuthContext';
import { toast } from '../components/ui/sonner';
import { sendRealtimeFrame } from '../utils/realtime';
import { P2PCallSession, P2PSignal, P2PView } from '../utils/p2pCall';
import { getSecureCallUrl } from '../utils/secureCall';

interface ActiveCall {
  call: BackendCall;
  token: BackendCallToken;
  isCaller: boolean;
  title: string;
}

interface CallContextValue {
  incoming: BackendCall[];
  active: ActiveCall | null;
  startCall: (conversationId: string, title: string, kind: 'audio' | 'video') => Promise<void>;
  acceptCall: (call: BackendCall) => Promise<void>;
  declineCall: (call: BackendCall) => Promise<void>;
  endActiveCall: () => Promise<void>;
}

const CallContext = createContext<CallContextValue | null>(null);

export function useCalls() {
  const ctx = useContext(CallContext);
  if (!ctx) throw new Error('useCalls must be used within CallProvider');
  return ctx;
}

// Call signals can arrive before the callee accepts and mounts the call stage; queue them per call.
interface CallSignal { callId: string; fromUserId: string; data: P2PSignal }
const callSignalQueues = new Map<string, CallSignal[]>();
let activeCallSignalHandler: ((signal: CallSignal) => void) | null = null;

function deliverCallSignal(signal: CallSignal) {
  if (activeCallSignalHandler) {
    activeCallSignalHandler(signal);
    return;
  }
  const queue = callSignalQueues.get(signal.callId) || [];
  if (queue.length > 80) queue.shift();
  queue.push(signal);
  callSignalQueues.set(signal.callId, queue);
}

function drainCallSignals(callId: string): CallSignal[] {
  const queue = callSignalQueues.get(callId) || [];
  callSignalQueues.delete(callId);
  return queue;
}

function initials(name: string) {
  return (name || '?').trim().split(/\s+/).map((p) => p[0]).slice(0, 2).join('').toUpperCase();
}

/** Soft two-tone ringtone built with WebAudio (no asset required). */
function startRingtone(): () => void {
  let ctx: AudioContext | null = null;
  const beep = () => {
    try {
      const Ctor = window.AudioContext || (window as any).webkitAudioContext;
      if (!Ctor) return;
      if (!ctx) ctx = new Ctor();
      if (ctx.state === 'suspended') void ctx.resume().catch(() => {});
      const now = ctx.currentTime;
      [880, 660].forEach((freq, i) => {
        const osc = ctx!.createOscillator();
        const gain = ctx!.createGain();
        const at = now + i * 0.26;
        osc.frequency.value = freq;
        gain.gain.setValueAtTime(0.0001, at);
        gain.gain.exponentialRampToValueAtTime(0.11, at + 0.02);
        gain.gain.exponentialRampToValueAtTime(0.0001, at + 0.22);
        osc.connect(gain).connect(ctx!.destination);
        osc.start(at);
        osc.stop(at + 0.23);
      });
    } catch { /* audio may be blocked before first gesture */ }
  };
  beep();
  const timer = window.setInterval(beep, 1800);
  return () => {
    window.clearInterval(timer);
    try { void ctx?.close(); } catch { /* ignore */ }
  };
}

function normalizeCall(raw: any): BackendCall {
  return raw as BackendCall;
}

export function CallProvider({ children }: { children: React.ReactNode }) {
  const { user } = useAuth();
  const [incoming, setIncoming] = useState<BackendCall[]>([]);
  const [active, setActive] = useState<ActiveCall | null>(null);
  const activeRef = useRef<ActiveCall | null>(null);
  activeRef.current = active;

  useEffect(() => {
    if (!user) {
      setIncoming([]);
      setActive(null);
      return;
    }
    let cancelled = false;
    const poll = async () => {
      if (activeRef.current) return;
      try {
        const data = await callsAPI.incoming();
        if (!cancelled) {
          const current = activeRef.current;
          setIncoming((data.calls || []).filter((c) => c.id !== current?.call.id && c.startedBy !== user.id));
        }
      } catch {
        // Polling failure is non-fatal; the next tick retries.
      }
    };
    poll();
    const interval = setInterval(poll, 3000);
    const onRealtime = (event: Event) => {
      const data = (event as CustomEvent).detail;
      const type = data?.type;
      if (!type) return;
      const payload = data.payload || data;
      if (type === 'call.signal') {
        if (payload?.callId && payload?.fromUserId && payload?.data) {
          const signal = { callId: String(payload.callId), fromUserId: String(payload.fromUserId), data: payload.data as P2PSignal };
          if (activeCallSignalHandler) activeCallSignalHandler(signal);
          else {
            const queue = callSignalQueues.get(signal.callId) || [];
            if (queue.length > 80) queue.shift();
            queue.push(signal);
            callSignalQueues.set(signal.callId, queue);
          }
        }
        return;
      }
      if (type === 'call.incoming') {
        const call = normalizeCall(payload);
        if (call?.id && call.startedBy !== user.id && call.id !== activeRef.current?.call.id) {
          setIncoming((prev) => prev.some((c) => c.id === call.id) ? prev : [...prev, call]);
        }
        return;
      }
      if (type === 'call.accepted' || type === 'call.updated') {
        const call = normalizeCall(payload);
        if (call?.id) {
          setIncoming((prev) => prev.filter((c) => c.id !== call.id));
          setActive((prev) => prev && prev.call.id === call.id ? { ...prev, call: { ...prev.call, ...call } } : prev);
        }
        return;
      }
      if (type === 'call.declined') {
        const call = normalizeCall(payload);
        if (call?.id) {
          setIncoming((prev) => prev.filter((c) => c.id !== call.id));
          setActive((prev) => {
            if (prev && prev.call.id === call.id && prev.isCaller) {
              toast.info(call.status === 'ended' ? 'Звонок отклонён' : 'Участник отклонил звонок');
              return null;
            }
            return prev;
          });
        }
        return;
      }
      if (type === 'call.ended') {
        const call = normalizeCall(payload);
        if (call?.id) {
          setIncoming((prev) => prev.filter((c) => c.id !== call.id));
          setActive((prev) => {
            if (prev && prev.call.id === call.id) {
              toast.info('Звонок завершён');
              return null;
            }
            return prev;
          });
        }
        return;
      }
      if (type === 'call.participant_left') {
        const call = normalizeCall(payload);
        if (call?.id) {
          setActive((prev) => {
            if (!prev || prev.call.id !== call.id) return prev;
            const selfId = user.id;
            const otherJoined = (call.participants || []).some((p) => p.userId !== selfId && p.state === 'joined');
            if (call.status === 'ended' || !otherJoined) {
              toast.info('Звонок завершён');
              return null;
            }
            return { ...prev, call: { ...prev.call, ...call } };
          });
        }
      }
    };
    window.addEventListener('convert:realtime', onRealtime);
    return () => {
      cancelled = true;
      clearInterval(interval);
      window.removeEventListener('convert:realtime', onRealtime);
    };
  }, [user]);

  // Ring and notify when an incoming call arrives in a hidden/minimized tab.
  const incomingKey = incoming.map((c) => c.id).join(',');
  useEffect(() => {
    if (!incoming.length || active) return;
    const call = incoming[0];
    const stopRing = startRingtone();
    const previousTitle = document.title;
    document.title = '📞 Входящий звонок — Конверт';
    let notification: Notification | null = null;
    if (typeof Notification !== 'undefined' && Notification.permission === 'granted') {
      try {
        notification = new Notification(call.kind === 'video' ? 'Входящий видеозвонок' : 'Входящий звонок', {
          body: `${call.startedByName || 'Пользователь'} · ${call.conversationName || 'Конверт'}`,
          tag: `convert-call-${call.id}`,
          requireInteraction: true,
          silent: true,
        });
        notification.onclick = () => { window.focus(); notification?.close(); };
      } catch { /* notifications may be unavailable */ }
    } else if (typeof Notification !== 'undefined' && Notification.permission === 'default') {
      void Notification.requestPermission().catch(() => {});
    }
    const onVisible = () => { if (!document.hidden) notification?.close(); };
    document.addEventListener('visibilitychange', onVisible);
    return () => {
      stopRing();
      document.title = previousTitle;
      try { notification?.close(); } catch { /* ignore */ }
      document.removeEventListener('visibilitychange', onVisible);
    };
  }, [incomingKey, active?.call.id]);

  // Reconcile the active call with the backend so a missed call.ended event can never leave
  // the UI stuck on a finished call or hide new incoming calls.
  useEffect(() => {
    if (!user || !active) return;
    const callId = active.call.id;
    let cancelled = false;
    const verify = async () => {
      try {
        const fresh = await callsAPI.get(callId);
        if (cancelled) return;
        if (fresh?.status === 'ended' || fresh?.status === 'declined') {
          setIncoming((prev) => prev.filter((c) => c.id !== callId));
          setActive((prev) => prev && prev.call.id === callId ? null : prev);
          toast.info('Звонок завершён');
        }
      } catch (error: any) {
        if (!cancelled && (error?.status === 404 || error?.status === 410)) {
          setActive((prev) => prev && prev.call.id === callId ? null : prev);
        }
      }
    };
    const timer = window.setInterval(verify, 2500);
    return () => {
      cancelled = true;
      window.clearInterval(timer);
    };
  }, [user?.id, active?.call.id]);

  const startCall = useCallback(async (conversationId: string, title: string, kind: 'audio' | 'video') => {
    if (activeRef.current) {
      toast.info('Вы уже в звонке');
      return;
    }
    try {
      const result = await callsAPI.start(conversationId, kind);
      setActive({ call: result.call, token: result.token, isCaller: true, title });
    } catch (error: any) {
      toast.error(error?.message || 'Не удалось начать звонок');
    }
  }, []);

  const acceptCall = useCallback(async (call: BackendCall) => {
    setIncoming((prev) => prev.filter((c) => c.id !== call.id));
    try {
      const result = await callsAPI.accept(call.id);
      setActive({ call: result.call, token: result.token, isCaller: false, title: call.conversationName || 'Звонок' });
    } catch (error: any) {
      toast.error(error?.message || 'Не удалось принять звонок');
    }
  }, []);

  const declineCall = useCallback(async (call: BackendCall) => {
    setIncoming((prev) => prev.filter((c) => c.id !== call.id));
    try {
      await callsAPI.decline(call.id);
    } catch {
      // call may already be ended
    }
  }, []);

  const endActiveCall = useCallback(async () => {
    const current = activeRef.current;
    setActive(null);
    if (!current) return;
    try {
      await callsAPI.leave(current.call.id);
    } catch {
      // The call may have ended already; local state must still be released.
    }
  }, []);

  const value = useMemo(
    () => ({ incoming, active, startCall, acceptCall, declineCall, endActiveCall }),
    [incoming, active, startCall, acceptCall, declineCall, endActiveCall],
  );

  return (
    <CallContext.Provider value={value}>
      {children}
      {active && <CallOverlay active={active} onEnded={endActiveCall} />}
      {!active && incoming.length > 0 && (
        <IncomingCallDialog
          call={incoming[0]}
          onAccept={() => acceptCall(incoming[0])}
          onDecline={() => declineCall(incoming[0])}
        />
      )}
    </CallContext.Provider>
  );
}

function IncomingCallDialog({ call, onAccept, onDecline }: { call: BackendCall; onAccept: () => void; onDecline: () => void }) {
  const caller = call.startedByName || 'Пользователь';
  return (
    <div className="cv-call-overlay" role="dialog" aria-modal="true" aria-label="Входящий звонок">
      <div className="cv-incoming">
        <span className="cv-incoming__icon cv-incoming__icon--pulse">{call.kind === 'video' ? '🎥' : '📞'}</span>
        <div className="cv-incoming__avatar">{initials(caller)}</div>
        <h2 className="cv-incoming__title">{call.kind === 'video' ? 'Входящий видеозвонок' : 'Входящий звонок'}</h2>
        <p className="cv-incoming__sub">{caller}{call.conversationName ? ` · ${call.conversationName}` : ''}</p>
        <div className="cv-incoming__actions">
          <button type="button" onClick={onDecline} className="cv-btn cv-btn--ghost cv-incoming__btn cv-incoming__btn--decline">Отклонить</button>
          <button type="button" onClick={onAccept} className="cv-btn cv-btn--primary cv-incoming__btn">Принять</button>
        </div>
      </div>
    </div>
  );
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

function CallOverlay({ active, onEnded }: { active: ActiveCall; onEnded: () => void }) {
  const { user } = useAuth();
  const [tick, setTick] = useState(0);
  const [, forceRender] = useState(0);
  const [error, setError] = useState<string | null>(null);
  const sessionRef = useRef<P2PCallSession | null>(null);
  const onEndedRef = useRef(onEnded);
  onEndedRef.current = onEnded;
  const endedRef = useRef(false);

  useEffect(() => {
    if (!user) { onEndedRef.current(); return; }
    endedRef.current = false;
    setError(null);
    const participants = active.call.participants
      .filter((p) => p.state !== 'declined' && p.state !== 'left' && p.state !== 'missed')
      .map((p) => ({
        userId: p.userId,
        name: p.displayName || p.username || 'Участник',
      }));
    if (!participants.some((p) => p.userId === user.id)) {
      participants.unshift({ userId: user.id, name: user.display_name || user.username });
    }
    const session = new P2PCallSession({
      callId: active.call.id,
      selfUserId: user.id,
      kind: active.call.kind === 'video' ? 'video' : 'audio',
      isCaller: active.isCaller,
      participants,
      sendSignal: (toUserId, data) => {
        sendRealtimeFrame({ type: 'call.signal', callId: active.call.id, toUserId, data });
      },
      onUpdate: () => forceRender((x) => x + 1),
      onError: (message) => setError(message),
    });
    sessionRef.current = session;
    activeCallSignalHandler = (signal) => {
      if (signal.callId === active.call.id) session.handleSignal(signal.fromUserId, signal.data);
    };
    for (const queued of drainCallSignals(active.call.id)) {
      session.handleSignal(queued.fromUserId, queued.data);
    }
    void session.start();
    const noAnswerTimer = active.isCaller
      ? window.setTimeout(() => {
          if (!endedRef.current && !sessionRef.current?.isConnected()) {
            toast.error('Нет ответа');
            endedRef.current = true;
            onEndedRef.current();
          }
        }, 50_000)
      : null;
    const statusTimer = window.setInterval(() => forceRender((x) => x + 1), 1500);
    return () => {
      if (noAnswerTimer) window.clearTimeout(noAnswerTimer);
      window.clearInterval(statusTimer);
      activeCallSignalHandler = null;
      session.destroy();
      sessionRef.current = null;
      callSignalQueues.delete(active.call.id);
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [active.call.id, user?.id]);

  const session = sessionRef.current;
  const view: P2PView | null = session?.getView() || null;
  const isVideo = active.call.kind === 'video';
  const selfName = user ? (user.display_name || user.username) : 'Вы';
  const selfId = user?.id || '';
  const otherParticipants = active.call.participants.filter((p) => p.userId !== selfId);
  const peerById = new Map((view?.peers || []).map((p) => [p.userId, p] as const));
  const localVideoTrack = view?.localStream?.getVideoTracks()[0];
  const screenTrack = view?.screenStream?.getVideoTracks()[0];
  const localHasVideo = Boolean(isVideo && (view?.screenStream || (view?.camOn && localVideoTrack)));
  const localPreview = view?.screenStream || view?.localStream || null;
  const totalParticipants = 1 + otherParticipants.length;

  const toggleMic = () => session?.setMicEnabled(!(view?.micOn ?? true));
  const toggleCam = () => session?.setCamEnabled(!(view?.camOn ?? false));
  const toggleScreen = () => { if (session) void session.toggleScreenShare().catch((e: any) => setError(e?.message || 'Не удалось показать экран')); };
  const switchCamera = () => { if (session) void session.switchCamera().catch((e: any) => setError(e?.message || 'Не удалось переключить камеру')); };
  const hangup = () => {
    endedRef.current = true;
    sessionRef.current?.destroy();
    onEndedRef.current();
  };

  return (
    <div className="cv-call" role="dialog" aria-modal="true" aria-label="Звонок">
      <div className="cv-call__stage">
        <div className="cv-call__grid" data-count={totalParticipants}>
          <div className={`cv-call__tile${isVideo && localHasVideo ? ' is-mirror' : ''}`}>
            {localHasVideo && localPreview ? (
              <StreamView stream={localPreview} video muted className="cv-call__video" />
            ) : (
              <div className="cv-call__avatar">{initials(selfName)}</div>
            )}
            <span className="cv-call__name">{selfName} · вы{view?.screenOn ? ' · экран' : ''}</span>
          </div>
          {otherParticipants.map((p) => {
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
                <span className="cv-call__name">
                  {name}{peer?.connected ? '' : ' · подключение…'}
                </span>
              </div>
            );
          })}
        </div>
      </div>

      <div className="cv-call__top">
        <div className="cv-call__meta">
          <span className="cv-call__title">{active.title}</span>
          <span className="cv-call__status">
            <i className={view?.connected ? 'is-on' : ''} aria-hidden="true" />
            {isVideo ? 'Видеозвонок' : 'Аудиозвонок'} · {view?.status || 'Подключение…'}
          </span>
        </div>
        <span className="cv-call__count">{totalParticipants}</span>
      </div>

      {error && (
        <div className="cv-call__error" role="alert">
          <span>{error}</span>
          <span className="cv-call__error-actions">
            {getSecureCallUrl() && (
              <a href={getSecureCallUrl()!} target="_blank" rel="noopener noreferrer" className="cv-call__secure-link">Открыть защищённый Конверт</a>
            )}
            <button type="button" onClick={() => setError(null)}>Скрыть</button>
          </span>
        </div>
      )}

      <div className="cv-call__dock">
        <button type="button" onClick={toggleMic} className={`cv-call__round${(view?.micOn ?? true) ? '' : ' is-off'}`} aria-label={(view?.micOn ?? true) ? 'Выключить микрофон' : 'Включить микрофон'} title={(view?.micOn ?? true) ? 'Выключить микрофон' : 'Включить микрофон'}>
          {(view?.micOn ?? true) ? <IconMic /> : <IconMicOff />}
        </button>
        {isVideo && (
          <>
            <button type="button" onClick={toggleCam} className={`cv-call__round${(view?.camOn ?? false) ? '' : ' is-off'}`} aria-label={(view?.camOn ?? false) ? 'Выключить камеру' : 'Включить камеру'} title={(view?.camOn ?? false) ? 'Выключить камеру' : 'Включить камеру'}>
              {(view?.camOn ?? false) ? <IconCam /> : <IconCamOff />}
            </button>
            <button type="button" onClick={switchCamera} className="cv-call__round" aria-label="Сменить камеру" title="Сменить камеру">
              <IconFlip />
            </button>
            <button type="button" onClick={toggleScreen} className={`cv-call__round${view?.screenOn ? ' is-active' : ''}`} aria-label={view?.screenOn ? 'Остановить демонстрацию экрана' : 'Поделиться экраном'} title={view?.screenOn ? 'Остановить демонстрацию экрана' : 'Поделиться экраном'}>
              <IconScreen />
            </button>
          </>
        )}
        <button type="button" onClick={hangup} className="cv-call__round cv-call__round--leave" aria-label="Завершить звонок" title="Завершить звонок">
          <IconHangup />
        </button>
      </div>
    </div>
  );
}

function IconMic() {
  return <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.9" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><rect x="9" y="3" width="6" height="11" rx="3" /><path d="M5 11a7 7 0 0 0 14 0M12 18v3" /></svg>;
}
function IconMicOff() {
  return <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.9" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><path d="M9 9v2a3 3 0 0 0 5 2.2M15 9V6a3 3 0 0 0-5.7-1.3M5 11a7 7 0 0 0 11.5 5.3M19 11a7 7 0 0 1-.6 2.8M12 18v3M4 4l16 16" /></svg>;
}
function IconCam() {
  return <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.9" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><rect x="3" y="6" width="12" height="12" rx="3" /><path d="m15 10 5-3v10l-5-3" /></svg>;
}
function IconCamOff() {
  return <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.9" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><path d="M10.5 6H12a3 3 0 0 1 3 3v1.5m0 3V15a3 3 0 0 1-3 3H6a3 3 0 0 1-3-3V9a3 3 0 0 1 3-3M20 7v10l-5-3M4 4l16 16" /></svg>;
}
function IconScreen() {
  return <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.9" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><rect x="3" y="4" width="18" height="12" rx="2" /><path d="M8 20h8M12 16v4M9 11l3-3 3 3M12 8v6" /></svg>;
}
function IconFlip() {
  return <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.9" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><path d="M4 9a8 8 0 0 1 14-3l2 2M20 4v4h-4M20 15a8 8 0 0 1-14 3l-2-2M4 20v-4h4" /></svg>;
}
function IconHangup() {
  return <svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M12 9c-2.9 0-5.6.6-7.8 1.7-.8.4-1.2 1.2-1.2 2v1.8c0 .8.8 1.4 1.6 1.2l3-.7c.6-.1 1.1-.6 1.2-1.2l.2-1.1c.9-.2 1.9-.3 3-.3s2.1.1 3 .3l.2 1.1c.1.6.6 1.1 1.2 1.2l3 .7c.8.2 1.6-.4 1.6-1.2v-1.8c0-.8-.4-1.6-1.2-2A20.3 20.3 0 0 0 12 9Z" /></svg>;
}
