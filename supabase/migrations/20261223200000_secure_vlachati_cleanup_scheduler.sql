-- Give the hourly cleanup job a private, randomly generated Vault token.
-- The token is checked by a narrowly scoped RPC; it is never committed to source.
select vault.create_secret(
  replace(
    gen_random_uuid()::text || gen_random_uuid()::text ||
    gen_random_uuid()::text || gen_random_uuid()::text,
    '-', ''
  ),
  'vlachati_cleanup_token',
  'Private bearer token for scheduled VlaChati content cleanup'
);

-- Publishable keys are public by design; storing this one in Vault keeps the
-- scheduled request configuration out of the cron command itself.
select vault.create_secret(
  'sb_publishable__-dZ-kdJPhyEzTD-zbRpew_9X6Tx7JD',
  'publishable_key',
  'Public Supabase key used by the scheduled VlaChati cleanup request'
);

create or replace function public.is_valid_vlachati_cleanup_token(p_token text)
returns boolean
language sql
security definer
set search_path = ''
as $$
  select
    p_token is not null
    and pg_catalog.length(p_token) = 128
    and exists (
      select 1
      from vault.decrypted_secrets
      where name = 'vlachati_cleanup_token'
        and decrypted_secret = p_token
    );
$$;

revoke all on function public.is_valid_vlachati_cleanup_token(text) from public, anon, authenticated;
grant execute on function public.is_valid_vlachati_cleanup_token(text) to anon;

-- Re-schedule the existing hourly job to use the Vault token.
select cron.schedule(
  'vlachati-expired-content-cleanup',
  '0 * * * *',
  $job$
    select net.http_post(
      url := (select decrypted_secret from vault.decrypted_secrets where name = 'project_url')
             || '/functions/v1/cleanup-expired-chat-content',
      headers := jsonb_build_object(
        'Content-Type', 'application/json',
        'apikey', (select decrypted_secret from vault.decrypted_secrets where name = 'publishable_key'),
        'x-cleanup-token', (select decrypted_secret from vault.decrypted_secrets where name = 'vlachati_cleanup_token')
      ),
      body := '{}'::jsonb,
      timeout_milliseconds := 10000
    );
  $job$
);
