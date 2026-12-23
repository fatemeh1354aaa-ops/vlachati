-- Replace the SECURITY DEFINER token-check RPC with a public hash-only
-- guard table. The random token itself remains only in Vault and the cron header.
create table public.vlachati_cleanup_guard (
  singleton boolean primary key default true check (singleton),
  token_hash text not null check (pg_catalog.length(token_hash) = 64),
  created_at timestamptz not null default now()
);

alter table public.vlachati_cleanup_guard enable row level security;

create policy "Public can read cleanup token hash"
on public.vlachati_cleanup_guard
for select
to anon
using (true);

revoke all on table public.vlachati_cleanup_guard from public, authenticated;
grant select on table public.vlachati_cleanup_guard to anon;

insert into public.vlachati_cleanup_guard (singleton, token_hash)
select true, encode(extensions.digest(decrypted_secret, 'sha256'), 'hex')
from vault.decrypted_secrets
where name = 'vlachati_cleanup_token'
on conflict (singleton) do update
set token_hash = excluded.token_hash;

drop function if exists public.is_valid_vlachati_cleanup_token(text);
