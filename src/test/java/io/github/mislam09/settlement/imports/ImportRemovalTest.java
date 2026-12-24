package io.github.mislam09.settlement.imports;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mislam09.settlement.IntegrationTest;
import io.github.mislam09.settlement.imports.ImportQueries.ImportView;
import io.github.mislam09.settlement.matching.Leg;
import io.github.mislam09.settlement.matching.RecordKind;
import io.github.mislam09.settlement.matching.RecordRef;
import io.github.mislam09.settlement.review.RemovalJob;
import io.github.mislam09.settlement.review.ReviewService;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;

/** Removing an import leaves everything as if the file had never been sent. */
class ImportRemovalTest extends IntegrationTest {

    private static final String SALES = "order_id,sold_at,amount,currency\n";
    private static final String ENTRIES = "entry_id,type,created_at,order_id,gross,fee,currency,payout_id\n";
    private static final String ENTRIES_WITHOUT_PAYOUT_IDS = "entry_id,type,created_at,order_id,gross,fee,currency\n";
    private static final String PAYOUTS = "payout_id,initiated_on,amount,currency,bank_reference\n";
    private static final String BANK = "booked_on,description,amount,currency\n";

    private record Upload(String name, String content) {
    }

    @Autowired
    private RemovalJob removal;
    @Autowired
    private ReviewService review;

    @Test
    void deletesWhatOnlyThisFileContainsAndSaysSo() {
        ImportView wrong = importFile("wrong.csv", SALES + "1001,2026-12-01,5.00,USD\n1002,2026-12-02,6.00,USD\n1003,2026-12-02,x,USD\n");
        ImportView right = importFile("right.csv", SALES + "1002,2026-12-02,6.00,USD\n1004,2026-12-03,7.00,USD\n");
        long shared = idOf("sales", "1002");
        remove(wrong);

        assertThat(jdbc.queryForList("select external_id from sales order by 1", String.class)).containsExactly("1002", "1004");
        assertThat(idOf("sales", "1002")).as("the same record, so what refers to it still does").isEqualTo(shared);
        assertThat(jdbc.queryForObject("select import_id from sales where external_id = '1002'", Long.class)).isEqualTo(right.id());
        ImportView gone = importQueries.find(wrong.id()).orElseThrow();
        assertThat(gone.status()).isEqualTo("REMOVED");
        assertThat(gone.removedBy()).isEqualTo("sam");
        assertThat(gone.removed()).isEqualTo(1);
        assertThat(importQueries.notes(wrong.id())).isEmpty();
        assertThat(importQueries.coveredDates().getFirst().periods()).singleElement().hasToString("2026-12-02 to 2026-12-03");
        assertThat(importFile("wrong.csv", SALES + "1001,2026-12-01,5.00,USD\n1002,2026-12-02,6.00,USD\n1003,2026-12-02,x,USD\n").added())
                .as("the same file may be sent again").isEqualTo(1);
    }

    @Test
    void takesBackAVersionThatAPersonHadChosen() {
        importFile("first.csv", SALES + "1001,2026-12-01,5.00,USD\n");
        importFile("second.csv", SALES + "1001,2026-12-01,6.00,USD\n");
        ImportView third = importFile("third.csv", SALES + "1001,2026-12-01,7.00,USD\n");
        long conflict = jdbc.queryForObject("select id from discrepancies where type = 'CONFLICTING_RECORD' and reason like '%7.00%'", Long.class);
        review.useNewVersion(conflict, "Corrected", "sam");
        runJobs();
        assertThat(openTypes()).doesNotContain("CONFLICTING_RECORD");
        remove(third);
        assertThat(jdbc.queryForObject("select amount_minor from sales", Long.class)).isEqualTo(500);
        assertThat(jdbc.queryForList("select reason from discrepancies where type = 'CONFLICTING_RECORD' and status = 'OPEN'", String.class))
                .as("nobody has chosen between the first two").singleElement().asString().contains("5.00", "6.00");
    }

