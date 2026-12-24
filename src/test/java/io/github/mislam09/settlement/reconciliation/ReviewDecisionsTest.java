package io.github.mislam09.settlement.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.mislam09.settlement.IntegrationTest;
import io.github.mislam09.settlement.matching.Leg;
import io.github.mislam09.settlement.matching.RecordKind;
import io.github.mislam09.settlement.matching.RecordRef;
import io.github.mislam09.settlement.report.PeriodReport.Statement;
import io.github.mislam09.settlement.report.ReportService;
import io.github.mislam09.settlement.review.ReviewException;
import io.github.mislam09.settlement.review.ReviewQueries;
import io.github.mislam09.settlement.review.ReviewService;
import java.time.YearMonth;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

class ReviewDecisionsTest extends IntegrationTest {

    private static final String PAYOUTS = "payout_id,payout_date,amount,currency\n";
    private static final String BANK = "booked_on,description,amount,currency,line_id\n";

    @Autowired
    private ReviewService review;
    @Autowired
    private ReviewQueries queries;
    @Autowired
    private ReportService reports;
    @Autowired
    private TransactionTemplate transaction;

    @Test
    void anAcceptedDifferenceStaysAcceptedAndLeavesTheOpenBalance() {
        shortDeposit();
        assertThat(december().closing().minor()).isEqualTo(1500);
        long id = accept("SHORT_DEPOSIT", "Bank fee");

        jobs.requestReconciliation();
        runJobs();
        importFile("more.csv", BANK + "2026-12-09,RENT,-900.00,USD,b9\n");
        assertThat(status(id)).isEqualTo("ACCEPTED");
        assertThat(december()).satisfies(statement -> {
            assertThat(statement.closing().minor()).isZero();
            assertThat(statement.tiesOut()).isTrue();
        });

        review.reopen(id, "The bank denies it", "pat");
        assertThat(status(id)).isEqualTo("OPEN");
        assertThat(december().closing().minor()).isEqualTo(1500);
        assertThat(queries.detail(id).orElseThrow().events()).extracting(ReviewQueries.Event::note)
                .containsExactlyInAnyOrder("Bank fee", "The bank denies it");
    }

    @Test
    void aDisputeOverADuplicateChargeIsReportedInTheMonthsItMovesMoney() {
        importFile("sales.csv", "order_id,sold_at,amount,currency\n1001,2026-12-01 10:00,45.00,USD\n1002,2027-01-20 10:00,1.00,USD\n");
        importFile("processor.csv", "entry_id,type,created_at,order_id,charge_id,gross,fee,net,currency\n"
                + "ch_1,charge,2026-12-01 10:00,1001,,45.00,0,45.00,USD\nch_2,charge,2026-12-01 10:02,1001,,45.00,0,45.00,USD\n"
                + "cb_1,chargeback,2026-12-09 09:00,,ch_2,-45.00,0,-45.00,USD\n"
                + "cr_1,chargeback_reversal,2027-01-15 09:00,,ch_2,45.00,0,45.00,USD\n"
                + "ch_3,charge,2027-01-20 10:00,1002,,1.00,0,1.00,USD\n");
        Statement december = reports.report(YearMonth.of(2026, 12), "USD").sales();
        Statement january = reports.report(YearMonth.of(2027, 1), "USD").sales();
        assertThat(december.closing().minor()).as("the customer has the money back").isZero();
        assertThat(january.closing().minor()).as("the merchant has it again").isEqualTo(-4500);
        assertThat(december.tiesOut() && january.tiesOut()).isTrue();
        assertThat(openTypes()).as("without a bank statement nobody knows what was paid out").containsExactly("DUPLICATE_CHARGE");
    }

    @Test
    void anAcceptedDifferenceOpensAgainWhenTheFactsChange() {
        shortDeposit();
        long id = accept("SHORT_DEPOSIT", "Bank fee");
        importFile("late.csv", BANK + "2026-12-04,EXAMPLEPAY PO_7HQ2LMXC91,5.00,USD,b2\n");
        assertThat(status(id)).isEqualTo("OPEN");
        assertThat(queries.detail(id).orElseThrow().item().difference().minor()).isEqualTo(-1000);
        assertThat(december().tiesOut()).isTrue();
    }

