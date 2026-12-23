package io.github.mislam09.settlement.matching;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.LongConsumer;
import org.junit.jupiter.api.Test;

/**
 * Ten weeks in which every charge is paid out and every payout arrives on time, seen through exports that leave things
 * out: no payout ids, payout ids that were still blank, no payout report or one for a part of the time, a bank statement
 * for the last days only. The seed in the message reproduces a failure.
 */
class FaultlessLedgerTest {

    private static final int LEDGERS = 4_000;
    private static final LocalDate START = LocalDate.parse("2026-10-05");
    private static final LocalDate NOVEMBER = LocalDate.parse("2026-11-01");
    private static final LocalDate DECEMBER = LocalDate.parse("2026-12-01");
    private static final LocalDate END = LocalDate.parse("2026-12-11");

    private enum Report { NONE, ALL, FROM_SOME_DAY, UNTIL_SOME_DAY }

    private enum Exports { ONE, MONTHLY, MONTHLY_WITH_OVERLAP }

    private record Charge(String id, LocalDate date, long net) {
    }

    private record Sent(String id, LocalDate date, List<Charge> charges, LocalDate arrival) {

        long amount() {
            return charges.stream().mapToLong(Charge::net).sum();
        }
    }

    private static void forRandomExports(LongConsumer property) {
        for (long seed = 1; seed <= LEDGERS; seed++) {
            try {
                property.accept(seed);
            } catch (AssertionError | RuntimeException e) {
                throw new AssertionError("Fails for the exports with seed " + seed, e);
            }
        }
    }

    @Test
    void nothingIsReportedAndNoMoneyIsCountedTwice() {
        forRandomExports(seed -> {
            Business business = new Business(new Random(seed));
            Outcome outcome = Outcomes.onLeg(business.export(null).reconcile(), Leg.SETTLEMENT);
            assertThat(outcome.discrepancies()).filteredOn(d -> !d.reason().contains("It may have arrived before")).isEmpty();
            if (business.wholeStatement) {
                long left = outcome.groups().stream().mapToLong(group -> group.balance().minor()).sum();
                assertThat(left).isLessThanOrEqualTo(business.owedAtTheEnd());
                if (business.exports != Exports.MONTHLY) {
                    assertThat(left).as("what is left out is not paid out yet").isGreaterThanOrEqualTo(business.owedAtTheEnd() - business.notSent());
                }
            }
        });
    }

    @Test
    void aDepositThatNeverComesIsReported() {
        forRandomExports(seed -> {
            Random random = new Random(seed);
            Business business = new Business(random);
            // At the edges of a payout report nobody can tell entries without ids that it speaks for from those it does not.
            boolean edges = business.report == Report.FROM_SOME_DAY || business.report == Report.UNTIL_SOME_DAY;
            Sent lost = business.payouts.get(random.nextInt(business.payouts.size() * 3 / 4));
            if (business.wholeStatement && !edges && business.hasTraceOf(lost)) {
                assertThat(Outcomes.types(Outcomes.onLeg(business.export(lost).reconcile(), Leg.SETTLEMENT))).as(lost.toString())
                        .containsAnyOf(DiscrepancyType.MISSING_DEPOSIT, DiscrepancyType.NOT_PAID_OUT);
            }
        });
    }

    private static final class Business {

        private final LedgerBuilder ledger = new LedgerBuilder();
        private final BusinessCalendar calendar = ledger.rules().calendar();
        private final boolean payoutIds;
        private final Report report;
        private final Exports exports;
        private final boolean wholeStatement;
        private final int referenceLength;
        private final LocalDate reportedFrom;
        private final LocalDate reportedUntil;
        private final List<Charge> charges = new ArrayList<>();
        private final List<Sent> payouts = new ArrayList<>();
        private int paid;

        Business(Random random) {
            payoutIds = random.nextInt(3) > 0;
            report = Report.values()[random.nextInt(4)];
            exports = Exports.values()[random.nextInt(3)];
            wholeStatement = random.nextInt(3) > 0;
            referenceLength = List.of(0, 11, 15).get(random.nextInt(3));
            reportedFrom = report == Report.FROM_SOME_DAY ? START.plusDays(random.nextInt(60)) : START;
            reportedUntil = report == Report.UNTIL_SOME_DAY ? START.plusDays(random.nextInt(60)) : END;
            // Where neither ids nor a report tell of the payouts, the tracker expects one deposit for each day.
            boolean oneDayEach = !payoutIds && report != Report.ALL;
            boolean weekly = !oneDayEach && random.nextInt(3) == 0;
            // Without a report, a payout counts as sent on the day of its last entry.
            int lag = random.nextInt(report == Report.ALL ? 3 : 2);
            sell(random, !oneDayEach && random.nextBoolean());
            payOut(random, weekly, lag);
        }

