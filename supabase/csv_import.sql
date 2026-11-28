begin;
create or replace function public.ledgerline_import_csv(batch jsonb)
returns integer language plpgsql security invoker set search_path = '' as $$
declare item jsonb; e jsonb; pid uuid; n integer := 0;
begin
 if auth.uid() is null then raise exception 'Authentication required'; end if;
 if jsonb_typeof(batch) <> 'array' then raise exception 'Invalid batch'; end if;
 for item in select value from jsonb_array_elements(batch) order by value->'purchase'->>'id' loop
   pid := (item->'purchase'->>'id')::uuid;
   perform pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended(pid::text,0));
   if exists(select 1 from public.purchases where id=pid and user_id=auth.uid()) then continue; end if;
   perform public.ledgerline_save_checked(item->'purchase',item->'entries',null);
   for e in select value from jsonb_array_elements(item->'entries') loop
     update public.expense_entries set legacy_person=coalesce(e->>'legacy_person','')
       where id=(e->>'id')::uuid and purchase_id=pid and user_id=auth.uid();
   end loop;
   n := n+1;
 end loop;
 return n;
end $$;
revoke all on function public.ledgerline_import_csv(jsonb) from public,anon;
grant execute on function public.ledgerline_import_csv(jsonb) to authenticated;
commit;
