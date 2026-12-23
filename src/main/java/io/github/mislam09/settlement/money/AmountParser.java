package io.github.mislam09.settlement.money;

import java.math.BigDecimal;
import java.util.regex.Pattern;

/**
 * Reads amounts as people and banks write them: thousands separators, currency symbols, a minus sign
 * before or after the digits, or parentheses for negatives. Anything unclear is refused rather than
 * guessed, because "1,23" is 1.23 in one country and a typing error in another.
 */
public final class AmountParser {

    public enum DecimalStyle {
        /** 1,234.56 */
        POINT('.', ","),
        /** 1.234,56 */
        COMMA(',', ".");

        private final Pattern pattern;
        private final char decimal;

        DecimalStyle(char decimal, String group) {
            this.decimal = decimal;
            String separator = "[" + Pattern.quote(group) + "' \u00a0\u202f]";
            this.pattern = Pattern.compile("(?<whole>\\d+|\\d{1,3}(?<sep>" + separator + ")\\d{3}(?:\\k<sep>\\d{3})*)?(?:"
                    + Pattern.quote(String.valueOf(decimal)) + "(?<fraction>\\d+))?");
        }
    }

    private AmountParser() {
    }

    public static Money parse(String text, String currency, DecimalStyle style) {
        String rest = text.strip();
        boolean negative = false;
        if (rest.startsWith("(") && rest.endsWith(")")) {
            negative = true;
            rest = rest.substring(1, rest.length() - 1).strip();
        }
        rest = stripSymbol(rest);
        if (rest.startsWith("-") || rest.startsWith("\u2212") || rest.startsWith("+")) {
            negative = applySign(text, negative, rest.charAt(0));
            rest = stripSymbol(rest.substring(1));
        } else if (rest.endsWith("-") || rest.endsWith("\u2212")) {
            negative = applySign(text, negative, '-');
            rest = rest.substring(0, rest.length() - 1).strip();
        }
        var matcher = style.pattern.matcher(rest);
        if (rest.isEmpty() || !matcher.matches() || matcher.group("whole") == null && matcher.group("fraction") == null) {
            throw new IllegalArgumentException("\"" + text + "\" is not an amount in the form "
                    + (style.decimal == '.' ? "1,234.56" : "1.234,56"));
        }
        String whole = matcher.group("whole") == null ? "0" : matcher.group("whole").replaceAll("\\D", "");
        String fraction = matcher.group("fraction") == null ? "" : "." + matcher.group("fraction");
        BigDecimal amount = new BigDecimal(whole + fraction);
        return Money.of(negative ? amount.negate() : amount, currency);
    }

    private static boolean applySign(String text, boolean inParentheses, char sign) {
        if (inParentheses) {
            throw new IllegalArgumentException("\"" + text + "\" has both parentheses and a sign");
        }
        return sign != '+';
    }

    private static String stripSymbol(String text) {
        String trimmed = text.strip();
        if (!trimmed.isEmpty() && Character.getType(trimmed.charAt(0)) == Character.CURRENCY_SYMBOL) {
            return trimmed.substring(1).strip();
        }
        return trimmed;
    }
}
