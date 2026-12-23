package io.github.mislam09.settlement.review;

import io.github.mislam09.settlement.matching.EntryType;
import io.github.mislam09.settlement.matching.Leg;
import io.github.mislam09.settlement.matching.RecordRef;
import io.github.mislam09.settlement.money.Money;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * A record as a person sees it, with the file and line it came from.
 *
 * @param entryType null unless this is a processor entry
 * @param time      in the business zone; null when the source only gave a date
 * @param net       null unless this is a processor entry
 */
public record RecordView(RecordRef ref, EntryType entryType, String label, String externalId, LocalDate date, LocalDateTime time,
                         Money amount, Money net, List<Fact> facts, long importId, String filename, int line) {

    public enum Side {
        /** What is owed. */
        EXPECTED,
        /** What arrived. */
        ACTUAL
    }

    public record Fact(String name, String value) {
    }

    /** What the record stands for on this leg. The customer pays the gross amount of an entry, and the bank receives the net. */
    public Money amountOn(Leg leg) {
        return net != null && leg == Leg.SETTLEMENT ? net : amount;
    }

    /** A processor entry is what the customer paid on one leg and what the bank is owed on the other. */
    Side sideOn(Leg leg) {
        return switch (ref.kind()) {
            case SALE, PAYOUT -> Side.EXPECTED;
            case BANK_LINE -> Side.ACTUAL;
            case ENTRY -> leg == Leg.SALES ? Side.ACTUAL : Side.EXPECTED;
        };
    }

    boolean canLinkOn(Leg leg) {
        return switch (ref.kind()) {
            case SALE -> leg == Leg.SALES;
            case ENTRY -> leg == Leg.SETTLEMENT || entryType == EntryType.CHARGE;
            case PAYOUT, BANK_LINE -> leg == Leg.SETTLEMENT;
        };
    }
}
