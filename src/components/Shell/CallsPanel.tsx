import React, { useCallback, useEffect, useState } from 'react';
import { useAuth } from '../../contexts/AuthContext';
import { useCalls } from '../../contexts/CallContext';
import { callsAPI, BackendCall, Room } from '../../utils/api';
import { toast } from '../ui/sonner';
import { Phone, Video, RefreshCw } from '../ui/icons';

interface CallsPanelProps {
  onOpenRoom: (room: Room, messageId?: string) => void;
  rooms: Room[];
}

function initials(name: string): string {
  return (name || '?').trim().split(/\s+/).map((p) => p[0]).slice(0, 2).join('').toUpperCase();
}

function dialogName(call: BackendCall): string {
  return call.conversationName || call.startedByName || 'Звонок';
}

function formatDuration(call: BackendCall): string {
  if (call.status === 'active') return 'идёт сейчас';
  if (!call.answeredAt) return '';
  const seconds = call.durationSeconds != null
    ? call.durationSeconds
    : Math.max(0, Math.floor((new Date(call.endedAt || Date.now()).getTime() - new Date(call.answeredAt).getTime()) / 1000));
  if (seconds <= 0) return '0 сек';
  const h = Math.floor(seconds / 3600);
  const m = Math.floor((seconds % 3600) / 60);
  const s = seconds % 60;
  if (h > 0) return `${h} ч ${m} мин`;
  if (m > 0) return `${m} мин ${s} сек`;
  return `${s} сек`;
}

function formatWhen(iso: string): { date: string; time: string } {
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return { date: '', time: iso || '' };
  const now = new Date();
  const sameDay = d.toDateString() === now.toDateString();
  const yesterday = new Date(now); yesterday.setDate(now.getDate() - 1);
  const isYesterday = d.toDateString() === yesterday.toDateString();
  const date = sameDay ? 'Сегодня' : isYesterday ? 'Вчера' : d.toLocaleDateString('ru-RU', { day: '2-digit', month: '2-digit', year: 'numeric' });
  const time = d.toLocaleTimeString('ru-RU', { hour: '2-digit', minute: '2-digit' });
  return { date, time };
}

export function CallsPanel({ onOpenRoom, rooms }: CallsPanelProps) {
  const { user } = useAuth();
  const { startCall } = useCalls();
  const [calls, setCalls] = useState<BackendCall[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(async (silent = false) => {
    if (!silent) setLoading(true);
    try {
      const res = await callsAPI.history();
      setCalls(res.calls || []);
      setError(null);
    } catch (err: any) {
      if (!silent) setError(err?.message || 'Не удалось загрузить историю звонков');
    } finally {
      if (!silent) setLoading(false);
    }
  }, []);

  useEffect(() => {
    void load();
    const timer = window.setInterval(() => { if (!document.hidden) void load(true); }, 8000);
    const onRealtime = () => { void load(true); };
    window.addEventListener('convert:realtime', onRealtime);
    return () => { window.clearInterval(timer); window.removeEventListener('convert:realtime', onRealtime); };
  }, [load]);

  const openCall = (call: BackendCall) => {
    const room = rooms.find((r) => r.id === call.conversationId);
    if (room) onOpenRoom(room);
    else toast.info('Чат этого звонка недоступен');
  };

  const redial = async (call: BackendCall, kind: 'audio' | 'video') => {
    try {
      await startCall(call.conversationId, dialogName(call), kind);
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось позвонить');
    }
  };

  const selfId = user?.id || '';

  return (
    <div className="cv-calls-panel">
      <div className="cv-sidebar__header">
        <div style={{ flex: 1, minWidth: 0 }}>
          <div className="cv-sidebar__title">Звонки</div>
          <div className="cv-sidebar__subtitle">{calls.length > 0 ? `История · ${calls.length}` : 'История звонков'}</div>
        </div>
        <button type="button" className="cv-icon-btn" aria-label="Обновить историю звонков" title="Обновить" onClick={() => void load()}>
          <RefreshCw style={{ width: 17, height: 17 }} />
        </button>
      </div>
      {error && <div className="cv-error-banner" style={{ margin: '0 12px 10px' }}>{error}</div>}
      {loading && calls.length === 0 && (
        <div className="cv-calls-empty">Загружаем историю звонков…</div>
      )}
      {!loading && calls.length === 0 && !error && (
        <div className="cv-calls-empty">
          <Phone style={{ width: 28, height: 28 }} />
          <span>Звонков пока нет</span>
        </div>
      )}
      <div className="cv-calls-list">
        {calls.map((call) => {
          const outgoing = call.startedBy === selfId;
          const me = (call.participants || []).find((p) => p.userId === selfId);
          const missed = !outgoing && (call.status === 'ended') && (!call.answeredAt || me?.state === 'missed');
          const declined = call.status === 'ended' && !call.answeredAt && call.endedReason === 'declined';
          const duration = formatDuration(call);
          const when = formatWhen(call.startedAt);
          const kindLabel = missed ? 'Пропущенный' : declined ? (outgoing ? 'Отклонён собеседником' : 'Отклонён') : outgoing ? 'Исходящий' : 'Входящий';
          return (
            <div key={call.id} className={`cv-call-history${missed ? ' is-missed' : ''}`}>
              <button type="button" className="cv-call-history__main" onClick={() => openCall(call)}>
                <span className={`cv-call-history__avatar${missed ? ' is-missed' : ''}`}>{initials(dialogName(call))}</span>
                <span className="cv-call-history__info">
                  <span className="cv-call-history__name">{dialogName(call)}</span>
                  <span className="cv-call-history__meta">
                    <span className={`cv-call-history__dir${missed ? ' is-missed' : ''}`}>{kindLabel}</span>
                    <span>·</span>
                    <span>{when.date}, {when.time}</span>
                    {duration && <><span>·</span><span>{duration}</span></>}
                  </span>
                </span>
              </button>
              <button type="button" className="cv-icon-btn" aria-label={`Позвонить ${dialogName(call)}`} title="Позвонить" onClick={() => void redial(call, 'audio')}>
                <Phone style={{ width: 16, height: 16 }} />
              </button>
              <button type="button" className="cv-icon-btn" aria-label={`Видеозвонок ${dialogName(call)}`} title="Видеозвонок" onClick={() => void redial(call, 'video')}>
                <Video style={{ width: 16, height: 16 }} />
              </button>
            </div>
          );
        })}
      </div>
    </div>
  );
}
