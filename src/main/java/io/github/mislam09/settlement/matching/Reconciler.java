package io.github.mislam09.settlement.matching;

import static io.github.mislam09.settlement.matching.Results.discrepancy;

import java.util.Comparator;
import java.util.List;

/**
 * Turns a ledger into groups of records that settle each other and a list of what is left to explain. It
 * has no state and reads no clock, so the same ledger gives the same outcome whenever and wherever it runs.
 */
public final class Reconciler {

    private Reconciler() {
    }

    public static Outcome reconcile(Ledger input) {
        Ledger ledger = inIdOrder(input);
        Results results = new Results();
        new SalesMatcher(ledger, results).run();
        new SettlementMatcher(ledger, results).run();
        ledger.conflicts().forEach(conflict -> results.add(describe(conflict)));
        return results.toOutcome();
    }

    private static Ledger inIdOrder(Ledger ledger) {
        return new Ledger(
                ledger.sales().stream().sorted(Comparator.comparingLong(Sale::id)).toList(),
                ledger.entries().stream().sorted(Comparator.comparingLong(Entry::id)).toList(),
                ledger.payouts().stream().sorted(Comparator.comparingLong(Payout::id)).toList(),
                ledger.bankLines().stream().sorted(Comparator.comparingLong(BankLine::id)).toList(),
                ledger.links().stream().sorted(Comparator.comparingLong(ManualLink::id)).toList(),
                ledger.separations(), ledger.conflicts(), ledger.coverage(), ledger.rules());
    }

    private static Discrepancy describe(RecordConflict conflict) {
        Leg leg = conflict.record().kind() == RecordKind.SALE || conflict.record().kind() == RecordKind.ENTRY
                ? Leg.SALES : Leg.SETTLEMENT;
        String reason = "Line " + conflict.line() + " of " + conflict.filename() + " repeats id " + conflict.externalId()
                + " with different contents: " + conflict.changes() + ". The recorded version is still in use.";
        return discrepancy(DiscrepancyType.CONFLICTING_RECORD, leg, "conflict:" + conflict.id(), reason,
                conflict.recorded(), conflict.incoming(), List.of(conflict.record()), List.of(), List.of(), conflict.date());
    }
}
