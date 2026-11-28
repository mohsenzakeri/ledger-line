begin;
create table if not exists public.ledgerline_undo_state (
 user_id uuid primary key references auth.users(id) on delete cascade,
 purchase_id uuid not null, action text not null,
 previous_purchase jsonb, previous_entries jsonb not null,
 expected_revision timestamptz not null
);
alter table public.ledgerline_undo_state enable row level security;
drop policy if exists undo_owner on public.ledgerline_undo_state;
create policy undo_owner on public.ledgerline_undo_state for all to authenticated using (user_id=auth.uid()) with check (user_id=auth.uid());
revoke all on public.ledgerline_undo_state from public,anon;
grant select,insert,update,delete on public.ledgerline_undo_state to authenticated;

create or replace function public.ledgerline_save_checked(purchase jsonb, entries jsonb, expected_revision timestamptz)
returns void language plpgsql security invoker set search_path='' as $$
declare pid uuid := (purchase->>'id')::uuid; uid uuid := auth.uid(); rev timestamptz; removed timestamptz; old_p jsonb; old_e jsonb;
begin
 if uid is null then raise exception 'Authentication required'; end if;
 perform pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended('undo:'||uid::text,0));
 perform pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended(pid::text,0));
 select p.updated_at,p.deleted_at,to_jsonb(p) into rev,removed,old_p from public.purchases p where p.id=pid and p.user_id=uid for update;
 if rev is distinct from expected_revision or removed is not null then raise exception 'Purchase changed on another device; refresh and retry' using errcode='40001'; end if;
 select coalesce(jsonb_agg(to_jsonb(e)),'[]'::jsonb) into old_e from public.expense_entries e where e.user_id=uid and e.purchase_id=pid and e.deleted_at is null;
 perform public.ledgerline_save_purchase(purchase,entries);
 if purchase ? 'receipt_photo' then update public.purchases set receipt_photo=purchase->>'receipt_photo' where id=pid and user_id=uid; end if;
 select updated_at into rev from public.purchases where id=pid and user_id=uid;
 insert into public.ledgerline_undo_state values(uid,pid,case when old_p is null then 'add' else 'edit' end,old_p,old_e,rev)
 on conflict(user_id) do update set purchase_id=excluded.purchase_id,action=excluded.action,previous_purchase=excluded.previous_purchase,previous_entries=excluded.previous_entries,expected_revision=excluded.expected_revision;
end $$;

create or replace function public.ledgerline_delete_checked(purchase_id uuid, expected_revision timestamptz)
returns void language plpgsql security invoker set search_path='' as $$
declare uid uuid := auth.uid(); pid uuid := purchase_id; old_p jsonb; old_e jsonb; rev timestamptz;
begin
 if uid is null then raise exception 'Authentication required'; end if;
 perform pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended('undo:'||uid::text,0));
 perform pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended(pid::text,0));
 select to_jsonb(p) into old_p from public.purchases p where p.id=pid and p.user_id=uid and p.updated_at=expected_revision and p.deleted_at is null for update;
 if old_p is null then raise exception 'Purchase changed on another device; refresh and retry' using errcode='40001'; end if;
 select coalesce(jsonb_agg(to_jsonb(e)),'[]'::jsonb) into old_e from public.expense_entries e where e.user_id=uid and e.purchase_id=pid and e.deleted_at is null;
 update public.purchases set deleted_at=now() where id=pid and user_id=uid returning updated_at into rev;
 insert into public.ledgerline_undo_state values(uid,pid,'delete',old_p,old_e,rev)
 on conflict(user_id) do update set purchase_id=excluded.purchase_id,action=excluded.action,previous_purchase=excluded.previous_purchase,previous_entries=excluded.previous_entries,expected_revision=excluded.expected_revision;
end $$;

create or replace function public.ledgerline_undo_last(expected_purchase uuid, expected_revision timestamptz)
returns text language plpgsql security invoker set search_path='' as $$
declare uid uuid := auth.uid(); u public.ledgerline_undo_state%rowtype; rev timestamptz; e jsonb;
begin
 if uid is null then raise exception 'Authentication required'; end if;
 perform pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended('undo:'||uid::text,0));
 select * into u from public.ledgerline_undo_state where user_id=uid for update;
 if not found or u.purchase_id is distinct from expected_purchase or u.expected_revision is distinct from expected_revision then raise exception 'Last action changed; refresh before undoing'; end if;
 perform pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended(u.purchase_id::text,0));
 select updated_at into rev from public.purchases where id=u.purchase_id and user_id=uid for update;
 if rev is distinct from u.expected_revision then raise exception 'Purchase changed; undo refused'; end if;
 if u.action='add' then
 update public.purchases set deleted_at=now() where id=u.purchase_id and user_id=uid;
 else
 perform public.ledgerline_save_purchase(u.previous_purchase,u.previous_entries);
 update public.purchases set deleted_at=null,receipt_photo=u.previous_purchase->>'receipt_photo' where id=u.purchase_id and user_id=uid;
 for e in select value from jsonb_array_elements(u.previous_entries) loop
 update public.expense_entries set legacy_person=coalesce(e->>'legacy_person','') where id=(e->>'id')::uuid and user_id=uid and purchase_id=u.purchase_id;
 end loop;
 end if;
 delete from public.ledgerline_undo_state where user_id=uid;
 return u.action;
end $$;
revoke all on function public.ledgerline_undo_last(uuid,timestamptz) from public,anon;
grant execute on function public.ledgerline_undo_last(uuid,timestamptz) to authenticated;
commit;
