package io.github.mislam09.settlement.matching;

import static io.github.mislam09.settlement.matching.Outcomes.assertMatched;
import static io.github.mislam09.settlement.matching.Outcomes.groupOf;
import static io.github.mislam09.settlement.matching.Outcomes.only;
import static io.github.mislam09.settlement.matching.Outcomes.types;
import static io.github.mislam09.settlement.matching.Outcomes.usd;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.mislam09.settlement.matching.Discrepancy.Effect;
import io.github.mislam09.settlement.matching.MatchGroup.State;
import java.util.List;
import org.junit.jupiter.api.Test;

/** December 2026: the 1st is a Tuesday, the 4th a Friday. */
class SettlementMatchingTest {

    private final LedgerBuilder ledger = new LedgerBuilder();

    private Outcome settlement() {
        return Outcomes.onLeg(ledger.reconcile(), Leg.SETTLEMENT);
    }

    @Test
    void matchesAFullReferenceInsideBankText() {
        Payout payout = ledger.payout("po_7Hq2LmXc91", "2026-12-01", "512.40", null);
        BankLine line = ledger.bank("2026-12-03", "512.40", "EXAMPLEPAY DES:PAYOUT ID:PO-7HQ2LMXC91 INDN:CORNER SHOP", null);
        assertMatched(settlement(), MatchRule.REFERENCE, payout.ref(), line.ref());
    }

    @Test
    void recognisesACompleteReferenceWithoutDigitsButNotAnOrdinaryWord() {
        ledger.payout("po_qWertzUiop", "2026-12-01", "512.40", null);
        ledger.payout("WEEKLY", "2026-12-01", "99.00", null);
        ledger.bank("2026-12-03", "500.00", "EXAMPLEPAY PO_QWERTZUIOP", null);
        ledger.bank("2026-12-01", "80.00", "EXAMPLEPAY WEEKLY", null);
        assertThat(types(settlement())).contains(DiscrepancyType.SHORT_DEPOSIT, DiscrepancyType.UNEXPECTED_DEPOSIT);
        assertThat(settlement().groups()).filteredOn(g -> g.rule() == MatchRule.REFERENCE).hasSize(1);
    }

    @Test
    void severalLinesWithOneShortenedReferenceAreJudgedTogetherInAnyOrder() {
        Payout payout = ledger.payout("po_7Hq2LmXc91", "2026-12-01", "500.00", null);
        BankLine larger = ledger.bank("2026-12-02", "300.00", "EXAMPLEPAY PO7HQ2LM", null);
        BankLine smaller = ledger.bank("2026-12-03", "150.00", "EXAMPLEPAY PO7HQ2LM", null);
        Discrepancy found = only(settlement(), DiscrepancyType.SHORT_DEPOSIT);
        assertThat(found.expected()).isEqualTo(usd("500.00"));
        assertThat(found.actual()).isEqualTo(usd("450.00"));
        MatchGroup group = groupOf(settlement(), payout.ref(), Leg.SETTLEMENT);
        assertThat(group.members()).extracting(MatchGroup.Member::ref).containsExactlyInAnyOrder(payout.ref(), larger.ref(), smaller.ref());
        assertThat(group.reason()).startsWith("2 bank lines carry the start of the reference of ");
    }

    @Test
    void theDepositIsTheBatchNetOfFeesRefundsAndChargebacks() {
        ledger.charge("ch_1", "1", "2026-12-01T10:00", "100.00", "3.20", "po_7Hq2LmXc91");
        ledger.charge("ch_2", "2", "2026-12-01T11:00", "50.00", "1.75", "po_7Hq2LmXc91");
        ledger.refund("re_1", "ch_1", "2026-12-01T12:00", "-20.00", "po_7Hq2LmXc91");
        ledger.entry("cb_1", EntryType.CHARGEBACK, null, "ch_2", "2026-12-01T12:00", "-50.00", "15.00", "po_7Hq2LmXc91");
        Payout payout = ledger.payout("po_7Hq2LmXc91", null, null, null);
        BankLine line = ledger.bank("2026-12-03", "60.05", "EXAMPLEPAY", null);
        assertMatched(settlement(), MatchRule.AMOUNT_IN_WINDOW, payout.ref(), line.ref());
    }

