package io.github.mislam09.settlement.matching;

import java.util.List;

/**
 * Records a person has said belong together. It outranks every automatic rule.
 *
 * @param asGroup the records settle each other together, and which one belongs to which is not known
 */
public record ManualLink(long id, Leg leg, List<RecordRef> records, String by, boolean asGroup) {

    String reason() {
        return asGroup ? "Settled as a group by " + by + ". Which record belongs to which is not known."
                : "Linked by " + by + ".";
    }
}
