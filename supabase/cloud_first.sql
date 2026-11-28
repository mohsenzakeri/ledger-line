begin;
create or replace function public.ledgerline_save_checked(purchase jsonb, entries jsonb, expected_revision timestamptz)
returns void language plpgsql security invoker set search_path = '' as $$
declare pid uuid := (purchase->>'id')::uuid; rev timestamptz; removed timestamptz;
begin
 if auth.uid() is null then raise exception 'Authentication required'; end if;
 perform pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended(pid::text,0));
 select updated_at,deleted_at into rev,removed from public.purchases where id=pid and user_id=auth.uid() for update;
 if rev is distinct from expected_revision or removed is not null then
   raise exception 'Purchase changed on another device; refresh and retry' using errcode='40001';
 end if;
 perform public.ledgerline_save_purchase(purchase,entries);
 if purchase ? 'receipt_photo' then
   update public.purchases set receipt_photo=purchase->>'receipt_photo' where id=pid and user_id=auth.uid();
 end if;
end $$;
create or replace function public.ledgerline_delete_checked(purchase_id uuid, expected_revision timestamptz)
returns void language plpgsql security invoker set search_path = '' as $$
begin
 if auth.uid() is null then raise exception 'Authentication required'; end if;
 perform pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended(purchase_id::text,0));
 update public.purchases set deleted_at=now() where id=purchase_id and user_id=auth.uid() and updated_at=expected_revision and deleted_at is null;
 if not found then raise exception 'Purchase changed on another device; refresh and retry' using errcode='40001'; end if;
end $$;
revoke all on function public.ledgerline_save_checked(jsonb,jsonb,timestamptz) from public,anon;
revoke all on function public.ledgerline_delete_checked(uuid,timestamptz) from public,anon;
grant execute on function public.ledgerline_save_checked(jsonb,jsonb,timestamptz) to authenticated;
grant execute on function public.ledgerline_delete_checked(uuid,timestamptz) to authenticated;
commit;
