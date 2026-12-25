import { sha256 } from '@noble/hashes/sha2.js';

function hex(bytes: Uint8Array): string {
  let out = '';
  for (let i = 0; i < bytes.length; i++) out += bytes[i].toString(16).padStart(2, '0');
  return out;
}

/**
 * Deterministic 60-digit safety number from the local identity key and the peer's
 * active device identity keys. Both sides compute the same value by sorting keys.
 */
export function computeSafetyNumber(ownIdentityKey: string, peerIdentityKeys: string[]): string {
  const peer = Array.from(new Set(peerIdentityKeys.map((key) => key.trim()).filter(Boolean))).sort();
  const material = `convert-safety-v1:${ownIdentityKey.trim()}|${peer.join('|')}`;
  const enc = new TextEncoder();
  const first = sha256(enc.encode(material));
  const second = sha256(enc.encode(`${material}:2`));
  const digest = new Uint8Array(64);
  digest.set(first, 0);
  digest.set(second, 32);
  const groups: string[] = [];
  for (let i = 0; i < 12; i++) {
    const offset = i * 4;
    const value = (
      (digest[offset] << 24) |
      (digest[offset + 1] << 16) |
      (digest[offset + 2] << 8) |
      digest[offset + 3]
    ) >>> 0;
    groups.push(String(value % 100000).padStart(5, '0'));
  }
  return groups.join(' ');
}

/** Short hex fingerprint for debugging/key comparison UI. */
export function shortKeyFingerprint(identityKey: string): string {
  const normalized = identityKey.trim();
  if (!normalized) return '';
  return hex(sha256(new TextEncoder().encode(normalized))).slice(0, 16).replace(/(.{4})/g, '$1 ').trim().toUpperCase();
}
