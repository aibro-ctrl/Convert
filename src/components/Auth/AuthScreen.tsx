import React, { useEffect, useMemo, useRef, useState } from 'react';
import { useAuth } from '../../contexts/AuthContext';
import { useTheme } from '../../contexts/ThemeContext';
import { useConnection } from '../../contexts/ConnectionContext';
import { authAPI, authStorage } from '../../utils/api';
import { ConvertLogoMark, AuthBlob } from '../Shell/Brand';
import {
  IconArrowRight, IconEye, IconEyeOff, IconLock, IconMail, IconUser, IconAt, IconCheck, IconMoon, IconSun, IconAlert, IconShieldCheck, IconSpinner,
} from '../ui/cv-icons';

type Mode = 'login' | 'register' | 'recover' | 'reset' | 'email-sent';

const USERNAME_RE = /^[A-Za-z0-9_.-]{3,32}$/;
const EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;

function isEmail(value: string) {
  return EMAIL_RE.test(value.trim());
}

function passwordScore(value: string): { score: 0 | 1 | 2 | 3 | 4; label: string; hints: string[] } {
  const hints: string[] = [];
  if (value.length < 8) hints.push('минимум 8 символов');
  if (!/[a-zа-я]/i.test(value)) hints.push('буквы');
  if (!/\d/.test(value)) hints.push('цифры');
  if (!/[^A-Za-zА-Яа-я0-9]/.test(value) && value.length >= 10) hints.push('спецсимвол для максимальной надёжности');
  let score = 0;
  if (value.length >= 8) score++;
  if (value.length >= 12) score++;
  if (/[A-ZА-Я]/.test(value) && /[a-zа-я]/.test(value)) score++;
  if (/\d/.test(value) && /[^A-Za-zА-Яа-я0-9]/.test(value)) score++;
  if (value.length > 0 && value.length < 8) score = Math.min(score, 1);
  const labels = ['Слишком короткий', 'Слабый', 'Средний', 'Хороший', 'Отличный'];
  return { score: Math.max(0, Math.min(4, score)) as 0 | 1 | 2 | 3 | 4, label: labels[Math.max(0, Math.min(4, score))], hints };
}

function userMessage(error: unknown): string {
  const raw = error instanceof Error ? error.message : String(error ?? '');
  const text = raw.toLowerCase();
  if (text.includes('failed to fetch') || text.includes('network') || text.includes('сервер недоступен') || text.includes('timeout')) {
    return 'Не удалось подключиться к серверу. Проверьте подключение к интернету и попробуйте снова.';
  }
  if (text.includes('invalid login') || text.includes('неверный email') || text.includes('неверный логин') || text.includes('invalid credentials')) {
    return 'Неверный email, имя пользователя или пароль.';
  }
  if (text.includes('already') || text.includes('уже существует') || text.includes('зарегистр')) {
    return 'Пользователь с такими данными уже зарегистрирован.';
  }
  if (text.includes('email not confirmed') || text.includes('не подтверждён')) {
    return 'Email ещё не подтверждён. Перейдите по ссылке из письма.';
  }
  return raw && raw.length < 220 && !/^\d{3}$/.test(raw) ? raw : 'Что-то пошло не так. Попробуйте ещё раз.';
}

function TextField({
  id, label, type = 'text', value, onChange, placeholder, icon, error, autoComplete, autoFocus, inputMode, right, onKeyDown, disabled,
}: {
  id: string; label: string; type?: string; value: string; onChange: (v: string) => void; placeholder?: string;
  icon?: React.ReactNode; error?: string | null; autoComplete?: string; autoFocus?: boolean; inputMode?: 'email' | 'text' | 'numeric';
  right?: React.ReactNode; onKeyDown?: (e: React.KeyboardEvent<HTMLInputElement>) => void; disabled?: boolean;
}) {
  return (
    <div className={`cv-field ${error ? 'has-error' : ''}`}>
      <label className="cv-field__label" htmlFor={id}>{label}</label>
      <div className="cv-auth-input">
        {icon && <span className="cv-auth-input__icon">{icon}</span>}
        <input
          id={id}
          type={type}
          value={value}
          onChange={(e) => onChange(e.target.value)}
          placeholder={placeholder}
          autoComplete={autoComplete}
          autoFocus={autoFocus}
          inputMode={inputMode}
          onKeyDown={onKeyDown}
          disabled={disabled}
          aria-invalid={Boolean(error)}
          aria-describedby={error ? `${id}-error` : undefined}
          spellCheck={false}
          autoCapitalize="none"
        />
        {right}
      </div>
      {error && <span className="cv-field__error" id={`${id}-error`} role="alert">{error}</span>}
    </div>
  );
}

