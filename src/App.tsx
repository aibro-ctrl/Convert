import React, { useState, useEffect, lazy, Suspense, useRef, useCallback } from 'react';
import { fixMediaUrl } from './utils/urlFix';
import { AuthProvider, useAuth } from './contexts/AuthContext';
import { ThemeProvider, useTheme } from './contexts/ThemeContext';
import { UiPreferencesProvider, useUiPreferences, playIncomingSound } from './contexts/UiPreferencesContext';
import { ConnectionProvider, useConnection } from './contexts/ConnectionContext';
import { AchievementsProvider } from './contexts/AchievementsContext';
import { SessionCryptoProvider } from './contexts/SessionCryptoContext';
import { CallProvider } from './contexts/CallContext';
import { AuthScreen } from './components/Auth/AuthScreen';
import { NotificationToast } from './components/Profile/NotificationToast';
import { Toaster, ToastProvider, useToastListener } from './components/ui/sonner';
import { Room, DirectMessage, roomsAPI, notificationsAPI, usersAPI } from './utils/api';
import { showInAppNotification } from './utils/inAppNotify';
import { ensureE2eeRegistered } from './utils/e2ee';
import { decryptMessageContent } from './utils/messageEncryption';
import { previewOf } from './utils/messagePreview';
import { describeWebDevice } from './utils/deviceInfo';
import { validateAndCleanToken } from './utils/tokenUtils';
import { startRealtime, stopRealtime } from './utils/realtime';
import { ChatListPanel } from './components/Shell/ChatListPanel';
import { ContactsPanel } from './components/Shell/ContactsPanel';
import { NotificationsList } from './components/Shell/NotificationsList';
import { CallsPanel } from './components/Shell/CallsPanel';
import { SettingsPanel } from './components/Shell/SettingsPanel';
import { UpdateBanner } from './components/Shell/UpdateBanner';
import { InfoPanel } from './components/Shell/InfoPanel';
import { ConvertLogoMark } from './components/Shell/Brand';
import {
  IconBell, IconInbox, IconMessageSquare, IconMonitor, IconMoon, IconSun,
} from './components/ui/cv-icons';
import { Settings as SettingsIcon, WifiOff, Plus, Phone } from './components/ui/icons';

const ChatRoom = lazy(() => import('./components/Chat/ChatRoom').then((m) => ({ default: m.ChatRoom })));
const UserProfile = lazy(() => import('./components/Profile/UserProfile').then((m) => ({ default: m.UserProfile })));

// Validate/clean stale tokens before React renders (keeps deep-link / reset-password flows intact).
validateAndCleanToken();

type Section = 'chats' | 'contacts' | 'notifications' | 'calls' | 'settings';

