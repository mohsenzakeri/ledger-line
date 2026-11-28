begin;
alter table public.purchases drop constraint if exists purchases_receipt_total_check;
alter table public.expense_entries drop constraint if exists expense_entries_amount_check;
alter table public.expense_entries drop constraint if exists expense_entries_necessity_check;
alter table public.expense_entries add constraint expense_entries_necessity_check check (necessity between 0 and 5);
commit;
