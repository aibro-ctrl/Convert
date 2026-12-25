import React, { useEffect, useMemo, useRef, useState } from 'react';
import { describeWebDevice } from '../../utils/deviceInfo';
import { AVATAR_FRAME_OPTIONS, NICKNAME_COLOR_OPTIONS, parseProfileAppearance } from '../../utils/profileAppearance';
import { changeKeyBackupPassword, unlockKeyHistory } from '../../utils/e2ee';
import { useAuth } from '../../contexts/AuthContext';
import { useTheme, themes, backdrops } from '../../contexts/ThemeContext';
import { useUiPreferences, UiPreferences } from '../../contexts/UiPreferencesContext';
import { adminAPI, authAPI, roomsAPI, usersAPI, botAPI } from '../../utils/api';
import { useConnection } from '../../contexts/ConnectionContext';
import { toast } from '../ui/sonner';
import { CvAvatar, CvSegmented, CvSwitch } from './ui';
import {
  IconAlert, IconCamera, IconGlobe, IconHardDrive, IconInfo, IconKey, IconLaptop, IconMonitor, IconMoon, IconPalette, IconShield, IconSmartphone, IconSun, IconMessageSquare, IconMic, IconStar,
} from '../ui/cv-icons';
import { User as UserIcon, Mail, LogOut, Trash2, Check, Bell as IconBell } from '../ui/icons';
import { formatBytes } from '../../contexts/UiPreferencesContext';
import { AchievementsPanel } from '../Profile/AchievementsPanel';
import { useAchievements } from '../../contexts/AchievementsContext';

type Section =
  | 'profile' | 'account' | 'privacy' | 'security' | 'notifications'
  | 'chats' | 'appearance' | 'achievements' | 'tamagotchi' | 'language' | 'devices' | 'calls' | 'network' | 'storage' | 'about' | 'meshadmin' | 'usersadmin';

const NAV: { group: string; items: { key: Section; label: string; icon: React.ReactNode }[] }[] = [
  {
    group: 'Аккаунт',
    items: [
      { key: 'achievements', label: 'Достижения', icon: <IconStar /> },
      { key: 'tamagotchi', label: 'Тамагочи', icon: <span aria-hidden="true">🐾</span> },
      { key: 'account', label: 'Аккаунт', icon: <Mail /> },
      { key: 'privacy', label: 'Конфиденциальность', icon: <IconShield /> },
      { key: 'security', label: 'Безопасность', icon: <IconKey /> },
    ],
  },
  {
    group: 'Приложение',
    items: [
      { key: 'notifications', label: 'Уведомления', icon: <IconBell /> },
      { key: 'chats', label: 'Чаты', icon: <IconMessageSquare /> },
      { key: 'appearance', label: 'Внешний вид', icon: <IconPalette /> },
      { key: 'language', label: 'Язык', icon: <IconGlobe /> },
      { key: 'devices', label: 'Устройства и сеансы', icon: <IconSmartphone /> },
      { key: 'calls', label: 'Звонки и аудио', icon: <IconMic /> },
      { key: 'network', label: 'Сервер и сеть', icon: <IconGlobe /> },
      { key: 'storage', label: 'Хранилище', icon: <IconHardDrive /> },
      { key: 'about', label: 'О приложении', icon: <IconInfo /> },
    ],
  },
];

function Row({ title, desc, children }: { title: string; desc?: string; children?: React.ReactNode }) {
  return (
    <div className="cv-row">
      <div className="cv-row__main">
        <div className="cv-row__title">{title}</div>
        {desc && <div className="cv-row__desc">{desc}</div>}
      </div>
      {children && <div className="cv-row__control">{children}</div>}
    </div>
  );
}

export function SettingsPanel({ initialSection = 'profile', onClose }: { initialSection?: Section; onClose?: () => void }) {
  const { user } = useAuth();
  const { theme, resolvedTheme, setTheme, backdrop, setBackdrop } = useTheme();
  const { prefs, update, reset } = useUiPreferences();
  const [section, setSection] = useState<Section>(initialSection);
  const [query, setQuery] = useState('');
  const [mobileDetail, setMobileDetail] = useState(false);

  useEffect(() => { setSection(initialSection); }, [initialSection]);

  // Ctrl+, / avatar shortcut may request a concrete section (profile, appearance).
  useEffect(() => {
    const onRequest = (event: Event) => {
      const requested = (event as CustomEvent<string>).detail;
      if (requested) { setSection(requested as Section); setMobileDetail(true); }
    };
    window.addEventListener('convert:settings-section', onRequest);
    return () => window.removeEventListener('convert:settings-section', onRequest);
  }, []);

  const navItems = useMemo(() => {
    const all = NAV.flatMap((group) => group.items);
    if (user?.role === 'admin') {
      all.push({ key: 'usersadmin' as Section, label: 'Пользователи', icon: <UserIcon /> });
      all.push({ key: 'meshadmin' as Section, label: 'Узел и федерация', icon: <IconGlobe /> });
    }
    const q = query.trim().toLowerCase();
    return q ? all.filter((item) => item.label.toLowerCase().includes(q)) : all;
  }, [query, user?.role]);

  const openSection = (key: Section) => {
    setSection(key);
    setMobileDetail(true);
  };

  const handleBack = () => {
    if (window.matchMedia('(max-width: 860px)').matches) setMobileDetail(false);
    else onClose?.();
  };

  return (
    <div className={`cv-settings ${mobileDetail ? 'is-mobile-detail' : ''}`}>
      <aside className="cv-settings__nav" aria-label="Разделы настроек">
        <div className="cv-settings__nav-head">
          <button type="button" className="cv-settings__nav-back" onClick={() => onClose?.()} aria-label="Назад к чатам" title="Назад к чатам">
            <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><path d="m15 18-6-6 6-6" /></svg>
          </button>
          <div className="cv-settings__nav-title">Настройки</div>
        </div>
        <label className="cv-settings__search">
          <svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" strokeWidth="2" aria-hidden="true"><circle cx="11" cy="11" r="7" /><path d="m20 20-3.5-3.5" /></svg>
          <input value={query} onChange={(e) => setQuery(e.target.value)} placeholder="Поиск" aria-label="Поиск по настройкам" />
        </label>
        <button type="button" className="cv-settings__profile" onClick={() => openSection('profile')}>
          <CvAvatar name={user?.display_name || user?.username || 'Конверт'} src={user?.avatar_url || (user as any)?.avatar} size="lg" />
          <span className="cv-settings__profile-text">
            <strong>{user?.display_name || user?.username}</strong>
            <span>@{user?.username}</span>
          </span>
          <span className="cv-settings__chevron" aria-hidden="true">›</span>
        </button>
        <div className="cv-settings__nav-list">
          {navItems.length === 0 && <div className="cv-settings__empty-search">Ничего не найдено</div>}
          {navItems.map((item) => (
            <button
              key={item.key}
              type="button"
              className={`cv-settings__nav-item ${section === item.key ? 'is-active' : ''}`}
              aria-current={section === item.key ? 'page' : undefined}
              onClick={() => openSection(item.key)}
            >
              <span className="cv-settings__nav-icon" data-section={item.key}>{item.icon}</span>
              <span className="cv-settings__nav-label">{item.label}</span>
              <span className="cv-settings__chevron" aria-hidden="true">›</span>
            </button>
          ))}
        </div>
      </aside>
      <div className="cv-settings__content">
        <div className="cv-settings__topbar">
          <button type="button" className="cv-settings__back" onClick={handleBack} aria-label="Назад">
            <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><path d="m15 18-6-6 6-6" /></svg>
          </button>
          <span className="cv-settings__topbar-title">{navItems.find((i) => i.key === section)?.label || (section === 'meshadmin' ? 'Узел и федерация' : section === 'usersadmin' ? 'Пользователи' : 'Настройки')}</span>
        </div>
        <div className="cv-settings__inner">
          {section === 'profile' && <ProfileSection />}
          {section === 'achievements' && <AchievementsSection />}
          {section === 'tamagotchi' && <TamagotchiSection />}
          {section === 'account' && <AccountSection />}
          {section === 'privacy' && <PrivacySection />}
          {section === 'security' && <SecuritySection />}
          {section === 'notifications' && <NotificationsSection />}
          {section === 'chats' && <ChatsSection prefs={prefs} update={update} />}
          {section === 'appearance' && (
            <AppearanceSection theme={theme} resolvedTheme={resolvedTheme} setTheme={setTheme} backdrop={backdrop} setBackdrop={setBackdrop} prefs={prefs} update={update} reset={reset} />
          )}
          {section === 'language' && <LanguageSection />}
          {section === 'devices' && <DevicesSection />}
          {section === 'calls' && <CallsSection />}
          {section === 'network' && <NetworkSection />}
          {section === 'storage' && <StorageSection />}
          {section === 'about' && <AboutSection />}
          {section === 'usersadmin' && user?.role === 'admin' && <AdminUsersSection />}
          {section === 'meshadmin' && user?.role === 'admin' && <AdminMeshSection />}
        </div>
      </div>
    </div>
  );
}

function Heading({ title, desc }: { title: string; desc?: string }) {
  return (
    <div className="cv-settings__heading">
      <div><h2>{title}</h2>{desc && <p>{desc}</p>}</div>
    </div>
  );
}

// ---------- Achievements ----------
function AchievementsSection() {
  const { user } = useAuth();
  if (!user) return null;
  return (
    <>
      <Heading title="Достижения" desc="Награды за активность в Конверт. Прогресс синхронизируется между всеми устройствами." />
      <AchievementsPanel userId={user.id} />
    </>
  );
}

// ---------- Tamagotchi ----------
const PET_ACTIONS: Array<[string, string]> = [
  ['feed', '🍖 Кормить'], ['play', '🎾 Играть'], ['walk', '🚶 Гулять'], ['clean', '🧹 Убрать'],
  ['heal', '💊 Лечить'], ['sleep', '💤 Спать'], ['vacation', '🏖 Отпуск'],
];

function PetStatBar({ label, value }: { label: string; value: number }) {
  const color = value >= 70 ? '#22c55e' : value >= 35 ? '#f59e0b' : '#ef4444';
  return (
    <div style={{ display: 'grid', gap: 4 }}>
      <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: 12.5 }}>
        <span>{label}</span><span style={{ color: 'var(--cv-text-2)' }}>{Math.round(value)}%</span>
      </div>
      <div style={{ height: 7, borderRadius: 99, background: 'var(--cv-surface-2, rgba(127,127,127,.18))', overflow: 'hidden' }}>
        <div style={{ width: `${Math.max(0, Math.min(100, value))}%`, height: '100%', borderRadius: 99, background: color }} />
      </div>
    </div>
  );
}

