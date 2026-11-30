begin;
create or replace function public.ledgerline_month_preview(month_start date)
returns jsonb language sql security invoker set search_path='' as $$
select jsonb_build_object('count',count(*) filter(where deleted_at is null),'total',coalesce(sum(receipt_total) filter(where deleted_at is null),0),'previously_deleted',count(*) filter(where deleted_at is not null),'snapshot',coalesce(jsonb_agg(jsonb_build_array(id,updated_at) order by id),'[]'::jsonb))
from public.purchases where user_id=auth.uid() and date>=month_start and date<month_start+interval '1 month';
$$;
create or replace function public.ledgerline_clear_month(month_start date, expected_snapshot jsonb)
returns integer language plpgsql security invoker set search_path='' as $$
declare uid uuid:=auth.uid(); n integer; actual jsonb;
begin
 if uid is null or month_start is null or extract(day from month_start)<>1 then raise exception 'Invalid month or account'; end if;
 perform pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended('csv:'||uid::text,0));
 perform pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended('undo:'||uid::text,0));
 perform 1 from public.purchases where user_id=uid and date>=month_start and date<month_start+interval '1 month' for update;
 actual:=public.ledgerline_month_preview(month_start)->'snapshot';
 if actual is distinct from expected_snapshot then raise exception 'Month changed; preview again before deleting'; end if;
 delete from public.ledgerline_undo_state u where u.user_id=uid and exists(select 1 from public.purchases p where p.user_id=uid and p.id=u.purchase_id and p.date>=month_start and p.date<month_start+interval '1 month');
 delete from public.purchases where user_id=uid and date>=month_start and date<month_start+interval '1 month';
 get diagnostics n=row_count;
 return n;
end $$;
revoke all on function public.ledgerline_month_preview(date),public.ledgerline_clear_month(date,jsonb) from public,anon;
grant execute on function public.ledgerline_month_preview(date),public.ledgerline_clear_month(date,jsonb) to authenticated;
commit;
