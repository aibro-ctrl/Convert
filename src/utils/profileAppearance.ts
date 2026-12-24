/** Parsed appearance fields stored in the user's profile settings JSON. */
export interface ProfileAppearance {
  nicknameColor?: string;
  avatarFrame?: string;
}

const HEX_COLOR = /^#[0-9a-fA-F]{6}$/;
const ALLOWED_FRAMES = new Set(['none', 'aurora', 'gold', 'neon', 'blossom', 'ocean', 'ember']);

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
