import { beforeEach, describe, expect, it } from 'vitest';
import { applyPresenceEvent, isUserOnline, resetPresence, subscribePresence } from '../presence';

describe('presence store', () => {
  beforeEach(() => resetPresence());

  it('uses fallback status until the first hello snapshot arrives', () => {
    expect(isUserOnline('u1', true)).toBe(true);
    expect(isUserOnline('u2', false)).toBe(false);
    applyPresenceEvent({ type: 'hello', payload: { online: ['u1'] } });
    expect(isUserOnline('u1', false)).toBe(true);
    expect(isUserOnline('u2', true)).toBe(false);
  });

  it('updates online state from presence frames and notifies subscribers', () => {
    let calls = 0;
    const unsubscribe = subscribePresence(() => { calls += 1; });
    applyPresenceEvent({ type: 'hello', payload: { online: [] } });
    applyPresenceEvent({ type: 'presence', payload: { userId: 'u3', online: true } });
    expect(isUserOnline('u3')).toBe(true);
    applyPresenceEvent({ type: 'presence', payload: { userId: 'u3', online: false } });
    expect(isUserOnline('u3')).toBe(false);
    expect(calls).toBe(3);
    unsubscribe();
    applyPresenceEvent({ type: 'presence', payload: { userId: 'u4', online: true } });
    expect(calls).toBe(3);
  });

  it('resets to fallback mode and notifies listeners', () => {
    let calls = 0;
    subscribePresence(() => { calls += 1; });
    applyPresenceEvent({ type: 'hello', payload: { online: ['u1'] } });
    resetPresence();
    expect(isUserOnline('u1', true)).toBe(true);
    expect(isUserOnline('u1', false)).toBe(false);
    expect(calls).toBe(2);
  });
});
