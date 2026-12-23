-- The rules for what counts as missing have changed, so what is stored may no longer be what they give.
insert into jobs (type, exclusive_key) select 'RECONCILE', 'reconcile' where exists (select from imports) on conflict do nothing;