    @Test
    void usesAShortenedReferenceToChooseBetweenEqualAmounts() {
        Payout first = ledger.payout("po_7Hq2LmXc91", "2026-12-01", "512.40", null);
        Payout second = ledger.payout("po_9Kd4PwYt03", "2026-12-01", "512.40", null);
        BankLine secondLine = ledger.bank("2026-12-02", "512.40", "EXAMPLEPAY PO9KD4PW", null);
        BankLine firstLine = ledger.bank("2026-12-02", "512.40", "EXAMPLEPAY PO7HQ2LM", null);
        Outcome outcome = settlement();
        assertMatched(outcome, MatchRule.PARTIAL_REFERENCE, first.ref(), firstLine.ref());
        assertMatched(outcome, MatchRule.PARTIAL_REFERENCE, second.ref(), secondLine.ref());
    }

    @Test
    void doesNotGuessBetweenEqualDepositsWithoutReferences() {
        ledger.payout("po_A00001", "2026-12-01", "500.00", null);
        ledger.payout("po_B00002", "2026-12-02", "500.00", null);
        ledger.bank("2026-12-03", "500.00", "EXAMPLEPAY", null);
        ledger.bank("2026-12-04", "500.00", "EXAMPLEPAY", null);
        Outcome outcome = settlement();
        Discrepancy found = only(outcome, DiscrepancyType.AMBIGUOUS_DEPOSIT);
        assertThat(found.expected()).isEqualTo(usd("1000.00"));
        assertThat(found.actual()).isEqualTo(usd("1000.00"));
        assertThat(found.expectedRecords()).hasSize(2);
        assertThat(found.actualRecords()).hasSize(2);
        assertThat(outcome.groups()).allMatch(g -> g.members().size() == 1);
    }

    @Test
    void theWindowCountsBusinessDays() {
        // Wednesday before Thanksgiving: the third business day is Tuesday 1 December.
        Payout inTime = ledger.payout("po_A00001", "2026-11-25", "500.00", null);
        BankLine line = ledger.bank("2026-12-01", "500.00", "EXAMPLEPAY", null);
        assertMatched(settlement(), MatchRule.AMOUNT_IN_WINDOW, inTime.ref(), line.ref());

        LedgerBuilder late = new LedgerBuilder();
        late.payout("po_A00001", "2026-11-24", "500.00", null);
        late.bank("2026-12-01", "500.00", "EXAMPLEPAY", null);
        late.payout("po_later1", "2026-12-07", "9.00", null);
        assertThat(types(late.reconcile())).contains(DiscrepancyType.UNEXPECTED_DEPOSIT);
    }

    @Test
    void reportsAMissingDepositOnlyOnceTheStatementCoversTheDueDate() {
        Payout payout = ledger.payout("po_A00001", "2026-12-01", "500.00", null);
        ledger.covered(RecordKind.BANK_LINE, "2026-12-01", "2026-12-04");
        Outcome early = settlement();
        assertThat(early.discrepancies()).isEmpty();
        assertThat(groupOf(early, payout.ref(), Leg.SETTLEMENT).state()).isEqualTo(State.WAITING);

        ledger.covered(RecordKind.BANK_LINE, "2026-12-04", "2026-12-07");
        Discrepancy found = only(settlement(), DiscrepancyType.MISSING_DEPOSIT);
        assertThat(found.expected()).isEqualTo(usd("500.00"));
        assertThat(found.effects()).extracting(Effect::amount).containsExactly(usd("500.00"));
    }

    @Test
    void reportsAShortDepositWithBothAmounts() {
        ledger.payout("po_7Hq2LmXc91", "2026-12-01", "500.00", null);
        ledger.bank("2026-12-02", "475.00", "EXAMPLEPAY", "po_7Hq2LmXc91");
        Discrepancy found = only(settlement(), DiscrepancyType.SHORT_DEPOSIT);
        assertThat(found.expected()).isEqualTo(usd("500.00"));
        assertThat(found.actual()).isEqualTo(usd("475.00"));
        assertThat(found.effects()).extracting(Effect::amount).containsExactly(usd("25.00"));
    }

    @Test
    void aShortenedReferenceWithAnotherAmountCountsOnlyIfItFitsOnePayout() {
        Payout payout = ledger.payout("po_7Hq2LmXc91", "2026-12-01", "500.00", null);
        BankLine line = ledger.bank("2026-12-02", "475.00", "EXAMPLEPAY PO7HQ2LM", null);
        Outcome outcome = settlement();
        only(outcome, DiscrepancyType.SHORT_DEPOSIT);
        assertThat(groupOf(outcome, payout.ref(), Leg.SETTLEMENT)).isEqualTo(groupOf(outcome, line.ref(), Leg.SETTLEMENT));

        ledger.payout("po_7Hq2LmZZ77", "2026-12-08", "80.00", null);
        assertThat(types(settlement())).contains(DiscrepancyType.UNEXPECTED_DEPOSIT).doesNotContain(DiscrepancyType.SHORT_DEPOSIT);
    }

