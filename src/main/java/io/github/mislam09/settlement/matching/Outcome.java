package io.github.mislam09.settlement.matching;

import java.util.List;
import java.util.Set;

/**
 * @param outOfScope sales the processor never sees, bank lines that are not from the processor, and entries that take
 *                   no part in the settlement leg because only the payout report says what was paid out
 */
public record Outcome(List<MatchGroup> groups, List<Discrepancy> discrepancies, Set<RecordRef> outOfScope) {
}
