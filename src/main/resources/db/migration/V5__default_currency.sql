-- For files that do not name a currency, as most bank exports do not. Null means that they are refused.
alter table settings add column default_currency text;
