-- Amounts are whole minor units of the currency next to them. ISO 4217 gives the scale.

create table settings (
    only_row            boolean primary key default true check (only_row),
    business_zone       text    not null,
    settlement_days     integer not null check (settlement_days between 0 and 15),
    payout_days         integer not null check (payout_days between 0 and 60),
    sale_window_minutes integer not null check (sale_window_minutes between 0 and 1440),
    bank_descriptors    text[]  not null,
    offline_tenders     text[]  not null,
    holidays            date[]  not null
);

-- Holidays are the Federal Reserve's for 2026 and 2027. A holiday on a Saturday does not close the banks.
insert into settings (business_zone, settlement_days, payout_days, sale_window_minutes, bank_descriptors, offline_tenders, holidays)
values ('America/Chicago', 3, 5, 15, '{}', '{cash,check,cheque,gift card,voucher}',
        '{2026-01-01,2026-01-19,2026-02-16,2026-05-25,2026-06-19,2026-09-07,2026-10-12,2026-11-11,2026-11-26,2026-12-25,
          2027-01-01,2027-01-18,2027-02-15,2027-05-31,2027-07-05,2027-09-06,2027-10-11,2027-11-11,2027-11-25}');

create table jobs (
    id              bigint generated always as identity primary key,
    type            text        not null,
    subject_id      bigint,
    -- At most one job per key waits, and at most one runs.
    exclusive_key   text        not null,
    status          text        not null default 'QUEUED' check (status in ('QUEUED', 'RUNNING', 'DONE', 'FAILED')),
    attempts        integer     not null default 0,
    max_attempts    integer     not null default 5,
    run_at          timestamptz not null default now(),
    lease_token     uuid,
    lease_until     timestamptz,
    last_error      text,
    created_at      timestamptz not null default now(),
    finished_at     timestamptz
);
create unique index jobs_one_queued on jobs (exclusive_key) where status = 'QUEUED';
create unique index jobs_one_running on jobs (exclusive_key) where status = 'RUNNING';
create index jobs_due on jobs (run_at) where status in ('QUEUED', 'RUNNING');

create table file_formats (
    id               bigint generated always as identity primary key,
    kind             text not null check (kind in ('SALES', 'PROCESSOR', 'PAYOUTS', 'BANK')),
    name             text not null unique,
    delimiter        text not null check (length(delimiter) = 1),
    decimal_style    text not null check (decimal_style in ('POINT', 'COMMA')),
    date_pattern     text,
    zone             text,
    default_currency text,
    columns          jsonb not null
);

create table imports (
    id               bigint generated always as identity primary key,
    kind             text        not null check (kind in ('SALES', 'PROCESSOR', 'PAYOUTS', 'BANK')),
    format_id        bigint references file_formats,
    filename         text        not null,
    sha256           text        not null,
    content          bytea       not null,
    status           text        not null default 'QUEUED' check (status in ('QUEUED', 'DONE', 'FAILED')),
    failure          text,
    charset          text,
    rows_new         integer     not null default 0,
    rows_known       integer     not null default 0,
    rows_completed   integer     not null default 0,
    rows_conflicting integer     not null default 0,
    rows_rejected    integer     not null default 0,
    uploaded_by      text        not null,
    uploaded_at      timestamptz not null default now(),
    finished_at      timestamptz
);
-- The same bytes are not imported twice, unless the first attempt failed or another format is used.
create unique index imports_once on imports (kind, sha256, coalesce(format_id, 0)) where status <> 'FAILED';

create table import_notes (
    import_id bigint  not null references imports,
    line_no   integer not null,
    outcome   text    not null check (outcome in ('REJECTED', 'CONFLICT', 'REPEATED', 'SKIPPED')),
    message   text    not null,
    raw       text,
    primary key (import_id, line_no)
);

create table sales (
    id           bigint generated always as identity primary key,
    external_id  text    not null unique,
    sold_on      date    not null,
    sold_at      timestamptz,
    amount_minor bigint  not null check (amount_minor > 0),
    currency     text    not null check (currency ~ '^[A-Z]{3}$'),
    tender       text,
    payment_ref  text,
    in_scope     boolean not null default true,
    import_id    bigint  not null references imports,
    line_no      integer not null
);
create index on sales (sold_on);

create table processor_entries (
    id          bigint generated always as identity primary key,
    external_id text    not null unique,
    type        text    not null check (type in ('CHARGE', 'REFUND', 'CHARGEBACK', 'CHARGEBACK_REVERSAL', 'FEE', 'ADJUSTMENT')),
    order_ref   text,
    parent_ref  text,
    gross_minor bigint  not null,
    fee_minor   bigint  not null,
    net_minor   bigint  not null,
    currency    text    not null check (currency ~ '^[A-Z]{3}$'),
    occurred_on date    not null,
    occurred_at timestamptz,
    payout_ref  text,
    import_id   bigint  not null references imports,
    line_no     integer not null
);
create index on processor_entries (payout_ref);
create index on processor_entries (occurred_on);

