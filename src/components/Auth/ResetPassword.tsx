import React, { useState, useEffect } from 'react';
import { Button } from '../ui/button';
import { Input } from '../ui/input';
import { Label } from '../ui/label';
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '../ui/card';
import { toast } from '../ui/sonner';
import { authAPI } from '../../utils/api';

interface ResetPasswordProps {
  onSuccess: () => void;
  onCancel: () => void;
}

/** Reads Supabase recovery tokens from the URL hash (?error_description= is also handled). */
function readRecoveryToken(): { token: string | null; error: string | null } {
  const hash = window.location.hash.startsWith('#') ? window.location.hash.slice(1) : '';
  const params = new URLSearchParams(hash);
  if (!params.get('access_token')) {
    const query = new URLSearchParams(window.location.search);
    const error = params.get('error_description') || query.get('error_description');
    return { token: null, error };
  }
  const type = params.get('type');
  if (type && type !== 'recovery') return { token: null, error: 'Ссылка не предназначена для восстановления пароля' };
  return { token: params.get('access_token'), error: params.get('error_description') };
}

export function ResetPassword({ onSuccess, onCancel }: ResetPasswordProps) {
  const [newPassword, setNewPassword] = useState('');
  const [confirmPassword, setConfirmPassword] = useState('');
  const [loading, setLoading] = useState(false);
  const [token, setToken] = useState<string | null>(null);
  const [checking, setChecking] = useState(true);

  useEffect(() => {
    const result = readRecoveryToken();
    if (result.token) {
      setToken(result.token);
    } else {
      toast.error('Ссылка недействительна', {
        description: result.error || 'Запросите новую ссылку для восстановления пароля',
      });
      const timer = setTimeout(onCancel, 2500);
      return () => clearTimeout(timer);
    }
    setChecking(false);
    return undefined;
  }, [onCancel]);

  const handleResetPassword = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!newPassword.trim() || !confirmPassword.trim()) {
      toast.error('Заполните все поля', { description: 'Введите новый пароль и подтверждение' });
      return;
    }
    if (newPassword.length < 8) {
      toast.error('Пароль слишком короткий', { description: 'Пароль должен содержать минимум 8 символов' });
      return;
    }
    if (newPassword !== confirmPassword) {
      toast.error('Пароли не совпадают', { description: 'Введённые пароли должны совпадать' });
      return;
    }
    if (!token) return;
    setLoading(true);
    try {
      await authAPI.resetPassword(token, newPassword);
      toast.success('Пароль успешно изменён!', { description: 'Теперь вы можете войти с новым паролем' });
      window.history.replaceState(null, '', '/');
      setTimeout(onSuccess, 800);
    } catch (error: any) {
      toast.error('Ошибка', { description: error.message || 'Не удалось обновить пароль' });
    } finally {
      setLoading(false);
    }
  };

  if (checking || !token) {
    return (
      <Card className="w-full max-w-md">
        <CardHeader>
          <CardTitle>Проверка...</CardTitle>
          <CardDescription>Проверяем ссылку для восстановления пароля</CardDescription>
        </CardHeader>
        <CardContent>
          <div className="flex justify-center py-4">
            <div className="animate-spin rounded-full h-8 w-8 border-b-2 border-primary"></div>
          </div>
        </CardContent>
      </Card>
    );
  }

  return (
    <Card className="w-full max-w-md">
      <CardHeader>
        <CardTitle>Новый пароль</CardTitle>
        <CardDescription>Введите новый пароль для вашей учётной записи</CardDescription>
      </CardHeader>
      <CardContent>
        <form onSubmit={handleResetPassword} className="space-y-4">
          <div className="space-y-2">
            <Label htmlFor="new-password">Новый пароль</Label>
            <Input id="new-password" type="password" value={newPassword} onChange={(e) => setNewPassword(e.target.value)} required minLength={8} placeholder="••••••••" autoFocus />
          </div>
          <div className="space-y-2">
            <Label htmlFor="confirm-password">Подтвердите пароль</Label>
            <Input id="confirm-password" type="password" value={confirmPassword} onChange={(e) => setConfirmPassword(e.target.value)} required minLength={8} placeholder="••••••••" />
          </div>
          <div className="flex gap-2">
            <Button type="button" variant="outline" className="flex-1" onClick={onCancel} disabled={loading}>
              Отмена
            </Button>
            <Button type="submit" className="flex-1" disabled={loading}>
              {loading ? 'Сохранение...' : 'Изменить пароль'}
            </Button>
          </div>
        </form>
      </CardContent>
    </Card>
  );
}
