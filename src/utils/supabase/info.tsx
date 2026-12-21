// Legacy compatibility module. All configuration comes from Vite environment variables.
const env = import.meta.env as unknown as {
  VITE_API_URL?: string;
  VITE_SUPABASE_URL?: string;
  VITE_SUPABASE_ANON_KEY?: string;
};

/** Base origin of the Convert API. In production an empty value means same-origin (Caddy proxy). */
export const supabaseUrl = (env.VITE_API_URL || env.VITE_SUPABASE_URL || '').replace(/\/+$/, '');
/** Kept only for legacy imports; Convert 2.0 does not use Supabase anon key in the browser. */
export const publicAnonKey = env.VITE_SUPABASE_ANON_KEY || '';
