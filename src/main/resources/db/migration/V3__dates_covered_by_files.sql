-- The dates that a file speaks for, from its first row to its last. A record that should have a counterpart on a date
-- that no file covers is not missing.
create table import_coverage (
    import_id bigint not null references imports on delete cascade,
    currency  text   not null,
    first_on  date   not null,
    last_on   date   not null,
    -- Null if the file gives dates only. Otherwise the dates follow the time zone of the business.
    first_at  timestamptz,
    last_at   timestamptz,
    primary key (import_id, currency)
);

-- Files imported so far cover at least the records they added.
insert into import_coverage (import_id, currency, first_on, last_on, first_at, last_at)
select r.import_id, r.currency, min(whole.first_on), max(whole.last_on), min(whole.first_at), max(whole.last_at)
from (select import_id, currency from sales union select import_id, currency from processor_entries
      union select import_id, currency from payouts where initiated_on is not null union select import_id, currency from bank_lines) r
join (select import_id, min(sold_on) as first_on, max(sold_on) as last_on, min(sold_at) as first_at, max(sold_at) as last_at from sales group by import_id
      union all select import_id, min(occurred_on), max(occurred_on), min(occurred_at), max(occurred_at) from processor_entries group by import_id
      union all select p.import_id, min(initiated_on), max(initiated_on), null, null from payouts p join imports i on i.id = p.import_id
          where i.kind = 'PAYOUTS' group by p.import_id
      union all select import_id, min(booked_on), max(booked_on), null, null from bank_lines group by import_id) whole using (import_id)
group by r.import_id, r.currency;