    @Test
    void reportsADepositMadeTwice() {
        ledger.payout("po_7Hq2LmXc91", "2026-12-01", "500.00", null);
        ledger.bank("2026-12-02", "500.00", "EXAMPLEPAY", "po_7Hq2LmXc91");
        ledger.bank("2026-12-03", "500.00", "EXAMPLEPAY", "po_7Hq2LmXc91");
        Discrepancy found = only(settlement(), DiscrepancyType.DUPLICATE_DEPOSIT);
        assertThat(found.actual()).isEqualTo(usd("1000.00"));
        assertThat(found.effects()).extracting(Effect::amount).containsExactly(usd("-500.00"));
    }

    @Test
    void aPayoutThatArrivesInTwoNamedPartsIsSettled() {
        Payout payout = ledger.payout("po_7Hq2LmXc91", "2026-12-01", "500.00", null);
        BankLine first = ledger.bank("2026-12-02", "300.00", "EXAMPLEPAY", "po_7Hq2LmXc91");
        BankLine second = ledger.bank("2026-12-03", "200.00", "EXAMPLEPAY", "po_7Hq2LmXc91");
        assertMatched(settlement(), MatchRule.REFERENCE, payout.ref(), first.ref(), second.ref());
    }

    @Test
    void flagsALateDepositWithoutTreatingTheMoneyAsMissing() {
        Payout payout = ledger.payout("po_7Hq2LmXc91", "2026-12-01", "500.00", null);
        ledger.bank("2026-12-10", "500.00", "EXAMPLEPAY", "po_7Hq2LmXc91");
        Outcome outcome = settlement();
        assertThat(only(outcome, DiscrepancyType.DEPOSIT_TIMING).effects()).isEmpty();
        assertThat(groupOf(outcome, payout.ref(), Leg.SETTLEMENT).state()).isEqualTo(State.MATCHED);
    }

    @Test
    void aLateDepositIsRecognisedByAShortenedReferenceAndTheExactAmount() {
        Payout payout = ledger.payout("po_7Hq2LmXc91", "2026-12-01", "512.40", null);
        BankLine line = ledger.bank("2026-12-14", "512.40", "EXAMPLEPAY PO7HQ2LM", null);
        Outcome outcome = settlement();
        assertThat(types(outcome)).containsExactly(DiscrepancyType.DEPOSIT_TIMING);
        assertThat(groupOf(outcome, payout.ref(), Leg.SETTLEMENT)).isEqualTo(groupOf(outcome, line.ref(), Leg.SETTLEMENT));
    }

    @Test
    void theWindowDecidesFirstWhenAShortenedReferenceFitsTwoPayouts() {
        Payout early = ledger.payout("po_ABC1234567", "2026-12-01", "500.00", null);
        Payout late = ledger.payout("po_ABC1239999", "2026-12-14", "500.00", null);
        BankLine second = ledger.bank("2026-12-16", "500.00", "EXAMPLEPAY POABC123", null);
        BankLine first = ledger.bank("2026-12-03", "500.00", "EXAMPLEPAY POABC123", null);
        Outcome outcome = settlement();
        assertMatched(outcome, MatchRule.PARTIAL_REFERENCE, early.ref(), first.ref());
        assertMatched(outcome, MatchRule.PARTIAL_REFERENCE, late.ref(), second.ref());
    }

    @Test
    void doesNotGuessWhichPayoutALateDepositSettles() {
        ledger.payout("po_ABC1234567", "2026-12-01", "500.00", null);
        ledger.payout("po_ABC1239999", "2026-12-02", "500.00", null);
        ledger.bank("2026-12-21", "500.00", "EXAMPLEPAY POABC123", null);
        assertThat(types(settlement())).containsExactly(DiscrepancyType.AMBIGUOUS_DEPOSIT);
    }

    @Test
    void findsTheOnlyPayoutsThatAddUpToOneDeposit() {
        Payout friday = ledger.payout("po_A00001", "2026-12-04", "310.10", null);
        Payout saturday = ledger.payout("po_B00002", "2026-12-05", "125.55", null);
        Payout sunday = ledger.payout("po_C00003", "2026-12-06", "-20.00", null);
        BankLine line = ledger.bank("2026-12-08", "415.65", "EXAMPLEPAY WEEKEND", null);
        assertMatched(settlement(), MatchRule.COMBINATION, friday.ref(), saturday.ref(), sunday.ref(), line.ref());
    }

