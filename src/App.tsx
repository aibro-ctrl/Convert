import React, { useState, useEffect, lazy, Suspense, useRef, useCallback } from 'react';
import { AuthProvider, useAuth } from './contexts/AuthContext';
import { ThemeProvider, useTheme } from './contexts/ThemeContext';
import { UiPreferencesProvider, useUiPreferences, playIncomingSound } from './contexts/UiPreferencesContext';
import { ConnectionProvider, useConnection } from './contexts/ConnectionContext';
import { AchievementsProvider } from './contexts/AchievementsContext';
import { SessionCryptoProvider } from './contexts/SessionCryptoContext';
import { CallProvider } from './contexts/CallContext';
import { Login } from './components/Auth/Login';
import { Register } from './components/Auth/Register';
import { ResetPassword } from './components/Auth/ResetPassword';
import { NotificationToast } from './components/Profile/NotificationToast';
import { Toaster, ToastProvider, useToastListener } from './components/ui/sonner';
import { Room, DirectMessage, roomsAPI } from './utils/api';
import { validateAndCleanToken } from './utils/tokenUtils';
import { ChatListPanel } from './components/Shell/ChatListPanel';
import { ContactsPanel } from './components/Shell/ContactsPanel';
import { NotificationsList } from './components/Shell/NotificationsList';
import { SettingsPanel } from './components/Shell/SettingsPanel';
import { InfoPanel } from './components/Shell/InfoPanel';
import {
  IconBell, IconInbox, IconMessageSquare, IconMonitor, IconMoon, IconSun,
} from './components/ui/cv-icons';
import { Settings as SettingsIcon, WifiOff, Plus } from './components/ui/icons';

const ChatRoom = lazy(() => import('./components/Chat/ChatRoom').then((m) => ({ default: m.ChatRoom })));
const UserProfile = lazy(() => import('./components/Profile/UserProfile').then((m) => ({ default: m.UserProfile })));

// Validate/clean stale tokens before React renders (keeps deep-link / reset-password flows intact).
validateAndCleanToken();

const BRAND_GLYPH = (
  <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
    <path d="M21 15a2 2 0 0 1-2 2H8l-5 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2Z" />
    <path d="M8.5 9.5h7M8.5 13h4.5" />
  </svg>
);

function AuthScreen() {
  const [showLogin, setShowLogin] = useState(true);
  const [showResetPassword, setShowResetPassword] = useState(false);

  useEffect(() => {
    const hash = window.location.hash;
    const path = window.location.pathname;
    if (path === '/reset-password' || (hash && (hash.includes('type=recovery') || hash.includes('reset-password')))) {
      setShowResetPassword(true);
    }
  }, []);

  const clearRecoveryUrl = () => {
    window.history.replaceState(null, '', window.location.pathname);
  };

  return (
    <div className="cv-auth">
      <aside className="cv-auth__brand" aria-hidden="true">
        <div className="cv-auth__brand-logo">
          <span className="cv-auth__glyph">{BRAND_GLYPH}</span>
          Convert
        </div>
        <div className="cv-auth__brand-copy">
          <h1>Спокойное общение<br />на всех устройствах</h1>
          <p>Единый аккаунт для веба, Android и Windows. Личные и групповые чаты, файлы, звонки и уведомления — в одном лёгком интерфейсе.</p>
        </div>
        <div className="cv-auth__brand-points">
          <div className="cv-auth__brand-point">
            <span className="cv-auth__dot"><IconMessageSquare /></span>
            Личные и групповые чаты с синхронизацией в реальном времени
          </div>
          <div className="cv-auth__brand-point">
            <span className="cv-auth__dot"><IconMonitor /></span>
            Web, Android и Windows с единым аккаунтом
          </div>
          <div className="cv-auth__brand-point">
            <span className="cv-auth__dot"><IconBell /></span>
            Аудио- и видеозвонки, вложения и уведомления
          </div>
        </div>
      </aside>
      <main className="cv-auth__panel">
        <div className="cv-auth__card">
          <div className="cv-auth__mobile-logo">
            <span className="cv-auth__glyph">{BRAND_GLYPH}</span>
            Convert
          </div>
          {showResetPassword ? (
            <ResetPassword onSuccess={() => { setShowResetPassword(false); setShowLogin(true); clearRecoveryUrl(); }} onCancel={() => { setShowResetPassword(false); setShowLogin(true); clearRecoveryUrl(); }} />
          ) : showLogin ? (
            <Login onSwitchToRegister={() => setShowLogin(false)} />
          ) : (
            <Register onSwitchToLogin={() => setShowLogin(true)} />
          )}
        </div>
      </main>
    </div>
  );
}

