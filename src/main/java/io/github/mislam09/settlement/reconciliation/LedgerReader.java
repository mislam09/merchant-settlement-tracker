package io.github.mislam09.settlement.reconciliation;

import io.github.mislam09.settlement.imports.ConflictStore;
import io.github.mislam09.settlement.imports.CoverageStore;
import io.github.mislam09.settlement.matching.BankLine;
import io.github.mislam09.settlement.matching.Entry;
import io.github.mislam09.settlement.matching.EntryType;
import io.github.mislam09.settlement.matching.Ledger;
import io.github.mislam09.settlement.matching.Leg;
import io.github.mislam09.settlement.matching.ManualLink;
import io.github.mislam09.settlement.matching.Payout;
import io.github.mislam09.settlement.matching.RecordKind;
import io.github.mislam09.settlement.matching.RecordRef;
import io.github.mislam09.settlement.matching.Sale;
import io.github.mislam09.settlement.matching.Separation;
import io.github.mislam09.settlement.money.Money;
import io.github.mislam09.settlement.settings.SettingsStore;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Reads everything the reconciler needs. Call it in a repeatable-read transaction so that it is one snapshot. */
@Component
class LedgerReader {

    private final JdbcClient jdbc;
    private final SettingsStore settings;
    private final ConflictStore conflicts;
    private final CoverageStore coverage;

    LedgerReader(JdbcClient jdbc, SettingsStore settings, ConflictStore conflicts, CoverageStore coverage) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.conflicts = conflicts;
        this.coverage = coverage;
    }

    Ledger read() {
        return new Ledger(sales(), entries(), payouts(), bankLines(), links(), new HashSet<>(separations()),
                conflicts.withRecordedVersionInUse(), coverage.read(), settings.get().toRules());
    }

    private List<Sale> sales() {
        return jdbc.sql("select * from sales").query((rs, i) -> new Sale(rs.getLong("id"), rs.getString("external_id"),
                rs.getObject("sold_on", LocalDate.class), instant(rs, "sold_at"), money(rs, "amount_minor"),
                rs.getString("tender"), rs.getString("payment_ref"))).list();
    }

    private List<Entry> entries() {
        return jdbc.sql("select * from processor_entries").query((rs, i) -> new Entry(rs.getLong("id"),
                rs.getString("external_id"), EntryType.valueOf(rs.getString("type")), rs.getString("order_ref"),
                rs.getString("parent_ref"), money(rs, "gross_minor"), money(rs, "fee_minor"), money(rs, "net_minor"),
                rs.getObject("occurred_on", LocalDate.class), instant(rs, "occurred_at"), rs.getString("payout_ref"),
                rs.getBoolean("payout_known"))).list();
    }

    private List<Payout> payouts() {
        return jdbc.sql("select * from payouts").query((rs, i) -> new Payout(rs.getLong("id"), rs.getString("external_id"),
                rs.getString("currency"), rs.getObject("amount_minor") == null ? null : money(rs, "amount_minor"),
                rs.getObject("initiated_on", LocalDate.class), rs.getString("bank_ref"))).list();
    }

    private List<BankLine> bankLines() {
        return jdbc.sql("select * from bank_lines").query((rs, i) -> new BankLine(rs.getLong("id"),
                rs.getObject("booked_on", LocalDate.class), money(rs, "amount_minor"), rs.getString("description"),
                rs.getString("reference"))).list();
    }

    private List<ManualLink> links() {
        Map<Long, ManualLink> links = new LinkedHashMap<>();
        jdbc.sql("""
                        select l.id, l.leg, l.created_by, l.as_group, r.record_kind, r.record_id
                        from manual_links l join manual_link_records r on r.link_id = l.id
                        where l.removed_at is null order by l.id, r.record_kind, r.record_id""")
                .query(rs -> {
                    long id = rs.getLong("id");
                    if (!links.containsKey(id)) {
                        links.put(id, new ManualLink(id, Leg.valueOf(rs.getString("leg")), new ArrayList<>(), rs.getString("created_by"),
                                rs.getBoolean("as_group")));
                    }
                    links.get(id).records().add(ref(rs, "record_kind", "record_id"));
                });
        return List.copyOf(links.values());
    }

    private List<Separation> separations() {
        return jdbc.sql("select * from separations").query((rs, i) -> new Separation(
                ref(rs, "first_kind", "first_id"), ref(rs, "second_kind", "second_id"))).list();
    }

    private static RecordRef ref(ResultSet rs, String kind, String id) throws SQLException {
        return new RecordRef(RecordKind.valueOf(rs.getString(kind)), rs.getLong(id));
    }

    private static Money money(ResultSet rs, String column) throws SQLException {
        return new Money(rs.getLong(column), rs.getString("currency"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime time = rs.getObject(column, OffsetDateTime.class);
        return time == null ? null : time.toInstant();
    }
}
