package io.github.mislam09.settlement.matching;

import java.util.List;
import java.util.Set;

/** @param outOfScope sales the processor never sees and bank lines that are not from the processor */
public record Outcome(List<MatchGroup> groups, List<Discrepancy> discrepancies, Set<RecordRef> outOfScope) {
}
