import React, { useEffect, useState } from 'react';

declare const __APP_VERSION__: string;
declare const __APP_BUILD_ID__: string;

/** Keeps the web app fresh: checks the deployed build id and offers a one-click reload. */
export function UpdateBanner() {
  const [available, setAvailable] = useState<{ version?: string; buildId?: string } | null>(null);
  const [dismissed, setDismissed] = useState(false);

  useEffect(() => {
    let cancelled = false;
    const check = async () => {
      try {
        const res = await fetch(`/version.json?t=${Date.now()}`, { cache: 'no-store' });
        if (!res.ok) return;
        const data = await res.json();
        if (cancelled || !data?.buildId) return;
        if (data.buildId !== __APP_BUILD_ID__) setAvailable(data);
      } catch { /* offline or dev server */ }
    };
    void check();
    const timer = window.setInterval(() => { if (document.visibilityState === 'visible') void check(); }, 60_000);
    const onVisible = () => { if (document.visibilityState === 'visible') void check(); };
    document.addEventListener('visibilitychange', onVisible);
    window.addEventListener('focus', onVisible);
    return () => {
      cancelled = true;
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisible);
      window.removeEventListener('focus', onVisible);
    };
  }, []);

  if (!available || dismissed) return null;
  return (
    <div className="cv-update-banner" role="status">
      <span>✨ Доступна новая версия Конверта{available.version ? ` ${available.version}` : ''}.</span>
      <button type="button" className="cv-update-banner__btn" onClick={() => window.location.reload()}>Обновить сейчас</button>
      <button type="button" className="cv-update-banner__close" aria-label="Позже" onClick={() => setDismissed(true)}>×</button>
    </div>
  );
}
