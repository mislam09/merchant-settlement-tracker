package io.github.mislam09.settlement.money;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class MoneyTest {

    @Test
    void formatsWithTheScaleOfTheCurrency() {
        assertThat(new Money(123456, "USD")).hasToString("1,234.56 USD");
        assertThat(new Money(-5, "USD")).hasToString("-0.05 USD");
        assertThat(new Money(1234, "JPY")).hasToString("1,234 JPY");
        assertThat(new Money(1500, "KWD")).hasToString("1.500 KWD");
    }

    @Test
    void addsExactlyWhereBinaryFractionsWouldNot() {
        Money total = new Money(0, "USD");
        for (int i = 0; i < 10; i++) {
            total = total.plus(new Money(10, "USD"));
        }
        assertThat(total).isEqualTo(new Money(100, "USD"));
    }

    @Test
    void refusesToMixCurrencies() {
        assertThatThrownBy(() -> new Money(1, "USD").plus(new Money(1, "EUR"))).hasMessage("Cannot combine USD with EUR");
        assertThatThrownBy(() -> new Money(1, "USD").minus(new Money(1, "CAD"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void failsOnOverflowInsteadOfWrappingAround() {
        assertThatThrownBy(() -> new Money(Long.MAX_VALUE, "USD").plus(new Money(1, "USD"))).isInstanceOf(ArithmeticException.class);
    }

    @Test
    void refusesUnknownAndScalelessCurrencies() {
        assertThatThrownBy(() -> new Money(1, "ABC")).hasMessageContaining("Unknown currency");
        assertThatThrownBy(() -> new Money(1, null)).hasMessageContaining("Unknown currency");
        assertThatThrownBy(() -> new Money(1, "XAU")).hasMessageContaining("no minor unit");
    }
}
