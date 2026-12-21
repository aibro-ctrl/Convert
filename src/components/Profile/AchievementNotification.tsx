import { useEffect, useState } from 'react';
import { Achievement, RARITY_COLORS } from '../../utils/achievements';

interface AchievementNotificationProps {
  achievement: Achievement;
  onClose: () => void;
}

export function AchievementNotification({ achievement, onClose }: AchievementNotificationProps) {
  const [isVisible, setIsVisible] = useState(false);
  const [isLeaving, setIsLeaving] = useState(false);

  useEffect(() => {
    // Показать с анимацией
    const showTimer = setTimeout(() => setIsVisible(true), 10);
    
    // Автоматически закрыть через 5 секунд
    const closeTimer = setTimeout(() => {
      setIsLeaving(true);
      setTimeout(onClose, 300);
    }, 5000);

    return () => {
      clearTimeout(showTimer);
      clearTimeout(closeTimer);
    };
  }, [onClose]);

  const handleClose = () => {
    setIsLeaving(true);
    setTimeout(onClose, 300);
  };

  return (
    <div
      className={`cv-ach-toast${isVisible && !isLeaving ? ' is-visible' : ''}`}
      style={{ ['--ach-color' as any]: RARITY_COLORS[achievement.rarity] }}
      role="status"
      aria-live="polite"
    >
      <span className="cv-ach-toast__icon" aria-hidden="true">{achievement.icon}</span>
      <span className="cv-ach-toast__body">
        <span className="cv-ach-toast__eyebrow">Новое достижение</span>
        <span className="cv-ach-toast__name">{achievement.name}</span>
        <span className="cv-ach-toast__desc">{achievement.description}</span>
      </span>
      <button type="button" className="cv-icon-btn cv-ach-toast__close" onClick={handleClose} aria-label="Закрыть уведомление о достижении">
        ×
      </button>
    </div>
  );
}
