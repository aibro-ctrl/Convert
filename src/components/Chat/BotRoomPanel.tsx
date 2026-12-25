import React, { useEffect, useState } from 'react';
import { Room, botAPI } from '../../utils/api';
import { Button } from '../ui/button';
import { Input } from '../ui/input';
import { toast } from '../ui/sonner';

/** Native room helper UI: only launches games; all game rules play out in chat messages. */
export function BotRoomPanel({ room, onLaunched }: { room: Room; onLaunched?: () => void }) {
  const features = room.features;
  const [santa, setSanta] = useState<any>(null);
  const [wish, setWish] = useState('');
  const [difficulty, setDifficulty] = useState<'легко' | 'средне' | 'сложно'>('средне');
  const [busy, setBusy] = useState(false);

  const load = async () => {
    if (!features?.secretSanta) return;
    try {
      const s = await botAPI.santaState(room.id);
      setSanta(s);
      setWish(s?.myWish || '');
    } catch { /* module might be disabled */ }
  };

  useEffect(() => { void load(); }, [room.id, features?.secretSanta]);

  if (!features || room.type === 'dm' || room.is_favorites) return null;
  const nothing = !features.games && !features.horoscope && !features.secretSanta && !features.pets && !features.captcha && !features.birthdays;
  if (nothing) {
    return (
      <div className="cv-info__section">
        <div className="cv-info__section-title">Помощник комнаты</div>
        <p style={{ fontSize: 13, opacity: .8, margin: 0 }}>
          Все функции помощника сейчас выключены. Создатель комнаты или назначенный помощник может включить их в разделе «Управление чатом».
        </p>
      </div>
    );
  }

  const run = async (fn: () => Promise<any>, ok?: string, closeAfter = false) => {
    setBusy(true);
    try {
      const res = await fn();
      if (res?.state !== undefined && features.secretSanta) setSanta(res.state ?? null);
      if (ok) toast.success(ok);
      if (closeAfter) onLaunched?.();
    } catch (e: any) {
      toast.error(e?.message || 'Не удалось выполнить действие');
    } finally { setBusy(false); void load(); }
  };

  return (
    <div className="cv-info__section" style={{ display: 'grid', gap: 12 }}>
      <div className="cv-info__section-title">Помощник комнаты</div>

      {features.games && (
        <div style={{ border: '1px solid var(--cv-border, rgba(255,255,255,.12))', borderRadius: 12, padding: 10, display: 'grid', gap: 8 }}>
          <strong style={{ fontSize: 13 }}>🎮 Игры</strong>
          <p style={{ fontSize: 12, margin: 0, opacity: .8 }}>
            Выберите сложность и запустите игру. Все раунды, подсказки и ответы приходят в чат. В чате можно написать «слово», «лидеры» или «стоп».
          </p>
          <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
            {(['легко', 'средне', 'сложно'] as const).map((level) => (
              <Button key={level} size="sm" variant={difficulty === level ? 'default' : 'outline'} disabled={busy} onClick={() => setDifficulty(level)}>
                {level === 'легко' ? 'Легко' : level === 'средне' ? 'Средне' : 'Сложно'}
              </Button>
            ))}
          </div>
          <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
            <Button size="sm" variant="outline" disabled={busy} onClick={() => void run(() => botAPI.startGame(room.id, 'anagram', difficulty), 'Анаграммы запущены — играйте в чате', true)}>Анаграммы</Button>
            <Button size="sm" variant="outline" disabled={busy} onClick={() => void run(() => botAPI.startGame(room.id, 'quiz', difficulty), 'Викторина запущена — играйте в чате', true)}>Викторина</Button>
            <Button size="sm" variant="outline" disabled={busy} onClick={() => void run(() => botAPI.startGame(room.id, 'crocodile', difficulty), 'Крокодил запущен — играйте в чате', true)}>Крокодил</Button>
          </div>
        </div>
      )}

      {features.horoscope && (
        <div style={{ border: '1px solid var(--cv-border, rgba(255,255,255,.12))', borderRadius: 12, padding: 10, display: 'grid', gap: 6 }}>
          <strong style={{ fontSize: 13 }}>🔮 Гороскоп</strong>
          <Button size="sm" variant="outline" disabled={busy} onClick={() => void run(() => botAPI.postHoroscope(room.id), 'Гороскоп отправлен в чат', true)}>Отправить гороскоп в чат</Button>
        </div>
      )}

      {features.secretSanta && santa && (
        <div style={{ border: '1px solid var(--cv-border, rgba(255,255,255,.12))', borderRadius: 12, padding: 10, display: 'grid', gap: 8 }}>
          <strong style={{ fontSize: 13 }}>🎅 Тайный Санта</strong>
          <div style={{ fontSize: 12, opacity: .85 }}>Участников: {(santa.participants || []).length}</div>
          <Input value={wish} onChange={(e) => setWish(e.target.value)} placeholder="Пожелание (что хотите получить)" />
          <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
            <Button size="sm" disabled={busy} onClick={() => void run(() => botAPI.santaAction(room.id, 'join', wish), santa.joined ? 'Пожелание обновлено' : 'Вы записаны в Тайного Санту')}>{santa.joined ? 'Обновить пожелание' : 'Участвовать'}</Button>
            {santa.joined && !santa.drawn && <Button size="sm" variant="outline" disabled={busy} onClick={() => void run(() => botAPI.santaAction(room.id, 'leave'), 'Вы вышли из Тайного Санты')}>Выйти</Button>}
            {!santa.drawn && <Button size="sm" variant="outline" disabled={busy} onClick={() => void run(() => botAPI.santaAction(room.id, 'draw'), 'Жеребьёвка проведена')}>Провести жеребьёвку</Button>}
          </div>
          {santa.recipient && (
            <div style={{ fontSize: 13 }}>
              Ваш подопечный: <b>{santa.recipient.name}</b> (@{santa.recipient.username})
              {santa.recipient.wish ? <div style={{ opacity: .85 }}>Пожелание: {santa.recipient.wish}</div> : null}
            </div>
          )}
        </div>
      )}

      {(features.pets || features.captcha || features.birthdays) && (
        <div style={{ fontSize: 12, opacity: .75, display: 'grid', gap: 4 }}>
          {features.birthdays && <div>🎂 Поздравления с днём рождения включены</div>}
          {features.pets && <div>🐾 Тамагочи доступен в профиле пользователя</div>}
          {features.captcha && <div>🛡 Капча для новых участников включена</div>}
        </div>
      )}
    </div>
  );
}
