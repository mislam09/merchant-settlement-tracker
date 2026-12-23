package io.github.mislam09.settlement.matching;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Finds payout references inside bank text. Banks change case, drop punctuation, put other words around
 * the reference and cut it off at a fixed width, so {@code po_7Hq2LmXc91} may arrive as
 * {@code EXAMPLEPAY PO7HQ2LM}.
 */
final class PayoutReferences {

    /** Shorter fragments turn up by chance in dates and store numbers. */
    private static final int MIN_FRAGMENT = 6;
    /** Text without a digit may be an ordinary word, so it counts only if it is a long and complete reference. */
    private static final int MIN_WITHOUT_DIGIT = 10;
    private static final int MAX_JOINED_WORDS = 4;
    private static final Pattern NOT_ALPHANUMERIC = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Pattern HAS_DIGIT = Pattern.compile(".*\\d.*");
    private static final Pattern ONLY_DIGITS = Pattern.compile("[0-9]+");
    private static final List<String> DATES = List.of("yyyyMMdd", "ddMMyyyy", "MMddyyyy", "yyMMdd", "ddMMyy", "MMddyy",
            "yyyyMM", "MMyyyy");
    /** Digits that read as a date further away than this are more likely a number. */
    private static final int DATE_WITHIN_DAYS = 366;

    /**
     * @param full      payouts named in full
     * @param loose     those of them that only a bare number or a bank reference names, which may have another meaning
     * @param shortened payouts whose reference starts with a fragment of the text
     */
    record Hits(Set<Long> full, Set<Long> loose, Set<Long> shortened) {

        static final Hits NONE = new Hits(Set.of(), Set.of(), Set.of());

        boolean isEmpty() {
            return full.isEmpty() && shortened.isEmpty();
        }

        boolean onlyLoose() {
            return !loose.isEmpty() && loose.containsAll(full);
        }
    }

    private final TreeMap<String, Set<Long>> payoutsByKey = new TreeMap<>();
    private final Set<String> bankReferences = new HashSet<>();
    private final Map<String, Long> payoutsByExactId = new HashMap<>();

    /** @param descriptors names under which the processor appears on the statement, which therefore identify no payout */
    PayoutReferences(Collection<Payout> payouts, Collection<String> descriptors) {
        Set<String> names = descriptors.stream().map(PayoutReferences::normalise).collect(Collectors.toSet());
        for (Payout payout : payouts) {
            payoutsByExactId.put(payout.payoutId(), payout.id());
            addKey(normalise(payout.payoutId()), payout.id());
            addKey(normalise(withoutPrefix(payout.payoutId())), payout.id());
            String bankRef = payout.bankRef() == null ? "" : normalise(payout.bankRef());
            if (HAS_DIGIT.matcher(bankRef).matches() && !names.contains(bankRef)) {
                addKey(bankRef, payout.id());
                bankReferences.add(bankRef);
            }
        }
        // A reference shared by several payouts, such as a fixed descriptor, identifies none of them.
        payoutsByKey.values().removeIf(ids -> ids.size() > 1);
    }

    static String normalise(String text) {
        return NOT_ALPHANUMERIC.matcher(text).replaceAll("").toUpperCase(Locale.ROOT);
    }

    Hits find(BankLine line) {
        Set<Long> certain = new HashSet<>();
        Set<Long> loose = new HashSet<>();
        Set<Long> shortened = new HashSet<>();
        if (line.reference() != null && payoutsByExactId.containsKey(line.reference().strip())) {
            certain.add(payoutsByExactId.get(line.reference().strip()));
        }
        for (String text : new String[]{line.reference(), line.description()}) {
            if (text != null) {
                search(text, line.date(), certain, loose, shortened);
            }
        }
        loose.removeAll(certain);
        Set<Long> full = new HashSet<>(certain);
        full.addAll(loose);
        return new Hits(full, loose, full.isEmpty() ? shortened : Set.of());
    }

    private void search(String text, LocalDate booked, Set<Long> certain, Set<Long> loose, Set<Long> shortened) {
        List<String> words = NOT_ALPHANUMERIC.splitAsStream(text.toUpperCase(Locale.ROOT))
                .filter(word -> !word.isEmpty()).toList();
        for (int start = 0; start < words.size(); start++) {
            StringBuilder joined = new StringBuilder();
            boolean startsWithDate = false;
            for (int end = start; end < words.size() && end < start + MAX_JOINED_WORDS; end++) {
                String fragment = joined.append(words.get(end)).toString();
                boolean hasDigit = HAS_DIGIT.matcher(fragment).matches();
                boolean number = ONLY_DIGITS.matcher(fragment).matches();
                startsWithDate |= number && readsAsDate(fragment, booked);
                if (number && startsWithDate) {
                    continue;
                }
                if (fragment.length() >= (hasDigit ? MIN_FRAGMENT : MIN_WITHOUT_DIGIT)) {
                    (number || bankReferences.contains(fragment) ? loose : certain)
                            .addAll(payoutsByKey.getOrDefault(fragment, Set.of()));
                }
                if (fragment.length() >= MIN_FRAGMENT && hasDigit) {
                    payoutsByKey.subMap(fragment, false, fragment + Character.MAX_VALUE, false).values().forEach(shortened::addAll);
                }
            }
        }
    }

    /** Bank text often carries the day of the transaction, and payout ids may be made from dates too. */
    private static boolean readsAsDate(String digits, LocalDate booked) {
        return DATES.stream().filter(pattern -> pattern.length() == digits.length()).anyMatch(pattern -> {
            int year = numberAt(digits, pattern, 'y');
            int month = numberAt(digits, pattern, 'M');
            int day = pattern.contains("d") ? numberAt(digits, pattern, 'd') : 1;
            YearMonth of = month < 1 || month > 12 ? null : YearMonth.of(year < 100 ? 2000 + year : year, month);
            return of != null && of.isValidDay(day)
                    && Math.abs(ChronoUnit.DAYS.between(of.atDay(day), booked)) <= DATE_WITHIN_DAYS;
        });
    }

    private static int numberAt(String digits, String pattern, char letter) {
        return Integer.parseInt(digits.substring(pattern.indexOf(letter), pattern.lastIndexOf(letter) + 1));
    }

    private void addKey(String key, long payout) {
        if (key.length() >= MIN_FRAGMENT) {
            payoutsByKey.computeIfAbsent(key, k -> new HashSet<>()).add(payout);
        }
    }

    private static String withoutPrefix(String payoutId) {
        int separator = payoutId.indexOf('_');
        return separator >= 0 && separator <= 4 ? payoutId.substring(separator + 1) : payoutId;
    }
}
