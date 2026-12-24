import React, { createContext, useCallback, useContext, useEffect, useMemo, useReducer, useRef, useState } from 'react';
import { Room, RoomEvent, Track, VideoPresets, ExternalE2EEKeyProvider, isE2EESupported } from '../vendor/livekit-client.mjs';
import { callsAPI, BackendCall, BackendCallToken, getApiOrigin } from '../utils/api';
import { useAuth } from './AuthContext';
import { toast } from '../components/ui/sonner';
import { b64urlEncode, decryptCallKey, encryptCallKey } from '../utils/e2ee';

interface ActiveCall {
  call: BackendCall;
  token: BackendCallToken;
  isCaller: boolean;
  title: string;
  /** Shared media key wrapped per participant device by the caller (null when E2EE is unavailable). */
  e2eeKey?: string | null;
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

function initials(name: string) {
  return (name || '?').trim().split(/\s+/).map((p) => p[0]).slice(0, 2).join('').toUpperCase();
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
    const interval = setInterval(poll, 3500);
    // Signaling events arrive over the shared WebSocket; poll immediately instead of waiting
    // for the next timer tick, while keeping polling as a fallback on older gateways.
    const onRealtime = (event: Event) => {
      const data = (event as CustomEvent).detail;
      if (!data?.type) return;
      if (data.type === 'call.incoming' || data.type === 'call.accepted' || data.type === 'call.declined' || data.type === 'call.ended' || data.type === 'call.updated' || data.type === 'call.participant_left') {
        void poll();
      }
    };
    window.addEventListener('convert:realtime', onRealtime);
    return () => {
      cancelled = true;
      clearInterval(interval);
      window.removeEventListener('convert:realtime', onRealtime);
    };
  }, [user]);

  const startCall = useCallback(async (conversationId: string, title: string, kind: 'audio' | 'video') => {
    if (activeRef.current) {
      toast.info('Вы уже в звонке');
      return;
    }
    try {
      const result = await callsAPI.start(conversationId, kind);
      let e2eeKey: string | null = null;
      try {
        const key = b64urlEncode(crypto.getRandomValues(new Uint8Array(32)));
        const participantIds = result.call.participants.map((p) => p.userId);
        const envelopes = await encryptCallKey(participantIds, key);
        if (envelopes.length > 0) {
          await callsAPI.putE2ee(result.call.id, envelopes);
          e2eeKey = key;
        }
      } catch (e) {
        console.warn('Call E2EE: unable to publish wrapped call key', e);
      }
      setActive({ call: result.call, token: result.token, isCaller: true, title, e2eeKey });
    } catch (error: any) {
      toast.error(error?.message || 'Не удалось начать звонок');
    }
  }, []);

  const acceptCall = useCallback(async (call: BackendCall) => {
    try {
      const result = await callsAPI.accept(call.id);
      let e2eeKey: string | null = null;
      try {
        for (let attempt = 0; attempt < 12 && !e2eeKey; attempt++) {
          const wrapped = await callsAPI.getE2ee(call.id).catch(() => ({ envelopes: [] }));
          if (wrapped.envelopes?.length) e2eeKey = await decryptCallKey(wrapped.envelopes);
          if (!e2eeKey) await new Promise((resolve) => setTimeout(resolve, 400));
        }
      } catch (e) {
        console.warn('Call E2EE: unable to obtain wrapped call key', e);
      }
      setIncoming((prev) => prev.filter((c) => c.id !== call.id));
      setActive({ call: result.call, token: result.token, isCaller: false, title: call.conversationName || 'Звонок', e2eeKey });
    } catch (error: any) {
      toast.error(error?.message || 'Не удалось принять звонок');
      setIncoming((prev) => prev.filter((c) => c.id !== call.id));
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
        <IncomingCallDialog call={incoming[0]} onAccept={() => acceptCall(incoming[0])} onDecline={() => declineCall(incoming[0])} />
      )}
    </CallContext.Provider>
  );
}

