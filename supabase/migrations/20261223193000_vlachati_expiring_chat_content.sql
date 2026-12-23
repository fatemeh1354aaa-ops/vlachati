-- Automatically expire old chat content. Storage objects are deleted through
-- the Storage API by the cleanup Edge Function; SQL never deletes storage.objects.
create extension if not exists pg_net with schema extensions;

select vault.create_secret(
  'https://dcbktdqopxxmsiwnnagx.supabase.co',
  'project_url',
  'VlaChati project URL used by the scheduled media cleanup'
);

select cron.schedule(
  'vlachati-expired-content-cleanup',
  '0 * * * *',
  $job$
    select net.http_post(
      url := (select decrypted_secret from vault.decrypted_secrets where name = 'project_url')
             || '/functions/v1/cleanup-expired-chat-content',
      headers := jsonb_build_object(
        'Content-Type', 'application/json',
        'apikey', (select decrypted_secret from vault.decrypted_secrets where name = 'secret_key')
      ),
      body := '{}'::jsonb,
      timeout_milliseconds := 10000
    )
    where exists (
      select 1 from vault.decrypted_secrets where name = 'secret_key'
    );
  $job$
);
