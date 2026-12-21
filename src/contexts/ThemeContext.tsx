import React, { createContext, useState, useContext, useEffect, useMemo, useCallback } from 'react';

export type Theme = 'light' | 'dark' | 'system';
export type ResolvedTheme = 'light' | 'dark';

interface ThemeContextType {
  /** User preference: explicit light/dark or follow the operating system. */
  theme: Theme;
  /** Concrete theme after resolving `system`. */
  resolvedTheme: ResolvedTheme;
  setTheme: (theme: Theme) => void;
  /** Cycles light → dark → system. */
  toggleTheme: () => void;
}

const STORAGE_KEY = 'convert-theme';
const LEGACY_KEY = 'app-theme';

const ThemeContext = createContext<ThemeContextType | null>(null);

function normalize(value: string | null): Theme | null {
  if (!value) return null;
  if (value === 'light' || value === 'dark' || value === 'system') return value;
  // Migrate 1.x values: "default" was the light palette, coloured palettes are retired.
  if (value === 'default') return 'light';
  if (['purple', 'emerald', 'orange'].includes(value)) return 'light';
  return null;
}

function systemTheme(): ResolvedTheme {
  if (typeof window === 'undefined' || !window.matchMedia) return 'light';
  return window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light';
}

export function ThemeProvider({ children }: { children: React.ReactNode }) {
  const [theme, setThemeState] = useState<Theme>(() => {
    const saved = normalize(localStorage.getItem(STORAGE_KEY)) || normalize(localStorage.getItem(LEGACY_KEY));
    return saved || 'system';
  });
  const [systemDark, setSystemDark] = useState<boolean>(() => systemTheme() === 'dark');

  useEffect(() => {
    if (!window.matchMedia) return;
    const media = window.matchMedia('(prefers-color-scheme: dark)');
    const listener = (event: MediaQueryListEvent) => setSystemDark(event.matches);
    media.addEventListener('change', listener);
    return () => media.removeEventListener('change', listener);
  }, []);

  const resolvedTheme: ResolvedTheme = theme === 'system' ? (systemDark ? 'dark' : 'light') : theme;

  useEffect(() => {
    const root = document.documentElement;
    root.classList.remove('default', 'purple', 'emerald', 'orange');
    root.classList.toggle('dark', resolvedTheme === 'dark');
    root.dataset.theme = resolvedTheme;
    root.style.colorScheme = resolvedTheme;
    const meta = document.querySelector('meta[name="theme-color"]');
    if (meta) meta.setAttribute('content', resolvedTheme === 'dark' ? '#0e1118' : '#ffffff');
    localStorage.setItem(STORAGE_KEY, theme);
    localStorage.setItem(LEGACY_KEY, resolvedTheme === 'dark' ? 'dark' : 'default');
  }, [theme, resolvedTheme]);

  const setTheme = useCallback((next: Theme) => setThemeState(next), []);
  const toggleTheme = useCallback(() => {
    setThemeState((current) => {
      const resolved = current === 'system' ? (systemDark ? 'dark' : 'light') : current;
      return resolved === 'dark' ? 'light' : 'dark';
    });
  }, [systemDark]);

  const value = useMemo(
    () => ({ theme, resolvedTheme, setTheme, toggleTheme }),
    [theme, resolvedTheme, setTheme, toggleTheme],
  );

  return <ThemeContext.Provider value={value}>{children}</ThemeContext.Provider>;
}

export function useTheme() {
  const context = useContext(ThemeContext);
  if (!context) {
    throw new Error('useTheme must be used within ThemeProvider');
  }
  return context;
}

export const themes: { value: Theme; label: string; hint: string }[] = [
  { value: 'light', label: 'Светлая', hint: 'Всегда светлая тема' },
  { value: 'dark', label: 'Тёмная', hint: 'Всегда тёмная тема' },
  { value: 'system', label: 'Как в системе', hint: 'Автоматически по настройке устройства' },
];
