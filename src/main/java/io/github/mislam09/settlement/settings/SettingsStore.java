package io.github.mislam09.settlement.settings;

import io.github.mislam09.settlement.db.LedgerLock;
import io.github.mislam09.settlement.jobs.JobQueue;
import java.sql.Array;
import java.sql.Date;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class SettingsStore {

    private final JdbcClient jdbc;
    private final JobQueue jobs;
    private final LedgerLock lock;

    SettingsStore(JdbcClient jdbc, JobQueue jobs, LedgerLock lock) {
        this.jdbc = jdbc;
        this.jobs = jobs;
        this.lock = lock;
    }

    public Settings get() {
        return jdbc.sql("select * from settings").query((rs, i) -> new Settings(
                ZoneId.of(rs.getString("business_zone")), rs.getString("default_currency"), rs.getInt("settlement_days"), rs.getInt("payout_days"),
                rs.getInt("sale_window_minutes"), texts(rs.getArray("bank_descriptors")),
                texts(rs.getArray("offline_tenders")), dates(rs.getArray("holidays")))).single();
    }

    /**
     * Saves the settings, moves timestamps to their date in the new zone, and reconciles again.
     *
     * @throws IllegalArgumentException if the zone is not a name that both Java and PostgreSQL know. An offset such as
     *                                  UTC+9 is ahead of UTC for one and behind it for the other.
     */
    @Transactional
    public void update(Settings settings) {
        String zone = settings.businessZone().getId();
        if (!ZoneId.getAvailableZoneIds().contains(zone)
                || !jdbc.sql("select exists (select from pg_timezone_names where name = ?)").param(zone).query(Boolean.class).single()) {
            throw new IllegalArgumentException("Give the time zone by name, such as America/Chicago.");
        }
        // An import that is under way still uses the old zone, so its records must be there before the dates are moved.
        lock.own();
        jdbc.sql("""
                        update settings set business_zone = ?, default_currency = ?, settlement_days = ?, payout_days = ?, sale_window_minutes = ?,
                            bank_descriptors = ?, offline_tenders = ?, holidays = ?::date[]""")
                .params(settings.businessZone().getId(), settings.defaultCurrency(), settings.settlementDays(), settings.payoutDays(),
                        settings.saleWindowMinutes(), settings.bankDescriptors().toArray(String[]::new),
                        settings.offlineTenders().toArray(String[]::new),
                        settings.holidays().stream().sorted().map(LocalDate::toString).toArray(String[]::new))
                .update();
        jdbc.sql("""
                        update sales set sold_on = (sold_at at time zone :zone)::date
                        where sold_at is not null and sold_on <> (sold_at at time zone :zone)::date""")
                .param("zone", settings.businessZone().getId()).update();
        jdbc.sql("""
                        update processor_entries set occurred_on = (occurred_at at time zone :zone)::date
                        where occurred_at is not null and occurred_on <> (occurred_at at time zone :zone)::date""")
                .param("zone", settings.businessZone().getId()).update();
        jdbc.sql("""
                        update import_coverage set first_on = (first_at at time zone :zone)::date, last_on = (last_at at time zone :zone)::date
                        where first_at is not null""")
                .param("zone", settings.businessZone().getId()).update();
        moveConflictingVersions("sold_at", "sold_on", zone);
        moveConflictingVersions("occurred_at", "occurred_on", zone);
        jobs.requestReconciliation();
    }

    /** Two versions that differ only in a date from an earlier zone would become the same one, so those stay as they are. */
    private void moveConflictingVersions(String time, String date, String zone) {
        jdbc.sql("""
                        update record_conflicts c set incoming = jsonb_set(incoming, array[:date], to_jsonb(((incoming ->> :time)::timestamptz at time zone :zone)::date))
                        where incoming ->> :time is not null and not exists (select from record_conflicts other where other.id <> c.id
                            and other.kind = c.kind and other.external_id = c.external_id and other.incoming - :date = c.incoming - :date)""")
                .param("time", time).param("date", date).param("zone", zone).update();
    }

    private static List<String> texts(Array array) throws SQLException {
        return List.of((String[]) array.getArray());
    }

    private static List<LocalDate> dates(Array array) throws SQLException {
        return Arrays.stream((Date[]) array.getArray()).map(Date::toLocalDate).toList();
    }
}