    @Test
    void neverAcceptsOneOfSeveralCombinations() {
        ledger.payout("po_A00001", "2026-12-04", "100.00", null);
        ledger.payout("po_B00002", "2026-12-04", "100.00", null);
        ledger.payout("po_C00003", "2026-12-04", "50.00", null);
        ledger.bank("2026-12-07", "150.00", "EXAMPLEPAY", null);
        Outcome outcome = settlement();
        Discrepancy found = only(outcome, DiscrepancyType.AMBIGUOUS_DEPOSIT);
        assertThat(found.expectedRecords()).hasSize(3);
        assertThat(found.reason()).contains("2 different combinations");
    }

    @Test
    void doesNotLetTwoDepositsClaimTheSamePayoutThroughCombinations() {
        ledger.payout("po_A00001", "2026-12-04", "100.00", null);
        ledger.payout("po_B00002", "2026-12-04", "50.00", null);
        ledger.payout("po_C00003", "2026-12-04", "75.00", null);
        ledger.bank("2026-12-07", "150.00", "EXAMPLEPAY", null);
        ledger.bank("2026-12-07", "175.00", "EXAMPLEPAY", null);
        only(settlement(), DiscrepancyType.AMBIGUOUS_DEPOSIT);
    }

    @Test
    void saysSoWhenThereAreTooManyCandidatesToSearch() {
        for (int i = 0; i <= SubsetSearch.MAX_CANDIDATES; i++) {
            ledger.payout("po_X%05d".formatted(i), "2026-12-04", (100 + i * i) + ".00", null);
        }
        ledger.bank("2026-12-04", "201.00", "EXAMPLEPAY", null);
        Discrepancy found = only(settlement(), DiscrepancyType.UNEXPECTED_DEPOSIT);
        assertThat(found.reason()).contains("Combinations were not tried", "13 open payouts", "limit is 12");
    }

    @Test
    void aReferencedPayoutInAnotherCurrencyIsNotAMatch() {
        Payout payout = ledger.in("EUR").payout("po_7Hq2LmXc91", "2026-12-01", "500.00", null);
        BankLine line = ledger.in("USD").bank("2026-12-02", "500.00", "EXAMPLEPAY", "po_7Hq2LmXc91");
        Outcome outcome = settlement();
        only(outcome, DiscrepancyType.CURRENCY_MISMATCH);
        assertThat(groupOf(outcome, payout.ref(), Leg.SETTLEMENT)).isNotEqualTo(groupOf(outcome, line.ref(), Leg.SETTLEMENT));
    }

    @Test
    void aLineThatNamesPayoutsInTwoCurrenciesSettlesTheOneInItsOwn() {
        Payout dollars = ledger.payout("po_A1B2C3D4", "2026-12-01", "100.00", null);
        Payout euros = ledger.in("EUR").payout("po_E5F6G7H8", "2026-12-01", "50.00", null);
        BankLine line = ledger.in("USD").bank("2026-12-02", "100.00", "EXAMPLEPAY PO_A1B2C3D4 PO_E5F6G7H8", null);
        Outcome outcome = settlement();
        assertMatched(outcome, MatchRule.REFERENCE, dollars.ref(), line.ref());
        assertThat(outcome.discrepancies()).isEmpty();
        assertThat(groupOf(outcome, euros.ref(), Leg.SETTLEMENT).state()).isEqualTo(State.WAITING);
    }

    @Test
    void checksThePayoutAgainstItsEntriesSeparatelyFromTheDeposit() {
        ledger.charge("ch_1", "1", "2026-12-01T10:00", "100.00", "3.00", "po_7Hq2LmXc91");
        Payout payout = ledger.payout("po_7Hq2LmXc91", "2026-12-01", "90.00", null);
        ledger.bank("2026-12-02", "85.00", "EXAMPLEPAY", "po_7Hq2LmXc91");
        Outcome outcome = settlement();
        assertThat(types(outcome)).containsExactly(DiscrepancyType.SHORT_DEPOSIT, DiscrepancyType.PAYOUT_COMPOSITION);
        assertThat(groupOf(outcome, payout.ref(), Leg.SETTLEMENT).balance()).isEqualTo(usd("12.00"));
        assertThat(outcome.discrepancies()).flatExtracting(Discrepancy::effects).extracting(Effect::amount)
                .containsExactlyInAnyOrder(usd("5.00"), usd("7.00"));
    }