function IncomingCallDialog({ call, onAccept, onDecline }: { call: BackendCall; onAccept: () => void; onDecline: () => void }) {
  return (
    <div className="cv-call-overlay" role="dialog" aria-modal="true" aria-label="Входящий звонок">
      <div className="cv-incoming">
        <span className="cv-incoming__icon">{call.kind === 'video' ? '🎥' : '📞'}</span>
        <h2 className="cv-incoming__title">{call.kind === 'video' ? 'Входящий видеозвонок' : 'Входящий звонок'}</h2>
        <p className="cv-incoming__sub">{call.startedByName || 'Пользователь'} · {call.conversationName || 'Convert'}</p>
        <div className="cv-incoming__actions">
          <button type="button" onClick={onDecline} className="cv-btn cv-btn--ghost cv-incoming__btn">Отклонить</button>
          <button type="button" onClick={onAccept} className="cv-btn cv-btn--primary cv-incoming__btn">Принять</button>
        </div>
      </div>
    </div>
  );
}

/** Attaches a LiveKit track to a media element and always detaches it on cleanup. */
function VideoView({ track, muted, className }: { track: any; muted?: boolean; className?: string }) {
  const ref = useRef<HTMLVideoElement>(null);
  useEffect(() => {
    const el = ref.current;
    if (!el || !track) return;
    // Set the properties before attaching: LiveKit calls play() inside attach(), and a local preview
    // that is not muted yet is blocked by the browser's autoplay policy (black tile, paused video).
    el.muted = Boolean(muted);
    el.autoplay = true;
    el.playsInline = true;
    const tryPlay = () => {
      if (el.paused) void el.play().catch(() => {});
    };
    try {
      track.attach(el);
    } catch {
      // track may already be ended
    }
    tryPlay();
    el.addEventListener('loadedmetadata', tryPlay);
    el.addEventListener('canplay', tryPlay);
    const timers = [window.setTimeout(tryPlay, 200), window.setTimeout(tryPlay, 900)];
    return () => {
      timers.forEach((t) => window.clearTimeout(t));
      el.removeEventListener('loadedmetadata', tryPlay);
      el.removeEventListener('canplay', tryPlay);
      try {
        track.detach(el);
      } catch {
        // ignore
      }
    };
  }, [track, muted]);
  return <video ref={ref} autoPlay playsInline muted={muted} className={className || 'cv-call__video'} />;
}

function AudioView({ track }: { track: any }) {
  const ref = useRef<HTMLAudioElement>(null);
  useEffect(() => {
    const el = ref.current;
    if (!el || !track) return;
    try {
      track.attach(el);
    } catch {
      // ignore
    }
    void el.play().catch(() => {});
    return () => {
      try {
        track.detach(el);
      } catch {
        // ignore
      }
    };
  }, [track]);
  return <audio ref={ref} autoPlay />;
}

