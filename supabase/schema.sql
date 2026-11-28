-- LedgerLine initial cloud schema
begin;
create table if not exists public.purchases (
 id uuid primary key default gen_random_uuid(),
 user_id uuid not null default auth.uid() references auth.users(id) on delete cascade,
 date date not null,
 retailer text not null default '',
 receipt_total numeric(14,2) not null check (receipt_total >= 0),
 receipt_photo text,
 updated_at timestamptz not null default now(),
 deleted_at timestamptz,
 unique(user_id,id)
);
create table if not exists public.expense_entries (
 id uuid primary key default gen_random_uuid(),
 user_id uuid not null default auth.uid() references auth.users(id) on delete cascade,
 purchase_id uuid not null,
 amount numeric(14,2) not null check (amount > 0),
 category text not null,
 secondary_category text not null default '',
 necessity integer check (necessity between 1 and 5),
 details text not null default '',
 more_information text not null default '',
 payment_method text not null default '',
 legacy_person text not null default '',
 position integer not null default 0,
 updated_at timestamptz not null default now(),
 deleted_at timestamptz,
 foreign key(user_id,purchase_id) references public.purchases(user_id,id) on delete cascade
);
create table if not exists public.preferences (
 user_id uuid primary key default auth.uid() references auth.users(id) on delete cascade,
 settings jsonb not null default '{}'::jsonb,
 updated_at timestamptz not null default now()
);
create index if not exists purchases_user_date on public.purchases(user_id,date);
create index if not exists entries_user_purchase on public.expense_entries(user_id,purchase_id);
create or replace function public.ledgerline_touch() returns trigger language plpgsql set search_path = '' as $$
begin new.updated_at = now(); return new; end;
$$;
do $$
declare t text;
begin
 foreach t in array array['purchases','expense_entries','preferences'] loop
 execute format('alter table public.%I enable row level security',t);
 execute format('revoke all on public.%I from anon',t);
 execute format('grant select, insert, update, delete on public.%I to authenticated',t);
 execute format('drop policy if exists owner_access on public.%I',t);
 execute format('create policy owner_access on public.%I for all to authenticated using ((select auth.uid()) = user_id) with check ((select auth.uid()) = user_id)',t);
 execute format('drop trigger if exists ledgerline_touch on public.%I',t);
 execute format('create trigger ledgerline_touch before update on public.%I for each row execute function public.ledgerline_touch()',t);
 end loop;
end $$;
insert into storage.buckets(id,name,public) values ('receipts','receipts',false) on conflict(id) do update set public=false;
drop policy if exists ledgerline_receipt_owner on storage.objects;
create policy ledgerline_receipt_owner on storage.objects for all to authenticated
 using (bucket_id='receipts' and (storage.foldername(name))[1]=(select auth.uid())::text)
 with check (bucket_id='receipts' and (storage.foldername(name))[1]=(select auth.uid())::text);
commit;
