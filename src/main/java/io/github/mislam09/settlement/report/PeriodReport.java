package io.github.mislam09.settlement.report;

import io.github.mislam09.settlement.matching.MatchRule;
import io.github.mislam09.settlement.money.Money;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.List;

/** One month in one currency. */
public record PeriodReport(YearMonth month, String currency, Statement settlement, Statement sales, List<RuleCount> matches,
                           LeftOut offlineSales, LeftOut entriesWithoutPayoutId, LeftOut otherBankLines, Money fees, Money grossCharges, OffsetDateTime reconciledAt,
                           boolean pending) {

    /**
     * What was open at the start, what happened, and what is open at the end. The closing figure is worked
     * out twice: from the imported records, and by adding up what is left in every match.
     *
     * @param explained the closing figure split by the reason it is still open
     * @param openItems the closing figure according to the matches
     */
    public record Statement(Money opening, List<Line> activity, Money closing, List<Line> explained, Money openItems) {

        public Money outOfBalance() {
            return closing.minus(openItems);
        }

        public boolean tiesOut() {
            return outOfBalance().minor() == 0;
        }
    }

    public record Line(String label, Money amount) {
    }

    public record RuleCount(boolean settlement, MatchRule rule, int groups, Money amount) {
    }

    public record LeftOut(int count, Money amount) {
    }

    /** Fees as a percentage of gross charges with two decimals, or null without charges. */
    public String feeRate() {
        if (grossCharges.minor() == 0) {
            return null;
        }
        return fees.toDecimal().movePointRight(2).divide(grossCharges.toDecimal(), 2, RoundingMode.HALF_UP) + "%";
    }
}
