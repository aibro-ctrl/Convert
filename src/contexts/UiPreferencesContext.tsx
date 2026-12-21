import React, { createContext, useContext, useEffect, useMemo, useState, useCallback } from 'react';

/**
 * Local interface preferences. Every value is applied to the document and persisted in localStorage,
 * so toggles in Settings have an immediate, visible effect without any mock state.
 */
export interface UiPreferences {
  /** Message text size inside chat bubbles. */
  messageTextSize: 'sm' | 'md' | 'lg';
  /** Interface zoom: compact / comfortable / large. */
  uiScale: 'compact' | 'normal' | 'large';
  /** Chat canvas wallpaper. */
  wallpaper: 'plain' | 'dots' | 'glow' | 'paper';
  /** Disable non-essential animations (also honours prefers-reduced-motion). */
  animations: boolean;
  /** Soft sound on incoming messages. */
  sounds: boolean;
  /** Show message text in desktop notifications. */
  messagePreview: boolean;
  /** true — Enter sends, Shift+Enter adds a line; false — Ctrl/Cmd+Enter sends. */
  enterToSend: boolean;
  /** Automatically load images and files in chats. */
  autoDownloadMedia: boolean;
  /** Automatically play videos when they appear in the viewport. */
  autoplayVideo: boolean;
  /** Denser spacing in lists. */
  compactChats: boolean;
  /** Show online / last seen statuses. */
  showOnlineStatus: boolean;
}

const STORAGE_KEY = 'convert-ui-prefs';

export const DEFAULT_UI_PREFERENCES: UiPreferences = {
  messageTextSize: 'md',
  uiScale: 'normal',
  wallpaper: 'plain',
  animations: true,
  sounds: true,
  messagePreview: true,
  enterToSend: true,
  autoDownloadMedia: true,
  autoplayVideo: false,
  compactChats: false,
  showOnlineStatus: true,
};

interface UiPreferencesContextType {
  prefs: UiPreferences;
  update: <K extends keyof UiPreferences>(key: K, value: UiPreferences[K]) => void;
  reset: () => void;
  /** True when animations should not be played (user setting or OS "reduce motion"). */
  reduceMotion: boolean;
}

const UiPreferencesContext = createContext<UiPreferencesContextType | null>(null);

function load(): UiPreferences {
  try {
    const raw = localStorage.getItem(STORAGE_KEY);
    if (!raw) return DEFAULT_UI_PREFERENCES;
    const parsed = JSON.parse(raw);
    const merged = { ...DEFAULT_UI_PREFERENCES, ...(parsed && typeof parsed === 'object' ? parsed : {}) };
    // migrate the previous redesign's wallpaper names
    if ((merged.wallpaper as string) === 'dusk') merged.wallpaper = 'glow';
    if ((merged.wallpaper as string) === 'dots-old') merged.wallpaper = 'plain';
    return merged;
  } catch {
    return DEFAULT_UI_PREFERENCES;
  }
}

export function UiPreferencesProvider({ children }: { children: React.ReactNode }) {
  const [prefs, setPrefs] = useState<UiPreferences>(load);
  const [systemReduceMotion, setSystemReduceMotion] = useState(false);

  useEffect(() => {
    if (!window.matchMedia) return;
    const media = window.matchMedia('(prefers-reduced-motion: reduce)');
    setSystemReduceMotion(media.matches);
    const listener = (event: MediaQueryListEvent) => setSystemReduceMotion(event.matches);
    media.addEventListener('change', listener);
    return () => media.removeEventListener('change', listener);
  }, []);

  const reduceMotion = !prefs.animations || systemReduceMotion;

  useEffect(() => {
    const root = document.documentElement;
    root.dataset.wallpaper = prefs.wallpaper;
    root.dataset.textSize = prefs.messageTextSize;
    root.dataset.uiScale = prefs.uiScale;
    root.dataset.reduceMotion = reduceMotion ? 'true' : 'false';
    root.dataset.compact = prefs.compactChats ? 'true' : 'false';
    root.style.setProperty('--cv-message-font-size', prefs.messageTextSize === 'sm' ? '13px' : prefs.messageTextSize === 'lg' ? '16px' : '14.5px');
    root.style.setProperty('--cv-ui-scale', prefs.uiScale === 'compact' ? '0.9' : prefs.uiScale === 'large' ? '1.08' : '1');
    try {
      localStorage.setItem(STORAGE_KEY, JSON.stringify(prefs));
    } catch {
      // storage may be unavailable in private mode; preferences still apply for the session
    }
  }, [prefs, reduceMotion]);

  const update = useCallback(<K extends keyof UiPreferences>(key: K, value: UiPreferences[K]) => {
    setPrefs((prev) => ({ ...prev, [key]: value }));
  }, []);
  const reset = useCallback(() => setPrefs(DEFAULT_UI_PREFERENCES), []);

  const value = useMemo(() => ({ prefs, update, reset, reduceMotion }), [prefs, update, reset, reduceMotion]);
  return <UiPreferencesContext.Provider value={value}>{children}</UiPreferencesContext.Provider>;
}

export function useUiPreferences() {
  const ctx = useContext(UiPreferencesContext);
  if (!ctx) throw new Error('useUiPreferences must be used within UiPreferencesProvider');
  return ctx;
}

/** Short WebAudio chime for incoming messages; no audio asset required. */
export function playIncomingSound() {
  try {
    const AudioCtx = window.AudioContext || (window as any).webkitAudioContext;
    if (!AudioCtx) return;
    const ctx = new AudioCtx();
    const now = ctx.currentTime;
    const gain = ctx.createGain();
    gain.gain.setValueAtTime(0.0001, now);
    gain.gain.exponentialRampToValueAtTime(0.06, now + 0.02);
    gain.gain.exponentialRampToValueAtTime(0.0001, now + 0.28);
    gain.connect(ctx.destination);
    [740, 988].forEach((freq, i) => {
      const osc = ctx.createOscillator();
      osc.type = 'sine';
      osc.frequency.setValueAtTime(freq, now + i * 0.09);
      osc.connect(gain);
      osc.start(now + i * 0.09);
      osc.stop(now + 0.3);
    });
    setTimeout(() => ctx.close().catch(() => undefined), 500);
  } catch {
    // audio is a progressive enhancement
  }
}

export function formatBytes(bytes?: number): string {
  if (!bytes && bytes !== 0) return '';
  if (bytes < 1024) return `${bytes} Б`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} КБ`;
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} МБ`;
  return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} ГБ`;
}