    @Test
    void refusesToAcceptWhatChangedSinceItWasShown() {
        shortDeposit();
        long id = openDiscrepancy("SHORT_DEPOSIT");
        String seen = queries.detail(id).orElseThrow().item().fingerprint();
        importFile("late.csv", BANK + "2026-12-04,EXAMPLEPAY PO_7HQ2LMXC91,5.00,USD,b2\n");
        assertThatThrownBy(() -> review.accept(id, seen, "Bank fee", "pat")).isInstanceOf(ReviewException.class);
        assertThatThrownBy(() -> review.accept(id, queries.detail(id).orElseThrow().item().fingerprint(), "  ", "pat"))
                .isInstanceOf(ReviewException.class);
        assertThat(status(id)).isEqualTo("OPEN");
    }

    @Test
    void aMissingDepositResolvesItselfWhenItArrivesEvenAfterBeingAccepted() {
        importFile("payouts.csv", PAYOUTS + "po_7Hq2LmXc91,2026-12-01,150.00,USD\n");
        importFile("bank.csv", BANK + "2026-12-01,FEE,-1.00,USD,b0\n2026-12-10,RENT,-900.00,USD,b1\n");
        long id = accept("MISSING_DEPOSIT", "Asked the processor");
        importFile("bank2.csv", BANK + "2026-12-11,EXAMPLEPAY PO_7HQ2LMXC91,150.00,USD,b2\n");
        assertThat(status(id)).isEqualTo("RESOLVED");
        assertThat(openTypes()).as("it did arrive late").containsExactly("DEPOSIT_TIMING");
        assertThat(december()).satisfies(statement -> {
            assertThat(statement.closing().minor()).isZero();
            assertThat(statement.tiesOut()).isTrue();
        });
    }

    @Test
    void linkingByHandSettlesAnAmbiguityAndSurvivesNewFiles() {
        twins();
        long id = openDiscrepancy("AMBIGUOUS_DEPOSIT");
        List<Long> payouts = ids("payouts");
        List<Long> lines = ids("bank_lines");
        link(id, payouts.get(0), lines.get(1));
        assertThat(status(id)).isEqualTo("RESOLVED");
        assertThat(openTypes()).as("the other two are no longer ambiguous").isEmpty();

        importFile("more.csv", PAYOUTS + "po_Later0001,2026-12-14,150.00,USD\n");
        assertThat(jdbc.queryForList("""
                select m.record_id from match_members m join match_groups g on g.id = m.group_id
                where g.rule = 'MANUAL' order by m.record_kind desc""", Long.class)).containsExactly(payouts.get(0), lines.get(1));
        assertThatThrownBy(() -> review.link(id, Leg.SETTLEMENT, List.of(payout(payouts.get(0)), line(lines.get(0))), "Again", "pat"))
                .hasMessageContaining("already linked by hand");
    }

    @Test
    void aTieOfEqualSumsCanBeSettledAsAGroup() {
        importFile("sales.csv", "order_id,sold_at,amount,currency\n" + rows(60, i -> 1000 + i + ",2026-12-03,4.50,USD"));
        importFile("charges.csv", "entry_id,type,created_at,gross,currency\n" + rows(60, i -> "ch_" + i + ",charge,2026-12-03,4.50,USD"));
        long tie = openDiscrepancy("AMBIGUOUS_CHARGE");
        ReviewQueries.Detail detail = queries.detail(tie).orElseThrow();
        assertThat(detail.canSettleAsGroup()).isTrue();
        assertThat(detail.toLinkExpected()).hasSize(60);
        assertThat(detail.toLinkActual()).hasSize(60);
        assertThatThrownBy(() -> review.settleAsGroup(tie, "another state", "Cafe", "pat")).isInstanceOf(ReviewException.class);

        review.settleAsGroup(tie, detail.item().fingerprint(), "Coffee at one price", "pat");
        runJobs();
        assertThat(openTypes()).doesNotContain("AMBIGUOUS_CHARGE");
        importFile("more.csv", "order_id,sold_at,amount,currency\n2001,2026-12-03,4.50,USD\n");
        assertThat(jdbc.queryForObject("select reason from match_groups where leg = 'SALES' and state = 'MATCHED'", String.class))
                .contains("Settled as a group by pat", "Which record belongs to which is not known");
    }

