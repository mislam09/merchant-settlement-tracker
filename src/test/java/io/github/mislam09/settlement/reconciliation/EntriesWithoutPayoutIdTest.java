package io.github.mislam09.settlement.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mislam09.settlement.IntegrationTest;
import io.github.mislam09.settlement.report.PeriodReport;
import io.github.mislam09.settlement.report.ReportService;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Two weeks in which nothing went wrong, from a processor whose entries do not say which payout they are in. */
class EntriesWithoutPayoutIdTest extends IntegrationTest {

    private static final LocalDate START = LocalDate.parse("2026-12-01");
    private static final String HEADER = "entry_id,type,created_at,order_id,gross,fee,currency";

    @Autowired
    private ReportService reports;

    @Test
    void thePayoutReportSpeaksForThemSoThatNothingIsCountedTwice() {
        importFile("sales.csv", "order_id,sold_at,amount,currency\n" + days(i -> 100 + i + "," + day(i) + "," + (100 + i) + ".00,USD\n"));
        var entries = importFile("processor.csv", HEADER + ",settlement\n" + days(i -> entry(i) + ",po_Batch10" + i + "\n"));
        importFile("payouts.csv", "payout_id,initiated_on,amount,currency\n" + days(i -> "po_Batch10" + i + "," + day(i) + "," + (97 + i) + ".00,USD\n"));
        importFile("bank.csv", "booked_on,description,amount,currency\n"
                + days(i -> day(i).plusDays(1) + ",EXAMPLEPAY PO_BATCH10" + i + "," + (97 + i) + ".00,USD\n"));
        assertThat(openTypes()).isEmpty();
        assertThat(entries.ignoredColumns()).containsExactly("settlement");
        assertThat(entries.withoutPayoutIds()).isTrue();

        PeriodReport report = reports.report(YearMonth.of(2026, 12), "USD");
        assertThat(report.settlement().closing().minor()).isZero();
        assertThat(report.settlement().tiesOut()).isTrue();
        assertThat(report.entriesWithoutPayoutId().count()).isEqualTo(14);
        assertThat(report.entriesWithoutPayoutId().amount().minor()).isEqualTo(144_900);
        assertThat(report.feeRate()).as("the fees are known all the same").isEqualTo("2.82%");
        assertThat(report.sales().closing().minor()).isZero();
    }

    @Test
    void withoutAPayoutReportEachDayStandsForAPayout() {
        importFile("processor.csv", HEADER + "\n" + days(i -> entry(i) + "\n"));
        importFile("bank.csv", "booked_on,description,amount,currency\n" + days(i -> day(i).plusDays(1) + ",EXAMPLEPAY," + (97 + i) + ".00,USD\n"));
        assertThat(count("match_groups where rule = 'AMOUNT_IN_WINDOW' and state = 'MATCHED'")).isEqualTo(14);
    }

    @Test
    void aLaterFileThatDoesGivePayoutIdsBringsTheEntriesBack() {
        importFile("processor.csv", HEADER + "\n" + entry(0) + "\n" + entry(1) + "\n");
        importFile("payouts.csv", "payout_id,initiated_on,amount,currency\npo_Batch100,2026-12-01,97.00,USD\npo_Batch113,2026-12-14,5.00,USD\n");
        assertThat(count("processor_entries where not in_scope")).isEqualTo(2);
        importFile("again.csv", HEADER + ",payout_id\n" + entry(0) + ",po_Batch100\n" + entry(1) + ",\n");
        assertThat(count("processor_entries where not in_scope")).isZero();
        assertThat(openTypes()).as("a blank payout id now means that it was not paid out").contains("NOT_PAID_OUT");
    }

    private static String days(IntFunction<String> row) {
        return IntStream.range(0, 14).mapToObj(row).collect(Collectors.joining());
    }

    private static LocalDate day(int i) {
        return START.plusDays(i);
    }

    private static String entry(int i) {
        return "ch_" + i + ",charge," + day(i) + "," + (100 + i) + "," + (100 + i) + ".00,3.00,USD";
    }
}
