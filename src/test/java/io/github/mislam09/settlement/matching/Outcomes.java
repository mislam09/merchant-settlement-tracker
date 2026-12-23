package io.github.mislam09.settlement.matching;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mislam09.settlement.matching.MatchGroup.State;
import io.github.mislam09.settlement.money.Money;
import java.util.List;

/** Questions the tests ask about an outcome. */
final class Outcomes {

    private Outcomes() {
    }

    static Outcome onLeg(Outcome outcome, Leg leg) {
        return new Outcome(outcome.groups().stream().filter(g -> g.leg() == leg).toList(),
                outcome.discrepancies().stream().filter(d -> d.leg() == leg).toList(), outcome.outOfScope());
    }

    static List<DiscrepancyType> types(Outcome outcome) {
        return outcome.discrepancies().stream().map(Discrepancy::type).sorted().toList();
    }

    static Discrepancy only(Outcome outcome, DiscrepancyType type) {
        assertThat(types(outcome)).containsExactly(type);
        return outcome.discrepancies().getFirst();
    }

    static MatchGroup groupOf(Outcome outcome, RecordRef ref, Leg leg) {
        List<MatchGroup> groups = outcome.groups().stream().filter(g -> g.leg() == leg)
                .filter(g -> g.members().stream().anyMatch(m -> m.ref().equals(ref))).toList();
        assertThat(groups).as("groups holding " + ref).hasSize(1);
        return groups.getFirst();
    }

    static void assertMatched(Outcome outcome, MatchRule rule, RecordRef... refs) {
        Leg leg = refs[0].kind() == RecordKind.SALE ? Leg.SALES : Leg.SETTLEMENT;
        MatchGroup group = groupOf(outcome, refs[0], leg);
        assertThat(group.members()).extracting(MatchGroup.Member::ref).contains(refs);
        assertThat(group.rule()).isEqualTo(rule);
        assertThat(group.state()).isEqualTo(State.MATCHED);
        assertThat(group.balance().minor()).isZero();
        assertThat(group.reason()).isNotBlank();
    }

    static Money usd(String amount) {
        return LedgerBuilder.money(amount, "USD");
    }
}
