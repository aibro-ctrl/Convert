import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { useAuth } from '../../contexts/AuthContext';
import { useCalls } from '../../contexts/CallContext';
import { callsAPI, BackendCall, Room } from '../../utils/api';
import { toast } from '../ui/sonner';
import { Phone, Video, RefreshCw, ChevronDownIcon } from '../ui/icons';

interface CallsPanelProps {
  onOpenRoom: (room: Room, messageId?: string) => void;
  rooms: Room[];
}

function initials(name: string): string {
  return (name || '?').trim().split(/\s+/).map((p) => p[0]).slice(0, 2).join('').toUpperCase();
}

function dialogName(call: BackendCall, selfId: string): string {
  if (call.conversationName?.trim()) return call.conversationName;
  const others = (call.participants || []).filter((p) => p.userId !== selfId);
  if (others.length === 1) return others[0].displayName || others[0].username || call.startedByName || 'Звонок';
  const other = others.find((p) => (p.displayName || p.username));
  return other ? (other.displayName || other.username) : (call.startedByName || 'Звонок');
}

function pluralCalls(n: number): string {
  const mod10 = n % 10;
  const mod100 = n % 100;
  if (mod10 === 1 && mod100 !== 11) return `${n} звонок`;
  if (mod10 >= 2 && mod10 <= 4 && (mod100 < 12 || mod100 > 14)) return `${n} звонка`;
  return `${n} звонков`;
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

interface CallGroup {
  key: string;
  calls: BackendCall[];
  latest: BackendCall;
  missedCount: number;
}

interface CallMeta {
  outgoing: boolean;
  missed: boolean;
  label: string;
  duration: string;
  date: string;
  time: string;
}

function describeCall(call: BackendCall, selfId: string): CallMeta {
  const outgoing = call.startedBy === selfId;
  const me = (call.participants || []).find((p) => p.userId === selfId);
  const missed = !outgoing && call.status === 'ended' && (!call.answeredAt || me?.state === 'missed');
  const declined = call.status === 'ended' && !call.answeredAt && call.endedReason === 'declined';
  const label = missed ? 'Пропущенный' : declined ? (outgoing ? 'Отклонён собеседником' : 'Отклонён') : outgoing ? 'Исходящий' : 'Входящий';
  const when = formatWhen(call.startedAt);
  return { outgoing, missed, label, duration: formatDuration(call), date: when.date, time: when.time };
}

export function CallsPanel({ onOpenRoom, rooms }: CallsPanelProps) {
  const { user } = useAuth();
  const { startCall } = useCalls();
  const [calls, setCalls] = useState<BackendCall[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [expanded, setExpanded] = useState<Set<string>>(new Set());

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

  const selfId = user?.id || '';

  const groups = useMemo<CallGroup[]>(() => {
    const map = new Map<string, CallGroup>();
    for (const call of calls) {
      // Group by conversation: for direct chats this is one person, for groups the whole chat.
      const key = call.conversationId || call.id;
      const existing = map.get(key);
      const meta = describeCall(call, selfId);
      if (existing) {
        existing.calls.push(call);
        if (new Date(call.startedAt).getTime() > new Date(existing.latest.startedAt).getTime()) existing.latest = call;
        if (meta.missed) existing.missedCount += 1;
      } else {
        map.set(key, { key, calls: [call], latest: call, missedCount: meta.missed ? 1 : 0 });
      }
    }
    return Array.from(map.values())
      .map((g) => ({ ...g, calls: g.calls.slice().sort((a, b) => new Date(b.startedAt).getTime() - new Date(a.startedAt).getTime()) }))
      .sort((a, b) => new Date(b.latest.startedAt).getTime() - new Date(a.latest.startedAt).getTime());
  }, [calls, selfId]);

  const openCall = (call: BackendCall) => {
    const room = rooms.find((r) => r.id === call.conversationId);
    if (room) onOpenRoom(room);
    else toast.info('Чат этого звонка недоступен');
  };

  const redial = async (call: BackendCall, kind: 'audio' | 'video') => {
    try {
      await startCall(call.conversationId, dialogName(call, selfId), kind);
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось позвонить');
    }
  };

  const toggleGroup = (group: CallGroup) => {
    if (group.calls.length === 1) {
      openCall(group.latest);
      return;
    }
    setExpanded((prev) => {
      const next = new Set(prev);
      if (next.has(group.key)) next.delete(group.key); else next.add(group.key);
      return next;
    });
  };

  return (
    <div className="cv-calls-panel">
      <div className="cv-sidebar__header">
        <div style={{ flex: 1, minWidth: 0 }}>
          <div className="cv-sidebar__title">Звонки</div>
          <div className="cv-sidebar__subtitle">{groups.length > 0 ? `${pluralCalls(calls.length)} · ${groups.length} ${groups.length === 1 ? 'собеседник' : 'диалогов'}` : 'История звонков'}</div>
        </div>
        <button type="button" className="cv-icon-btn" aria-label="Обновить историю звонков" title="Обновить" onClick={() => void load()}>
          <RefreshCw style={{ width: 17, height: 17 }} />
        </button>
      </div>
      {error && <div className="cv-error-banner" style={{ margin: '0 12px 10px' }}>{error}</div>}
      {loading && calls.length === 0 && (
        <div className="cv-calls-empty">Загружаем историю звонков…</div>
      )}
      {!loading && groups.length === 0 && !error && (
        <div className="cv-calls-empty">
          <Phone style={{ width: 28, height: 28 }} />
          <span>Звонков пока нет</span>
        </div>
      )}
      <div className="cv-calls-list">
        {groups.map((group) => {
          const latest = group.latest;
          const meta = describeCall(latest, selfId);
          const isOpen = expanded.has(group.key);
          const title = dialogName(latest, selfId);
          const hasMissed = group.missedCount > 0;
          return (
            <div key={group.key} className={`cv-call-group${isOpen ? ' is-open' : ''}`}>
              <div className={`cv-call-history${hasMissed ? ' is-missed' : ''}`}>
                <button type="button" className="cv-call-history__main" onClick={() => toggleGroup(group)} aria-expanded={group.calls.length > 1 ? isOpen : undefined}>
                  <span className={`cv-call-history__avatar${hasMissed ? ' is-missed' : ''}`}>{initials(title)}</span>
                  <span className="cv-call-history__info">
                    <span className="cv-call-history__name-row">
                      <span className="cv-call-history__name">{title}</span>
                      {!isOpen && group.calls.length > 1 && <span className="cv-call-history__count">{pluralCalls(group.calls.length)}</span>}
                    </span>
                    <span className="cv-call-history__meta">
                      <span className={`cv-call-history__dir${meta.missed ? ' is-missed' : ''}`}>{meta.label}</span>
                      <span>·</span>
                      <span>{meta.date}, {meta.time}</span>
                      {meta.duration && <><span>·</span><span>{meta.duration}</span></>}
                    </span>
                    {!isOpen && hasMissed && group.calls.length > 1 && (
                      <span className="cv-call-history__missed-note">Пропущено: {group.missedCount}</span>
                    )}
                  </span>
                  {group.calls.length > 1 && (
                    <ChevronDownIcon className={`cv-call-group__chevron${isOpen ? ' is-open' : ''}`} style={{ width: 16, height: 16 }} />
                  )}
                </button>
                <button type="button" className="cv-icon-btn" aria-label={`Позвонить ${title}`} title="Позвонить" onClick={() => void redial(latest, 'audio')}>
                  <Phone style={{ width: 16, height: 16 }} />
                </button>
                <button type="button" className="cv-icon-btn" aria-label={`Видеозвонок ${title}`} title="Видеозвонок" onClick={() => void redial(latest, 'video')}>
                  <Video style={{ width: 16, height: 16 }} />
                </button>
              </div>
              {isOpen && group.calls.length > 1 && (
                <div className="cv-call-group__items">
                  {group.calls.map((call) => {
                    const item = describeCall(call, selfId);
                    const when = formatWhen(call.startedAt);
                    return (
                      <button key={call.id} type="button" className="cv-call-group__item" onClick={() => openCall(call)}>
                        <span className={`cv-call-group__dot${item.missed ? ' is-missed' : ''}`}>{call.kind === 'video' ? <Video style={{ width: 13, height: 13 }} /> : <Phone style={{ width: 13, height: 13 }} />}</span>
                        <span className={`cv-call-group__item-dir${item.missed ? ' is-missed' : ''}`}>{item.label}</span>
                        <span className="cv-call-group__item-time">{when.date}, {when.time}</span>
                        <span className="cv-call-group__item-duration">{item.duration || '—'}</span>
                      </button>
                    );
                  })}
                </div>
              )}
            </div>
          );
        })}
      </div>
    </div>
  );
}