function EmptyState({ onNewChat }: { onNewChat: () => void }) {
  return (
    <div className="cv-empty">
      <div className="cv-empty__mark"><ConvertLogoMark size={96} /></div>
      <h2>Добро пожаловать в Конверт</h2>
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
  const { isOnline, mesh } = useConnection();
  const { resolvedTheme, toggleTheme } = useTheme();
  const { prefs, reduceMotion } = useUiPreferences();

  const [section, setSection] = useState<Section>('chats');
  const [conversations, setConversations] = useState<Room[]>([]);
  const [convLoading, setConvLoading] = useState(true);
  const [convError, setConvError] = useState<string | null>(null);
  const [activeId, setActiveId] = useState<string | null>(null);
  const [focusMessageId, setFocusMessageId] = useState<string | null>(null);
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

  // Publish this browser device's public E2EE keys and register it in the account's device list.
  useEffect(() => {
    if (!user) return;
    void ensureE2eeRegistered().catch(() => {});
    void usersAPI.registerDevice('web', describeWebDevice()).catch(() => {});
  }, [user?.id]);

  const notifyIncoming = useCallback(async (rooms: Room[]) => {
    if (!user) return;
    const seen = lastSeenRef.current;
    if (!primedRef.current) {
      rooms.forEach((room) => { if (room.last_message?.id) seen.set(room.id, room.last_message.id); });
      primedRef.current = true;
      return;
    }
    for (const room of rooms) {
      const last = room.last_message;
      if (!last?.id) continue;
      if (seen.get(room.id) === last.id) continue;
      seen.set(room.id, last.id);
      if (room.is_muted || room.is_archived || room.joined === false) continue;
      if (last.sender_id === user.id) continue;
      if (room.id === activeIdRef.current && !document.hidden) continue;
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
      // Notifications must never expose raw E2EE envelopes: decrypt the preview locally first.
      let readableContent = last.content || '';
      if (readableContent.includes('convert.e2ee.v1')) {
        try {
          readableContent = await decryptMessageContent(readableContent, null, last as any);
        } catch {
          readableContent = 'Зашифрованное сообщение';
        }
      }
      const previewText = previewOf({ ...last, content: readableContent }) || 'Новое сообщение';
      showInAppNotification({ type: 'message', from, content: previewText, room });
      if (current.sounds) playIncomingSound();
      if (current.messagePreview && typeof Notification !== 'undefined' && Notification.permission === 'granted' && document.hidden) {
        try {
          const title = room.type === 'dm' ? (room.name || from.display_name || from.username) : `${room.name} · ${from.display_name || from.username}`;
          const body = current.messagePreview ? previewText.slice(0, 140) : 'Новое сообщение';
          new Notification(title, { body, tag: `convert-${room.id}` });
        } catch { /* notifications are optional */ }
      }
    }
  }, [user]);

  const refreshNotifications = useCallback(async () => {
    if (!user) return;
    try {
      const data = await notificationsAPI.getAll();
      setNotifUnread((data.notifications || []).filter((item) => item && !item.read).length);
    } catch { /* notification badge is best-effort; list panels show their own errors */ }
  }, [user]);

  const refreshConversations = useCallback(async (silent = false) => {
    if (!user) return;
    if (!silent) setConvLoading((prev) => prev);
    try {
      const { rooms } = await roomsAPI.getAll();
      const list = rooms.filter((room) => room.type !== 'dm' || room.joined !== false);
      setConversations(list);
      setConvError(null);
      void notifyIncoming(list);
    } catch (err: any) {
      setConvError(err?.message || 'Не удалось загрузить чаты');
    } finally {
      setConvLoading(false);
    }
  }, [user, notifyIncoming]);

  // Live WebSocket events make new messages appear immediately; REST polling remains a fallback.
  useEffect(() => {
    if (!user) { stopRealtime(); return; }
    startRealtime();
    const onRealtime = (event: Event) => {
      const data = (event as CustomEvent).detail;
      if (data?.type === 'message.created' || data?.type === 'conversation.created' || data?.type === 'conversation.updated' || data?.type === 'conversation.deleted' || data?.type === 'conversation.left' || data?.type === 'conversation.member_removed' || data?.type === 'messages.cleared') {
        void refreshConversations(true);
      }
      if (data?.type === 'notification.created' || data?.type === 'friend.accepted' || data?.type === 'friend.rejected' || data?.type === 'user.blocked') {
        void refreshNotifications();
      }
    };
    window.addEventListener('convert:realtime', onRealtime);
    return () => {
      window.removeEventListener('convert:realtime', onRealtime);
      stopRealtime();
    };
  }, [user?.id, refreshConversations, refreshNotifications]);

  // Reset state when the signed-in account changes.
  useEffect(() => {
    if (!user) {
      setConversations([]);
      setActiveId(null);
      setFocusMessageId(null);
      setInfoOpen(false);
      setViewingUserId(null);
      lastSeenRef.current = new Map();
      primedRef.current = false;
      return;
    }
    setConvLoading(true);
    primedRef.current = false;
    refreshConversations();
    void refreshNotifications();
    const interval = setInterval(() => refreshConversations(true), 4000);
    const notifInterval = setInterval(() => void refreshNotifications(), 15000);
    return () => {
      clearInterval(interval);
      clearInterval(notifInterval);
    };
  }, [user?.id, refreshConversations, refreshNotifications]);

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

  const selectRoom = useCallback(async (room: Room, messageId?: string | null) => {
    const joined = await ensureJoined(room);
    if (!joined) return;
    setActiveId(room.id);
    setFocusMessageId(messageId ?? null);
    setViewingUserId(null);
    setSection('chats');
    // On wide desktops the info panel is part of the three-column layout (as in the reference design);
    // on tablets/phones it stays closed until the user taps the header or the info button.
    setInfoOpen(window.innerWidth >= 1240);
  }, []);

  const openRoomById = useCallback(async (roomId: string, messageId?: string | null) => {
    const found = conversations.find((c) => c.id === roomId);
    if (found) { await selectRoom(found, messageId); return; }
    try {
      const { rooms } = await roomsAPI.getAll();
      setConversations(rooms);
      const match = rooms.find((c) => c.id === roomId);
      if (match) await selectRoom(match, messageId);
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
        <p>Загружаем Конверт…</p>
      </div>
    );
  }

  if (!user) {
    return <AuthScreen />;
  }

  const unreadChats = conversations
    .filter((c) => c.joined !== false && !c.is_archived && !c.is_muted)
    .reduce((sum, c) => sum + (c.unread_count?.[user.id] || 0), 0);
  const mobileView = viewingUserId || (section === 'chats' && activeId) ? 'chat' : 'list';
  const hasSidebar = section !== 'settings';

  const openSettings = (sectionName: 'profile' | 'appearance' = 'profile') => {
    setViewingUserId(null);
    setSection('settings');
    setTimeout(() => window.dispatchEvent(new CustomEvent('convert:settings-section', { detail: sectionName })), 0);
  };

  const railItems: { key: Section; label: string; icon: React.ReactNode; badge?: number; title: string }[] = [
    { key: 'chats', label: 'Чаты', icon: <IconMessageSquare />, badge: unreadChats, title: 'Чаты' },
    { key: 'contacts', label: 'Контакты', icon: <IconInbox />, title: 'Контакты' },
    { key: 'calls', label: 'Звонки', icon: <Phone size={20} />, title: 'Звонки' },
    { key: 'notifications', label: 'Уведомления', icon: <IconBell />, badge: notifUnread, title: 'Уведомления' },
    { key: 'settings', label: 'Настройки', icon: <SettingsIcon />, title: 'Настройки (Ctrl+,)' },
  ];

  return (
    <div className="cv-app" data-mobile-view={mobileView}>
      <nav className="cv-rail" aria-label="Основная навигация">
        <button type="button" className="cv-rail__logo" title="Конверт" aria-label="Конверт — на главную" onClick={() => { setSection('chats'); setViewingUserId(null); }}>
          <ConvertLogoMark size={46} />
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
              <span className="cv-rail__label">{item.key === 'notifications' ? 'События' : item.label}</span>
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
          <span className="cv-rail__label">Тема</span>
        </button>
        <button type="button" className="cv-rail__avatar" title={`${user.display_name || user.username} — настройки профиля`} aria-label="Открыть настройки профиля" onClick={() => openSettings('profile')}>
          {user.avatar_url ? <img src={fixMediaUrl(user.avatar_url)} alt="" /> : (user.display_name || user.username || '?').slice(0, 1).toUpperCase()}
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
              onOpenRoom={(roomId, messageId) => { setViewingUserId(null); setSection('chats'); openRoomById(roomId, messageId); }}
              onOpenUser={(userId) => { setViewingUserId(userId); setSection('chats'); setActiveId(null); }}
              onUnreadChange={setNotifUnread}
            />
          )}
          {section === 'calls' && (
            <CallsPanel
              rooms={conversations}
              onOpenRoom={(room) => { setViewingUserId(null); setSection('chats'); selectRoom(room); }}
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
        <SettingsPanel onClose={() => setSection('chats')} />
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
                  onNavigateToRoom={(roomId, messageId) => { setViewingUserId(null); setSection('chats'); openRoomById(roomId, messageId); }}
                />
              </Suspense>
            </div>
          ) : active ? (
            <>
              <Suspense fallback={<LoadingPane />}>
                <ChatRoom
                  key={active.id}
                  room={active}
                  focusMessageId={focusMessageId}
                  onFocusMessageHandled={() => setFocusMessageId(null)}
                  onBack={() => { setInfoOpen(false); setActiveId(null); setFocusMessageId(null); }}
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

      <UpdateBanner />

      <NotificationToast
        onOpenChat={(room) => { setSection('chats'); selectRoom(room, room.last_message?.id ?? null); }}
        onOpenDM={async (dm) => { setSection('chats'); await openRoomById(dm.id); }}
        onOpenFriendRequests={() => { setSection('contacts'); setActiveId(null); }}
        currentUserId={user.id}
      />

      {(!isOnline || mesh.status === 'RECONNECTING' || mesh.status === 'SWITCHING') && (
        <div style={{ position: 'fixed', left: '50%', bottom: 18, transform: 'translateX(-50%)', zIndex: 100, pointerEvents: 'none' }}>
          <div className="cv-kbd" style={{ background: 'var(--cv-surface)', color: 'var(--cv-warning)', boxShadow: 'var(--cv-shadow-2)', pointerEvents: 'auto' }}>
            <WifiOff style={{ width: 15, height: 15 }} /> {mesh.status === 'SWITCHING' || mesh.status === 'RECONNECTING' ? 'Переключение сервера…' : 'Переподключение к серверу…'}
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