type Section = 'chats' | 'contacts' | 'notifications' | 'settings';

function EmptyState({ onNewChat }: { onNewChat: () => void }) {
  return (
    <div className="cv-empty">
      <div className="cv-empty__mark">{BRAND_GLYPH}</div>
      <h2>Добро пожаловать в Convert</h2>
      <p>Выберите чат слева или начните новый разговор. Сообщения синхронизируются между вебом, Android и Windows.</p>
      <div className="cv-empty__hints">
        <button type="button" className="cv-btn cv-btn--primary cv-btn--sm" onClick={onNewChat}><Plus style={{ width: 15, height: 15 }} /> Новый чат</button>
      </div>
      <div className="cv-empty__hints">
        <span className="cv-kbd"><kbd>Ctrl</kbd><kbd>K</kbd> поиск</span>
        <span className="cv-kbd"><kbd>Ctrl</kbd><kbd>N</kbd> новый чат</span>
        <span className="cv-kbd"><kbd>Ctrl</kbd><kbd>,</kbd> настройки</span>
      </div>
    </div>
  );
}

function LoadingPane() {
  return (
    <div style={{ flex: 1, display: 'flex', alignItems: 'center', justifyContent: 'center', background: 'var(--cv-canvas)' }}>
      <div className="cv-skeleton" style={{ width: 46, height: 46, borderRadius: 14 }} />
    </div>
  );
}

