package io.github.mislam09.settlement.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mislam09.settlement.IntegrationTest;
import io.github.mislam09.settlement.imports.ConflictStore;
import io.github.mislam09.settlement.imports.ImportQueries.CoveredDates;
import io.github.mislam09.settlement.matching.DateRange;
import io.github.mislam09.settlement.settings.Settings;
import io.github.mislam09.settlement.settings.SettingsStore;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** What is missing from a file is a problem. What no file covers is only unknown. */
class CoverageTest extends IntegrationTest {

    private static final String PAYOUTS = """
            payout_id,initiated_on,amount,currency
            po_Oct00006,2026-10-06,101.00,USD
            po_Nov00010,2026-11-10,102.00,USD
            po_Dec00008,2026-12-08,103.00,USD
            po_Dec00018,2026-12-18,104.00,USD
            """;
    private static final String BANK = "booked_on,description,amount,currency\n";
    private static final String DECEMBER = BANK + "2026-12-01,RENT,-900.00,USD\n2026-12-20,FEE,-1.00,USD\n";

    @Autowired
    private SettingsStore settings;
    @Autowired
    private ConflictStore conflicts;

    @Test
    void aPayoutIsMissingOnlyIfAStatementCoversTheDaysItShouldHaveArrived() {
        importFile("payouts.csv", PAYOUTS);
        importFile("december.csv", DECEMBER);
        assertThat(missingPayouts()).containsExactly("po_Dec00008");
        assertThat(reasonFor("po_Oct00006")).contains("covers 2026-12-01 to 2026-12-20, which leaves 2026-10-09 open");

        importFile("october.csv", BANK + "2026-10-01,RENT,-900.00,USD\n2026-10-30,FEE,-1.00,USD\n");
        assertThat(missingPayouts()).containsExactly("po_Dec00008", "po_Oct00006");
        assertThat(reasonFor("po_Nov00010")).as("neither statement says anything about November")
                .contains("covers 2026-10-01 to 2026-10-30 and 2026-12-01 to 2026-12-20, which leaves 2026-11-16 open");
    }

    @Test
    void theOtherSourcesAreJudgedTheSameWay() {
        String processor = "entry_id,type,created_at,order_id,gross,currency,payout_id\n";
        importFile("october.csv", processor + "ch_1,charge,2026-10-01,1001,5.00,USD,\nch_2,charge,2026-10-30,1009,5.00,USD,\n");
        importFile("december.csv", processor + "ch_3,charge,2026-12-01,1030,5.00,USD,\nch_4,charge,2026-12-20,1040,5.00,USD,\n");
        importFile("sales.csv", "order_id,sold_at,amount,currency\n1001,2026-10-01,5.00,USD\n1005,2026-10-15,5.00,USD\n1020,2026-11-15,5.00,USD\n"
                + "1035,2026-12-10,5.00,USD\n1040,2026-12-20,5.00,USD\n");
        importFile("bank.csv", BANK + "2026-11-12,EXAMPLEPAY,77.00,USD\n2026-12-10,EXAMPLEPAY,78.00,USD\n");
        assertThat(jdbc.queryForList("""
                select s.external_id from discrepancies d join discrepancy_records r on r.discrepancy_id = d.id join sales s on s.id = r.record_id
                where d.type = 'SALE_NOT_CHARGED' order by 1""", String.class)).as("nothing is known about November").containsExactly("1005", "1035");
        assertThat(jdbc.queryForList("select actual_minor from discrepancies where type = 'UNEXPECTED_DEPOSIT'", Long.class)).containsExactly(7800L);
        assertThat(jdbc.queryForList("select occurred_on::text from discrepancies where type = 'NOT_PAID_OUT' order by 1", String.class))
                .as("a payout of 30 October would be in the missing file").containsExactly("2026-10-01", "2026-12-01");
    }

    @Test
    void aFileOfKnownRowsStillCoversItsDatesAndAWeekendIsNoGap() {
        importFile("a.csv", BANK + "2026-12-01,RENT,-900.00,USD\n2026-12-18,FEE,-1.00,USD\n");
        importFile("b.csv", BANK + "2026-12-21,FEE,-1.00,USD\n");
        assertThat(importQueries.coveredDates()).containsExactly(new CoveredDates("Bank statement, USD",
                List.of(range("2026-12-01", "2026-12-21")), List.of()));
        importFile("c.csv", BANK + "2027-01-04,FEE,-1.00,USD\n");
        assertThat(importQueries.coveredDates()).singleElement()
                .satisfies(bank -> assertThat(bank.gaps()).containsExactly(range("2026-12-22", "2027-01-03")));
        importFile("d.csv", BANK + "2026-12-21,FEE,-1.00,USD\n2027-01-04,FEE,-1.00,USD\n");
        assertThat(importQueries.coveredDates()).singleElement().satisfies(bank -> assertThat(bank.gaps()).isEmpty());
    }

