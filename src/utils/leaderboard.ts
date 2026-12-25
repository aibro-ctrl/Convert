export const LEADERBOARD_DIFFICULTIES = ['Легко', 'Средне', 'Сложно'] as const;
export type LeaderboardDifficulty = (typeof LEADERBOARD_DIFFICULTIES)[number];

export interface LeaderboardGame {
  name: string;
  difficulties: Record<LeaderboardDifficulty, string[]>;
}

export interface ParsedLeaderboard {
  kind: 'games' | 'pets';
  title: string;
  games: LeaderboardGame[];
  overallTitle: string;
  overall: string[];
  petEntries: string[];
}

const DIFFICULTY_RE = /^(Легко|Средне|Сложно)\s*:?\s*(.*)$/i;
const EMPTY_MARKER = /пока нет игроков|пока нет питомцев|пока ни у кого нет питомцев/i;

function splitEntries(value: string): string[] {
  return value
    .split(/\s+·\s+/)
    .map((part) => part.trim())
    .filter(Boolean)
    .filter((part) => !EMPTY_MARKER.test(part));
}

function emptyDifficulties(): Record<LeaderboardDifficulty, string[]> {
  return { 'Легко': [], 'Средне': [], 'Сложно': [] };
}

/** Parses both the current column-oriented bot message and legacy chat leaderboards. */
export function parseLeaderboard(text: string): ParsedLeaderboard {
  const lines = text.split(/\r?\n/).map((line) => line.trim()).filter(Boolean);
  const title = lines[0] || '🏆 Таблица лидеров';

  if (title.startsWith('🏆 Рейтинг питомцев')) {
    const petEntries = lines.slice(1).filter((line) => !EMPTY_MARKER.test(line));
    return { kind: 'pets', title, games: [], overallTitle: '', overall: [], petEntries };
  }

  const games: LeaderboardGame[] = [];
  let overallTitle = '';
  const overall: string[] = [];
  let currentGame: LeaderboardGame | null = null;
  let currentDifficulty: LeaderboardDifficulty | null = null;
  let inOverall = false;

  const flushGame = () => {
    if (currentGame) games.push(currentGame);
    currentGame = null;
    currentDifficulty = null;
  };

  for (const line of lines.slice(1)) {
    if (line.startsWith('📊')) {
      flushGame();
      inOverall = true;
      overallTitle = line;
      continue;
    }
    if (line.startsWith('🎮')) {
      if (inOverall) inOverall = false;
      flushGame();
      currentGame = { name: line.replace(/^🎮\s*/, '').trim(), difficulties: emptyDifficulties() };
      continue;
    }
    if (inOverall) {
      if (!EMPTY_MARKER.test(line)) overall.push(...splitEntries(line));
      continue;
    }
    if (!currentGame) continue;
    const match = line.match(DIFFICULTY_RE);
    if (match) {
      currentDifficulty = (match[1][0].toUpperCase() + match[1].slice(1).toLowerCase()) as LeaderboardDifficulty;
      const rest = (match[2] || '').trim();
      if (rest) currentGame.difficulties[currentDifficulty].push(...splitEntries(rest));
      continue;
    }
    if (currentDifficulty) {
      if (!EMPTY_MARKER.test(line)) currentGame.difficulties[currentDifficulty].push(...splitEntries(line));
    }
  }
  flushGame();

  return { kind: 'games', title, games, overallTitle: overallTitle || '📊 Общий рейтинг', overall, petEntries: [] };
}
