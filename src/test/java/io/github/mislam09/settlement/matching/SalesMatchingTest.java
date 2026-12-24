package io.github.mislam09.settlement.matching;

import static io.github.mislam09.settlement.matching.Outcomes.assertMatched;
import static io.github.mislam09.settlement.matching.Outcomes.groupOf;
import static io.github.mislam09.settlement.matching.Outcomes.only;
import static io.github.mislam09.settlement.matching.Outcomes.types;
import static io.github.mislam09.settlement.matching.Outcomes.usd;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.mislam09.settlement.matching.Discrepancy.Effect;
import io.github.mislam09.settlement.matching.MatchGroup.State;
import java.time.LocalDate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SalesMatchingTest {

    private final LedgerBuilder ledger = new LedgerBuilder();

    /** Both files reach from the first day that the tests use to a settled order on a later day. */
    @BeforeEach
    void coverBothSources() {
        ledger.covered(RecordKind.SALE, "2026-12-01", "2026-12-20");
        ledger.covered(RecordKind.ENTRY, "2026-12-01", "2026-12-20");
        ledger.sale("later", "2026-12-20T12:00", "1.00");
        ledger.charge("ch_later", "later", "2026-12-20T12:00", "1.00", "0", null);
    }

    private Outcome sales() {
        return Outcomes.onLeg(ledger.reconcile(), Leg.SALES);
    }

    @Test
    void matchesByOrderNumberDespitePunctuation() {
        Sale sale = ledger.sale("#1001", "2026-12-01T10:00", "45.00");
        Entry charge = ledger.charge("ch_1", "1001", "2026-12-03T10:00", "45.00", "1.61", null);
        assertMatched(sales(), MatchRule.REFERENCE, sale.ref(), charge.ref());
    }

    @Test
    void doesNotChooseBetweenOrderNumbersThatDifferOnlyInPunctuation() {
        ledger.sale("A-10", "2026-12-01T10:00", "45.00");
        ledger.sale("A1-0", "2026-12-01T18:00", "45.00");
        ledger.charge("ch_1", "a10", "2026-12-01T10:01", "45.00", "0", null);
        assertThat(types(sales())).containsExactly(DiscrepancyType.SALE_NOT_CHARGED,
                DiscrepancyType.SALE_NOT_CHARGED, DiscrepancyType.CHARGE_WITHOUT_SALE);
    }

    @Test
    void doesNotJoinDifferentOrdersWhoseDigitsHappenToBeTheSame() {
        ledger.sale("1-234", "2026-12-01T10:00", "50.00");
        ledger.charge("ch_1", "12-34", "2026-12-01T10:00", "20.00", "0", null);
        assertThat(types(sales())).containsExactly(DiscrepancyType.SALE_NOT_CHARGED, DiscrepancyType.CHARGE_WITHOUT_SALE);
    }

    @Test
    void saysWhatBothSidesCallTheOrderIfTheyDiffer() {
        Sale hash = ledger.sale("#A1001", "2026-12-01T10:00", "45.00");
        Entry partial = ledger.charge("ch_1", "a1001", "2026-12-01T10:00", "40.00", "0", null);
        Sale dashed = ledger.sale("WEB-1002", "2026-12-01T10:00", "46.00");
        Entry exact = ledger.charge("ch_2", "web1002", "2026-12-01T10:00", "46.00", "0", null);
        Outcome outcome = sales();
        assertThat(only(outcome, DiscrepancyType.PARTIAL_PAYMENT).reason()).contains("Charge ch_1 carries order a1001", "#A1001", "5.00 USD");
        assertMatched(outcome, MatchRule.REFERENCE, dashed.ref(), exact.ref());
        assertThat(groupOf(outcome, dashed.ref(), Leg.SALES).reason()).contains("carries order web1002", "WEB-1002", "same amount");
        assertThat(groupOf(outcome, hash.ref(), Leg.SALES)).isEqualTo(groupOf(outcome, partial.ref(), Leg.SALES));
    }

    @Test
    void doesNotSayThatAChargeCarriesAnOrderItDoesNotCarry() {
        Sale sale = ledger.sale("1001", "2026-12-01T10:00", "45.00", "card", "ch_1");
        ledger.charge("ch_1", "basket 77", "2026-12-01T10:00", "45.00", "0", null);
        assertThat(groupOf(sales(), sale.ref(), Leg.SALES).reason()).isEqualTo("The sale names charge ch_1 as its payment.");
    }

    @Test
    void matchesBySalesOwnNoteOfTheCharge() {
        Sale sale = ledger.sale("1001", "2026-12-01T10:00", "45.00", "card", "ch_1");
        Entry charge = ledger.charge("ch_1", null, "2026-12-01T10:00", "45.00", "0", null);
        assertMatched(sales(), MatchRule.REFERENCE, sale.ref(), charge.ref());
    }

    @Test
    void acceptsASaleSplitOverTwoCards() {
        Sale sale = ledger.sale("1001", "2026-12-01T10:00", "100.00");
        Entry first = ledger.charge("ch_1", "1001", "2026-12-01T10:00", "60.00", "0", null);
        Entry second = ledger.charge("ch_2", "1001", "2026-12-01T10:01", "40.00", "0", null);
        assertMatched(sales(), MatchRule.REFERENCE, sale.ref(), first.ref(), second.ref());
    }

    @Test
    void reportsASaleThatWasNeverCharged() {
        Sale sale = ledger.sale("1001", "2026-12-01T10:00", "45.00");
        Discrepancy found = only(sales(), DiscrepancyType.SALE_NOT_CHARGED);
        assertThat(found.expected()).isEqualTo(usd("45.00"));
        assertThat(found.actual()).isNull();
        assertThat(found.expectedRecords()).containsExactly(sale.ref());
        assertThat(found.effects()).extracting(Effect::amount).containsExactly(usd("45.00"));
    }

    @Test
    void waitsWhenTheProcessorFileDoesNotReachTheSaleYet() {
        Sale sale = ledger.sale("1002", "2026-12-20T18:00", "45.00");
        Outcome outcome = sales();
        assertThat(outcome.discrepancies()).isEmpty();
        assertThat(groupOf(outcome, sale.ref(), Leg.SALES).state()).isEqualTo(State.WAITING);
    }

    @Test
    void leavesOutCashSales() {
        Sale cash = ledger.sale("1001", "2026-12-01T10:00", "45.00", "Cash", null);
        Outcome outcome = sales();
        assertThat(outcome.discrepancies()).isEmpty();
        assertThat(outcome.outOfScope()).containsExactly(cash.ref());
    }

    @Test
    void reportsAPartialPayment() {
        ledger.sale("1001", "2026-12-01T10:00", "45.00");
        ledger.charge("ch_1", "1001", "2026-12-01T10:00", "40.00", "0", null);
        Discrepancy found = only(sales(), DiscrepancyType.PARTIAL_PAYMENT);
        assertThat(found.expected()).isEqualTo(usd("45.00"));
        assertThat(found.actual()).isEqualTo(usd("40.00"));
        assertThat(found.effects()).extracting(Effect::amount).containsExactly(usd("5.00"));
    }

    @Test
    void tellsADuplicateChargeFromAnOvercharge() {
        ledger.sale("1001", "2026-12-01T10:00", "45.00");
        ledger.charge("ch_1", "1001", "2026-12-01T10:00", "45.00", "0", null);
        ledger.charge("ch_2", "1001", "2026-12-01T10:02", "45.00", "0", null);
        ledger.sale("1002", "2026-12-01T10:00", "100.00");
        ledger.charge("ch_3", "1002", "2026-12-01T10:00", "60.00", "0", null);
        ledger.charge("ch_4", "1002", "2026-12-01T10:02", "60.00", "0", null);
        assertThat(types(sales())).containsExactly(DiscrepancyType.OVERCHARGED, DiscrepancyType.DUPLICATE_CHARGE);
    }

    @Test
    void aRefundedDuplicateIsNoLongerAProblem() {
        Sale sale = ledger.sale("1001", "2026-12-01T10:00", "45.00");
        ledger.charge("ch_1", "1001", "2026-12-01T10:00", "45.00", "0", null);
        ledger.charge("ch_2", "1001", "2026-12-01T10:02", "45.00", "0", null);
        Entry refund = ledger.refund("re_1", "ch_2", "2026-12-02T09:00", "-45.00", null);
        assertMatched(sales(), MatchRule.REFERENCE, sale.ref(), refund.ref());
    }

    @Test
    void aDuplicateThatTheCustomerDisputedIsAProblemAgainOnceTheDisputeIsWon() {
        Sale sale = ledger.sale("1001", "2026-12-01T10:00", "45.00");
        ledger.charge("ch_1", "1001", "2026-12-01T10:00", "45.00", "0", null);
        ledger.charge("ch_2", "1001", "2026-12-01T10:02", "45.00", "0", null);
        Entry dispute = ledger.entry("cb_1", EntryType.CHARGEBACK, null, "ch_2", "2026-12-09T09:00", "-45.00", "15.00", null);
        assertMatched(sales(), MatchRule.REFERENCE, sale.ref(), dispute.ref());
        ledger.entry("cr_1", EntryType.CHARGEBACK_REVERSAL, null, "ch_2", "2026-12-15T09:00", "45.00", "0", null);
        Discrepancy found = only(sales(), DiscrepancyType.DUPLICATE_CHARGE);
        assertThat(found.effects()).extracting(Effect::amount).containsExactly(usd("-45.00"));
    }

    @Test
    void anOrdinaryReturnLeavesTheSaleSettled() {
        Sale sale = ledger.sale("1001", "2026-12-01T10:00", "45.00");
        ledger.charge("ch_1", "1001", "2026-12-01T10:00", "45.00", "0", null);
        ledger.refund("re_1", "ch_1", "2026-12-05T09:00", "-45.00", null);
        assertMatched(sales(), MatchRule.REFERENCE, sale.ref());
    }

    /** Without the sale, nothing shows that the two charges belong together. */
    @Test
    void refundsByOrderNumberGoToTheChargesThatStillHaveSomethingToReturn() {
        ledger.charge("ch_1", "1001", "2026-12-01T10:00", "30.00", "0", null);
        ledger.charge("ch_2", "1001", "2026-12-01T10:05", "20.00", "0", null);
        ledger.entry("re_1", EntryType.REFUND, "1001", null, "2026-12-05T09:00", "-30.00", "0", null);
        ledger.entry("re_2", EntryType.REFUND, "1001", null, "2026-12-05T09:05", "-20.00", "0", null);
        assertThat(types(sales())).doesNotContain(DiscrepancyType.OVER_REFUNDED);

        ledger.entry("re_3", EntryType.REFUND, "1001", null, "2026-12-06T09:00", "-5.00", "0", null);
        assertThat(types(sales())).as("more than both charges").contains(DiscrepancyType.OVER_REFUNDED);
    }

    @Test
    void reportsAPaymentThatWasBothRefundedAndChargedBack() {
        ledger.sale("1001", "2026-12-01T10:00", "45.00");
        ledger.charge("ch_1", "1001", "2026-12-01T10:00", "45.00", "0", null);
        ledger.refund("re_1", "ch_1", "2026-12-05T09:00", "-45.00", null);
        ledger.entry("cb_1", EntryType.CHARGEBACK, null, "ch_1", "2026-12-09T09:00", "-45.00", "15.00", null);
        Discrepancy found = only(sales(), DiscrepancyType.OVER_REFUNDED);
        assertThat(found.expected()).isEqualTo(usd("45.00"));
        assertThat(found.actual()).isEqualTo(usd("90.00"));
    }

    @Test
    void aWonDisputeCancelsTheChargeback() {
        ledger.sale("1001", "2026-12-01T10:00", "45.00");
        ledger.charge("ch_1", "1001", "2026-12-01T10:00", "45.00", "0", null);
        ledger.refund("re_1", "ch_1", "2026-12-05T09:00", "-45.00", null);
        ledger.entry("cb_1", EntryType.CHARGEBACK, null, "ch_1", "2026-12-09T09:00", "-45.00", "0", null);
        ledger.entry("cr_1", EntryType.CHARGEBACK_REVERSAL, null, "ch_1", "2026-12-15T09:00", "45.00", "0", null);
        assertThat(sales().discrepancies()).isEmpty();
    }

    @Test
    void reportsARefundWithoutAKnownCharge() {
        ledger.refund("re_1", "ch_unknown", "2026-12-05T09:00", "-45.00", null);
        only(sales(), DiscrepancyType.RETURN_WITHOUT_CHARGE);
    }

    @Test
    void doesNotCompareAmountsInDifferentCurrencies() {
        Sale sale = ledger.in("EUR").sale("1001", "2026-12-01T10:00", "45.00");
        Entry charge = ledger.in("USD").charge("ch_1", "1001", "2026-12-01T10:00", "45.00", "0", null);
        Outcome outcome = sales();
        Discrepancy found = only(outcome, DiscrepancyType.CURRENCY_MISMATCH);
        assertThat(found.effects()).extracting(e -> e.amount().toString()).containsExactly("45.00 EUR", "-45.00 USD");
        assertThat(groupOf(outcome, sale.ref(), Leg.SALES)).isNotEqualTo(groupOf(outcome, charge.ref(), Leg.SALES));
    }

    @Test
    void matchesByAmountAndTimeWhenThereIsOneCandidate() {
        Sale sale = ledger.sale("1001", "2026-12-01T10:00", "18.40");
        Entry charge = ledger.charge("ch_1", null, "2026-12-01T10:14", "18.40", "0", null);
        ledger.sale("1002", "2026-12-01T17:00", "18.40", "card", "ch_other");
        ledger.charge("ch_other", null, "2026-12-01T17:00", "18.40", "0", null);
        assertMatched(sales(), MatchRule.AMOUNT_IN_WINDOW, sale.ref(), charge.ref());
    }

    @Test
    void doesNotGuessBetweenEquallyGoodCharges() {
        Sale first = ledger.sale("1001", "2026-12-01T10:00", "4.50");
        Sale second = ledger.sale("1002", "2026-12-01T10:05", "4.50");
        Entry charge = ledger.charge("ch_1", null, "2026-12-01T10:04", "4.50", "0", null);
        Discrepancy found = only(sales(), DiscrepancyType.AMBIGUOUS_CHARGE);
        assertThat(found.expectedRecords()).containsExactly(first.ref(), second.ref());
        assertThat(found.actualRecords()).containsExactly(charge.ref());
        assertThat(found.expected()).isEqualTo(usd("9.00"));
    }

    @Test
    void anAmountNeverOverrulesAReferenceThatPointsElsewhere() {
        ledger.sale("1001", "2026-12-01T10:00", "18.40");
        ledger.charge("ch_1", "9999", "2026-12-01T10:00", "18.40", "0", null);
        assertThat(types(sales())).containsExactly(DiscrepancyType.SALE_NOT_CHARGED, DiscrepancyType.CHARGE_WITHOUT_SALE);
    }

    @Test
    void reportsAnEntryWhoseNetDoesNotFollowFromItsParts() {
        ledger.sale("1001", "2026-12-01T10:00", "45.00");
        ledger.add(new Entry(900, "ch_1", EntryType.CHARGE, "1001", null, usd("45.00"), usd("1.61"), usd("43.93"),
                LocalDate.parse("2026-12-01"), null, null, true));
        Discrepancy found = only(sales(), DiscrepancyType.ENTRY_INCONSISTENT);
        assertThat(found.expected()).isEqualTo(usd("43.39"));
        assertThat(found.actual()).isEqualTo(usd("43.93"));
    }

    @Test
    void aLinkByHandOutranksReferencesAndKeepsTheDifferenceVisible() {
        Sale sale = ledger.sale("1001", "2026-12-01T10:00", "45.00");
        Entry charge = ledger.charge("ch_1", "typo", "2026-12-01T10:00", "44.00", "0", null);
        ledger.link(Leg.SALES, sale.ref(), charge.ref());
        Outcome outcome = sales();
        only(outcome, DiscrepancyType.PARTIAL_PAYMENT);
        assertThat(groupOf(outcome, sale.ref(), Leg.SALES).rule()).isEqualTo(MatchRule.MANUAL);
    }

    @Test
    void anErrorNamesTheRecordsItIsAbout() {
        Sale sale = ledger.in("EUR").sale("1001", "2026-12-01T10:00", "45.00");
        Entry charge = ledger.in("USD").charge("ch_1", "typo", "2026-12-01T10:00", "45.00", "0", null);
        ledger.link(Leg.SALES, sale.ref(), charge.ref());
        assertThatThrownBy(this::sales).hasMessageContaining("sale 1001, entry ch_1").hasMessageContaining("EUR");
    }

    @Test
    void aSeparatedPairIsNotMatchedAgain() {
        Sale sale = ledger.sale("1001", "2026-12-01T10:00", "45.00");
        Entry charge = ledger.charge("ch_1", "1001", "2026-12-01T10:00", "45.00", "0", null);
        ledger.separate(charge.ref(), sale.ref());
        assertThat(types(sales())).containsExactly(DiscrepancyType.SALE_NOT_CHARGED, DiscrepancyType.CHARGE_WITHOUT_SALE);
    }

    /** With dates only, each day touches the next, and a daily price must not turn the month into one question. */
    @Test
    void judgesEachDayByItselfWhenThereAreNoTimes() {
        Sale monday = ledger.sale("1001", "2026-12-07", "4.50");
        Entry mondayCharge = ledger.charge("ch_1", null, "2026-12-07", "4.50", "0", null);
        Sale tuesday = ledger.sale("1002", "2026-12-08", "4.50");
        Sale tuesdayToo = ledger.sale("1003", "2026-12-08", "4.50");
        Entry tuesdayCharge = ledger.charge("ch_2", null, "2026-12-08", "4.50", "0", null);
        Outcome outcome = sales();
        assertMatched(outcome, MatchRule.AMOUNT_IN_WINDOW, monday.ref(), mondayCharge.ref());
        Discrepancy found = only(outcome, DiscrepancyType.AMBIGUOUS_CHARGE);
        assertThat(found.expectedRecords()).containsExactly(tuesday.ref(), tuesdayToo.ref());
        assertThat(found.actualRecords()).containsExactly(tuesdayCharge.ref());
    }

    @Test
    void looksAtTheNextDayTogetherWithADayThatHasOnlyOneSide() {
        ledger.sale("1001", "2026-12-07", "4.50");
        ledger.sale("1002", "2026-12-08", "4.50");
        ledger.charge("ch_1", null, "2026-12-08", "4.50", "0", null);
        ledger.charge("ch_2", null, "2026-12-09", "4.50", "0", null);
        Discrepancy found = only(sales(), DiscrepancyType.AMBIGUOUS_CHARGE);
        assertThat(found.expectedRecords()).hasSize(2);
        assertThat(found.actualRecords()).as("the processor may date everything a day later").hasSize(2);
    }

    @Test
    void aSeparatedPairOfOneDayIsNotMatchedBecauseItIsTheOnlyOne() {
        Sale monday = ledger.sale("1001", "2026-12-07", "4.50");
        Entry mondayCharge = ledger.charge("ch_1", null, "2026-12-07", "4.50", "0", null);
        ledger.sale("1002", "2026-12-08", "4.50");
        ledger.charge("ch_2", null, "2026-12-08", "4.50", "0", null);
        ledger.separate(monday.ref(), mondayCharge.ref());
        assertThat(only(sales(), DiscrepancyType.AMBIGUOUS_CHARGE).expectedRecords()).hasSize(2);
    }
}
