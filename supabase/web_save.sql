create or replace function public.ledgerline_save_purchase(purchase jsonb, entries jsonb)
returns void language plpgsql security invoker set search_path = '' as $$
declare pid uuid := (purchase->>'id')::uuid; uid uuid := auth.uid(); e jsonb;
begin
 if uid is null then raise exception 'Authentication required'; end if;
 if jsonb_array_length(entries) = 0 then raise exception 'Missing entries'; end if;
 if (select sum((x->>'amount')::numeric) from jsonb_array_elements(entries) x) <> (purchase->>'receipt_total')::numeric then raise exception 'Amounts do not match'; end if;
 insert into public.purchases(id,user_id,date,retailer,receipt_total)
 values(pid,uid,(purchase->>'date')::date,purchase->>'retailer',(purchase->>'receipt_total')::numeric)
 on conflict(id) do update set date=excluded.date,retailer=excluded.retailer,receipt_total=excluded.receipt_total;
 update public.expense_entries set deleted_at=now() where purchase_id=pid and user_id=uid and not exists (select 1 from jsonb_array_elements(entries) x where (x->>'id')::uuid=expense_entries.id);
 for e in select * from jsonb_array_elements(entries) loop
 insert into public.expense_entries(id,user_id,purchase_id,amount,category,secondary_category,necessity,details,more_information,payment_method,position)
 values((e->>'id')::uuid,uid,pid,(e->>'amount')::numeric,e->>'category',e->>'secondary_category',(e->>'necessity')::integer,e->>'details',e->>'more_information',e->>'payment_method',(e->>'position')::integer)
 on conflict(id) do update set amount=excluded.amount,category=excluded.category,secondary_category=excluded.secondary_category,necessity=excluded.necessity,details=excluded.details,more_information=excluded.more_information,payment_method=excluded.payment_method,position=excluded.position,deleted_at=null
 where expense_entries.purchase_id=pid and expense_entries.user_id=uid;
 end loop;
end $$;
revoke all on function public.ledgerline_save_purchase(jsonb,jsonb) from public, anon;
grant execute on function public.ledgerline_save_purchase(jsonb,jsonb) to authenticated;
