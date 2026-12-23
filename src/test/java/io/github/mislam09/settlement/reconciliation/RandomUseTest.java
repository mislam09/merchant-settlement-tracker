package io.github.mislam09.settlement.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mislam09.settlement.IntegrationTest;
import io.github.mislam09.settlement.matching.Leg;
import io.github.mislam09.settlement.matching.RecordKind;
import io.github.mislam09.settlement.matching.RecordRef;
import io.github.mislam09.settlement.report.PeriodReport;
import io.github.mislam09.settlement.report.ReportService;
import io.github.mislam09.settlement.review.RemovalJob;
import io.github.mislam09.settlement.review.ReviewException;
import io.github.mislam09.settlement.review.ReviewService;
import java.time.YearMonth;
import java.util.List;
import java.util.Random;
import java.util.stream.LongStream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;

/** Whatever people import, decide and take back, reconciliation finishes and every report ties out. */
class RandomUseTest extends IntegrationTest {

    @Autowired
    private ReviewService review;
    @Autowired
    private RemovalJob removal;
    @Autowired
    private ReportService reports;

    static LongStream seeds() {
        return LongStream.range(0, 12);
    }

    @ParameterizedTest
    @MethodSource("seeds")
    void reconciliationFinishesAndReportsTieOut(long seed) {
        Random random = new Random(seed);
        for (int step = 0; step < 18; step++) {
            if (step < 5 || random.nextInt(3) == 0) {
                importFile("file" + step + ".csv", file(random));
            } else {
                try {
                    decide(random);
                } catch (ReviewException e) {
                    // The choice was not allowed, which is an answer too.
                }
                runJobs();
            }
            for (String currency : List.of("USD", "EUR", "JPY")) {
                PeriodReport report = reports.report(YearMonth.of(2026, 12), currency);
                assertThat(report.sales().tiesOut()).as("sales in %s after step %d", currency, step).isTrue();
                assertThat(report.settlement().tiesOut()).as("settlement in %s after step %d", currency, step).isTrue();
            }
        }
    }

    private void decide(Random random) {
        Long item = any(random, "select id from discrepancies where status = 'OPEN' order by id");
        switch (random.nextInt(8)) {
            case 0 -> {
                if (item != null) {
                    review.accept(item, jdbc.queryForObject("select fingerprint from discrepancies where id = ?", String.class, item), "Known", "sam");
                }
            }
            case 1 -> {
                Long conflict = any(random, "select id from discrepancies where status <> 'RESOLVED' and type = 'CONFLICTING_RECORD' order by id");
                if (conflict != null) {
                    review.useNewVersion(conflict, "Corrected", "sam");
                }
            }
            case 2 -> {
                Long group = any(random, "select g.id from match_groups g join match_members m on m.group_id = g.id group by g.id having count(*) > 1 order by g.id");
                if (group != null) {
                    review.breakMatch(group, "Not the same", "sam");
                }
            }
            case 3 -> {
                Long done = any(random, "select id from imports where status = 'DONE' order by id");
                if (done != null) {
                    removal.request(done, "sam");
                }
            }
            case 4, 5 -> {
                Long tie = any(random, "select id from discrepancies where status = 'OPEN' and type in ('AMBIGUOUS_CHARGE', 'AMBIGUOUS_DEPOSIT') order by id");
                if (tie != null) {
                    review.settleAsGroup(tie, jdbc.queryForObject("select fingerprint from discrepancies where id = ?", String.class, tie), "Same total", "sam");
                }
            }
            default -> {
                boolean sales = random.nextBoolean();
                Long left = any(random, "select id from " + (sales ? "sales" : "payouts") + " order by id");
                Long right = any(random, "select id from " + (sales ? "processor_entries" : "bank_lines") + " order by id");
                if (item != null && left != null && right != null) {
                    review.link(item, sales ? Leg.SALES : Leg.SETTLEMENT, List.of(new RecordRef(sales ? RecordKind.SALE : RecordKind.PAYOUT, left),
                            new RecordRef(sales ? RecordKind.ENTRY : RecordKind.BANK_LINE, right)), "Belongs together", "sam");
                }
            }
        }
    }

    private Long any(Random random, String query) {
        List<Long> all = jdbc.queryForList(query, Long.class);
        return all.isEmpty() ? null : all.get(random.nextInt(all.size()));
    }

    private static String file(Random random) {
        int kind = random.nextInt(4);
        boolean payoutIds = random.nextInt(4) > 0;
        StringBuilder rows = new StringBuilder(switch (kind) {
            case 0 -> "order_id,sold_at,amount,currency,payment_id\n";
            case 1 -> "entry_id,type,created_at,order_id,charge_id,gross,fee,currency" + (payoutIds ? ",payout_id\n" : "\n");
            case 2 -> "payout_id,initiated_on,amount,currency\n";
            default -> "booked_on,description,amount,currency\n";
        });
        for (int i = 0; i < 7; i++) {
            int id = random.nextInt(9);
            String day = "2026-12-" + (10 + random.nextInt(3) + id);
            String currency = List.of("USD", "USD", "USD", "EUR", "JPY").get(random.nextInt(5));
            int amount = 10 + random.nextInt(4) * 5;
            String payout = "po_Batch00" + random.nextInt(4);
            rows.append(switch (kind) {
                case 0 -> "100" + id + "," + day + "," + amount + "," + currency + "," + (random.nextInt(4) == 0 ? "ch_" + random.nextInt(9) : "");
                case 1 -> {
                    String type = List.of("charge", "charge", "charge", "refund", "chargeback", "fee", "adjustment").get(random.nextInt(7));
                    yield type.charAt(0) + "h_" + id + "," + type + "," + day + "," + (random.nextInt(3) == 0 ? "" : "100" + random.nextInt(9)) + ","
                            + (type.equals("charge") ? "" : "ch_" + random.nextInt(9)) + "," + (type.equals("charge") ? "" : "-") + amount + ","
                            + random.nextInt(2) + "," + currency + (payoutIds ? "," + (random.nextInt(3) == 0 ? "" : payout) : "");
                }
                case 2 -> payout + "," + day + "," + (random.nextInt(8) == 0 ? "-" : "") + amount * 2 + "," + currency;
                default -> day + ",EXAMPLEPAY " + (random.nextInt(3) == 0 ? "" : payout.substring(0, 9 + random.nextInt(3)))
                        + (random.nextInt(4) == 0 ? " po_Batch00" + random.nextInt(4) : "") + "," + amount * 2 + "," + currency;
            }).append('\n');
        }
        return rows.toString();
    }
}