    @Test
    void entriesWithoutAPayoutIdAreBatchedByDay() {
        Entry first = ledger.charge("ch_1", "1", "2026-12-01T10:00", "100.00", "3.00", null);
        Entry second = ledger.charge("ch_2", "2", "2026-12-01T15:00", "50.00", "1.50", null);
        ledger.charge("ch_3", "3", "2026-12-02T15:00", "50.00", "1.50", null);
        BankLine line = ledger.bank("2026-12-02", "145.50", "EXAMPLEPAY", null);
        MatchGroup group = groupOf(settlement(), line.ref(), Leg.SETTLEMENT);
        assertThat(group.members()).extracting(MatchGroup.Member::ref).containsExactly(first.ref(), second.ref(), line.ref());
        assertThat(group.state()).isEqualTo(State.MATCHED);
    }

    @Test
    void reportsEntriesTheProcessorHasHeldTooLong() {
        ledger.charge("ch_1", "1", "2026-12-01T10:00", "100.00", "3.00", null);
        ledger.charge("ch_2", "2", "2026-12-20T10:00", "10.00", "0", null);
        Discrepancy found = only(settlement(), DiscrepancyType.NOT_PAID_OUT);
        assertThat(found.expected()).isEqualTo(usd("97.00"));
    }

    /** Exports by calendar month: the first one was written before the charge of the 30th was paid out. */
    @Test
    void anEntryExportedBeforeItWasPaidOutIsNotCalledUnpaid() {
        Entry late = ledger.charge("ch_1", "1", "2026-11-30T10:00", "70.00", "0", null);
        ledger.charge("ch_2", "2", "2026-12-01T10:00", "30.00", "0", "po_7Hq2LmXc91");
        Payout payout = ledger.payout("po_7Hq2LmXc91", "2026-12-01", "100.00", null);
        ledger.bank("2026-12-02", "100.00", "EXAMPLEPAY PO_7HQ2LMXC91", null);
        ledger.covered(RecordKind.ENTRY, "2026-11-01", "2026-11-30");
        ledger.covered(RecordKind.ENTRY, "2026-12-01", "2026-12-31");
        ledger.covered(RecordKind.BANK_LINE, "2026-11-01", "2026-12-31");
        Outcome outcome = settlement();
        assertThat(outcome.discrepancies()).isEmpty();
        MatchGroup waiting = groupOf(outcome, late.ref(), Leg.SETTLEMENT);
        MatchGroup paid = groupOf(outcome, payout.ref(), Leg.SETTLEMENT);
        assertThat(List.of(waiting.state(), paid.state())).containsOnly(State.WAITING);
        assertThat(waiting.reason()).contains("newer export");
        assertThat(paid.reason()).contains("70.00 USD", "newer export");
        assertThat(waiting.balance().plus(paid.balance()).minor()).as("the two cancel out").isZero();

        ledger.covered(RecordKind.ENTRY, "2026-11-20", "2026-12-20");
        assertThat(types(settlement())).as("a file that runs on for three weeks and still names no payout")
                .containsExactly(DiscrepancyType.PAYOUT_COMPOSITION, DiscrepancyType.NOT_PAID_OUT);
    }

    /** Without a payout report, the amount of a payout is only the sum of the entries that name it. */
    @Test
    void aPayoutKnownFromAPartOfItsEntriesIsNotOverpaid() {
        ledger.charge("ch_1", "1", "2026-11-30T10:00", "70.00", "0", null);
        ledger.charge("ch_2", "2", "2026-12-01T10:00", "30.00", "0", "po_7Hq2LmXc91");
        Payout payout = ledger.payout("po_7Hq2LmXc91", null, null, null);
        BankLine line = ledger.bank("2026-12-02", "100.00", "EXAMPLEPAY PO_7HQ2LMXC91", null);
        ledger.covered(RecordKind.ENTRY, "2026-11-01", "2026-11-30");
        ledger.covered(RecordKind.ENTRY, "2026-12-01", "2026-12-31");
        assertThat(settlement().discrepancies()).isEmpty();
        assertThat(groupOf(settlement(), payout.ref(), Leg.SETTLEMENT).state()).isEqualTo(State.WAITING);

        ledger.link(Leg.SETTLEMENT, payout.ref(), line.ref());
        assertThat(types(settlement())).as("a person who links them is told of the difference").containsExactly(DiscrepancyType.OVER_DEPOSIT);
    }

    @Test
    void aFileWithoutPayoutIdsDoesNotShowThatAnEntryIsUnpaid() {
        Entry late = ledger.charge("ch_1", "1", "2026-11-30T10:00", "70.00", "0", null);
        ledger.covered(RecordKind.ENTRY, "2026-11-01", "2026-11-30");
        ledger.withoutPayoutIds().covered(RecordKind.ENTRY, "2026-11-01", "2026-12-31");
        ledger.covered(RecordKind.BANK_LINE, "2026-11-01", "2026-12-31");
        assertThat(groupOf(settlement(), late.ref(), Leg.SETTLEMENT).state()).isEqualTo(State.WAITING);
    }

