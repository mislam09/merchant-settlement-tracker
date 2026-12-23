package io.github.mislam09.settlement.db;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Keeps records from disappearing under someone who relies on them. Imports and decisions about records run side by
 * side. Taking records away waits for all of them and holds up new ones. A lock lasts until the transaction ends.
 */
@Component
public class LedgerLock {

    private static final int KEY = 1_801_812_594;

    private final JdbcClient jdbc;

    LedgerLock(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void share() {
        jdbc.sql("select pg_advisory_xact_lock_shared(?) is null").param(KEY).query(Boolean.class).single();
    }

    public void own() {
        jdbc.sql("select pg_advisory_xact_lock(?) is null").param(KEY).query(Boolean.class).single();
    }
}