/** Optional server switcher, collapsed by default so ordinary users just see the login form. */
function ServerOnboarding() {
  const { mesh, reconnect, updateMeshPreferences } = useConnection();
  const [open, setOpen] = useState(false);
  const [advanced, setAdvanced] = useState(false);
  const [directory, setDirectory] = useState(mesh.prefs.customDirectoryUrl || '');
  const [busy, setBusy] = useState(false);
  useEffect(() => { setDirectory(mesh.prefs.customDirectoryUrl || ''); }, [mesh.prefs.customDirectoryUrl]);

  const run = async (fn: () => Promise<unknown>) => {
    setBusy(true);
    try { await fn(); } finally { setBusy(false); }
  };

  const gateway = mesh.gateway;
  const currentName = gateway?.name || (mesh.connected ? 'основной сервер' : 'подключение автоматически');

  return (
    <div className="cv-auth-server">
      <button type="button" className="cv-auth-server__toggle" onClick={() => setOpen((v) => !v)} aria-expanded={open}>
        {open ? 'Скрыть выбор сервера' : 'Сменить сервер'}
      </button>
      {open && (
        <div className="cv-auth-server__panel">
          <div className="cv-auth-server__current">Сейчас: {currentName}</div>
          {mesh.servers.length > 0 ? (
            <div className="cv-auth-server__list">
              {mesh.servers.map((server) => {
                const active = gateway?.serverId === server.serverId;
                return (
                  <button key={server.serverId} type="button" disabled={busy || (!server.eligible && !active)}
                    className={`cv-auth-server__item ${active ? 'is-active' : ''}`}
                    onClick={() => void run(() => updateMeshPreferences({ autoSelection: false, manualServerId: server.serverId }))}>
                    <span style={{ flex: 1, minWidth: 0 }}>
                      <span className="cv-auth-server__name">{server.name}</span>
                      <span className="cv-auth-server__meta">{server.region || 'сервер Convert'}</span>
                    </span>
                    {active && <span className="cv-badge-soft">Текущий</span>}
                  </button>
                );
              })}
            </div>
          ) : (
            <div className="cv-auth-server__hint">Другие серверы сейчас не найдены — вход работает через основной сервер.</div>
          )}
          <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
            <button type="button" className={`cv-btn cv-btn--sm ${mesh.prefs.autoSelection ? 'cv-btn--primary' : 'cv-btn--ghost'}`} disabled={busy}
              onClick={() => void run(() => updateMeshPreferences({ autoSelection: true, manualServerId: null }))}>Выбирать автоматически</button>
            <button type="button" className="cv-btn cv-btn--sm cv-btn--ghost" disabled={busy} onClick={() => void run(reconnect)}>Обновить список</button>
            <button type="button" className="cv-auth-server__more" onClick={() => setAdvanced((v) => !v)}>{advanced ? 'Свернуть' : 'Дополнительно'}</button>
          </div>
          {advanced && (
            <div className="cv-auth-server__advanced">
              <label className="cv-field__label" htmlFor="cv-server-url">Адрес сервера</label>
              <div style={{ display: 'flex', gap: 6 }}>
                <input id="cv-server-url" className="cv-input" placeholder="https://chat.example.com" value={directory} onChange={(e) => setDirectory(e.target.value)}
                  style={{ flex: 1, minWidth: 0, fontSize: 12, padding: '7px 9px' }} spellCheck={false} />
                <button type="button" className="cv-btn cv-btn--ghost cv-btn--sm" disabled={busy}
                  onClick={() => void run(() => updateMeshPreferences({ customDirectoryUrl: directory.trim() || null }))}>Подключить</button>
              </div>
            </div>
          )}
        </div>
      )}
    </div>
  );
}

