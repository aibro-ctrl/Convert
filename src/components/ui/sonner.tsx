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
}>({ toasts: [], addToast: () => {} });

let toastCounter = 0;

export function ToastProvider({ children }: { children: React.ReactNode }) {
  const [toasts, setToasts] = React.useState<ToastItem[]>([]);

  const addToast = React.useCallback((message: string, type: ToastType, options?: ToastOptions) => {
    const id = `toast-${++toastCounter}`;
    setToasts((prev) => [...prev.slice(-4), { id, message, type, description: options?.description, action: options?.action }]);
    const duration = Math.max(1500, Math.min(options?.duration ?? 5000, 30000));
    setTimeout(() => setToasts((prev) => prev.filter((t) => t.id !== id)), duration);
  }, []);

  return <ToastContext.Provider value={{ toasts, addToast }}>{children}</ToastContext.Provider>;
}

export function Toaster() {
  const { toasts } = React.useContext(ToastContext);

  return (
    <div className="fixed bottom-0 right-0 z-50 p-4 space-y-2 pointer-events-none max-w-md">
      {toasts.map((item) => (
        <div
          key={item.id}
          role="status"
          className={`
            pointer-events-auto w-full rounded-lg shadow-lg p-4 animate-in slide-in-from-right
            ${item.type === 'success' ? 'bg-green-600 text-white' : ''}
            ${item.type === 'error' ? 'bg-red-600 text-white' : ''}
            ${item.type === 'info' ? 'bg-blue-600 text-white' : ''}
            ${item.type === 'warning' ? 'bg-amber-500 text-white' : ''}
          `}
        >
          <div className="flex items-start gap-3">
            <div className="flex-shrink-0 mt-0.5">
              {item.type === 'success' && <span className="text-xl">✓</span>}
              {item.type === 'error' && <span className="text-xl">✕</span>}
              {item.type === 'info' && <span className="text-xl">ℹ</span>}
              {item.type === 'warning' && <span className="text-xl">⚠</span>}
            </div>
            <div className="flex-1">
              <p className="font-semibold">{item.message}</p>
              {item.description && <p className="text-sm mt-1 opacity-90">{item.description}</p>}
              {item.action && (
                <button
                  type="button"
                  className="mt-2 text-sm font-semibold underline underline-offset-2"
                  onClick={() => {
                    item.action?.onClick();
                  }}
                >
                  {item.action.label}
                </button>
              )}
            </div>
          </div>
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
