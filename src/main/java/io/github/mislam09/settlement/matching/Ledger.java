package io.github.mislam09.settlement.matching;

import java.util.List;
import java.util.Set;

/** Everything the reconciler looks at. The same ledger always gives the same outcome. */
public record Ledger(List<Sale> sales, List<Entry> entries, List<Payout> payouts, List<BankLine> bankLines,
                     List<ManualLink> links, Set<Separation> separations, List<RecordConflict> conflicts,
                     Coverage coverage, Rules rules) {
}
