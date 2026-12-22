import { Room, DirectMessage, User } from './api';

export interface InAppNotification {
  type: 'message' | 'dm' | 'friend_request';
  from: User;
  content?: string;
  room?: Room;
  dm?: DirectMessage;
}

/** App-styled incoming-message/request banner. Replaces the legacy window.showNotificationToast bridge. */
export function showInAppNotification(notification: InAppNotification): void {
  window.dispatchEvent(new CustomEvent<InAppNotification>('convert:in-app-notification', { detail: notification }));
}
