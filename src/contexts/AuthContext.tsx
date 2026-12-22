import React, { createContext, useContext, useState, useEffect, useCallback, useMemo, useRef } from 'react';
import { User, authAPI, authStorage } from '../utils/api';
import { useConnection } from './ConnectionContext';
import { primeKeyBackupPassword, clearKeyBackupPassword } from '../utils/e2ee';

interface SignUpResult {
  emailConfirmationRequired: boolean;
  user: User;
}

interface AuthContextType {
  user: User | null;
  loading: boolean;
  /** `identifier` may be an email or a username. `remember` controls localStorage vs sessionStorage. */
  signin: (identifier: string, password: string, remember?: boolean, totpCode?: string) => Promise<void>;
  signup: (email: string, password: string, username: string, displayName?: string, remember?: boolean) => Promise<SignUpResult>;
  completeQrLogin: (session: { user: User; access_token: string; refresh_token?: string | null }, remember?: boolean) => void;
  signout: () => void;
  refreshUser: () => Promise<void>;
  updateLastActivity: () => void;
}

export const AuthContext = createContext<AuthContextType | undefined>(undefined);

function persistSession(accessToken: string, refreshToken: string | null | undefined, user: User) {
  authStorage.set('access_token', accessToken);
  if (refreshToken) authStorage.set('refresh_token', refreshToken);
  authStorage.set('user', JSON.stringify(user));
}

export function AuthProvider({ children }: { children: React.ReactNode }) {
  const { reconnect: reconnectMesh } = useConnection();
  const [user, setUser] = useState<User | null>(null);
  const [loading, setLoading] = useState(true);
  const userRef = useRef<User | null>(null);
  userRef.current = user;

  const refreshAuthToken = useCallback(async (): Promise<boolean> => {
    const refreshToken = authStorage.get('refresh_token');
    if (!refreshToken) return false;
    try {
      const data = await authAPI.refreshToken(refreshToken);
      if (!data.access_token) return false;
      authStorage.set('access_token', data.access_token);
      if (data.refresh_token) authStorage.set('refresh_token', data.refresh_token);
      return true;
    } catch {
      return false;
    }
  }, []);

  const checkAuth = useCallback(async () => {
    const token = authStorage.get('access_token');
    if (!token) {
      setLoading(false);
      return;
    }
    try {
      const data = await authAPI.getMe();
      setUser(data.user);
      authStorage.set('user', JSON.stringify(data.user));
    } catch {
      // Access token may be expired: try one refresh before asking the user to sign in again.
      if (await refreshAuthToken()) {
        try {
          const retry = await authAPI.getMe();
          setUser(retry.user);
          authStorage.set('user', JSON.stringify(retry.user));
        } catch {
          setUser(null);
        }
      } else {
        setUser(null);
      }
    } finally {
      setLoading(false);
    }
  }, [refreshAuthToken]);

  useEffect(() => {
    // Let a fresh sign-in persist its token before the initial check runs.
    const timeoutId = setTimeout(checkAuth, 60);
    const onFocus = () => {
      // Refresh presence after the tab returns from background.
      if (userRef.current) authAPI.updateLastActivity().catch(() => undefined);
    };
    window.addEventListener('focus', onFocus);
    return () => {
      clearTimeout(timeoutId);
      window.removeEventListener('focus', onFocus);
    };
  }, [checkAuth]);

  const signin = useCallback(async (identifier: string, password: string, remember = true, totpCode?: string) => {
    const data = await authAPI.signin(identifier.trim(), password, totpCode);
    if (!data.access_token) throw new Error('Не удалось войти. Попробуйте ещё раз.');
    // Ephemeral in-memory password unlocks/writes the encrypted E2EE device-key backup for this session.
    primeKeyBackupPassword(password);
    authStorage.setRemembered(remember);
    persistSession(data.access_token, data.refresh_token, data.user);
    // Re-select the mesh route before the UI starts requests: the account may live on another
    // federation node, in which case traffic must use /gateway/<homeServerId> from the first call.
    await reconnectMesh();
    setUser(data.user);
  }, [reconnectMesh]);

  const completeQrLogin = useCallback((session: { user: User; access_token: string; refresh_token?: string | null }, remember = true) => {
    authStorage.setRemembered(remember);
    persistSession(session.access_token, session.refresh_token, session.user);
    setUser(session.user);
    void reconnectMesh();
  }, [reconnectMesh]);

  const signup = useCallback(async (email: string, password: string, username: string, displayName?: string, remember = true): Promise<SignUpResult> => {
    const data = await authAPI.signup(email.trim(), password, username.trim(), displayName?.trim());
    if (data.email_confirmation_required || !data.access_token) {
      return { emailConfirmationRequired: true, user: data.user };
    }
    primeKeyBackupPassword(password);
    authStorage.setRemembered(remember);
    persistSession(data.access_token, data.refresh_token, data.user);
    setUser(data.user);
    void reconnectMesh();
    return { emailConfirmationRequired: false, user: data.user };
  }, [reconnectMesh]);

  const signout = useCallback(() => {
    // Revoke the GoTrue session in the background; local state is cleared immediately.
    authAPI.signout().catch(() => undefined);
    authStorage.clearSession();
    clearKeyBackupPassword();
    try { sessionStorage.removeItem('session_encryption_key'); } catch { /* ignore */ }
    setUser(null);
    void reconnectMesh();
  }, [reconnectMesh]);

  const refreshUser = useCallback(async () => {
    try {
      const data = await authAPI.getMe();
      setUser(data.user);
      authStorage.set('user', JSON.stringify(data.user));
    } catch {
      // keep the last known profile if the network is temporarily unavailable
    }
  }, []);

  const updateLastActivity = useCallback(() => {
    if (!userRef.current) return;
    authAPI.updateLastActivity().catch(() => undefined);
  }, []);

  const value = useMemo<AuthContextType>(() => ({
    user,
    loading,
    signin,
    signup,
    completeQrLogin,
    signout,
    refreshUser,
    updateLastActivity,
  }), [user, loading, signin, signup, completeQrLogin, signout, refreshUser, updateLastActivity]);

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth() {
  const context = useContext(AuthContext);
  if (!context) throw new Error('useAuth must be used within AuthProvider');
  return context;
}

