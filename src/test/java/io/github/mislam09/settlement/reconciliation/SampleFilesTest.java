package io.github.mislam09.settlement.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mislam09.settlement.IntegrationTest;
import io.github.mislam09.settlement.matching.DiscrepancyType;
import io.github.mislam09.settlement.report.PeriodReport;
import io.github.mislam09.settlement.report.PeriodReport.Statement;
import io.github.mislam09.settlement.report.ReportService;
import io.github.mislam09.settlement.report.ReportService.PeriodSummary;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** The published sample files, from upload to report. */
class SampleFilesTest extends IntegrationTest {

    private static final String RESENT = "2026-12/synthetic-sales-resent.csv";

    @Autowired
    private ReportService reports;

    @Test
    void showEveryKindOfDiscrepancy() throws IOException {
        importAll(monthly());
        importSample(RESENT);
        assertThat(openTypes()).containsOnly(Arrays.stream(DiscrepancyType.values()).map(Enum::name).toArray(String[]::new));
    }

    @Test
    void tieOutInEveryMonthAndCurrencyAndCarryOver() throws IOException {
        importAll(monthly());
        List<PeriodSummary> periods = reports.periods();
        assertThat(periods).extracting(PeriodSummary::currency).contains("USD", "EUR", "JPY", "KWD");
        for (PeriodSummary period : periods) {
            PeriodReport report = reports.report(period.month(), period.currency());
            PeriodReport next = reports.report(period.month().plusMonths(1), period.currency());
            for (Statement statement : List.of(report.settlement(), report.sales())) {
                assertThat(statement.outOfBalance().minor()).as("%s %s", period.month(), period.currency()).isZero();
                assertThat(statement.activity().stream().mapToLong(line -> line.amount().minor()).sum() + statement.opening().minor())
                        .isEqualTo(statement.closing().minor());
                assertThat(statement.explained().stream().mapToLong(line -> line.amount().minor()).sum()).isEqualTo(statement.closing().minor());
            }
            assertThat(next.settlement().opening()).isEqualTo(report.settlement().closing());
            assertThat(next.sales().opening()).isEqualTo(report.sales().closing());
        }
        assertThat(reports.report(YearMonth.of(2026, 11), "USD").settlement().closing().minor()).as("not trivially zero").isNotZero();
    }

    @Test
    void giveTheSameResultInAnyOrder() throws IOException {
        List<String> files = monthly();
        importAll(files);
        List<Map<String, Object>> expected = outcome();
        for (int seed = 1; seed <= 3; seed++) {
            emptyTheDatabase();
            Collections.shuffle(files, new Random(seed));
            importAll(files);
            assertThat(outcome()).as("order %s", files).isEqualTo(expected);
        }
    }

    @Test
    void aRerunChangesNothing() throws IOException {
        importAll(monthly());
        List<Map<String, Object>> before = jdbc.queryForList("select * from discrepancies order by id");
        List<Map<String, Object>> groups = jdbc.queryForList("select * from match_groups order by id");
        jobs.requestReconciliation();
        runJobs();
        assertThat(jdbc.queryForList("select * from discrepancies order by id")).isEqualTo(before);
        assertThat(jdbc.queryForList("select * from match_groups order by id")).isEqualTo(groups);
        assertThat(jdbc.queryForObject("select groups_changed from reconciliation_runs order by id desc limit 1", Integer.class)).isZero();
    }

    private void importAll(List<String> files) throws IOException {
        for (String file : files) {
            importSample(file);
        }
    }

    private static List<String> monthly() throws IOException {
        try (Stream<Path> files = Files.walk(SAMPLES)) {
            return new ArrayList<>(files.map(file -> SAMPLES.relativize(file).toString()).filter(file -> file.endsWith(".csv"))
                    .filter(file -> !file.equals(RESENT)).sorted().toList());
        }
    }

    /** What was found, without the database ids and without findings that later files settled. */
    private List<Map<String, Object>> outcome() {
        return jdbc.queryForList("""
                select 'discrepancy' as what, type, reason, expected_minor, actual_minor, occurred_on::text
                from discrepancies where status <> 'RESOLVED'
                union all
                select 'match ' || state, rule, reason, sum(amount_minor) filter (where amount_minor > 0),
                    sum(amount_minor) filter (where amount_minor < 0), latest_on::text
                from match_groups g join match_members on group_id = g.id group by g.id
                order by 1, 2, 3, 4, 5, 6""");
    }
}