function MainApp() {
  const { user, loading } = useAuth();
  const { isOnline } = useConnection();
  const { resolvedTheme, toggleTheme } = useTheme();
  const { prefs, reduceMotion } = useUiPreferences();

  const [section, setSection] = useState<Section>('chats');
  const [conversations, setConversations] = useState<Room[]>([]);
  const [convLoading, setConvLoading] = useState(true);
  const [convError, setConvError] = useState<string | null>(null);
  const [activeId, setActiveId] = useState<string | null>(null);
  const [infoOpen, setInfoOpen] = useState(false);
  const [viewingUserId, setViewingUserId] = useState<string | null>(null);
  const [notifUnread, setNotifUnread] = useState(0);
  const lastSeenRef = useRef<Map<string, string>>(new Map());
  const primedRef = useRef(false);
  const activeIdRef = useRef<string | null>(null);
  const prefsRef = useRef(prefs);
  activeIdRef.current = activeId;
  prefsRef.current = prefs;

  useToastListener();

  const notifyIncoming = useCallback((rooms: Room[]) => {
    if (!user) return;
    const seen = lastSeenRef.current;
    if (!primedRef.current) {
      rooms.forEach((room) => { if (room.last_message?.id) seen.set(room.id, room.last_message.id); });
      primedRef.current = true;
      return;
    }
    rooms.forEach((room) => {
      const last = room.last_message;
      if (!last?.id) return;
      if (seen.get(room.id) === last.id) return;
      seen.set(room.id, last.id);
      if (room.is_muted || room.is_archived || room.joined === false) return;
      if (last.sender_id === user.id) return;
      if (room.id === activeIdRef.current && !document.hidden) return;
      const current = prefsRef.current;
      const from = {
        id: last.sender_id || '',
        email: '',
        username: last.sender_username || 'unknown',
        display_name: last.sender_username || 'Пользователь',
        role: 'user' as const,
        status: 'online' as const,
        created_at: new Date().toISOString(),
      };
      const previewText = last.type === 'voice' || last.type === 'audio' ? 'Голосовое сообщение' : last.type === 'video' ? 'Видео' : last.type === 'image' ? 'Изображение' : last.type === 'file' ? 'Файл' : last.content;
      // @ts-ignore legacy toast bridge
      window.showNotificationToast?.({ type: 'message', from, content: previewText, room });
      if (current.sounds) playIncomingSound();
      if (current.messagePreview && typeof Notification !== 'undefined' && Notification.permission === 'granted' && document.hidden) {
        try {
          const title = room.type === 'dm' ? (room.name || from.display_name || from.username) : `${room.name} · ${from.display_name || from.username}`;
          const body = current.messagePreview ? previewText.slice(0, 140) : 'Новое сообщение';
          new Notification(title, { body, tag: `convert-${room.id}` });
        } catch { /* notifications are optional */ }
      }
    });
  }, [user]);

  const refreshConversations = useCallback(async (silent = false) => {
    if (!user) return;
    if (!silent) setConvLoading((prev) => prev);
    try {
      const { rooms } = await roomsAPI.getAll();
      const list = rooms.filter((room) => room.type !== 'dm' || room.joined !== false);
      setConversations(list);
      setConvError(null);
      notifyIncoming(list);
    } catch (err: any) {
      setConvError(err?.message || 'Не удалось загрузить чаты');
    } finally {
      setConvLoading(false);
    }
  }, [user, notifyIncoming]);

  // Reset state when the signed-in account changes.
  useEffect(() => {
    if (!user) {
      setConversations([]);
      setActiveId(null);
      setInfoOpen(false);
      setViewingUserId(null);
      lastSeenRef.current = new Map();
      primedRef.current = false;
      return;
    }
    setConvLoading(true);
    primedRef.current = false;
    refreshConversations();
    const interval = setInterval(() => refreshConversations(true), 4000);
    return () => clearInterval(interval);
  }, [user?.id, refreshConversations]);

  const ensureJoined = async (room: Room): Promise<Room | null> => {
    if (room.joined === false) {
      try {
        const res = await roomsAPI.join(room.id);
        await refreshConversations(true);
        return res.room || res;
      } catch (err: any) {
        setConvError(err?.message || 'Не удалось присоединиться к чату');
        return null;
      }
    }
    return room;
  };

  const selectRoom = useCallback(async (room: Room) => {
    const joined = await ensureJoined(room);
    if (!joined) return;
    setActiveId(room.id);
    setViewingUserId(null);
    setSection('chats');
    setInfoOpen(false);
  }, []);

  const openRoomById = useCallback(async (roomId: string) => {
    const found = conversations.find((c) => c.id === roomId);
    if (found) { selectRoom(found); return; }
    try {
      const { rooms } = await roomsAPI.getAll();
      setConversations(rooms);
      const match = rooms.find((c) => c.id === roomId);
      if (match) await selectRoom(match);
    } catch { /* ignore */ }
  }, [conversations, selectRoom]);

  const active = conversations.find((c) => c.id === activeId) || null;

  // Refresh the open conversation object (pin state, members, etc.) while polling.
  useEffect(() => {
    if (activeId && !active) {
      // chat was deleted or we left it
      setActiveId(null);
      setInfoOpen(false);
    }
  }, [activeId, active]);

  // Global keyboard shortcuts: Ctrl/⌘+K, Ctrl/⌘+N, Ctrl/⌘+,, Ctrl/⌘+F, Esc.
  useEffect(() => {
    if (!user) return;
    const onKey = (event: KeyboardEvent) => {
      const mod = event.ctrlKey || event.metaKey;
      const key = event.key.toLowerCase();
      if (mod && key === 'k') {
        event.preventDefault();
        setSection('chats');
        setViewingUserId(null);
        setTimeout(() => window.dispatchEvent(new Event('convert:focus-search')), 0);
      } else if (mod && key === 'n') {
        event.preventDefault();
        setSection('chats');
        setViewingUserId(null);
        setTimeout(() => window.dispatchEvent(new Event('convert:new-chat')), 0);
      } else if (mod && key === ',') {
        event.preventDefault();
        setViewingUserId(null);
        setSection('settings');
      } else if (mod && key === 'f') {
        if (activeIdRef.current && section === 'chats' && !viewingUserId) {
          event.preventDefault();
          window.dispatchEvent(new Event('convert:find-in-chat'));
        }
      }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [user, section, viewingUserId]);

  useEffect(() => {
    if (!infoOpen) return;
    const onEsc = (event: KeyboardEvent) => {
      if (event.key !== 'Escape') return;
      const target = event.target as HTMLElement | null;
      if (target && (target.tagName === 'INPUT' || target.tagName === 'TEXTAREA')) return;
      if (document.querySelector('.cv-overlay, .cv-menu')) return;
      setInfoOpen(false);
    };
    document.addEventListener('keydown', onEsc);
    return () => document.removeEventListener('keydown', onEsc);
  }, [infoOpen]);

  useEffect(() => {
    if (!infoOpen) return;
    const onResize = () => { if (window.innerWidth <= 860) setInfoOpen(false); };
    window.addEventListener('resize', onResize);
    return () => window.removeEventListener('resize', onResize);
  }, [infoOpen]);

  if (loading) {
    return (
      <div className="cv-empty" style={{ height: '100vh' }}>
        <div className="cv-skeleton" style={{ width: 64, height: 64, borderRadius: 20 }} />
        <p>Загружаем Convert…</p>
      </div>
    );
  }

  if (!user) {
    return <AuthScreen />;
  }

  const unreadChats = conversations
    .filter((c) => c.joined !== false && !c.is_archived && !c.is_muted)
    .reduce((sum, c) => sum + (c.unread_count?.[user.id] || 0), 0);
  const mobileView = section === 'chats' && activeId && !viewingUserId ? 'chat' : 'list';
  const hasSidebar = section !== 'settings';

  const openSettings = (sectionName: 'profile' | 'appearance' = 'profile') => {
    setViewingUserId(null);
    setSection('settings');
    setTimeout(() => window.dispatchEvent(new CustomEvent('convert:settings-section', { detail: sectionName })), 0);
  };

  const railItems: { key: Section; label: string; icon: React.ReactNode; badge?: number; title: string }[] = [
    { key: 'chats', label: 'Чаты', icon: <IconMessageSquare />, badge: unreadChats, title: 'Чаты' },
    { key: 'contacts', label: 'Контакты', icon: <IconInbox />, title: 'Контакты' },
    { key: 'notifications', label: 'Уведомления', icon: <IconBell />, badge: notifUnread, title: 'Уведомления' },
    { key: 'settings', label: 'Настройки', icon: <SettingsIcon />, title: 'Настройки (Ctrl+,)' },
  ];

  return (
    <div className="cv-app" data-mobile-view={mobileView}>
      <nav className="cv-rail" aria-label="Основная навигация">
        <button type="button" className="cv-rail__logo" title="Convert" aria-label="Convert — на главную" onClick={() => { setSection('chats'); setViewingUserId(null); }}>
          {BRAND_GLYPH}
        </button>
        <div className="cv-rail__nav">
          {railItems.map((item) => (
            <button
              key={item.key}
              type="button"
              className={`cv-rail__item ${section === item.key && !viewingUserId ? 'is-active' : ''}`}
              title={item.title}
              aria-label={item.badge ? `${item.label}, ${item.badge} непрочитанных` : item.label}
              aria-current={section === item.key ? 'page' : undefined}
              onClick={() => { setSection(item.key); if (item.key !== 'chats' && window.innerWidth <= 860) setActiveId(activeId); }}
            >
              {item.icon}
              {item.badge ? <span className="cv-badge">{item.badge > 99 ? '99+' : item.badge}</span> : null}
            </button>
          ))}
        </div>
        <div className="cv-rail__spacer" />
        <button
          type="button"
          className="cv-rail__item"
          title={`Тема: ${resolvedTheme === 'dark' ? 'тёмная' : 'светлая'} · нажмите, чтобы переключить`}
          aria-label="Переключить тему"
          onClick={toggleTheme}
        >
          {resolvedTheme === 'dark' ? <IconSun /> : <IconMoon />}
        </button>
        <button type="button" className="cv-rail__avatar" title={`${user.display_name || user.username} — настройки профиля`} aria-label="Открыть настройки профиля" onClick={() => openSettings('profile')}>
          {user.avatar_url ? <img src={user.avatar_url} alt="" /> : (user.display_name || user.username || '?').slice(0, 1).toUpperCase()}
        </button>
      </nav>

      {hasSidebar && (
        <section className="cv-sidebar" aria-label="Боковая панель">
          {section === 'chats' && (
            <ChatListPanel
              conversations={conversations}
              loading={convLoading}
              error={convError}
              activeId={activeId}
              onSelect={selectRoom}
              onRefresh={() => refreshConversations(true)}
              onOpenSettings={() => openSettings('profile')}
            />
          )}
          {section === 'contacts' && (
            <ContactsPanel
              onOpenRoom={(room) => selectRoom(room)}
              onOpenUser={(userId) => { setViewingUserId(userId); setSection('chats'); setActiveId(null); }}
            />
          )}
          {section === 'notifications' && (
            <NotificationsList
              onOpenRoom={(roomId) => { setViewingUserId(null); setSection('chats'); openRoomById(roomId); }}
              onOpenUser={(userId) => { setViewingUserId(userId); setSection('chats'); setActiveId(null); }}
              onUnreadChange={setNotifUnread}
            />
          )}
          {/* Mobile-only bottom navigation replaces the desktop rail on small screens. */}
          <div className="cv-bottom-nav" role="navigation" aria-label="Навигация">
            {railItems.map((item) => (
              <button
                key={item.key}
                type="button"
                className={`cv-bottom-nav__item ${section === item.key ? 'is-active' : ''}`}
                onClick={() => { setSection(item.key); setViewingUserId(null); }}
                aria-label={item.label}
              >
                <span style={{ position: 'relative', display: 'inline-flex' }}>
                  {item.icon}
                  {item.badge ? <span className="cv-badge" style={{ top: -7, right: -12, boxShadow: '0 0 0 2px var(--cv-sidebar)' }}>{item.badge > 99 ? '99+' : item.badge}</span> : null}
                </span>
                {item.label}
              </button>
            ))}
          </div>
        </section>
      )}

      {section === 'settings' ? (
        <SettingsPanel />
      ) : (
        <main className="cv-main" aria-label="Область чата">
          {viewingUserId ? (
            <div style={{ flex: 1, minHeight: 0, overflowY: 'auto', background: 'var(--cv-canvas)' }}>
              <Suspense fallback={<LoadingPane />}>
                <UserProfile
                  userId={viewingUserId}
                  onBack={() => setViewingUserId(null)}
                  onOpenChat={(room) => selectRoom(room)}
                  onOpenDM={async (dm: DirectMessage) => { setViewingUserId(null); await openRoomById(dm.id); }}
                  onViewUser={(userId) => setViewingUserId(userId)}
                />
              </Suspense>
            </div>
          ) : active ? (
            <>
              <Suspense fallback={<LoadingPane />}>
                <ChatRoom
                  key={active.id}
                  room={active}
                  onBack={() => { setInfoOpen(false); setActiveId(null); }}
                  onUserClick={(userId) => { if (userId !== user.id) setViewingUserId(userId); else openSettings('profile'); }}
                  onOpenFriends={() => { setSection('contacts'); setActiveId(null); }}
                  onToggleInfo={() => setInfoOpen((v) => !v)}
                  infoOpen={infoOpen}
                  onRoomChanged={() => refreshConversations(true)}
                />
              </Suspense>
              {infoOpen && (
                <InfoPanel
                  room={active}
                  onClose={() => setInfoOpen(false)}
                  onOpenUser={(userId) => { setViewingUserId(userId); }}
                  onRefresh={() => refreshConversations(true)}
                  onLeft={() => { setInfoOpen(false); setActiveId(null); }}
                />
              )}
            </>
          ) : (
            <EmptyState onNewChat={() => { setSection('chats'); window.dispatchEvent(new Event('convert:new-chat')); }} />
          )}
        </main>
      )}

      <NotificationToast
        onOpenChat={(room) => { setSection('chats'); selectRoom(room); }}
        onOpenDM={async (dm) => { setSection('chats'); await openRoomById(dm.id); }}
        onOpenFriendRequests={() => { setSection('contacts'); setActiveId(null); }}
        currentUserId={user.id}
      />

      {!isOnline && (
        <div style={{ position: 'fixed', left: '50%', bottom: 18, transform: 'translateX(-50%)', zIndex: 100, pointerEvents: 'none' }}>
          <div className="cv-kbd" style={{ background: 'var(--cv-surface)', color: 'var(--cv-warning)', boxShadow: 'var(--cv-shadow-2)', pointerEvents: 'auto' }}>
            <WifiOff style={{ width: 15, height: 15 }} /> Переподключение к серверу…
          </div>
        </div>
      )}
    </div>
  );
}

export default function App() {
  return (
    <ToastProvider>
      <ThemeProvider>
        <UiPreferencesProvider>
          <ConnectionProvider>
            <AuthProvider>
              <AchievementsProvider>
                <SessionCryptoProvider>
                  <CallProvider>
                    <MainApp />
                    <Toaster />
                  </CallProvider>
                </SessionCryptoProvider>
              </AchievementsProvider>
            </AuthProvider>
          </ConnectionProvider>
        </UiPreferencesProvider>
      </ThemeProvider>
    </ToastProvider>
  );
}
