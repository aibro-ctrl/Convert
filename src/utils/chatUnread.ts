// Unread divider boundary shared by chat views. Kept pure so the "Новые сообщения" logic can be
// tested without mounting the chat component.

export interface UnreadBoundaryMessage {
  id: string;
  created_at: string;
  sender_id?: string | null;
}

export interface UnreadBoundary {
  /** Last message that existed at/before the user's last read timestamp. */
  lastReadMessageId: string | null;
  /** True when there is at least one message from another user after the read boundary. */
  hasUnread: boolean;
}

export function findUnreadBoundary(
  messages: UnreadBoundaryMessage[],
  lastReadAt: string | null | undefined,
  userId: string | null | undefined,
): UnreadBoundary {
  if (!messages.length || !lastReadAt) return { lastReadMessageId: null, hasUnread: false };
  const lastReadTime = new Date(lastReadAt).getTime();
  if (!Number.isFinite(lastReadTime) || lastReadTime <= 0) return { lastReadMessageId: null, hasUnread: false };

  let boundaryIndex = -1;
  // Prefer the last message from another user that was already read.
  for (let i = messages.length - 1; i >= 0; i--) {
    const message = messages[i];
    const time = new Date(message.created_at).getTime();
    if (Number.isFinite(time) && time <= lastReadTime && message.sender_id !== userId) {
      boundaryIndex = i;
      break;
    }
  }
  // Fallback: any message (for example only own messages existed before the read timestamp).
  if (boundaryIndex < 0) {
    for (let i = messages.length - 1; i >= 0; i--) {
      const message = messages[i];
      const time = new Date(message.created_at).getTime();
      if (Number.isFinite(time) && time <= lastReadTime) {
        boundaryIndex = i;
        break;
      }
    }
  }
  if (boundaryIndex < 0) return { lastReadMessageId: null, hasUnread: false };
  const hasUnread = messages
    .slice(boundaryIndex + 1)
    .some((message) => !userId || message.sender_id !== userId);
  return { lastReadMessageId: messages[boundaryIndex].id, hasUnread };
}
