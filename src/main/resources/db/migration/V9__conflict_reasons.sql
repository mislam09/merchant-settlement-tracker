-- The page now says which version is in use, because that changes with a decision.
update discrepancies set reason = replace(reason, ' The recorded version is still in use.', '') where type = 'CONFLICTING_RECORD';

-- The rules for matching have changed, so what is stored may no longer be what they give.
insert into jobs (type, exclusive_key) select 'RECONCILE', 'reconcile' where exists (select from imports) on conflict do nothing;