    /** This is how a gap is closed. The file adds no record, but what was waiting for those dates can now be judged. */
    @Test
    void aFileOfKnownRowsThatClosesAGapShowsWhatIsMissing() {
        importFile("payouts.csv", "payout_id,initiated_on,amount,currency\npo_Dec00018,2026-12-18,99.00,USD\n");
        importFile("a.csv", BANK + "2026-12-01,RENT,-900.00,USD\n2026-12-18,FEE,-1.00,USD\n");
        importFile("b.csv", BANK + "2026-12-28,FEE,-1.00,USD\n2026-12-31,FEE,-1.00,USD\n");
        assertThat(missingPayouts()).isEmpty();
        assertThat(importFile("c.csv", BANK + "2026-12-18,FEE,-1.00,USD\n2026-12-28,FEE,-1.00,USD\n").added()).isZero();
        assertThat(missingPayouts()).containsExactly("po_Dec00018");

        String header = "entry_id,type,created_at,gross,currency,payout_id\n";
        String first = "ch_1,charge,2026-12-01,50.00,USD,\nch_2,charge,2026-12-02,60.00,USD,\n";
        String second = "ch_3,charge,2026-12-14,70.00,USD,\nch_4,charge,2026-12-18,80.00,USD,\n";
        importFile("first.csv", header + first);
        importFile("second.csv", header + second);
        assertThat(openTypes()).doesNotContain("NOT_PAID_OUT");
        assertThat(importFile("both.csv", header + first + second).added()).isZero();
        assertThat(jdbc.queryForList("select expected_minor from discrepancies where type = 'NOT_PAID_OUT' order by 1", Long.class))
                .containsExactly(5000L, 6000L);
    }

    /** Some processors export each currency into a file of its own. */
    @Test
    void aProcessorFileSpeaksOnlyForTheCurrenciesInIt() {
        String header = "entry_id,type,created_at,gross,currency,payout_id\n";
        importFile("eur-11.csv", header + "ch_1,charge,2026-11-02,20.00,EUR,po_Nov00002\nch_2,charge,2026-11-30,80.00,EUR,\n");
        importFile("payouts.csv", "payout_id,initiated_on,amount,currency\npo_Nov00002,2026-11-02,20.00,EUR\npo_Dec00001,2026-12-01,80.00,EUR\n");
        importFile("bank.csv", BANK + "2026-11-03,EXAMPLEPAY,20.00,EUR\n2026-12-02,EXAMPLEPAY,80.00,EUR\n2026-12-15,EXAMPLEPAY,55.00,EUR\n");
        assertThat(openTypes()).isEmpty();

        importFile("usd.csv", header + "ch_3,charge,2026-11-02,30.00,USD,po_Nov00003\nch_4,charge,2026-12-31,40.00,USD,po_Dec00031\n");
        assertThat(openTypes()).as("no file has EUR entries for December").isEmpty();
        assertThat(jdbc.queryForList("select reason from match_groups where state = 'WAITING' and reason like '%leaves 2026-12-15 open%'", String.class))
                .singleElement().asString().contains("EUR processor records cover 2026-11-02 to 2026-12-01");

        importFile("eur-12.csv", header + "ch_2,charge,2026-11-30,80.00,EUR,po_Dec00001\nch_5,charge,2026-12-31,10.00,EUR,\n");
        assertThat(openTypes()).containsExactly("UNEXPECTED_DEPOSIT");
    }

    @Test
    void aForgottenWeekIsNotCovered() {
        importFile("payouts.csv", "payout_id,initiated_on,amount,currency\npo_Nov00020,2026-11-20,99.00,USD\npo_Nov00023,2026-11-23,98.00,USD\n");
        importFile("first.csv", BANK + "2026-11-16,RENT,-900.00,USD\n2026-11-20,FEE,-1.00,USD\n");
        importFile("third.csv", BANK + "2026-11-30,FEE,-1.00,USD\n2026-12-04,FEE,-1.00,USD\n");
        assertThat(missingPayouts()).isEmpty();
        assertThat(reasonFor("po_Nov00020")).contains("covers 2026-11-16 to 2026-11-20 and 2026-11-30 to 2026-12-04, which leaves 2026-11-25 open");
        assertThat(importQueries.coveredDates()).filteredOn(source -> source.source().startsWith("Bank")).singleElement()
                .satisfies(bank -> assertThat(bank.gaps()).containsExactly(range("2026-11-21", "2026-11-29")));
    }

