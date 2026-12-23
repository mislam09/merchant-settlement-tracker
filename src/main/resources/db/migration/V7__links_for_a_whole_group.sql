alter table manual_links
    -- The records settle each other together, but nobody knows which one belongs to which.
    add column as_group boolean not null default false;