function CallOverlay({ active, onEnded }: { active: ActiveCall; onEnded: () => void }) {
  const roomRef = useRef<Room | null>(null);
  const [, forceRender] = useReducer((x: number) => x + 1, 0);
  const endedRef = useRef(false);
  const handedOffRef = useRef(false);
  const onEndedRef = useRef(onEnded);
  onEndedRef.current = onEnded;
  const [status, setStatus] = useState('Подключение…');
  const [error, setError] = useState<string | null>(null);
  const [cameraNoFrames, setCameraNoFrames] = useState(false);
  const [micOn, setMicOn] = useState(true);
  const [camOn, setCamOn] = useState(active.call.kind === 'video');
  const [screenOn, setScreenOn] = useState(false);
  const [cameras, setCameras] = useState<MediaDeviceInfo[]>([]);
  const [microphones, setMicrophones] = useState<MediaDeviceInfo[]>([]);
  const [speakers, setSpeakers] = useState<MediaDeviceInfo[]>([]);
  // Preferred devices are chosen in Settings → Звонки и аудио and applied to every new call.
  const savedDevices = (() => {
    try { return JSON.parse(localStorage.getItem('convert-call-devices') || '{}'); } catch { return {}; }
  })();
  const [selectedCam, setSelectedCam] = useState(savedDevices.cam || '');
  const [selectedMic, setSelectedMic] = useState(savedDevices.mic || '');
  const [selectedSpeaker, setSelectedSpeaker] = useState(savedDevices.speaker || '');
  const isVideo = active.call.kind === 'video';

  useEffect(() => {
    let disposed = false;
    let room: Room | null = null;
    let worker: Worker | null = null;
    endedRef.current = false;

    const buildRoom = async () => {
      let e2ee: any = undefined;
      if (active.e2eeKey && isE2EESupported()) {
        try {
          const keyProvider = new ExternalE2EEKeyProvider();
          await keyProvider.setKey(active.e2eeKey);
          worker = new Worker('/livekit-e2ee-worker.js');
          e2ee = { keyProvider, worker };
        } catch (e) {
          console.warn('Call E2EE: worker initialization failed, continuing without media encryption', e);
          e2ee = undefined;
        }
      }
      if (disposed) return;
      // 720p capture with simulcast layers: full-screen tiles get the sharp layer, weak networks drop to 360p.
      const r = new Room({
        adaptiveStream: true,
        dynacast: true,
        videoCaptureDefaults: { resolution: VideoPresets.h720.resolution },
        publishDefaults: {
          simulcast: true,
          videoSimulcastLayers: [VideoPresets.h360, VideoPresets.h720],
          videoEncoding: { maxBitrate: 2_000_000, maxFramerate: 30 },
        },
        ...(e2ee ? { e2ee } : {}),
      });
      room = r;
      roomRef.current = r;
      const bump = () => { if (!disposed) forceRender(); };
      const finish = () => {
        if (endedRef.current || disposed) return;
        endedRef.current = true;
        onEndedRef.current();
      };
      const refreshDevices = async () => {
        try {
          const cams = await Room.getLocalDevices('videoinput');
          const mics = await Room.getLocalDevices('audioinput');
          const outs = await Room.getLocalDevices('audiooutput').catch(() => [] as MediaDeviceInfo[]);
          if (disposed) return;
          setCameras(cams); setMicrophones(mics); setSpeakers(outs);
        } catch { /* device enumeration can fail without permissions */ }
      };
      r
        .on(RoomEvent.Connected, async () => {
          if (disposed) return;
          setStatus('Подключено');
          bump();
          try {
            await r.localParticipant.setMicrophoneEnabled(true);
            setMicOn(true);
          } catch (e: any) {
            setMicOn(false);
            setError('Нет доступа к микрофону. Разрешите использование микрофона в настройках браузера.');
          }
          if (isVideo) {
            try {
              await r.localParticipant.setCameraEnabled(true);
              setCamOn(true);
              window.setTimeout(() => {
                if (disposed) return;
                const preview = document.querySelector('.cv-call__tile.is-mirror video') as HTMLVideoElement | null;
                if (preview && preview.videoWidth === 0) setCameraNoFrames(true);
              }, 4500);
            } catch (e: any) {
              setCamOn(false);
              setError('Нет доступа к камере. Разрешите использование камеры в настройках браузера.');
            }
          }
          await refreshDevices();
          bump();
        })
        .on(RoomEvent.Reconnecting, () => setStatus('Переподключение…'))
        .on(RoomEvent.Reconnected, () => setStatus('Подключено'))
        .on(RoomEvent.Disconnected, () => {
          setStatus('Звонок завершён');
          if (handedOffRef.current) return;
          finish();
        })
        .on(RoomEvent.ParticipantConnected, bump)
        .on(RoomEvent.ParticipantDisconnected, bump)
        .on(RoomEvent.TrackSubscribed, bump)
        .on(RoomEvent.TrackUnsubscribed, bump)
        .on(RoomEvent.LocalTrackPublished, bump)
        .on(RoomEvent.LocalTrackUnpublished, bump)
        .on(RoomEvent.ActiveSpeakersChanged, bump)
        .on(RoomEvent.MediaDevicesChanged, () => { refreshDevices(); bump(); });
      try {
        await r.connect(active.token.livekitUrl, active.token.token);
      } catch (e: any) {
        if (!disposed) {
          setError(`Не удалось подключиться к звонку: ${e?.message || 'неизвестная ошибка'}`);
          setStatus('Ошибка подключения');
        }
      }
    };
    void buildRoom();

    return () => {
      disposed = true;
      try { room?.removeAllListeners(); room?.disconnect(); } catch { /* ignore */ }
      try { worker?.terminate(); } catch { /* ignore */ }
      roomRef.current = null;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [active.call.id, active.token.token, active.e2eeKey]);

  const toggleMic = async () => {
    const room = roomRef.current;
    if (!room) return;
    try {
      const next = !micOn;
      await room.localParticipant.setMicrophoneEnabled(next);
      setMicOn(next);
    } catch (e: any) {
      setError(`Не удалось переключить микрофон: ${e?.message || e}`);
    }
  };

  const toggleCam = async () => {
    const room = roomRef.current;
    if (!room) return;
    try {
      const next = !camOn;
      await room.localParticipant.setCameraEnabled(next);
      setCamOn(next);
      if (next) setCameraNoFrames(false);
    } catch (e: any) {
      setError(`Не удалось переключить камеру: ${e?.message || e}`);
    }
  };

  const toggleScreen = async () => {
    const room = roomRef.current;
    if (!room) return;
    try {
      const next = !screenOn;
      await room.localParticipant.setScreenShareEnabled(next);
      setScreenOn(next);
      forceRender();
    } catch (e: any) {
      if (e?.name !== 'NotAllowedError' && e?.name !== 'AbortError') {
        setError(`Не удалось показать экран: ${e?.message || e}`);
      }
    }
  };

  const switchCamera = async () => {
    const room = roomRef.current;
    if (!room || cameras.length < 2) return;
    const currentIndex = Math.max(0, cameras.findIndex((c) => c.deviceId === selectedCam));
    const next = cameras[(currentIndex + 1) % cameras.length];
    try {
      await room.switchActiveDevice('videoinput', next.deviceId);
      setSelectedCam(next.deviceId);
    } catch (e: any) {
      setError(`Не удалось переключить камеру: ${e?.message || e}`);
    }
  };

  const chooseDevice = async (kind: 'videoinput' | 'audioinput' | 'audiooutput', deviceId: string) => {
    const room = roomRef.current;
    if (!room) return;
    try {
      await room.switchActiveDevice(kind, deviceId);
      if (kind === 'videoinput') setSelectedCam(deviceId);
      if (kind === 'audioinput') setSelectedMic(deviceId);
      if (kind === 'audiooutput') setSelectedSpeaker(deviceId);
    } catch (e: any) {
      setError(`Не удалось выбрать устройство: ${e?.message || e}`);
    }
  };

  const room = roomRef.current;
  const local = room?.localParticipant;
  const localVideo = local?.getTrackPublication(Track.Source.Camera)?.track;
  const localScreen = local?.getTrackPublication(Track.Source.ScreenShare)?.track;
  const participants: Array<{ identity: string; name: string; isLocal: boolean; video: any; audio: any; speaking: boolean }> = [];
  if (local) {
    participants.push({
      identity: local.identity,
      name: local.name || 'Вы',
      isLocal: true,
      video: localScreen || localVideo,
      audio: null,
      speaking: local.isSpeaking,
    });
  }
  if (room) {
    room.remoteParticipants.forEach((p: any) => {
      participants.push({
        identity: p.identity,
        name: p.name || p.identity,
        isLocal: false,
        video: p.getTrackPublication(Track.Source.Camera)?.track || p.getTrackPublication(Track.Source.ScreenShare)?.track,
        audio: p.getTrackPublication(Track.Source.Microphone)?.track,
        speaking: p.isSpeaking,
      });
    });
  }

  const callPageUrl = `${getApiOrigin()}/call#url=${encodeURIComponent(active.token.livekitUrl)}&token=${encodeURIComponent(active.token.token)}&kind=${encodeURIComponent(active.call.kind)}&title=${encodeURIComponent(active.title)}${active.e2eeKey ? `&e2eeKey=${encodeURIComponent(active.e2eeKey)}` : ''}`;
  const openInRegularBrowser = () => {
    handedOffRef.current = true;
    try { void navigator.clipboard?.writeText(callPageUrl).catch(() => {}); } catch { /* clipboard may be unavailable */ }
    window.open(callPageUrl, '_blank', 'noopener,noreferrer');
    try { roomRef.current?.disconnect(); } catch { /* ignore */ }
  };

  return (
    <div className="cv-call" role="dialog" aria-modal="true" aria-label="Звонок">
      <div className="cv-call__stage">
        <div className="cv-call__grid" data-count={participants.length}>
          {participants.map((p) => (
            <div key={p.identity} className={`cv-call__tile${p.speaking ? ' is-speaking' : ''}${p.isLocal && isVideo ? ' is-mirror' : ''}`}>
              {p.video ? (
                <VideoView track={p.video} muted={p.isLocal} className="cv-call__video" />
              ) : (
                <div className="cv-call__avatar">{initials(p.name)}</div>
              )}
              <span className="cv-call__name">{p.name}{p.isLocal ? ' · вы' : ''}</span>
            </div>
          ))}
        </div>
        <div className="cv-call__audio">
          {participants.filter((p) => !p.isLocal && p.audio).map((p) => <AudioView key={`audio-${p.identity}`} track={p.audio} />)}
        </div>
      </div>

      <div className="cv-call__top">
        <div className="cv-call__meta">
          <span className="cv-call__title">{active.title}</span>
          <span className="cv-call__status">
            <i className={status === 'Подключено' ? 'is-on' : ''} aria-hidden="true" />
            {isVideo ? 'Видеозвонок' : 'Аудиозвонок'} · {status}
          </span>
        </div>
        <span className="cv-call__count">{participants.length}</span>
      </div>

      {cameraNoFrames && !error && (
        <div className="cv-call__notice" role="status">
          <span>Камера не передаёт кадры в этом встроенном браузере. Откройте звонок в обычном браузере — ссылка скопируется.</span>
          <button type="button" onClick={openInRegularBrowser}>Открыть в браузере</button>
        </div>
      )}

      {error && (
        <div className="cv-call__error" role="alert">
          <span>{error}</span>
          <button type="button" onClick={() => setError(null)}>Скрыть</button>
        </div>
      )}

      <div className="cv-call__dock">
        <button type="button" onClick={toggleMic} className={`cv-call__round${micOn ? '' : ' is-off'}`} aria-label={micOn ? 'Выключить микрофон' : 'Включить микрофон'} title={micOn ? 'Выключить микрофон' : 'Включить микрофон'}>
          {micOn ? <IconMic /> : <IconMicOff />}
        </button>
        {isVideo && (
          <>
            <button type="button" onClick={toggleCam} className={`cv-call__round${camOn ? '' : ' is-off'}`} aria-label={camOn ? 'Выключить камеру' : 'Включить камеру'} title={camOn ? 'Выключить камеру' : 'Включить камеру'}>
              {camOn ? <IconCam /> : <IconCamOff />}
            </button>
            <button type="button" onClick={switchCamera} disabled={cameras.length < 2} className="cv-call__round" aria-label="Сменить камеру" title="Сменить камеру">
              <IconFlip />
            </button>
            <button type="button" onClick={toggleScreen} className={`cv-call__round${screenOn ? ' is-active' : ''}`} aria-label={screenOn ? 'Остановить демонстрацию экрана' : 'Поделиться экраном'} title={screenOn ? 'Остановить демонстрацию экрана' : 'Поделиться экраном'}>
              <IconScreen />
            </button>
          </>
        )}
        <button type="button" onClick={() => { endedRef.current = true; roomRef.current?.disconnect(); onEnded(); }} className="cv-call__round cv-call__round--leave" aria-label="Завершить звонок" title="Завершить звонок">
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