        private void sell(Random random, boolean onWeekends) {
            for (LocalDate day = START; !day.isAfter(END); day = day.plusDays(1)) {
                for (int i = random.nextInt(3); i >= 0 && (onWeekends || calendar.isBusinessDay(day)); i--) {
                    charges.add(new Charge("ch_" + charges.size(), day, 1_000 + random.nextInt(5_000_000)));
                }
            }
        }

        private void payOut(Random random, boolean weekly, int lag) {
            for (LocalDate day = START; !day.isAfter(END); day = day.plusDays(1)) {
                int before = paid;
                while (paid < charges.size() && (weekly ? day.getDayOfWeek() == DayOfWeek.FRIDAY : calendar.isBusinessDay(day))
                        && !calendar.plus(charges.get(paid).date(), weekly ? 0 : lag).isAfter(day)) {
                    paid++;
                }
                if (paid > before) {
                    payouts.add(new Sent("po_%06dX%05d".formatted(random.nextInt(1_000_000), payouts.size()), day,
                            List.copyOf(charges.subList(before, paid)), calendar.plus(day, 1 + random.nextInt(2))));
                }
            }
        }

        long owedAtTheEnd() {
            return charges.stream().mapToLong(Charge::net).sum()
                    - payouts.stream().filter(payout -> !payout.arrival().isAfter(END)).mapToLong(Sent::amount).sum();
        }

        long notSent() {
            return charges.subList(paid, charges.size()).stream().mapToLong(Charge::net).sum();
        }

        /** Without a payout report, a payout is unknown while all its entries were exported before it was sent. */
        boolean hasTraceOf(Sent payout) {
            return !payoutIds || report != Report.NONE || !namedIn(payout).isEmpty();
        }

        /** The entries of the payout that some file lists with its id, because the payout was sent before the file ends. */
        private List<Charge> namedIn(Sent payout) {
            return payout.charges().stream().filter(charge -> payoutIds && files().stream()
                    .anyMatch(file -> file.contains(charge.date()) && !payout.date().isAfter(file.last()))).toList();
        }

        /** @param lost a payout that never reaches the bank, or null */
        LedgerBuilder export(Sent lost) {
            files().forEach(file -> cover(RecordKind.ENTRY, file));
            LocalDate statementStart = wholeStatement ? START : DECEMBER;
            cover(RecordKind.BANK_LINE, new DateRange(statementStart, END));
            if (!payoutIds) {
                ledger.withoutPayoutIds();
            }
            for (Sent payout : payouts) {
                List<Charge> named = namedIn(payout);
                payout.charges().forEach(charge -> export(charge, named.contains(charge) ? payout.id() : null));
                boolean reported = report != Report.NONE && !payout.date().isBefore(reportedFrom) && !payout.date().isAfter(reportedUntil);
                if (reported || !named.isEmpty()) {
                    ledger.payout(payout.id(), payout.date().toString(), reported ? decimal(payout.amount()) : null, null);
                }
                if (payout != lost && !payout.arrival().isAfter(END) && !payout.arrival().isBefore(statementStart)) {
                    ledger.bank(payout.arrival().toString(), decimal(payout.amount()), "EXAMPLEPAY " + payout.id().substring(0, referenceLength), null);
                }
            }
            charges.subList(paid, charges.size()).forEach(charge -> export(charge, null));
            return ledger;
        }

        private List<DateRange> files() {
            int overlap = exports == Exports.MONTHLY_WITH_OVERLAP ? 14 : 0;
            return exports == Exports.ONE ? List.of(new DateRange(START, END)) : List.of(new DateRange(START, NOVEMBER.minusDays(1)),
                    new DateRange(NOVEMBER.minusDays(overlap), DECEMBER.minusDays(1)), new DateRange(DECEMBER.minusDays(overlap), END));
        }

        private void cover(RecordKind kind, DateRange dates) {
            ledger.covered(kind, dates.first().toString(), dates.last().toString());
        }

        private void export(Charge charge, String payoutId) {
            ledger.charge(charge.id(), null, charge.date().toString(), decimal(charge.net()), "0", payoutId);
        }

        private static String decimal(long minor) {
            return BigDecimal.valueOf(minor, 2).toPlainString();
        }
    }
}
