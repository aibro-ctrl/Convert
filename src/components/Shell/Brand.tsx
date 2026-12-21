import React, { useId } from 'react';

/** Convert Messenger brand mark: a rounded "C" with the purple → blue gradient. */
export function ConvertLogoMark({ size = 40, className = '' }: { size?: number; className?: string }) {
  const uid = useId().replace(/[:]/g, '');
  const gradient = `cv-logo-${uid}`;
  return (
    <svg width={size} height={size} viewBox="0 0 64 64" fill="none" className={className} aria-hidden="true">
      <defs>
        <linearGradient id={gradient} x1="10" y1="8" x2="56" y2="56" gradientUnits="userSpaceOnUse">
          <stop stopColor="#A66BFF" />
          <stop offset="0.45" stopColor="#713BFF" />
          <stop offset="1" stopColor="#2785FF" />
        </linearGradient>
      </defs>
      <path d="M47 16.5A21.5 21.5 0 1 0 47 47.5" stroke={`url(#${gradient})`} strokeWidth="12.5" strokeLinecap="round" />
    </svg>
  );
}

/** Soft purple/blue background glow used on the authentication screen. */
export function AuthBlob({ side }: { side: 'left' | 'right' }) {
  return <div className={`cv-auth-blob cv-auth-blob--${side}`} aria-hidden="true" />;
}
