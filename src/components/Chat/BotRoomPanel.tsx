import React, { useEffect, useState } from 'react';
import { Room, botAPI } from '../../utils/api';
import { Button } from '../ui/button';
import { Input } from '../ui/input';
import { toast } from '../ui/sonner';
import { useAchievements } from '../../contexts/AchievementsContext';

/** Native room helper UI: launches games/forecasts and social pet actions; all details stay in chat. */
export function BotRoomPanel({ room, onLaunched, hideTitle = false }: { room: Room; onLaunched?: () => void; hideTitle?: boolean }) {
  const features = room.features;
  const { tracker } = useAchievements();
  const [santa, setSanta] = useState<any>(null);
  const [wish, setWish] = useState('');
  const [difficulty, setDifficulty] = useState<'легко' | 'средне' | 'сложно'>('средне');
  const [battleTarget, setBattleTarget] = useState('');
  const [busy, setBusy] = useState(false);

  const load = async () => {
    if (!features?.assistant || !features?.secretSanta) return;
    try {
      const s = await botAPI.santaState(room.id);
      setSanta(s);
      setWish(s?.myWish || '');
    } catch { /* module might be disabled */ }
  };

  useEffect(() => { void load(); }, [room.id, features?.assistant, features?.secretSanta]);

  if (!features || room.type === 'dm' || room.is_favorites || features.assistant === false) return null;
  const nothing = !features.games && !features.horoscope && !features.secretSanta && !features.pets && !features.captcha && !features.birthdays;
  if (nothing) {
    return (
      <div className="cv-info__section">
        {!hideTitle && <div className="cv-info__section-title">Помощник комнаты</div>}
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
      void tracker?.refreshFromServer();
      if (closeAfter) onLaunched?.();
      return res;
    } catch (e: any) {
      toast.error(e?.message || 'Не удалось выполнить действие');
      return null;
    } finally { setBusy(false); void load(); }
  };

  const box: React.CSSProperties = { border: '1px solid var(--cv-border, rgba(255,255,255,.12))', borderRadius: 12, padding: 10, display: 'grid', gap: 8 };

  return (
    <div className="cv-info__section" style={{ display: 'grid', gap: 12 }}>
      {!hideTitle && <div className="cv-info__section-title">Помощник комнаты</div>}

      {features.games && (
        <div style={box}>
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
          <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
            <Button size="sm" variant="outline" disabled={busy} onClick={() => void run(() => botAPI.gameAction(room.id, 'guess', 'лидеры'), 'Рейтинг отправлен в чат', true)}>🏆 Рейтинг в чат</Button>
            <Button size="sm" variant="outline" disabled={busy} onClick={() => void run(() => botAPI.gameAction(room.id, 'stop'), 'Игра остановлена', true)}>⏹ Стоп</Button>
          </div>
        </div>
      )}

      {features.horoscope && (
        <div style={box}>
          <strong style={{ fontSize: 13 }}>🔮 Гороскоп</strong>
          <Button size="sm" variant="outline" disabled={busy} onClick={() => void run(() => botAPI.postHoroscope(room.id), 'Гороскоп отправлен в чат', true)}>Отправить гороскоп в чат</Button>
        </div>
      )}

      {features.pets && (
        <div style={box}>
          <strong style={{ fontSize: 13 }}>🐾 Тамагочи</strong>
          <p style={{ fontSize: 12, margin: 0, opacity: .8 }}>
            Уход и прокачка — в «Настройки → Тамагочи». В чат можно отправить карточку питомца, рейтинг или вызвать соперника на бой.
          </p>
          <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
            <Button size="sm" variant="outline" disabled={busy} onClick={() => void run(() => botAPI.postPet(room.id), 'Карточка питомца отправлена', true)}>Показать питомца</Button>
            <Button size="sm" variant="outline" disabled={busy} onClick={() => void run(() => botAPI.postPetRating(room.id), 'Рейтинг питомцев отправлен', true)}>🏆 Рейтинг питомцев</Button>
            <Button size="sm" variant="outline" disabled={busy} onClick={() => void run(() => botAPI.petRoomBattle(room.id), 'Рейтинговый бой проведён', true)}>⚔️ Рейтинговый бой</Button>
          </div>
          <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
            <Input value={battleTarget} onChange={(e) => setBattleTarget(e.target.value)} placeholder="Ник соперника (@username)" style={{ maxWidth: 200 }} />
            <Button size="sm" variant="outline" disabled={busy || !battleTarget.trim()} onClick={() => void run(() => botAPI.petRoomBattle(room.id, battleTarget.trim()), 'Бой проведён', true)}>Вызвать на бой</Button>
          </div>
        </div>
      )}

      {features.secretSanta && santa && (
        <div style={box}>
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

      {(features.captcha || features.birthdays) && (
        <div style={{ fontSize: 12, opacity: .75, display: 'grid', gap: 4 }}>
          {features.birthdays && <div>🎂 Поздравления с днём рождения включены</div>}
          {features.captcha && <div>🛡 Капча для новых участников включена</div>}
        </div>
      )}
    </div>
  );
}
