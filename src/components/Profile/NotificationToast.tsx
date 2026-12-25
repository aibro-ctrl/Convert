import React, { useState, useEffect } from 'react';
import { Button } from '../ui/button';
import { Card, CardContent } from '../ui/card';
import { User as UserIcon, X, MessageCircle, UserPlus } from '../ui/icons';
import { User, Room, DirectMessage } from '../../utils/api';
import { InAppNotification, showInAppNotification } from '../../utils/inAppNotify';

interface ToastNotification {
  id: string;
  type: 'message' | 'dm' | 'friend_request';
  from: User;
  content?: string;
  room?: Room;
  dm?: DirectMessage;
  timestamp: number;
}

interface NotificationToastProps {
  onOpenChat?: (room: Room) => void;
  onOpenDM?: (dm: DirectMessage) => void;
  onOpenFriendRequests?: () => void;
  currentUserId: string;
}

export function NotificationToast({ onOpenChat, onOpenDM, onOpenFriendRequests, currentUserId }: NotificationToastProps) {
  const [notifications, setNotifications] = useState<ToastNotification[]>([]);

  const addNotification = (notification: Omit<ToastNotification, 'id' | 'timestamp'>) => {
    const newNotification: ToastNotification = {
      ...notification,
      id: (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') ? crypto.randomUUID() : `n-${Date.now()}-${Math.random().toString(36).slice(2)}`,
      timestamp: Date.now(),
    };
    
    setNotifications(prev => [...prev, newNotification]);
    
    // Автоматически убрать через 5 секунд
    setTimeout(() => {
      removeNotification(newNotification.id);
    }, 5000);
  };

  const removeNotification = (id: string) => {
    setNotifications(prev => prev.filter(n => n.id !== id));
  };

  // Входящие уведомления приходят через типизированное DOM-событие (без глобального legacy-моста).
  useEffect(() => {
    const handler = (event: Event) => {
      const detail = (event as CustomEvent<InAppNotification>).detail;
      if (detail?.from) addNotification(detail);
    };
    window.addEventListener('convert:in-app-notification', handler);
    return () => window.removeEventListener('convert:in-app-notification', handler);
  }, []);

  const handleClick = (notification: ToastNotification) => {
    if (notification.type === 'message' && notification.room && onOpenChat) {
      onOpenChat(notification.room);
    } else if (notification.type === 'dm' && notification.dm && onOpenDM) {
      onOpenDM(notification.dm);
    } else if (notification.type === 'friend_request' && onOpenFriendRequests) {
      onOpenFriendRequests();
    }
    removeNotification(notification.id);
  };

  const getNotificationColor = (type: string) => {
    switch (type) {
      case 'dm':
      case 'message':
        return '#3b82f6'; // blue
      case 'friend_request':
        return '#10b981'; // green
      default:
        return '#6366f1'; // indigo
    }
  };

  return (
    <div className="cv-notif-stack" aria-live="polite">
      {notifications.map((notification) => {
        const isMessage = notification.type === 'dm' || notification.type === 'message';
        const name = (notification.from as any).display_name || notification.from.username;
        const avatar = (notification.from as any).avatar || (notification.from as any).avatar_url;
        return (
          <div key={notification.id} className="cv-notif-toast" role="status">
            <span className="cv-notif-toast__avatar">
              {avatar ? <img src={avatar} alt="" /> : <UserIcon />}
            </span>
            <span className="cv-notif-toast__body">
              <span className="cv-notif-toast__eyebrow">{isMessage ? 'Новое сообщение' : 'Заявка в друзья'}</span>
              <span className="cv-notif-toast__name">{name}</span>
              <span className="cv-notif-toast__text">
                {isMessage && notification.content ? notification.content : notification.type === 'friend_request' ? 'Хочет добавить вас в друзья' : ''}
              </span>
              <button type="button" className="cv-notif-toast__action" onClick={() => handleClick(notification)}>
                {notification.type === 'friend_request' ? 'Открыть запросы' : 'Открыть чат'}
              </button>
            </span>
            <button type="button" className="cv-icon-btn cv-notif-toast__close" onClick={() => removeNotification(notification.id)} aria-label="Закрыть уведомление">
              <X />
            </button>
            <span className="cv-notif-toast__progress" aria-hidden="true" />
          </div>
        );
      })}
    </div>
  );
}

