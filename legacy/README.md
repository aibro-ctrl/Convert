# Legacy Convert 1.x Edge Function

This directory contains the original Deno/Hono Edge Function (`src/supabase/functions/server` in 1.x) and its hello-world entrypoint. It is kept **for historical reference only** and is **not built or deployed** by Convert 2.0.

The function has known critical vulnerabilities (see `BUGS.md`): unauthenticated user deletion, unauthenticated message search, private-room join bypass, fake client-side E2EE and KV storage races. The production backend is `backend/` (Ktor + PostgreSQL + RLS). The original state is also preserved in Git tag `backup/pre-modernization`.