function TamagotchiSection() {
  const { user } = useAuth();
  const { tracker } = useAchievements();
  const [pet, setPet] = useState<any>(null);
  const [species, setSpecies] = useState('cat');
  const [name, setName] = useState('');
  const [rename, setRename] = useState('');
  const [target, setTarget] = useState('');
  const [board, setBoard] = useState<any>(null);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState('');

  const load = async () => {
    try {
      const data = await botAPI.pet();
      setPet(data?.name ? data : null);
      if (data?.dailyBonus) setNotice(data.dailyBonus);
    } catch (e: any) { toast.error(e?.message || 'Не удалось загрузить питомца'); }
  };
  const loadBoard = async () => {
    try { setBoard(await botAPI.petLeaderboard()); } catch { /* ignore */ }
  };
  useEffect(() => { if (user?.id) { void load(); void loadBoard(); } }, [user?.id]);

  const run = async (fn: () => Promise<any>, ok?: string) => {
    setBusy(true);
    try {
      const res = await fn();
      if (res?.name) setPet(res);
      if (res?.dailyBonus) setNotice(res.dailyBonus);
      if (res?.battleText) setNotice(res.battleText);
      else if (res?.message) setNotice(res.message);
      if (ok) toast.success(ok);
      void tracker?.refreshFromServer();
      void loadBoard();
      return res;
    } catch (e: any) {
      toast.error(e?.message || 'Не удалось выполнить действие');
      return null;
    } finally { setBusy(false); }
  };

  const actions = PET_ACTIONS;
  const alive = pet?.alive !== false;

  return (
    <>
      <Heading title="Тамагочи" desc="Питомец живёт отдельно от профиля: здесь уход, прокачка, бои и рейтинг. В профиле другие видят только карточку питомца." />
      {notice && (
        <div className="cv-card"><div className="cv-card__pad" style={{ whiteSpace: 'pre-wrap', fontSize: 13 }}>{notice}</div></div>
      )}
      {!pet ? (
        <div className="cv-card">
          <div className="cv-card__header">Завести питомца</div>
          <div className="cv-card__pad" style={{ display: 'grid', gap: 12 }}>
            <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fill, minmax(115px, 1fr))', gap: 6 }}>
              {[
                ['cat', 'Котик', '🐱'], ['dog', 'Собачка', '🐶'], ['fox', 'Лисёнок', '🦊'],
                ['panda', 'Панда', '🐼'], ['dragon', 'Дракончик', '🐉'], ['rabbit', 'Зайчик', '🐰'],
                ['penguin', 'Пингвин', '🐧'], ['turtle', 'Черепашка', '🐢'], ['parrot', 'Попугай', '🦜'], ['snake', 'Змейка', '🐍'],
              ].map(([id, label, emoji]) => (
                <button key={id} type="button" className={`cv-btn cv-btn--sm ${species === id ? 'cv-btn--primary' : 'cv-btn--soft'}`} aria-pressed={species === id} onClick={() => setSpecies(id)}>
                  {emoji} {label}
                </button>
              ))}
            </div>
            <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
              <input className="cv-input" style={{ maxWidth: 240 }} value={name} onChange={(e) => setName(e.target.value)} placeholder="Имя питомца (2–24 символа)" maxLength={24} />
              <button type="button" className="cv-btn cv-btn--primary" disabled={busy} onClick={() => void run(() => botAPI.adoptPet(species, name), 'Питомец заведён!')}>Завести питомца</button>
            </div>
          </div>
        </div>
      ) : (
        <>
          <div className="cv-card">
            <div className="cv-card__hoverless cv-card__pad" style={{ display: 'grid', gap: 14 }}>
              <div style={{ display: 'flex', alignItems: 'center', gap: 14 }}>
                <div style={{ width: 68, height: 68, borderRadius: 20, display: 'grid', placeItems: 'center', fontSize: 36, background: 'color-mix(in srgb, var(--cv-accent) 14%, var(--cv-surface-2, transparent))', border: '1px solid var(--cv-border)' }}>{pet.emoji || '🐾'}</div>
                <div style={{ flex: 1, minWidth: 0 }}>
                  <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
                    <strong style={{ fontSize: 18 }}>{pet.name}</strong>
                    <span className="cv-role-pill">{pet.speciesName || pet.species} · ур. {pet.level} ({pet.stage})</span>
                  </div>
                  <div style={{ fontSize: 13, color: 'var(--cv-text-2)', marginTop: 4 }}>
                    {pet.mood} · {pet.healthStatus} {pet.sick ? `(${pet.sick})` : ''}
                  </div>
                  <div style={{ fontSize: 12.5, color: 'var(--cv-text-3)', marginTop: 2 }}>
                    ⭐ Опыт {pet.xp}/{pet.nextLevelXp} · ⚔️ Бои {pet.wins}/{pet.losses} · 🍀 Рейтинг {pet.rating} · 🪙 {pet.coins}
                  </div>
                </div>
              </div>
              {alive ? (
                <>
                  <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(170px, 1fr))', gap: 10 }}>
                    <PetStatBar label="🍖 Сытость" value={pet.food ?? pet.hunger ?? 0} />
                    <PetStatBar label="🎾 Настроение" value={pet.fun ?? pet.happiness ?? 0} />
                    <PetStatBar label="🧼 Чистота" value={pet.clean ?? 0} />
                    <PetStatBar label="⚡ Силы" value={pet.energy ?? 0} />
                    <PetStatBar label="❤️ Здоровье" value={pet.health ?? 0} />
                  </div>
                  {(pet.vacationLeft ?? 0) > 0 && (
                    <div style={{ fontSize: 13 }}>🏖 На передержке ещё {Math.ceil(pet.vacationLeft / 3600)} ч — статы не убывают.</div>
                  )}
                  <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
                    {actions.map(([action, label]) => (
                      <button key={action} type="button" className="cv-btn cv-btn--soft cv-btn--sm" disabled={busy || (pet.cooldowns?.[action] ?? 0) > 0}
                        onClick={() => void run(() => botAPI.petAction(action))}>
                        {label}{(pet.cooldowns?.[action] ?? 0) > 0 ? ` · ${Math.ceil(pet.cooldowns[action] / 60)} мин` : ''}
                      </button>
                    ))}
                  </div>
                </>
              ) : (
                <div style={{ fontSize: 13, color: 'var(--cv-text-2)' }}>Питомец ушёл. Можно завести нового — кнопка ниже заменит запись.</div>
              )}
              <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap', alignItems: 'center' }}>
                <input className="cv-input" style={{ maxWidth: 220 }} value={rename} onChange={(e) => setRename(e.target.value)} placeholder="Новое имя" maxLength={24} />
                <button type="button" className="cv-btn cv-btn--soft cv-btn--sm" disabled={busy || rename.trim().length < 2} onClick={() => void run(() => botAPI.renamePet(rename.trim()), 'Имя изменено').then((r) => { if (r) setRename(''); })}>Переименовать</button>
                {!alive && (
                  <>
                    <select className="cv-input" style={{ maxWidth: 160 }} value={species} onChange={(e) => setSpecies(e.target.value)}>
                      {[['cat', '🐱 Котик'], ['dog', '🐶 Собачка'], ['fox', '🦊 Лисёнок'], ['panda', '🐼 Панда'], ['dragon', '🐉 Дракончик'], ['rabbit', '🐰 Зайчик'], ['penguin', '🐧 Пингвин'], ['turtle', '🐢 Черепашка'], ['parrot', '🦜 Попугай'], ['snake', '🐍 Змейка']].map(([id, label]) => <option key={id} value={id}>{label}</option>)}
                    </select>
                    <input className="cv-input" style={{ maxWidth: 180 }} value={name} onChange={(e) => setName(e.target.value)} placeholder="Имя нового питомца" maxLength={24} />
                    <button type="button" className="cv-btn cv-btn--primary cv-btn--sm" disabled={busy} onClick={() => void run(() => botAPI.adoptPet(species, name), 'Новый питомец заведён')}>Завести нового</button>
                  </>
                )}
              </div>
            </div>
          </div>

          {alive && (
            <div className="cv-card">
              <div className="cv-card__header">Бои и рейтинг</div>
              <div className="cv-card__pad" style={{ display: 'grid', gap: 10 }}>
                <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap', alignItems: 'center' }}>
                  <button type="button" className="cv-btn cv-btn--primary cv-btn--sm" disabled={busy} onClick={() => void run(() => botAPI.rankedPetBattle(), 'Бой завершён')}>⚔️ Рейтинговый бой</button>
                  <input className="cv-input" style={{ maxWidth: 200 }} value={target} onChange={(e) => setTarget(e.target.value)} placeholder="Ник соперника (@username)" />
                  <button type="button" className="cv-btn cv-btn--soft cv-btn--sm" disabled={busy || !target.trim()} onClick={() => void run(() => botAPI.battlePet(target.trim()), 'Бой завершён')}>Вызвать на бой</button>
                </div>
                {board?.entries?.length > 0 && (
                  <div style={{ display: 'grid', gap: 4 }}>
                    <div style={{ fontSize: 13, fontWeight: 600 }}>🏆 Рейтинг питомцев</div>
                    {board.entries.map((row: any, index: number) => (
                      <div key={row.userId} style={{ display: 'flex', gap: 8, fontSize: 12.5, padding: '4px 0', borderBottom: '1px solid var(--cv-border)' }}>
                        <span style={{ width: 22, color: 'var(--cv-text-3)' }}>{index + 1}.</span>
                        <span>{row.emoji} {row.name}</span>
                        <span style={{ color: 'var(--cv-text-3)' }}>· {row.owner} · ур. {row.level} · бои {row.wins}/{row.losses}</span>
                        <span style={{ marginLeft: 'auto', fontWeight: 600 }}>{row.rating}</span>
                      </div>
                    ))}
                  </div>
                )}
              </div>
            </div>
          )}
        </>
      )}
    </>
  );
}

