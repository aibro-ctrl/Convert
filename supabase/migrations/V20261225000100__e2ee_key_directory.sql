-- E2EE key directory: public device identities, signed prekeys, one-time prekeys, key-change history
-- and opaque (client-encrypted) key backups. The server never stores private keys, attachment keys
-- or plaintext backup contents. Messages are not encrypted by this migration alone.
create table if not exists e2ee_devices (
    user_id uuid not null references profiles(id) on delete cascade,
    device_id integer not null check (device_id between 1 and 1000000),
    registration_id integer not null check (registration_id between 0 and 2147483647),
    identity_key text not null,
    signed_prekey_id integer not null,
    signed_prekey_public text not null,
    signed_prekey_signature text not null,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    revoked_at timestamptz,
    primary key (user_id, device_id)
);

create table if not exists e2ee_one_time_prekeys (
    user_id uuid not null,
    device_id integer not null,
    key_id integer not null,
    public_key text not null,
    uploaded_at timestamptz not null default now(),
    primary key (user_id, device_id, key_id),
    foreign key (user_id, device_id) references e2ee_devices(user_id, device_id) on delete cascade
);

create table if not exists e2ee_key_history (
    id bigserial primary key,
    user_id uuid not null references profiles(id) on delete cascade,
    device_id integer not null,
    event text not null check (event in ('registered', 'identity_changed', 'revoked')),
    identity_key text,
    created_at timestamptz not null default now()
);
create index if not exists e2ee_key_history_user_idx on e2ee_key_history (user_id, id);

-- Opaque encrypted backup produced on the client (e.g. Argon2id + AEAD). Server-side code never
-- attempts to decrypt or inspect it.
create table if not exists e2ee_key_backups (
    user_id uuid primary key references profiles(id) on delete cascade,
    ciphertext text not null,
    nonce text not null,
    salt text not null,
    kdf text not null check (kdf in ('argon2id', 'pbkdf2-sha256')),
    iterations integer not null check (iterations between 10000 and 10000000),
    updated_at timestamptz not null default now()
);
