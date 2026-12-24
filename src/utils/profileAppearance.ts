/** Parsed appearance fields stored in the user's profile settings JSON. */
export interface ProfileAppearance {
  nicknameColor?: string;
  avatarFrame?: string;
}

const HEX_COLOR = /^#[0-9a-fA-F]{6}$/;
const ALLOWED_FRAMES = new Set(['none', 'leaves', 'web', 'snow', 'sun', 'moon', 'stars', 'hearts', 'fire', 'frost', 'flower', 'aurora', 'gold', 'neon', 'blossom', 'ocean', 'ember']);

export function parseProfileAppearance(settings: any): ProfileAppearance {
  const out: ProfileAppearance = {};
  const color = settings && typeof settings === 'object' ? settings.nicknameColor : null;
  if (typeof color === 'string' && HEX_COLOR.test(color)) out.nicknameColor = color;
  const frame = settings && typeof settings === 'object' ? settings.avatarFrame : null;
  if (typeof frame === 'string' && ALLOWED_FRAMES.has(frame) && frame !== 'none') out.avatarFrame = frame;
  return out;
}

export function normalizeAvatarFrame(frame: string | null | undefined): string {
  if (!frame || frame === 'none' || !ALLOWED_FRAMES.has(frame)) return '';
  return `cv-frame-${frame}`;
}

export function safeNicknameColor(color: string | null | undefined): string | undefined {
  return typeof color === 'string' && HEX_COLOR.test(color) ? color : undefined;
}

export const DRAWN_AVATAR_FRAMES = new Set(['leaves', 'web', 'snow', 'sun', 'moon', 'stars', 'hearts', 'fire', 'frost', 'flower']);

export const AVATAR_FRAME_OPTIONS: Array<{ id: string; label: string }> = [
  { id: 'none', label: 'Без рамки' },
  { id: 'leaves', label: 'Листья' },
  { id: 'web', label: 'Паутина' },
  { id: 'snow', label: 'Снежинка' },
  { id: 'sun', label: 'Солнце' },
  { id: 'moon', label: 'Луна' },
  { id: 'stars', label: 'Звёзды' },
  { id: 'hearts', label: 'Сердечки' },
  { id: 'fire', label: 'Пламя' },
  { id: 'frost', label: 'Мороз' },
  { id: 'flower', label: 'Цветы' },
  { id: 'aurora', label: 'Аврора' },
  { id: 'gold', label: 'Золото' },
  { id: 'neon', label: 'Неон' },
  { id: 'blossom', label: 'Сакура' },
  { id: 'ocean', label: 'Океан' },
  { id: 'ember', label: 'Угли' },
];

export const NICKNAME_COLOR_OPTIONS: Array<{ hex: string | null; label: string }> = [
  { hex: null, label: 'Авто' },
  { hex: '#7C3AED', label: 'Фиолетовый' },
  { hex: '#2563EB', label: 'Синий' },
  { hex: '#0891B2', label: 'Бирюзовый' },
  { hex: '#059669', label: 'Изумруд' },
  { hex: '#D97706', label: 'Янтарь' },
  { hex: '#E11D48', label: 'Роза' },
  { hex: '#DB2777', label: 'Розовый' },
];
