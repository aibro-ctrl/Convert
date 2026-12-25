import React, { useEffect, useState } from 'react';
import { Room, botAPI } from '../../utils/api';
import { Button } from '../ui/button';
import { Input } from '../ui/input';
import { toast } from '../ui/sonner';

/** Native room helper UI (games, horoscope, secret santa and module status). */
export function BotRoomPanel({ room }: { room: Room }) {
  const features = room.features;
  const [game, setGame] = useState<any>(null);
  const [santa, setSanta] = useState<any>(null);
  const [wish, setWish] = useState('');
  const [guess, setGuess] = useState('');
  const [busy, setBusy] = useState(false);
  const [result, setResult] = useState<string | null>(null);

  const load = async () => {
    if (!features) return;
    try {
      if (features.games) setGame(await botAPI.gameState(room.id));
      if (features.secretSanta) {
        const s = await botAPI.santaState(room.id);
        setSanta(s);
        setWish(s?.myWish || '');
      }
    } catch { /* module might be disabled */ }
  };

  useEffect(() => { void load(); }, [room.id, features?.games, features?.secretSanta]);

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

  const run = async (fn: () => Promise<any>, ok?: string) => {
    setBusy(true); setResult(null);
    try {
      const res = await fn();
      if (res?.state) {
        if (features.games) setGame((prev: any) => res.state ?? prev);
        if (features.secretSanta) setSanta(res.state ?? null);
      } else if (res?.state === undefined && res?.kind) setGame(res);
      if (ok) toast.success(ok);
      if (res?.correct === true) toast.success('Верно!');
      if (res?.correct === false) toast.info('Пока неверно — попробуйте ещё раз');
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
          {game?.active ? (
            <>
              <p style={{ fontSize: 13, margin: 0 }}>{game.prompt}</p>
              {game.secret && <p style={{ fontSize: 12, margin: 0, opacity: .8 }}>Ваше слово (ведущий): <b>{game.secret}</b></p>}
              {game.kind === 'quiz' && (game.options || []).map((opt: string) => (
                <Button key={opt} size="sm" variant="outline" disabled={busy} onClick={() => void run(() => botAPI.gameAction(room.id, 'guess', opt))}>{opt}</Button>
              ))}
              {game.kind !== 'quiz' && (
                <div style={{ display: 'flex', gap: 6 }}>
                  <Input value={guess} onChange={(e) => setGuess(e.target.value)} placeholder="Ваш ответ" onKeyDown={(e) => { if (e.key === 'Enter' && guess.trim()) { const text = guess; setGuess(''); void run(() => botAPI.gameAction(room.id, 'guess', text)); } }} />
                  <Button size="sm" disabled={busy || !guess.trim()} onClick={() => { const text = guess; setGuess(''); void run(() => botAPI.gameAction(room.id, 'guess', text)); }}>Ответить</Button>
                </div>
              )}
              <Button size="sm" variant="outline" disabled={busy} onClick={() => void run(() => botAPI.gameAction(room.id, 'stop'))}>Остановить игру</Button>
            </>
          ) : (
            <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
              <Button size="sm" variant="outline" disabled={busy} onClick={() => void run(() => botAPI.startGame(room.id, 'anagram'))}>Анаграмма</Button>
              <Button size="sm" variant="outline" disabled={busy} onClick={() => void run(() => botAPI.startGame(room.id, 'quiz'))}>Викторина</Button>
              <Button size="sm" variant="outline" disabled={busy} onClick={() => void run(() => botAPI.startGame(room.id, 'crocodile'))}>Крокодил</Button>
            </div>
          )}
          {game?.scores?.length > 0 && (
            <div style={{ fontSize: 12, opacity: .85 }}>
              {game.scores.slice(0, 5).map((s: any, i: number) => <div key={s.username}>{i + 1}. {s.name} — {s.points}</div>)}
            </div>
          )}
        </div>
      )}

      {features.horoscope && (
        <div style={{ border: '1px solid var(--cv-border, rgba(255,255,255,.12))', borderRadius: 12, padding: 10, display: 'grid', gap: 6 }}>
          <strong style={{ fontSize: 13 }}>🔮 Гороскоп</strong>
          <Button size="sm" variant="outline" disabled={busy} onClick={() => void run(() => botAPI.postHoroscope(room.id), 'Гороскоп отправлен в чат')}>Отправить гороскоп в чат</Button>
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
      {result && <div style={{ fontSize: 12 }}>{result}</div>}
    </div>
  );
}