    @Test
    void keepsDecisionsAboutOtherFiles() {
        ImportView first = importFile("first.csv", SALES + "1001,2026-12-01,5.00,USD\n");
        importFile("second.csv", SALES + "1001,2026-12-01,5.00,USD\n1002,2026-12-01,5.00,USD\n");
        importFile("third.csv", SALES + "1001,2026-12-01,6.00,USD\n");
        long conflict = openDiscrepancy("CONFLICTING_RECORD");
        review.accept(conflict, jdbc.queryForObject("select fingerprint from discrepancies where id = ?", String.class, conflict), "Typo", "sam");
        remove(first);
        assertThat(jdbc.queryForObject("select status from discrepancies where id = ?", String.class, conflict)).isEqualTo("ACCEPTED");
        assertThat(openTypes()).doesNotContain("CONFLICTING_RECORD");
    }

    @Test
    void endsLinksAndSeparationsThatHaveLostARecord() {
        importFile("payouts.csv", PAYOUTS + "po_Kept0001,2026-12-01,50.00,USD,\npo_Kept0002,2026-12-01,60.00,USD,\npo_Later0003,2026-12-18,1.00,USD,\n");
        ImportView bank = importFile("bank.csv", BANK + "2026-12-02,EXAMPLEPAY,49.00,USD\n2026-12-02,EXAMPLEPAY,60.00,USD\n2026-12-20,FEE,-1.00,USD\n");
        importFile("bank2.csv", BANK + "2026-12-02,EXAMPLEPAY,60.00,USD\n2026-12-20,FEE,-1.00,USD\n");
        review.link(openDiscrepancy("MISSING_DEPOSIT"), Leg.SETTLEMENT, List.of(new RecordRef(RecordKind.PAYOUT, idOf("payouts", "po_Kept0001")),
                new RecordRef(RecordKind.BANK_LINE, jdbc.queryForObject("select id from bank_lines where amount_minor = 4900", Long.class))), "Wire fee", "sam");
        runJobs();
        assertThat(openTypes()).containsExactly("SHORT_DEPOSIT");
        remove(bank);
        assertThat(openTypes()).containsExactly("MISSING_DEPOSIT");
        assertThat(count("manual_links where removed_at is not null")).isEqualTo(1);
        assertThat(count("match_groups where state = 'MATCHED' and leg = 'SETTLEMENT'")).as("the line that the second file also has").isEqualTo(1);
    }

    @Test
    void forgetsThatTheFileHadAColumnForThePayoutId() {
        importFile("entries.csv", ENTRIES_WITHOUT_PAYOUT_IDS + "ch_1,charge,2026-12-01,,50.00,0,USD\nch_2,charge,2026-12-02,,60.00,0,USD\n");
        importFile("bank.csv", BANK + "2026-12-01,RENT,-900.00,USD\n2026-12-03,EXAMPLEPAY,60.00,USD\n2026-12-31,FEE,-1.00,USD\n");
        assertThat(openTypes()).containsExactly("NOT_PAID_OUT");
        List<String> before = ledger();
        ImportView blank = importFile("blank.csv", ENTRIES + "ch_1,charge,2026-12-01,,50.00,0,USD,\nch_2,charge,2026-12-02,,60.00,0,USD,\n");
        assertThat(openTypes()).as("a newer export will tell").isEmpty();
        remove(blank);
        assertThat(ledger()).isEqualTo(before);
    }

    @Test
    void anImportThatCannotBeRemovedStays() {
        ImportView done = importFile("sales.csv", SALES + "1001,2026-12-01,5.00,USD\n");
        jdbc.execute("create rule keep as on delete to sales do instead select 1/0");
        try {
            removal.request(done.id(), "sam");
            for (int attempt = 0; attempt < 5; attempt++) {
                jdbc.update("update jobs set run_at = now()");
                worker.runNext();
            }
        } finally {
            jdbc.execute("drop rule keep on sales");
        }
        ImportView still = importQueries.find(done.id()).orElseThrow();
        assertThat(still.status()).isEqualTo("DONE");
        assertThat(still.failure()).contains("could not be removed");
        assertThat(count("sales")).isEqualTo(1);
    }

    /** Those that are listed one by one have failed before. */
    static LongStream seeds() {
        return LongStream.concat(LongStream.range(0, 40), LongStream.of(1018, 1100, 1116, 2170, 2333, 2509, 2795, 2860));
    }

    /** Files that overlap, complete and contradict each other, in any order. */
    @ParameterizedTest
    @MethodSource("seeds")
    void leavesTheSameLedgerAsWithoutTheFile(long seed) {
        Random random = new Random(seed);
        leavesTheSameLedger(IntStream.range(0, 5).mapToObj(i -> upload(i, random)).toList(), random);
    }

