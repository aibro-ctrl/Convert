import { describe, expect, it } from 'vitest';
import { findUnreadBoundary } from '../chatUnread';

const msg = (id: string, at: string, sender = 'other') => ({ id, created_at: at, sender_id: sender });

describe('findUnreadBoundary', () => {
  it('finds the last read message and reports unread messages after it', () => {
    const messages = [
      msg('m1', '2026-01-01T10:00:00Z'),
      msg('m2', '2026-01-01T10:01:00Z'),
      msg('m3', '2026-01-01T10:02:00Z'),
    ];
    expect(findUnreadBoundary(messages, '2026-01-01T10:01:00Z', 'me')).toEqual({
      lastReadMessageId: 'm2',
      hasUnread: true,
    });
  });

  it('does not show the divider when the boundary is already the latest message', () => {
    const messages = [
      msg('m1', '2026-01-01T10:00:00Z'),
      msg('m2', '2026-01-01T10:01:00Z'),
    ];
    expect(findUnreadBoundary(messages, '2026-01-01T10:05:00Z', 'me')).toEqual({
      lastReadMessageId: 'm2',
      hasUnread: false,
    });
  });

  it('ignores own messages after the read boundary when deciding unread state', () => {
    const messages = [
      msg('m1', '2026-01-01T10:00:00Z', 'other'),
      msg('m2', '2026-01-01T10:02:00Z', 'me'),
    ];
    expect(findUnreadBoundary(messages, '2026-01-01T10:01:00Z', 'me')).toEqual({
      lastReadMessageId: 'm1',
      hasUnread: false,
    });
  });

  it('returns no boundary without a read timestamp', () => {
    expect(findUnreadBoundary([msg('m1', '2026-01-01T10:00:00Z')], null, 'me')).toEqual({
      lastReadMessageId: null,
      hasUnread: false,
    });
  });
});