// ---------- Profile ----------
function ProfileSection() {
  const { user, refreshUser } = useAuth();
  const [displayName, setDisplayName] = useState(user?.display_name || '');
  const [statusText, setStatusText] = useState(user?.status_text || '');
  const [saving, setSaving] = useState(false);
  const [uploading, setUploading] = useState(false);
  const [appearanceSaving, setAppearanceSaving] = useState(false);
  const [birthday, setBirthday] = useState('');
  const [profilePet, setProfilePet] = useState<any>(null);
  const fileRef = useRef<HTMLInputElement>(null);
  const appearance = parseProfileAppearance(user?.settings || {});
  const nicknameColor = appearance.nicknameColor;
  const avatarFrame = appearance.avatarFrame || 'none';

  const saveAppearance = async (patch: { nicknameColor?: string | null; avatarFrame?: string | null }) => {
    setAppearanceSaving(true);
    try {
      await usersAPI.updateAppearance({
        nicknameColor: patch.nicknameColor !== undefined ? patch.nicknameColor : (nicknameColor ?? null),
        avatarFrame: patch.avatarFrame !== undefined ? patch.avatarFrame : avatarFrame,
      });
      await refreshUser();
      toast.success('Оформление профиля обновлено');
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось сохранить оформление');
    } finally {
      setAppearanceSaving(false);
    }
  };

  useEffect(() => {
    setDisplayName(user?.display_name || '');
    setStatusText(user?.status_text || '');
  }, [user?.id, user?.display_name, user?.status_text]);

  useEffect(() => {
    if (!user?.id) return;
    let cancelled = false;
    botAPI.profile().then((p: any) => {
      if (cancelled) return;
      setBirthday(p?.birthday || '');
    }).catch(() => undefined);
    botAPI.userPet(user.id).then((p: any) => {
      if (!cancelled) setProfilePet(p?.name ? p : null);
    }).catch(() => { if (!cancelled) setProfilePet(null); });
    return () => { cancelled = true; };
  }, [user?.id]);

  const saveBirthday = async (patch: { birthday?: string }) => {
    try {
      const updated = await botAPI.updateProfile(patch);
      setBirthday(updated?.birthday || '');
      toast.success('День рождения сохранён');
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось сохранить день рождения');
    }
  };

  const save = async () => {
    if (!displayName.trim()) { toast.error('Имя не может быть пустым'); return; }
    setSaving(true);
    try {
      await roomsAPI.updateMe({ displayName: displayName.trim(), statusText: statusText.trim() });
      await refreshUser();
      toast.success('Профиль сохранён');
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось сохранить профиль');
    } finally {
      setSaving(false);
    }
  };

  const upload = async (file?: File | null) => {
    if (!file) return;
    if (!file.type.startsWith('image/')) { toast.error('Выберите изображение'); return; }
    if (file.size > 5 * 1024 * 1024) { toast.error('Аватар не больше 5 МБ'); return; }
    setUploading(true);
    try {
      await usersAPI.uploadAvatar(file);
      await refreshUser();
      toast.success('Аватар обновлён');
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось загрузить аватар');
    } finally {
      setUploading(false);
      if (fileRef.current) fileRef.current.value = '';
    }
  };

  return (
    <>
      <Heading title="Мой профиль" desc="Так вас видят другие пользователи Конверт" />
      <div className="cv-card">
        <div className="cv-avatar-editor">
          <CvAvatar name={displayName || user?.username} src={user?.avatar_url} seed={user?.id} size="lg" frame={appearance.avatarFrame} />
          <div className="cv-avatar-editor__meta">
            <div className="cv-avatar-editor__name" style={{ color: nicknameColor || undefined }}>{displayName || user?.username}</div>
            <div className="cv-avatar-editor__sub">@{user?.username} · {roleLabel(user?.role)}</div>
          </div>
          <input ref={fileRef} type="file" accept="image/png,image/jpeg,image/webp,image/gif" hidden onChange={(e) => upload(e.target.files?.[0])} />
          <button type="button" className="cv-btn cv-btn--soft cv-btn--sm" onClick={() => fileRef.current?.click()} disabled={uploading}>
            <IconCamera size={15} /> {uploading ? 'Загрузка…' : 'Изменить'}
          </button>
        </div>
      </div>
      <div className="cv-card">
        <div className="cv-card__header">Оформление профиля</div>
        <div className="cv-card__pad" style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
          <div className="cv-appearance-preview">
            <CvAvatar name={displayName || user?.username} src={user?.avatar_url} seed={user?.id} size="lg" frame={appearance.avatarFrame} />
            <div>
              <div className="cv-appearance-name" style={{ color: nicknameColor || undefined }}>{displayName || user?.username}</div>
              <div className="cv-appearance-hint">Цвет ника и рамка аватарки видны в чатах, списке чатов и профиле</div>
            </div>
          </div>
          <div>
            <div className="cv-field__label" style={{ marginBottom: 4 }}>Цвет ника</div>
            <div className="cv-swatch-row">
              {NICKNAME_COLOR_OPTIONS.map((option) => {
                const active = (option.hex || null) === (nicknameColor || null);
                return (
                  <button
                    key={option.label}
                    type="button"
                    title={option.label}
                    aria-label={option.label}
                    aria-pressed={active}
                    disabled={appearanceSaving}
                    className={`cv-color-swatch ${option.hex ? '' : 'cv-color-swatch--auto'} ${active ? 'is-active' : ''}`}
                    style={option.hex ? { background: option.hex } : undefined}
                    onClick={() => void saveAppearance({ nicknameColor: option.hex })}
                  >
                    {option.hex ? '' : 'A'}
                  </button>
                );
              })}
            </div>
          </div>
          <div>
            <div className="cv-field__label" style={{ marginBottom: 4 }}>Рамка аватарки</div>
            <div className="cv-frame-row">
              {AVATAR_FRAME_OPTIONS.map((option) => {
                const active = avatarFrame === option.id;
                return (
                  <button
                    key={option.id}
                    type="button"
                    disabled={appearanceSaving}
                    className={`cv-frame-option ${active ? 'is-active' : ''}`}
                    aria-pressed={active}
                    onClick={() => void saveAppearance({ avatarFrame: option.id })}
                  >
                    <CvAvatar name={displayName || user?.username} src={user?.avatar_url} seed={user?.id} size="sm" frame={option.id === 'none' ? undefined : option.id} />
                    <span>{option.label}</span>
                  </button>
                );
              })}
            </div>
          </div>
        </div>
      </div>
      {profilePet?.name && (
        <div className="cv-card">
          <div className="cv-card__header">Питомец</div>
          <div className="cv-card__pad">
            <div style={{ display: 'flex', alignItems: 'center', gap: 14 }}>
              <div style={{ width: 58, height: 58, borderRadius: 18, display: 'grid', placeItems: 'center', fontSize: 30, flexShrink: 0, background: 'color-mix(in srgb, var(--cv-accent) 14%, var(--cv-surface-2, transparent))', border: '1px solid var(--cv-border)' }}>{profilePet.emoji || '🐾'}</div>
              <div style={{ minWidth: 0, flex: 1 }}>
                <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
                  <strong style={{ fontSize: 16 }}>{profilePet.name}</strong>
                  <span className="cv-role-pill">{profilePet.speciesName || profilePet.species} · ур. {profilePet.level ?? 1}</span>
                  {profilePet.stage && <span style={{ fontSize: 12, color: 'var(--cv-text-3)' }}>{profilePet.stage}</span>}
                </div>
                <div style={{ display: 'flex', alignItems: 'center', gap: 12, flexWrap: 'wrap', marginTop: 6, fontSize: 12.5, color: 'var(--cv-text-2)' }}>
                  <span>{profilePet.healthStatus || profilePet.mood || 'Состояние неизвестно'}</span>
                  <span>🍀 Рейтинг: <b style={{ color: 'var(--cv-text)' }}>{profilePet.rating ?? 0}</b></span>
                  <span>⚔️ Бои: {profilePet.wins ?? 0} / {profilePet.losses ?? 0}</span>
                </div>
              </div>
            </div>
            <div style={{ marginTop: 8 }}>
              <button type="button" className="cv-btn cv-btn--soft cv-btn--sm" onClick={() => window.dispatchEvent(new CustomEvent('convert:settings-section', { detail: 'tamagotchi' }))}>Открыть тамагочи</button>
            </div>
          </div>
        </div>
      )}
      <div className="cv-card">
        <div className="cv-card__header">День рождения</div>
        <div className="cv-card__pad" style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
          <div className="cv-field">
            <label className="cv-field__label" htmlFor="st-birthday">День рождения</label>
            <div style={{ display: 'flex', gap: 8 }}>
              <input
                id="st-birthday"
                className="cv-input"
                value={birthday}
                maxLength={5}
                placeholder="ДД.ММ"
                onChange={(e) => setBirthday(e.target.value.replace(/[^0-9.]/g, '').slice(0, 5))}
              />
              <button type="button" className="cv-btn cv-btn--primary cv-btn--sm" onClick={() => void saveBirthday({ birthday })}>
                Сохранить
              </button>
            </div>
            <span className="cv-field__hint">Нужен для поздравлений в чатах. Настройка поздравлений — в разделе «Конфиденциальность».</span>
          </div>
        </div>
      </div>
      <div className="cv-card">
        <div className="cv-card__header">Личные данные</div>
        <div className="cv-card__pad" style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
          <div className="cv-field">
            <label className="cv-field__label" htmlFor="st-name">Отображаемое имя</label>
            <input id="st-name" className="cv-input" value={displayName} maxLength={64} onChange={(e) => setDisplayName(e.target.value)} placeholder="Как вас называть" />
          </div>
          <div className="cv-field">
            <label className="cv-field__label" htmlFor="st-username">Имя пользователя</label>
            <input id="st-username" className="cv-input" value={`@${user?.username || ''}`} disabled />
            <span className="cv-field__hint">Логин используется в ссылках и упоминаниях через @ и пока не изменяется.</span>
          </div>
          <div className="cv-field">
            <label className="cv-field__label" htmlFor="st-status">Статус</label>
            <input id="st-status" className="cv-input" value={statusText} maxLength={100} onChange={(e) => setStatusText(e.target.value)} placeholder="Например: «На связи до 18:00»" />
          </div>
          <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
            <button type="button" className="cv-btn cv-btn--ghost" onClick={() => { setDisplayName(user?.display_name || ''); setStatusText(user?.status_text || ''); }}>Сбросить</button>
            <button type="button" className="cv-btn cv-btn--primary" onClick={save} disabled={saving}>{saving ? 'Сохраняем…' : 'Сохранить'}</button>
          </div>
        </div>
      </div>
    </>
  );
}

function roleLabel(role?: string) {
  if (role === 'admin') return 'Администратор';
  if (role === 'moderator') return 'Модератор';
  if (role === 'vip') return 'VIP';
  return 'Участник';
}

// ---------- Account ----------
function AccountSection() {
  const { user, signout } = useAuth();
  const [email, setEmail] = useState(user?.email || '');
  const [password, setPassword] = useState('');
  const [saving, setSaving] = useState(false);
  const dirty = email.trim().toLowerCase() !== (user?.email || '').toLowerCase();

  const changeEmail = async () => {
    if (!dirty) return;
    if (!password) { toast.error('Введите пароль для подтверждения'); return; }
    setSaving(true);
    try {
      await usersAPI.changeEmail(email.trim(), password);
      setPassword('');
      toast.success('Email изменён');
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось изменить email');
    } finally {
      setSaving(false);
    }
  };

  return (
    <>
      <Heading title="Аккаунт" desc="Электронная почта и управление сеансом" />
      <div className="cv-card">
        <div className="cv-card__header">Электронная почта</div>
        <div className="cv-card__pad" style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
          <div className="cv-field">
            <label className="cv-field__label" htmlFor="st-email">Email</label>
            <input id="st-email" type="email" className="cv-input" value={email} onChange={(e) => setEmail(e.target.value)} autoComplete="email" />
          </div>
          <div className="cv-field">
            <label className="cv-field__label" htmlFor="st-email-pass">Текущий пароль</label>
            <input id="st-email-pass" type="password" className="cv-input" value={password} onChange={(e) => setPassword(e.target.value)} autoComplete="current-password" placeholder="Нужен для подтверждения смены email" />
          </div>
          <div style={{ display: 'flex', justifyContent: 'flex-end' }}>
            <button type="button" className="cv-btn cv-btn--primary" onClick={changeEmail} disabled={saving || !dirty || !password}>{saving ? 'Сохраняем…' : 'Изменить email'}</button>
          </div>
        </div>
      </div>
      <div className="cv-card cv-card--danger">
        <div className="cv-card__header">Сеанс</div>
        <Row title="Выйти из аккаунта" desc="Сессия будет отозвана на этом устройстве. Локальные настройки интерфейса сохранятся.">
          <button type="button" className="cv-btn cv-btn--danger cv-btn--sm" onClick={() => signout()}><LogOut size={15} /> Выйти</button>
        </Row>
      </div>
      <p className="cv-field__hint">Аккаунт создан {user?.created_at ? new Date(user.created_at).toLocaleDateString('ru-RU', { day: 'numeric', month: 'long', year: 'numeric' }) : '—'}.</p>
    </>
  );
}

