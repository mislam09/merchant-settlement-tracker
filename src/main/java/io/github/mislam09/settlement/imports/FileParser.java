package io.github.mislam09.settlement.imports;

import io.github.mislam09.settlement.Sha256;
import io.github.mislam09.settlement.csv.CsvReader;
import io.github.mislam09.settlement.imports.ParsedFile.Note;
import io.github.mislam09.settlement.imports.ParsedFile.Outcome;
import io.github.mislam09.settlement.imports.ParsedFile.ParsedRow;
import io.github.mislam09.settlement.money.AmountParser;
import io.github.mislam09.settlement.money.Money;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Optional;

/** Reads a CSV file into canonical rows. A bad row is noted and left out, and the rest of the file goes on. */
final class FileParser {

    private static final int RAW_LIMIT = 500;
    private static final int TEXT_LIMIT = 500;
    /** Far above any payment, and low enough that the sums over all records stay within a long. */
    private static final long AMOUNT_LIMIT = 100_000_000_000_000L;
    private static final DateTimeFormatter ISO_WITH_SPACE = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm[:ss]")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final Map<String, String> ENTRY_TYPES = Map.ofEntries(
            Map.entry("charge", "CHARGE"), Map.entry("payment", "CHARGE"), Map.entry("sale", "CHARGE"),
            Map.entry("refund", "REFUND"), Map.entry("chargeback", "CHARGEBACK"), Map.entry("dispute", "CHARGEBACK"),
            Map.entry("chargeback_reversal", "CHARGEBACK_REVERSAL"), Map.entry("dispute_reversal", "CHARGEBACK_REVERSAL"),
            Map.entry("fee", "FEE"), Map.entry("adjustment", "ADJUSTMENT"));

    private record When(LocalDate date, Instant instant) {
    }

    private final FileFormat format;
    private final ZoneId businessZone;
    private final ZoneId fileZone;
    private final DateTimeFormatter dateFormatter;
    private final Map<String, Integer> identicalLines = new HashMap<>();
    private String text;
    private Set<Integer> chargeFeeSigns;
    private Header header;

    private FileParser(FileFormat format, ZoneId businessZone) {
        this.format = format;
        this.businessZone = businessZone;
        this.fileZone = format.zone() == null ? businessZone : format.zone();
        this.dateFormatter = format.dateFormatter();
    }

    static ParsedFile parse(byte[] content, FileFormat format, ZoneId businessZone) {
        return new FileParser(format, businessZone).parse(content);
    }

    /** Recognises the built-in formats by their column names. */
    static Optional<ImportKind> detectKind(byte[] content) {
        CsvReader reader = new CsvReader(CsvReader.decode(content).text(), ',');
        return reader.hasNext() ? Header.detectKind(reader.next().fields()) : Optional.empty();
    }

    private ParsedFile parse(byte[] content) {
        CsvReader.Decoded decoded = CsvReader.decode(content);
        if (decoded.text().indexOf('\0') >= 0) {
            throw new FileProblem("This is not a text file. Export the data as CSV.");
        }
        text = decoded.text();
        CsvReader reader = new CsvReader(text, format.delimiter());
        if (!reader.hasNext()) {
            throw new FileProblem("The file is empty.");
        }
        CsvReader.Row first = reader.next();
        if (first.problem() != null) {
            throw new FileProblem("The header on line " + first.line() + " cannot be read: " + first.problem() + ".");
        }
        header = Header.read(first.fields(), format);
        if (!header.has(Field.CURRENCY) && format.defaultCurrency() == null) {
            throw new FileProblem("The file has no currency column. Set the currency for such files under Settings, and import it again.");
        }
        List<ParsedRow> rows = new ArrayList<>();
        List<Note> notes = new ArrayList<>();
        while (reader.hasNext()) {
            CsvReader.Row row = reader.next();
            try {
                if (row.problem() != null) {
                    throw new IllegalArgumentException(row.problem());
                }
                if (row.fields().size() != header.width()) {
                    throw new IllegalArgumentException("The row has " + row.fields().size() + " fields, but the header has "
                            + header.width());
                }
                if (isPayoutRow(row.fields())) {
                    notes.add(note(row, Outcome.SKIPPED, "Payouts are read from the payout report, not from this file"));
                } else {
                    rows.add(new ParsedRow(row.line(), read(row.fields())));
                }
            } catch (IllegalArgumentException | DateTimeException e) {
                notes.add(note(row, Outcome.REJECTED, e.getMessage()));
            }
        }
        if (rows.isEmpty() && notes.isEmpty()) {
            throw new FileProblem("The file has a header but no rows.");
        }
        return new ParsedFile(decoded.charset(), rows, notes, header.ignored(), header.has(Field.PAYOUT_ID));
    }

    private static Note note(CsvReader.Row row, Outcome outcome, String message) {
        return new Note(row.line(), outcome, message, shorten(row.raw()));
    }

    static String shorten(String raw) {
        return raw.length() <= RAW_LIMIT ? raw : raw.substring(0, RAW_LIMIT) + "\u2026";
    }

    private boolean isPayoutRow(List<String> cells) {
        String type = header.value(Field.TYPE, cells);
        return type != null && type.equalsIgnoreCase("payout");
    }

    private List<String> read(List<String> cells) {
        return switch (format.kind()) {
            case SALES -> readSale(cells);
            case PROCESSOR -> readEntry(cells);
            case PAYOUTS -> readPayout(cells);
            case BANK -> readBankLine(cells);
        };
    }

    private List<String> readSale(List<String> cells) {
        When sold = when(Field.SOLD_AT, cells);
        Money amount = money(Field.AMOUNT, cells);
        if (amount.minor() <= 0) {
            throw new IllegalArgumentException("A sale must be more than zero, but this is " + amount
                    + ". Refunds are read from the processor's file");
        }
        return row(required(Field.ORDER_ID, cells), sold.date(), sold.instant(), amount.minor(), amount.currency(),
                text(Field.TENDER, cells), text(Field.PAYMENT_ID, cells));
    }

    private String entryType(List<String> cells) {
        String name = required(Field.TYPE, cells);
        String type = ENTRY_TYPES.get(name.toLowerCase(Locale.ROOT).replaceAll("[ -]", "_"));
        if (type == null) {
            throw new IllegalArgumentException("Unknown entry type \"" + name + "\". Known types are charge, refund,"
                    + " chargeback, chargeback_reversal, fee, adjustment and payout");
        }
        return type;
    }

    /**
     * Some processors write what they keep as a negative fee. The net of the row shows which convention applies.
     * Without one, the charges of the whole file show it, because hardly any charge earns the merchant a fee.
     */
    private Money asCost(Money fee, Money gross, Money net, boolean charge) {
        if (chargeFeeSigns == null) {
            chargeFeeSigns = chargeFeeSigns();
        }
        boolean costsAreNegative = chargeFeeSigns.equals(Set.of(-1));
        if (net != null) {
            boolean negated = !gross.minus(fee).equals(net) && gross.plus(fee).equals(net);
            return negated && (fee.minor() < 0 || costsAreNegative) ? fee.negated() : fee;
        }
        if (charge && !costsAreNegative) {
            throw new IllegalArgumentException("The fee is negative, unlike the fees of other charges in the file, and there is no net"
                    + " that shows whether it was kept or paid out");
        }
        return costsAreNegative ? fee.negated() : fee;
    }

    private Set<Integer> chargeFeeSigns() {
        Set<Integer> signs = new HashSet<>();
        CsvReader again = new CsvReader(text, format.delimiter());
        again.next();
        while (again.hasNext()) {
            CsvReader.Row row = again.next();
            try {
                if (row.problem() == null && row.fields().size() == header.width() && !isPayoutRow(row.fields())
                        && entryType(row.fields()).equals("CHARGE") && header.value(Field.FEE, row.fields()) != null) {
                    signs.add(Long.signum(money(Field.FEE, row.fields()).minor()));
                }
            } catch (IllegalArgumentException e) {
                // The row is reported where it is read.
            }
        }
        signs.remove(0);
        return signs;
    }

    private List<String> readEntry(List<String> cells) {
        String type = entryType(cells);
        When created = when(Field.CREATED_AT, cells);
        Money gross = money(Field.GROSS, cells);
        Money fee = header.value(Field.FEE, cells) == null ? new Money(0, gross.currency()) : money(Field.FEE, cells);
        Money net = header.value(Field.NET, cells) == null ? null : money(Field.NET, cells);
        if (type.equals("CHARGE") && gross.minor() <= 0) {
            throw new IllegalArgumentException("A charge must be more than zero, but this is " + gross);
        }
        boolean moneyBack = type.equals("REFUND") || type.equals("CHARGEBACK");
        if (moneyBack && gross.minor() > 0) {
            // Some processors list refunds as positive amounts and leave the sign to the type.
            gross = gross.negated();
            net = net == null ? null : net.minor() > 0 ? net.negated() : net;
            // The fee that came back with the refund is then positive too. The net shows whether it did.
            if (net != null && !gross.minus(fee).equals(net) && gross.plus(fee).equals(net)) {
                fee = fee.negated();
            }
        }
        if (fee.minor() < 0 || fee.minor() > 0 && !type.equals("CHARGE")) {
            fee = asCost(fee, gross, net, type.equals("CHARGE"));
        }
        if (net == null) {
            net = gross.minus(fee);
        }
        return row(required(Field.ENTRY_ID, cells), type, text(Field.ORDER_REF, cells), text(Field.PARENT_ID, cells),
                gross.minor(), fee.minor(), net.minor(), gross.currency(), created.date(), created.instant(),
                text(Field.PAYOUT_ID, cells));
    }

    private List<String> readPayout(List<String> cells) {
        Money amount = money(Field.AMOUNT, cells);
        return row(required(Field.PAYOUT_ID, cells), amount.minor(), amount.currency(),
                when(Field.PAYOUT_DATE, cells).date(), text(Field.BANK_REFERENCE, cells));
    }

    private List<String> readBankLine(List<String> cells) {
        LocalDate booked = when(Field.BOOKED_ON, cells).date();
        Money amount = bankAmount(cells);
        if (amount.minor() == 0) {
            throw new IllegalArgumentException("The amount is zero");
        }
        String description = text(Field.DESCRIPTION, cells);
        String reference = text(Field.REFERENCE, cells);
        String id = text(Field.LINE_ID, cells);
        if (id == null) {
            id = lineIdentity(booked, amount, description, reference);
        }
        return row(id, booked, amount.minor(), amount.currency(), description, reference);
    }

    private Money bankAmount(List<String> cells) {
        if (header.has(Field.AMOUNT)) {
            return money(Field.AMOUNT, cells);
        }
        boolean credit = isAmount(Field.CREDIT, cells);
        boolean debit = isAmount(Field.DEBIT, cells);
        if (credit == debit) {
            throw new IllegalArgumentException(credit ? "The line has both a credit and a debit"
                    : "The line has neither a credit nor a debit");
        }
        return credit ? money(Field.CREDIT, cells) : money(Field.DEBIT, cells).magnitude().negated();
    }

    private boolean isAmount(Field field, List<String> cells) {
        return header.value(field, cells) != null && money(field, cells).minor() != 0;
    }

    /**
     * Banks often give no id. The contents identify the line, and a count keeps two identical lines in one
     * file apart. An overlapping export counts them the same way and so finds the same two lines again.
     */
    private String lineIdentity(LocalDate booked, Money amount, String description, String reference) {
        String contents = String.join("\u001f", booked.toString(), amount.toString(), String.valueOf(description),
                String.valueOf(reference));
        String digest = Sha256.shortHex(contents);
        return "line:" + digest + ":" + identicalLines.merge(digest, 1, Integer::sum);
    }

    private String required(Field field, List<String> cells) {
        String value = text(field, cells);
        if (value == null) {
            throw new IllegalArgumentException(field.label() + " is empty");
        }
        return value;
    }

    private String text(Field field, List<String> cells) {
        String value = header.value(field, cells);
        if (value != null && value.length() > TEXT_LIMIT) {
            throw new IllegalArgumentException(field.label() + " is longer than " + TEXT_LIMIT + " characters");
        }
        return value;
    }

    private Money money(Field field, List<String> cells) {
        String currency = header.value(Field.CURRENCY, cells);
        if (currency == null) {
            currency = format.defaultCurrency();
        }
        if (currency == null) {
            throw new IllegalArgumentException("The row has no currency, and the settings name none for such rows");
        }
        try {
            Money amount = AmountParser.parse(required(field, cells), currency.toUpperCase(Locale.ROOT), format.decimalStyle());
            if (amount.minor() > AMOUNT_LIMIT || amount.minor() < -AMOUNT_LIMIT) {
                throw new IllegalArgumentException(amount + " is too large to be a payment");
            }
            return amount;
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(field.label() + ": " + e.getMessage(), e);
        }
    }

    private When when(Field field, List<String> cells) {
        String text = required(field, cells);
        try {
            TemporalAccessor parsed = dateFormatter != null
                    ? dateFormatter.parseBest(text, OffsetDateTime::from, LocalDateTime::from, LocalDate::from) : parseIso(text);
            return switch (parsed) {
                case OffsetDateTime time -> at(time.toInstant());
                case LocalDateTime time -> at(time.atZone(fileZone).toInstant());
                default -> new When((LocalDate) parsed, null);
            };
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(field.label() + ": \"" + text + "\" does not match "
                    + (dateFormatter != null ? format.datePattern()
                    : "a date like 2026-12-01 or 2026-12-01T09:30:00Z"), e);
        }
    }

    private static TemporalAccessor parseIso(String text) {
        if (text.length() <= 10) {
            return LocalDate.parse(text);
        }
        if (text.charAt(10) == ' ' && text.length() <= 19) {
            return LocalDateTime.parse(text, ISO_WITH_SPACE);
        }
        return DateTimeFormatter.ISO_DATE_TIME.parseBest(text.replace(' ', 'T'), OffsetDateTime::from, LocalDateTime::from);
    }

    private When at(Instant instant) {
        return new When(ZonedDateTime.ofInstant(instant, businessZone).toLocalDate(), instant);
    }

    private static List<String> row(Object... values) {
        return Arrays.stream(values).map(value -> value == null ? null : value.toString()).toList();
    }
}
