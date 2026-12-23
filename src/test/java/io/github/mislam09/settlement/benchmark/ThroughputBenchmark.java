package io.github.mislam09.settlement.benchmark;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mislam09.settlement.IntegrationTest;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Measures import and reconciliation of one year of synthetic card sales. Prints the median and the extremes of several
 * rounds, each on an empty database, after one round that is not counted.
 */
@Tag("benchmark")
class ThroughputBenchmark extends IntegrationTest {

    private static final int SALES = Integer.getInteger("benchmark.sales", 50_000);
    private static final int ROUNDS = Integer.getInteger("benchmark.rounds", 5);
    private static final LocalDate START = LocalDate.of(2026, 1, 1);
    private static final int DAYS = 365;

    private record Step(int rows, List<Double> seconds) {
    }

    private final Map<String, Step> steps = new LinkedHashMap<>();

    @Test
    void importAndReconcileOneYear() {
        Map<String, String> files = year();
        for (int round = 0; round <= ROUNDS; round++) {
            emptyTheDatabase();
            boolean counted = round > 0;
            files.forEach((name, content) -> time("Import " + name, rows(content), counted, () -> importOnly(name + ".csv", content)));
            int records = files.values().stream().mapToInt(ThroughputBenchmark::rows).sum();
            time("Reconcile everything", records, counted, this::runJobs);
            time("Reconcile again, nothing new", records, counted, () -> {
                jobs.requestReconciliation();
                runJobs();
            });
            time("Import sales again, one row new", rows(files.get("sales")) + 1, counted,
                    () -> importOnly("overlap.csv", files.get("sales") + "S-new,2026-12-31 12:00:00,10.00,USD,card\n"));
            assertThat(count("sales")).isEqualTo(SALES + 1);
            runJobs();
        }
        System.out.printf(Locale.ROOT, "%n%-34s %9s %9s %9s %9s %12s%n", "Step", "Rows", "Median s", "Min s", "Max s", "Rows/s");
        steps.forEach((name, step) -> {
            double[] sorted = step.seconds().stream().mapToDouble(Double::doubleValue).sorted().toArray();
            double median = sorted[sorted.length / 2];
            System.out.printf(Locale.ROOT, "%-34s %,9d %9.2f %9.2f %9.2f %,12.0f%n", name, step.rows(), median, sorted[0],
                    sorted[sorted.length - 1], step.rows() / median);
        });
        System.out.printf(Locale.ROOT, "%nMatches by rule: %s%nOpen discrepancies: %d%n",
                jdbc.queryForList("select rule || ' ' || count(*) from match_groups group by rule order by rule", String.class), openTypes().size());
    }

    /** Runs the import job alone and leaves the reconciliation that it requests in the queue. */
    private void importOnly(String filename, String content) {
        imports.accept(filename, content.getBytes(StandardCharsets.UTF_8), null, "benchmark");
        while (jdbc.queryForObject("select count(*) from jobs where type = 'IMPORT' and status = 'QUEUED'", Integer.class) > 0) {
            jdbc.update("update jobs set run_at = now() + interval '1 hour' where type = 'RECONCILE' and status = 'QUEUED'");
            assertThat(worker.runNext()).isTrue();
        }
        jdbc.update("update jobs set run_at = now() where type = 'RECONCILE' and status = 'QUEUED'");
    }

    private void time(String name, int rows, boolean counted, Runnable step) {
        long start = System.nanoTime();
        step.run();
        double seconds = (System.nanoTime() - start) / 1e9;
        if (counted) {
            steps.computeIfAbsent(name, key -> new Step(rows, new ArrayList<>())).seconds().add(seconds);
        }
    }

    private static int rows(String content) {
        return (int) content.lines().count() - 1;
    }

    /**
     * Card sales spread over a year, one payout per day and one bank line per payout. Of the bank lines, a third name
     * the payout, a third name a part of it and a third name nothing. One sale in 500 is never charged, one in 500 is
     * charged twice, one in 20 charges has no order number and one in 50 is refunded.
     */
    private static Map<String, String> year() {
        Random random = new Random(20260101);
        StringBuilder sales = new StringBuilder("order_id,sold_at,amount,currency,tender\n");
        StringBuilder entries = new StringBuilder("entry_id,type,created_at,order_id,charge_id,gross,fee,net,currency,payout_id\n");
        StringBuilder payouts = new StringBuilder("payout_id,initiated_on,amount,currency\n");
        StringBuilder bank = new StringBuilder("booked_on,description,amount,currency\n");
        int order = 0;
        for (int day = 0; day < DAYS; day++) {
            LocalDate date = START.plusDays(day);
            String payout = "po_" + Long.toString(Math.abs(random.nextLong()), 36).toUpperCase(Locale.ROOT);
            long net = 0;
            int today = SALES * (day + 1) / DAYS - SALES * day / DAYS;
            for (int i = 0; i < today; i++) {
                order++;
                String time = date + "T%02d:%02d:%02d".formatted(9 + i * 10 / today, random.nextInt(60), random.nextInt(60));
                long amount = 300 + random.nextInt(12_000);
                sales.append("S%06d,%s,%s,USD,card%n".formatted(order, time, decimal(amount)));
                int charges = order % 500 == 0 ? 0 : order % 500 == 250 ? 2 : 1;
                for (int c = 0; c < charges; c++) {
                    long fee = amount * 29 / 1000 + 30;
                    String charge = "ch_%06d%d".formatted(order, c);
                    entries.append("%s,charge,%s,%s,,%s,%s,%s,USD,%s%n".formatted(charge, time, order % 20 == 7 ? "" : "S%06d".formatted(order),
                            decimal(amount), decimal(fee), decimal(amount - fee), payout));
                    net += amount - fee;
                    if (order % 50 == 3) {
                        entries.append("re_%06d,refund,%s,,%s,%s,0.00,%s,USD,%s%n".formatted(order, time, charge, decimal(-amount), decimal(-amount), payout));
                        net -= amount;
                    }
                }
            }
            payouts.append("%s,%s,%s,USD%n".formatted(payout, date, decimal(net)));
            String text = switch (day % 3) {
                case 0 -> payout;
                case 1 -> payout.substring(0, 11);
                default -> "TRANSFER";
            };
            bank.append("%s,EXAMPLEPAY %s,%s,USD%n".formatted(date.plusDays(1), text, decimal(net)));
        }
        Map<String, String> files = new LinkedHashMap<>();
        files.put("sales", sales.toString());
        files.put("processor entries", entries.toString());
        files.put("payouts", payouts.toString());
        files.put("bank", bank.toString());
        return files;
    }

    private static String decimal(long minor) {
        return BigDecimal.valueOf(minor, 2).toPlainString();
    }
}
