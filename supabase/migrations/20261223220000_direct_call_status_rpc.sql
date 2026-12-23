create or replace function public.vlachati_set_direct_call_status(
  p_call_id uuid,
  p_status text
) returns boolean
language plpgsql
security definer
set search_path = ''
as $$
declare
  v_user uuid := auth.uid();
  v_call public.calls%rowtype;
begin
  if v_user is null then
    raise exception 'Authentication required' using errcode = '28000';
  end if;
  if p_status not in ('accepted', 'rejected', 'ended') then
    raise exception 'Invalid call status' using errcode = '22023';
  end if;
  select c.* into v_call
  from public.calls c
  join public.chats ch on ch.id = c.chat_id
  join public.chat_members cm on cm.chat_id = c.chat_id and cm.user_id = v_user
  where c.id = p_call_id and ch.chat_type = 'direct'
    and c.call_type in ('audio', 'video')
  for update of c;
  if not found then
    raise exception 'Call not found or access denied' using errcode = '42501';
  end if;
  if p_status in ('accepted', 'rejected') and v_call.initiated_by = v_user then
    raise exception 'Only the other participant can accept or reject' using errcode = '42501';
  end if;
  if v_call.status not in ('ringing', 'accepted') then
    return false;
  end if;
  update public.calls
  set status = p_status,
      ended_at = case when p_status in ('rejected', 'ended') then now() else null end
  where id = p_call_id;
  return true;
end;
$$;
revoke all on function public.vlachati_set_direct_call_status(uuid, text) from public;
revoke all on function public.vlachati_set_direct_call_status(uuid, text) from anon;
grant execute on function public.vlachati_set_direct_call_status(uuid, text) to authenticated;
