package io.github.mislam09.settlement.matching;

import java.util.List;

/** Records a person has said belong together. It outranks every automatic rule. */
public record ManualLink(long id, Leg leg, List<RecordRef> records, String by) {
}
