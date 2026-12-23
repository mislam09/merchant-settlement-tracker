package io.github.mislam09.settlement.csv;

import io.github.mislam09.settlement.money.Money;

/**
 * Writes CSV that is safe to open in a spreadsheet. Text that a spreadsheet would run as a formula is
 * prefixed with an apostrophe. Amounts are written from {@link Money}, so negative numbers stay numbers.
 */
public final class CsvWriter {

    private static final String FORMULA_STARTS = "=+-@\t\r\n|%";

    private final StringBuilder out = new StringBuilder("\ufeff");

    public CsvWriter row(Object... cells) {
        for (int i = 0; i < cells.length; i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append(cell(cells[i]));
        }
        out.append("\r\n");
        return this;
    }

    private static String cell(Object value) {
        return switch (value) {
            case null -> "";
            case Money money -> money.toDecimal().toPlainString();
            case Number number -> number.toString();
            default -> quote(neutralise(value.toString()));
        };
    }

    private static String neutralise(String text) {
        String visible = text.stripLeading();
        boolean risky = !text.isEmpty() && FORMULA_STARTS.indexOf(text.charAt(0)) >= 0
                || !visible.isEmpty() && FORMULA_STARTS.indexOf(visible.charAt(0)) >= 0;
        return risky ? "'" + text : text;
    }

    private static String quote(String text) {
        boolean needed = text.chars().anyMatch(c -> c == ',' || c == '"' || c == '\n' || c == '\r')
                || !text.equals(text.strip());
        return needed ? '"' + text.replace("\"", "\"\"") + '"' : text;
    }

    @Override
    public String toString() {
        return out.toString();
    }
}
