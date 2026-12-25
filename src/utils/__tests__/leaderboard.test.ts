import { describe, expect, it } from 'vitest';
import { parseLeaderboard } from '../leaderboard';

describe('parseLeaderboard', () => {
  it('parses the column-oriented games leaderboard with all difficulties', () => {
    const text = [
      '🏆 Таблица лидеров',
      '',
      '🎮 Анаграммы',
      'Легко: Пока нет игроков 🎯',
      'Средне: Пока нет игроков 🎯',
      'Сложно: Пока нет игроков 🎯',
      '',
      '🎮 Викторина',
      'Легко: 🥇 Алиса — 1 очк. · 🥈 Боб — 2 очк.',
      'Средне: Пока нет игроков 🎯',
      'Сложно: Пока нет игроков 🎯',
      '',
      '🎮 Крокодил',
      'Легко: Пока нет игроков 🎯',
      'Средне: Пока нет игроков 🎯',
      'Сложно: Пока нет игроков 🎯',
      '',
      '📊 Общий рейтинг',
      '🥇 Алиса — 1 очк.',
    ].join('\n');
    const parsed = parseLeaderboard(text);
    expect(parsed.kind).toBe('games');
    expect(parsed.games.map((g) => g.name)).toEqual(['Анаграммы', 'Викторина', 'Крокодил']);
    expect(parsed.games[0].difficulties['Легко']).toEqual([]);
    expect(parsed.games[1].difficulties['Легко']).toEqual(['🥇 Алиса — 1 очк.', '🥈 Боб — 2 очк.']);
    expect(parsed.games[1].difficulties['Средне']).toEqual([]);
    expect(parsed.overall).toEqual(['🥇 Алиса — 1 очк.']);
  });

  it('parses legacy messages where difficulty and result are on separate lines', () => {
    const text = [
      '🏆 Таблица лидеров',
      '',
      '🎮 Анаграммы',
      'Легко',
      'Пока нет игроков 🎯',
      'Средне',
      'Пока нет игроков 🎯',
      'Сложно',
      'Пока нет игроков 🎯',
      '🎮 Викторина',
      'Легко',
      '🥇 Алиса — 1 очк.',
      'Средне',
      'Пока нет игроков 🎯',
      'Сложно',
      'Пока нет игроков 🎯',
      '📊 Общий рейтинг',
      '🥇 Алиса — 1 очк.',
    ].join('\n');
    const parsed = parseLeaderboard(text);
    expect(parsed.games).toHaveLength(2);
    expect(parsed.games[0].difficulties['Легко']).toEqual([]);
    expect(parsed.games[1].difficulties['Легко']).toEqual(['🥇 Алиса — 1 очк.']);
    expect(parsed.overall).toEqual(['🥇 Алиса — 1 очк.']);
  });

  it('parses pet leaderboard entries', () => {
    const parsed = parseLeaderboard('🏆 Рейтинг питомцев\n\n🥇 🐱 Барсик · Алиса · ур. 2 · рейтинг 20 · бои 1/0');
    expect(parsed.kind).toBe('pets');
    expect(parsed.petEntries).toEqual(['🥇 🐱 Барсик · Алиса · ур. 2 · рейтинг 20 · бои 1/0']);
  });

  it('returns empty tables for an empty leaderboard', () => {
    const parsed = parseLeaderboard('🏆 Таблица лидеров\n\n📊 Общий рейтинг\nПока нет игроков 🎯');
    expect(parsed.games).toEqual([]);
    expect(parsed.overall).toEqual([]);
  });
});
