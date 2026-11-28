begin;
create or replace function public.ledgerline_csv_review(batch jsonb)
returns jsonb language sql security invoker set search_path='' as $$
select coalesce(jsonb_agg(jsonb_build_object('id',i->'purchase'->>'id','date',i->'purchase'->>'date','retailer',i->'purchase'->>'retailer','total',i->'purchase'->>'receipt_total','kind',
case when exists(select 1 from public.purchases p where p.user_id=auth.uid() and (p.id::text=i->'purchase'->>'id' or p.id::text=i->>'source_id')) then 'existing_id'
when exists(select 1 from public.purchases p where p.user_id=auth.uid() and p.deleted_at is null and p.date=(i->'purchase'->>'date')::date and lower(trim(p.retailer))=lower(trim(i->'purchase'->>'retailer')) and p.receipt_total=(i->'purchase'->>'receipt_total')::numeric and
(select coalesce(jsonb_agg(x order by x),'[]'::jsonb) from (select jsonb_build_array(e.amount,lower(trim(e.category)),lower(trim(e.secondary_category)),e.necessity,trim(e.details),trim(e.more_information),lower(trim(e.payment_method))) x from public.expense_entries e where e.user_id=auth.uid() and e.purchase_id=p.id and e.deleted_at is null) q)=
(select coalesce(jsonb_agg(x order by x),'[]'::jsonb) from (select jsonb_build_array((e->>'amount')::numeric,lower(trim(e->>'category')),lower(trim(e->>'secondary_category')),(e->>'necessity')::int,trim(e->>'details'),trim(e->>'more_information'),lower(trim(e->>'payment_method'))) x from jsonb_array_elements(i->'entries') e) q)) then 'exact'
when exists(select 1 from public.purchases p where p.user_id=auth.uid() and p.deleted_at is null and p.date=(i->'purchase'->>'date')::date and lower(trim(p.retailer))=lower(trim(i->'purchase'->>'retailer')) and p.receipt_total=(i->'purchase'->>'receipt_total')::numeric) then 'possible'
else 'new' end)), '[]'::jsonb) from jsonb_array_elements(batch) i;
$$;
create or replace function public.ledgerline_import_reviewed(batch jsonb, approved jsonb)
returns integer language plpgsql security invoker set search_path='' as $$
declare i jsonb; e jsonb; k text; pid uuid; n integer:=0;
begin
 if auth.uid() is null then raise exception 'Authentication required'; end if;
 perform pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended('csv:'||auth.uid()::text,0));
 for i in select value from jsonb_array_elements(batch) loop
 pid := (i->'purchase'->>'id')::uuid;
 k := public.ledgerline_csv_review(jsonb_build_array(i))->0->>'kind';
 if k='existing_id' or (k<>'new' and not (approved ? pid::text)) then continue; end if;
 perform public.ledgerline_save_checked(i->'purchase',i->'entries',null);
 for e in select value from jsonb_array_elements(i->'entries') loop
 update public.expense_entries set legacy_person=coalesce(e->>'legacy_person','') where user_id=auth.uid() and purchase_id=pid and id=(e->>'id')::uuid;
 end loop;
 n:=n+1;
 end loop;
 return n;
end $$;
create or replace function public.ledgerline_import_csv(batch jsonb)
returns integer language sql security invoker set search_path='' as $$
select public.ledgerline_import_reviewed(batch,'[]'::jsonb);
$$;
create or replace function public.ledgerline_merge_preferences(patch jsonb)
returns jsonb language plpgsql security invoker set search_path='' as $$
declare s jsonb; k text; v jsonb;
begin
 if auth.uid() is null then raise exception 'Authentication required'; end if;
 insert into public.preferences(user_id) values(auth.uid()) on conflict do nothing;
 select settings into s from public.preferences where user_id=auth.uid() for update;
 foreach k in array array['categories','secondary_categories','payment_methods','hidden_payment_methods'] loop
 if patch ? k then
 select coalesce(jsonb_agg(distinct value),'[]'::jsonb) into v from jsonb_array_elements(coalesce(s->k,'[]'::jsonb)||coalesce(patch->k,'[]'::jsonb'));
 s:=jsonb_set(s,array[k],v);
 end if;
 end loop;
 if patch ? 'unhide_payment_methods' then
 select coalesce(jsonb_agg(value),'[]'::jsonb) into v from jsonb_array_elements_text(coalesce(s->'hidden_payment_methods','[]'::jsonb)) as h(value) where not jsonb_exists(patch->'unhide_payment_methods', h.value);
 s:=jsonb_set(s,ARRAY['hidden_payment_methods'::text],v);
 end if;
 update public.preferences set settings=s where user_id=auth.uid();
 return s;
end $$;
revoke all on function public.ledgerline_csv_review(jsonb),public.ledgerline_import_reviewed(jsonb,jsonb),public.ledgerline_merge_preferences(jsonb) from public,anon;
grant execute on function public.ledgerline_csv_review(jsonb),public.ledgerline_import_reviewed(jsonb,jsonb),public.ledgerline_merge_preferences(jsonb) to authenticated;
commit;
