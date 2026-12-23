package io.github.mislam09.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mislam09.settlement.matching.BusinessCalendar;
import io.github.mislam09.settlement.matching.Coverage;
import io.github.mislam09.settlement.matching.Entry;
import io.github.mislam09.settlement.matching.EntryType;
import io.github.mislam09.settlement.matching.Ledger;
import io.github.mislam09.settlement.matching.Reconciler;
import io.github.mislam09.settlement.matching.Rules;
import io.github.mislam09.settlement.matching.Sale;
import io.github.mislam09.settlement.money.Money;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.stream.LongStream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** An installation with data from the first version of the schema goes on without losing decisions. */
class UpgradeTest extends IntegrationTest {

    @Test
    void decisionsAndCoverageSurviveTheUpgrade() {
        jdbc.execute("create database first_version");
        DriverManagerDataSource source = new DriverManagerDataSource(POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/first_version"),
                POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(source).target("1").load().migrate();
        JdbcTemplate old = new JdbcTemplate(source);
        old.update("insert into imports (kind, filename, sha256, content, status, uploaded_by) values ('SALES', 's.csv', 'a', '', 'DONE', 'pat'), "
                + "('PROCESSOR', 'p.csv', 'b', '', 'DONE', 'pat'), ('PAYOUTS', 'o.csv', 'c', '', 'FAILED', 'pat')");
        old.update("insert into sales (external_id, sold_on, sold_at, amount_minor, currency, import_id, line_no) values "
                + "('1', '2026-12-01', '2026-12-01T18:00Z', 450, 'USD', 1, 2), ('2', '2026-12-03', '2026-12-03T18:00Z', 450, 'USD', 1, 3)");
        old.update("insert into processor_entries (external_id, type, gross_minor, fee_minor, net_minor, currency, occurred_on, payout_ref, import_id, line_no) "
                + "values ('ch_1', 'CHARGE', 450, 0, 450, 'USD', '2026-12-01', 'po_1', 2, 2), ('ch_2', 'CHARGE', 450, 0, 450, 'EUR', '2026-12-05', null, 2, 3)");
        old.update("insert into payouts (external_id, currency, import_id, line_no) values ('po_1', 'USD', 2, 2)");
        old.update("insert into discrepancies (natural_key, type, leg, status, reason, occurred_on, fingerprint) values "
                + "('AMBIGUOUS_CHARGE:SALE:1+SALE:2+ENTRY:1', 'AMBIGUOUS_CHARGE', 'SALES', 'ACCEPTED', 'x', '2026-12-01', 'f')");
        Flyway.configure().dataSource(source).load().migrate();

        assertThat(old.queryForObject("select natural_key from discrepancies where status = 'ACCEPTED'", String.class))
                .isEqualTo(Reconciler.reconcile(twoSalesAndOneCharge()).discrepancies().getFirst().key());
        assertThat(old.queryForList("select concat_ws(' ', import_id, currency, first_on, last_on, first_at is null) from import_coverage order by 1", String.class))
                .containsExactly("1 USD 2026-12-01 2026-12-03 f", "2 EUR 2026-12-01 2026-12-05 t", "2 USD 2026-12-01 2026-12-05 t");
        assertThat(old.queryForList("select type from jobs", String.class)).containsExactly("RECONCILE");
    }

    private static Ledger twoSalesAndOneCharge() {
        LocalDate day = LocalDate.parse("2026-12-01");
        Money price = new Money(450, "USD");
        List<Sale> sales = LongStream.of(1, 2).mapToObj(id -> new Sale(id, String.valueOf(id), day, null, price, null, null)).toList();
        Entry charge = new Entry(1, "ch_1", EntryType.CHARGE, null, null, price, new Money(0, "USD"), price, day, null, null, true);
        return new Ledger(sales, List.of(charge), List.of(), List.of(), List.of(), Set.of(), List.of(), new Coverage(List.of()),
                new Rules(Set.of(), Set.of(), 3, 5, Duration.ofMinutes(15), new BusinessCalendar(Set.of())));
    }
}
