package io.github.mislam09.settlement.matching;

import io.github.mislam09.settlement.matching.MatchGroup.Member;
import io.github.mislam09.settlement.money.Money;
import java.time.LocalDate;
import java.util.List;

/**
 * Entries that should reach the bank as one deposit: a payout, or, when the processor gives no payout id,
 * one day's entries. Compared by identity.
 */
final class Batch {

    private final Payout payout;
    private final List<Entry> entries;
    private final String currency;
    private final LocalDate date;
    private final String key;

    private Batch(Payout payout, List<Entry> entries, String currency, LocalDate date, String key) {
        this.payout = payout;
        this.entries = List.copyOf(entries);
        this.currency = currency;
        this.date = date;
        this.key = key;
    }

    /** @param entries the payout's entries in the payout's own currency */
    static Batch ofPayout(Payout payout, List<Entry> entries) {
        LocalDate date = payout.date() != null || entries.isEmpty() ? payout.date() : latestDate(entries);
        return new Batch(payout, entries, payout.currency(), date, "payout:" + payout.id());
    }

    static Batch ofUnpaidDay(List<Entry> entries) {
        String currency = entries.getFirst().currency();
        LocalDate date = entries.getFirst().date();
        return new Batch(null, entries, currency, date, "unpaid:" + currency + ":" + date);
    }

    static Batch ofLinkedEntries(long link, List<Entry> entries) {
        return new Batch(null, entries, entries.getFirst().currency(), latestDate(entries), "link:" + link);
    }

    Payout payout() {
        return payout;
    }

    List<Entry> entries() {
        return entries;
    }

    String currency() {
        return currency;
    }

    /** The day the processor sent the money, or the day of the last entry if no payout report says so. */
    LocalDate date() {
        return date;
    }

    String key() {
        return key;
    }

    /** Whether the processor's files would say in which payout every entry is. */
    boolean payoutKnown() {
        return entries.stream().allMatch(Entry::payoutKnown);
    }

    /** What the processor said it sent, or the entries' sum when it did not say. */
    Money expectedDeposit() {
        return payout != null && payout.amount() != null ? payout.amount() : ledgerAmount();
    }

    /** What the merchant is owed according to the entries. A payout without any entries is taken at its word. */
    Money ledgerAmount() {
        return entries.isEmpty() && payout.amount() != null ? payout.amount()
                : Results.sum(entries.stream().map(Entry::net).toList(), currency);
    }

    List<RecordRef> refs() {
        return payout != null ? List.of(payout.ref()) : entries.stream().map(Entry::ref).toList();
    }

    List<Member> members() {
        return payout != null ? List.of(new Member(payout.ref(), ledgerAmount()))
                : entries.stream().map(entry -> new Member(entry.ref(), entry.net())).toList();
    }

    LocalDate lastDate() {
        return entries.stream().map(Entry::date).filter(entryDate -> entryDate.isAfter(date))
                .max(LocalDate::compareTo).orElse(date);
    }

    String describe() {
        return payout != null ? "payout " + payout.payoutId()
                : "the " + Results.plural(entries.size(), "entry") + " of " + date + " without a payout id";
    }

    private static LocalDate latestDate(List<Entry> entries) {
        return Results.latest(entries.stream().map(Entry::date).toList());
    }
}
