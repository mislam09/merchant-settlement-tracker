package io.github.mislam09.settlement.csv;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mislam09.settlement.money.Money;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CsvWriterTest {

    private static String write(Object... cells) {
        return new CsvWriter().row(cells).toString().substring(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"=HYPERLINK(\"http://evil.example\")", "+1+1", "-2+3", "@SUM(A1)", "\t=1+1", "\r=1+1", "  =1+1", "%0A=1"})
    void disarmsFormulas(String text) {
        String cell = write(text).strip();
        assertThat(cell.startsWith("'") || cell.startsWith("\"'")).as(cell).isTrue();
    }

    @Test
    void keepsNegativeAmountsAsNumbers() {
        assertThat(write(new Money(-123456, "USD"), 7, null)).isEqualTo("-1234.56,7,\r\n");
    }

    @Test
    void quotesOnlyWhereNeeded() {
        assertThat(write("plain", "a,b", "say \"hi\"", "two\nlines")).isEqualTo("plain,\"a,b\",\"say \"\"hi\"\"\",\"two\nlines\"\r\n");
    }
}
