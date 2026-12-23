package io.github.mislam09.settlement.money;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.mislam09.settlement.money.AmountParser.DecimalStyle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class AmountParserTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "45.00        | USD | 4500",
            "45           | USD | 4500",
            "45.5         | USD | 4550",
            ".5           | USD | 50",
            "1,234.56     | USD | 123456",
            "12,345,678.90| USD | 1234567890",
            "(1,234.56)   | USD | -123456",
            "-45.00       | USD | -4500",
            "45.00-       | USD | -4500",
            "\u221245.00  | USD | -4500",
            "$1,234.56    | USD | 123456",
            "-$12.00      | USD | -1200",
            "$-12.00      | USD | -1200",
            "($12.00)     | USD | -1200",
            "+12.00       | USD | 1200",
            "1'234.50     | CHF | 123450",
            "1200         | JPY | 1200",
            "1200.00      | JPY | 1200",
            "\u00a51,200  | JPY | 1200",
            "1.234        | KWD | 1234",
            "1,234.567    | KWD | 1234567",
            "0.10         | USD | 10"})
    void readsAmountsWithADecimalPoint(String text, String currency, long minor) {
        assertThat(AmountParser.parse(text, currency, DecimalStyle.POINT)).isEqualTo(new Money(minor, currency));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "1.234,56        | 123456",
            "-1.234,56       | -123456",
            "1\u202f234,5    | 123450",
            "1\u00a0234,50   | 123450",
            "0,99            | 99",
            "\u20ac 12,00    | 1200"})
    void readsAmountsWithADecimalComma(String text, long minor) {
        assertThat(AmountParser.parse(text, "EUR", DecimalStyle.COMMA)).isEqualTo(new Money(minor, "EUR"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "-", ".", "abc", "1,23", "12,34,567.00", "1,234 567", "1.2.3", "1e5", "(-5.00)", "(5.00", "--5", "5.00 USD", "NaN"})
    void refusesWhatItCannotReadForCertain(String text) {
        assertThatThrownBy(() -> AmountParser.parse(text, "USD", DecimalStyle.POINT)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void refusesMoreDecimalsThanTheCurrencyHas() {
        assertThatThrownBy(() -> AmountParser.parse("10.005", "USD", DecimalStyle.POINT)).hasMessageContaining("2 decimal places");
        assertThatThrownBy(() -> AmountParser.parse("10.50", "JPY", DecimalStyle.POINT)).hasMessageContaining("0 decimal places");
    }

    @Test
    void refusesAmountsBeyondTheStorableRange() {
        assertThatThrownBy(() -> AmountParser.parse("99999999999999999999.00", "USD", DecimalStyle.POINT))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