    @Test
    void anEntryExportedTooEarlyIsNotCountedBesideAPayoutWithoutEntries() {
        Entry late = ledger.charge("ch_1", "1", "2026-11-30T10:00", "70.00", "0", null);
        ledger.charge("ch_2", "2", "2026-12-02T10:00", "30.00", "0", "po_9Kd4PwYt03");
        ledger.payout("po_7Hq2LmXc91", "2026-12-01", "70.00", null);
        ledger.payout("po_9Kd4PwYt03", "2026-12-02", "30.00", null);
        ledger.covered(RecordKind.PAYOUT, "2026-11-01", "2026-12-31");
        ledger.bank("2026-12-02", "70.00", "EXAMPLEPAY", null);
        ledger.bank("2026-12-03", "30.00", "EXAMPLEPAY", null);
        ledger.covered(RecordKind.ENTRY, "2026-11-01", "2026-11-30");
        ledger.covered(RecordKind.ENTRY, "2026-12-01", "2026-12-31");
        Outcome outcome = settlement();
        assertThat(outcome.discrepancies()).isEmpty();
        assertThat(outcome.outOfScope()).containsExactly(late.ref());
    }

    @Test
    void ignoresBankLinesThatAreNotFromTheProcessor() {
        ledger.descriptors("ExamplePay");
        ledger.payout("po_A00001", "2026-12-01", "500.00", null);
        BankLine rent = ledger.bank("2026-12-02", "500.00", "RENT SUBLET UNIT B", null);
        BankLine deposit = ledger.bank("2026-12-02", "500.00", "EXAMPLE PAY 00012", null);
        Outcome outcome = settlement();
        assertThat(outcome.outOfScope()).containsExactly(rent.ref());
        assertThat(groupOf(outcome, deposit.ref(), Leg.SETTLEMENT).state()).isEqualTo(State.MATCHED);
    }

    @Test
    void aBatchThatNetsToZeroNeedsNoDeposit() {
        ledger.charge("ch_1", "1", "2026-12-01T10:00", "100.00", "0", "po_7Hq2LmXc91");
        ledger.refund("re_1", "ch_1", "2026-12-01T12:00", "-100.00", "po_7Hq2LmXc91");
        Payout payout = ledger.payout("po_7Hq2LmXc91", null, null, null);
        ledger.covered(RecordKind.BANK_LINE, "2026-12-01", "2026-12-20");
        assertMatched(settlement(), MatchRule.NOTHING_DUE, payout.ref());
    }

    @Test
    void aNegativeBatchIsCollectedFromTheBankAccount() {
        Payout payout = ledger.payout("po_7Hq2LmXc91", "2026-12-01", "-35.00", null);
        BankLine line = ledger.bank("2026-12-02", "-35.00", "EXAMPLEPAY COLLECTION PO7HQ2LM", null);
        assertMatched(settlement(), MatchRule.PARTIAL_REFERENCE, payout.ref(), line.ref());
    }

    @Test
    void aLinkByHandResolvesAnAmbiguity() {
        Payout first = ledger.payout("po_A00001", "2026-12-01", "500.00", null);
        Payout second = ledger.payout("po_B00002", "2026-12-02", "500.00", null);
        BankLine third = ledger.bank("2026-12-03", "500.00", "EXAMPLEPAY", null);
        BankLine fourth = ledger.bank("2026-12-04", "500.00", "EXAMPLEPAY", null);
        ledger.link(Leg.SETTLEMENT, first.ref(), third.ref());
        Outcome outcome = settlement();
        assertMatched(outcome, MatchRule.MANUAL, first.ref(), third.ref());
        assertMatched(outcome, MatchRule.AMOUNT_IN_WINDOW, second.ref(), fourth.ref());
    }

    @Test
    void entriesLinkedByHandFollowThePayoutIdTheyLaterReceive() {
        Entry entry = ledger.charge("ch_1", "1", "2026-12-01T10:00", "100.00", "0", "po_7Hq2LmXc91");
        Payout payout = ledger.payout("po_7Hq2LmXc91", null, null, null);
        BankLine line = ledger.bank("2026-12-09", "100.00", "EXAMPLEPAY", null);
        ledger.link(Leg.SETTLEMENT, entry.ref(), line.ref());
        assertMatched(settlement(), MatchRule.MANUAL, payout.ref(), line.ref());
    }