// ---------- Privacy (persisted on the server in profiles) ----------
function PrivacySection() {
  const { user, refreshUser } = useAuth();
  const [lastSeen, setLastSeen] = useState(user?.privacy_last_seen || 'everyone');
  const [profile, setProfile] = useState(user?.privacy_profile || 'everyone');
  const [receipts, setReceipts] = useState(user?.privacy_read_receipts !== false);
  const [birthdayGreetings, setBirthdayGreetings] = useState(true);
  const [birthdaySaving, setBirthdaySaving] = useState(false);
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    setLastSeen(user?.privacy_last_seen || 'everyone');
    setProfile(user?.privacy_profile || 'everyone');
    setReceipts(user?.privacy_read_receipts !== false);
    if (user?.id) {
      botAPI.profile().then((p: any) => setBirthdayGreetings(p?.birthdayGreetings !== false)).catch(() => undefined);
    }
  }, [user?.id]);

  const saveBirthdayGreetings = async (next: boolean) => {
    setBirthdayGreetings(next);
    setBirthdaySaving(true);
    try {
      const updated = await botAPI.updateProfile({ birthdayGreetings: next });
      setBirthdayGreetings(updated?.birthdayGreetings !== false);
      toast.success(next ? 'Поздравления с днём рождения включены' : 'Поздравления с днём рождения отключены');
    } catch (err: any) {
      setBirthdayGreetings(!next);
      toast.error(err?.message || 'Не удалось сохранить настройку');
    } finally {
      setBirthdaySaving(false);
    }
  };

  const save = async (patch: Record<string, unknown>) => {
    setSaving(true);
    try {
      await roomsAPI.updateMe(patch as any);
      await refreshUser();
      toast.success('Настройки приватности сохранены');
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось сохранить настройки');
      setLastSeen(user?.privacy_last_seen || 'everyone');
      setProfile(user?.privacy_profile || 'everyone');
      setReceipts(user?.privacy_read_receipts !== false);
    } finally {
      setSaving(false);
    }
  };

  const audience = [
    { value: 'everyone', label: 'Все' },
    { value: 'contacts', label: 'Контакты' },
    { value: 'nobody', label: 'Никто' },
  ];

  return (
    <>
      <Heading title="Конфиденциальность" desc="Настройки сохраняются в вашем профиле на сервере" />
      <div className="cv-card">
        <div className="cv-card__header">Кто видит</div>
        <Row title="Время посещения" desc="Когда вы были в сети: «в сети» или «был(а) недавно»">
          <CvSegmented value={lastSeen as any} options={audience} label="Кто видит время посещения" onChange={(value) => { setLastSeen(value); if (!saving) save({ privacyLastSeen: value }); }} />
        </Row>
        <Row title="Профиль" desc="Отображаемое имя, аватар и статус в поиске и общих чатах">
          <CvSegmented value={profile as any} options={audience} label="Кто видит профиль" onChange={(value) => { setProfile(value); if (!saving) save({ privacyProfile: value }); }} />
        </Row>
      </div>
      <div className="cv-card">
        <div className="cv-card__header">Сообщения</div>
        <Row title="Поздравлять с днём рождения" desc="Показывать поздравление в групповых чатах, где включены дни рождения">
          <CvSwitch checked={birthdayGreetings} label="Поздравлять с днём рождения" onChange={(next) => { if (!birthdaySaving) void saveBirthdayGreetings(next); }} />
        </Row>
        <Row title="Отчёты о прочтении" desc="Если отключить, вы не будете отправлять отметки о прочтении. Собеседники по-прежнему видят доставку.">
          <CvSwitch checked={receipts} label="Отчёты о прочтении" onChange={(next) => { setReceipts(next); save({ privacyReadReceipts: next }); }} />
        </Row>
      </div>
      <div className="cv-card">
        <div className="cv-card__pad">
          <div className="cv-field__hint">
            Блокировка пользователей доступна из их профиля. Публичные чаты видны всем, приватные и групповые — только участникам.
            Личные и групповые сообщения по умолчанию шифруются на устройствах (E2EE); публичные каналы и опросы передаются открыто.
          </div>
        </div>
      </div>
    </>
  );
}

// ---------- Security ----------
function SecuritySection() {
  const [current, setCurrent] = useState('');
  const [next, setNext] = useState('');
  const [confirm, setConfirm] = useState('');
  const [showCurrent, setShowCurrent] = useState(false);
  const [showNext, setShowNext] = useState(false);
  const [showConfirm, setShowConfirm] = useState(false);
  const [saving, setSaving] = useState(false);
  const [totpEnabled, setTotpEnabled] = useState<boolean | null>(null);
  const [totpSetup, setTotpSetup] = useState<{ secret: string; otpauthUri: string; qrPngBase64: string } | null>(null);
  const [totpCode, setTotpCode] = useState('');
  const [totpBusy, setTotpBusy] = useState(false);
  const [totpError, setTotpError] = useState<string | null>(null);
  const [totpMessage, setTotpMessage] = useState<string | null>(null);
  const [historyPassword, setHistoryPassword] = useState('');
  const [historyBusy, setHistoryBusy] = useState(false);
  const [historyMessage, setHistoryMessage] = useState<string | null>(null);

  const unlockHistory = async (event: React.FormEvent) => {
    event.preventDefault();
    if (!historyPassword) return;
    setHistoryBusy(true); setHistoryMessage(null);
    try {
      const synced = await unlockKeyHistory(historyPassword);
      setHistoryPassword('');
      if (synced) {
        setHistoryMessage('История расшифрована');
        toast.success('История сообщений расшифрована');
      } else {
        setHistoryMessage('Ключи резервной копии недоступны для этого пароля');
        toast.error('Не удалось расшифровать резервную копию ключей');
      }
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось проверить пароль');
    } finally {
      setHistoryBusy(false);
    }
  };

  useEffect(() => {
    authAPI.totpStatus().then(setTotpEnabled).catch(() => setTotpEnabled(false));
  }, []);

  const beginTotp = async () => {
    setTotpBusy(true); setTotpError(null); setTotpMessage(null);
    try { setTotpSetup(await authAPI.totpSetup()); }
    catch (err: any) { setTotpError(err?.message || 'Не удалось начать настройку 2FA'); }
    finally { setTotpBusy(false); }
  };

  const confirmTotp = async () => {
    if (totpCode.trim().length !== 6) { setTotpError('Введите 6-значный код'); return; }
    setTotpBusy(true); setTotpError(null); setTotpMessage(null);
    try {
      await authAPI.totpConfirm(totpCode.trim());
      setTotpEnabled(true); setTotpSetup(null); setTotpCode('');
      setTotpMessage('Двухфакторная аутентификация включена');
      toast.success('2FA включена');
    } catch (err: any) { setTotpError(err?.message || 'Неверный код'); }
    finally { setTotpBusy(false); }
  };

  const disableTotp = async () => {
    if (totpCode.trim().length !== 6) { setTotpError('Введите 6-значный код'); return; }
    setTotpBusy(true); setTotpError(null); setTotpMessage(null);
    try {
      await authAPI.totpDisable(totpCode.trim());
      setTotpEnabled(false); setTotpCode('');
      setTotpMessage('Двухфакторная аутентификация отключена');
      toast.success('2FA отключена');
    } catch (err: any) { setTotpError(err?.message || 'Неверный код'); }
    finally { setTotpBusy(false); }
  };

  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    if (next.length < 8) { toast.error('Новый пароль — минимум 8 символов'); return; }
    if (next !== confirm) { toast.error('Пароли не совпадают'); return; }
    if (next === current) { toast.error('Новый пароль должен отличаться от текущего'); return; }
    setSaving(true);
    try {
      await usersAPI.changePassword(current, next);
      void changeKeyBackupPassword(next);
      setCurrent(''); setNext(''); setConfirm('');
      toast.success('Пароль изменён');
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось изменить пароль');
    } finally {
      setSaving(false);
    }
  };

  return (
    <>
      <Heading title="Безопасность" desc="Пароль и активные сессии" />
      <form className="cv-card" onSubmit={submit}>
        <div className="cv-card__header">Смена пароля</div>
        <div className="cv-card__pad" style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
          <div className="cv-field">
            <label className="cv-field__label" htmlFor="sec-cur">Текущий пароль</label>
            <div style={{ display: 'flex', gap: 8 }}>
              <input id="sec-cur" type={showCurrent ? 'text' : 'password'} className="cv-input" value={current} onChange={(e) => setCurrent(e.target.value)} autoComplete="current-password" required style={{ flex: 1 }} />
              <button type="button" className="cv-btn cv-btn--ghost cv-btn--sm" onClick={() => setShowCurrent((v) => !v)}>{showCurrent ? 'Скрыть' : 'Показать'}</button>
            </div>
          </div>
          <div className="cv-field">
            <label className="cv-field__label" htmlFor="sec-new">Новый пароль</label>
            <div style={{ display: 'flex', gap: 8 }}>
              <input id="sec-new" type={showNext ? 'text' : 'password'} className="cv-input" value={next} onChange={(e) => setNext(e.target.value)} autoComplete="new-password" minLength={8} required style={{ flex: 1 }} />
              <button type="button" className="cv-btn cv-btn--ghost cv-btn--sm" onClick={() => setShowNext((v) => !v)}>{showNext ? 'Скрыть' : 'Показать'}</button>
            </div>
            <span className="cv-field__hint">От 8 до 128 символов. Используйте менеджер паролей.</span>
          </div>
          <div className="cv-field">
            <label className="cv-field__label" htmlFor="sec-confirm">Повторите новый пароль</label>
            <div style={{ display: 'flex', gap: 8 }}>
              <input id="sec-confirm" type={showConfirm ? 'text' : 'password'} className="cv-input" value={confirm} onChange={(e) => setConfirm(e.target.value)} autoComplete="new-password" required style={{ flex: 1 }} />
              <button type="button" className="cv-btn cv-btn--ghost cv-btn--sm" onClick={() => setShowConfirm((v) => !v)}>{showConfirm ? 'Скрыть' : 'Показать'}</button>
            </div>
          </div>
          <div style={{ display: 'flex', justifyContent: 'flex-end' }}>
            <button type="submit" className="cv-btn cv-btn--primary" disabled={saving || !current || !next || !confirm}>{saving ? 'Сохраняем…' : 'Изменить пароль'}</button>
          </div>
        </div>
      </form>
      <form className="cv-card" onSubmit={unlockHistory}>
        <div className="cv-card__header">История сообщений</div>
        <div className="cv-card__pad" style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
          <div className="cv-field__hint">
            Старые сообщения зашифрованы ключами других ваших устройств. Введите пароль от аккаунта,
            чтобы загрузить зашифрованную резервную копию ключей и расшифровать историю на этом устройстве.
          </div>
          {historyMessage && <div className="cv-field__hint" style={{ color: 'var(--cv-success, #1a9c62)' }}>{historyMessage}</div>}
          <div className="cv-field">
            <label className="cv-field__label" htmlFor="history-password">Пароль от аккаунта</label>
            <input id="history-password" type="password" className="cv-input" value={historyPassword}
              onChange={(e) => { setHistoryPassword(e.target.value); setHistoryMessage(null); }}
              autoComplete="current-password" required />
          </div>
          <div style={{ display: 'flex', justifyContent: 'flex-end' }}>
            <button type="submit" className="cv-btn cv-btn--primary" disabled={historyBusy || !historyPassword}>
              {historyBusy ? 'Расшифровываем…' : 'Расшифровать историю'}
            </button>
          </div>
        </div>
      </form>
      <div className="cv-card">
        <div className="cv-card__header">Двухфакторная аутентификация</div>
        <div className="cv-card__pad" style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
          <div className="cv-field__hint">Google Authenticator, Aegis или другое TOTP-приложение. Если 2FA включена, при входе потребуется 6-значный код.</div>
          {totpError && <div className="cv-auth-alert" role="alert"><IconAlert /><span>{totpError}</span></div>}
          {totpMessage && <div className="cv-field__hint" style={{ color: 'var(--cv-success, #1a9c62)' }}>{totpMessage}</div>}
          {totpEnabled === true ? (
            <>
              <div className="cv-field__hint" style={{ color: 'var(--cv-success, #1a9c62)' }}>2FA включена</div>
              <div className="cv-field">
                <label className="cv-field__label" htmlFor="totp-disable-code">Код из приложения для отключения</label>
                <input id="totp-disable-code" className="cv-input" inputMode="numeric" maxLength={6} value={totpCode} onChange={(e) => { setTotpCode(e.target.value.replace(/\D/g, '').slice(0, 6)); setTotpError(null); }} />
              </div>
              <div style={{ display: 'flex', justifyContent: 'flex-end' }}>
                <button type="button" className="cv-btn cv-btn--ghost" onClick={() => void disableTotp()} disabled={totpBusy || totpCode.length !== 6}>Отключить 2FA</button>
              </div>
            </>
          ) : totpSetup ? (
            <>
              <div style={{ display: 'flex', justifyContent: 'center' }}>
                <img src={`data:image/png;base64,${totpSetup.qrPngBase64}`} alt="QR-код для Google Authenticator" width={240} height={240} style={{ borderRadius: 14, background: '#fff', padding: 6 }} />
              </div>
              <div className="cv-field__hint" style={{ wordBreak: 'break-all' }}>Секретный ключ: <code>{totpSetup.secret}</code></div>
              <div className="cv-field">
                <label className="cv-field__label" htmlFor="totp-confirm-code">6-значный код из приложения</label>
                <input id="totp-confirm-code" className="cv-input" inputMode="numeric" maxLength={6} value={totpCode} onChange={(e) => { setTotpCode(e.target.value.replace(/\D/g, '').slice(0, 6)); setTotpError(null); }} />
              </div>
              <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
                <button type="button" className="cv-btn cv-btn--ghost" onClick={() => { setTotpSetup(null); setTotpCode(''); setTotpError(null); }}>Отмена</button>
                <button type="button" className="cv-btn cv-btn--primary" onClick={() => void confirmTotp()} disabled={totpBusy || totpCode.length !== 6}>{totpBusy ? 'Проверяем…' : 'Подтвердить и включить'}</button>
              </div>
            </>
          ) : (
            <div style={{ display: 'flex', justifyContent: 'flex-end' }}>
              <button type="button" className="cv-btn cv-btn--primary" onClick={() => void beginTotp()} disabled={totpBusy || totpEnabled !== false}>{totpBusy ? 'Подготовка…' : 'Подключить 2FA'}</button>
            </div>
          )}
        </div>
      </div>
      <div className="cv-card">
        <div className="cv-card__pad cv-field__hint">
          Пароли хранятся в виде bcrypt-хешей в Supabase Auth и никогда не сохраняются в браузере.
          Активные устройства и отзыв push-токенов — в разделе «Устройства и сеансы».
        </div>
      </div>
    </>
  );
}

