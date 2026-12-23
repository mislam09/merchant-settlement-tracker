package io.github.mislam09.settlement.money;

import java.math.BigDecimal;
import java.util.Currency;
import java.util.Locale;

/**
 * An amount in the minor units of one currency. The scale comes from ISO 4217, so 500 minor units
 * are 5.00 USD, 500 JPY and 0.500 KWD.
 */
public record Money(long minor, String currency) {

    public Money {
        exponent(currency);
    }

    public static Money of(BigDecimal amount, String currency) {
        BigDecimal shifted = amount.movePointRight(exponent(currency));
        try {
            return new Money(shifted.longValueExact(), currency);
        } catch (ArithmeticException e) {
            boolean tooPrecise = shifted.stripTrailingZeros().scale() > 0;
            throw new IllegalArgumentException(amount.toPlainString() + (tooPrecise ? " cannot be expressed in " + currency
                    + ", which has " + exponent(currency) + " decimal places" : " is too large"));
        }
    }

    /** Number of decimal places in the currency. Codes without a fixed scale, such as XAU, are not money here. */
    public static int exponent(String currency) {
        int digits;
        try {
            digits = Currency.getInstance(currency).getDefaultFractionDigits();
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new IllegalArgumentException("Unknown currency code \"" + currency + "\"");
        }
        if (digits < 0) {
            throw new IllegalArgumentException("Currency " + currency + " has no minor unit");
        }
        return digits;
    }

    public Money plus(Money other) {
        requireSameCurrency(other);
        return new Money(Math.addExact(minor, other.minor), currency);
    }

    public Money minus(Money other) {
        requireSameCurrency(other);
        return new Money(Math.subtractExact(minor, other.minor), currency);
    }

    public Money negated() {
        return new Money(Math.negateExact(minor), currency);
    }

    public Money magnitude() {
        return minor < 0 ? negated() : this;
    }

    public BigDecimal toDecimal() {
        return BigDecimal.valueOf(minor, exponent(currency));
    }

    /** For example {@code 1,234.50 USD}. */
    @Override
    public String toString() {
        return format() + " " + currency;
    }

    /** Digits with thousands separators and a leading minus, without the currency code. */
    public String format() {
        return String.format(Locale.ROOT, "%,." + exponent(currency) + "f", toDecimal());
    }

    private void requireSameCurrency(Money other) {
        if (!currency.equals(other.currency)) {
            throw new IllegalArgumentException("Cannot combine " + currency + " with " + other.currency);
        }
    }
}
