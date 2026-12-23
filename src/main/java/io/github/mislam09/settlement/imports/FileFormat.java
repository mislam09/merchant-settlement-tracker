package io.github.mislam09.settlement.imports;

import io.github.mislam09.settlement.money.AmountParser.DecimalStyle;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.Locale;
import java.util.Map;

/**
 * How to read one source's files. A format never changes once saved, so an import can always be traced to
 * the exact rules it was read with.
 *
 * @param id              null for the built-in format
 * @param datePattern     null means ISO 8601
 * @param zone            for timestamps without an offset; null means the business zone
 * @param defaultCurrency for files without a currency column, as most bank exports are
 * @param columns         column names that differ from the known ones
 */
public record FileFormat(Long id, ImportKind kind, String name, char delimiter, DecimalStyle decimalStyle,
                         String datePattern, ZoneId zone, String defaultCurrency, Map<Field, String> columns) {

    static FileFormat standard(ImportKind kind) {
        return new FileFormat(null, kind, "Standard", ',', DecimalStyle.POINT, null, null, null, Map.of());
    }

    /** This format, with a currency and a time zone to fall back on if it names none itself. */
    FileFormat orElse(String fallbackCurrency, ZoneId fallbackZone) {
        return new FileFormat(id, kind, name, delimiter, decimalStyle, datePattern, zone != null ? zone : fallbackZone,
                defaultCurrency != null ? defaultCurrency : fallbackCurrency, columns);
    }

    /** Strict, so that 30 February is an error. Strict parsing needs "u" for the year, while people write "y". */
    DateTimeFormatter dateFormatter() {
        return datePattern == null ? null : DateTimeFormatter.ofPattern(datePattern.replace('y', 'u'), Locale.ENGLISH)
                .withResolverStyle(ResolverStyle.STRICT);
    }
}