    @Test
    void theDatesFollowTheTimeZoneOfTheBusiness() {
        importFile("sales.csv", "order_id,sold_at,amount,currency\n1001,2026-12-02T03:30:00Z,5.00,USD\n1002,2026-12-20T03:30:00Z,5.00,USD\n");
        assertThat(importQueries.coveredDates().getFirst().periods()).containsExactly(range("2026-12-01", "2026-12-19"));
        Settings now = settings.get();
        settings.update(new Settings(ZoneId.of("Europe/Berlin"), now.defaultCurrency(), now.settlementDays(), now.payoutDays(), now.saleWindowMinutes(),
                now.bankDescriptors(), now.offlineTenders(), now.holidays()));
        assertThat(importQueries.coveredDates().getFirst().periods()).containsExactly(range("2026-12-02", "2026-12-20"));
    }

    @Test
    void aNewTimeZoneAlsoMovesTheDatesOfVersionsThatConflict() {
        String sales = "order_id,sold_at,amount,currency\n1001,2026-11-05T02:00:00Z,";
        importFile("a.csv", sales + "50.00,USD\n");
        importFile("b.csv", sales + "55.00,USD\n");
        inZone("Europe/Berlin");
        assertThat(jdbc.queryForObject("select reason from discrepancies where type = 'CONFLICTING_RECORD'", String.class))
                .contains("amount was 50.00 USD and is now 55.00 USD").doesNotContain("date was");
        conflicts.useIncoming(jdbc.queryForObject("select id from record_conflicts", Long.class));
        assertThat(jdbc.queryForObject("select sold_on::text from sales", String.class)).isEqualTo("2026-11-05");
    }

    /** Dates were not moved before, so an older database can hold one version twice. */
    @Test
    void aNewTimeZoneDoesNotFailOnVersionsThatDifferOnlyInAnOldDate() {
        String sales = "order_id,sold_at,amount,currency\n1001,2026-11-05T02:00:00Z,";
        importFile("a.csv", sales + "50.00,USD\n");
        importFile("b.csv", sales + "55.00,USD\n");
        jdbc.update("insert into record_conflicts (kind, external_id, import_id, line_no, incoming) "
                + "select kind, external_id, import_id, line_no, jsonb_set(incoming, '{sold_on}', '\"2026-11-05\"') from record_conflicts");
        inZone("Europe/Berlin");
        assertThat(count("record_conflicts")).isEqualTo(2);
    }

    private void inZone(String zone) {
        Settings old = settings.get();
        settings.update(new Settings(ZoneId.of(zone), old.defaultCurrency(), old.settlementDays(), old.payoutDays(), old.saleWindowMinutes(),
                old.bankDescriptors(), old.offlineTenders(), old.holidays()));
        runJobs();
    }

    @Test
    void saysThatAPayoutMayHaveArrivedBeforeTheStatementStarts() {
        importFile("payouts.csv", "payout_id,initiated_on,amount,currency\npo_Nov00027,2026-11-27,99.00,USD\n");
        importFile("december.csv", DECEMBER);
        assertThat(missingPayouts()).containsExactly("po_Nov00027");
        assertThat(reasonFor("po_Nov00027")).endsWith("It may have arrived before 2026-12-01, when the statement starts.");
    }

    private List<String> missingPayouts() {
        return jdbc.queryForList("""
                select p.external_id from discrepancies d join discrepancy_records r on r.discrepancy_id = d.id join payouts p on p.id = r.record_id
                where d.type = 'MISSING_DEPOSIT' and d.status = 'OPEN' order by 1""", String.class);
    }

    private String reasonFor(String payout) {
        return jdbc.queryForObject("select reason from match_groups where natural_key = 'payout:' || (select id from payouts where external_id = ?)",
                String.class, payout);
    }

    private static DateRange range(String first, String last) {
        return new DateRange(LocalDate.parse(first), LocalDate.parse(last));
    }
}
