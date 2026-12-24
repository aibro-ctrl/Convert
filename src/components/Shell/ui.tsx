import React, { useEffect, useRef, useState } from 'react';
import { normalizeAvatarFrame } from '../../utils/profileAppearance';
import { fixMediaUrl } from '../../utils/urlFix';

const AVATAR_PALETTES = [
  ['#5B57E8', '#8A5CF5'],
  ['#0E9F8E', '#2BC4A8'],
  ['#E0663A', '#F29A4A'],
  ['#C2458F', '#E86FA9'],
  ['#2D7FF0', '#57A8FF'],
  ['#9457D6', '#C07EF0'],
  ['#14877A', '#38B2A0'],
  ['#C9503F', '#EC7B63'],
];

function paletteFor(seed: string): [string, string] {
  let hash = 0;
  for (let i = 0; i < seed.length; i++) hash = (hash * 31 + seed.charCodeAt(i)) >>> 0;
  return AVATAR_PALETTES[hash % AVATAR_PALETTES.length] as [string, string];
}

export function initialsOf(name?: string): string {
  const parts = (name || '').trim().split(/\s+/).filter(Boolean);
  if (parts.length === 0) return '?';
  if (parts.length === 1) return parts[0].slice(0, 2).toUpperCase();
  return (parts[0][0] + parts[parts.length - 1][0]).toUpperCase();
}

export function avatarGradient(seed: string): string {
  const [a, b] = paletteFor(seed || 'convert');
  return `linear-gradient(140deg, ${a}, ${b})`;
}

interface AvatarProps {
  name?: string;
  src?: string;
  size?: 'sm' | 'md' | 'lg' | 'xl';
  seed?: string;
  className?: string;
  group?: boolean;
  online?: boolean;
  showPresence?: boolean;
  frame?: string | null;
}

/** Unified avatar: image when available, otherwise a deterministic two-colour monogram. */
export function CvAvatar({ name, src, size = 'md', seed, className = '', group, online, showPresence, frame }: AvatarProps) {
  const frameClass = normalizeAvatarFrame(frame);
  const sizeClass = size === 'sm' ? 'cv-avatar--sm' : size === 'lg' ? 'cv-avatar--lg' : size === 'xl' ? 'cv-avatar--xl' : '';
  const resolved = src ? fixMediaUrl(src) : '';
  return (
    <span
      className={`cv-avatar ${sizeClass} ${group ? 'cv-avatar--group' : ''} ${frameClass} ${className}`}
      style={{ ['--cv-avatar-bg' as any]: avatarGradient(seed || name || '?') }}
    >
      <span className="cv-avatar__inner">
        {resolved ? <img src={resolved} alt="" loading="lazy" onError={(e) => ((e.currentTarget as HTMLImageElement).style.display = 'none')} /> : initialsOf(name)}
      </span>
      {(online || showPresence) && <span className="cv-presence" style={{ display: online ? 'block' : 'none' }} />}
    </span>
  );
}

export function CvSwitch({ checked, onChange, label }: { checked: boolean; onChange: (next: boolean) => void; label: string }) {
  return (
    <button
      type="button"
      role="switch"
      aria-checked={checked}
      aria-label={label}
      className="cv-switch"
      onClick={() => onChange(!checked)}
    />
  );
}

export function CvSegmented<T extends string>({
  value,
  options,
  onChange,
  label,
}: {
  value: T;
  options: { value: T; label: string }[];
  onChange: (value: T) => void;
  label: string;
}) {
  return (
    <div className="cv-segmented" role="radiogroup" aria-label={label}>
      {options.map((option) => (
        <button
          key={option.value}
          type="button"
          role="radio"
          aria-checked={value === option.value}
          className={value === option.value ? 'is-active' : ''}
          onClick={() => onChange(option.value)}
        >
          {option.label}
        </button>
      ))}
    </div>
  );
}

export function CvModal({
  title,
  onClose,
  children,
  footer,
  wide,
  headerAction,
}: {
  title: string;
  onClose: () => void;
  children: React.ReactNode;
  footer?: React.ReactNode;
  wide?: boolean;
  headerAction?: React.ReactNode;
}) {
  useEffect(() => {
    const onKey = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        event.stopPropagation();
        onClose();
      }
    };
    document.addEventListener('keydown', onKey);
    return () => document.removeEventListener('keydown', onKey);
  }, [onClose]);

  return (
    <div className="cv-overlay" onMouseDown={(event) => { if (event.target === event.currentTarget) onClose(); }}>
      <div className={`cv-dialog ${wide ? 'cv-dialog--wide' : ''}`} role="dialog" aria-modal="true" aria-label={title}>
        <div className="cv-dialog__header">
          <div className="cv-dialog__title">{title}</div>
          {headerAction}
          <button type="button" className="cv-icon-btn" onClick={onClose} aria-label="Закрыть">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round"><path d="M18 6 6 18M6 6l12 12" /></svg>
          </button>
        </div>
        <div className="cv-dialog__body">{children}</div>
        {footer && <div className="cv-dialog__footer">{footer}</div>}
      </div>
    </div>
  );
}

export interface MenuItem {
  label: string;
  icon?: React.ReactNode;
  onClick: () => void;
  danger?: boolean;
  separatorBefore?: boolean;
}

