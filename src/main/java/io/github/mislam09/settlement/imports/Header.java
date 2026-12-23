package io.github.mislam09.settlement.imports;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** Finds each field's column in a header row. Case, spaces and punctuation in column names do not matter. */
final class Header {

    private final Map<Field, Integer> positions = new EnumMap<>(Field.class);
    private final List<String> names;

    private Header(List<String> names) {
        this.names = names;
    }

    static Header read(List<String> names, FileFormat format) {
        Header header = resolve(names, format);
        List<Field> missing = format.kind().required().stream().filter(f -> !header.has(f)).toList();
        if (!missing.isEmpty()) {
            throw new FileProblem("No column for " + missing.stream().map(f -> f.label().toLowerCase(Locale.ROOT) + " ("
                    + format.columns().getOrDefault(f, f.knownNames().getFirst()) + ")").collect(Collectors.joining(", "))
                    + ". The file has: " + String.join(", ", names) + ".");
        }
        if (format.kind() == ImportKind.BANK && !header.has(Field.AMOUNT)
                && !(header.has(Field.CREDIT) && header.has(Field.DEBIT))) {
            throw new FileProblem("A bank statement needs an amount column, or both a credit and a debit column. The file has: "
                    + String.join(", ", names) + ".");
        }
        return header;
    }

    /**
     * The one kind whose required columns are all present, first under their documented names and otherwise under any
     * name that is recognised. Names such as "date" fit several kinds, so more than one candidate means none.
     */
    static Optional<ImportKind> detectKind(List<String> names) {
        List<String> present = names.stream().map(Header::normalise).toList();
        return onlyKind(field -> present.contains(normalise(field.knownNames().getFirst())))
                .or(() -> onlyKind(field -> field.knownNames().stream().map(Header::normalise).anyMatch(present::contains)));
    }

    private static Optional<ImportKind> onlyKind(Predicate<Field> present) {
        List<ImportKind> kinds = Arrays.stream(ImportKind.values())
                .filter(kind -> kind.required().stream().allMatch(present)).toList();
        return kinds.size() == 1 ? Optional.of(kinds.getFirst()) : Optional.empty();
    }

    private static Header resolve(List<String> names, FileFormat format) {
        Map<String, Integer> byName = new HashMap<>();
        for (int i = 0; i < names.size(); i++) {
            String name = normalise(names.get(i));
            if (!name.isEmpty() && byName.putIfAbsent(name, i) != null) {
                throw new FileProblem("The column name \"" + names.get(i).strip() + "\" appears twice.");
            }
        }
        Header header = new Header(names);
        for (Field field : format.kind().fields()) {
            List<String> candidates = format.columns().containsKey(field) ? List.of(format.columns().get(field))
                    : field.knownNames();
            candidates.stream().map(Header::normalise).filter(byName::containsKey).findFirst()
                    .ifPresent(name -> header.positions.put(field, byName.get(name)));
        }
        return header;
    }

    int width() {
        return names.size();
    }

    /** Columns that no field was found for. One of them may hold something that the merchant expects to be used. */
    List<String> ignored() {
        return IntStream.range(0, names.size()).filter(i -> !positions.containsValue(i)).mapToObj(i -> names.get(i).strip())
                .filter(name -> !name.isEmpty()).toList();
    }

    boolean has(Field field) {
        return positions.containsKey(field);
    }

    /** The trimmed value, or null if the column is absent or the cell is empty. */
    String value(Field field, List<String> cells) {
        Integer position = positions.get(field);
        if (position == null || position >= cells.size()) {
            return null;
        }
        String value = cells.get(position).strip();
        return value.isEmpty() ? null : value;
    }

    private static String normalise(String name) {
        return name.replaceAll("[^\\p{L}\\p{N}]", "").toLowerCase(Locale.ROOT);
    }
}
