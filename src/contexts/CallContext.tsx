import React, { createContext, useCallback, useContext, useEffect, useMemo, useReducer, useRef, useState } from 'react';
import { Room, RoomEvent, Track } from '../vendor/livekit-client.mjs';
import { callsAPI, BackendCall, BackendCallToken } from '../utils/api';
import { useAuth } from './AuthContext';
import { toast } from '../components/ui/sonner';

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
    return () => {
      cancelled = true;
      clearInterval(interval);
    };
  }, [user]);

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
    try {
      const result = await callsAPI.accept(call.id);
      setIncoming((prev) => prev.filter((c) => c.id !== call.id));
      setActive({ call: result.call, token: result.token, isCaller: false, title: call.conversationName || 'Звонок' });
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
    <div className="fixed inset-0 z-[120] flex items-center justify-center bg-black/60 p-4" role="dialog" aria-modal="true" aria-label="Входящий звонок">
      <div className="w-full max-w-sm rounded-2xl bg-background p-6 shadow-2xl border">
        <div className="flex flex-col items-center text-center gap-3">
          <div className="flex h-16 w-16 items-center justify-center rounded-full bg-primary/15 text-2xl">
            {call.kind === 'video' ? '🎥' : '📞'}
          </div>
          <div>
            <h2 className="text-lg font-semibold">{call.kind === 'video' ? 'Входящий видеозвонок' : 'Входящий звонок'}</h2>
            <p className="text-sm text-muted-foreground">{call.startedByName || 'Пользователь'} · {call.conversationName || 'Convert'}</p>
          </div>
          <div className="mt-2 grid w-full grid-cols-2 gap-3">
            <button type="button" onClick={onDecline} className="rounded-xl bg-destructive px-4 py-3 text-sm font-semibold text-white hover:opacity-90">
              Отклонить
            </button>
            <button type="button" onClick={onAccept} className="rounded-xl bg-green-600 px-4 py-3 text-sm font-semibold text-white hover:opacity-90">
              Принять
            </button>
          </div>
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
    try {
      track.attach(el);
    } catch {
      // track may already be ended
    }
    return () => {
      try {
        track.detach(el);
      } catch {
        // ignore
      }
    };
  }, [track]);
  return <video ref={ref} autoPlay playsInline muted={muted} className={className || 'h-full w-full object-cover'} />;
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
  const onEndedRef = useRef(onEnded);
  onEndedRef.current = onEnded;
  const [status, setStatus] = useState('Подключение…');
  const [error, setError] = useState<string | null>(null);
  const [micOn, setMicOn] = useState(true);
  const [camOn, setCamOn] = useState(active.call.kind === 'video');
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
    endedRef.current = false;
    const room = new Room({ adaptiveStream: true, dynacast: true });
    roomRef.current = room;
    const bump = () => {
      if (!disposed) forceRender();
    };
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
        setCameras(cams);
        setMicrophones(mics);
        setSpeakers(outs);
      } catch {
        // device enumeration can fail without permissions; controls remain usable
      }
    };

    room
      .on(RoomEvent.Connected, async () => {
        if (disposed) return;
        setStatus('Подключено');
        bump();
        try {
          await room.localParticipant.setMicrophoneEnabled(true);
          setMicOn(true);
        } catch (e: any) {
          setMicOn(false);
          setError('Нет доступа к микрофону. Разрешите использование микрофона в настройках браузера.');
        }
        if (isVideo) {
          try {
            await room.localParticipant.setCameraEnabled(true);
            setCamOn(true);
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
        finish();
      })
      .on(RoomEvent.ParticipantConnected, bump)
      .on(RoomEvent.ParticipantDisconnected, bump)
      .on(RoomEvent.TrackSubscribed, bump)
      .on(RoomEvent.TrackUnsubscribed, bump)
      .on(RoomEvent.LocalTrackPublished, bump)
      .on(RoomEvent.LocalTrackUnpublished, bump)
      .on(RoomEvent.ActiveSpeakersChanged, bump)
      .on(RoomEvent.MediaDevicesChanged, () => {
        refreshDevices();
        bump();
      });

    (async () => {
      try {
        await room.connect(active.token.livekitUrl, active.token.token);
      } catch (e: any) {
        if (!disposed) {
          setError(`Не удалось подключиться к звонку: ${e?.message || 'неизвестная ошибка'}`);
          setStatus('Ошибка подключения');
        }
      }
    })();

    return () => {
      disposed = true;
      room.removeAllListeners();
      try {
        room.disconnect();
      } catch {
        // ignore
      }
      roomRef.current = null;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [active.call.id, active.token.token]);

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
    } catch (e: any) {
      setError(`Не удалось переключить камеру: ${e?.message || e}`);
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

  return (
    <div className="fixed inset-0 z-[130] flex flex-col bg-[#0b1020] text-white" role="dialog" aria-modal="true" aria-label="Звонок">
      <div className="flex items-center justify-between border-b border-white/10 px-4 py-3">
        <div>
          <h2 className="text-base font-semibold">{active.title}</h2>
          <p className="text-xs text-slate-400">{isVideo ? 'Видеозвонок' : 'Аудиозвонок'} · {status}</p>
        </div>
        <span className="rounded-full bg-white/10 px-3 py-1 text-xs">{participants.length} участн.</span>
      </div>

      {error && (
        <div className="mx-4 mt-3 rounded-xl bg-red-900/50 px-4 py-3 text-sm text-red-100">
          {error}
          <button type="button" className="ml-3 underline" onClick={() => setError(null)}>Скрыть</button>
        </div>
      )}

      <div className={`flex-1 overflow-auto p-3 grid gap-3 content-center ${participants.length <= 1 ? 'grid-cols-1' : participants.length <= 4 ? 'grid-cols-2' : 'grid-cols-3'}`}>
        {participants.map((p) => (
          <div key={p.identity} className={`relative flex min-h-[180px] items-center justify-center overflow-hidden rounded-2xl border bg-[#111831] ${p.speaking ? 'border-green-400' : 'border-white/10'}`}>
            {p.video ? (
              <VideoView track={p.video} muted={p.isLocal} />
            ) : (
              <div className="flex h-20 w-20 items-center justify-center rounded-full bg-[#2a3a66] text-2xl font-bold">{initials(p.name)}</div>
            )}
            <span className="absolute bottom-2 left-2 rounded-lg bg-black/55 px-2 py-1 text-xs">{p.name}{p.isLocal ? ' (вы)' : ''}</span>
          </div>
        ))}
      </div>

      {/* Remote audio elements are kept mounted but invisible. */}
      <div className="hidden">
        {participants.filter((p) => !p.isLocal && p.audio).map((p) => <AudioView key={`audio-${p.identity}`} track={p.audio} />)}
      </div>

      <div className="border-t border-white/10 bg-[#111831] px-3 py-3">
        <div className="flex flex-wrap items-center justify-center gap-2">
          <button type="button" onClick={toggleMic} className={`rounded-xl px-4 py-2.5 text-sm font-medium ${micOn ? 'bg-white/10 hover:bg-white/15' : 'bg-red-700 hover:bg-red-600'}`}>
            {micOn ? '🎤 Микрофон' : '🔇 Микрофон выкл.'}
          </button>
          {isVideo && (
            <>
              <button type="button" onClick={toggleCam} className={`rounded-xl px-4 py-2.5 text-sm font-medium ${camOn ? 'bg-white/10 hover:bg-white/15' : 'bg-red-700 hover:bg-red-600'}`}>
                {camOn ? '📷 Камера' : '📷 Камера выкл.'}
              </button>
              <button type="button" onClick={switchCamera} disabled={cameras.length < 2} className="rounded-xl bg-white/10 px-4 py-2.5 text-sm font-medium hover:bg-white/15 disabled:opacity-40">
                🔄 Сменить камеру
              </button>
            </>
          )}
          <button type="button" onClick={() => { endedRef.current = true; roomRef.current?.disconnect(); onEnded(); }} className="rounded-xl bg-red-600 px-5 py-2.5 text-sm font-semibold hover:bg-red-500">
            Завершить
          </button>
        </div>
        <div className="mt-2 flex flex-wrap items-center justify-center gap-2">
          <select aria-label="Микрофон" value={selectedMic} onChange={(e) => chooseDevice('audioinput', e.target.value)} className="max-w-[230px] rounded-lg border border-white/10 bg-[#1b2547] px-2 py-1.5 text-xs">
            <option value="">Микрофон по умолчанию</option>
            {microphones.map((d, i) => <option key={d.deviceId || i} value={d.deviceId}>{d.label || `Микрофон ${i + 1}`}</option>)}
          </select>
          {isVideo && (
            <select aria-label="Камера" value={selectedCam} onChange={(e) => chooseDevice('videoinput', e.target.value)} className="max-w-[230px] rounded-lg border border-white/10 bg-[#1b2547] px-2 py-1.5 text-xs">
              <option value="">Камера по умолчанию</option>
              {cameras.map((d, i) => <option key={d.deviceId || i} value={d.deviceId}>{d.label || `Камера ${i + 1}`}</option>)}
            </select>
          )}
          <select aria-label="Устройство вывода звука" value={selectedSpeaker} onChange={(e) => chooseDevice('audiooutput', e.target.value)} className="max-w-[230px] rounded-lg border border-white/10 bg-[#1b2547] px-2 py-1.5 text-xs">
            <option value="">Динамик по умолчанию</option>
            {speakers.map((d, i) => <option key={d.deviceId || i} value={d.deviceId}>{d.label || `Динамик ${i + 1}`}</option>)}
          </select>
        </div>
      </div>
    </div>
  );
}