    @Test
    void aTieWithSomethingMissingCannotBeSettledAsAGroup() {
        importFile("sales.csv", "order_id,sold_at,amount,currency\n" + rows(3, i -> 1000 + i + ",2026-12-03,4.50,USD"));
        importFile("charges.csv", "entry_id,type,created_at,gross,currency\n" + rows(2, i -> "ch_" + i + ",charge,2026-12-03,4.50,USD"));
        long tie = openDiscrepancy("AMBIGUOUS_CHARGE");
        ReviewQueries.Detail detail = queries.detail(tie).orElseThrow();
        assertThat(detail.canSettleAsGroup()).isFalse();
        assertThatThrownBy(() -> review.settleAsGroup(tie, detail.item().fingerprint(), "Close enough", "pat"))
                .isInstanceOf(ReviewException.class).hasMessageContaining("same amount");
    }

    private static String rows(int count, IntFunction<String> row) {
        return IntStream.range(0, count).mapToObj(row).collect(Collectors.joining("\n", "", "\n"));
    }

    @Test
    void anUndoneMatchIsNotMadeAgain() {
        importFile("payouts.csv", PAYOUTS + "po_7Hq2LmXc91,2026-12-01,150.00,USD\npo_StillOnItsWay1,2026-12-18,80.00,USD\n");
        importFile("bank.csv", BANK + "2026-12-03,EXAMPLEPAY TRANSFER,150.00,USD,b1\n2026-12-20,RENT,-1.00,USD,b2\n");
        assertThat(openTypes()).isEmpty();
        long group = jdbc.queryForObject("select id from match_groups where rule = 'AMOUNT_IN_WINDOW'", Long.class);
        review.breakMatch(group, "Another processor's money", "pat");
        runJobs();
        assertThat(openTypes()).containsExactly("MISSING_DEPOSIT", "UNEXPECTED_DEPOSIT");
        assertThat(jdbc.queryForList("select reason from discrepancies where status = 'OPEN' order by type", String.class)).satisfiesExactly(
                missing -> assertThat(missing).contains("A match with the bank line of 2026-12-03 over 150.00 USD was undone by hand.").doesNotContain("has no line for it"),
                unexpected -> assertThat(unexpected).contains("A match with payout po_7Hq2LmXc91 was undone by hand.").doesNotContain("no open payout"));
        jobs.requestReconciliation();
        runJobs();
        assertThat(openTypes()).containsExactly("MISSING_DEPOSIT", "UNEXPECTED_DEPOSIT");

        link(openDiscrepancy("MISSING_DEPOSIT"), ids("payouts").getFirst(), ids("bank_lines").getFirst());
        assertThat(openTypes()).as("a later link by hand wins over the undone match").isEmpty();
        long manual = jdbc.queryForObject("select id from match_groups where rule = 'MANUAL'", Long.class);
        review.breakMatch(manual, "No, it was not", "pat");
        runJobs();
        assertThat(count("manual_link_records where active")).isZero();
        assertThat(openTypes()).containsExactly("MISSING_DEPOSIT", "UNEXPECTED_DEPOSIT");
    }