// ---------- Notifications ----------
function NotificationsSection() {
  const { prefs, update } = useUiPreferences();
  const [permission, setPermission] = useState<NotificationPermission | 'unsupported'>(
    typeof Notification === 'undefined' ? 'unsupported' : Notification.permission,
  );

  const requestPermission = async () => {
    if (typeof Notification === 'undefined') return;
    const result = await Notification.requestPermission();
    setPermission(result);
    if (result === 'granted') toast.success('Системные уведомления включены');
    else toast.error('Браузер не разрешил уведомления');
  };

  return (
    <>
      <Heading title="Уведомления" desc="Звуки, превью и системные оповещения" />
      <div className="cv-card">
        <Row title="Звук новых сообщений" desc="Короткий сигнал при входящем сообщении, когда вкладка открыта">
          <CvSwitch checked={prefs.sounds} label="Звук новых сообщений" onChange={(v) => update('sounds', v)} />
        </Row>
        <Row title="Показывать текст сообщения" desc="Отключите, чтобы в уведомлениях отображалось только имя отправителя">
          <CvSwitch checked={prefs.messagePreview} label="Показывать текст сообщения" onChange={(v) => update('messagePreview', v)} />
        </Row>
        <Row title="Системные уведомления браузера" desc={permission === 'granted' ? 'Разрешение выдано' : permission === 'denied' ? 'Запрещено в настройках браузера' : permission === 'unsupported' ? 'Не поддерживается этим браузером' : 'Запросите разрешение, чтобы получать уведомления о новых сообщениях'}>
          {permission === 'default' ? (
            <button type="button" className="cv-btn cv-btn--soft cv-btn--sm" onClick={requestPermission}>Разрешить</button>
          ) : (
            <span className={`cv-badge-soft ${permission === 'granted' ? 'is-ok' : ''}`}>{permission === 'granted' ? 'Включены' : permission === 'denied' ? 'Запрещены' : 'Недоступно'}</span>
          )}
        </Row>
      </div>
      <p className="cv-field__hint">Отдельные чаты можно отключить: нажмите правой кнопкой по чату в списке → «Отключить уведомления».</p>
    </>
  );
}

// ---------- Chats ----------
function ChatsSection({ prefs, update }: { prefs: UiPreferences; update: <K extends keyof UiPreferences>(k: K, v: UiPreferences[K]) => void }) {
  return (
    <>
      <Heading title="Чаты" desc="Поведение ввода, медиа и списка переписок" />
      <div className="cv-card">
        <div className="cv-card__header">Ввод сообщений</div>
        <Row title="Отправка по Enter" desc={prefs.enterToSend ? 'Enter отправляет, Shift+Enter переносит строку' : 'Enter переносит строку, Ctrl/⌘+Enter отправляет'}>
          <CvSwitch checked={prefs.enterToSend} label="Отправка по Enter" onChange={(v) => update('enterToSend', v)} />
        </Row>
      </div>
      <div className="cv-card">
        <div className="cv-card__header">Медиа</div>
        <Row title="Автозагрузка медиа" desc="Загружать изображения и файлы при открытии чата. При отключении медиа открывается по нажатию.">
          <CvSwitch checked={prefs.autoDownloadMedia} label="Автозагрузка медиа" onChange={(v) => update('autoDownloadMedia', v)} />
        </Row>
        <Row title="Автовоспроизведение видео" desc="Запускать видео без звука при появлении на экране">
          <CvSwitch checked={prefs.autoplayVideo} label="Автовоспроизведение видео" onChange={(v) => update('autoplayVideo', v)} />
        </Row>
      </div>
      <div className="cv-card">
        <div className="cv-card__header">Список чатов</div>
        <Row title="Компактный список" desc="Меньше отступов между чатами — больше диалогов на экране">
          <CvSwitch checked={prefs.compactChats} label="Компактный список" onChange={(v) => update('compactChats', v)} />
        </Row>
        <Row title="Показывать статус «в сети»" desc="Зелёный индикатор и время последнего посещения в списке и шапке чата">
          <CvSwitch checked={prefs.showOnlineStatus} label="Показывать статус в сети" onChange={(v) => update('showOnlineStatus', v)} />
        </Row>
      </div>
    </>
  );
}

// ---------- Appearance ----------
function AppearanceSection({
  theme, resolvedTheme, setTheme, backdrop, setBackdrop, prefs, update, reset,
}: {
  theme: string; resolvedTheme: string; setTheme: (t: any) => void;
  backdrop: string; setBackdrop: (b: any) => void;
  prefs: UiPreferences; update: <K extends keyof UiPreferences>(k: K, v: UiPreferences[K]) => void; reset: () => void;
}) {
  const { tracker } = useAchievements();
  const chooseTheme = (next: any) => { setTheme(next); void tracker?.checkCustomTheme(); };
  const chooseBackdrop = (next: any) => { setBackdrop(next); void tracker?.checkCustomTheme(); };
  const themeIcon = (value: string) => value === 'light' ? <IconSun /> : value === 'dark' ? <IconMoon /> : <IconMonitor />;
  return (
    <>
      <Heading title="Внешний вид" desc="Тема, размер текста, обои и анимации" />
      <div className="cv-card">
        <div className="cv-card__header">Тема · сейчас {resolvedTheme === 'dark' ? 'тёмная' : 'светлая'}</div>
        <div className="cv-choice-grid">
          {themes.map((option) => (
            <button key={option.value} type="button" className={`cv-choice ${theme === option.value ? 'is-active' : ''}`} onClick={() => chooseTheme(option.value)} aria-pressed={theme === option.value}>
              {theme === option.value && <Check className="cv-choice__check" />}
              <span className={`cv-swatch cv-swatch--${option.value}`} />
              <span className="cv-choice__label" style={{ display: 'flex', alignItems: 'center', gap: 6 }}>{themeIcon(option.value)}{option.label}</span>
              <span className="cv-choice__hint">{option.hint}</span>
            </button>
          ))}
        </div>
      </div>
      <div className="cv-card">
        <div className="cv-card__header">Фон приложения</div>
        <div className="cv-backdrop-grid">
          {backdrops.map((option) => (
            <button
              key={option.value}
              type="button"
              className={`cv-backdrop-card ${backdrop === option.value ? 'is-active' : ''}`}
              aria-pressed={backdrop === option.value}
              onClick={() => chooseBackdrop(option.value)}
            >
              <span className="cv-backdrop-card__preview" data-backdrop={option.value} />
              {backdrop === option.value && <span className="cv-backdrop-card__check"><Check className="w-3.5 h-3.5" /></span>}
              <span className="cv-backdrop-card__label">{option.label}</span>
              <span className="cv-backdrop-card__hint">{option.hint}</span>
            </button>
          ))}
        </div>
      </div>
      <div className="cv-card">
        <div className="cv-card__header">Читаемость</div>
        <Row title="Размер текста сообщений">
          <CvSegmented value={prefs.messageTextSize} label="Размер текста сообщений" onChange={(v) => update('messageTextSize', v)} options={[{ value: 'sm', label: 'Мелкий' }, { value: 'md', label: 'Обычный' }, { value: 'lg', label: 'Крупный' }]} />
        </Row>
        <Row title="Масштаб интерфейса" desc="Влияет на все панели и списки">
          <CvSegmented value={prefs.uiScale} label="Масштаб интерфейса" onChange={(v) => update('uiScale', v)} options={[{ value: 'compact', label: 'Компактный' }, { value: 'normal', label: 'Обычный' }, { value: 'large', label: 'Крупный' }]} />
        </Row>
      </div>
      <div className="cv-card">
        <div className="cv-card__header">Обои чатов</div>
        <div className="cv-choice-grid" style={{ gridTemplateColumns: 'repeat(4, 1fr)' }}>
          {([
            ['plain', 'Минимализм', 'radial-gradient(60% 50% at 50% 30%, rgba(113,59,255,.12), transparent 70%), #f5f6fa'],
            ['dots', 'Точки', 'radial-gradient(circle at 1px 1px, rgba(23,25,39,.18) 1px, transparent 0) 0 0 / 9px 9px, #f5f6fa'],
            ['glow', 'Сияние', 'radial-gradient(55% 50% at 15% 10%, #8b55ff, transparent 70%), radial-gradient(50% 45% at 90% 90%, #2785ff, transparent 70%), #11131c'],
            ['paper', 'Линии', 'repeating-linear-gradient(0deg, #f5f6fa 0 9px, #e6e8f0 9px 10px)'],
          ] as [UiPreferences['wallpaper'], string, string][]).map(([value, label, bg]) => (
            <button key={value} type="button" className={`cv-choice ${prefs.wallpaper === value ? 'is-active' : ''}`} onClick={() => update('wallpaper', value)} aria-pressed={prefs.wallpaper === value}>
              {prefs.wallpaper === value && <Check className="cv-choice__check" />}
              <span className="cv-swatch" style={{ background: bg }} />
              <span className="cv-choice__label" style={{ fontSize: 12.5 }}>{label}</span>
            </button>
          ))}
        </div>
      </div>
      <div className="cv-card">
        <div className="cv-card__header">Движение</div>
        <Row title="Анимации интерфейса" desc="Плавные переходы, появление сообщений и меню. Системная настройка «Уменьшить движение» всегда учитывается.">
          <CvSwitch checked={prefs.animations} label="Анимации интерфейса" onChange={(v) => update('animations', v)} />
        </Row>
      </div>
      <div>
        <button type="button" className="cv-btn cv-btn--ghost cv-btn--sm" onClick={() => { reset(); toast.success('Настройки внешнего вида сброшены'); }}>Сбросить настройки внешнего вида</button>
      </div>
    </>
  );
}

