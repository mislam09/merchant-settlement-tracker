package io.github.mislam09.settlement.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mislam09.settlement.IntegrationTest;
import io.github.mislam09.settlement.report.PeriodReport;
import io.github.mislam09.settlement.report.ReportService;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Weeks in which nothing went wrong, from a processor whose entries do not say which payout they are in. */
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
        importFile("again.csv", HEADER + ",payout_id\n" + entry(0) + ",po_Batch100\n" + entry(1) + ",\n" + entry(13) + ",po_Batch113\n");
        assertThat(count("processor_entries where not in_scope")).isZero();
        assertThat(openTypes()).as("a blank payout id now means that it was not paid out").contains("NOT_PAID_OUT");
    }

    @Test
    void onlyTheBankCanShowThatNothingWasPaidOut() {
        List<LocalDate> days = businessDays("2026-10-05", 45);
        importFile("processor.csv", HEADER + "\n" + rows(days, i -> entryOn(days.get(i), i)));
        assertThat(openTypes()).as("without a bank statement").isEmpty();
        List<LocalDate> december = days.stream().filter(day -> day.getMonthValue() == 12).toList();
        String header = "booked_on,description,amount,currency\n";
        importFile("december.csv", header + rows(december, i -> depositFor(december.get(i), days.indexOf(december.get(i)))));
        assertThat(openTypes()).as("with a statement for December only").isEmpty();
        assertThat(count("match_groups where state = 'WAITING' and reason like '%does not say%'")).isPositive();

        importFile("all.csv", header + rows(days, i -> i == 7 ? "" : depositFor(days.get(i), i)));
        assertThat(jdbc.queryForList("select occurred_on::text || ' ' || expected_minor from discrepancies where status = 'OPEN'", String.class))
                .as("the one deposit that the full statement does not have").containsExactly("2026-10-14 10400");
    }

    @Test
    void aPayoutReportSpeaksOnlyForTheDaysThatItCovers() {
        List<LocalDate> days = businessDays("2026-10-05", 45);
        importFile("processor.csv", HEADER + "\n" + rows(days, i -> entryOn(days.get(i), i)));
        importFile("bank.csv", "booked_on,description,amount,currency\n" + rows(days, i -> depositFor(days.get(i), i)));
        assertThat(count("match_groups where leg = 'SETTLEMENT' and state = 'MATCHED'")).isEqualTo(45);
        PeriodReport october = reports.report(YearMonth.of(2026, 10), "USD");

        for (LocalDate from : List.of(LocalDate.parse("2026-12-04"), LocalDate.parse("2026-11-17"))) {
            List<LocalDate> reported = days.stream().filter(day -> !day.isBefore(from)).toList();
            importFile("payouts.csv", "payout_id,initiated_on,amount,currency\n"
                    + rows(reported, i -> "po_Batch" + reported.get(i) + "," + reported.get(i) + "," + (97 + days.indexOf(reported.get(i))) + ".00,USD\n"));
            assertThat(openTypes()).as("payouts from " + from).isEmpty();
            assertThat(count("match_groups where leg = 'SETTLEMENT' and state = 'MATCHED'")).isEqualTo(45);
            assertThat(count("processor_entries where not in_scope")).isEqualTo(reported.size());
            assertThat(reports.report(YearMonth.of(2026, 10), "USD").settlement()).isEqualTo(october.settlement());
            assertThat(reports.report(YearMonth.of(2026, 12), "USD").settlement().closing().minor()).isZero();
        }
    }

    private static List<LocalDate> businessDays(String first, int count) {
        return LocalDate.parse(first).datesUntil(LocalDate.parse("2027-12-31")).filter(day -> day.getDayOfWeek().getValue() <= 5).limit(count).toList();
    }

    private static String rows(List<LocalDate> days, IntFunction<String> row) {
        return IntStream.range(0, days.size()).mapToObj(row).collect(Collectors.joining());
    }

    private static String entryOn(LocalDate day, int i) {
        return "ch_" + i + ",charge," + day + ",," + (100 + i) + ".00,3.00,USD\n";
    }

    private static String depositFor(LocalDate day, int i) {
        LocalDate next = day.plusDays(day.getDayOfWeek().getValue() == 5 ? 3 : 1);
        return next + ",EXAMPLEPAY," + (97 + i) + ".00,USD\n";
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