-- A payout that only the entries mention has no amount or date until the payout report arrives.
create table payouts (
    id           bigint generated always as identity primary key,
    external_id  text    not null unique,
    amount_minor bigint,
    currency     text    not null check (currency ~ '^[A-Z]{3}$'),
    initiated_on date,
    bank_ref     text,
    import_id    bigint  not null references imports,
    line_no      integer not null,
    check ((amount_minor is null) = (initiated_on is null))
);

-- external_id is the bank's own id, or a digest of the line's contents plus its count within the file.
create table bank_lines (
    id           bigint generated always as identity primary key,
    external_id  text    not null unique,
    booked_on    date    not null,
    amount_minor bigint  not null check (amount_minor <> 0),
    currency     text    not null check (currency ~ '^[A-Z]{3}$'),
    description  text,
    reference    text,
    in_scope     boolean not null default true,
    import_id    bigint  not null references imports,
    line_no      integer not null
);
create index on bank_lines (booked_on);

-- A known id arrived with different contents. The recorded version stays until a person decides.
create table record_conflicts (
    id          bigint generated always as identity primary key,
    kind        text    not null check (kind in ('SALES', 'PROCESSOR', 'PAYOUTS', 'BANK')),
    external_id text    not null,
    import_id   bigint  not null references imports,
    line_no     integer not null,
    incoming    jsonb   not null,
    decision    text check (decision in ('KEPT', 'REPLACED')),
    unique (kind, external_id, incoming)
);

create table reconciliation_runs (
    id                    bigint generated always as identity primary key,
    started_at            timestamptz not null,
    finished_at           timestamptz not null default clock_timestamp(),
    groups_total          integer     not null,
    groups_changed        integer     not null,
    discrepancies_open    integer     not null,
    discrepancies_changed integer     not null
);

create table manual_links (
    id         bigint generated always as identity primary key,
    leg        text        not null check (leg in ('SALES', 'SETTLEMENT')),
    note       text        not null,
    created_by text        not null,
    created_at timestamptz not null default now(),
    removed_by text,
    removed_at timestamptz
);

create table manual_link_records (
    link_id     bigint  not null references manual_links,
    leg         text    not null,
    record_kind text    not null check (record_kind in ('SALE', 'ENTRY', 'PAYOUT', 'BANK_LINE')),
    record_id   bigint  not null,
    active      boolean not null default true,
    primary key (link_id, record_kind, record_id)
);
create unique index manual_link_once on manual_link_records (leg, record_kind, record_id) where active;

create table separations (
    first_kind  text        not null,
    first_id    bigint      not null,
    second_kind text        not null,
    second_id   bigint      not null,
    note        text        not null,
    created_by  text        not null,
    created_at  timestamptz not null default now(),
    primary key (first_kind, first_id, second_kind, second_id)
);

create table match_groups (
    id             bigint generated always as identity primary key,
    natural_key    text not null unique,
    leg            text not null check (leg in ('SALES', 'SETTLEMENT')),
    currency       text not null,
    state          text not null check (state in ('MATCHED', 'WAITING', 'DISCREPANT')),
    rule           text not null,
    reason         text not null,
    latest_on      date not null,
    manual_link_id bigint references manual_links,
    fingerprint    text not null
);
create index on match_groups (leg, latest_on);

create table match_members (
    group_id     bigint not null references match_groups on delete cascade,
    leg          text   not null,
    record_kind  text   not null check (record_kind in ('SALE', 'ENTRY', 'PAYOUT', 'BANK_LINE')),
    record_id    bigint not null,
    amount_minor bigint not null,
    -- No record can settle two things on the same leg.
    primary key (leg, record_kind, record_id)
);
create index on match_members (group_id);

create table discrepancies (
    id                bigint generated always as identity primary key,
    natural_key       text        not null unique,
    type              text        not null,
    leg               text        not null check (leg in ('SALES', 'SETTLEMENT')),
    status            text        not null check (status in ('OPEN', 'ACCEPTED', 'RESOLVED')),
    reason            text        not null,
    expected_minor    bigint,
    expected_currency text,
    actual_minor      bigint,
    actual_currency   text,
    occurred_on       date        not null,
    fingerprint       text        not null,
    opened_at         timestamptz not null default now()
);
create index on discrepancies (status, occurred_on);

create table discrepancy_records (
    discrepancy_id bigint not null references discrepancies on delete cascade,
    side           text   not null check (side in ('EXPECTED', 'ACTUAL')),
    record_kind    text   not null,
    record_id      bigint not null,
    primary key (discrepancy_id, side, record_kind, record_id)
);
create index on discrepancy_records (record_kind, record_id);

-- The part of a group's balance that a discrepancy accounts for. Accepting it writes that part off.
create table discrepancy_effects (
    discrepancy_id bigint not null references discrepancies on delete cascade,
    group_key      text   not null,
    leg            text   not null,
    currency       text   not null,
    amount_minor   bigint not null,
    effective_on   date   not null,
    primary key (discrepancy_id, group_key)
);

create table review_events (
    id             bigint generated always as identity primary key,
    discrepancy_id bigint      not null references discrepancies,
    at             timestamptz not null default now(),
    actor          text        not null,
    action         text        not null,
    note           text
);
create index on review_events (discrepancy_id);
