-- Index entries hold about 2,700 bytes. These keys grew with the number of records in a tie or the length of a row.
-- The new key is the start of the old one's digest, so decisions stay with their discrepancy.
update discrepancies
set natural_key = type || ':' || left(encode(sha256(convert_to(substr(natural_key, length(type) + 2), 'UTF8')), 'hex'), 32)
where type in ('AMBIGUOUS_CHARGE', 'AMBIGUOUS_DEPOSIT', 'CURRENCY_MISMATCH');

alter table record_conflicts drop constraint record_conflicts_kind_external_id_incoming_key;
create unique index record_conflicts_once on record_conflicts (kind, external_id, md5(incoming::text));