    @Test
    void refusesLinksThatCannotBeRight() {
        twins();
        importFile("eur.csv", BANK + "2026-12-03,EXAMPLEPAY,150.00,EUR,b7\n");
        long id = openDiscrepancy("AMBIGUOUS_DEPOSIT");
        long payout = ids("payouts").getFirst();
        long euros = jdbc.queryForObject("select id from bank_lines where currency = 'EUR'", Long.class);
        assertThatThrownBy(() -> review.link(id, Leg.SETTLEMENT, List.of(payout(payout), line(euros)), "x", "pat")).hasMessageContaining("different currencies");
        assertThatThrownBy(() -> review.link(id, Leg.SETTLEMENT, List.of(payout(payout)), "x", "pat")).hasMessageContaining("at least one");
        assertThatThrownBy(() -> review.link(id, Leg.SALES, List.of(payout(payout), line(euros)), "x", "pat")).isInstanceOf(ReviewException.class);
        assertThatThrownBy(() -> review.link(id, Leg.SETTLEMENT, List.of(payout(payout), line(999_999)), "x", "pat")).hasMessageContaining("no longer exists");
        assertThat(count("manual_links") + count("manual_link_records")).isZero();
    }

    @Test
    void aLinkEndsWhenACorrectionPutsItsRecordsInDifferentCurrencies() {
        String sales = "order_id,sold_at,amount,currency\n";
        importFile("sales.csv", sales + "1001,2026-12-01 10:00,42.00,USD\n1002,2026-12-20 10:00,1.00,USD\n");
        importFile("processor.csv", "entry_id,type,created_at,order_id,gross,currency\nch_1,charge,2026-12-01 10:00,typo,42.00,USD\n"
                + "ch_2,charge,2026-12-20 10:00,1002,1.00,USD\n");
        long sale = jdbc.queryForObject("select id from sales where external_id = '1001'", Long.class);
        long charge = jdbc.queryForObject("select id from processor_entries where external_id = 'ch_1'", Long.class);
        review.link(openDiscrepancy("SALE_NOT_CHARGED"), Leg.SALES,
                List.of(new RecordRef(RecordKind.SALE, sale), new RecordRef(RecordKind.ENTRY, charge)), "Typing error", "pat");
        runJobs();
        assertThat(openTypes()).doesNotContain("SALE_NOT_CHARGED", "CHARGE_WITHOUT_SALE");

        importFile("resent.csv", sales + "1001,2026-12-01 10:00,42.00,EUR\n");
        long conflict = openDiscrepancy("CONFLICTING_RECORD");
        assertThat(review.useNewVersion(conflict, "It was in euros", "pat")).as("the link has ended").isTrue();
        runJobs();
        assertThat(count("manual_link_records where active")).isZero();
        assertThat(openTypes()).contains("SALE_NOT_CHARGED", "CHARGE_WITHOUT_SALE").doesNotContain("CONFLICTING_RECORD");
        assertThat(queries.detail(conflict).orElseThrow().events()).extracting(ReviewQueries.Event::action).contains("UNLINKED");
    }

    @Test
    void aLinkEndsWhenACorrectionTurnsItsChargeIntoARefund() {
        String processor = "entry_id,type,created_at,order_id,gross,currency\n";
        importFile("sales.csv", "order_id,sold_at,amount,currency\n1001,2026-12-01 10:00,42.00,USD\n");
        importFile("processor.csv", processor + "ch_1,charge,2026-12-01 10:00,typo,42.00,USD\nch_2,charge,2026-12-20 10:00,1002,1.00,USD\n");
        review.link(openDiscrepancy("SALE_NOT_CHARGED"), Leg.SALES, List.of(new RecordRef(RecordKind.SALE, ids("sales").getFirst()),
                new RecordRef(RecordKind.ENTRY, ids("processor_entries").getFirst())), "Typing error", "pat");
        runJobs();
        importFile("resent.csv", processor + "ch_1,refund,2026-12-01 10:00,typo,-42.00,USD\n");
        review.useNewVersion(openDiscrepancy("CONFLICTING_RECORD"), "The processor corrected it", "pat");
        runJobs();
        assertThat(openTypes()).contains("SALE_NOT_CHARGED", "RETURN_WITHOUT_CHARGE");
    }

