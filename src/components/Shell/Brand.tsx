import React, { useId } from 'react';

/** Конверт brand mark: letter К on a 3D envelope with purple → blue gradient. */
export function ConvertLogoMark({ size = 40, className = '' }: { size?: number; className?: string }) {
  const uid = useId().replace(/[:]/g, '');
  const bg = `cv-logo-bg-${uid}`;
  const body = `cv-logo-body-${uid}`;
  const flap = `cv-logo-flap-${uid}`;
  return (
    <svg width={size} height={size} viewBox="0 0 64 64" fill="none" className={className} aria-hidden="true">
      <defs>
        <linearGradient id={bg} x1="6" y1="4" x2="58" y2="60" gradientUnits="userSpaceOnUse">
          <stop stopColor="#7B4BFF" />
          <stop offset="0.55" stopColor="#4E55FF" />
          <stop offset="1" stopColor="#2486FF" />
        </linearGradient>
        <linearGradient id={body} x1="14" y1="24" x2="50" y2="50" gradientUnits="userSpaceOnUse">
          <stop stopColor="#BDA8FF" />
          <stop offset="0.45" stopColor="#8B7BFF" />
          <stop offset="1" stopColor="#3E8CFF" />
        </linearGradient>
        <linearGradient id={flap} x1="32" y1="14" x2="32" y2="36" gradientUnits="userSpaceOnUse">
          <stop stopColor="#F0EAFF" />
          <stop offset="1" stopColor="#AFC6FF" />
        </linearGradient>
      </defs>
      <rect x="2" y="2" width="60" height="60" rx="17" fill={`url(#${bg})`} />
      <path d="M12 25.5 49.5 22l3 25.5-37 3.5z" fill="#1E2468" opacity="0.45" />
      <rect x="11.5" y="20" width="41" height="29" rx="7" fill="#2A318F" opacity="0.6" transform="translate(1.2 2.2)" />
      <rect x="11" y="18" width="42" height="29" rx="7" fill={`url(#${body})`} />
      <path d="M13 21.5 32 35l19-13.5" fill={`url(#${flap})`} />
      <path d="m13.5 44 11-11M50.5 44l-11-11" stroke="#E7E2FF" strokeOpacity="0.55" strokeWidth="1.6" strokeLinecap="round" />
      <text x="32" y="46.5" textAnchor="middle" fontFamily="Arial, Helvetica, sans-serif" fontWeight="900" fontSize="23" fill="#FFFFFF">К</text>
    </svg>
  );
}

/** Soft purple/blue background glow used on the authentication screen. */
export function AuthBlob({ side }: { side: 'left' | 'right' }) {
  return <div className={`cv-auth-blob cv-auth-blob--${side}`} aria-hidden="true" />;
}
