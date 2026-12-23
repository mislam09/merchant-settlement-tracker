package io.github.mislam09.settlement.matching;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Random ledgers with many near-misses: shared amounts, missing and cut-off references, lines that name several
 * payouts, two currencies.
 */
final class RandomLedger {

    private static final LocalDate START = LocalDate.parse("2026-11-20");

    private RandomLedger() {
    }

    static Ledger of(long seed) {
        Random random = new Random(seed);
        LedgerBuilder ledger = new LedgerBuilder();
        if (random.nextBoolean()) {
            ledger.descriptors("EXAMPLEPAY");
        }
        List<Sale> sales = new ArrayList<>();
        for (int i = 0; i < random.nextInt(12); i++) {
            sales.add(ledger.in(currency(random)).sale("o" + i, time(random), amount(random),
                    random.nextInt(6) == 0 ? "cash" : null, random.nextInt(5) == 0 ? "ch_" + random.nextInt(12) : null));
        }
        List<Payout> payouts = new ArrayList<>();
        for (int i = 0; i < random.nextInt(9); i++) {
            boolean reported = random.nextInt(4) > 0;
            String id = "po_" + List.of("SAME01", "KEY" + i, "KEY" + i, "7").get(random.nextInt(4)) + "%05d".formatted(random.nextInt(3) * 1000 + i);
            ledger.in(currency(random));
            boolean onlyNamed = random.nextInt(10) == 0;
            if (!reported && !onlyNamed) {
                ledger.charge("ch_p" + i, "o" + random.nextInt(14), time(random), amount(random), "0", id);
            }
            payouts.add(ledger.payout(id, date(random), reported ? signedAmount(random) : null, null));
        }
        boolean payoutIds = random.nextInt(5) > 0;
        if (!payoutIds) {
            ledger.withoutPayoutIds();
        }
        for (int i = 0; i < random.nextInt(16); i++) {
            ledger.in(currency(random));
            String payoutRef = !payoutIds || payouts.isEmpty() || random.nextInt(3) == 0 ? null : payouts.get(random.nextInt(payouts.size())).payoutId();
            String orderRef = random.nextInt(3) == 0 ? null : "O" + random.nextInt(14);
            ledger.charge("ch_" + i, orderRef, time(random), amount(random), String.valueOf(random.nextInt(2)), payoutRef);
            if (random.nextInt(3) == 0) {
                EntryType type = List.of(EntryType.REFUND, EntryType.CHARGEBACK, EntryType.CHARGEBACK_REVERSAL).get(random.nextInt(3));
                String sign = type == EntryType.CHARGEBACK_REVERSAL ? "" : "-";
                ledger.entry("rt_" + i, type, null, "ch_" + random.nextInt(16), time(random), sign + amount(random), "0", payoutRef);
            }
        }
        List<BankLine> lines = new ArrayList<>();
        for (int i = 0; i < random.nextInt(9); i++) {
            String reference = payouts.isEmpty() || random.nextInt(3) == 0 ? null : payouts.get(random.nextInt(payouts.size())).payoutId();
            if (reference != null && random.nextBoolean()) {
                reference = reference.substring(0, reference.length() - 3);
            }
            String description = random.nextInt(5) == 0 ? "UNRELATED" : "EXAMPLEPAY";
            if (!payouts.isEmpty() && random.nextInt(4) == 0) {
                description += " " + payouts.get(random.nextInt(payouts.size())).payoutId() + " " + payouts.get(random.nextInt(payouts.size())).payoutId();
            }
            if (!payouts.isEmpty() && random.nextInt(4) == 0) {
                description += " " + payouts.get(random.nextInt(payouts.size())).payoutId().substring(3);
            }
            lines.add(ledger.in(currency(random)).bank(date(random), signedAmount(random), description, reference));
        }
        if (random.nextInt(3) == 0) {
            // Two files of one source with a gap between them, in which something may lie.
            RecordKind kind = RecordKind.values()[random.nextInt(4)];
            ledger.in("USD").covered(kind, START.toString(), START.plusDays(random.nextInt(4)).toString());
            ledger.covered(kind, START.plusDays(11).toString(), START.plusDays(14).toString());
        }
        linkSomething(random, ledger, sales, payouts, lines);
        return ledger.build();
    }

    private static void linkSomething(Random random, LedgerBuilder ledger, List<Sale> sales, List<Payout> payouts, List<BankLine> lines) {
        if (payouts.isEmpty() || lines.isEmpty()) {
            return;
        }
        Payout payout = payouts.getFirst();
        BankLine line = lines.getFirst();
        if (random.nextInt(3) == 0 && payout.currency().equals(line.amount().currency())) {
            ledger.link(Leg.SETTLEMENT, payout.ref(), line.ref());
        } else if (random.nextInt(3) == 0) {
            ledger.separate(payout.ref(), line.ref());
        }
    }

    private static String currency(Random random) {
        return random.nextInt(5) == 0 ? "JPY" : "USD";
    }

    private static String amount(Random random) {
        return String.valueOf((1 + random.nextInt(6)) * 10);
    }

    private static String signedAmount(Random random) {
        return (random.nextInt(8) == 0 ? "-" : "") + amount(random);
    }

    private static String date(Random random) {
        return START.plusDays(random.nextInt(14)).toString();
    }

    private static String time(Random random) {
        return date(random) + (random.nextInt(6) == 0 ? "" : "T10:%02d".formatted(random.nextInt(60)));
    }
}