    @Test
    void aSharedDescriptorIsNotAReference() {
        ledger.payout("po_A00001", "2026-12-01", "500.00", "EXAMPLEPAY 001");
        ledger.payout("po_B00002", "2026-12-01", "300.00", "EXAMPLEPAY 001");
        BankLine line = ledger.bank("2026-12-02", "300.00", "EXAMPLEPAY 001", null);
        assertThat(groupOf(settlement(), line.ref(), Leg.SETTLEMENT).rule()).isEqualTo(MatchRule.AMOUNT_IN_WINDOW);
    }

    @Test
    void aDateInTheBankTextIsNotAPayoutReference() {
        Payout first = ledger.payout("po_20261201", "2026-12-01", "100.00", null);
        Payout second = ledger.payout("po_20261203", "2026-12-03", "130.00", null);
        BankLine firstLine = ledger.bank("2026-12-03", "100.00", "EXAMPLEPAY 2026-12-03", null);
        BankLine secondLine = ledger.bank("2026-12-07", "130.00", "EXAMPLEPAY 12/03/2026 REF 20261201", null);
        Outcome outcome = settlement();
        assertMatched(outcome, MatchRule.AMOUNT_IN_WINDOW, first.ref(), firstLine.ref());
        assertMatched(outcome, MatchRule.AMOUNT_IN_WINDOW, second.ref(), secondLine.ref());
    }

    @Test
    void aPayoutIdMadeFromADateIsStillRecognisedWithItsPrefix() {
        Payout payout = ledger.payout("po_20261203", "2026-12-03", "130.00", null);
        BankLine line = ledger.bank("2026-12-07", "120.00", "EXAMPLEPAY 2026-12-07 PO 20261203", null);
        Outcome outcome = settlement();
        only(outcome, DiscrepancyType.SHORT_DEPOSIT);
        assertThat(groupOf(outcome, line.ref(), Leg.SETTLEMENT)).isEqualTo(groupOf(outcome, payout.ref(), Leg.SETTLEMENT));
    }

    @Test
    void theNameOfTheProcessorIsNotAPayoutReference() {
        for (String descriptor : List.of("EXAMPLEPAY", "EXAMPLEPAY 24")) {
            LedgerBuilder ledger = new LedgerBuilder().descriptors(descriptor);
            Payout named = ledger.payout("po_A00001", "2026-12-01", "100.00", descriptor);
            Payout other = ledger.payout("po_B00002", "2026-12-02", "75.00", null);
            BankLine first = ledger.bank("2026-12-02", "100.00", descriptor, null);
            BankLine second = ledger.bank("2026-12-03", "75.00", descriptor, null);
            Outcome outcome = Outcomes.onLeg(ledger.reconcile(), Leg.SETTLEMENT);
            assertMatched(outcome, MatchRule.AMOUNT_IN_WINDOW, named.ref(), first.ref());
            assertMatched(outcome, MatchRule.AMOUNT_IN_WINDOW, other.ref(), second.ref());
        }
    }

    /** "123456" may be a store number. The amount says otherwise, and neither is strong enough to decide alone. */
    @Test
    void asksWhenALooseReferenceAndTheAmountPointToDifferentPayouts() {
        for (String text : List.of("EXAMPLEPAY STORE 1234567", "EXAMPLEPAY STORE 123456")) {
            LedgerBuilder ledger = new LedgerBuilder();
            Payout named = ledger.payout("po_1234567", "2026-12-01", "500.00", null);
            Payout exact = ledger.payout("po_A00001", "2026-12-01", "475.00", null);
            BankLine line = ledger.bank("2026-12-02", "475.00", text, null);
            Outcome outcome = Outcomes.onLeg(ledger.reconcile(), Leg.SETTLEMENT);
            Discrepancy found = only(outcome, DiscrepancyType.AMBIGUOUS_DEPOSIT);
            assertThat(found.expectedRecords()).containsExactly(named.ref(), exact.ref());
            assertThat(found.actualRecords()).containsExactly(line.ref());
            assertThat(found.reason()).contains("po_1234567", "po_A00001", "475.00 USD");
        }
    }

    @Test
    void aCompleteReferenceIsNotDoubtedBecauseOfAnotherPayoutWithThatAmount() {
        Payout named = ledger.payout("po_1234567", "2026-12-01", "500.00", null);
        ledger.payout("po_A00001", "2026-12-01", "475.00", null);
        BankLine line = ledger.bank("2026-12-02", "475.00", "EXAMPLEPAY PO_1234567", null);
        Outcome outcome = settlement();
        only(outcome, DiscrepancyType.SHORT_DEPOSIT);
        assertThat(groupOf(outcome, named.ref(), Leg.SETTLEMENT)).isEqualTo(groupOf(outcome, line.ref(), Leg.SETTLEMENT));
    }

