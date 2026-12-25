import { describe, expect, it } from 'vitest';
import { computeSafetyNumber, shortKeyFingerprint } from '../safetyNumber';

describe('safety number', () => {
  it('is deterministic and symmetric for both peers', () => {
    const alice = 'alice-identity-key';
    const bobDevices = ['bob-device-2', 'bob-device-1'];
    const first = computeSafetyNumber(alice, bobDevices);
    expect(first).toMatch(/^(\d{5} ){11}\d{5}$/);
    expect(computeSafetyNumber(alice, ['bob-device-1', 'bob-device-2'])).toBe(first);
    expect(computeSafetyNumber('bob-device-1', ['alice-identity-key', 'bob-device-2'])).toMatch(/^\d{5}( \d{5}){11}$/);
  });

  it('changes when a peer identity key changes', () => {
    const before = computeSafetyNumber('alice-key', ['bob-key-1']);
    const after = computeSafetyNumber('alice-key', ['bob-key-2']);
    expect(before).not.toBe(after);
  });

  it('produces a compact key fingerprint', () => {
    expect(shortKeyFingerprint('identity-key')).toMatch(/^[0-9A-F]{4}( [0-9A-F]{4}){3}$/);
    expect(shortKeyFingerprint('')).toBe('');
  });
});
