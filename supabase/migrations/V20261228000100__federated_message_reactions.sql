-- Reactions for federated messages live in the replicated message row so they survive reloads
-- and can be synchronized between nodes as signed message.reaction envelopes.
alter table federated_messages add column if not exists reactions jsonb not null default '{}'::jsonb;