    @ParameterizedTest
    @MethodSource("seeds")
    void leavesTheSameLedgerIfSomeFilesHaveNoPayoutIds(long seed) {
        Random random = new Random(seed);
        leavesTheSameLedger(IntStream.range(0, 5).mapToObj(i -> upload(i, random))
                .map(upload -> random.nextBoolean() ? upload : withoutPayoutIds(upload)).toList(), random);
    }

    private static Upload withoutPayoutIds(Upload upload) {
        return !upload.content().startsWith(ENTRIES) ? upload : new Upload(upload.name(),
                ENTRIES_WITHOUT_PAYOUT_IDS + upload.content().substring(ENTRIES.length()).replaceAll("(?m),[^,\n]*$", ""));
    }

    private void leavesTheSameLedger(List<Upload> uploads, Random random) {
        int unwanted = random.nextInt(uploads.size());

        List<ImportView> imported = new ArrayList<>();
        uploads.forEach(upload -> imported.add(importFile(upload.name(), upload.content())));
        remove(imported.get(unwanted));
        List<String> afterRemoval = ledger();

        emptyTheDatabase();
        for (int i = 0; i < uploads.size(); i++) {
            if (i != unwanted) {
                importFile(uploads.get(i).name(), uploads.get(i).content());
            }
        }
        assertThat(afterRemoval).isEqualTo(ledger());
    }

    private static Upload upload(int number, Random random) {
        StringBuilder rows = new StringBuilder();
        int kind = random.nextInt(4);
        for (int i = 0; i < 6; i++) {
            int id = random.nextInt(8);
            String day = "2026-12-0" + (1 + id / 2);
            String amount = (random.nextInt(4) == 0 ? 20 + id : 10 + id) + ".00";
            boolean blank = random.nextInt(3) == 0;
            String currency = random.nextInt(4) == 0 ? "EUR" : "USD";
            rows.append(switch (kind) {
                case 0 -> "100" + id + "," + day + "," + amount + ",USD\n";
                case 1 -> "ch_" + id + ",charge," + day + "," + (blank ? "" : "100" + id) + "," + amount + ",0," + currency + "," + (random.nextBoolean() ? "" : "po_Batch00" + id / 3) + "\n";
                case 2 -> "po_Batch00" + id / 3 + "," + day + "," + amount + "," + currency + "," + (blank ? "" : "TRACE000" + id) + "\n";
                default -> day + ",EXAMPLEPAY " + (blank ? "" : "PO_BATCH00" + id / 3) + "," + amount + ",USD\n";
            });
        }
        return new Upload("file" + number + ".csv", List.of(SALES, ENTRIES, PAYOUTS, BANK).get(kind) + rows);
    }

    private List<String> ledger() {
        List<String> all = new ArrayList<>();
        for (String query : List.of(
                "select concat_ws('|', 'sale', external_id, sold_on, amount_minor) from sales",
                "select concat_ws('|', 'entry', external_id, order_ref, gross_minor, currency, coalesce(payout_ref, '-'), occurred_on, payout_known, in_scope) from processor_entries",
                "select concat_ws('|', 'payout', external_id, currency, coalesce(amount_minor, 0), initiated_on, coalesce(bank_ref, '-')) from payouts",
                "select concat_ws('|', 'line', external_id, booked_on, amount_minor, description) from bank_lines",
                "select concat_ws('|', 'conflict', c.kind, external_id, incoming, filename) from record_conflicts c join imports i on i.id = import_id",
                "select concat_ws('|', 'covered', filename, first_on, last_on) from import_coverage join imports i on i.id = import_id",
                "select concat_ws('|', type, occurred_on, expected_minor, actual_minor, regexp_replace(reason, 'line [0-9]+', '')) from discrepancies where status = 'OPEN'",
                "select concat_ws('|', 'group', leg, state, rule, latest_on, reason) from match_groups")) {
            all.addAll(jdbc.queryForList(query, String.class).stream().sorted().toList());
        }
        return all;
    }

    private void remove(ImportView done) {
        removal.request(done.id(), "sam");
        assertThat(importQueries.find(done.id()).orElseThrow().status()).isEqualTo("REMOVING");
        runJobs();
    }

    private long idOf(String table, String externalId) {
        return jdbc.queryForObject("select id from " + table + " where external_id = ?", Long.class, externalId);
    }
}
