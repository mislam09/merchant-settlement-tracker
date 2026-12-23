package io.github.mislam09.settlement.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mislam09.settlement.IntegrationTest;
import java.time.LocalDate;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** A cafe that sells the same coffee all day, and a processor that says neither the order nor the time. */
class LargeTiesTest extends IntegrationTest {

    private static final LocalDate START = LocalDate.parse("2026-11-02");
    private static final int DAYS = 30;
    private static final int PER_DAY = 60;

    @Test
    void aMonthOfEqualSalesIsOneQuestionPerDay() {
        importFile("sales.csv", "order_id,sold_at,amount,currency\n" + rows(i -> "s" + i + "," + day(i) + ",4.50,USD\n"));
        importFile("processor.csv", "entry_id,type,created_at,gross,fee,net,currency,payout_id\n"
                + rows(i -> "ch_" + i + ",charge," + day(i) + ",4.50,0.10,4.40,USD,po_TheOnlyOne1\n"));
        assertThat(openTypes()).filteredOn("AMBIGUOUS_CHARGE"::equals).hasSize(DAYS);
        assertThat(jdbc.queryForObject("select max(length(natural_key)) from discrepancies", Integer.class)).isLessThan(100);
    }

    /** Otherwise the next run may be planned for empty tables and take minutes. */
    @Test
    void theDatabaseKnowsHowManyMatchesARunHasWritten() {
        importFile("sales.csv", "order_id,sold_at,amount,currency\n" + rows(i -> "s" + i + "," + day(i) + ",4.50,USD\n"));
        assertThat(jdbc.queryForObject("select reltuples from pg_class where oid = 'match_groups'::regclass", Integer.class)).isEqualTo(count("match_groups"));
        assertThat(jdbc.queryForObject("select reltuples from pg_class where oid = 'match_members'::regclass", Integer.class)).isEqualTo(DAYS * PER_DAY);
    }

    /** Within minutes of each other all day long, so there is no gap at which the tie could be divided. */
    @Test
    void aTieOfThousandsOfRecordsCanBeStored() {
        importFile("sales.csv", "order_id,sold_at,amount,currency\n" + rows(i -> "s" + i + "," + START + "T" + clock(i) + ",4.50,USD\n"));
        importFile("processor.csv", "entry_id,type,created_at,gross,currency\n"
                + rows(i -> "ch_" + i + ",charge," + START + "T" + clock(i) + ",4.50,USD\n"));
        assertThat(openTypes()).contains("AMBIGUOUS_CHARGE");
        assertThat(count("discrepancy_records")).isEqualTo(2 * DAYS * PER_DAY);
    }

    private static String rows(IntFunction<String> row) {
        return IntStream.range(0, DAYS * PER_DAY).mapToObj(row).collect(Collectors.joining());
    }

    private static LocalDate day(int i) {
        return START.plusDays(i / PER_DAY);
    }

    private static String clock(int i) {
        int seconds = i * 24 * 3600 / (DAYS * PER_DAY);
        return "%02d:%02d:%02d".formatted(seconds / 3600, seconds / 60 % 60, seconds % 60);
    }
}
