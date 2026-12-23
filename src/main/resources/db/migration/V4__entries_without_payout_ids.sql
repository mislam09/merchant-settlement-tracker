alter table imports
    add column ignored_columns    text[]  not null default '{}',
    -- True for processor entries from a file without a column for the payout id.
    add column without_payout_ids boolean not null default false;

alter table processor_entries
    -- False if no file so far had a column for the payout id. A blank then says nothing, instead of "not paid out yet".
    add column payout_known boolean not null default true,
    -- False if the entry is left out of the settlement side, because a payout report speaks for it.
    add column in_scope     boolean not null default true;