/** Floating context menu anchored to a point or element; closes on outside click, scroll or Escape. */
export function CvMenu({ x, y, items, onClose }: { x: number; y: number; items: MenuItem[]; onClose: () => void }) {
  const ref = useRef<HTMLDivElement>(null);
  const [pos, setPos] = useState({ left: x, top: y });

  useEffect(() => {
    const el = ref.current;
    if (el) {
      const rect = el.getBoundingClientRect();
      setPos({
        left: Math.max(8, Math.min(x, window.innerWidth - rect.width - 8)),
        top: Math.max(8, Math.min(y, window.innerHeight - rect.height - 8)),
      });
    }
  }, [x, y]);

  useEffect(() => {
    const close = (event: Event) => {
      if (event.type === 'mousedown' && ref.current && ref.current.contains(event.target as Node)) return;
      onClose();
    };
    const onKey = (event: KeyboardEvent) => { if (event.key === 'Escape') onClose(); };
    document.addEventListener('mousedown', close);
    document.addEventListener('keydown', onKey);
    window.addEventListener('scroll', close, true);
    window.addEventListener('resize', close);
    return () => {
      document.removeEventListener('mousedown', close);
      document.removeEventListener('keydown', onKey);
      window.removeEventListener('scroll', close, true);
      window.removeEventListener('resize', close);
    };
  }, [onClose]);

  return (
    <div ref={ref} className="cv-menu" style={{ left: pos.left, top: pos.top }} role="menu">
      {items.map((item, index) => (
        <React.Fragment key={`${item.label}-${index}`}>
          {item.separatorBefore && <div className="cv-menu__sep" />}
          <button
            type="button"
            role="menuitem"
            className={`cv-menu__item ${item.danger ? 'is-danger' : ''}`}
            onClick={(event) => {
              event.stopPropagation();
              onClose();
              item.onClick();
            }}
          >
            {item.icon}
            <span>{item.label}</span>
          </button>
        </React.Fragment>
      ))}
    </div>
  );
}

// ---------- formatting helpers ----------

export function formatListTime(iso?: string): string {
  if (!iso) return '';
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) return '';
  const now = new Date();
  const sameDay = date.toDateString() === now.toDateString();
  if (sameDay) return date.toLocaleTimeString('ru-RU', { hour: '2-digit', minute: '2-digit' });
  const yesterday = new Date(now);
  yesterday.setDate(now.getDate() - 1);
  if (date.toDateString() === yesterday.toDateString()) return 'вчера';
  if (now.getTime() - date.getTime() < 7 * 24 * 60 * 60 * 1000) return date.toLocaleDateString('ru-RU', { weekday: 'short' });
  if (date.getFullYear() === now.getFullYear()) return date.toLocaleDateString('ru-RU', { day: 'numeric', month: 'short' });
  return date.toLocaleDateString('ru-RU', { day: 'numeric', month: 'short', year: '2-digit' });
}

export function formatDayLabel(iso: string): string {
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) return '';
  const now = new Date();
  if (date.toDateString() === now.toDateString()) return 'Сегодня';
  const yesterday = new Date(now);
  yesterday.setDate(now.getDate() - 1);
  if (date.toDateString() === yesterday.toDateString()) return 'Вчера';
  const sameYear = date.getFullYear() === now.getFullYear();
  return date.toLocaleDateString('ru-RU', sameYear ? { day: 'numeric', month: 'long' } : { day: 'numeric', month: 'long', year: 'numeric' });
}

export function formatLastSeen(iso?: string, online?: boolean, enabled = true): string {
  if (!enabled) return '';
  if (online) return 'в сети';
  if (!iso) return 'не в сети';
  const date = new Date(iso);
  const diff = Date.now() - date.getTime();
  if (diff < 60_000) return 'был(а) только что';
  if (diff < 60 * 60_000) return `был(а) ${Math.floor(diff / 60_000)} мин назад`;
  const now = new Date();
  const sameDay = date.toDateString() === now.toDateString();
  const time = date.toLocaleTimeString('ru-RU', { hour: '2-digit', minute: '2-digit' });
  if (sameDay) return `был(а) сегодня в ${time}`;
  return `был(а) ${date.toLocaleDateString('ru-RU', { day: 'numeric', month: 'short' })}`;
}

export function formatDuration(seconds: number): string {
  const s = Math.max(0, Math.floor(seconds));
  const m = Math.floor(s / 60);
  const h = Math.floor(m / 60);
  if (h > 0) return `${h}:${String(m % 60).padStart(2, '0')}:${String(s % 60).padStart(2, '0')}`;
  return `${String(m).padStart(2, '0')}:${String(s % 60).padStart(2, '0')}`;
}

/** Escapes regex characters in a user query before highlighting. */
export function highlightParts(text: string, query: string): React.ReactNode {
  const q = query.trim();
  if (!q) return text;
  const escaped = q.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const parts = text.split(new RegExp(`(${escaped})`, 'ig'));
  return parts.map((part, index) =>
    part.toLowerCase() === q.toLowerCase() ? <mark key={index}>{part}</mark> : <React.Fragment key={index}>{part}</React.Fragment>,
  );
}