    @Test
    void aCorrectionThatStillFitsKeepsTheLink() {
        importFile("payouts.csv", PAYOUTS + "po_7Hq2LmXc91,2026-12-01,150.00,USD\npo_StillOnItsWay1,2026-12-18,80.00,USD\n");
        importFile("bank.csv", BANK + "2026-12-03,EXAMPLEPAY,135.00,USD,b1\n");
        link(openDiscrepancy("UNEXPECTED_DEPOSIT"), ids("payouts").getFirst(), ids("bank_lines").getFirst());
        importFile("resent.csv", PAYOUTS + "po_7Hq2LmXc91,2026-12-01,135.00,USD\n");
        assertThat(review.useNewVersion(openDiscrepancy("CONFLICTING_RECORD"), "Corrected", "pat")).isFalse();
        runJobs();
        assertThat(openTypes()).isEmpty();
        assertThat(count("match_groups where rule = 'MANUAL' and state = 'MATCHED'")).isEqualTo(1);
    }

    @Test
    void aDecisionMadeDuringARunIsNotLost() throws Exception {
        shortDeposit();
        long id = openDiscrepancy("SHORT_DEPOSIT");
        String seen = queries.detail(id).orElseThrow().item().fingerprint();
        CountDownLatch accepted = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        CompletableFuture<Void> person = CompletableFuture.runAsync(() -> transaction.executeWithoutResult(status -> {
            review.accept(id, seen, "Bank fee", "pat");
            accepted.countDown();
            await(commit);
        }));
        await(accepted);
        jdbc.update("""
                insert into bank_lines (external_id, booked_on, description, amount_minor, currency, import_id, line_no)
                select 'late', '2026-12-04', 'EXAMPLEPAY PO_7HQ2LMXC91', 500, 'USD', max(id), 99 from imports""");
        jobs.requestReconciliation();
        CompletableFuture<Void> run = CompletableFuture.runAsync(() -> worker.runNext());
        Thread.sleep(300);
        assertThat(run).as("the run waits for the open decision").isNotDone();
        commit.countDown();
        person.get(10, TimeUnit.SECONDS);
        run.get(10, TimeUnit.SECONDS);
        jdbc.update("update jobs set run_at = now() where status = 'QUEUED'");
        while (worker.runNext()) {
            assertThat(count("jobs")).isPositive();
        }
        assertThat(queries.detail(id).orElseThrow()).satisfies(detail -> {
            assertThat(detail.item().difference().minor()).as("the new line counts").isEqualTo(-1000);
            assertThat(detail.item().status()).as("so the decision is asked for again").isEqualTo("OPEN");
            assertThat(detail.events()).extracting(ReviewQueries.Event::action).contains("ACCEPTED");
        });
        assertThat(december().tiesOut()).isTrue();
    }

    private void shortDeposit() {
        importFile("payouts.csv", PAYOUTS + "po_7Hq2LmXc91,2026-12-01,150.00,USD\n");
        importFile("bank.csv", BANK + "2026-12-03,EXAMPLEPAY PO_7HQ2LMXC91,135.00,USD,b1\n");
    }

    private void twins() {
        importFile("payouts.csv", PAYOUTS + "po_7Hq2LmXc91,2026-12-01,150.00,USD\npo_9Kd4RtYw33,2026-12-01,150.00,USD\n");
        importFile("bank.csv", BANK + "2026-12-03,EXAMPLEPAY,150.00,USD,b1\n2026-12-03,EXAMPLEPAY,150.00,USD,b2\n");
    }

    private long accept(String type, String note) {
        long id = openDiscrepancy(type);
        review.accept(id, queries.detail(id).orElseThrow().item().fingerprint(), note, "pat");
        return id;
    }

    private void link(long discrepancy, long payout, long line) {
        review.link(discrepancy, Leg.SETTLEMENT, List.of(payout(payout), line(line)), "Checked with the bank", "pat");
        runJobs();
    }

    private Statement december() {
        return reports.report(YearMonth.of(2026, 12), "USD").settlement();
    }

    private String status(long id) {
        return jdbc.queryForObject("select status from discrepancies where id = ?", String.class, id);
    }

    private List<Long> ids(String table) {
        return jdbc.queryForList("select id from " + table + " order by id", Long.class);
    }

    private static RecordRef payout(long id) {
        return new RecordRef(RecordKind.PAYOUT, id);
    }

    private static RecordRef line(long id) {
        return new RecordRef(RecordKind.BANK_LINE, id);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }
}