export function AuthScreen() {
  const { signin, signup, completeQrLogin } = useAuth();
  const { resolvedTheme, toggleTheme } = useTheme();

  const [mode, setMode] = useState<Mode>('login');
  const [busy, setBusy] = useState(false);
  const [formError, setFormError] = useState<string | null>(null);
  const [showPassword, setShowPassword] = useState(false);
  const [showConfirm, setShowConfirm] = useState(false);

  // login
  const [identifier, setIdentifier] = useState('');
  const [loginPassword, setLoginPassword] = useState('');
  const [remember, setRemember] = useState(() => authStorage.isRemembered());
  const [totpCode, setTotpCode] = useState('');
  const [totpRequired, setTotpRequired] = useState(false);
  const [qrMode, setQrMode] = useState(false);
  const [qrInfo, setQrInfo] = useState<{ qrPngBase64: string; expiresIn: number } | null>(null);
  const [qrError, setQrError] = useState<string | null>(null);
  const [qrNonce, setQrNonce] = useState(0);

  // register
  const [displayName, setDisplayName] = useState('');
  const [username, setUsername] = useState('');
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [confirmPassword, setConfirmPassword] = useState('');
  const [termsAccepted, setTermsAccepted] = useState(false);
  const [usernameState, setUsernameState] = useState<'idle' | 'checking' | 'available' | 'taken' | 'invalid'>('idle');
  const [touched, setTouched] = useState<Record<string, boolean>>({});
  const [termsOpen, setTermsOpen] = useState<'terms' | 'privacy' | null>(null);

  // recover / reset / email confirmation
  const [recoverEmail, setRecoverEmail] = useState('');
  const [recoverSent, setRecoverSent] = useState(false);
  const [resetToken, setResetToken] = useState<string | null>(null);
  const [newPassword, setNewPassword] = useState('');
  const [newPasswordConfirm, setNewPasswordConfirm] = useState('');
  const [resetDone, setResetDone] = useState(false);
  const [pendingEmail, setPendingEmail] = useState('');
  const usernameSeq = useRef(0);

  // Recovery links: Supabase hash (#access_token=...&type=recovery) or Convert link (/reset-password?token=...).
  useEffect(() => {
    const hash = window.location.hash || '';
    const hashParams = new URLSearchParams(hash.replace(/^#/, ''));
    const queryParams = new URLSearchParams(window.location.search || '');
    const queryToken = queryParams.get('token');
    const hashToken = hashParams.get('access_token');
    const isRecovery = hash.includes('type=recovery') || window.location.pathname === '/reset-password';
    if (isRecovery && (hashToken || queryToken)) {
      setResetToken(hashToken || queryToken);
      setMode('reset');
      window.history.replaceState(null, '', window.location.pathname);
    } else if (isRecovery && (hashParams.get('error_description') || queryParams.get('error'))) {
      setFormError('Ссылка для восстановления недействительна или истекла. Запросите новую.');
      setMode('recover');
      window.history.replaceState(null, '', window.location.pathname);
    } else if (isRecovery) {
      setMode('recover');
      window.history.replaceState(null, '', window.location.pathname);
    }
  }, []);

  useEffect(() => {
    if (!qrMode || mode !== 'login') return;
    let cancelled = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    setQrInfo(null);
    setQrError(null);
    (async () => {
      try {
        const start = await authAPI.qrStart();
        if (cancelled) return;
        setQrInfo({ qrPngBase64: start.qrPngBase64, expiresIn: start.expiresIn });
        const deadline = Date.now() + (start.expiresIn + 3) * 1000;
        const poll = async () => {
          if (cancelled) return;
          if (Date.now() > deadline) { setQrError('QR-код истёк. Обновите код.'); return; }
          try {
            const result = await authAPI.qrPoll(start.id, start.secret);
            if (cancelled) return;
            if (result.approved) {
              completeQrLogin({ user: result.user, access_token: result.access_token, refresh_token: result.refresh_token }, remember);
              return;
            }
          } catch (error: any) {
            if (cancelled) return;
            if (error?.code === 'QR_EXPIRED' || error?.code === 'QR_INVALID' || error?.status === 410) {
              setQrError('QR-код истёк. Обновите код.');
              return;
            }
          }
          timer = setTimeout(poll, 2000);
        };
        timer = setTimeout(poll, 1500);
      } catch (error) {
        if (!cancelled) setQrError(userMessage(error));
      }
    })();
    return () => { cancelled = true; if (timer) clearTimeout(timer); };
  }, [qrMode, mode, qrNonce, completeQrLogin, remember]);

  // Clean form errors when switching forms.
  useEffect(() => {
    setFormError(null);
    setShowPassword(false);
    setShowConfirm(false);
  }, [mode]);

  // Username availability check (debounced), real request to the backend.
  useEffect(() => {
    const value = username.trim();
    const seq = ++usernameSeq.current;
    if (!value) { setUsernameState('idle'); return; }
    if (!USERNAME_RE.test(value)) { setUsernameState('invalid'); return; }
    setUsernameState('checking');
    const timer = setTimeout(async () => {
      try {
        const res = await authAPI.checkUsername(value);
        if (seq !== usernameSeq.current) return;
        setUsernameState(res.valid ? (res.available ? 'available' : 'taken') : 'invalid');
      } catch {
        if (seq === usernameSeq.current) setUsernameState('idle');
      }
    }, 420);
    return () => clearTimeout(timer);
  }, [username]);

  const pw = passwordScore(password);
  const errors = useMemo(() => ({
    identifier: touched.identifier && !identifier.trim() ? 'Введите email или имя пользователя' : null,
    displayName: touched.displayName && displayName.trim().length > 80 ? 'Слишком длинное имя (до 80 символов)' : null,
    username: touched.username
      ? !username.trim() ? 'Придумайте имя пользователя'
        : !USERNAME_RE.test(username.trim()) ? '3–32 символа: латиница, цифры, точка, дефис или подчёркивание'
          : usernameState === 'taken' ? 'Это имя уже занято — попробуйте другое'
            : null
      : null,
    email: touched.email ? (!email.trim() ? 'Введите email' : !isEmail(email) ? 'Похоже, в адресе ошибка. Пример: name@example.com' : null) : null,
    password: touched.password ? (password.length < 8 ? 'Пароль должен быть не короче 8 символов' : null) : null,
    confirmPassword: touched.confirmPassword ? (confirmPassword !== password ? 'Пароли не совпадают' : null) : null,
    terms: touched.terms && !termsAccepted ? 'Нужно принять условия использования' : null,
  }), [touched, identifier, displayName, username, usernameState, email, password, confirmPassword, termsAccepted]);

  const submitLogin = async (event?: React.FormEvent) => {
    event?.preventDefault();
    if (busy) return;
    setTouched((t) => ({ ...t, identifier: true }));
    if (!identifier.trim() || !loginPassword) { setFormError('Введите email или имя пользователя и пароль.'); return; }
    setBusy(true);
    setFormError(null);
    try {
      await signin(identifier, loginPassword, remember, totpRequired ? totpCode : undefined);
    } catch (error: any) {
      if (error?.code === 'TOTP_REQUIRED' || error?.code === 'TOTP_INVALID') setTotpRequired(true);
      setFormError(userMessage(error));
    } finally {
      setBusy(false);
    }
  };

  const submitRegister = async (event?: React.FormEvent) => {
    event?.preventDefault();
    if (busy) return;
    setTouched({ displayName: true, username: true, email: true, password: true, confirmPassword: true, terms: true });
    if (!USERNAME_RE.test(username.trim()) || !isEmail(email) || password.length < 8 || password !== confirmPassword || !termsAccepted) {
      setFormError('Проверьте выделенные поля — в них есть ошибки.');
      return;
    }
    if (usernameState === 'taken') { setFormError('Это имя пользователя уже занято.'); return; }
    setBusy(true);
    setFormError(null);
    try {
      // Re-check availability right before creating the account to avoid a race with another registration.
      const check = await authAPI.checkUsername(username.trim()).catch(() => null);
      if (check && check.valid && !check.available) {
        setUsernameState('taken');
        setFormError('Это имя пользователя уже занято.');
        return;
      }
      const result = await signup(email, password, username, displayName, remember);
      if (result.emailConfirmationRequired) {
        setPendingEmail(email.trim());
        setMode('email-sent');
      }
    } catch (error) {
      setFormError(userMessage(error));
    } finally {
      setBusy(false);
    }
  };

  const submitRecover = async (event?: React.FormEvent) => {
    event?.preventDefault();
    if (busy) return;
    if (!isEmail(recoverEmail)) { setTouched((t) => ({ ...t, recoverEmail: true })); return; }
    setBusy(true);
    setFormError(null);
    try {
      await authAPI.recover(recoverEmail.trim());
      setRecoverSent(true);
    } catch (error) {
      setFormError(userMessage(error));
    } finally {
      setBusy(false);
    }
  };

  const submitReset = async (event?: React.FormEvent) => {
    event?.preventDefault();
    if (busy || !resetToken) return;
    if (newPassword.length < 8) { setFormError('Новый пароль должен быть не короче 8 символов.'); return; }
    if (newPassword !== newPasswordConfirm) { setFormError('Пароли не совпадают.'); return; }
    setBusy(true);
    setFormError(null);
    try {
      await authAPI.resetPassword(resetToken, newPassword);
      setResetDone(true);
    } catch (error) {
      setFormError(userMessage(error));
    } finally {
      setBusy(false);
    }
  };

  const pwBars = (
    <div className="cv-pw-strength" aria-live="polite">
      <div className="cv-pw-strength__bars" aria-hidden="true">
        {[0, 1, 2, 3].map((i) => <span key={i} className={i < pw.score ? `is-on score-${pw.score}` : ''} />)}
      </div>
      <span className="cv-pw-strength__label">{password ? `Надёжность: ${pw.label}` : 'Минимум 8 символов'}</span>
    </div>
  );

  const eyeButton = (visible: boolean, toggle: () => void, label: string) => (
    <button type="button" className="cv-auth-eye" onClick={toggle} aria-label={visible ? `Скрыть ${label}` : `Показать ${label}`} tabIndex={-1}>
      {visible ? <IconEyeOff /> : <IconEye />}
    </button>
  );

  return (
    <div className="cv-auth">
      <AuthBlob side="left" />
      <AuthBlob side="right" />

      <button type="button" className="cv-auth-theme" onClick={toggleTheme} aria-label="Переключить тему" title={resolvedTheme === 'dark' ? 'Светлая тема' : 'Тёмная тема'}>
        {resolvedTheme === 'dark' ? <IconSun /> : <IconMoon />}
      </button>

      <aside className="cv-auth-brand">
        <div className="cv-auth-brand__mark">
          <ConvertLogoMark size={132} />
        </div>
        <div className="cv-auth-brand__name">Convert</div>
        <div className="cv-auth-brand__sub">Messenger</div>
        <p className="cv-auth-brand__tagline">Общайтесь. Звоните. Будьте ближе.</p>
        <div className="cv-auth-brand__cards" aria-hidden="true">
          <div className="cv-auth-float cv-auth-float--a"><IconChat /></div>
          <div className="cv-auth-float cv-auth-float--b"><IconVideo /></div>
          <div className="cv-auth-float cv-auth-float--c"><IconPhone /></div>
        </div>
      </aside>

      <main className="cv-auth-panel">
        <div className="cv-auth-card">
          <div className="cv-auth-card__mobile-logo"><ConvertLogoMark size={44} /><span>Convert <em>Messenger</em></span></div>

          {(mode === 'login' || mode === 'register') && (
            <div className="cv-auth-tabs" role="tablist" aria-label="Вход или регистрация">
              <span className={`cv-auth-tabs__thumb ${mode === 'register' ? 'is-right' : ''}`} aria-hidden="true" />
              <button type="button" role="tab" aria-selected={mode === 'login'} className={mode === 'login' ? 'is-active' : ''} onClick={() => setMode('login')}>
                <IconLogin /> Вход
              </button>
              <button type="button" role="tab" aria-selected={mode === 'register'} className={mode === 'register' ? 'is-active' : ''} onClick={() => setMode('register')}>
                <IconUserPlus /> Регистрация
              </button>
            </div>
          )}

          <div className="cv-auth-form" key={mode}>
            {formError && (
              <div className="cv-auth-alert" role="alert"><IconAlert /><span>{formError}</span></div>
            )}

            {mode === 'login' && (qrMode ? (
              <div>
                <h1 className="cv-auth-title">Вход по QR-коду</h1>
                <p className="cv-auth-subtitle">Откройте Convert на телефоне: Настройки → Устройства → Подтвердить вход по QR и отсканируйте код.</p>
                {qrError && <div className="cv-auth-alert" role="alert"><IconAlert /><span>{qrError}</span></div>}
                <div style={{ display: 'flex', justifyContent: 'center', margin: '14px 0' }}>
                  {qrInfo?.qrPngBase64 ? (
                    <img src={`data:image/png;base64,${qrInfo.qrPngBase64}`} alt="QR-код для входа" width={280} height={280} style={{ borderRadius: 18, background: '#fff', padding: 8 }} />
                  ) : (
                    <div style={{ width: 280, height: 280, display: 'flex', alignItems: 'center', justifyContent: 'center', borderRadius: 18, border: '1px solid var(--cv-border)' }}><IconSpinner /></div>
                  )}
                </div>
                {qrInfo && <p className="cv-auth-subtitle" style={{ textAlign: 'center' }}>Ждём подтверждения на телефоне… Код действует {qrInfo.expiresIn} сек.</p>}
                <div style={{ display: 'flex', gap: 8 }}>
                  <button type="button" className="cv-auth-submit" style={{ flex: 1 }} onClick={() => setQrNonce((n) => n + 1)}>Обновить QR</button>
                  <button type="button" className="cv-auth-link" style={{ flex: 1 }} onClick={() => { setQrMode(false); setQrError(null); }}>Войти паролем</button>
                </div>
              </div>
            ) : (
              <form onSubmit={submitLogin} noValidate>
                <h1 className="cv-auth-title">Добро пожаловать!</h1>
                <p className="cv-auth-subtitle">Войдите в свой аккаунт, чтобы продолжить</p>

                <TextField
                  id="login-identifier" label="Email или имя пользователя" value={identifier} onChange={setIdentifier}
                  placeholder="you@example.com или username" icon={<IconMail />} autoComplete="username" autoFocus
                  error={touched.identifier && !identifier.trim() ? errors.identifier : null} disabled={busy}
                />
                <TextField
                  id="login-password" label="Пароль" type={showPassword ? 'text' : 'password'} value={loginPassword} onChange={setLoginPassword}
                  placeholder="Ваш пароль" icon={<IconLock />} autoComplete="current-password"
                  right={eyeButton(showPassword, () => setShowPassword((v) => !v), 'пароль')} disabled={busy}
                  onKeyDown={(e) => { if (e.key === 'Enter') submitLogin(); }}
                />
                {totpRequired && (
                  <>
                    <TextField
                      id="login-totp" label="Код из приложения-аутентификатора" value={totpCode} onChange={(v) => setTotpCode(v.replace(/\D/g, '').slice(0, 6))}
                      placeholder="6 цифр" icon={<IconLock />} autoComplete="one-time-code" inputMode="numeric" disabled={busy}
                    />
                    <p className="cv-auth-subtitle">Введите 6-значный код из Google Authenticator или другого TOTP-приложения.</p>
                  </>
                )}

                <div className="cv-auth-row">
                  <label className="cv-auth-check">
                    <input type="checkbox" checked={remember} onChange={(e) => setRemember(e.target.checked)} />
                    <span aria-hidden="true"><IconCheck /></span>
                    Запомнить меня
                  </label>
                  <button type="button" className="cv-auth-link" onClick={() => { setRecoverEmail(identifier.includes('@') ? identifier : ''); setRecoverSent(false); setMode('recover'); }}>
                    Забыли пароль?
                  </button>
                </div>

                <button type="submit" className="cv-auth-submit" disabled={busy} aria-busy={busy}>
                  {busy ? <><IconSpinner /> Входим…</> : <>Войти <IconArrowRight /></>}
                </button>
                <button type="button" className="cv-auth-submit" style={{ marginTop: 8, background: 'transparent', border: '1px solid var(--cv-border)', color: 'var(--cv-text)' }} onClick={() => { setTotpRequired(false); setTotpCode(''); setQrMode(true); }} disabled={busy}>
                  Войти по QR-коду
                </button>

                <p className="cv-auth-foot">Нет аккаунта? <button type="button" className="cv-auth-link" onClick={() => setMode('register')}>Зарегистрируйтесь</button></p>
              </form>
            ))}

            {mode === 'register' && (
              <form onSubmit={submitRegister} noValidate>
                <h1 className="cv-auth-title">Создайте аккаунт</h1>
                <p className="cv-auth-subtitle">Несколько шагов — и вы в Convert</p>

                <TextField
                  id="reg-name" label="Отображаемое имя" value={displayName} onChange={setDisplayName}
                  placeholder="Как вас будут видеть другие" icon={<IconUser />} autoComplete="name" autoFocus disabled={busy}
                  error={errors.displayName}
                />
                <TextField
                  id="reg-username" label="Имя пользователя" value={username} onChange={(v) => setUsername(v.replace(/\s+/g, ''))}
                  placeholder="username" icon={<IconAt />} autoComplete="username" disabled={busy} error={errors.username}
                  right={usernameState === 'checking' ? <span className="cv-auth-input__status"><IconSpinner /></span>
                    : usernameState === 'available' ? <span className="cv-auth-input__status is-ok" title="Имя свободно"><IconCheck /></span>
                      : usernameState === 'taken' ? <span className="cv-auth-input__status is-bad" title="Имя занято"><IconAlert /></span> : null}
                />
                {username.trim().length > 0 && USERNAME_RE.test(username.trim()) && usernameState !== 'checking' && usernameState !== 'invalid' && (
                  <span className={`cv-field__hint cv-field__hint--${usernameState === 'available' ? 'ok' : 'bad'}`}>
                    {usernameState === 'available' ? 'Имя свободно' : 'Это имя уже занято'}
                  </span>
                )}

                <TextField
                  id="reg-email" label="Email" type="email" value={email} onChange={setEmail}
                  placeholder="you@example.com" icon={<IconMail />} autoComplete="email" inputMode="email" disabled={busy} error={errors.email}
                />

                <TextField
                  id="reg-password" label="Пароль" type={showPassword ? 'text' : 'password'} value={password} onChange={setPassword}
                  placeholder="Минимум 8 символов" icon={<IconLock />} autoComplete="new-password" disabled={busy} error={errors.password}
                  right={eyeButton(showPassword, () => setShowPassword((v) => !v), 'пароль')}
                />
                {pwBars}

                <TextField
                  id="reg-confirm" label="Повторите пароль" type={showConfirm ? 'text' : 'password'} value={confirmPassword} onChange={setConfirmPassword}
                  placeholder="Ещё раз тот же пароль" icon={<IconLock />} autoComplete="new-password" disabled={busy} error={errors.confirmPassword}
                  right={(confirmPassword || errors.confirmPassword) ? (confirmPassword === password && confirmPassword ? <span className="cv-auth-input__status is-ok"><IconCheck /></span> : errors.confirmPassword ? <span className="cv-auth-input__status is-bad"><IconAlert /></span> : null) : eyeButton(showConfirm, () => setShowConfirm((v) => !v), 'пароль')}
                  onKeyDown={(e) => { if (e.key === 'Enter') submitRegister(); }}
                />

                <label className={`cv-auth-check cv-auth-check--terms ${errors.terms ? 'has-error' : ''}`}>
                  <input type="checkbox" checked={termsAccepted} onChange={(e) => setTermsAccepted(e.target.checked)} disabled={busy} />
                  <span aria-hidden="true"><IconCheck /></span>
                  <span>
                    Я принимаю <button type="button" className="cv-auth-link" onClick={() => setTermsOpen('terms')}>условия использования</button> и{' '}
                    <button type="button" className="cv-auth-link" onClick={() => setTermsOpen('privacy')}>политику конфиденциальности</button>
                  </span>
                </label>
                {errors.terms && <span className="cv-field__error" role="alert">{errors.terms}</span>}

                <button type="submit" className="cv-auth-submit" disabled={busy} aria-busy={busy}>
                  {busy ? <><IconSpinner /> Создаём аккаунт…</> : <>Создать аккаунт <IconArrowRight /></>}
                </button>

                <p className="cv-auth-foot">Уже есть аккаунт? <button type="button" className="cv-auth-link" onClick={() => setMode('login')}>Войти</button></p>
              </form>
            )}

            {mode === 'recover' && (
              recoverSent ? (
                <div className="cv-auth-success">
                  <div className="cv-auth-success__icon"><IconMail /></div>
                  <h1 className="cv-auth-title">Проверьте почту</h1>
                  <p className="cv-auth-subtitle">Если аккаунт с адресом <strong>{recoverEmail}</strong> существует, мы отправили на него ссылку для сброса пароля. Ссылка действует ограниченное время.</p>
                  <button type="button" className="cv-auth-submit" onClick={() => { setMode('login'); setRecoverSent(false); }}>Вернуться ко входу <IconArrowRight /></button>
                  <p className="cv-auth-foot">Письмо не пришло? <button type="button" className="cv-auth-link" onClick={() => setRecoverSent(false)}>Отправить ещё раз</button></p>
                </div>
              ) : (
                <form onSubmit={submitRecover} noValidate>
                  <button type="button" className="cv-auth-back" onClick={() => setMode('login')}><IconArrowRight style={{ transform: 'rotate(180deg)' }} /> Назад ко входу</button>
                  <h1 className="cv-auth-title">Восстановление пароля</h1>
                  <p className="cv-auth-subtitle">Укажите email аккаунта — мы пришлём ссылку для создания нового пароля</p>
                  <TextField
                    id="recover-email" label="Email" type="email" value={recoverEmail} onChange={setRecoverEmail}
                    placeholder="you@example.com" icon={<IconMail />} autoComplete="email" inputMode="email" autoFocus disabled={busy}
                    error={touched.recoverEmail && !isEmail(recoverEmail) ? 'Введите корректный email' : null}
                    onKeyDown={(e) => { if (e.key === 'Enter') submitRecover(); }}
                  />
                  <button type="submit" className="cv-auth-submit" disabled={busy || !recoverEmail.trim()}>
                    {busy ? <><IconSpinner /> Отправляем…</> : <>Отправить ссылку <IconArrowRight /></>}
                  </button>
                </form>
              )
            )}

            {mode === 'reset' && (
              resetDone ? (
                <div className="cv-auth-success">
                  <div className="cv-auth-success__icon is-ok"><IconShieldCheck /></div>
                  <h1 className="cv-auth-title">Пароль изменён</h1>
                  <p className="cv-auth-subtitle">Теперь войдите с новым паролем. Остальные активные сеансы могли быть завершены.</p>
                  <button type="button" className="cv-auth-submit" onClick={() => { setMode('login'); setLoginPassword(''); setResetDone(false); setResetToken(null); }}>Войти <IconArrowRight /></button>
                </div>
              ) : (
                <form onSubmit={submitReset} noValidate>
                  <h1 className="cv-auth-title">Новый пароль</h1>
                  <p className="cv-auth-subtitle">Придумайте новый пароль для вашего аккаунта</p>
                  <TextField
                    id="reset-password" label="Новый пароль" type={showPassword ? 'text' : 'password'} value={newPassword} onChange={setNewPassword}
                    placeholder="Минимум 8 символов" icon={<IconLock />} autoComplete="new-password" autoFocus disabled={busy}
                    right={eyeButton(showPassword, () => setShowPassword((v) => !v), 'пароль')}
                  />
                  {pwBars}
                  <TextField
                    id="reset-confirm" label="Повторите пароль" type={showConfirm ? 'text' : 'password'} value={newPasswordConfirm} onChange={setNewPasswordConfirm}
                    placeholder="Ещё раз" icon={<IconLock />} autoComplete="new-password" disabled={busy}
                    right={eyeButton(showConfirm, () => setShowConfirm((v) => !v), 'пароль')}
                    error={newPasswordConfirm && newPasswordConfirm !== newPassword ? 'Пароли не совпадают' : null}
                  />
                  <button type="submit" className="cv-auth-submit" disabled={busy || !newPassword || !newPasswordConfirm}>
                    {busy ? <><IconSpinner /> Сохраняем…</> : <>Сохранить пароль <IconArrowRight /></>}
                  </button>
                  <p className="cv-auth-foot">Ссылка не работает? <button type="button" className="cv-auth-link" onClick={() => { setResetToken(null); setMode('recover'); }}>Запросить новую</button></p>
                </form>
              )
            )}

            {mode === 'email-sent' && (
              <div className="cv-auth-success">
                <div className="cv-auth-success__icon"><IconMail /></div>
                <h1 className="cv-auth-title">Подтвердите email</h1>
                <p className="cv-auth-subtitle">Аккаунт создан. Мы отправили письмо с подтверждением на <strong>{pendingEmail}</strong>. Перейдите по ссылке из письма, затем войдите.</p>
                <button type="button" className="cv-auth-submit" onClick={() => { setMode('login'); setIdentifier(email); setLoginPassword(''); }}>
                  Перейти ко входу <IconArrowRight />
                </button>
                <p className="cv-auth-foot">Письмо не пришло? Проверьте папку «Спам» или запросите <button type="button" className="cv-auth-link" onClick={() => { setRecoverEmail(pendingEmail); setRecoverSent(false); setMode('recover'); }}>восстановление пароля</button>.</p>
              </div>
            )}
          </div>

          <div className="cv-auth-secure"><IconShieldCheck /> Пароль передаётся только по защищённому соединению и не хранится в браузере</div>
          <ServerOnboarding />
        </div>
      </main>

      {termsOpen && (
        <div className="cv-overlay" onMouseDown={(e) => { if (e.target === e.currentTarget) setTermsOpen(null); }} role="dialog" aria-modal="true" aria-label={termsOpen === 'terms' ? 'Условия использования' : 'Политика конфиденциальности'}>
          <div className="cv-dialog">
            <div className="cv-dialog__header">
              <div className="cv-dialog__title">{termsOpen === 'terms' ? 'Условия использования' : 'Политика конфиденциальности'}</div>
              <button type="button" className="cv-icon-btn" onClick={() => setTermsOpen(null)} aria-label="Закрыть">✕</button>
            </div>
            <div className="cv-dialog__body">
              {termsOpen === 'terms' ? (
                <>
                  <p className="cv-auth-legal">Convert Messenger — корпоративный/личный мессенджер, развёрнутый на сервере вашей организации. Используя его, вы соглашаетесь не рассылать спам, не оскорблять других участников и не публиковать противоправный контент.</p>
                  <p className="cv-auth-legal">Администраторы сервера могут модерировать публичные чаты, ограничивать доступ и удалять сообщения, нарушающие эти правила. Данные хранятся на сервере, к которому вы подключаетесь.</p>
                </>
              ) : (
                <>
                  <p className="cv-auth-legal">Мы храним ваш email, имя пользователя, отображаемое имя, аватар и историю сообщений на сервере Convert. Пароль хранится только в виде необратимого хеша.</p>
                  <p className="cv-auth-legal">Личные и групповые чаты, вложения и звонки шифруются на устройствах (E2EE). Схема не проходила независимый аудит; публичные каналы, опросы и федеративные чаты между узлами защищены только TLS. Вы можете изменить профиль, удалить чаты и запросить удаление аккаунта у администратора.</p>
                </>
              )}
            </div>
            <div className="cv-dialog__footer">
              <button type="button" className="cv-btn cv-btn--primary" onClick={() => setTermsOpen(null)}>Понятно</button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}

// ---------- local inline icons used only on the auth screen ----------
const S = ({ children, ...p }: React.SVGProps<SVGSVGElement> & { children: React.ReactNode }) => (
  <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true" {...p}>{children}</svg>
);
const IconLogin = () => <S><path d="M14 4h4a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2h-4" /><path d="m9 16 4-4-4-4M13 12H4" /></S>;
const IconUserPlus = () => <S><circle cx="9" cy="8" r="3.5" /><path d="M2.5 20a6.5 6.5 0 0 1 13 0M19 8v6M22 11h-6" /></S>;
const IconChat = () => <S width={44} height={44}><path d="M20 15a2 2 0 0 1-2 2H8l-5 4V5a2 2 0 0 1 2-2h13a2 2 0 0 1 2 2Z" /><path d="M8 9h8M8 13h5" /></S>;
const IconVideo = () => <S width={44} height={44}><rect x="2.5" y="6" width="13" height="12" rx="3" /><path d="m15.5 10.5 5-3v9l-5-3Z" /></S>;
const IconPhone = () => <S width={44} height={44}><path d="M5 3h4l2 5-2.5 1.5a12 12 0 0 0 6 6L16 13l5 2v4a2 2 0 0 1-2 2A16 16 0 0 1 3 5a2 2 0 0 1 2-2Z" /></S>;