// ---------- Language ----------
function LanguageSection() {
  return (
    <>
      <Heading title="Язык" desc="Язык интерфейса Конверт" />
      <div className="cv-card">
        <div className="cv-avatar-editor" style={{ paddingTop: 14 }}>
          <CvAvatar name="RU" seed="lang-ru" size="sm" />
          <div className="cv-avatar-editor__meta">
            <div className="cv-avatar-editor__name" style={{ fontSize: 14 }}>Русский</div>
            <div className="cv-avatar-editor__sub">Основной язык интерфейса</div>
          </div>
          <span className="cv-badge-soft is-ok">Выбран</span>
        </div>
      </div>
      <p className="cv-field__hint">
        Сейчас интерфейс доступен только на русском языке. Другие языки не переведены, поэтому переключатель не добавляется:
        мы не показываем неработающие настройки.
      </p>
    </>
  );
}

// ---------- Devices ----------
interface DeviceItem { id: string; platform: string; deviceName?: string; hasPushToken: boolean; lastSeenAt: string; createdAt: string; }

function DevicesSection() {
  const [devices, setDevices] = useState<DeviceItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const load = async () => {
    setLoading(true);
    setError(null);
    try {
      const res = await usersAPI.getDevices();
      setDevices(res.devices);
    } catch (err: any) {
      setError(err?.message || 'Не удалось загрузить устройства');
    } finally {
      setLoading(false);
    }
  };
  useEffect(() => { load(); }, []);

  const registerThis = async () => {
    setBusy(true);
    try {
      await usersAPI.registerDevice('web', describeWebDevice());
      toast.success('Это устройство обновлено в списке');
      await load();
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось зарегистрировать устройство');
    } finally {
      setBusy(false);
    }
  };

  const remove = async (device: DeviceItem) => {
    if (!window.confirm(`Удалить устройство «${device.deviceName || device.platform}»? Push-уведомления на него перестанут приходить.`)) return;
    try {
      await usersAPI.removeDevice(device.id);
      setDevices((prev) => prev.filter((d) => d.id !== device.id));
      toast.success('Устройство удалено');
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось удалить устройство');
    }
  };

  const platformIcon = (p: string) => p === 'android' ? <IconSmartphone /> : p === 'windows' ? <IconLaptop /> : <IconMonitor />;

  return (
    <>
      <Heading title="Устройства и сеансы" desc="Устройства, на которых выполнен вход, и push-уведомления" />
      <div className="cv-card">
        <div className="cv-card__header" style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
          <span>Устройства</span>
          <button type="button" className="cv-btn cv-btn--soft cv-btn--sm" onClick={registerThis} disabled={busy}>{busy ? 'Обновляем…' : 'Обновить это устройство'}</button>
        </div>
        <div className="cv-card__body">
          {loading ? (
            <div className="cv-card__pad"><div className="cv-skeleton" style={{ height: 46 }} /></div>
          ) : error ? (
            <div className="cv-card__pad"><div className="cv-error-banner" style={{ margin: 0 }}>{error}<button type="button" className="cv-btn cv-btn--ghost cv-btn--sm" onClick={load}>Повторить</button></div></div>
          ) : devices.length === 0 ? (
            <div className="cv-empty-inline">Пока нет зарегистрированных устройств. Android и Windows добавляют себя автоматически при входе.</div>
          ) : (
            devices.map((device) => (
              <div key={device.id} className="cv-row">
                <span className="cv-file-row__icon">{platformIcon(device.platform)}</span>
                <div className="cv-row__main">
                  <div className="cv-row__title">{device.deviceName || (device.platform === 'web' ? 'Веб-браузер' : device.platform === 'windows' ? 'Конверт для Windows' : device.platform === 'android' ? 'Конверт для Android' : 'Устройство')}</div>
                  <div className="cv-row__desc">
                    {device.hasPushToken ? 'Push-уведомления подключены' : 'Без push-уведомлений'} · активность {new Date(device.lastSeenAt).toLocaleString('ru-RU', { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' })}
                  </div>
                </div>
                <div className="cv-row__control">
                  <button type="button" className="cv-btn cv-btn--ghost cv-btn--sm" onClick={() => remove(device)} aria-label="Удалить устройство"><Trash2 style={{ width: 15, height: 15 }} /></button>
                </div>
              </div>
            ))
          )}
        </div>
      </div>
      <p className="cv-field__hint">
        Список хранит устройства и push-токены. Сессии входа обслуживает Supabase Auth: они автоматически истекают, а смена пароля
        завершает остальные сеансы. Удаление устройства здесь отключает его push-уведомления.
      </p>
    </>
  );
}

// ---------- Calls & audio ----------
function CallsSection() {
  const [devices, setDevices] = useState<{ mics: MediaDeviceInfo[]; cams: MediaDeviceInfo[]; speakers: MediaDeviceInfo[] }>({ mics: [], cams: [], speakers: [] });
  const [error, setError] = useState<string | null>(null);
  const saved = useMemo(() => {
    try { return JSON.parse(localStorage.getItem('convert-call-devices') || '{}'); } catch { return {}; }
  }, []);
  const [mic, setMic] = useState(saved.mic || '');
  const [cam, setCam] = useState(saved.cam || '');
  const [speaker, setSpeaker] = useState(saved.speaker || '');

  const refresh = async () => {
    try {
      if (!navigator.mediaDevices?.enumerateDevices) { setError('Браузер не поддерживает список устройств'); return; }
      const list = await navigator.mediaDevices.enumerateDevices();
      setDevices({
        mics: list.filter((d) => d.kind === 'audioinput'),
        cams: list.filter((d) => d.kind === 'videoinput'),
        speakers: list.filter((d) => d.kind === 'audiooutput'),
      });
      setError(null);
    } catch (err: any) {
      setError('Не удалось получить список устройств. Разрешите доступ к микрофону и камере.');
    }
  };

  useEffect(() => { refresh(); }, []);

  const save = (patch: { mic?: string; cam?: string; speaker?: string }) => {
    const next = { mic, cam, speaker, ...patch };
    setMic(next.mic); setCam(next.cam); setSpeaker(next.speaker);
    localStorage.setItem('convert-call-devices', JSON.stringify(next));
    toast.success('Устройство по умолчанию сохранено');
  };

  return (
    <>
      <Heading title="Звонки и аудио" desc="Устройства по умолчанию для аудио- и видеозвонков" />
      {error && <div className="cv-error-banner" style={{ margin: 0 }}>{error}</div>}
      <div className="cv-card">
        <div className="cv-card__header">Устройства по умолчанию</div>
        <div className="cv-card__pad" style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
          <div className="cv-field">
            <label className="cv-field__label" htmlFor="call-mic">Микрофон</label>
            <select id="call-mic" className="cv-select" value={mic} onChange={(e) => save({ mic: e.target.value })}>
              <option value="">По умолчанию (система)</option>
              {devices.mics.map((d, i) => <option key={d.deviceId || i} value={d.deviceId}>{d.label || `Микрофон ${i + 1}`}</option>)}
            </select>
          </div>
          <div className="cv-field">
            <label className="cv-field__label" htmlFor="call-cam">Камера</label>
            <select id="call-cam" className="cv-select" value={cam} onChange={(e) => save({ cam: e.target.value })}>
              <option value="">По умолчанию (система)</option>
              {devices.cams.map((d, i) => <option key={d.deviceId || i} value={d.deviceId}>{d.label || `Камера ${i + 1}`}</option>)}
            </select>
          </div>
          <div className="cv-field">
            <label className="cv-field__label" htmlFor="call-speaker">Устройство вывода звука</label>
            <select id="call-speaker" className="cv-select" value={speaker} onChange={(e) => save({ speaker: e.target.value })}>
              <option value="">По умолчанию (система)</option>
              {devices.speakers.map((d, i) => <option key={d.deviceId || i} value={d.deviceId}>{d.label || `Динамик ${i + 1}`}</option>)}
            </select>
          </div>
          <div style={{ display: 'flex', justifyContent: 'flex-end' }}>
            <button type="button" className="cv-btn cv-btn--soft cv-btn--sm" onClick={refresh}>Обновить список</button>
          </div>
        </div>
      </div>
      <p className="cv-field__hint">
        Выбранные устройства применяются при старте нового звонка. В окне звонка остаются только минимальные кнопки управления —
        микрофон, камера и завершение; список устройств становится понятнее после первого разрешения на доступ к камере и микрофону.
      </p>
    </>
  );
}

// ---------- Server & network ----------
const MESH_STATUS_LABELS: Record<string, string> = {
  IDLE: 'Ожидание',
  DISCOVERING: 'Поиск серверов',
  SELECTING: 'Выбор лучшего сервера',
  VERIFYING: 'Проверка идентичности',
  CONNECTING: 'Подключение',
  CONNECTED: 'Подключено',
  RECONNECTING: 'Переподключение',
  SWITCHING: 'Смена сервера',
  OFFLINE: 'Офлайн',
  AUTH_REQUIRED: 'Требуется вход',
  SERVER_UNAVAILABLE: 'Сервер недоступен',
};

const MESH_SERVER_STATUS_LABELS: Record<string, string> = {
  ONLINE: 'Доступен',
  DEGRADED: 'Работает с ограничениями',
  OVERLOADED: 'Перегружен',
  OFFLINE: 'Недоступен',
  MAINTENANCE: 'Обслуживание',
  UNVERIFIED: 'Не проверен',
};

const MESH_EXCLUSION_LABELS: Record<string, string> = {
  STATUS_OFFLINE: 'сервер не отвечает',
  STATUS_OVERLOADED: 'сервер перегружен',
  STATUS_MAINTENANCE: 'сервер на обслуживании',
  STATUS_DEGRADED: 'сервер работает с ограничениями',
  STATUS_UNVERIFIED: 'сервер не проверен',
  NO_LATENCY: 'нет измерения задержки',
  LATENCY_TOO_HIGH: 'слишком высокая задержка',
  HEALTH_STALE: 'устаревшие данные о состоянии',
  PROTOCOL_UNSUPPORTED: 'несовместимая версия протокола',
  MISSING_CAPABILITY: 'не поддерживает сообщения',
  MANUAL_SERVER_MISMATCH: 'не выбран вручную',
};

const MESH_REGION_LABELS: Record<string, string> = {
  europe: 'Европа',
  netherlands: 'Нидерланды',
  amsterdam: 'Нидерланды, Амстердам',
  russia: 'Россия',
  moscow: 'Россия, Москва',
  spb: 'Россия, Санкт-Петербург',
  'north-america': 'Северная Америка',
  'south-america': 'Южная Америка',
  'asia-pacific': 'Азиатско-Тихоокеанский регион',
  'middle-east': 'Ближний Восток',
  africa: 'Африка',
  default: 'По умолчанию',
  local: 'Локальная сеть',
};

function meshRegionLabel(region?: string | null): string {
  const raw = (region || '').trim();
  if (!raw) return 'Регион не указан';
  return MESH_REGION_LABELS[raw.toLowerCase()] || raw;
}

function NetworkSection() {
  const { mesh, reconnect, failover, updateMeshPreferences, resetMeshPreferences } = useConnection();
  const [saving, setSaving] = useState(false);
  const [checking, setChecking] = useState(false);
  const [checkMessage, setCheckMessage] = useState<string | null>(null);

  const busy = async (action: () => Promise<unknown>) => {
    setSaving(true);
    try { await action(); } finally { setSaving(false); }
  };

  const enableAutoSelection = async (enabled: boolean) => {
    try {
      await busy(() => updateMeshPreferences({ autoSelection: enabled, manualServerId: enabled ? null : mesh.prefs.manualServerId }));
    } catch {
      toast.error('Не удалось изменить режим выбора узла');
    }
  };

  const resetNetwork = async () => {
    try {
      await busy(() => resetMeshPreferences());
      toast.success('Сетевые настройки сброшены. Автоматический выбор узла включён.');
    } catch {
      toast.error('Не удалось сбросить настройки');
    }
  };

  const checkNow = async () => {
    if (checking) return;
    setChecking(true);
    setCheckMessage('Проверяем соединение…');
    try {
      const snapshot: any = await reconnect();
      const connected = Boolean(snapshot?.connected ?? (snapshot?.status === 'CONNECTED' || snapshot?.ready));
      const message = connected ? 'Соединение активно' : 'Не удалось подключиться: нет доступных узлов';
      setCheckMessage(message);
      if (connected) toast.success(message); else toast.error(message);
    } catch (err: any) {
      const message = `Не удалось проверить соединение: ${err?.message || 'неизвестная ошибка'}`;
      setCheckMessage(message);
      toast.error(message);
    } finally {
      setChecking(false);
    }
  };

  const statusLabel = MESH_STATUS_LABELS[mesh.status] || mesh.status;
  const homeAssigned = Boolean(mesh.homeServer || mesh.connected);

  return (
    <>
      <Heading title="Сервер и сеть" desc="Состояние защищённого соединения и автоматический выбор узла" />

      <div className="cv-card">
        <div className="cv-card__header">Текущее подключение</div>
        <Row title="Статус" desc={mesh.ready ? 'Состояние защищённого соединения' : 'Идёт первичный поиск узлов'}>
          <span className="cv-badge-soft">{statusLabel}</span>
        </Row>
        <Row title="Подключение" desc="Узел выбирается автоматически по минимальной задержке и доступности">
          <span className="cv-badge-soft">Автоматически</span>
        </Row>
        <Row title="Задержка" desc="Измеряется клиентом до выбранного узла"><span className="cv-badge-soft">{mesh.latencyMs != null ? `${mesh.latencyMs} мс` : '—'}</span></Row>
        <Row title="Домашний узел" desc="Назначается автоматически при регистрации аккаунта. Подключение само выбирает узел с лучшим пингом, а трафик маршрутизируется к домашнему узлу.">
          <span className="cv-badge-soft">{homeAssigned ? 'Назначен автоматически' : 'Назначится при входе'}</span>
        </Row>
        <Row title="Последняя синхронизация" desc="Пропущенные события восстанавливаются по курсору">
          <span className="cv-badge-soft">{mesh.lastSyncAtMs ? new Date(mesh.lastSyncAtMs).toLocaleTimeString('ru-RU', { hour: '2-digit', minute: '2-digit', second: '2-digit' }) : '—'}</span>
        </Row>
        <Row title="Очередь сообщений" desc="Исходящие, ожидающие подтверждения"><span className="cv-badge-soft">{mesh.pendingMessages}</span></Row>
      </div>

      <div className="cv-card">
        <div className="cv-card__header">Выбор узла</div>
        <Row title="Автоматический выбор" desc="Клиент измеряет реальную задержку и состояние узлов и выбирает лучший. При сбое подключение переходит на резервный узел.">
          <CvSwitch checked={mesh.prefs.autoSelection} onChange={(next) => void enableAutoSelection(next)} label="Автоматический выбор узла" />
        </Row>
        <div className="cv-card__pad" style={{ display: 'flex', gap: 8, flexWrap: 'wrap', paddingTop: 0 }}>
          <button type="button" className="cv-btn cv-btn--primary cv-btn--sm" onClick={() => void checkNow()} disabled={saving || checking}>{checking ? 'Проверяю…' : 'Проверить сейчас'}</button>
          <button type="button" className="cv-btn cv-btn--soft cv-btn--sm" onClick={() => void busy(failover)} disabled={saving || !mesh.connected}>Переключиться на резервный</button>
          <button type="button" className="cv-btn cv-btn--ghost cv-btn--sm" onClick={() => void resetNetwork()} disabled={saving}>Сбросить настройки</button>
        </div>
        {(checking || checkMessage) && (
          <div className="cv-card__pad cv-field__hint" style={{ paddingTop: 0, color: checking ? undefined : checkMessage?.startsWith('Соединение') ? 'var(--cv-success, #1a9c62)' : 'var(--cv-danger, #d64545)' }}>
            {checkMessage || 'Проверяем соединение…'}
          </div>
        )}
      </div>

      <p className="cv-field__hint">
        Идентичность узлов проверяется автоматически, адреса и служебные данные скрыты. При обновлении сервера подключение
        переключается на резервный узел без потери сессии; после завершения обновления трафик возвращается автоматически.
      </p>
    </>
  );
}

// ---------- Storage ----------
function StorageSection() {
  const [usage, setUsage] = useState<{ used?: number; quota?: number } | null>(null);
  const [localSize, setLocalSize] = useState(0);
  const [busy, setBusy] = useState(false);

  const measure = async () => {
    let size = 0;
    for (let i = 0; i < localStorage.length; i++) {
      const key = localStorage.key(i);
      if (key) size += (localStorage.getItem(key) || '').length + key.length;
    }
    setLocalSize(size * 2);
    try {
      if (navigator.storage?.estimate) setUsage(await navigator.storage.estimate());
    } catch { /* optional */ }
  };
  useEffect(() => { measure(); }, []);

  const clearCaches = async () => {
    setBusy(true);
    try {
      localStorage.removeItem('convert-message-cache');
      if ('caches' in window) {
        const keys = await caches.keys();
        await Promise.all(keys.map((key) => caches.delete(key)));
      }
      toast.success('Кэш очищен. Сессия и настройки сохранены.');
      await measure();
    } catch {
      toast.error('Не удалось очистить кэш');
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <Heading title="Хранилище" desc="Данные, которые Конверт хранит на этом устройстве" />
      <div className="cv-card">
        <Row title="Настройки и сессия в браузере" desc="Токены входа, выбранная тема и локальные параметры интерфейса" >
          <span className="cv-badge-soft">{formatBytes(localSize)}</span>
        </Row>
        <Row title="Кэш браузера" desc="Изображения и другие ресурсы, сохранённые для быстрой загрузки">
          <span className="cv-badge-soft">{usage?.used !== undefined ? formatBytes(usage.used) : '—'}</span>
        </Row>
        <Row title="Очистить кэш" desc="Медиа будет загружено заново. История чатов хранится на сервере и не пострадает.">
          <button type="button" className="cv-btn cv-btn--soft cv-btn--sm" onClick={clearCaches} disabled={busy}><Trash2 style={{ width: 15, height: 15 }} /> Очистить</button>
        </Row>
      </div>
      <p className="cv-field__hint">Файлы и сообщения хранятся на сервере. Локально остаются только настройки и кэш для ускорения работы.</p>
    </>
  );
}

// ---------- About ----------
interface AdminMeshData {
  serverId: string; name: string; region: string; version: string; fingerprint: string; publicKey: string;
  status: string; maintenance: boolean; allowlist: string[]; trustAnchorsConfigured: number;
  servers: { serverId: string; name: string; baseUrl: string; region: string; status: string; observedStatus: string; fingerprint: string; latencyMs: number | null; lastSeenAt: string | null; lastError: string | null; trusted: boolean; self: boolean }[];
  outboxPending: number; outboxDelivered: number; outboxFailed: number; inboxCount: number;
}

function AdminUsersSection() {
  const { user: me } = useAuth();
  const [users, setUsers] = useState<any[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [query, setQuery] = useState('');
  const [busy, setBusy] = useState<Record<string, boolean>>({});
  const [profileUser, setProfileUser] = useState<any | null>(null);

  const load = async () => {
    setError(null);
    try {
      const res = await adminAPI.listUsers();
      setUsers(res.users);
    } catch (err: any) {
      setError(err?.message || 'Не удалось загрузить пользователей');
    } finally {
      setLoading(false);
    }
  };
  useEffect(() => { void load(); }, []);

  const setBusyFor = (id: string, value: boolean) => setBusy((b) => ({ ...b, [id]: value }));
  const run = async (u: any, action: () => Promise<unknown>, message: string) => {
    setBusyFor(u.id, true);
    try {
      await action();
      toast.success(message);
      await load();
    } catch (err: any) {
      toast.error(err?.message || 'Не удалось выполнить действие');
    } finally {
      setBusyFor(u.id, false);
    }
  };

  const roles: Array<{ value: string; label: string }> = [
    { value: 'user', label: 'Пользователь' },
    { value: 'vip', label: 'VIP' },
    { value: 'moderator', label: 'Модератор' },
    { value: 'admin', label: 'Администратор' },
  ];
  const q = query.trim().toLowerCase();
  const filtered = users.filter((u) => !q || u.username?.toLowerCase().includes(q) || (u.display_name || '').toLowerCase().includes(q));

  return (
    <>
      <Heading title="Пользователи" desc="Управление ролями и доступом. Изменения сразу применяются к аккаунту на этом сервере." />
      {error && <div className="cv-auth-alert" role="alert"><IconAlert /><span>{error}</span></div>}
      <div className="cv-search" style={{ background: 'var(--cv-surface-2)', marginBottom: 10 }}>
        <input value={query} onChange={(e) => setQuery(e.target.value)} placeholder="Поиск по имени или @username" aria-label="Поиск пользователей" />
      </div>
      <div className="cv-card">
        <Row title="Очистка сообщений" desc="Мягко удаляет все сообщения на сервере (текст очищается, вложения остаются в хранилище до ручной очистки диска).">
          <button type="button" className="cv-btn cv-btn--ghost cv-btn--sm" onClick={() => { if (window.confirm('Очистить все сообщения на сервере?')) void (async () => { try { await adminAPI.clearData(); toast.success('Сообщения очищены'); } catch (e: any) { toast.error(e?.message || 'Не удалось очистить сообщения'); } })(); }}>
            Очистить все сообщения
          </button>
        </Row>
      </div>
      {loading ? (
        <div className="cv-empty-inline">Загрузка…</div>
      ) : filtered.length === 0 ? (
        <div className="cv-empty-inline">Пользователи не найдены</div>
      ) : (
        <div className="cv-card">
          {filtered.map((u) => {
            const isMe = u.id === me?.id;
            const disabled = Boolean(busy[u.id]);
            const banned = Boolean(u.banned);
            const muted = Boolean(u.muted);
            return (
              <div key={u.id} className="cv-row" style={{ alignItems: 'flex-start', gap: 12, flexWrap: 'wrap' }}>
                <div className="cv-row__main" style={{ minWidth: 160 }}>
                  <div className="cv-row__title">{u.display_name || u.username}{isMe ? ' · это вы' : ''}</div>
                  <div className="cv-row__desc">@{u.username} · {banned ? 'заблокирован' : muted ? 'в муте' : 'активен'}</div>
                </div>
                <div className="cv-row__control" style={{ display: 'flex', gap: 6, flexWrap: 'wrap', alignItems: 'center', justifyContent: 'flex-end' }}>
                  <button type="button" className="cv-btn cv-btn--ghost cv-btn--sm" onClick={() => setProfileUser(u)}>
                    Профиль
                  </button>
                  <select
                    className="cv-input"
                    style={{ width: 'auto', fontSize: 12, padding: '6px 8px' }}
                    value={u.role || 'user'}
                    disabled={disabled}
                    aria-label={`Роль ${u.username}`}
                    onChange={(e) => void run(u, () => usersAPI.updateRole(u.id, e.target.value as any), `Роль ${u.username} изменена`)}
                  >
                    {roles.map((r) => <option key={r.value} value={r.value}>{r.label}</option>)}
                  </select>
                  {!isMe && (
                    <>
                      <button type="button" className="cv-btn cv-btn--ghost cv-btn--sm" disabled={disabled}
                        onClick={() => void run(u, () => banned ? usersAPI.unban(u.id) : usersAPI.ban(u.id), banned ? `${u.username} разблокирован` : `${u.username} заблокирован`)}>
                        {banned ? 'Разбанить' : 'Забанить'}
                      </button>
                      <button type="button" className="cv-btn cv-btn--ghost cv-btn--sm" disabled={disabled}
                        onClick={() => void run(u, () => muted ? usersAPI.unmute(u.id) : usersAPI.mute(u.id), muted ? `${u.username} размучен` : `${u.username} в муте на 24 ч`)}>
                        {muted ? 'Размутить' : 'Замутить'}
                      </button>
                      <button type="button" className="cv-btn cv-btn--ghost cv-btn--sm" disabled={disabled}
                        onClick={() => { if (window.confirm(`Удалить пользователя ${u.username}?`)) void run(u, () => usersAPI.deleteUser(u.id), `${u.username} удалён`); }}>
                        Удалить
                      </button>
                    </>
                  )}
                </div>
              </div>
            );
          })}
        </div>
      )}
      {profileUser && (
        <div
          role="dialog"
          aria-modal="true"
          aria-label={`Профиль ${profileUser.username}`}
          onClick={(e) => { if (e.target === e.currentTarget) setProfileUser(null); }}
          style={{ position: 'fixed', inset: 0, background: 'rgba(0,0,0,0.55)', zIndex: 1000, display: 'flex', alignItems: 'center', justifyContent: 'center', padding: 16 }}
        >
          <div className="cv-card" style={{ width: 'min(520px, 100%)', maxHeight: '85vh', overflowY: 'auto' }}>
            <div className="cv-card__header" style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8 }}>
              <span>Профиль пользователя</span>
              <button type="button" className="cv-btn cv-btn--ghost cv-btn--sm" onClick={() => setProfileUser(null)}>Закрыть</button>
            </div>
            <div className="cv-card__pad" style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
              <div style={{ display: 'flex', alignItems: 'center', gap: 12 }}>
                <CvAvatar name={profileUser.display_name || profileUser.username} src={profileUser.avatar_url || profileUser.avatar} seed={profileUser.id} size="lg" />
                <div>
                  <div style={{ fontWeight: 700, fontSize: 16 }}>{profileUser.display_name || profileUser.username}</div>
                  <div style={{ opacity: 0.7, fontSize: 13 }}>@{profileUser.username}</div>
                </div>
              </div>
              {[
                ['Логин', `@${profileUser.username}`],
                ['Отображаемое имя', profileUser.display_name || profileUser.username],
                ['Email', profileUser.email || 'не указан'],
                ['Роль', roleLabel(profileUser.role)],
                ['ID пользователя', profileUser.id],
                ['Статус', profileUser.banned ? `Заблокирован до ${formatAdminDate(profileUser.ban_until)}` : profileUser.muted ? `В муте до ${formatAdminDate(profileUser.mute_until)}` : profileUser.status === 'online' ? 'В сети' : 'Не в сети'],
                ['Последняя активность', formatAdminDate(profileUser.last_activity) || '—'],
                ['Регистрация', formatAdminDate(profileUser.created_at) || '—'],
                ['Друзья', `${(profileUser.friends || []).length}`],
                ['Заблокированные пользователи', `${(profileUser.blocked_users || []).length}`],
              ].map(([label, value]) => (
                <div key={label as string}>
                  <div style={{ fontSize: 11, opacity: 0.6, marginBottom: 2 }}>{label}</div>
                  <div style={{ fontSize: 14, wordBreak: 'break-word' }}>{value as string}</div>
                </div>
              ))}
            </div>
          </div>
        </div>
      )}
    </>
  );
}

function formatAdminDate(raw?: string | null): string {
  if (!raw) return '';
  const d = new Date(raw);
  if (Number.isNaN(d.getTime())) return raw;
  return d.toLocaleString('ru-RU');
}

function AdminMeshSection() {
  const [data, setData] = useState<AdminMeshData | null>(null);
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const load = async () => {
    setLoading(true);
    try {
      setData(await adminAPI.meshStatus());
      setError(null);
    } catch (err: any) {
      setError(err?.message || 'Не удалось получить состояние узла');
    } finally {
      setLoading(false);
    }
  };
  useEffect(() => { void load(); }, []);

  const sync = async () => {
    setBusy(true);
    try {
      await adminAPI.meshSync();
      toast.success('Синхронизация и отправка очереди выполнены');
      await load();
    } catch (err: any) {
      toast.error(err?.message || 'Ошибка синхронизации');
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <Heading title="Узел и федерация" desc="Метаданные узла, проверенная директория и очередь федеративных конвертов. Содержимое переписок недоступно." />
      <div style={{ display: 'flex', gap: 8, marginBottom: 14 }}>
        <button type="button" className="cv-btn cv-btn--ghost cv-btn--sm" onClick={() => void load()} disabled={loading}>Обновить</button>
        <button type="button" className="cv-btn cv-btn--primary cv-btn--sm" onClick={() => void sync()} disabled={busy || loading}>{busy ? 'Синхронизация…' : 'Синхронизировать и отправить очередь'}</button>
      </div>
      {error && <div className="cv-auth-alert" role="alert"><IconAlert /><span>{error}</span></div>}
      {loading && !data && <p style={{ color: 'var(--cv-text-2)' }}>Загрузка…</p>}
      {data && (
        <>
          <section className="cv-settings__section">
            <Row title="Server ID" desc="Стабильный идентификатор узла"><span className="cv-badge-soft" style={{ maxWidth: 260, overflow: 'hidden', textOverflow: 'ellipsis' }}>{data.serverId}</span></Row>
            <Row title="Узел" desc={`${data.name} · ${data.region} · v${data.version}`}><span className="cv-badge-soft">{data.status}{data.maintenance ? ' · обслуживание' : ''}</span></Row>
            <Row title="Fingerprint (Ed25519)" desc="SHA-256 публичного ключа узла"><span className="cv-badge-soft" style={{ maxWidth: 260, overflow: 'hidden', textOverflow: 'ellipsis' }}>{data.fingerprint}</span></Row>
            <Row title="Политика федерации" desc={`Allow-list: ${data.allowlist.length || 'открыто'} · trust anchors: ${data.trustAnchorsConfigured || 'TOFU'}`} />
            <Row title="Очередь федерации" desc="Исходящие конверты: ожидают / доставлены / с ошибкой">
              <span className="cv-badge-soft">{data.outboxPending} / {data.outboxDelivered} / {data.outboxFailed}</span>
            </Row>
            <Row title="Входящие конверты" desc="Идемпотентный inbox узла"><span className="cv-badge-soft">{data.inboxCount}</span></Row>
          </section>
          <section className="cv-settings__section">
            <Heading title="Проверенная директория" desc="Узлы федеративной сети Конверт, известные этому серверу" />
            <div style={{ display: 'grid', gap: 8 }}>
              {data.servers.map((server) => (
                <div key={server.serverId} className="cv-row" style={{ alignItems: 'flex-start' }}>
                  <div className="cv-row__main" style={{ minWidth: 0 }}>
                    <div className="cv-row__title">{server.name}{server.self ? ' · этот узел' : ''}{!server.trusted ? ' · не доверен' : ''}</div>
                    <div className="cv-row__desc" style={{ wordBreak: 'break-all' }}>{server.baseUrl} · {server.region}{server.latencyMs != null ? ` · ${server.latencyMs} мс` : ''}</div>
                    <div className="cv-row__desc" style={{ wordBreak: 'break-all', fontFamily: 'monospace', fontSize: 11 }}>{server.fingerprint}</div>
                    {server.lastError && <div className="cv-row__desc" style={{ color: 'var(--cv-danger, #e5484d)' }}>{server.lastError}</div>}
                  </div>
                  <div className="cv-row__control"><span className="cv-badge-soft">{server.status} / {server.observedStatus}</span></div>
                </div>
              ))}
            </div>
          </section>
        </>
      )}
    </>
  );
}

function AboutSection() {
  return (
    <>
      <Heading title="О приложении" desc="Конверт — кроссплатформенный мессенджер" />
      <div className="cv-card">
        <div className="cv-avatar-editor" style={{ paddingTop: 16 }}>
          <span className="cv-rail__logo" style={{ margin: 0, width: 48, height: 48, borderRadius: 15 }}>
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round"><path d="M21 15a2 2 0 0 1-2 2H8l-5 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2Z" /></svg>
          </span>
          <div className="cv-avatar-editor__meta">
            <div className="cv-avatar-editor__name">Convert 2.0</div>
            <div className="cv-avatar-editor__sub">Веб-версия · единый аккаунт с Android и Windows</div>
          </div>
        </div>
      </div>
      <div className="cv-card">
        <Row title="Версия" desc="Сборка веб-клиента"><span className="cv-badge-soft">2.0.0</span></Row>
        <Row title="Шифрование" desc="Личные и групповые чаты, вложения и звонки шифруются на устройствах (convert.e2ee.v1: ECDH P-256, HKDF-SHA256, AES-256-GCM). Схема не проходила независимый аудит. Федеративные чаты между узлами пока работают без E2EE." />
      </div>
      <div className="cv-card">
        <div className="cv-card__pad cv-field__hint">
          Горячие клавиши: Ctrl/⌘+K — поиск, Ctrl/⌘+N — новый чат, Ctrl/⌘+, — настройки, Ctrl/⌘+F — поиск в открытом чате, Esc — закрыть панель или диалог.
        </div>
      </div>
    </>
  );
}