    @Test
    void aDepositThatComesTwiceIsARepeatEvenIfItsReferenceIsShortened() {
        Payout payout = ledger.payout("po_7Hq2LmXc91", "2026-12-01", "100.00", null);
        BankLine first = ledger.bank("2026-12-02", "100.00", "EXAMPLEPAY PO7HQ2LM", null);
        BankLine second = ledger.bank("2026-12-03", "100.00", "EXAMPLEPAY PO7HQ2LM", null);
        Outcome outcome = settlement();
        Discrepancy repeated = only(outcome, DiscrepancyType.DUPLICATE_DEPOSIT);
        assertThat(repeated.expectedRecords()).containsExactly(payout.ref());
        assertThat(repeated.actualRecords()).containsExactlyInAnyOrder(first.ref(), second.ref());
        assertThat(repeated.reason()).contains("2 bank lines carry the start of the reference of payout po_7Hq2LmXc91");
    }

    /** The shop's name on the statement has a number in it, and so far there is only one payout to compare it with. */
    @Test
    void aBankReferenceOnSeveralLinesNamesTheOneWithTheExactAmount() {
        Payout payout = ledger.payout("po_1QWERTYU", "2026-12-01", "100.00", "CAFE1890");
        BankLine exact = ledger.bank("2026-12-02", "100.00", "EXAMPLEPAY CAFE1890", null);
        BankLine other = ledger.bank("2026-12-03", "75.00", "EXAMPLEPAY CAFE1890", null);
        Outcome outcome = settlement();
        assertMatched(outcome, MatchRule.REFERENCE, payout.ref(), exact.ref());
        assertThat(outcome.discrepancies()).noneMatch(d -> d.type() == DiscrepancyType.OVER_DEPOSIT);
        assertThat(groupOf(outcome, other.ref(), Leg.SETTLEMENT).members()).hasSize(1);
    }

    @Test
    void aLineThatOnlySharesABankReferenceIsLeftOutIfItIsNotFromTheProcessor() {
        ledger.descriptors("ExamplePay");
        Payout payout = ledger.payout("po_1QWERTYU", "2026-12-01", "100.00", "CAFE1890");
        BankLine exact = ledger.bank("2026-12-02", "100.00", "EXAMPLEPAY CAFE1890", null);
        BankLine rent = ledger.bank("2026-12-03", "-900.00", "RENT CAFE1890 DECEMBER", null);
        Outcome outcome = settlement();
        assertMatched(outcome, MatchRule.REFERENCE, payout.ref(), exact.ref());
        assertThat(outcome.discrepancies()).isEmpty();
        assertThat(outcome.outOfScope()).containsExactly(rent.ref());
    }

    @Test
    void aBankReferenceStillShowsADepositMadeTwiceOrInParts() {
        Payout twice = ledger.payout("po_1QWERTYU", "2026-12-01", "100.00", "TRACE1890");
        ledger.bank("2026-12-02", "100.00", "EXAMPLEPAY TRACE1890", null);
        ledger.bank("2026-12-03", "100.00", "EXAMPLEPAY TRACE1890", null);
        Payout parts = ledger.payout("po_2ASDFGHJ", "2026-12-01", "90.00", "TRACE2001");
        ledger.bank("2026-12-02", "50.00", "EXAMPLEPAY TRACE2001", null);
        ledger.bank("2026-12-02", "40.00", "EXAMPLEPAY TRACE2001", null);
        Outcome outcome = settlement();
        only(outcome, DiscrepancyType.DUPLICATE_DEPOSIT);
        assertThat(groupOf(outcome, twice.ref(), Leg.SETTLEMENT).members()).hasSize(3);
        assertThat(groupOf(outcome, parts.ref(), Leg.SETTLEMENT).state()).isEqualTo(State.MATCHED);
    }

    @Test
    void saysWhichSideOfAnAmbiguityIsUnclear() {
        ledger.payout("po_7Hq2LmXc91", "2026-12-01", "100.00", null);
        ledger.payout("po_7Hq2LmAb22", "2026-12-01", "100.00", null);
        ledger.bank("2026-12-02", "100.00", "EXAMPLEPAY PO7HQ2LM", null);
        assertThat(only(settlement(), DiscrepancyType.AMBIGUOUS_DEPOSIT).reason())
                .contains("the shortened reference fits more than one payout");
    }
}
