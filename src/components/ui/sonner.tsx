import * as React from 'react';

export type ToastType = 'success' | 'error' | 'info' | 'warning';

export interface ToastAction {
  label: string;
  onClick: () => void;
}

export interface ToastOptions {
  description?: string;
  duration?: number;
  action?: ToastAction;
}

interface ToastItem {
  id: string;
  message: string;
  description?: string;
  type: ToastType;
  action?: ToastAction;
}

const ToastContext = React.createContext<{
  toasts: ToastItem[];
  addToast: (message: string, type: ToastType, options?: ToastOptions) => void;
  removeToast: (id: string) => void;
}>({ toasts: [], addToast: () => {}, removeToast: () => {} });

let toastCounter = 0;

export function ToastProvider({ children }: { children: React.ReactNode }) {
  const [toasts, setToasts] = React.useState<ToastItem[]>([]);

  const removeToast = React.useCallback((id: string) => {
    setToasts((prev) => prev.filter((t) => t.id !== id));
  }, []);

  const addToast = React.useCallback((message: string, type: ToastType, options?: ToastOptions) => {
    const id = `toast-${++toastCounter}`;
    setToasts((prev) => [...prev.slice(-3), { id, message, type, description: options?.description, action: options?.action }]);
    const duration = Math.max(1800, Math.min(options?.duration ?? 4600, 30000));
    window.setTimeout(() => setToasts((prev) => prev.filter((t) => t.id !== id)), duration);
  }, []);

  return <ToastContext.Provider value={{ toasts, addToast, removeToast }}>{children}</ToastContext.Provider>;
}

function ToastIcon({ type }: { type: ToastType }) {
  if (type === 'success') {
    return <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" strokeWidth="2.4" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><path d="m5 12.5 4.2 4.2L19 7" /></svg>;
  }
  if (type === 'error') {
    return <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" aria-hidden="true"><path d="M12 7v6" /><circle cx="12" cy="17" r="0.6" fill="currentColor" /><path d="M10.3 3.7 2.5 17.2A1.8 1.8 0 0 0 4 20h16a1.8 1.8 0 0 0 1.5-2.8L13.7 3.7a2 2 0 0 0-3.4 0Z" /></svg>;
  }
  if (type === 'warning') {
    return <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" aria-hidden="true"><path d="M12 7v6" /><circle cx="12" cy="17" r="0.7" fill="currentColor" /><path d="M10.3 3.7 2.5 17.2A1.8 1.8 0 0 0 4 20h16a1.8 1.8 0 0 0 1.5-2.8L13.7 3.7a2 2 0 0 0-3.4 0Z" /></svg>;
  }
  return <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" aria-hidden="true"><circle cx="12" cy="12" r="9" /><path d="M12 11v5" /><circle cx="12" cy="7.8" r="0.7" fill="currentColor" /></svg>;
}

export function Toaster() {
  const { toasts, removeToast } = React.useContext(ToastContext);

  return (
    <div className="cv-toast-stack" aria-live="polite">
      {toasts.map((item) => (
        <div key={item.id} role="status" className={`cv-toast cv-toast--${item.type}`}>
          <span className="cv-toast__icon"><ToastIcon type={item.type} /></span>
          <span className="cv-toast__body">
            <span className="cv-toast__title">{item.message}</span>
            {item.description && <span className="cv-toast__desc">{item.description}</span>}
            {item.action && (
              <button type="button" className="cv-toast__action" onClick={() => { item.action?.onClick(); removeToast(item.id); }}>
                {item.action.label}
              </button>
            )}
          </span>
          <button type="button" className="cv-toast__close" onClick={() => removeToast(item.id)} aria-label="Закрыть уведомление">
            <svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" aria-hidden="true"><path d="m6 6 12 12M18 6 6 18" /></svg>
          </button>
          <span className="cv-toast__progress" aria-hidden="true" />
        </div>
      ))}
    </div>
  );
}

function emit(type: ToastType, message: string, options?: ToastOptions) {
  window.dispatchEvent(new CustomEvent('toast', { detail: { message, type, ...options } }));
}

type ToastFn = ((message: string, options?: ToastOptions) => void) & {
  success: (message: string, options?: ToastOptions) => void;
  error: (message: string, options?: ToastOptions) => void;
  info: (message: string, options?: ToastOptions) => void;
  warning: (message: string, options?: ToastOptions) => void;
};

/** Supports both toast('title', options) and toast.success/error/info/warning. */
export const toast: ToastFn = Object.assign(
  (message: string, options?: ToastOptions) => emit('info', message, options),
  {
    success: (message: string, options?: ToastOptions) => emit('success', message, options),
    error: (message: string, options?: ToastOptions) => emit('error', message, options),
    info: (message: string, options?: ToastOptions) => emit('info', message, options),
    warning: (message: string, options?: ToastOptions) => emit('warning', message, options),
  },
);

export function useToastListener() {
  const { addToast } = React.useContext(ToastContext);

  React.useEffect(() => {
    const handler = (e: Event) => {
      const detail = (e as CustomEvent<{ message: string; type: ToastType } & ToastOptions>).detail;
      addToast(detail.message, detail.type, {
        description: detail.description,
        duration: detail.duration,
        action: detail.action,
      });
    };
    window.addEventListener('toast', handler);
    return () => window.removeEventListener('toast', handler);
  }, [addToast]);
}
